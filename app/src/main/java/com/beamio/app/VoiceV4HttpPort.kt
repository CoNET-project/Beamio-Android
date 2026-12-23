package com.beamio.app

import android.content.Context
import android.util.Log
import network.conet.chat.BeamioChatPgpStore
import network.conet.chat.BeamioSiCipherPost
import network.conet.chat.BeamioSiEndpoint
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "BeamioVoiceCall"

/** SI's existing HTTP /post and paid v:3 SSE are the only V4 transport. */
internal class VoiceV4HttpPort(
    /** The local account that signs this side's listen pay; the verifier requires the recovered signer to equal it. */
    private val listenerEoa: String,
    private val routing: Routing,
    private val onMedia: (Int, ByteArray, Long, Long) -> Unit,
    private val onActive: () -> Unit,
    private val onTerminal: (String) -> Unit,
    private val onAudioControlSeq: (Long) -> Unit = {},
    /** Base delay between listen attempts (doubles to 8 s). Tests shorten it. */
    private val backoffMs: Long = 1_000L,
) : VoiceV4CallRuntime.Port {
    constructor(listenerEoa: String, routing: Routing, onMedia: (Int, ByteArray) -> Unit,
                onActive: () -> Unit, onTerminal: (String) -> Unit, backoffMs: Long = 1_000L) :
        this(listenerEoa, routing, { kind, payload, _, _ -> onMedia(kind, payload) }, onActive, onTerminal, {}, backoffMs)

    interface Routing {
        /** Waits, bounded, until the peer's mailbox keys are cached. Only ever called on a background worker. Default: no wait. */
        fun awaitPeerMailbox(budgetMs: Long): Boolean = true
        /** The call has ended: drops per-call state (the dial deadline). Default: nothing to drop. */
        fun release() {}
        fun candidates(): List<BeamioVoiceV3.Relay>
        /** Latest current infrastructure candidates after caller exclusions are applied. */
        fun eligibleEntries(exclude: Set<String>): List<BeamioVoiceV3.Relay> = candidates().filter {
            it.domain.uppercase() !in exclude && it.ip !in exclude
        }
        /** Both current mailbox node identities where they can be resolved from the local roster. */
        fun mailboxExclusionKeys(): Set<String> = emptySet()
        /** The routing material of one V4 media frame: exclusion keys and candidates, from one read. */
        fun mediaFrame(knownDomains: Set<String>): MediaFrameSnapshot {
            val current = candidates()
            val frameExcluded = buildSet {
                addAll(mailboxExclusionKeys())
                addAll(knownDomains)
                current.filter { it.domain.uppercase() in knownDomains }.forEach { add(it.ip) }
            }
            return MediaFrameSnapshot(frameExcluded, eligibleEntries(frameExcluded))
        }
        /** Re-reads the persisted node table once (relay announce §3: refresh before judging a relay unknown). */
        fun refresh() = Unit
        fun entry(relay: BeamioVoiceV3.Relay): BeamioVoiceV3.Relay?
        /**
         * Warm-only entry: never probes. Used where the caller holds the call lock or may run on the main thread
         * (the hangup path), so a cold pool yields null instead of a network probe.
         */
        fun warmEntry(relay: BeamioVoiceV3.Relay): BeamioVoiceV3.Relay? = entry(relay)
        /**
         * The entry source of one hangup delivery. [entryPick] runs under the call lock and must only capture data;
         * [warm] and [probe] run later on the delivery thread (the terminal worker), outside any call lock.
         */
        interface EntryPick {
            fun warm(): BeamioVoiceV3.Relay?
            fun probe(): BeamioVoiceV3.Relay?
        }
        fun entryPick(relay: BeamioVoiceV3.Relay): EntryPick = object : EntryPick {
            override fun warm() = warmEntry(relay)
            override fun probe() = entry(relay)
        }
        fun tempSig(sid: String, text: String): String?
        fun forget(sid: String)
        fun timestampSeconds(): Long = System.currentTimeMillis() / 1_000L
        fun connect(approved: URL): HttpURLConnection = VoiceV4RelayHttp.connect(approved)
        /** The signed v:3 listen for one own channel. Tests replace it with a plain frame. */
        fun listenCommand(channel: JSONObject, pay: JSONObject, payer: String, relayDomain: String,
                          timestampSec: Long): JSONObject? =
            VoiceV4RelayWire.listenCommand(channel, pay, payer, relayDomain, timestampSec) { sid, text -> tempSig(sid, text) }
        /** A JSON command sealed to the relay, then to the entry. */
        fun sealCommand(entry: BeamioVoiceV3.Relay, relay: BeamioVoiceV3.Relay, json: String): String? =
            sealVia(entry, relay) { BeamioNativeRoutePgp.encryptToRoute(relay.armor, json) }
        /** A binary V4 literal sealed to the relay, then to the entry. */
        fun sealLiteral(entry: BeamioVoiceV3.Relay, relay: BeamioVoiceV3.Relay, literal: ByteArray): String? =
            sealVia(entry, relay) { BeamioNativeRoutePgp.encryptBinaryToRoute(relay.armor, literal) }
    }

    constructor(context: Context, account: String, peer: String, listenerEoa: String, calleeTransport: Boolean,
                onMedia: (Int, ByteArray) -> Unit, onActive: () -> Unit, onTerminal: (String) -> Unit,
                callId: String = "") :
        this(listenerEoa, AndroidRouting(context.applicationContext, account, peer, callId, calleeTransport),
            onMedia, onActive, onTerminal)

    constructor(context: Context, account: String, peer: String, listenerEoa: String, calleeTransport: Boolean,
                onMedia: (Int, ByteArray, Long, Long) -> Unit, onActive: () -> Unit, onTerminal: (String) -> Unit,
                onAudioControlSeq: (Long) -> Unit, callId: String = "") :
        this(listenerEoa, AndroidRouting(context.applicationContext, account, peer, callId, calleeTransport),
            onMedia, onActive, onTerminal, onAudioControlSeq)

    private val closed = AtomicBoolean(false)
    /** Fixed enum causes already logged by this transport; each cause is logged once per call. */
    private val loggedCauses = ConcurrentHashMap.newKeySet<String>()
    private fun logListenNotSentOnce() {
        if (loggedCauses.add("listen_not_sent")) Log.i(TAG, "voiceV4 enum listen cause=listen_not_sent")
    }
    private val handles = HashMap<String, VoiceV4RelayHttp.ListenHandle>()
    private val workers = HashMap<String, Thread>()
    private val ownSids = HashSet<String>()
    /** The relay each own listen was opened on. Fixed for the life of the listen (relay announce §5.5); F1 unlistens there. */
    private val listenRelay = HashMap<String, BeamioVoiceV3.Relay>()
    /**
     * F7 relay handle: a relay resolved from the node table once is kept in memory until close. Reconnects use this handle
     * and never read the table again; only the entry rotates.
     */
    private val relayHandles = ConcurrentHashMap<String, BeamioVoiceV3.Relay>()
    private val peerRelayDomains = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var mediaSender: VoiceV4MediaEntrySender? = newMediaSender()

    private fun newMediaSender() = VoiceV4MediaEntrySender(
        eligibleEntries = routing::eligibleEntries,
        excludedKeys = ::mediaExclusionKeys,
        frameSnapshot = ::mediaFrameSnapshot,
    )

    /** The V4 frame's routing material: one read of the stored secrets, with the peers this transport has seen. */
    private fun mediaFrameSnapshot(): MediaFrameSnapshot {
        val knownDomains = synchronized(this) {
            listenRelay.values.map { it.domain.uppercase() }.toSet() + peerRelayDomains
        }
        return routing.mediaFrame(knownDomains)
    }

    private fun mediaExclusionKeys(): Set<String> {
        val knownDomains = synchronized(this) {
            listenRelay.values.map { it.domain.uppercase() }.toSet() + peerRelayDomains
        }
        val current = routing.candidates()
        return buildSet {
            addAll(routing.mailboxExclusionKeys())
            addAll(knownDomains)
            current.filter { it.domain.uppercase() in knownDomains }.forEach { add(it.ip) }
        }
    }

    /** Relay announce §5.1: a qualifying node id for one receive channel of this device, not in [exclude]. Null when none qualifies. */
    override fun choose(exclude: Set<String>): String? {
        val pool = routing.candidates().filter { it.domain !in exclude && VoiceV4RelayAnnounce.idOk(it.domain) }
        // Warm nodes first, then one live probe; a node that has not answered is never returned.
        return BeamioVoiceV3.RelayNodes.liveOne(pool, emptySet())?.domain
    }

    /** Relay announce §3: a qualifying node of the local table. One refresh before answering no. */
    override fun isKnown(relay: String): Boolean {
        if (!VoiceV4RelayAnnounce.idOk(relay)) return false
        if (routing.candidates().any { it.domain == relay }) return true
        routing.refresh()
        return routing.candidates().any { it.domain == relay }
    }

    /** The in-memory handle of [relay]: resolved from the table on first use, then kept. Null when it is not known. */
    private fun handleOf(relay: String): BeamioVoiceV3.Relay? {
        if (!VoiceV4RelayAnnounce.idOk(relay)) return null
        relayHandles[relay]?.let { return it }
        val found = routing.candidates().firstOrNull { it.domain == relay } ?: return null
        return relayHandles.putIfAbsent(relay, found) ?: found
    }

    override fun listen(sid: String, relay: String, channel: JSONObject, nextPay: (reconnect: Boolean) -> JSONObject?,
                        onReady: () -> Unit, onDrop: () -> Unit, onRelayFailed: () -> Unit,
                        onBlob: (ByteArray) -> Unit): Boolean {
        if (closed.get()) return false
        // CONFIRM-r3 item 3: listen() runs on the call's background worker (MainActivity.voiceV4Worker), never under a lock.
        // The peer mailbox must be cached before the first pick, or the listen is refused; wait here, bounded to 8 s.
        routing.awaitPeerMailbox(8_000L)
        val target = handleOf(relay) ?: return false
        synchronized(this) {
            if (closed.get() || sid in workers) return false
            ownSids.add(sid)
            val handle = VoiceV4RelayHttp.ListenHandle()
            handles[sid] = handle
            listenRelay[sid] = target
            workers[sid] = Thread({ listenLoop(sid, target, JSONObject(channel.toString()), nextPay,
                handle, onReady, onDrop, onRelayFailed, onBlob) }, "voice-v4-sse-${sid.take(6)}").also { it.start() }
        }
        return true
    }

    private fun listenLoop(sid: String, target: BeamioVoiceV3.Relay, channel: JSONObject,
                           nextPay: (reconnect: Boolean) -> JSONObject?,
                           handle: VoiceV4RelayHttp.ListenHandle, onReady: () -> Unit, onDrop: () -> Unit,
                           onRelayFailed: () -> Unit, onBlob: (ByteArray) -> Unit) {
        var delay = backoffMs
        var opened = false
        val failures = VoiceV4RelayAnnounce.EntryFailures()
        while (!closed.get() && handle.isLive()) {
            // First attempt: offer-expiry pay. F1 reconnect: P13 resign (+172500s) via [nextPay](true).
            val pay = nextPay(opened) ?: break
            val command = routing.listenCommand(channel, pay, listenerEoa, target.domain, routing.timestampSeconds())
            val entry = routing.entry(target)
            val armor = if (command != null && entry != null) routing.sealCommand(entry, target, command.toString()) else null
            var gotReady = false
            var attempted = false
            var reply: VoiceV4RelayReply = VoiceV4RelayReply.Unknown
            if (armor != null && entry != null && !closed.get()) {
                attempted = true
                // F1: the relay still holding this sid hears voice_unlisten before the new voice_listen.
                if (opened) sendUnlisten(target, sid)
                opened = true
                VoiceV4RelayHttp.listen(entry.domain, armor, sid, { !closed.get() && handle.isLive() }, { event ->
                    when (event) {
                        VoiceV4SseParser.Event.Ready -> {
                            delay = backoffMs
                            gotReady = true
                            onReady()
                        }
                        is VoiceV4SseParser.Event.Blob -> onBlob(event.bytes)
                    }
                }, handle, routing::connect) { reply = it }
                // voice_temp_reused fails the call at once; the listen is not repeated.
                if (reply == VoiceV4RelayReply.TempReused) {
                    onTerminal("connection_lost")
                    return
                }
            } else if (!closed.get()) {
                // Nothing was sent for this listen, so it does not count as a failure. Logged once.
                logListenNotSentOnce()
            }
            // F2: pool_full is not a miss of this relay. Any other attempt without voice_ready counts (relay announce §14.7).
            // Only a listen that was actually sent counts (relay announce §14.7).
            if (attempted && !closed.get() && reply != VoiceV4RelayReply.PoolFull && failures.attempt(gotReady)) onRelayFailed()
            // Readiness of this listen is void until the next voice_ready (relay announce §6).
            if (!closed.get()) onDrop()
            if (closed.get() || !handle.isLive()) break
            try { Thread.sleep(delay) } catch (_: InterruptedException) { break }
            delay = (delay * 2).coerceAtMost(8_000L)
        }
    }

    /** `voice_unlisten` for one sid to the relay that holds it, through an entry. Best effort; the relay answers ok. */
    private fun sendUnlisten(relay: BeamioVoiceV3.Relay, sid: String) {
        val entry = routing.entry(relay) ?: return
        val frame = JSONObject().put("command", "voice_unlisten").put("sessionId", sid)
            .put("timestamp", routing.timestampSeconds()).toString()
        val armor = routing.sealCommand(entry, relay, frame) ?: return
        VoiceV4RelayHttp.post(entry.domain, armor, routing::connect)
    }

    /**
     * Stops the listen of [sid] without touching its keys, so the same sid can listen again on another relay. The relay
     * that holds the sid hears voice_unlisten; the call is not awaited.
     */
    override fun cancel(sid: String) {
        val (handle, relay) = synchronized(this) {
            val h = handles.remove(sid)
            workers.remove(sid)?.interrupt()
            ownSids.remove(sid)
            h to listenRelay.remove(sid)
        }
        handle?.cancel()
        relay?.let { target ->
            Thread({ sendUnlisten(target, sid) }, "voice-v4-unlisten-${sid.take(6)}").also { it.isDaemon = true; it.start() }
        }
    }

    /**
     * One voice_listen or send on the announced relay only (relay announce §4, §5.5, §7): the relay is never changed
     * here. pool_full retries the same relay through the next entry, two entries at most (F2).
     */
    override fun sendControl(sid: String, relay: String, literal: ByteArray): VoiceV4RelayReply {
        if (closed.get() || literal.size !in 292..8996 || !literal.copyOfRange(4, 20).contentEquals(
                sid.chunked(2).mapNotNull { it.toIntOrNull(16)?.toByte() }.toByteArray())) return VoiceV4RelayReply.Unknown
        val target = handleOf(relay) ?: return VoiceV4RelayReply.Unknown
        peerRelayDomains += target.domain.uppercase()
        var reply: VoiceV4RelayReply = VoiceV4RelayReply.Unknown
        for (attempt in 0 until 2) {
            if (closed.get()) break
            val entry = routing.entry(target) ?: break
            val armor = routing.sealLiteral(entry, target, literal) ?: break
            reply = VoiceV4RelayHttp.post(entry.domain, armor, routing::connect)
            if (reply != VoiceV4RelayReply.PoolFull) break
        }
        // voice_temp_reused fails the call at once and is not tried again.
        if (reply == VoiceV4RelayReply.TempReused) onTerminal("connection_lost")
        return reply
    }

    override fun send(sid: String, relay: String, literal: ByteArray): VoiceV4RelayReply =
        sendControl(sid, relay, literal)

    override fun sendMedia(sid: String, relay: String, literal: ByteArray): VoiceV4RelayReply {
        if (closed.get() || literal.size !in 292..8996 || !literal.copyOfRange(4, 20).contentEquals(
                sid.chunked(2).mapNotNull { it.toIntOrNull(16)?.toByte() }.toByteArray())) return VoiceV4RelayReply.Unknown
        val target = handleOf(relay) ?: return VoiceV4RelayReply.Unknown
        peerRelayDomains += target.domain.uppercase()
        val sender = mediaSender ?: return VoiceV4RelayReply.Unknown
        // A4: the relay layer is encrypted once per frame; each attempt only wraps it again for its entry.
        val innerText = runCatching { BeamioNativeRoutePgp.encryptBinaryToRoute(target.armor, literal) }.getOrNull()
        // R6: no sealed relay layer, no entry is tried (iOS: prepared empty, no send).
        if (innerText == null) return VoiceV4RelayReply.Unknown
        var armor: String? = null
        val frame = sender.sendFrame(
            post = { entry, connectMs, readMs ->
                val sealed = armor
                if (sealed == null) VoiceMediaPostResult(VoiceV4RelayReply.Unknown, 0, null, false, null)
                // R9: the attempt total is the one limit the sender set (connect and read are both that total).
                else VoiceV4RelayHttp.postDetailed(entry.domain, sealed, routing::connect, connectMs, readMs,
                    totalMs = minOf(connectMs, readMs).toLong(), singleAttempt = true)
            },
            prepare = { entry -> armor = innerText?.let { sealOuter(entry, target, it) } },
        )
        if (frame.terminal) onTerminal("connection_lost")
        return frame.reply
    }

    /** Snapshot of the announced relay and one entry, taken now. The returned sender works after close. */
    override fun endDelivery(sid: String, relay: String): ((ByteArray) -> Unit)? {
        val target = handleOf(relay) ?: return null
        // Under the call lock: snapshot only, no network. The sender runs later on the terminal worker, after port.close():
        // it touches routing alone, never this port's closed handles.
        val pick = routing.entryPick(target)
        return { literal ->
            // PLAN-H46-r3 §4 / r2 §2.3: on the terminal worker, outside the host lock, a frame whose exclusion table is not cached
            // yet waits up to 8 s, polling the pick, before it is dropped. Exclusion rules are not relaxed.
            // PLAN-H46 M5: the pick re-reads the peer's exclusion on every poll, so a table that becomes known in time is used.
            val entry = DeferredEntryWait.within(8_000L, 250L, System::currentTimeMillis, { Thread.sleep(it) }) {
                pick.warm() ?: pick.probe()
            }
            if (entry != null) {
                val armor = routing.sealLiteral(entry, target, literal)
                if (armor != null) VoiceV4RelayHttp.post(entry.domain, armor, routing::connect)
            }
        }
    }

    override fun media(kind: Int, payload: ByteArray, seq: Long, captureMs: Long) = onMedia(kind, payload, seq, captureMs)
    override fun markAudioControlSeq(seq: Long) = onAudioControlSeq(seq)
    override fun active() = onActive()
    override fun terminal(cause: String) = onTerminal(cause)

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        routing.release()
        val listeners = synchronized(this) {
            val detached = handles.values.toList()
            workers.values.forEach(Thread::interrupt)
            ownSids.forEach(routing::forget)
            handles.clear()
            workers.clear()
            ownSids.clear()
            listenRelay.clear()
            relayHandles.clear()
            peerRelayDomains.clear()
            mediaSender = null
            detached
        }
        listeners.forEach(VoiceV4RelayHttp.ListenHandle::cancel)
    }

    /** [callee] is fixed once at construction from the accept's from (the local account for a callee). */
    private class AndroidRouting(private val app: Context, private val account: String, private val peer: String,
                                 private val callId: String, private val callee: Boolean) : Routing {
        @Volatile private var verifiedPeerMailbox: BeamioAddressPgp.Keys? = null

        override fun awaitPeerMailbox(budgetMs: Long): Boolean {
            // The caller's listen shares its dial's deadline; a callee starts its own bounded wait.
            val deadline = if (callee) VoiceV4DialDeadlineRegistry.shared.start(peer, budgetMs)
                else VoiceV4DialDeadlineRegistry.shared.getOrStart(peer, budgetMs)
            return PeerMailboxWait.awaitWithin(deadline, 250L, { Thread.sleep(it) },
                peek = { peerMailboxNow() },
                prefetch = { BeamioAddressPgp.prefetch(peer) }) != null
        }

        override fun release() {
            VoiceV4DialDeadlineRegistry.shared.release(peer)
        }

        /** The peer's mailbox: the kept value, else the fresh cache, else the one this call's dial looked up (PLAN-H46 M4). Cache only. */
        private fun peerMailboxNow(): BeamioAddressPgp.Keys? = verifiedPeerMailbox
            ?: BeamioAddressPgp.peek(peer)?.also { verifiedPeerMailbox = it }
            ?: VoiceV4DialDeadlineRegistry.shared.mailboxOf(peer)?.also { verifiedPeerMailbox = it }
        /** The caller's own group route, read once per transport and kept. Every use is still behind [secrets]' account check. */
        @Volatile private var verifiedOwnRoute: String? = null
        /** The enumerated pick failure is logged at most once per transport. */
        private val pickLogged = AtomicBoolean(false)

        private enum class PickCause { ACCOUNT_UNAVAILABLE, OWN_BASIS_MISSING, PEER_MAILBOX_MISSING, NO_CANDIDATE }

        /** Fixed literals only: no account, call id, session id, address, route, domain or count. */
        private fun logPick(cause: PickCause) {
            if (!pickLogged.compareAndSet(false, true)) return
            when (cause) {
                PickCause.ACCOUNT_UNAVAILABLE -> Log.i(TAG, "voiceV4 enum relayPick cause=account_unavailable")
                PickCause.OWN_BASIS_MISSING -> Log.i(TAG, "voiceV4 enum relayPick cause=own_basis_missing")
                PickCause.PEER_MAILBOX_MISSING -> Log.i(TAG, "voiceV4 enum relayPick cause=peer_mailbox_missing")
                PickCause.NO_CANDIDATE -> Log.i(TAG, "voiceV4 enum relayPick cause=no_candidate")
            }
        }

        private fun secrets() = BeamioChatPgpStore.load(app)?.takeIf { it.eoa.lowercase() == account }

        /**
         * The caller's own basis: the table IPs serving the current account's group route, plus the stored own address
         * when it is valid. The route is read with the account-checked callee lookup.
         */
        private fun callerOwnIps(sec: BeamioChatPgpStore.Secrets): Set<String> {
            val route = verifiedOwnRoute
                ?: BeamioChatPgpStore.publicRouteForCallee(app, account.trim().lowercase())?.also { verifiedOwnRoute = it }
            return VoiceV4CalleeRelays.ownBasisIps(BeamioVoiceV3.RelayNodes.all(), route.orEmpty(), sec.mailboxIp)
        }

        /** The own basis, read now from local state only. Null (and logged) when it is missing. */
        private fun ownBasisNow(sec: BeamioChatPgpStore.Secrets): Set<String>? {
            // A callee transport takes only the same-call basis; a caller transport takes only its group-route basis. Either refuses when empty.
            return VoiceV4CalleeRelays.ownBasis(callee,
                if (callee) VoiceV4CalleeRelays.CallOwnBasis.basisFor(callId, account.trim().lowercase()) else null,
                if (callee) null else callerOwnIps(sec)) ?: run {
                logPick(PickCause.OWN_BASIS_MISSING)
                null
            }
        }

        /** The peer's exclusion IPs from the fresh cache only (no network). A miss starts one background lookup. */
        private fun peerExclusionNow(sec: BeamioChatPgpStore.Secrets): Set<String>? {
            // No network under this lock: the fresh cached keys only. A miss starts a background lookup for the next pick.
            val peerMailbox = peerMailboxNow() ?: run {
                BeamioAddressPgp.prefetch(peer)
                logPick(PickCause.PEER_MAILBOX_MISSING)
                return null
            }
            val roster = BeamioNativeVoiceSignaling.rosterOf(sec)
            val peerIps = BeamioVoiceV3.RelayNodes.ipsOf(peerMailbox.routePublicKeyArmored) +
                setOfNotNull(BeamioAddressPgp.mailboxIp(peerMailbox.routePgpKeyID, roster))
            if (peerIps.isEmpty()) {
                logPick(PickCause.PEER_MAILBOX_MISSING)
                return null
            }
            return peerIps
        }

        private fun excluded(sec: BeamioChatPgpStore.Secrets): Set<String>? {
            val own = ownBasisNow(sec) ?: return null
            val peerIps = peerExclusionNow(sec) ?: return null
            return peerIps + own
        }

        override fun candidates(): List<BeamioVoiceV3.Relay> {
            val sec = secrets() ?: run {
                logPick(PickCause.ACCOUNT_UNAVAILABLE)
                return emptyList()
            }
            BeamioVoiceV3.RelayNodes.attach(app)
            val excluded = excluded(sec) ?: return emptyList()
            val picked = BeamioVoiceV3.RelayNodes.all().filter { it.ip !in excluded && BeamioSiEndpoint.host(it.domain) != null }
            if (picked.isEmpty()) logPick(PickCause.NO_CANDIDATE)
            return picked
        }

        /** Media entries: warm nodes only, never a live probe. An empty pool asks the SDK to refresh. */
        override fun eligibleEntries(exclude: Set<String>): List<BeamioVoiceV3.Relay> {
            val warm = network.conet.chat.BeamioEntryPool.warmIps()
            val picked = candidates().filter {
                it.ip in warm && it.domain.uppercase() !in exclude && it.ip !in exclude &&
                    !BeamioSiCipherPost.isMarkedUnreachable(it.ip)
            }
            if (picked.isEmpty()) VoiceEntryWarmGate.request()
            return picked
        }

        override fun mailboxExclusionKeys(): Set<String> {
            val sec = secrets() ?: return emptySet()
            val ips = excluded(sec) ?: return emptySet()
            return buildSet {
                addAll(ips)
                BeamioVoiceV3.RelayNodes.all().filter { it.ip in ips }.forEach { add(it.domain.uppercase()) }
            }
        }

        /** One read of the stored secrets for the whole frame; candidates and exclusions come from that same read. */
        override fun mediaFrame(knownDomains: Set<String>): MediaFrameSnapshot {
            val sec = secrets()
            val isUnreachable: (String) -> Boolean = { ip -> BeamioSiCipherPost.isMarkedUnreachable(ip) }
            if (sec == null) {
                logPick(PickCause.ACCOUNT_UNAVAILABLE)
                return MediaFrameSnapshot(knownDomains, emptyList(), isUnreachable)
            }
            BeamioVoiceV3.RelayNodes.attach(app)
            val blockedIps = excluded(sec)
            val all = BeamioVoiceV3.RelayNodes.all()
            // Warm nodes only: a frame never probes. An empty pool asks the SDK to refresh, for later frames.
            val warm = network.conet.chat.BeamioEntryPool.warmIps()
            val candidates: List<BeamioVoiceV3.Relay> = if (blockedIps == null) emptyList<BeamioVoiceV3.Relay>() else
                warmMediaCandidates(all, blockedIps, warm).filter { BeamioSiEndpoint.host(it.domain) != null }
            if (blockedIps != null && candidates.isEmpty()) {
                logPick(PickCause.NO_CANDIDATE)
                VoiceEntryWarmGate.request()
            }
            val frameExcluded = buildSet {
                if (blockedIps != null) {
                    addAll(blockedIps)
                    all.filter { it.ip in blockedIps }.forEach { add(it.domain.uppercase()) }
                }
                addAll(knownDomains)
                candidates.filter { it.domain.uppercase() in knownDomains }.forEach { add(it.ip) }
            }
            return MediaFrameSnapshot(frameExcluded, candidates, isUnreachable)
        }

        /** Roster rows that are on a live relay table entry and not on a mailbox node's key ID. Shared by both entries. */
        private fun eligibleRoster(sec: BeamioChatPgpStore.Secrets, blocked: Set<String>):
            Pair<Map<String, BeamioVoiceV3.Relay>, List<BeamioChatPgpStore.SiNode>> {
            val routes = BeamioVoiceV3.RelayNodes.all().associateBy { it.ip }
            // Mailbox nodes are excluded by IP and by key ID (domain), the same as the pick above.
            val mailboxDomains = routes.values.filter { it.ip in blocked }.map { it.domain.uppercase() }.toSet()
            val eligible = BeamioNativeVoiceSignaling.rosterOf(sec).mapNotNull { node ->
                val cached = routes[node.ip] ?: return@mapNotNull null
                if (BeamioSiEndpoint.host(node.domain) == BeamioSiEndpoint.host(cached.domain) &&
                    cached.domain.uppercase() !in mailboxDomains) node else null
            }
            return routes to eligible
        }

        override fun entry(relay: BeamioVoiceV3.Relay): BeamioVoiceV3.Relay? {
            val sec = secrets() ?: return null
            val blocked = excluded(sec) ?: return null
            val (routes, eligible) = eligibleRoster(sec, blocked)
            return BeamioSiCipherPost.getRandomNode(eligible, blocked + relay.ip)?.let { routes[it.ip] }
        }

        /**
         * Snapshot now: the callee's own basis is read here, once, because the host clears it before delivery. Each poll of
         * the returned pick re-reads only the peer's exclusion, from the cache, so a table that becomes known in time is used
         * (PLAN-H46 M5). Nothing is probed or read from the network under a lock.
         */
        override fun entryPick(relay: BeamioVoiceV3.Relay): Routing.EntryPick {
            val sec = secrets()
            val own = sec?.let { ownBasisNow(it) }
            if (sec == null || own == null) return object : Routing.EntryPick {
                override fun warm(): BeamioVoiceV3.Relay? = null
                override fun probe(): BeamioVoiceV3.Relay? = null
            }
            /** The blocked set and the eligible roster as of this poll; null while the peer's table is not cached. */
            fun snapshotNow(): Pair<Set<String>, Pair<Map<String, BeamioVoiceV3.Relay>, List<BeamioChatPgpStore.SiNode>>>? {
                val blocked = peerExclusionNow(sec)?.plus(own) ?: return null
                return blocked to eligibleRoster(sec, blocked)
            }
            return object : Routing.EntryPick {
                override fun warm(): BeamioVoiceV3.Relay? {
                    val (blocked, roster) = snapshotNow() ?: return null
                    val (routes, eligible) = roster
                    val ip = network.conet.chat.BeamioEntryPool.take(eligible.map { it.ip }.toSet(), blocked + relay.ip) ?: return null
                    return routes[ip]
                }
                override fun probe(): BeamioVoiceV3.Relay? {
                    val (blocked, roster) = snapshotNow() ?: return null
                    val (routes, eligible) = roster
                    return BeamioSiCipherPost.getRandomNode(eligible, blocked + relay.ip)?.let { routes[it.ip] }
                }
            }
        }

        override fun tempSig(sid: String, text: String) =
            VoiceV4Keys.shared.tempSig(sid, text).takeIf { it.opt("ok") == true }?.optString("sig")
        override fun forget(sid: String) { VoiceV4Keys.shared.forget(sid) }
    }
}

