package com.beamio.app

import android.content.Context
import android.util.Log
import network.conet.chat.BeamioChatPgpStore
import network.conet.chat.BeamioConetChatModule
import network.conet.chat.voiceV4PreparePreconnectReject
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The prepared `voice_call_reject_v1` report: the chat SDK builds it, the shell delivers it through the
 * existing chat channel. Field meaning follows the SDK function's result, nothing else is added here.
 */
internal data class VoiceV4PreparedReject(
    val text: String,
    val localEoa: String,
    val callerUserPgp: String,
    val callerRoute: String,
)

/**
 * The one chat post of a prepared reject. The report is `voice_call_reject_v1`, so it is posted with noPush
 * true (no offline push; F5). `post` is the chat post; tests pass a recorder in its place.
 */
internal fun postRejectReport(
    report: VoiceV4PreparedReject,
    post: (VoiceV4PreparedReject, Boolean) -> Boolean,
): Boolean = post(report, true)

/**
 * Seam for the chat SDK's pre-connect preparer. The callback runs on the main thread; the preparer never
 * holds a private key. The production binding is the SDK's `voiceV4PreparePreconnectReject`.
 */
internal fun interface VoiceV4PreconnectRejectPort {
    fun prepare(context: Context, offer: JSONObject, reason: String, done: (VoiceV4PreparedReject?) -> Unit)
}

/** The closed set of reject reasons in this report. */
internal object VoiceV4RejectReason {
    const val DECLINED = "declined"
    const val BUSY = "busy"

    private val closed = setOf(DECLINED, BUSY)

    fun isClosed(reason: String): Boolean = reason in closed
}

/**
 * Ring window of a V4 offer: the earlier of its own expiry and 60 seconds after creation.
 * A call past this window counts as timed out, and a timed-out call never sends a reject.
 */
internal object VoiceV4DeclineTiming {
    private const val RING_WINDOW_MS = 60_000L

    fun deadline(offer: JSONObject): Long =
        minOf(offer.optLong("expiresAt", 0L), offer.optLong("createdAt", 0L) + RING_WINDOW_MS)

    fun timedOut(offer: JSONObject, now: Long): Boolean = now >= deadline(offer)
}

/**
 * Once-per-call reject sender, free of Android types so it runs on the JVM. [prepare] is blocking and
 * [deliver] posts one prepared report. The dedup key is `callId:sessionId`, held in memory only: it is
 * claimed before delivery and released only when every attempt fails.
 */
internal class VoiceV4DeclineSender(
    private val prepare: (JSONObject, String) -> VoiceV4PreparedReject?,
    private val deliver: (VoiceV4PreparedReject) -> Boolean,
    private val pause: (Long) -> Unit = { ms -> sleepQuietly(ms) },
    private val maxAttempts: Int = 4,
    preparedCap: Int = 16,
) {
    private val lock = Any()
    private val sent = HashSet<String>()

    /** Prepared declines kept ahead while the call rings, dropped when the call ends. */
    private val sealed = object : LinkedHashMap<String, VoiceV4PreparedReject>(16, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, VoiceV4PreparedReject>?): Boolean =
            size > preparedCap
    }

    /** Ring started: prepare the user's decline ahead of time, in memory only. */
    fun preseal(offer: JSONObject) {
        val key = keyOf(offer) ?: return
        val report = prepare(offer, VoiceV4RejectReason.DECLINED) ?: return
        synchronized(lock) {
            if (!sent.contains(key)) sealed[key] = report
        }
    }

    /**
     * Sends this call's reject once. Returns true when this call owned the send; false when the reason is
     * outside the closed set, the offer has no key, or the call was already sent.
     */
    fun sendOnce(offer: JSONObject, reason: String): Boolean {
        if (!VoiceV4RejectReason.isClosed(reason)) return false
        val key = keyOf(offer) ?: return false
        synchronized(lock) {
            if (!sent.add(key)) return false
        }
        val sealedReport = synchronized(lock) {
            if (reason == VoiceV4RejectReason.DECLINED) sealed.remove(key) else null
        }
        val report = sealedReport ?: prepare(offer, reason)
        if (report == null) {
            synchronized(lock) { sent.remove(key) }
            return false
        }
        var ok = false
        var attempt = 0
        while (attempt < maxAttempts && !ok) {
            if (attempt > 0) pause(700L * attempt)
            ok = deliver(report)
            attempt += 1
        }
        if (!ok) synchronized(lock) { sent.remove(key) }
        return true
    }

    /** The call ended: drop any prepared decline for it. The sent mark stays for this process. */
    fun forget(callId: String, sessionId: String) {
        synchronized(lock) { sealed.remove("$callId:$sessionId") }
    }

    private fun keyOf(offer: JSONObject): String? {
        val callId = offer.optString("callId").trim()
        val sessionId = offer.optString("sessionId").trim()
        return if (callId.isEmpty() || sessionId.isEmpty()) null else "$callId:$sessionId"
    }

}

