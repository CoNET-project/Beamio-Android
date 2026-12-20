package com.beamio.app

import network.conet.chat.BeamioEntryPool
import network.conet.chat.EntryFailureKind
import network.conet.chat.EntryOutcomeReport
import network.conet.chat.EntryPostTarget
import network.conet.chat.EntryTransport
import org.json.JSONObject
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Relay POST and SSE over the SDK's validated addresses. A node is tried on its http address first, then on
 * https. Falling back to the next address of the same node is allowed only where the node cannot have received the
 * request (NOT_SENT, REDIRECT, INTERCEPTED), or where the caller allows a possible resend (UNCERTAIN with
 * [uncertainResend]). A JSON answer from the node is never a reason to fall back. Every attempt is reported to the pool.
 */
internal object VoiceV4RelayHttp {
    /** Connect timeout of a plain (http, IP) address. */
    internal const val PLAIN_CONNECT_MS = 2_000

    /** Seam: production asks the SDK for validated addresses; JVM tests inject their own. */
    internal var targetsOf: (String, Boolean) -> List<EntryPostTarget> =
        { domain, singleAttempt -> BeamioEntryPool.postTargets(domain, singleAttempt) }

    /** Seam: production reports each attempt to the SDK pool. */
    internal var outcomeSink: (EntryOutcomeReport) -> Unit = { BeamioEntryPool.reportOutcome(it) }

    /** Closing a call or migrating a sid must stop its old SSE reader before another one owns it. */
    class ListenHandle {
        private val closed = AtomicBoolean(false)
        @Volatile private var connection: HttpURLConnection? = null

        fun isLive(): Boolean = !closed.get()
        fun cancel() {
            closed.set(true)
            synchronized(this) { connection?.disconnect(); connection = null }
        }
        internal fun attach(next: HttpURLConnection): Boolean = synchronized(this) {
            if (closed.get()) false else { connection = next; true }
        }
        internal fun release(next: HttpURLConnection?) = synchronized(this) {
            if (connection === next) connection = null
        }
    }

    /**
     * One attempt against one address. [connection] is set only for an accepted SSE stream, which the caller reads and
     * closes. [cancelled] means the listen handle was closed before anything was sent.
     */
    internal class Attempt(
        val status: Int?,
        val contentType: String?,
        val body: String,
        val failure: EntryFailureKind?,
        val latencyMs: Long,
        val cancelled: Boolean,
        val connection: HttpURLConnection? = null,
    )

    fun post(entryDomain: String, armored: String,
             connect: (URL) -> HttpURLConnection = ::connect): VoiceV4RelayReply =
        postResponse(entryDomain, armored, connect) { code, body -> VoiceV4RelayReply.parse(code, body) }
            ?: VoiceV4RelayReply.Unknown

    /**
     * Detailed media POST classification. Only an explicit HTTP 200 ok:true is success. [singleAttempt] true (media
     * frames) gives one address only, so a frame never tries two addresses of one node.
     */
    fun postDetailed(entryDomain: String, armored: String,
                     connect: (URL) -> HttpURLConnection = ::connect,
                     connectTimeoutMs: Int = 6_000,
                     readTimeoutMs: Int = 6_000,
                     totalMs: Long = 0L,
                     singleAttempt: Boolean = false,
                     uncertainResend: Boolean = true): VoiceMediaPostResult {
        val started = System.nanoTime()
        val payload = JSONObject().put("data", armored).toString().toByteArray(Charsets.UTF_8)
        // R9: a budgeted media attempt has one total limit; the guard cuts the connection there. Other POSTs pass 0.
        val guard = if (totalMs > 0L) VoiceV4AttemptGuard(totalMs) else null
        val last = try {
            sendPlanned(entryDomain, singleAttempt, uncertainResend) { target ->
                attempt(target, payload, connect, connectTimeoutMs, readTimeoutMs, sse = false) { conn ->
                    guard?.attach(conn)
                    true
                }
            }
        } finally {
            guard?.finish()
        }
        if (last == null) return VoiceMediaPostResult(VoiceV4RelayReply.Unknown, elapsedMs(started), null, false, null)
        val status = last.status
        return VoiceMediaPostResult.classify(status, status != null && status > 0, last.body, elapsedMs(started))
    }

