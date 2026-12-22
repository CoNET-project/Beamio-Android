package com.beamio.app

import android.content.Context
import android.util.Log
import network.conet.chat.BeamioChatPgpStore
import network.conet.chat.BeamioEntryPool
import network.conet.chat.BeamioSiCipherPost
import org.json.JSONObject

/**
 * B6 §3 and §5.1: the callee picks its two receiving nodes, ev for voice and eV for video, from its own verified node table.
 * Neither the callee's own mailbox nor the caller's mailbox may serve them, and a node must have a single-label domain
 * (uppercase, `^[A-Z0-9](?:[A-Z0-9-]{0,61}[A-Z0-9])?$`). If no node is left, nothing is announced.
 */
internal object VoiceV4CalleeRelays {
    private const val TAG = "BeamioVoiceCall"
    private val relayLabel = Regex("^[A-Z0-9](?:[A-Z0-9-]{0,61}[A-Z0-9])?$")

    private fun norm(value: String) = value.replace("\r", "").trim()

    /**
     * Nodes that are label-valid, not on an excluded IP, not serving an excluded mailbox armor, and not sharing an excluded
     * node's key ID (its domain). A node on another IP with a mailbox's domain is that mailbox too.
     */
    fun eligible(nodes: List<BeamioVoiceV3.Relay>, excludeIps: Set<String>, excludeArmors: List<String>): List<BeamioVoiceV3.Relay> {
        val avoid = excludeArmors.map(::norm).filter { it.isNotEmpty() }.toSet()
        val excludedKeyIds = nodes.filter { it.ip in excludeIps || norm(it.armor) in avoid }
            .map { it.domain.uppercase() }.toSet()
        return nodes.filter {
            relayLabel.matches(it.domain) && it.ip !in excludeIps && norm(it.armor) !in avoid &&
                it.domain.uppercase() !in excludedKeyIds
        }
    }

    /**
     * Two picks from the eligible pool, voice first then video. Each pick takes a warm node first, else one live probe
     * ([BeamioVoiceV3.RelayNodes.liveOne]); null when neither finds a node. Returns **OpenPGP public armors** (`relayArmor`),
     * not domain/keyID labels — AcceptFactory and offer auth sign the armor; Port/listen still resolve keyID via [VoiceV4RelayKeyIds].
     */
    fun choose(nodes: List<BeamioVoiceV3.Relay>, excludeIps: Set<String>, excludeArmors: List<String>,
               warm: Collection<String>): Pair<String, String>? {
        val pool = eligible(nodes, excludeIps, excludeArmors)
        val warmIps = warm.toSet()
        fun pick() = pool.filter { it.ip in warmIps }.randomOrNull() ?: BeamioVoiceV3.RelayNodes.liveOne(pool, excludeIps)
        val voice = pick() ?: return null
        val video = pick() ?: return null
        return voice.armor to video.armor
    }

    /**
     * The native choice for [offer] (callee side). Excludes the callee's own mailbox (IP and armor) and the caller's mailbox
     * (IPs and armor, read from the caller's chain route record). Null when the own route is missing or the caller's route
     * cannot be read, because the caller's mailbox then cannot be excluded. Pair values are **relay armors**.
     */
    fun forOffer(app: Context, offer: JSONObject): Pair<String, String>? =
        CalleePrewarm.take(app, offer) ?: select(app, offer)?.pair

    /**
     * The same selection as [forOffer], run as soon as the incoming offer is verified, before the user answers. The result
     * is kept for at most [PREWARM_MAX_AGE_MS] and reused only if the account and mailbox are unchanged (see [CalleePrewarm.take]).
     */
    fun prewarm(app: Context, offer: JSONObject) {
        val picked = select(app, offer) ?: return
        CalleePrewarm.store(offer, picked, System.currentTimeMillis())
    }

    /** The selection of [forOffer] with its own basis. The exclusion rules, the account re-check and the basis record are unchanged. */
    internal class Selected(val pair: Pair<String, String>, val ownIps: Set<String>, val mailboxIp: String?, val account: String)

