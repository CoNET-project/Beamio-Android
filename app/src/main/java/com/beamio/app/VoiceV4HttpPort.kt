package com.beamio.app

import android.content.Context
import network.conet.chat.BeamioChatPgpStore
import network.conet.chat.BeamioSiCipherPost
import network.conet.chat.BeamioSiEndpoint
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/** SI's existing HTTP /post and paid v:3 SSE are the only V4 transport. */
internal class VoiceV4HttpPort(
    private val payer: String,
    private val routing: Routing,
    private val onMedia: (Int, ByteArray) -> Unit,
    private val onActive: () -> Unit,
    private val onTerminal: (String) -> Unit,
) : VoiceV4CallRuntime.Port {
    interface Routing {
        fun candidates(): List<BeamioVoiceV3.Relay>
        fun entry(relay: BeamioVoiceV3.Relay): BeamioVoiceV3.Relay?
        fun tempSig(sid: String, text: String): String?
        fun forget(sid: String)
        fun timestampSeconds(): Long = System.currentTimeMillis() / 1_000L
        fun connect(approved: URL): HttpURLConnection = VoiceV4RelayHttp.connect(approved)
    }

    constructor(context: Context, account: String, peer: String, payer: String,
                onMedia: (Int, ByteArray) -> Unit, onActive: () -> Unit, onTerminal: (String) -> Unit) :
        this(payer, AndroidRouting(context.applicationContext, account, peer), onMedia, onActive, onTerminal)

    private val closed = AtomicBoolean(false)
    private val handles = HashMap<String, VoiceV4RelayHttp.ListenHandle>()
    private val workers = HashMap<String, Thread>()
    private val ownSids = HashSet<String>()

    private var chosenListener: BeamioVoiceV3.Relay? = null
    private data class Route(val relay: BeamioVoiceV3.Relay, val entry: BeamioVoiceV3.Relay)
    private val routes = java.util.concurrent.ConcurrentHashMap<String, Route>()

    override fun listen(sid: String, channel: JSONObject, pay: JSONObject,
                        onReady: () -> Unit, onBlob: (ByteArray) -> Unit): Boolean {
        if (closed.get()) return false
        synchronized(this) {
            if (closed.get() || sid in workers) return false
            ownSids.add(sid)
            val handle = VoiceV4RelayHttp.ListenHandle()
            handles[sid] = handle
            workers[sid] = Thread({ listenLoop(sid, JSONObject(channel.toString()), JSONObject(pay.toString()),
                handle, onReady, onBlob) }, "voice-v4-sse-${sid.take(6)}").also { it.start() }
        }
        return true
    }

    private fun listenLoop(sid: String, channel: JSONObject, pay: JSONObject,
                           handle: VoiceV4RelayHttp.ListenHandle, onReady: () -> Unit,
                           onBlob: (ByteArray) -> Unit) {
        var delay = 1_000L
        var previous: BeamioVoiceV3.Relay? = null
        while (!closed.get() && handle.isLive()) {
            val pool = routing.candidates()
            val relay = synchronized(this) {
                val target = chosenListener?.takeIf { it in pool && it != previous }
                    ?: pool.filter { it != previous }.randomOrNull() ?: pool.firstOrNull()
                chosenListener = target
                target
            }
            if (relay != null) {
                val command = VoiceV4RelayWire.listenCommand(channel, pay, payer, relay.domain,
                    routing.timestampSeconds(), routing::tempSig)
                val entry = routing.entry(relay)
                val armor = if (command != null && entry != null) wrap(entry, relay) {
                    BeamioNativeRoutePgp.encryptToRoute(relay.armor, command.toString())
                } else null
                if (armor != null && entry != null && !closed.get()) {
                    VoiceV4RelayHttp.listen(entry.domain, armor, sid, { !closed.get() && handle.isLive() }, { event ->
                        when (event) {
                            VoiceV4SseParser.Event.Ready -> {
                                delay = 1_000L
                                onReady()
                            }
                            is VoiceV4SseParser.Event.Blob -> onBlob(event.bytes)
                        }
                    }, handle, routing::connect)
                }
                previous = relay
            }
            if (closed.get() || !handle.isLive()) break
            try { Thread.sleep(delay) } catch (_: InterruptedException) { break }
            delay = (delay * 2).coerceAtMost(8_000L)
        }
    }

    override fun send(sid: String, literal: ByteArray): VoiceV4RelayReply {
        if (closed.get() || literal.size !in 292..8996 || !literal.copyOfRange(4, 20).contentEquals(
                sid.chunked(2).mapNotNull { it.toIntOrNull(16)?.toByte() }.toByteArray())) return VoiceV4RelayReply.Unknown
        val pool = routing.candidates()
        val cached = routes[sid]?.relay?.takeIf { it in pool }
        var missing = false
        for (relay in listOfNotNull(cached) + pool.shuffled().filter { it != cached }) {
            if (closed.get()) break
            val entry = routing.entry(relay) ?: continue
            val armor = wrap(entry, relay) { BeamioNativeRoutePgp.encryptBinaryToRoute(relay.armor, literal) } ?: continue
            when (val reply = VoiceV4RelayHttp.post(entry.domain, armor, routing::connect)) {
                VoiceV4RelayReply.Accepted -> {
                    if (!closed.get()) routes[sid] = Route(relay, entry)
                    return reply
                }
                VoiceV4RelayReply.TargetMissing -> missing = true
                VoiceV4RelayReply.Unknown -> Unit
            }
        }
        return if (missing) VoiceV4RelayReply.TargetMissing else VoiceV4RelayReply.Unknown
    }

    override fun endDelivery(sid: String): ((ByteArray) -> Unit)? {
        val route = routes[sid] ?: return null
        return { literal ->
            val armor = wrap(route.entry, route.relay) { BeamioNativeRoutePgp.encryptBinaryToRoute(route.relay.armor, literal) }
            if (armor != null) VoiceV4RelayHttp.post(route.entry.domain, armor, routing::connect)
        }
    }

    private fun wrap(entry: BeamioVoiceV3.Relay, relay: BeamioVoiceV3.Relay, inner: () -> String): String? {
        val entryHost = BeamioSiEndpoint.host(entry.domain) ?: return null
        val relayHost = BeamioSiEndpoint.host(relay.domain) ?: return null
        if (entryHost == relayHost || entry.armor.trim() == relay.armor.trim()) return null
        return runCatching { BeamioNativeRoutePgp.encryptBinaryToRoute(entry.armor, inner().toByteArray(Charsets.UTF_8)) }.getOrNull()
    }

    override fun media(kind: Int, payload: ByteArray) = onMedia(kind, payload)
    override fun active() = onActive()
    override fun terminal(cause: String) = onTerminal(cause)

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val listeners = synchronized(this) {
            val detached = handles.values.toList()
            workers.values.forEach(Thread::interrupt)
            ownSids.forEach(routing::forget)
            handles.clear()
            workers.clear()
            ownSids.clear()
            routes.clear()
            detached
        }
        listeners.forEach(VoiceV4RelayHttp.ListenHandle::cancel)
    }

    private class AndroidRouting(private val app: Context, private val account: String, private val peer: String) : Routing {
        @Volatile private var verifiedPeerMailbox: BeamioAddressPgp.Keys? = null

        private fun secrets() = BeamioChatPgpStore.load(app)?.takeIf { it.eoa.lowercase() == account }
        private fun excluded(sec: BeamioChatPgpStore.Secrets): Set<String>? {
            val own = BeamioSiCipherPost.normalizeIp(sec.mailboxIp) ?: return null
            val peerMailbox = verifiedPeerMailbox ?: synchronized(this) {
                verifiedPeerMailbox ?: BeamioAddressPgp.searchKey(peer)?.also { verifiedPeerMailbox = it }
            } ?: return null
            val roster = BeamioNativeVoiceSignaling.rosterOf(sec)
            val peerIps = BeamioVoiceV3.RelayNodes.ipsOf(peerMailbox.routePublicKeyArmored) +
                setOfNotNull(BeamioAddressPgp.mailboxIp(peerMailbox.routePgpKeyID, roster))
            return peerIps.takeIf { it.isNotEmpty() }?.plus(own)
        }

        override fun candidates(): List<BeamioVoiceV3.Relay> {
            val sec = secrets() ?: return emptyList()
            BeamioVoiceV3.RelayNodes.attach(app)
            val excluded = excluded(sec) ?: return emptyList()
            return BeamioVoiceV3.RelayNodes.all().filter { it.ip !in excluded && BeamioSiEndpoint.host(it.domain) != null }
        }

        override fun entry(relay: BeamioVoiceV3.Relay): BeamioVoiceV3.Relay? {
            val sec = secrets() ?: return null
            val blocked = excluded(sec) ?: return null
            val routes = BeamioVoiceV3.RelayNodes.all().associateBy { it.ip }
            val eligible = BeamioNativeVoiceSignaling.rosterOf(sec).mapNotNull { node ->
                val cached = routes[node.ip] ?: return@mapNotNull null
                if (BeamioSiEndpoint.host(node.domain) == BeamioSiEndpoint.host(cached.domain)) node else null
            }
            return BeamioSiCipherPost.getRandomNode(eligible, blocked + relay.ip)?.let { routes[it.ip] }
        }

        override fun tempSig(sid: String, text: String) =
            VoiceV4Keys.shared.tempSig(sid, text).takeIf { it.opt("ok") == true }?.optString("sig")
        override fun forget(sid: String) { VoiceV4Keys.shared.forget(sid) }
    }
}
