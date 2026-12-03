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

    /** FCM payloads carry only wake handles. Only the sealed user offer can authorize ringing. */
    fun onPush(context: Context, wake: Wake?, legacy: () -> Unit) {
        if (wake == null || !VoiceV4PwaCompatibility.supports(BuildConfig.PWA_ZIP_SHA256)) {
            legacy()
            return
        }
        val app = context.applicationContext
        val key = wake.callId to wake.sessionId
        if (!pending.add(key)) return
        io.execute {
            try {
                if (!wake.live(System.currentTimeMillis()) || MainActivity.ownsVoiceV4(wake.callId, wake.sessionId))
                    return@execute
                val found = runCatching { fetchFromMailbox(app, wake) }.getOrDefault(false)
                if (!found && wake.live(System.currentTimeMillis()) &&
                    !MainActivity.ownsVoiceV4(wake.callId, wake.sessionId)) legacy()
            } finally {
                pending.remove(key)
            }
        }
    }

    private fun fetchFromMailbox(app: Context, wake: Wake): Boolean {
        if (!VoiceV4PwaCompatibility.canWake(app)) return false
        val secrets = BeamioChatPgpStore.load(app) ?: return false
        val eoa = secrets.eoa.trim().lowercase()
        if (eoa != wake.calleeEoa || !secrets.hasRoutePublic) return false
        val mailboxArmor = secrets.routePublicKeyArmor
        val mailboxFingerprint = VoicePgpArmorFingerprint.of(mailboxArmor) ?: return false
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
        val entry = BeamioSiCipherPost.getRandomNode(entries, excluded) ?: return false
        val offer = fetch(wake, entry.domain, entry.armoredPublicKey, mailboxArmor) { armor, now ->
            VoiceOfferDecrypt.decryptVerifiedV4Offer(app, armor, eoa, now)
        } ?: return false
        VoiceV4ColdOffer.observeFetched(app, offer)
        return true
    }

    fun fetch(wake: Wake, entryDomain: String, entryArmor: String, mailboxArmor: String,
              connect: (URL) -> HttpURLConnection = VoiceV4RelayHttp::connect,
              verify: (String, Long) -> VoiceOfferDecrypt.V4Result): JSONObject? {
        val now = System.currentTimeMillis()
        if (!wake.live(now) || BeamioSiEndpoint.host(entryDomain) == null) return null
        val command = JSONObject().put("command", "voice_offer_fetch").put("callId", wake.callId)
            .put("sessionId", wake.sessionId).put("timestamp", now / 1000L)
        val request = runCatching {
            val mailbox = BeamioNativeRoutePgp.encryptToRoute(mailboxArmor, command.toString())
            BeamioNativeRoutePgp.encryptBinaryToRoute(entryArmor, mailbox.toByteArray(Charsets.UTF_8))
        }.getOrNull() ?: return null
        val response = VoiceV4RelayHttp.postJson(entryDomain, request, connect) ?: return null
        val receivedAt = System.currentTimeMillis()
        val expiry = VoiceV4Wire.uint(response, "expiresAt") ?: return null
        if (!wake.live(receivedAt) || response.opt("ok") != true || response.opt("callId") != wake.callId ||
            response.opt("sessionId") != wake.sessionId || expiry != wake.expiresAt) return null
        val armor = VoiceV4Wire.string(response, "offerArmor")?.takeIf { it.length in 1..48_000 } ?: return null
        val verified = verify(armor, receivedAt) as? VoiceOfferDecrypt.V4Result.Verified ?: return null
        val offer = verified.offer
        val deadline = minOf(offer.getLong("expiresAt"), offer.getLong("createdAt") + 60_000L)
        return offer.takeIf { verified.callId == wake.callId && verified.sessionId == wake.sessionId &&
            it.opt("to") == wake.calleeEoa &&
            deadline == expiry && System.currentTimeMillis() < deadline }
    }
}