    private fun select(app: Context, offer: JSONObject): Selected? {
        fun reject(category: String): Nothing? {
            VoiceV4DiagLog.line("voiceV4 relays rejected class=$category")
            CallOwnBasis.clear(offer.optString("callId"))
            return null
        }
        return try {
            BeamioVoiceV3.RelayNodes.attach(app)
            // Callee route comes only from the group route of the verified "to" account (no legacy fallback).
            val account = offer.optString("to")
            val canonical = account.trim().lowercase()
            // S4: the store is read once before selection, and once more after it as the fail-closed check (two reads in all).
            // No non-decrypting source of the mailbox and account was found, so the post-selection re-read is kept.
            val bound = BeamioChatPgpStore.load(app) ?: return reject("STORE_MISSING")
            val mailbox = bound.mailboxIp
            if (bound.eoa.trim().lowercase() != canonical) return reject("ACCOUNT_BOUND")
            val calleeRoute = BeamioChatPgpStore.publicRouteForCallee(app, account) ?: return reject("GROUP_MISSING")
            // PLAN-H46-r4: the accept path's chain read is capped at 8 s in total (dial table 3.5/1.5/3.0), not 12 s.
            val acceptDeadline = BeamioAddressPgp.newDeadline(AddressPgpRpcPolicy.Kind.DIAL)
            val callerRoute = BeamioAddressPgp.searchKeyWithin(offer.optString("from"), AddressPgpRpcPolicy.Kind.DIAL, acceptDeadline)
                ?.routePublicKeyArmored.orEmpty()
            if (callerRoute.isBlank()) return reject("PEER_MISSING")
            val nodes = BeamioVoiceV3.RelayNodes.all()
            // Own basis: the table IPs serving the callee route plus the stored own address when valid (the set selectFor excludes).
            // Empty means no basis: refuse here, so a pick is never announced that the listen entry cannot resolve.
            val ownIps = ownBasisIps(nodes, calleeRoute, mailbox)
            if (ownIps.isEmpty()) return reject("NO_BASIS")
            val selected = selectFor(nodes, calleeRoute, callerRoute, mailbox, BeamioEntryPool.warmIps())
                ?: return reject("SELECTION_MISSING")
            // Fail closed: one re-read after selection must show the same mailbox and the same current account.
            val after = BeamioChatPgpStore.load(app) ?: return reject("STORE_MISSING_P3")
            if (after.mailboxIp != mailbox) return reject("MAILBOX_P3")
            if (after.eoa.trim().lowercase() != canonical || offer.optString("to") != account) return reject("ACCOUNT_P3")
            CallOwnBasis.recordBasis(offer.optString("callId"), canonical, ownIps)
            Log.i(TAG, "voiceV4 enum relays result=selected")
            Selected(selected, ownIps, mailbox, canonical)
        } catch (e: Exception) {
            reject("THROW")
        }
    }

    /**
     * Caller-side picks for offer `cv`/`cV` (same exclusion rules as [forOffer], peer = callee).
     * Pair values are **relay armors**.
     */
    fun forCaller(app: Context, callerEoa: String, calleeEoa: String): Pair<String, String>? {
        BeamioVoiceV3.RelayNodes.attach(app)
        val ownRoute = BeamioChatPgpStore.publicRouteForCallee(app, callerEoa.trim().lowercase())
        ?: run { Log.i(TAG, "voiceV4 enum offerSub cause=route_own_missing"); return null }
        val secrets = BeamioChatPgpStore.load(app) ?: return null
        // PLAN-H46 CONFIRM-r3 item 1: this dial's 8 s deadline starts here and is shared with the listen wait (until the call ends).
        val dialDeadline = VoiceV4DialDeadlineRegistry.shared.start(calleeEoa)
        val calleeKeys = BeamioAddressPgp.searchKeyWithin(calleeEoa, AddressPgpRpcPolicy.Kind.DIAL, dialDeadline)
        // PLAN-H46 M4: the mailbox this dial looked up travels with the call, so the listen does not need the cache later.
        calleeKeys?.let { VoiceV4DialDeadlineRegistry.shared.rememberMailbox(calleeEoa, it) }
        val calleeRoute = calleeKeys?.routePublicKeyArmored.orEmpty()
        if (calleeRoute.isBlank()) {
            Log.i(TAG, "voiceV4 enum offerSub cause=callee_route_missing")
            return null
        }
        return selectFor(BeamioVoiceV3.RelayNodes.all(), ownRoute, calleeRoute, secrets.mailboxIp,
            BeamioEntryPool.warmIps())
        ?: run { Log.i(TAG, "voiceV4 enum offerSub cause=selection_missing"); null }
    }

    /** A pre-selected pair is used at accept for at most this long (the existing health validity window, unchanged). */
    private const val PREWARM_MAX_AGE_MS = 90_000L

    /**
     * The same pick as [forOffer] with no Context: [nodes] is the callee's verified node table, [ownRoute] and [callerRoute]
     * are the two mailboxes' route armors, [mailboxIp] is the callee's own mailbox IP. The IP sets are read from [nodes]
     * with the same rule as BeamioVoiceV3.RelayNodes.ipsOf.
     */
    internal fun selectFor(nodes: List<BeamioVoiceV3.Relay>, ownRoute: String, callerRoute: String, mailboxIp: String?,
                           warm: Collection<String>): Pair<String, String>? {
        val excludeIps = ipsOfRoute(nodes, ownRoute) + ipsOfRoute(nodes, callerRoute) +
            setOfNotNull(BeamioSiCipherPost.normalizeIp(mailboxIp))
        return choose(nodes, excludeIps, listOf(ownRoute, callerRoute), warm)
    }

    /**
     * The callee's pre-selected relays of one incoming call. Kept in memory only, dropped with the call's basis, and used at
     * accept only while the account and the mailbox are unchanged and the relays are still in the node table (max 90 s).
     */
    object CalleePrewarm {
        private class Entry(val pair: Pair<String, String>, val ownIps: Set<String>, val mailboxIp: String?,
                            val account: String, val storedAtMs: Long)
        private val byCall = java.util.concurrent.ConcurrentHashMap<String, Entry>()

