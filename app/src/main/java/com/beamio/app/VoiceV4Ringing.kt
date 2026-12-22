package com.beamio.app

import android.content.Context
import android.util.Log
import network.conet.chat.BeamioChatPgpStore
import network.conet.chat.BeamioOpenPgpHost
import network.conet.chat.VoiceV4PreconnectGuard
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal data class VoiceV4RingingMaterial(
    val localEoa: String,
    val callerUserPgp: String,
    val callerRoute: String,
)

/** Pure sender state machine. Blocking work is only invoked by the dedicated host executor. */
internal class VoiceV4RingingSender(
    private val verifyOffer: (JSONObject, String, Long) -> String?,
    private val isStillRinging: (String, String) -> Boolean,
    private val resolveMaterial: (JSONObject) -> VoiceV4RingingMaterial?,
    private val fingerprintMatches: (JSONObject) -> Boolean,
    private val encryptInner: (String, String) -> String?,
    private val deliver: (String, VoiceV4RingingMaterial) -> Boolean,
    private val clock: () -> Long = System::currentTimeMillis,
    private val pause: (Long) -> Unit = { Thread.sleep(it) },
    private val maxAttempts: Int = 3,
    private val dedupTtlMs: Long = 600_000L,
) {
    private val lock = Any()
    private val sentUntil = HashMap<String, Long>()

    fun sendIfNeeded(offer: JSONObject, localEoa: String): Boolean {
        val callId = offer.optString("callId")
        val sessionId = offer.optString("sessionId")
        val key = "$callId:$sessionId"
        val now = clock()
        if (offer.opt("proto") != 4 || !ID.matches(callId) || !ID.matches(sessionId) || callId == sessionId ||
            !EOA.matches(localEoa) || offer.optString("to") != localEoa || !EOA.matches(offer.optString("from")) ||
            offer.optString("from") == localEoa || !isStillRinging(callId, sessionId) || now >= deadline(offer) ||
            now > offer.optLong("expiresAt", Long.MIN_VALUE)) return false
        synchronized(lock) {
            sentUntil.entries.removeAll { it.value <= now }
            if (sentUntil.containsKey(key)) return false
            sentUntil[key] = now + dedupTtlMs
        }
        var delivered = false
        try {
            if (verifyOffer(offer, localEoa, now) != null || !fingerprintMatches(offer)) return false
            val prepareNow = clock()
            if (!isStillRinging(callId, sessionId) || prepareNow >= deadline(offer) ||
                prepareNow > offer.optLong("expiresAt", Long.MIN_VALUE)) return false
            val material = resolveMaterial(offer) ?: return false
            if (material.localEoa != localEoa || material.callerRoute.isBlank() ||
                material.callerUserPgp.isBlank()) return false
            var attempt = 1
            while (attempt <= maxAttempts) {
                if (attempt > 1) pause(700L * (attempt - 1))
                val attemptNow = clock()
                if (!isStillRinging(callId, sessionId) || attemptNow >= deadline(offer) ||
                    attemptNow > offer.optLong("expiresAt", Long.MIN_VALUE)) return false
                val plain = JSONObject()
                    .put("type", "voice_call_ringing_v1")
                    .put("proto", 4)
                    .put("callId", callId)
                    .put("sessionId", sessionId)
                    .put("from", localEoa)
                    .put("to", offer.getString("from"))
                    .put("createdAt", attemptNow)
                    .put("expiresAt", offer.getLong("expiresAt"))
                    .put("timestamp", attemptNow)
                val text = plain.toString()
                if (text.toByteArray(Charsets.UTF_8).size > MAX_BYTES ||
                    !VoiceV4PreconnectGuard.valid(plain, localEoa, offer.getString("from"), attemptNow)) return false
                val channelArmor = offer.optJSONObject("cv")?.optString("tempPgpArmor")?.takeIf { it.isNotBlank() }
                    ?: return false
                val inner = runCatching { encryptInner(text, channelArmor) }.getOrNull()
                if (inner != null && inner.startsWith(PGP_MESSAGE) &&
                    runCatching { deliver(inner, material) }.getOrDefault(false)) {
                    delivered = true
                    return true
                }
                attempt += 1
            }
            return false
        } catch (_: Exception) {
            return false
        } finally {
            synchronized(lock) {
                if (delivered) sentUntil[key] = clock() + dedupTtlMs else sentUntil.remove(key)
            }
        }
    }

    private fun deadline(offer: JSONObject): Long =
        minOf(offer.optLong("expiresAt", Long.MIN_VALUE), offer.optLong("createdAt", Long.MIN_VALUE) + RING_WINDOW_MS)

    companion object {
        private val ID = Regex("[0-9a-f]{32}")
        private val EOA = Regex("0x[0-9a-f]{40}")
        private const val MAX_BYTES = 16_384
        private const val RING_WINDOW_MS = 60_000L
        private const val PGP_MESSAGE = "-----BEGIN PGP MESSAGE-----"
    }
}

