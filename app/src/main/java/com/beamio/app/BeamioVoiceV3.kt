package com.beamio.app

import android.content.Context
import android.util.Base64
import android.util.Log
import network.conet.chat.BeamioChatPgpStore
import network.conet.chat.BeamioChatWalletKeyStore
import network.conet.chat.BeamioConetChatSignBroker
import network.conet.chat.BeamioOpenPgpHost
import network.conet.chat.BeamioSiCipherPost
import network.conet.chat.BeamioSiEndpoint
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Voice protocol v3: paid temporary channels (wire spec: CoNET-SI `voiceForward.ts`,
 * PWA `vendor/conet-chat-sdk/src/voice-v3.ts`, iOS `BeamioVoiceV3.swift`).
 *
 * The callee creates four channels when it answers: caller voice / video
 * (`cv`, `cV`) and callee voice / video (`ev`, `eV`). Each has its own
 * temporary wallet T, AES key, write key and locator. The payer wallet signs T;
 * T signs every `voice_listen`, bound to the relay's route key ID. Each side
 * picks the relays for its own two channels. Nothing here is logged.
 */
object BeamioVoiceV3 {
    private const val TAG = "BeamioVoiceV3"
    private const val PAY_VALID_SEC = 12 * 60 * 60L
    private val rng = SecureRandom()

    /** Relay node: route key ID (= Guardian domain), IP, armored route key. */
    data class Relay(val domain: String, val ip: String, val armor: String)

    /** One channel: locator id, AES key and HMAC write key (base64). */
    data class Channel(val sid: String, val keyB64: String, val wkB64: String) {
        val locator: ByteArray? get() = BeamioVoiceChannelV2.locator(sid)
        val wk: ByteArray get() = Base64.decode(wkB64, Base64.NO_WRAP)
    }

    /** A channel this side listens on. [tkHex] = T private key (memory only). */
    data class Own(
        val channel: Channel,
        val tkHex: String,
        val tempAddress: String,
        val payJson: String,
        val relay: Relay? = null,
    )

    data class Peer(val channel: Channel, val relay: Relay? = null)

    data class Call(
        val callId: String,
        val ownVoice: Own,
        val ownVideo: Own,
        val peerVoice: Peer,
        val peerVideo: Peer,
    )

    // MARK: - Wire text (must match CoNET-SI)

    fun payText(temp: String, notAfter: Long, maxBytes: Long = 0, maxSeconds: Long = 0): String =
        listOf(
            "conet.voice.sse.pay.v3",
            "temp=${temp.lowercase()}",
            "notAfter=$notAfter",
            "maxBytes=$maxBytes",
            "maxSeconds=$maxSeconds",
        ).joinToString("\n")

    fun listenText(sid: String, wk: String, relayKeyId: String, timestamp: Long): String =
        listOf("conet.voice.sse.listen.v3", sid, wk, relayKeyId.uppercase(), timestamp.toString()).joinToString("|")

    private fun randomBytes(n: Int) = ByteArray(n).also { rng.nextBytes(it) }
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private fun b64(b: ByteArray) = Base64.encodeToString(b, Base64.NO_WRAP)

    fun newChannel() = Channel(hex(randomBytes(16)), b64(randomBytes(32)), b64(randomBytes(32)))

    // MARK: - Signing (BeamioOpenPgpHost; never on the main thread)

    @Volatile private var lastSignPath = ""

    /**
     * v3 channel signing: native secp256k1 first (same bytes as ethers), the SDK's
     * crypto WebView only if that fails. Logs the path when it changes.
     */
    private fun nativeOrWebView(what: String, native: () -> String?, webView: (BeamioOpenPgpHost) -> String?): String? {
        val n = runCatching { native() }.getOrNull()
        if (n != null) {
            if (lastSignPath != "native") { lastSignPath = "native"; Log.i(TAG, "v3 sign path=native ($what)") }
            return n
        }
        Log.w(TAG, "v3 sign path=webview ($what): native failed")
        lastSignPath = "webview"
        val ctx = appContext ?: return null
        return webView(BeamioOpenPgpHost.shared(ctx))
    }