    fun postJson(entryDomain: String, armored: String,
                 connect: (URL) -> HttpURLConnection = ::connect): JSONObject? =
        postResponse(entryDomain, armored, connect) { code, body ->
            if (code in 200..299) JSONObject(body) else null
        }

    private fun <T> postResponse(entryDomain: String, armored: String, connect: (URL) -> HttpURLConnection,
                                 decode: (Int, String) -> T?): T? {
        val payload = JSONObject().put("data", armored).toString().toByteArray(Charsets.UTF_8)
        val last = sendPlanned(entryDomain, singleAttempt = false, uncertainResend = true) { target ->
            attempt(target, payload, connect, 6_000, 6_000, sse = false) { true }
        } ?: return null
        val code = last.status ?: return null
        return try { decode(code, last.body) } catch (_: Exception) { null }
    }

    /**
     * Blocking reader. The caller owns its worker thread and can close the returned connection on terminal.
     * A response that is not an SSE stream is classified by [onReply] (its error code, if any), then returns false.
     */
    fun listen(entryDomain: String, armoredCommand: String, sid: String, live: () -> Boolean,
               onEvent: (VoiceV4SseParser.Event) -> Unit, handle: ListenHandle = ListenHandle(),
               connect: (URL) -> HttpURLConnection = ::connect,
               onReply: (VoiceV4RelayReply) -> Unit = {}): Boolean {
        if (!handle.isLive()) return false
        val payload = JSONObject().put("data", armoredCommand).toString().toByteArray(Charsets.UTF_8)
        val last = sendPlanned(entryDomain, singleAttempt = false, uncertainResend = true) { target ->
            attempt(target, payload, connect, 12_000, 12_000, sse = true) { conn -> handle.attach(conn) }
        } ?: return false
        val stream = last.connection
        if (stream == null) {
            val code = last.status
            if (!last.cancelled && code != null) onReply(VoiceV4RelayReply.parse(code, last.body))
            return false
        }
        return try {
            val parser = VoiceV4SseParser(sid)
            val ready = VoiceV4ListenReadyGate()
            InputStreamReader(stream.inputStream, Charsets.UTF_8).use { reader ->
                val buffer = CharArray(4096)
                while (handle.isLive() && live()) {
                    val count = reader.read(buffer)
                    if (count < 0) break
                    parser.feed(String(buffer, 0, count)).forEach { event ->
                        ready.observe(event)
                        if (handle.isLive() && live() && ready.ready) onEvent(event)
                    }
                }
            }
            ready.ready && handle.isLive() && live()
        } catch (_: Exception) { false }
        finally { handle.release(stream); stream.disconnect() }
    }

    /**
     * Tries the node's planned addresses in order. Moves on only where [Attempt.failure] allows it; a node's
     * answer, or an uncertain send that may not be resent, ends the walk. Returns the last attempt, null with no address.
     */
    private fun sendPlanned(domain: String, singleAttempt: Boolean, uncertainResend: Boolean,
                            run: (EntryPostTarget) -> Attempt): Attempt? {
        var last: Attempt? = null
        for (target in targetsOf(domain, singleAttempt)) {
            val tried = run(target)
            if (!tried.cancelled) outcomeSink(outcomeOf(domain, target.transport, tried))
            last = tried
            if (tried.cancelled || tried.connection != null) return tried
            when (tried.failure) {
                EntryFailureKind.NOT_SENT, EntryFailureKind.REDIRECT, EntryFailureKind.INTERCEPTED -> continue
                EntryFailureKind.UNCERTAIN -> if (uncertainResend) continue else return tried
                else -> return tried
            }
        }
        return last
    }