/** Outer layer of every relay frame: the entry wraps the sealed text. Never the relay itself, never the same host. */
internal fun sealVia(entry: BeamioVoiceV3.Relay, relay: BeamioVoiceV3.Relay, inner: () -> String): String? {
    if (!outerAllowed(entry, relay)) return null
    return sealOuter(entry, relay, inner())
}

/** A4: wraps an already sealed relay layer for one entry (the per-attempt step of a media frame). */
internal fun sealOuter(entry: BeamioVoiceV3.Relay, relay: BeamioVoiceV3.Relay, innerText: String): String? {
    if (!outerAllowed(entry, relay)) return null
    return runCatching { BeamioNativeRoutePgp.encryptBinaryToRoute(entry.armor, innerText.toByteArray(Charsets.UTF_8)) }.getOrNull()
}

/**
 * Media candidates are warm nodes only: a media frame never probes. [blockedIps] are excluded first.
 * An empty result means the frame has no entry; the caller asks the SDK pool to refresh, and never probes here.
 */
internal fun warmMediaCandidates(all: List<BeamioVoiceV3.Relay>, blockedIps: Set<String>, warm: Set<String>): List<BeamioVoiceV3.Relay> =
    all.filter { it.ip !in blockedIps && it.ip in warm }

/** The entry must be another host and another key set than the relay. */
internal fun outerAllowed(entry: BeamioVoiceV3.Relay, relay: BeamioVoiceV3.Relay): Boolean {
    val entryHost = BeamioSiEndpoint.host(entry.domain) ?: return false
    val relayHost = BeamioSiEndpoint.host(relay.domain) ?: return false
    return entryHost != relayHost && entry.armor.trim() != relay.armor.trim()
}