    private fun waitResult(seconds: Long = 10, run: ((Result<String>) -> Unit) -> Unit): String? {
        val f = CompletableFuture<String?>()
        run { f.complete(it.getOrNull()) }
        return runCatching { f.get(seconds, TimeUnit.SECONDS) }.getOrNull()
    }

    /** New temporary wallet T and the payer's signature over it. Blocking. */
    fun newPaidChannel(context: Context, payerKeyHex: String, payerEoa: String): Own? {
        if (appContext == null) appContext = context.applicationContext
        // SecureRandom failure closes the path. A zero or out-of-range scalar is refused by address() (parseKey: 0 < d < n).
        val tkRaw = runCatching { randomBytes(32) }.getOrNull() ?: return null
        val tk = hex(tkRaw)
        java.util.Arrays.fill(tkRaw, 0.toByte()) // intermediate bytes cleared (String copies cannot be cleared)
        val temp = runCatching { BeamioNativeEthSigner.address(tk) }.getOrNull() // TEMP local integration (A3): native only
            ?: return null
        val notAfter = System.currentTimeMillis() / 1000L + PAY_VALID_SEC
        val text = payText(temp, notAfter)
        val sig = runCatching { BeamioNativeEthSigner.signEip191(payerKeyHex, text) }.getOrNull() // TEMP local integration (A2): no WebView fallback
            ?: return null
        val pay = JSONObject()
            .put("payer", payerEoa.lowercase())
            .put("notAfter", notAfter)
            .put("maxBytes", 0)
            .put("maxSeconds", 0)
            .put("sig", sig)
        return Own(newChannel(), tk, temp.lowercase(), pay.toString())
    }

    /** `voice_listen` v3 for one own channel on its relay. Blocking. */
    fun listenCommand(context: Context, own: Own, relay: Relay): JSONObject? {
        if (appContext == null) appContext = context.applicationContext
        val ts = System.currentTimeMillis() / 1000L
        val text = listenText(own.channel.sid, own.channel.wkB64, relay.domain, ts)
        val tempSig = runCatching { BeamioNativeEthSigner.signEip191(own.tkHex, text) }.getOrNull() // TEMP local integration (A2): no WebView fallback
            ?: return null
        val pay = runCatching { JSONObject(own.payJson) }.getOrNull() ?: return null
        return JSONObject()
            .put("command", "voice_listen")
            .put("v", 3)
            .put("sessionId", own.channel.sid)
            .put("wk", own.channel.wkB64)
            .put("timestamp", ts)
            .put("temp", own.tempAddress)
            .put("tempSig", tempSig)
            .put("pay", pay)
    }

    // MARK: - Accept wire

    private fun channelOf(o: JSONObject?): Channel? {
        o ?: return null
        val sid = o.optString("sid").lowercase()
        if (BeamioVoiceChannelV2.locator(sid) == null) return null
        val key = runCatching { Base64.decode(o.optString("key"), Base64.DEFAULT) }.getOrNull()
        val wk = runCatching { Base64.decode(o.optString("wk"), Base64.DEFAULT) }.getOrNull()
        if (key?.size != 32 || wk?.size != 32) return null
        return Channel(sid, b64(key), b64(wk))
    }

    private fun relayOf(domain: String, ip: String, keyB64: String): Relay? {
        val d = domain.trim().uppercase()
        if (d.isEmpty()) return null
        RelayNodes.node(d)?.let { return it }
        val armor = runCatching { String(Base64.decode(keyB64, Base64.DEFAULT), Charsets.UTF_8) }.getOrNull()
        if (armor == null || !armor.contains("BEGIN PGP PUBLIC KEY")) return null
        return Relay(d, BeamioSiCipherPost.normalizeIp(ip).orEmpty(), armor)
    }

    private fun ownOf(context: Context, o: JSONObject?): Own? {
        val c = channelOf(o) ?: return null
        val tk = BeamioChatWalletKeyStore.normalizeKey(o?.optString("tk"))
        val pay = o?.optJSONObject("pay") ?: return null
        if (tk.isEmpty()) return null
        val temp = runCatching { BeamioNativeEthSigner.address(tk) }.getOrNull() ?: return null // TEMP local integration (A3)
        return Own(c, tk, temp.lowercase(), pay.toString())
    }