private fun sleepQuietly(ms: Long) {
    try {
        Thread.sleep(ms)
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
    }
}

/**
 * Host wiring for the pre-connect reject: one sender per process, run off the main thread. The user's
 * decline (system, full screen, overlay, notification, or after a process restart) and the busy reply all
 * go through here, so each call gets one reject.
 */
internal object VoiceV4PreconnectRejects {
    private const val TAG = "VoiceV4Reject"

    /**
     * Production binding: the locked chat SDK (0.2.39) preparer. The SDK answers on the main thread with its own
     * prepared report; it is copied field for field into the shell's type.
     */
    @Volatile var port: VoiceV4PreconnectRejectPort = VoiceV4PreconnectRejectPort { context, offer, reason, done ->
        BeamioConetChatModule.voiceV4PreparePreconnectReject(context, offer, reason) { prepared ->
            done(prepared?.let { VoiceV4PreparedReject(it.text, it.localEoa, it.callerUserPgp, it.callerRoute) })
        }
    }

    private val io = Executors.newSingleThreadExecutor { task ->
        Thread(task, "voice-v4-reject").apply { isDaemon = true }
    }
    private val lock = Any()
    private var sender: VoiceV4DeclineSender? = null

    private fun senderFor(app: Context): VoiceV4DeclineSender = synchronized(lock) {
        sender ?: VoiceV4DeclineSender(
            prepare = { offer, reason -> prepareBlocking(app, offer, reason) },
            deliver = { report -> deliverOnce(app, report) },
        ).also { sender = it }
    }

    /** Blocks the calling (non-main) thread until the port answers or ten seconds pass. */
    private fun prepareBlocking(app: Context, offer: JSONObject, reason: String): VoiceV4PreparedReject? {
        if (offer.opt("proto") != 4) return null
        val account = BeamioChatPgpStore.load(app)?.eoa?.trim()?.lowercase() ?: return null
        if (account != offer.optString("to").trim().lowercase()) return null
        val latch = CountDownLatch(1)
        val box = arrayOfNulls<VoiceV4PreparedReject>(1)
        runCatching {
            port.prepare(app, offer, reason) { result ->
                box[0] = result
                latch.countDown()
            }
        }.onFailure { Log.w(TAG, "prepare failed: ${it.javaClass.simpleName}") }
        if (!latch.await(10, TimeUnit.SECONDS)) return null
        return box[0]
    }

    /** One chat post of the prepared report, under a wake lock. Returns false on any failure. */
    private fun deliverOnce(app: Context, report: VoiceV4PreparedReject): Boolean {
        val wake = BeamioNativeVoiceSignaling.acquireUplinkWakeLock(app, "reject")
        return try {
            postRejectReport(report) { r, noPush ->
                BeamioVoiceV3.postChatMessage(app, r.text, r.localEoa, r.callerUserPgp, r.callerRoute, noPush = noPush)
            }
        } catch (e: Exception) {
            Log.w(TAG, "reject post failed: ${e.message}")
            false
        } finally {
            try {
                if (wake?.isHeld == true) wake.release()
            } catch (_: Exception) {
            }
        }
    }

    /** Ring started on a retained, verified offer: prepare the decline ahead (memory only). */
    fun presealRinging(context: Context, offer: JSONObject) {
        val app = context.applicationContext
        io.execute { senderFor(app).preseal(offer) }
    }

    /** The user declined before connect. A timed-out offer sends nothing. */
    fun declineByUser(context: Context, offer: JSONObject, now: Long = System.currentTimeMillis()) {
        if (VoiceV4DeclineTiming.timedOut(offer, now)) return
        val app = context.applicationContext
        io.execute { senderFor(app).sendOnce(offer, VoiceV4RejectReason.DECLINED) }
    }

    /** A second call arrived while another call is held: busy, once per call. */
    fun rejectBusy(context: Context, offer: JSONObject, now: Long = System.currentTimeMillis()) {
        if (VoiceV4DeclineTiming.timedOut(offer, now)) return
        val app = context.applicationContext
        io.execute { senderFor(app).sendOnce(offer, VoiceV4RejectReason.BUSY) }
    }

    /** Process restarted: the caller already runs on a worker thread and waits for the send. */
    fun declineHeldBlocking(context: Context, offer: JSONObject): Boolean =
        senderFor(context.applicationContext).sendOnce(offer, VoiceV4RejectReason.DECLINED)

    /** The call ended: drop its prepared decline. */
    fun forget(callId: String, sessionId: String) {
        val app = synchronized(lock) { sender } ?: return
        app.forget(callId, sessionId)
    }
}
