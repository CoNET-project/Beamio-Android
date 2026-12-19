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

    /** Nodes that are label-valid, not on an excluded IP, and not serving an excluded mailbox armor. */
    fun eligible(nodes: List<BeamioVoiceV3.Relay>, excludeIps: Set<String>, excludeArmors: List<String>): List<BeamioVoiceV3.Relay> {
        val avoid = excludeArmors.map(::norm).filter { it.isNotEmpty() }.toSet()
        return nodes.filter { relayLabel.matches(it.domain) && it.ip !in excludeIps && norm(it.armor) !in avoid }
    }

    /**
     * Two picks from the eligible pool, voice first then video, warm nodes preferred. Null when the pool is empty.
     * Returns **OpenPGP public armors** (B6 `relayArmor`), not domain/keyID labels — AcceptFactory and offer auth
     * sign the armor; Port/listen still resolve keyID via [VoiceV4RelayKeyIds].
     */
    fun choose(nodes: List<BeamioVoiceV3.Relay>, excludeIps: Set<String>, excludeArmors: List<String>,
               warm: Collection<String>): Pair<String, String>? {
        val pool = eligible(nodes, excludeIps, excludeArmors)
        fun pick() = pool.filter { it.ip in warm }.randomOrNull() ?: pool.randomOrNull()
        val voice = pick() ?: return null
        val video = pick() ?: return null
        return voice.armor to video.armor
    }

    /**
     * The native choice for [offer] (callee side). Excludes the callee's own mailbox (IP and armor) and the caller's mailbox
     * (IPs and armor, read from the caller's chain route record). Null when the own route is missing or the caller's route
     * cannot be read, because the caller's mailbox then cannot be excluded. Pair values are **relay armors**.
     */
    fun forOffer(app: Context, offer: JSONObject): Pair<String, String>? {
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
            val bound = BeamioChatPgpStore.load(app) ?: return reject("STORE_MISSING")
            val mailbox = bound.mailboxIp
            // Fail closed: the original mailbox and the original active account must be unchanged around every step.
            fun mailboxUnchanged(): Boolean = BeamioChatPgpStore.load(app)?.mailboxIp == mailbox
            fun accountUnchanged(): Boolean =
                offer.optString("to") == account &&
                    BeamioChatPgpStore.load(app)?.eoa?.trim()?.lowercase() == canonical
            if (bound.eoa.trim().lowercase() != canonical) return reject("ACCOUNT_BOUND")
            if (!mailboxUnchanged()) return reject("MAILBOX_P1")
            if (!accountUnchanged()) return reject("ACCOUNT_P1")
            val calleeRoute = BeamioChatPgpStore.publicRouteForCallee(app, account) ?: return reject("GROUP_MISSING")
            val callerRoute = BeamioAddressPgp.searchKey(offer.optString("from"))?.routePublicKeyArmored.orEmpty()
            if (callerRoute.isBlank()) return reject("PEER_MISSING")
            if (!mailboxUnchanged()) return reject("MAILBOX_P2")
            if (!accountUnchanged()) return reject("ACCOUNT_P2")
            val nodes = BeamioVoiceV3.RelayNodes.all()
            // Own basis: the table IPs serving the callee route plus the stored own address when valid (the set selectFor excludes).
            // Empty means no basis: refuse here, so a pick is never announced that the listen entry cannot resolve.
            val ownIps = ownBasisIps(nodes, calleeRoute, mailbox)
            if (ownIps.isEmpty()) return reject("NO_BASIS")
            val selected = selectFor(nodes, calleeRoute, callerRoute, mailbox, BeamioEntryPool.warmIps())
                ?: return reject("SELECTION_MISSING")
            if (!mailboxUnchanged()) return reject("MAILBOX_P3")
            if (!accountUnchanged()) return reject("ACCOUNT_P3")
            CallOwnBasis.recordBasis(offer.optString("callId"), canonical, ownIps)
            selected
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
        val calleeRoute = BeamioAddressPgp.searchKey(calleeEoa)?.routePublicKeyArmored.orEmpty()
        if (calleeRoute.isBlank()) {
            Log.i(TAG, "voiceV4 enum offerSub cause=callee_route_missing")
            return null
        }
        return selectFor(BeamioVoiceV3.RelayNodes.all(), ownRoute, calleeRoute, secrets.mailboxIp,
            BeamioEntryPool.warmIps())
        ?: run { Log.i(TAG, "voiceV4 enum offerSub cause=selection_missing"); null }
    }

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