    private fun peerOf(o: JSONObject?): Peer? {
        val c = channelOf(o) ?: return null
        val r = relayOf(o?.optString("relay").orEmpty(), o?.optString("relayIp").orEmpty(), o?.optString("relayKey").orEmpty())
            ?: return null
        return Peer(c, r)
    }

    /** Caller side: `accept.ch` → our two channels (with T) and the callee's two. Blocking. */
    fun callFromAccept(context: Context, callId: String, ch: JSONObject): Call? {
        val cv = ownOf(context, ch.optJSONObject("cv")) ?: return null
        val cV = ownOf(context, ch.optJSONObject("cV")) ?: return null
        val ev = peerOf(ch.optJSONObject("ev")) ?: return null
        val eV = peerOf(ch.optJSONObject("eV")) ?: return null
        return Call(callId, cv, cV, ev, eV)
    }

    private fun wire(c: Channel) = JSONObject().put("sid", c.sid).put("key", c.keyB64).put("wk", c.wkB64)

    /** Accept `ch` (callee side): the caller's two channels with T, our two with relays. */
    fun acceptChannels(cv: Own, cV: Own, ev: Own, eV: Own): JSONObject? {
        fun ownWire(o: Own): JSONObject? {
            val pay = runCatching { JSONObject(o.payJson) }.getOrNull() ?: return null
            return wire(o.channel).put("tk", "0x" + o.tkHex).put("pay", pay)
        }
        fun relayWire(o: Own): JSONObject? {
            val r = o.relay ?: return null
            return wire(o.channel)
                .put("relay", r.domain)
                .put("relayIp", r.ip)
                .put("relayKey", b64(r.armor.toByteArray(Charsets.UTF_8)))
        }
        return JSONObject()
            .put("cv", ownWire(cv) ?: return null)
            .put("cV", ownWire(cV) ?: return null)
            .put("ev", relayWire(ev) ?: return null)
            .put("eV", relayWire(eV) ?: return null)
    }

    /** `voice_channel_ready_v3` body for our two relays. */
    fun channelReadyBody(callId: String, voice: Relay, video: Relay): JSONObject = JSONObject()
        .put("type", "voice_channel_ready_v3")
        .put("callId", callId)
        .put("voice", voice.domain)
        .put("voiceIp", voice.ip)
        .put("voiceKey", b64(voice.armor.toByteArray(Charsets.UTF_8)))
        .put("video", video.domain)
        .put("videoIp", video.ip)
        .put("videoKey", b64(video.armor.toByteArray(Charsets.UTF_8)))

    /** The peer's relays from `voice_channel_ready_v3`. */
    fun relaysFromReady(json: JSONObject): Pair<Relay?, Relay?> = Pair(
        relayOf(json.optString("voice"), json.optString("voiceIp"), json.optString("voiceKey")),
        relayOf(json.optString("video"), json.optString("videoIp"), json.optString("videoKey")),
    )

    // MARK: - Relay node cache

    /**
     * Route keys of all nodes, handed over by the page (`setNativeVoiceRelayNodes`)
     * and cached for a cold start that answers without the page. Public data.
     */
    /** App context from [RelayNodes.attach] (callers without a context). */
    @Volatile var appContext: Context? = null


    object RelayNodes {
        private val lock = Any()
        /** Legacy web-written cache file, deleted once on the first attach. */
        private const val LEGACY_FILE = "beamio-voice-relays.json"
        /** The SDK-verified table is refreshed at most this often. */
        private const val TABLE_TTL_MS = 30_000L
        /** An empty table is not a normal table: it is retried after this, not after [TABLE_TTL_MS] (first install). */
        private const val EMPTY_RETRY_MS = 1_000L
        /** One published table, with the time it was loaded. */
        private class Snapshot(val relays: List<Relay>, val loadedAtMs: Long)
        @Volatile private var snapshot: Snapshot? = null
        /** True while the one background refresh runs; no second refresh starts meanwhile. */
        private val refreshing = AtomicBoolean(false)
        @Volatile private var legacyRemoved = false
        /** Injection points for unit tests: the clock, and the table loader (null means [BeamioChatPgpStore.loadSiNodes]). */
        @Volatile internal var clock: () -> Long = System::currentTimeMillis
        @Volatile internal var loader: ((Context) -> List<BeamioChatPgpStore.SiNode>)? = null