        internal fun store(offer: JSONObject, picked: Selected, nowMs: Long) {
            val callId = offer.optString("callId")
            if (callId.isEmpty()) return
            byCall[callId] = Entry(picked.pair, picked.ownIps, picked.mailboxIp, picked.account, nowMs)
        }

        /** The pre-selected pair when it is still valid for this offer; null otherwise (the caller then selects again). */
        internal fun take(app: Context, offer: JSONObject): Pair<String, String>? = takeWith(offer, System.currentTimeMillis(),
            { BeamioChatPgpStore.load(app)?.let { it.eoa to it.mailboxIp } },
            { BeamioVoiceV3.RelayNodes.all().map { it.armor }.toSet() })

        /**
         * The reuse rules, with the store read and the node table read passed in. Any failed check drops the entry, so the
         * caller selects again: the age is within [PREWARM_MAX_AGE_MS], the account and the store's mailbox are unchanged, and
         * both armors are still listed in the node table.
         */
        internal fun takeWith(offer: JSONObject, nowMs: Long, store: () -> Pair<String, String?>?,
                              listedArmors: () -> Set<String>): Pair<String, String>? {
            val callId = offer.optString("callId")
            if (callId.isEmpty()) return null
            val entry = byCall.remove(callId) ?: return null
            if (nowMs - entry.storedAtMs !in 0..PREWARM_MAX_AGE_MS) return null
            val account = offer.optString("to").trim().lowercase()
            if (entry.account != account) return null
            val (eoa, mailbox) = store() ?: return null
            if (eoa.trim().lowercase() != account || mailbox != entry.mailboxIp) return null
            val listed = listedArmors().map { it.replace("\r", "").trim() }.toSet()
            if (entry.pair.first.replace("\r", "").trim() !in listed || entry.pair.second.replace("\r", "").trim() !in listed) return null
            CallOwnBasis.recordBasis(callId, account, entry.ownIps)
            byCall[callId] = entry
            return entry.pair
        }

        fun clear(callId: String) {
            if (callId.isEmpty()) return
            byCall.remove(callId)
        }
    }

    /**
     * Same-call own basis for a callee call, recorded by forOffer after selection passes and bound to the canonical account.
     * The transport reads it for its own callId. The entry is removed when the call ends or is refused, so nothing of a
     * finished call stays in the process. In memory only; no values are logged.
     */
    object CallOwnBasis {
        private class Entry(val account: String, val ownIps: Set<String>)
        private val byCall = java.util.concurrent.ConcurrentHashMap<String, Entry>()

        fun recordBasis(callId: String, account: String, ownIps: Set<String>) {
            if (callId.isEmpty()) return
            byCall[callId] = Entry(account, ownIps)
        }

        /** The recorded own IPs for this call and account; null when there is no entry or the account differs. */
        fun basisFor(callId: String, account: String): Set<String>? {
            if (callId.isEmpty()) return null
            val entry = byCall[callId] ?: return null
            return if (entry.account == account) entry.ownIps else null
        }

        /** Removes this call's entry when the call ends or is refused. Repeated clears are harmless. */
        fun clear(callId: String) {
            if (callId.isEmpty()) return
            byCall.remove(callId)
            CalleePrewarm.clear(callId)
        }
    }

    /**
     * Callee identity of a transport, fixed once at its construction. The callee's accept is signed with the local account as
     * its from (VoiceV4AcceptFactory), and the caller verifies from equals the offer's to (VoiceV4Wire.verifyAccept), so for a
     * callee the payer (accept from) equals the local account; for a caller it is the peer.
     */
    internal fun isCalleeTransport(payer: String, account: String): Boolean {
        val canonicalPayer = payer.trim().lowercase()
        return canonicalPayer.isNotEmpty() && canonicalPayer == account.trim().lowercase()
    }

    /**
     * The own basis an exclusion uses. A callee takes only [callBasis], the same-call record, and refuses when it is null
     * or empty. A caller takes only [callerBasis], the set from the current account's group route, and refuses when it is
     * null or empty.
     */
    internal fun ownBasis(callee: Boolean, callBasis: Set<String>?, callerBasis: Set<String>?): Set<String>? =
        (if (callee) callBasis else callerBasis)?.takeIf { it.isNotEmpty() }

    /** The own basis on either side: the table IPs serving [ownRoute] plus the stored own address when it is valid. */
    internal fun ownBasisIps(nodes: List<BeamioVoiceV3.Relay>, ownRoute: String, mailboxIp: String?): Set<String> =
        ipsOfRoute(nodes, ownRoute) + setOfNotNull(BeamioSiCipherPost.normalizeIp(mailboxIp))

    /** The IPs of the table nodes that serve [routeArmor]; empty for a blank armor. */
    private fun ipsOfRoute(nodes: List<BeamioVoiceV3.Relay>, routeArmor: String): Set<String> {
        val want = norm(routeArmor)
        if (want.isEmpty()) return emptySet()
        return nodes.filter { norm(it.armor) == want }.map { it.ip }.toSet()
    }
}
