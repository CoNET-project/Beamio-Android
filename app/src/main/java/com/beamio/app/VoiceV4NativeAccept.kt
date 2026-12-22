package com.beamio.app

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * H43: posts the accept native built for a lock-screen or hidden-app answer. Same inner encryption (the offer's cv
 * key), same route material and same chat post as the ringing receipt. One send run per call.
 */
internal class VoiceV4NativeAcceptSender(
    private val resolveMaterial: (JSONObject) -> VoiceV4RingingMaterial?,
    private val fingerprintMatches: (JSONObject) -> Boolean,
    private val encryptInner: (String, String) -> String?,
    private val deliver: (String, VoiceV4RingingMaterial) -> Boolean,
    private val pause: (Long) -> Unit = { Thread.sleep(it) },
) {
    private val claimed = HashSet<String>()

    fun send(localEoa: String, offer: JSONObject, accept: JSONObject, stillValid: () -> Boolean): Boolean {
        val callId = offer.optString("callId")
        val sessionId = offer.optString("sessionId")
        // The accept must be this account's answer to exactly this offer.
        if (callId.isEmpty() || sessionId.isEmpty() || offer.optString("to") != localEoa ||
            accept.optString("type") != "voice_call_accept_v1" || accept.opt("proto") != 4 ||
            accept.optString("callId") != callId || accept.optString("sessionId") != sessionId ||
            accept.optString("from") != localEoa || accept.optString("to") != offer.optString("from")) return false
        synchronized(claimed) { if (!claimed.add("$callId:$sessionId")) return false }
        return try {
            if (!stillValid() || !fingerprintMatches(offer)) return false
            val material = resolveMaterial(offer) ?: return false
            if (material.localEoa != localEoa || material.callerRoute.isBlank() ||
                material.callerUserPgp.isBlank()) return false
            val channelArmor = offer.optJSONObject("cv")?.optString("tempPgpArmor")?.takeIf { it.isNotBlank() }
                ?: return false
            val inner = encryptInner(accept.toString(), channelArmor)
                ?.takeIf { it.startsWith("-----BEGIN PGP MESSAGE-----") } ?: return false
            // The page's rounds for its own accept: 0, 0.5, 1 and 2 s, with one ciphertext.
            for (delayMs in longArrayOf(0L, 500L, 1_000L, 2_000L)) {
                if (delayMs > 0L) pause(delayMs)
                if (!stillValid()) return false
                if (runCatching { deliver(inner, material) }.getOrDefault(false)) return true
            }
            false
        } catch (_: Exception) {
            false
        }
    }
}

/** Android binding. All crypto and posting stay off the UI thread and off the host session's lock. */
internal object VoiceV4NativeAccept {
    private const val TAG = "BeamioVoiceCall"
    private val io = Executors.newSingleThreadExecutor { task ->
        Thread(task, "voice-v4-accept").apply { isDaemon = true }
    }
    private var sender: VoiceV4NativeAcceptSender? = null

    /**
     * The app is not visible, or the device is locked. A lock state that cannot be read counts as unlocked, so a
     * visible app keeps the page path. The application passcode is not part of this.
     */
    fun allowed(uiVisible: Boolean, deviceLocked: () -> Boolean): Boolean =
        !uiVisible || runCatching { deviceLocked() }.getOrDefault(false)

    fun send(context: Context, localEoa: String, offer: JSONObject, accept: JSONObject,
             stillValid: () -> Boolean, done: (Boolean) -> Unit) {
        val app = context.applicationContext
        io.execute {
            val active = sender ?: VoiceV4NativeAcceptSender(
                resolveMaterial = { incoming -> VoiceV4Ringing.prepareMaterial(app, incoming) },
                fingerprintMatches = { incoming ->
                    val channel = incoming.optJSONObject("cv")
                    val expected = channel?.optString("tempPgpFpr").orEmpty()
                    expected.matches(Regex("[0-9a-f]{40}")) &&
                        VoicePgpArmorFingerprint.of(channel?.optString("tempPgpArmor").orEmpty()) == expected
                },
                encryptInner = { plain, armor -> VoiceV4Ringing.encrypt(app, plain, armor) },
                deliver = { armor, material -> VoiceV4Ringing.post(app, armor, material, "accept") },
            ).also { sender = it }
            val ok = runCatching { active.send(localEoa, offer, accept, stillValid) }.getOrDefault(false)
            Log.i(TAG, "v4 native accept ok=$ok")
            done(ok)
        }
    }
}
