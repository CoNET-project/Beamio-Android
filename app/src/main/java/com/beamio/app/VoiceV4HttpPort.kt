package com.beamio.app

import android.content.Context
import network.conet.chat.BeamioChatPgpStore
import network.conet.chat.BeamioSiCipherPost
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/** SI's existing HTTP /post and paid v:3 SSE are the only V4 transport. */
internal class VoiceV4HttpPort(
    context: Context,
    private val payer: String,
    private val onMedia: (Int, ByteArray) -> Unit,
    private val onActive: () -> Unit,
    private val onTerminal: (String) -> Unit,
) : VoiceV4CallRuntime.Port {
    private val app = context.applicationContext
    private val closed = AtomicBoolean(false)
    private val handles = HashMap<String, VoiceV4RelayHttp.ListenHandle>()
    private val workers = HashMap<String, Thread>()
    private val ownSids = HashSet<String>()

    private fun secrets(): BeamioChatPgpStore.Secrets? = BeamioChatPgpStore.load(app)
    private fun mailboxIps(secrets: BeamioChatPgpStore.Secrets): Set<String> =
        setOfNotNull(BeamioSiCipherPost.normalizeIp(secrets.mailboxIp))

    override fun listen(sid: String, channel: JSONObject, pay: JSONObject,
                        onReady: () -> Unit, onBlob: (ByteArray) -> Unit): Boolean {
        if (closed.get() || secrets() == null) return false
        synchronized(this) {
            if (sid in workers) return false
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
        while (!closed.get() && handle.isLive()) {
            val sec = secrets() ?: break
            BeamioVoiceV3.RelayNodes.attach(app)
            val relay = BeamioVoiceV3.RelayNodes.pick(mailboxIps(sec), emptyList())
            if (relay != null) {
                val timestamp = System.currentTimeMillis() / 1000L
                val command = VoiceV4RelayWire.listenCommand(channel, pay, payer, relay.domain, timestamp) { localSid, text ->
                    VoiceV4Keys.shared.tempSig(localSid, text).takeIf { it.opt("ok") == true }?.optString("sig")
                }
                val armor = command?.let { runCatching { BeamioNativeRoutePgp.encryptToRoute(relay.armor, it.toString()) }.getOrNull() }
                val roster = BeamioNativeVoiceSignaling.rosterOf(sec)
                val entry = BeamioSiCipherPost.getRandomNode(roster, mailboxIps(sec) + relay.ip)
                if (armor != null && entry != null && !closed.get()) {
                    VoiceV4RelayHttp.listen(entry.ip, armor, sid, { !closed.get() && handle.isLive() }, { event ->
                        when (event) {
                            VoiceV4SseParser.Event.Ready -> onReady()
                            is VoiceV4SseParser.Event.Blob -> onBlob(event.bytes)
                        }
                    }, handle)
                }
            }
            if (closed.get() || !handle.isLive()) break
            try { Thread.sleep(delay) } catch (_: InterruptedException) { break }
            delay = (delay * 2).coerceAtMost(8_000L)
        }
    }

    override fun send(sid: String, literal: ByteArray): VoiceV4RelayReply {
        if (closed.get() || literal.size !in 292..8996 || !literal.copyOfRange(4, 20).contentEquals(
                sid.chunked(2).mapNotNull { it.toIntOrNull(16)?.toByte() }.toByteArray())) return VoiceV4RelayReply.Unknown
        val sec = secrets() ?: return VoiceV4RelayReply.Unknown
        BeamioVoiceV3.RelayNodes.attach(app)
        val roster = BeamioNativeVoiceSignaling.rosterOf(sec)
        var missing = false
        for (relay in BeamioVoiceV3.RelayNodes.all().shuffled()) {
            if (closed.get() || relay.ip in mailboxIps(sec)) continue
            val entry = BeamioSiCipherPost.getRandomNode(roster, mailboxIps(sec) + relay.ip) ?: continue
            val armor = runCatching { BeamioNativeRoutePgp.encryptBinaryToRoute(relay.armor, literal) }.getOrNull() ?: continue
            when (val reply = VoiceV4RelayHttp.post(entry.ip, armor)) {
                VoiceV4RelayReply.Accepted -> return reply
                VoiceV4RelayReply.TargetMissing -> missing = true
                VoiceV4RelayReply.Unknown -> Unit
            }
        }
        return if (missing) VoiceV4RelayReply.TargetMissing else VoiceV4RelayReply.Unknown
    }

    override fun media(kind: Int, payload: ByteArray) = onMedia(kind, payload)
    override fun active() = onActive()
    override fun terminal(cause: String) = onTerminal(cause)

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        synchronized(this) {
            handles.values.forEach(VoiceV4RelayHttp.ListenHandle::cancel)
            workers.values.forEach(Thread::interrupt)
            ownSids.forEach { VoiceV4Keys.shared.forget(it) }
            handles.clear()
            workers.clear()
            ownSids.clear()
        }
    }
}
