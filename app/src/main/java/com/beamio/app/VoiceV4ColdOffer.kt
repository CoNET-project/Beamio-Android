package com.beamio.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.beamio.app.embedded.EmbeddedPwaHost
import network.conet.chat.BeamioChatPgpStore
import network.conet.chat.BeamioConetChatCallSignal
import org.json.JSONObject

/**
 * Cold-wake gate. The only check is the embedded proof: the active bundle must be the one this APK
 * bootstrapped from its bundled zip, with its markers present. A missing proof returns null, and the caller falls back to legacy.
 */
internal object VoiceV4PwaCompatibility {
    fun canWake(context: Context): Boolean =
        EmbeddedPwaHost(context).bundleStore.verifyActiveEmbeddedForColdWake() != null
}

/** The call and its original system Answer are held in process memory until the PWA can adopt them. */
internal class VoiceV4ColdOfferSlot {
    enum class Answer { ACCEPTED, DUPLICATE, STALE, NOT_PENDING }

    companion object {
        fun body(offer: JSONObject, account: String): JSONObject = JSONObject().put("proto", 4)
            .put("callId", offer.getString("callId")).put("sessionId", offer.getString("sessionId"))
            .put("peerAddress", offer.getString("from")).put("to", account).put("offer", offer)
    }

    private data class Pending(val body: JSONObject, val deadline: Long, var answered: Boolean = false, var rung: Boolean = false,
                               var kept: Boolean = false)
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

    /**
     * A tapped answer the page never adopted. It is cleared and returned when its window has passed, or when a
     * readable account differs from the offer's `to`. With no account readable and the window still open, nothing changes.
     */
    @Synchronized fun takeUnadoptedAnswer(account: String?, now: Long): JSONObject? {
        val item = pending ?: return null
        if (!item.answered) return null
        val expired = now >= item.deadline
        val otherAccount = account != null && item.body.opt("to") != account
        if (!expired && !otherAccount) return null
        pending = null
        return JSONObject(item.body.toString())
    }

    @Synchronized fun clear(callId: String, sessionId: String): Boolean {
        if (!owns(callId, sessionId)) return false
        pending = null
        return true
    }

    /** An unconfirmed verdict was kept for the tapped answer of this exact call (PLAN-H46 rework item 1). */
    @Synchronized fun markKept(callId: String, sessionId: String) {
        if (answeredFor(callId, sessionId)) pending?.kept = true
    }

    /** True when the held tap of any call is one whose unconfirmed verdict was kept. */
    @Synchronized fun keptNow(): Boolean = pending?.let { it.answered && it.kept } == true

    /** True when this exact call is held and its Answer was tapped (not yet adopted). */
    @Synchronized fun keptFor(callId: String, sessionId: String): Boolean =
        owns(callId, sessionId) && pending?.kept == true

    @Synchronized fun answeredFor(callId: String, sessionId: String): Boolean =
        owns(callId, sessionId) && pending?.answered == true

    /** Releases a tapped answer for this exact call and returns it, so it can be ended locally at once (PLAN-H46 M1). */
    @Synchronized fun takeAnswered(callId: String, sessionId: String): JSONObject? {
        if (!answeredFor(callId, sessionId)) return null
        val item = pending ?: return null
        pending = null
        return JSONObject(item.body.toString())
    }

    /** The held call was reported to the system. Until then the slot keeps it, so the host's takeover cannot silence the ring. */
    @Synchronized fun markRung(callId: String, sessionId: String) {
        if (owns(callId, sessionId)) pending?.rung = true
    }

    /**
     * The host session holds this exact call now. The slot lets it go and returns whether Answer was already tapped here,
     * in one step, so no tap is lost between a read and the release. Null: nothing was released (another call, or a call
     * that has not rung yet).
     */
    @Synchronized fun releaseToHost(callId: String, sessionId: String): Boolean? {
        val item = pending ?: return null
        if (item.body.opt("callId") != callId || item.body.opt("sessionId") != sessionId || !item.rung) return null
        pending = null
        return item.answered
    }

