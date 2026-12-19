package com.beamio.app

import android.content.Context
import network.conet.chat.BeamioChatPgpStore
import network.conet.chat.BeamioSiCipherPost
import network.conet.chat.BeamioSiEndpoint
import network.conet.chat.nativekey.VoiceOfferDecrypt
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/** Recover the user-PGP armor indexed at the recipient's own SI mailbox. */
internal object VoiceV4OfferFetch {
    data class Wake(val callId: String, val sessionId: String, val expiresAt: Long, val calleeEoa: String) {
        companion object {
            fun fromPush(data: Map<String, String>): Wake? =
                Wake(data["callId"]?.trim().orEmpty(), data["sessionId"]?.trim().orEmpty(),
                    BeamioIncomingPushGate.normalizeMs(data["expiresAt"]), data["calleeEoa"]?.trim()?.lowercase().orEmpty())
                    .takeIf {
                        VoiceV4Wire.id.matches(it.callId) && VoiceV4Wire.id.matches(it.sessionId) && it.expiresAt > 0 &&
                            VoiceV4Wire.address.matches(it.calleeEoa)
                    }
        }

        fun live(now: Long) = now < expiresAt && !BeamioIncomingPushGate.endPushSeen(callId, sessionId)
    }

    private val io = Executors.newSingleThreadExecutor { task ->
        Thread(task, "voice-v4-offer-fetch").apply { isDaemon = true }
    }
    private val pending = ConcurrentHashMap.newKeySet<Pair<String, String>>()

    /**
     * FCM payloads carry only wake handles. The legacy ring runs first, at the same call site and thread as before the
     * V4 switch was removed, and never waits for the V4 mailbox fetch. The fetch runs on its own executor and can ring
     * only through the sealed user offer. Same-call duplicate pushes are not fetched twice.
     */
    fun onPush(context: Context, wake: Wake?, legacy: () -> Unit) {
        val app = context.applicationContext
        dispatch(
            wake, legacy,
            fetch = { fetchFromMailbox(app, it) },
            execute = { io.execute(it) },
            owns = { callId, sessionId -> MainActivity.ownsVoiceV4(callId, sessionId) },
            now = System::currentTimeMillis,
        )
    }

    /** JVM seam for [onPush]: the legacy ring is never gated by the fetch result. */
    internal fun dispatch(wake: Wake?, legacy: () -> Unit, fetch: (Wake) -> Boolean,
                          execute: (Runnable) -> Unit, owns: (String, String) -> Boolean, now: () -> Long) {
        legacy()
        if (wake == null) return
        val key = wake.callId to wake.sessionId
        if (!pending.add(key)) return
        execute(Runnable {
            try {
                if (!wake.live(now()) || owns(wake.callId, wake.sessionId)) return@Runnable
                runCatching { fetch(wake) }
            } finally {
                pending.remove(key)
            }
        })
    }

    private fun fetchFromMailbox(app: Context, wake: Wake): Boolean {
        if (!VoiceV4PwaCompatibility.canWake(app)) return false
        val offer = fetchVia(app, wake) ?: return false
        VoiceV4ColdOffer.observeFetched(app, offer, (app as BeamioGuardApplication).voiceV4Admission)
        return true
    }

    /**
     * Host-internal: a held V4 offer after a process restart, fetched only to send the user's decline.
     * It is never observed and never rings. The bound is the offer's own expiry, checked against the response.
     */
    internal fun fetchHeldForDecline(app: Context, callId: String, sessionId: String): JSONObject? {
        val secrets = BeamioChatPgpStore.load(app) ?: return null
        return fetchVia(app, Wake(callId, sessionId, 0L, secrets.eoa.trim().lowercase()))
    }