    /**
     * One POST to one address. Order: create the connection, attach it (listen only), connect() before any body byte,
     * write the fixed-length body, read the answer. A failure before the body leaves is NOT_SENT; after it, UNCERTAIN.
     */
    private fun attempt(target: EntryPostTarget, payload: ByteArray, connect: (URL) -> HttpURLConnection,
                        connectTimeoutMs: Int, readTimeoutMs: Int, sse: Boolean,
                        attach: (HttpURLConnection) -> Boolean): Attempt {
        val started = System.nanoTime()
        var connection: HttpURLConnection? = null
        var keep = false
        var status: Int? = null
        var type: String? = null
        var body = ""
        var failure: EntryFailureKind? = null
        var cancelled = false
        var kept: HttpURLConnection? = null
        var bodySent = false
        try {
            // A plain-address connect that takes longer than 2 s is NOT_SENT; the caller's limit can only shorten it.
            val connectMs = if (target.transport == EntryTransport.HTTP_IP) minOf(connectTimeoutMs, PLAIN_CONNECT_MS) else connectTimeoutMs
            val conn = connect(target.url).apply {
                requestMethod = "POST"
                instanceFollowRedirects = false
                connectTimeout = connectMs
                readTimeout = readTimeoutMs
                doOutput = true
                // Fixed length: the system never re-sends the body on its own; a resend is decided by the caller.
                setFixedLengthStreamingMode(payload.size)
                setRequestProperty("Content-Type", "application/json")
                if (sse) setRequestProperty("Accept", "text/event-stream")
            }
            connection = conn
            if (!attach(conn)) {
                cancelled = true
            } else {
                conn.connect()
                bodySent = true
                conn.outputStream.use { it.write(payload) }
                status = conn.responseCode.takeIf { it > 0 }
                if (status == null) {
                    failure = EntryFailureKind.UNCERTAIN
                } else {
                    val code = status
                    type = conn.contentType?.substringBefore(';')?.trim()
                    if (sse && code in 200..299 && type == "text/event-stream") {
                        kept = conn
                        keep = true
                    } else {
                        body = runCatching {
                            (if (code in 200..299) conn.inputStream else conn.errorStream)
                                ?.bufferedReader()?.use { it.readText() }.orEmpty()
                        }.getOrDefault("")
                        failure = classify(target.transport, code, type, body)
                    }
                }
            }
        } catch (_: Exception) {
            if (failure == null) failure = if (bodySent) EntryFailureKind.UNCERTAIN else EntryFailureKind.NOT_SENT
        } finally {
            if (!keep) connection?.disconnect()
        }
        return Attempt(status, type, body, failure, elapsedMs(started), cancelled, kept)
    }

    /**
     * A 3xx or an HTML/non-JSON answer on the plain address means the node did not answer. A node's /post success is sent as
     * text/html with a JSON or empty body, so the content type alone never marks a 2xx as intercepted: only a body whose
     * first non-blank character is `<` does.
     */
    internal fun classify(transport: EntryTransport, code: Int, type: String?, body: String): EntryFailureKind? {
        val json = runCatching { JSONObject(body) }.isSuccess
        return when {
            code in 300..399 -> EntryFailureKind.REDIRECT
            code in 200..299 && body.trimStart().startsWith("<") -> EntryFailureKind.INTERCEPTED
            code in 200..299 -> null
            json -> EntryFailureKind.BUSINESS_ERROR
            transport == EntryTransport.HTTP_IP -> EntryFailureKind.INTERCEPTED
            else -> EntryFailureKind.HTTP_ERROR
        }
    }

    /** A JSON answer or a 2xx is success for the transport; a business answer never changes the transport state. */
    private fun outcomeOf(domain: String, transport: EntryTransport, a: Attempt) = EntryOutcomeReport(
        domain = domain,
        transport = transport,
        ok = a.failure == null && a.status != null && a.status in 200..299,
        latencyMs = a.latencyMs.toInt(),
        failureKind = a.failure,
    )

    private fun elapsedMs(startedNanos: Long): Long = ((System.nanoTime() - startedNanos) / 1_000_000L).coerceAtLeast(0L)

    internal fun connect(approved: URL): HttpURLConnection = approved.openConnection() as HttpURLConnection
}