    /** The caller of the held offer, only when both identifiers match exactly (read-only). */
    @Synchronized fun peerFor(callId: String, sessionId: String): String? =
        pending?.body?.takeIf { it.opt("callId") == callId && it.opt("sessionId") == sessionId }
            ?.optString("peerAddress")?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
}

internal object VoiceV4ColdOffer {
    private val slot = VoiceV4ColdOfferSlot()
    private var offers: VoiceOfferDedupeStore? = null
    private val main = Handler(Looper.getMainLooper())
    private val mailbox = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
        Thread(task, "voice-v4-inbox").apply { isDaemon = true }
    }
    private val verdicts = ColdOfferVerdictGate()
    private val handed = HandedCalls()

    /** The app context of the last held offer, for the local ends a verdict may trigger. */
    @Volatile private var appContext: Context? = null

    /**
     * A key verdict from the SDK, before or after this call is held. A non-pass verdict acts on a held offer by
     * [HeldVerdictAction]: not tapped → quiet local end; tapped and mismatched → local end now; tapped and unconfirmed →
     * the tap is kept and the offer's deadline ends it. No frame is sent to the caller on any of these paths.
     */
    fun onKeyVerdict(callId: String, sessionId: String, verdict: String, now: Long = System.currentTimeMillis()) {
        if (!verdicts.record(callId, sessionId, verdict, now)) return
        val app = appContext
        when (HeldVerdictAction.decide(verdict, slot.answeredFor(callId, sessionId), slot.keptFor(callId, sessionId))) {
            HeldVerdictAction.Action.SILENT_END -> {
                // A reported ring is cancelled through its guard (once); an unreported held offer is cleared here.
                val ring = liveRing
                if (ring != null && ring.isFor(callId, sessionId) && ring.isReported()) ring.verdictArrived()
                else if (clear(callId, sessionId) && app != null) BeamioTelecomService.endVoiceV4(app, callId, sessionId)
            }
            HeldVerdictAction.Action.REFUSED_END -> {
                val body = slot.takeAnswered(callId, sessionId)
                if (body != null && app != null) {
                    VoiceV4PreconnectRejects.forget(callId, sessionId)
                    MainActivity.endRefusedAnswer(app, body)
                }
            }
            HeldVerdictAction.Action.KEEP_INTENT -> slot.markKept(callId, sessionId)
            HeldVerdictAction.Action.NONE -> Unit
        }
    }

    /** The ring guard of the offer last reported (or about to be). Only read and written on the main thread and the verdict thread. */
    @Volatile private var liveRing: ColdRingGuard? = null

    /** True while a tapped answer is held whose unconfirmed verdict was kept (read by the deadline path). */
    fun keptAnswerHeld(): Boolean = slot.keptNow()

    /** True while this call's tapped Answer is held here. The window is not closed under it (PLAN-H46 M1). */
    fun isAnsweredHeld(callId: String, sessionId: String): Boolean = slot.answeredFor(callId, sessionId)

    /** The last verdict of this call (pass included), or null when none has arrived. Read by the accept wait. */
    fun verdictOf(callId: String, sessionId: String): String? = verdicts.lastVerdict(callId, sessionId)

    /** True when a pass verdict is the last one recorded for this call. Read by the held-tap deadline path. */
    fun passSeenFor(callId: String, sessionId: String): Boolean =
        verdicts.lastVerdict(callId, sessionId)?.let { ColdOfferVerdictGate.isPass(it) } == true

    /** True when a non-pass verdict is on record for this call, so it must not ring. Read by the host ring path too. */
    fun verdictBlocks(callId: String, sessionId: String, now: Long = System.currentTimeMillis()): Boolean =
        verdicts.blocks(callId, sessionId, now)

    fun observe(context: Context, payload: JSONObject, admission: VoiceV4Admission) {
        val event = payload.optJSONObject("event") ?: return
        if (event.opt("type") != "event:message") return
        val message = event.optJSONObject("payload") ?: return
        if (message.opt("plain") != false) return
        val line = message.opt("line") as? String ?: return
        val signal = BeamioConetChatCallSignal.classify(line) ?: return
        if (signal.kind != "offer") return
        val offer = signal.signalJson?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return
        val outerFrom = message.opt("from") as? String ?: return
        val innerFrom = offer.opt("from") as? String ?: return
        if (offer.opt("proto") != 4 || !VoiceV4Wire.address.matches(innerFrom) || !Regex("0x[0-9a-fA-F]{40}").matches(outerFrom) || outerFrom.lowercase() != innerFrom) return
        observeFetched(context, offer, admission)
    }

    /** Second delivery path: the same armor recovered from the recipient's voice offer index. */
    fun observeFetched(context: Context, verified: JSONObject, admission: VoiceV4Admission) {
        val app = context.applicationContext
        mailbox.execute { retain(app, verified, admission) }
    }

    private fun retain(app: Context, offer: JSONObject, admission: VoiceV4Admission) {
        if (!VoiceV4PwaCompatibility.canWake(app)) return
        appContext = app
        val account = currentAccount(app) ?: return
        val now = System.currentTimeMillis()
        // Order: verify → busy → key (silent via other errors) → relay key check (A1-1).
        val offerError = admission.offerError(offer, account, now)
        if (offerError != null && offerError != RELAY_KEY_CHECK_FAILED) return
        val callId = offer.getString("callId")
        val sessionId = offer.getString("sessionId")
        val signer = offer.getString("from")
        val deadline = minOf(offer.getLong("expiresAt"), offer.getLong("createdAt") + 60_000L)
        if (now >= deadline || MainActivity.ownsVoiceV4(callId, sessionId) ||
            BeamioTelecomService.wasVoiceV4Ended(app, callId, sessionId) ||
            BeamioIncomingPushGate.endPushSeen(callId, sessionId)) return
        if (BeamioTelecomService.hasLiveCall() || BeamioTelecomService.hasRingingCall()) {
            VoiceV4PreconnectRejects.rejectBusy(app, offer, now)
            return
        }
        if (offerError == RELAY_KEY_CHECK_FAILED) {
            // A1-1: no ring, no cache, host sends declined once (I-6), mark local ended.
            VoiceV4PreconnectRejects.declineByUser(app, offer, now)
            BeamioTelecomService.endVoiceV4(app, callId, sessionId)
            return
        }
        if (verdicts.blocks(callId, sessionId, now)) return
        if (!slot.offer(VoiceV4ColdOfferSlot.body(offer, account), deadline) {
            if (BeamioTelecomService.hasLiveCall() || BeamioTelecomService.hasRingingCall()) return@offer false
            val store = offers ?: VoiceOfferDedupeStore(java.io.File(app.filesDir, "voice_v4_offer_dedupe.json"),
                System::currentTimeMillis).also { offers = it }
            store.admitOffer(signer, signer, callId, sessionId, offer.getLong("createdAt"),
                offer.getLong("expiresAt")) is VoiceOfferAdmission.Verdict.Admit
        }) return
        // The user's pre-connect decline is prepared now, kept in memory, and sent only on a user decline.
        VoiceV4PreconnectRejects.presealRinging(app, offer)
        main.post {
            val activeAccount = currentAccount(app)
            if (activeAccount != account) {
                if (!MainActivity.managesVoiceV4(callId, sessionId) && clear(callId, sessionId))
                    BeamioTelecomService.endVoiceV4(app, callId, sessionId)
                return@post
            }
            if (verdicts.blocks(callId, sessionId, System.currentTimeMillis())) {
                // A tapped answer is not dropped here: onKeyVerdict already decided it (PLAN-H46 M1).
                if (!slot.answeredFor(callId, sessionId)) clear(callId, sessionId)
                return@post
            }
            if (slot.canRing(callId, sessionId, activeAccount, System.currentTimeMillis()) &&
                !BeamioTelecomService.wasVoiceV4Ended(app, callId, sessionId) &&
                !BeamioIncomingPushGate.endPushSeen(callId, sessionId)) {
                // The ring decision and its order live in ColdRingGuard: report once when no verdict is on record; a
                // verdict that lands during the report cancels once after it (PLAN-H46 rework item 2).
                val ring = ColdRingGuard(callId, sessionId,
                    blocked = { verdicts.blocks(callId, sessionId, System.currentTimeMillis()) },
                    report = {
                        // The verified signer of this held call. Written after canRing and the ended/push checks.
                        VerifiedCallerRegistry.put(callId, sessionId, signer)
                        BeamioTelecomService.reportIncoming(app, callId, signer, "", sessionId,
                            onRingingEntered = { VoiceV4Ringing.sendIfNeeded(app, offer, admission) })
                        slot.markRung(callId, sessionId)
                    },
                    cancel = { if (clear(callId, sessionId)) BeamioTelecomService.endVoiceV4(app, callId, sessionId) })
                liveRing = ring
                if (!ring.reportIfAllowed()) return@post
                // The verified caller's published keys are needed at accept to exclude its relays: looked up while it rings.
                BeamioAddressPgp.prefetch(signer)
                refreshVerifiedTag(app, callId, sessionId, signer)
                MainActivity.adoptColdVoiceV4()
                MainActivity.requestMailboxWake()
            }
        }
        main.postDelayed({
            // A tapped answer the page never adopted ends at its deadline, locally.
            MainActivity.endExpiredUnadoptedAnswer(app)
            if (!MainActivity.managesVoiceV4(callId, sessionId) && clear(callId, sessionId))
                BeamioTelecomService.endVoiceV4(app, callId, sessionId)
        }, deadline - now)
    }

    /**
     * Once the offer is verified, the caller's exact-address BeamioTag refreshes the banner, the call page and the
     * notification through the existing verified-identity path: showIncomingCallNotification's already-armed branch
     * (IncomingCallActivity.updateShownCaller, IncomingCallOverlay.updateShownCaller, InCall refresh, CallStyle refresh).
     * The lookup runs on the mailbox thread, so ringing is not delayed. A missing tag leaves the address title.
     */
    internal fun refreshVerifiedTag(app: Context, callId: String, sessionId: String, caller: String) {
        mailbox.execute {
            val tag = BeamioCallerAvatarStore.tagFor(app, caller) ?: BeamioVoiceOfferIdentity.fetchExactTag(caller)
            if (tag.isNullOrBlank()) {
                android.util.Log.i("BeamioVoiceCall", "Caller tag MISS")
                return@execute
            }
            main.post {
                val outcome: LateCallerTagOutcome = LateCallerTag.decide(
                    ended = BeamioTelecomService.wasVoiceV4Ended(app, callId, sessionId),
                    pushSeen = BeamioIncomingPushGate.endPushSeen(callId, sessionId),
                    hostHeld = MainActivity.managesVoiceV4(callId, sessionId),
                    coldHeld = owns(callId, sessionId),
                    closed = BeamioTelecomService.isIncomingClosed(callId, sessionId),
                    answered = BeamioTelecomService.isIncomingAnsweredAny(callId, sessionId),
                )
                when (outcome) {
                    LateCallerTagOutcome.RINGING -> {
                        // A late tag re-shows the ring only while no non-pass verdict is on record (PLAN-H46 L1, rework item 2).
                        val shown = ColdRingGuard(callId, sessionId,
                            blocked = { verdicts.blocks(callId, sessionId, System.currentTimeMillis()) },
                            report = {}, cancel = {}).lateTagShown {
                            if (IncomingCallTitle.adoptVerifiedTag(callId, sessionId, tag, true)) {
                                android.util.Log.i("BeamioVoiceCall", "Caller tag HIT")
                                // vc202 F: the verified tag is the title (IncomingCallTitle.forCall), so it is not repeated as a labelled line.
                                BeamioTelecomService.showIncomingCallNotification(app, callId, caller, "", sessionId)
                                InCallActivity.refreshIdentityIfShowing(callId, sessionId, tag = tag, address = caller)
                            } else {
                                android.util.Log.i("BeamioVoiceCall", "Caller tag DROP")
                            }
                        }
                        if (!shown) android.util.Log.i("BeamioVoiceCall", "Caller tag DROP")
                    }
                    LateCallerTagOutcome.ANSWERED -> {
                        // Answered and held: the registry keeps the tag for a page that opens later; the page, if open,
                        // is repainted. No notification and no ring.
                        VerifiedCallerRegistry.putTag(callId, sessionId, tag)
                        android.util.Log.i("BeamioVoiceCall", "Caller tag HIT")
                        InCallActivity.refreshIdentityIfShowing(callId, sessionId, tag = tag, address = caller)
                    }
                    LateCallerTagOutcome.DROP -> android.util.Log.i("BeamioVoiceCall", "Caller tag DROP")
                }
            }
        }
    }

    fun owns(callId: String, sessionId: String) = slot.owns(callId, sessionId)
    fun answer(context: Context, callId: String, sessionId: String) =
        slot.answer(callId, sessionId, currentAccount(context), System.currentTimeMillis(),
            BeamioIncomingPushGate.endPushSeen(callId, sessionId))

    private fun currentAccount(context: Context) = BeamioChatPgpStore.load(context)?.eoa?.trim()?.lowercase()

    /** A tapped answer the page never adopted, cleared and returned (see the slot). The caller ends it locally. */
    fun takeUnadoptedAnswer(account: String?): JSONObject? {
        val taken = slot.takeUnadoptedAnswer(account, System.currentTimeMillis()) ?: return null
        VoiceV4PreconnectRejects.forget(taken.optString("callId"), taken.optString("sessionId"))
        return taken
    }

    fun snapshot(account: String) = slot.snapshot(account, System.currentTimeMillis())?.takeUnless { (body, _) ->
        BeamioIncomingPushGate.endPushSeen(body.getString("callId"), body.getString("sessionId"))
    }
    fun clear(callId: String, sessionId: String): Boolean = slot.clear(callId, sessionId).also { cleared ->
        if (cleared) VoiceV4PreconnectRejects.forget(callId, sessionId)
    }

    /**
     * The host session took this call over: see the slot. The prepared decline stays, because the call is still ringing;
     * it is dropped when the call ends.
     */
    fun releaseToHost(callId: String, sessionId: String): Boolean? =
        slot.releaseToHost(callId, sessionId)?.also { handed.add(callId, sessionId) }

    /** True when this exact call's cold slot was released to the host session (RULING-H46-B1-r3 R1). Read-only. */
    fun handedToHost(callId: String, sessionId: String): Boolean = handed.contains(callId, sessionId)

    /** The verified caller of the cold offer for this exact call, or null. */
    fun peerFor(callId: String, sessionId: String): String? = slot.peerFor(callId, sessionId)

    /** The held cold offer of this exact call while it is not answered (read-only). */
    fun heldOffer(context: Context, callId: String, sessionId: String): JSONObject? {
        val account = currentAccount(context) ?: return null
        val (body, answered) = slot.snapshot(account, System.currentTimeMillis()) ?: return null
        if (answered || body.opt("callId") != callId || body.opt("sessionId") != sessionId) return null
        return body.optJSONObject("offer")
    }

    /** Read-only live-state guard used before a ringing receipt and each retry. */
    fun isRingingUnanswered(context: Context, callId: String, sessionId: String): Boolean {
        val app = context.applicationContext
        val account = currentAccount(app) ?: return false
        val now = System.currentTimeMillis()
        val (body, answered) = slot.snapshot(account, now) ?: return false
        return !answered && body.opt("callId") == callId && body.opt("sessionId") == sessionId &&
            slot.canRing(callId, sessionId, account, now) &&
            !BeamioIncomingPushGate.endPushSeen(callId, sessionId) &&
            !BeamioTelecomService.wasVoiceV4Ended(app, callId, sessionId) &&
            !BeamioTelecomService.isIncomingClosed(callId, sessionId) &&
            !BeamioTelecomService.isIncomingAnsweredAny(callId, sessionId) &&
            BeamioTelecomService.isIncomingRinging(callId, sessionId) &&
            !BeamioNativeBusy.isBusyExcluding(listOf(callId, sessionId))
    }
}
