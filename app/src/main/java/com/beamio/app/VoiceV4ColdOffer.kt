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

/** The call and its original system Answer are held in process memory until the PWA can adopt them. */
internal class VoiceV4ColdOfferSlot {
    enum class Answer { ACCEPTED, DUPLICATE, STALE, NOT_PENDING }

    companion object {
        fun body(offer: JSONObject, account: String): JSONObject = JSONObject().put("proto", 4)
            .put("callId", offer.getString("callId")).put("sessionId", offer.getString("sessionId"))
            .put("peerAddress", offer.getString("from")).put("to", account).put("offer", offer)
    }

    private data class Pending(val body: JSONObject, val deadline: Long, var answered: Boolean = false)
    private var pending: Pending? = null

    @Synchronized fun offer(body: JSONObject, deadline: Long, admit: () -> Boolean): Boolean {
        if (pending != null || !admit()) return false
        pending = Pending(body, deadline)
        return true
    }

    @Synchronized fun owns(callId: String, sessionId: String): Boolean =
        pending?.body?.let { it.opt("sessionId") == sessionId &&
            (it.opt("callId") == callId || it.opt("sessionId") == callId) } == true

    @Synchronized fun canRing(callId: String, sessionId: String, account: String?, now: Long): Boolean {
        val item = pending ?: return false
        return owns(callId, sessionId) && item.live(account, now) && !item.answered
    }

    @Synchronized fun answer(callId: String, sessionId: String, account: String?, now: Long, ended: Boolean): Answer {
        val item = pending ?: return Answer.NOT_PENDING
        if (!owns(callId, sessionId)) return Answer.NOT_PENDING
        if (ended || !item.live(account, now)) return Answer.STALE
        if (item.answered) return Answer.DUPLICATE
        item.answered = true
        return Answer.ACCEPTED
    }

    private fun Pending.live(account: String?, now: Long): Boolean =
        account != null && body.opt("to") == account && now < deadline

    @Synchronized fun snapshot(account: String, now: Long): Pair<JSONObject, Boolean>? = pending?.takeIf {
        it.live(account, now)
    }?.let { JSONObject(it.body.toString()) to it.answered }

    @Synchronized fun clear(callId: String, sessionId: String): Boolean {
        if (!owns(callId, sessionId)) return false
        pending = null
        return true
    }
}

internal object VoiceV4ColdOffer {
    private val slot = VoiceV4ColdOfferSlot()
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
        observeFetched(context, offer)
    }

    /** Second delivery path: the same armor recovered from the recipient's voice offer index. */
    fun observeFetched(context: Context, verified: JSONObject) {
        val app = context.applicationContext
        mailbox.execute { retain(app, verified) }
    }

    private fun retain(app: Context, offer: JSONObject) {
        if (!VoiceV4PwaCompatibility.canWake(app)) return
        val account = currentAccount(app) ?: return
        val now = System.currentTimeMillis()
        if (VoiceV4Admission.offerError(offer, account, now) != null) return
        val callId = offer.getString("callId")
        val sessionId = offer.getString("sessionId")
        val signer = offer.getString("from")
        val deadline = minOf(offer.getLong("expiresAt"), offer.getLong("createdAt") + 60_000L)
        if (now >= deadline || MainActivity.ownsVoiceV4(callId, sessionId) ||
            BeamioTelecomService.wasVoiceV4Ended(app, callId, sessionId) ||
            BeamioIncomingPushGate.endPushSeen(callId, sessionId)) return
        if (!slot.offer(VoiceV4ColdOfferSlot.body(offer, account), deadline) {
            if (BeamioTelecomService.hasLiveCall() || BeamioTelecomService.hasRingingCall()) return@offer false
            val store = offers ?: VoiceOfferDedupeStore(java.io.File(app.filesDir, "voice_v4_offer_dedupe.json"),
                System::currentTimeMillis).also { offers = it }
            store.admitOffer(signer, signer, callId, sessionId, offer.getLong("createdAt"),
                offer.getLong("expiresAt")) is VoiceOfferAdmission.Verdict.Admit
        }) return
        main.post {
            val activeAccount = currentAccount(app)
            if (activeAccount != account) {
                if (!MainActivity.managesVoiceV4(callId, sessionId) && clear(callId, sessionId))
                    BeamioTelecomService.endVoiceV4(app, callId, sessionId)
                return@post
            }
            if (slot.canRing(callId, sessionId, activeAccount, System.currentTimeMillis()) &&
                !BeamioTelecomService.wasVoiceV4Ended(app, callId, sessionId) &&
                !BeamioIncomingPushGate.endPushSeen(callId, sessionId)) {
                BeamioTelecomService.reportIncoming(app, callId, signer, "", sessionId)
                MainActivity.adoptColdVoiceV4()
                MainActivity.requestMailboxWake()
            }
        }
        main.postDelayed({
            if (!MainActivity.managesVoiceV4(callId, sessionId) && clear(callId, sessionId))
                BeamioTelecomService.endVoiceV4(app, callId, sessionId)
        }, deadline - now)
    }

    fun owns(callId: String, sessionId: String) = slot.owns(callId, sessionId)
    fun answer(context: Context, callId: String, sessionId: String) =
        slot.answer(callId, sessionId, currentAccount(context), System.currentTimeMillis(),
            BeamioIncomingPushGate.endPushSeen(callId, sessionId))

    private fun currentAccount(context: Context) = BeamioChatPgpStore.load(context)?.eoa?.trim()?.lowercase()

    fun snapshot(account: String) = slot.snapshot(account, System.currentTimeMillis())?.takeUnless { (body, _) ->
        BeamioIncomingPushGate.endPushSeen(body.getString("callId"), body.getString("sessionId"))
    }
    fun clear(callId: String, sessionId: String) = slot.clear(callId, sessionId)
}
