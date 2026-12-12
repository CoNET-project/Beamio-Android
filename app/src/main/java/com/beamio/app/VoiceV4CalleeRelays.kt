package com.beamio.app

import android.content.Context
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
        BeamioVoiceV3.RelayNodes.attach(app)
        val secrets = BeamioChatPgpStore.load(app) ?: return null
        if (!secrets.hasRoutePublic) return null
        val callerRoute = BeamioAddressPgp.searchKey(offer.optString("from"))?.routePublicKeyArmored.orEmpty()
        if (callerRoute.isBlank()) return null
        return selectFor(BeamioVoiceV3.RelayNodes.all(), secrets.routePublicKeyArmor, callerRoute, secrets.mailboxIp,
            BeamioEntryPool.warmIps())
    }

    /**
     * Caller-side picks for offer `cv`/`cV` (same exclusion rules as [forOffer], peer = callee).
     * Pair values are **relay armors**.
     */
    fun forCaller(app: Context, callerEoa: String, calleeEoa: String): Pair<String, String>? {
        BeamioVoiceV3.RelayNodes.attach(app)
        val secrets = BeamioChatPgpStore.load(app) ?: return null
        if (!secrets.hasRoutePublic) return null
        val calleeRoute = BeamioAddressPgp.searchKey(calleeEoa)?.routePublicKeyArmored.orEmpty()
        if (calleeRoute.isBlank()) return null
        return selectFor(BeamioVoiceV3.RelayNodes.all(), secrets.routePublicKeyArmor, calleeRoute, secrets.mailboxIp,
            BeamioEntryPool.warmIps())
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

    /** The IPs of the table nodes that serve [routeArmor]; empty for a blank armor. */
    private fun ipsOfRoute(nodes: List<BeamioVoiceV3.Relay>, routeArmor: String): Set<String> {
        val want = norm(routeArmor)
        if (want.isEmpty()) return emptySet()
        return nodes.filter { norm(it.armor) == want }.map { it.ip }.toSet()
    }
}