        fun attach(context: Context) {
            val app = context.applicationContext
            appContext = app
            if (!legacyRemoved) {
                legacyRemoved = true
                runCatching { File(app.filesDir, LEGACY_FILE).delete() }
            }
        }

        /**
         * Relays from the SDK-verified node table ([BeamioChatPgpStore.loadSiNodes]). A row needs a route key and a valid
         * domain; a row without a key never becomes a relay, because the wrap needs the key.
         */
        internal fun relaysFrom(nodes: List<BeamioChatPgpStore.SiNode>): List<Relay> = nodes.mapNotNull { n ->
            val ip = BeamioSiCipherPost.normalizeIp(n.ip) ?: return@mapNotNull null
            val domain = n.domain.trim()
            val armor = n.armoredPublicKey
            if (BeamioSiEndpoint.host(domain) == null || !armor.contains("BEGIN PGP PUBLIC KEY")) null
            else Relay(domain.uppercase(), ip, armor)
        }

        /**
         * Bridge nudge (`setNativeVoiceRelayNodes`): the page's list is ignored. Nothing is stored or written; only the
         * SDK refreshes its verified table. The kick is asynchronous and the SDK writes its table later, so the
         * table is not reset here: a read before that write would publish the old table as fresh for [TABLE_TTL_MS].
         * The new table is picked up at the next TTL refresh after the SDK writes it.
         */
        @Suppress("UNUSED_PARAMETER")
        fun saveFromBridge(context: Context, json: String) {
            attach(context)
            BeamioGuardianRoster.kick(context.applicationContext)
        }

        /**
         * The current relays. A published table is returned at once, even when stale. A stale table (older than
         * [TABLE_TTL_MS], an empty one older than [EMPTY_RETRY_MS], or one loaded at a later clock time, which means
         * the clock went back) also starts one background refresh, and never a second one at the same time. Only the
         * first read, with no table published yet, loads synchronously. The media path calls this every frame, so a
         * frame never waits for a table load.
         */
        fun all(): List<Relay> {
            val current = snapshot ?: return readFirst()
            val age = clock() - current.loadedAtMs
            val expired = if (current.relays.isEmpty()) age >= EMPTY_RETRY_MS else age >= TABLE_TTL_MS
            val stale = age < 0 || expired
            if (stale) startRefresh()
            return current.relays
        }

        private fun readFirst(): List<Relay> {
            synchronized(lock) {
                snapshot?.let { return it.relays }
                val ctx = appContext ?: return emptyList()
                val loaded = load(ctx)
                snapshot = Snapshot(loaded, clock())
                return loaded
            }
        }

        private fun startRefresh() {
            if (!refreshing.compareAndSet(false, true)) return
            val ctx = appContext
            if (ctx == null) {
                refreshing.set(false)
                return
            }
            Thread({
                try {
                    val loaded = load(ctx)
                    synchronized(lock) { snapshot = Snapshot(loaded, clock()) }
                } catch (_: Exception) {
                    // Keep the table already published; the next stale read tries again.
                } finally {
                    refreshing.set(false)
                }
            }, "relay-table-refresh").apply { isDaemon = true }.start()
        }

        private fun load(ctx: Context): List<Relay> =
            relaysFrom(loader?.invoke(ctx) ?: BeamioChatPgpStore.loadSiNodes(ctx))

        fun node(domain: String): Relay? {
            val want = domain.uppercase()
            return all().firstOrNull { it.domain == want }
        }

        private fun norm(s: String) = s.replace("\r", "").trim()