/** Android binding for the sender. All verification, crypto, and posting stay off the UI thread. */
internal object VoiceV4Ringing {
    private const val TAG = "BeamioVoiceCall"
    private val io = Executors.newSingleThreadExecutor { task ->
        Thread(task, "voice-v4-ringing").apply { isDaemon = true }
    }
    private var sender: VoiceV4RingingSender? = null

    fun sendIfNeeded(context: Context, offer: JSONObject, admission: VoiceV4Admission) {
        val app = context.applicationContext
        io.execute {
            val account = BeamioChatPgpStore.load(app)?.eoa?.trim()?.lowercase() ?: return@execute
            val activeSender = sender ?: VoiceV4RingingSender(
                verifyOffer = admission::offerError,
                isStillRinging = { callId, sessionId ->
                    VoiceV4ColdOffer.isRingingUnanswered(app, callId, sessionId) ||
                        MainActivity.isVoiceV4RingingUnanswered(app, callId, sessionId)
                },
                resolveMaterial = { incoming -> prepareMaterial(app, incoming) },
                fingerprintMatches = { incoming ->
                    val channel = incoming.optJSONObject("cv") ?: return@VoiceV4RingingSender false
                    val armor = channel.optString("tempPgpArmor")
                    val expected = channel.optString("tempPgpFpr")
                    expected.matches(Regex("[0-9a-f]{40}")) && VoicePgpArmorFingerprint.of(armor) == expected
                },
                encryptInner = { plain, armor -> encrypt(app, plain, armor) },
                deliver = { armor, material -> post(app, armor, material) },
            ).also { sender = it }
            val ok = activeSender.sendIfNeeded(offer, account)
            Log.i(TAG, "v4 ringing receipt ok=$ok")
        }
    }

    internal fun prepareMaterial(app: Context, offer: JSONObject): VoiceV4RingingMaterial? {
        val latch = CountDownLatch(1)
        var material: VoiceV4RingingMaterial? = null
        runCatching {
            VoiceV4PreconnectRejects.port.prepare(app, offer, VoiceV4RejectReason.DECLINED) { prepared ->
                material = prepared?.let { VoiceV4RingingMaterial(it.localEoa, it.callerUserPgp, it.callerRoute) }
                latch.countDown()
            }
        }.onFailure { latch.countDown() }
        if (!latch.await(10, TimeUnit.SECONDS)) return null
        return material
    }

    internal fun encrypt(app: Context, plain: String, armor: String): String? {
        val latch = CountDownLatch(1)
        var encrypted: String? = null
        runCatching {
            BeamioOpenPgpHost.shared(app).encryptLiteral(plain, armor) { value ->
                encrypted = value.getOrNull()
                latch.countDown()
            }
        }.onFailure { latch.countDown() }
        if (!latch.await(10, TimeUnit.SECONDS)) return null
        return encrypted
    }

    internal fun post(app: Context, innerArmor: String, material: VoiceV4RingingMaterial,
                      tag: String = "ringing"): Boolean {
        val wake = BeamioNativeVoiceSignaling.acquireUplinkWakeLock(app, tag)
        return try {
            BeamioVoiceV3.postChatMessage(
                app, innerArmor, material.localEoa, material.callerUserPgp, material.callerRoute, noPush = true,
            )
        } catch (_: Exception) {
            false
        } finally {
            runCatching { if (wake?.isHeld == true) wake.release() }
        }
    }
}