    /** Mailbox route fetch and verification shared by the ringing path and the decline path. */
    private fun fetchVia(app: Context, wake: Wake): JSONObject? {
        val secrets = BeamioChatPgpStore.load(app) ?: return null
        val eoa = secrets.eoa.trim().lowercase()
        if (eoa != wake.calleeEoa) return null
        val mailboxArmor = BeamioChatPgpStore.publicRouteForCallee(app, eoa) ?: return null
        val mailboxFingerprint = VoicePgpArmorFingerprint.of(mailboxArmor) ?: return null
        BeamioVoiceV3.RelayNodes.attach(app)
        val cachedNodes = BeamioVoiceV3.RelayNodes.all().associateBy { it.ip }
        val entries = BeamioNativeVoiceSignaling.rosterOf(secrets).mapNotNull { node ->
            val ip = BeamioSiCipherPost.normalizeIp(node.ip) ?: return@mapNotNull null
            val host = BeamioSiEndpoint.host(node.domain) ?: return@mapNotNull null
            val armor = node.armoredPublicKey.ifBlank {
                cachedNodes[ip]?.takeIf { BeamioSiEndpoint.host(it.domain) == host }?.armor.orEmpty()
            }
            val fingerprint = VoicePgpArmorFingerprint.of(armor) ?: return@mapNotNull null
            if (fingerprint == mailboxFingerprint) null else node.copy(ip = ip, armoredPublicKey = armor)
        }
        val excluded = BeamioVoiceV3.RelayNodes.ipsOf(mailboxArmor) + setOfNotNull(
            BeamioSiCipherPost.normalizeIp(secrets.mailboxIp),
        )
        // The mailbox's key ID (domain) excludes its other IPs too; the pick warms or probes once, no full-roster fallback.
        val mailboxKeyIds = cachedNodes.values.filter { it.ip in excluded }.map { it.domain.uppercase() }.toSet()
        val entry = BeamioSiCipherPost.getRandomNode(entries.filter { it.domain.uppercase() !in mailboxKeyIds }, excluded)
            ?: return null
        return fetch(wake, entry.domain, entry.armoredPublicKey, mailboxArmor) { armor, now ->
            VoiceOfferDecrypt.decryptVerifiedV4Offer(app, armor, eoa, now)
        }
    }

    /** A wake with no push expiry (expiresAt 0) is a held-offer fetch: only the end push gates it. */
    private fun fresh(wake: Wake, now: Long): Boolean =
        if (wake.expiresAt > 0L) wake.live(now) else !BeamioIncomingPushGate.endPushSeen(wake.callId, wake.sessionId)

    fun fetch(wake: Wake, entryDomain: String, entryArmor: String, mailboxArmor: String,
              connect: (URL) -> HttpURLConnection = VoiceV4RelayHttp::connect,
              verify: (String, Long) -> VoiceOfferDecrypt.V4Result): JSONObject? {
        val now = System.currentTimeMillis()
        if (!fresh(wake, now) || BeamioSiEndpoint.host(entryDomain) == null) return null
        val command = JSONObject().put("command", "voice_offer_fetch").put("callId", wake.callId)
            .put("sessionId", wake.sessionId).put("timestamp", now / 1000L)
        val request = runCatching {
            val mailbox = BeamioNativeRoutePgp.encryptToRoute(mailboxArmor, command.toString())
            BeamioNativeRoutePgp.encryptBinaryToRoute(entryArmor, mailbox.toByteArray(Charsets.UTF_8))
        }.getOrNull() ?: return null
        val response = VoiceV4RelayHttp.postJson(entryDomain, request, connect) ?: return null
        val receivedAt = System.currentTimeMillis()
        val expiry = VoiceV4Wire.uint(response, "expiresAt") ?: return null
        if (!fresh(wake, receivedAt) || response.opt("ok") != true || response.opt("callId") != wake.callId ||
            response.opt("sessionId") != wake.sessionId || (wake.expiresAt > 0L && expiry != wake.expiresAt)) return null
        val armor = VoiceV4Wire.string(response, "offerArmor")?.takeIf { it.length in 1..48_000 } ?: return null
        val verified = verify(armor, receivedAt) as? VoiceOfferDecrypt.V4Result.Verified ?: return null
        val offer = verified.offer
        val deadline = minOf(offer.getLong("expiresAt"), offer.getLong("createdAt") + 60_000L)
        return offer.takeIf { verified.callId == wake.callId && verified.sessionId == wake.sessionId &&
            it.opt("to") == wake.calleeEoa &&
            deadline == expiry && System.currentTimeMillis() < deadline }
    }
}