        /**
         * One relay from [pool]: a warm node first (no probe), else one live probe through the SDK ([BeamioSiCipherPost.getRandomNode]).
         * Null when the pool is empty or nothing answers. Never returns a node that was not probed or warm.
         */
        internal fun liveOne(
            pool: List<Relay>,
            excludeIps: Set<String>,
            warm: () -> Collection<String> = { network.conet.chat.BeamioEntryPool.warmIps() },
            probe: (List<BeamioChatPgpStore.SiNode>, Set<String>) -> BeamioChatPgpStore.SiNode? =
                { nodes, skip -> BeamioSiCipherPost.getRandomNode(nodes, skip) },
        ): Relay? {
            if (pool.isEmpty()) return null
            // Warm nodes first, with no network. A live probe runs only when no pool node is warm.
            val warmIps = warm().toSet()
            pool.filter { it.ip in warmIps }.randomOrNull()?.let { return it }
            val probed = probe(
                pool.map { BeamioChatPgpStore.SiNode(it.ip, it.domain, "", it.armor) },
                excludeIps,
            ) ?: return null
            val ip = BeamioSiCipherPost.normalizeIp(probed.ip) ?: return null
            return pool.firstOrNull { it.ip == ip }
        }

        /** A relay that is none of [excludeIps] and serves none of [excludeArmors]. Warm first, then one live probe. */
        fun pick(excludeIps: Set<String>, excludeArmors: List<String>): Relay? {
            val avoid = excludeArmors.map { norm(it) }.filter { it.isNotEmpty() }.toSet()
            val pool = all().filter { it.ip !in excludeIps && norm(it.armor) !in avoid }
            return liveOne(pool, excludeIps)
        }

        /** IPs of the nodes serving [routeArmor] (a mailbox). */
        fun ipsOf(routeArmor: String): Set<String> {
            val want = norm(routeArmor)
            if (want.isEmpty()) return emptySet()
            return all().filter { norm(it.armor) == want }.map { it.ip }.toSet()
        }
    }

    // MARK: - Chat message to the peer's mailbox

    /**
     * Sign (our wallet), encrypt to the peer's user PGP, wrap to the peer's
     * mailbox route key, post through an entry that is neither mailbox: the
     * same path as every chat message. Blocking.
     */
    fun postChatMessage(
        context: Context,
        text: String,
        localEoa: String,
        peerUserPgp: String,
        peerRoute: String,
        noPush: Boolean,
    ): Boolean {
        if (!peerUserPgp.contains("BEGIN PGP PUBLIC KEY") || !peerRoute.contains("BEGIN PGP PUBLIC KEY")) return false
        val app = context.applicationContext
        val host = BeamioOpenPgpHost.shared(app)
        val sig = waitResult { done -> BeamioConetChatSignBroker.requestEip191(text, 10_000L) { done(it) } } ?: return false
        if (!BeamioNativeEthSigner.signedBy(text, sig, localEoa)) {
            Log.w(TAG, "postChatMessage not sent: self-check signer mismatch (redacted)")
            return false
        }
        val envelope = JSONObject()
            .put("timestamp", System.currentTimeMillis())
            .put("text", text)
            .put("from", localEoa)
            .put("signMessage", sig)
            .toString()
        val userArmor = waitResult { host.encryptUtf8JsonBase64(envelope, peerUserPgp, it) }
        if (userArmor == null || !userArmor.contains("BEGIN PGP MESSAGE")) return false
        val armor = waitResult { host.wrapArmorToMailboxWork(userArmor, peerRoute, noPush, it) }
        if (armor == null || !armor.contains("BEGIN PGP MESSAGE")) return false
        val secrets = BeamioChatPgpStore.load(app) ?: return false
        val exclude = buildSet {
            addAll(RelayNodes.ipsOf(peerRoute))
            BeamioSiCipherPost.normalizeIp(secrets.mailboxIp)?.let { add(it) }
        }
        return BeamioSiCipherPost.post(armor, BeamioNativeVoiceSignaling.rosterOf(secrets), exclude, 4, null, 8_000L).ok
    }

    /** Stored wallet key of [eoa], or null. */
    fun payerKey(context: Context, eoa: String): String? =
        BeamioChatWalletKeyStore.load(context.applicationContext)
            ?.takeIf { it.eoa.trim().lowercase() == eoa.lowercase() }
            ?.privateKeyHex
}
