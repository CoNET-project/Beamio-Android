package com.beamio.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.beamio.app.embedded.EmbeddedPwaHost
import network.conet.chat.BeamioChatPgpStore
import network.conet.chat.BeamioConetChatCallSignal
import org.json.JSONObject

/** Require the manifest bit bound to the verified ZIP. r6 and r7 share a source version. */
internal object VoiceV4PwaCompatibility {
    const val CAPABILITY = "voice.v4.native-answer-generation"

    fun supports(activeSha: String?, manifestSha: String = BuildConfig.PWA_CAPABILITIES_ZIP_SHA256,
                 capabilities: String = BuildConfig.PWA_CAPABILITIES): Boolean =
        activeSha != null && manifestSha.matches(Regex("^[0-9a-f]{64}$")) && activeSha == manifestSha &&
            CAPABILITY in capabilities.split(',')

    fun canWake(context: Context): Boolean {
        if (!supports(BuildConfig.PWA_ZIP_SHA256)) return false
        return supports(EmbeddedPwaHost(context).bundleStore.verifyActiveEmbeddedForColdWake())
    }
}

/** Verified SDK inbox delivery and the original system Answer, held in process memory only. */
internal object VoiceV4ColdOffer {
    private data class Pending(val body: JSONObject, val deadline: Long, var answered: Boolean = false)
    private var pending: Pending? = null
    private var offers: VoiceOfferDedupeStore? = null
    private val main = Handler(Looper.getMainLooper())
    private val mailbox = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
        Thread(task, "voice-v4-inbox").apply { isDaemon = true }
    }

    fun observe(context: Context, payload: JSONObject) {
        val event = payload.optJSONObject("event") ?: return
        if (event.opt("type") != "event:message") return
        val message = event.optJSONObject("payload") ?: return
        if (message.opt("plain") != false) return
        val line = message.opt("line") as? String ?: return
        val signal = BeamioConetChatCallSignal.classify(line) ?: return
        if (signal.kind != "offer") return
        val offer = signal.signalJson?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return
        if (offer.opt("proto") != 4 || message.opt("from") != offer.opt("from")) return
        val app = context.applicationContext
        mailbox.execute { retain(app, offer) }
    }

    private fun retain(app: Context, offer: JSONObject) {
        if (!VoiceV4PwaCompatibility.canWake(app)) return
        val account = BeamioChatPgpStore.load(app)?.eoa?.trim()?.lowercase() ?: return
        val now = System.currentTimeMillis()
        if (VoiceV4Admission.offerError(offer, account, now) != null) return
        val callId = offer.getString("callId")
        val sessionId = offer.getString("sessionId")
        val signer = offer.getString("from")
        val deadline = minOf(offer.getLong("expiresAt"), offer.getLong("createdAt") + 60_000L)
        if (now >= deadline || MainActivity.ownsVoiceV4(callId, sessionId)) return
        val body = JSONObject().put("proto", 4).put("callId", callId).put("sessionId", sessionId)
            .put("peerAddress", signer).put("to", account).put("offer", offer)
        synchronized(this) {
            if (pending != null || BeamioTelecomService.hasLiveCall() || BeamioTelecomService.hasRingingCall()) return
            val store = offers ?: VoiceOfferDedupeStore(java.io.File(app.filesDir, "voice_v4_offer_dedupe.json"),
                System::currentTimeMillis).also { offers = it }
            if (store.admitOffer(signer, signer, callId, sessionId, offer.getLong("createdAt"),
                    offer.getLong("expiresAt")) !is VoiceOfferAdmission.Verdict.Admit) return
            pending = Pending(body, deadline)
        }
        main.post {
            if (owns(callId, sessionId)) {
                BeamioTelecomService.reportIncoming(app, callId, signer, "", sessionId)
                MainActivity.requestMailboxWake()
            }
        }
        main.postDelayed({
            if (!MainActivity.managesVoiceV4(callId, sessionId) && clear(callId, sessionId))
                BeamioTelecomService.endVoiceV4(app, callId, sessionId)
        }, deadline - now)
    }

    @Synchronized fun owns(callId: String, sessionId: String): Boolean =
        pending?.body?.let { it.opt("sessionId") == sessionId &&
            (it.opt("callId") == callId || it.opt("sessionId") == callId) } == true

    @Synchronized fun answer(callId: String, sessionId: String): Boolean {
        val item = pending ?: return false
        if (!owns(callId, sessionId) || System.currentTimeMillis() >= item.deadline) return false
        item.answered = true
        return true
    }

    @Synchronized fun snapshot(account: String): Pair<JSONObject, Boolean>? = pending?.takeIf {
        it.body.opt("to") == account && System.currentTimeMillis() < it.deadline
    }?.let { JSONObject(it.body.toString()) to it.answered }

    @Synchronized fun clear(callId: String, sessionId: String): Boolean {
        if (!owns(callId, sessionId)) return false
        pending = null
        return true
    }
}
