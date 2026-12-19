package com.beamio.app

import network.conet.chat.BeamioSiEndpoint
import org.json.JSONObject
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/** Ordinary HTTP /post and SSE only. Network errors remain unknown, never a successful no-record. */
internal object VoiceV4RelayHttp {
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

    fun post(entryDomain: String, armored: String,
             connect: (URL) -> HttpURLConnection = ::connect): VoiceV4RelayReply =
        postResponse(entryDomain, armored, connect) { code, body -> VoiceV4RelayReply.parse(code, body) }
            ?: VoiceV4RelayReply.Unknown

    /** Detailed media POST classification. Only an explicit HTTP 200 ok:true is success. */
    fun postDetailed(entryDomain: String, armored: String,
                     connect: (URL) -> HttpURLConnection = ::connect,
                     connectTimeoutMs: Int = 6_000,
                     readTimeoutMs: Int = 6_000,
                     totalMs: Long = 0L): VoiceMediaPostResult {
        val started = System.nanoTime()
        val url = endpoint(entryDomain) ?: return VoiceMediaPostResult(
            VoiceV4RelayReply.Unknown, elapsedMs(started), null, false, null,
        )
        // R9: a budgeted media attempt has one total limit; the guard cuts the connection there. Other POSTs pass 0.
        val guard = if (totalMs > 0L) VoiceV4AttemptGuard(totalMs) else null
        var connection: HttpURLConnection? = null
        var status: Int? = null
        var body = ""
        var gotResponse = false
        try {
            connection = connect(url).apply {
                requestMethod = "POST"
                instanceFollowRedirects = false
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
            guard?.attach(connection)
            val request = JSONObject().put("data", armored).toString().toByteArray(Charsets.UTF_8)
            connection.outputStream.use { it.write(request) }
            status = connection.responseCode
            gotResponse = status != null && status!! > 0
            body = runCatching {
                (if (status in 200..299) connection.inputStream else connection.errorStream)
                    ?.bufferedReader()?.use { it.readText() }.orEmpty()
            }.getOrDefault("")
        } catch (_: Exception) {
            // Retain an HTTP status already received; otherwise this is a no-response transport failure.
        } finally {
            guard?.finish()
            connection?.disconnect()
        }
        return VoiceMediaPostResult.classify(status, gotResponse, body, elapsedMs(started))
    }

    private fun elapsedMs(startedNanos: Long): Long = ((System.nanoTime() - startedNanos) / 1_000_000L).coerceAtLeast(0L)

    fun postJson(entryDomain: String, armored: String,
                 connect: (URL) -> HttpURLConnection = ::connect): JSONObject? =
        postResponse(entryDomain, armored, connect) { code, body ->
            if (code in 200..299) JSONObject(body) else null
        }

    private fun <T> postResponse(entryDomain: String, armored: String, connect: (URL) -> HttpURLConnection,
                                 decode: (Int, String) -> T?): T? {
        val url = endpoint(entryDomain) ?: return null
        var connection: HttpURLConnection? = null
        return try {
            connection = connect(url).apply {
                requestMethod = "POST"
                instanceFollowRedirects = false
                connectTimeout = 6_000
                readTimeout = 6_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
            val body = JSONObject().put("data", armored).toString().toByteArray(Charsets.UTF_8)
            connection.outputStream.use { it.write(body) }
            val code = connection.responseCode
            val response = runCatching {
                (if (code in 200..299) connection.inputStream else connection.errorStream)
                    ?.bufferedReader()?.use { it.readText() }.orEmpty()
            }.getOrNull() ?: return null
            decode(code, response)
        } catch (_: Exception) { null }
        finally { connection?.disconnect() }
    }

    /**
     * Blocking reader. The caller owns its worker thread and can close the returned connection on terminal.
     * A response that is not an SSE stream is classified by [onReply] (its error code, if any), then returns false.
     */
    fun listen(entryDomain: String, armoredCommand: String, sid: String, live: () -> Boolean,
               onEvent: (VoiceV4SseParser.Event) -> Unit, handle: ListenHandle = ListenHandle(),
               connect: (URL) -> HttpURLConnection = ::connect,
               onReply: (VoiceV4RelayReply) -> Unit = {}): Boolean {
        val url = endpoint(entryDomain) ?: return false
        var connection: HttpURLConnection? = null
        return try {
            if (!handle.isLive()) return false
            connection = connect(url).apply {
                requestMethod = "POST"
                instanceFollowRedirects = false
                connectTimeout = 12_000
                readTimeout = 12_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Accept", "text/event-stream")
            }
            if (!handle.attach(connection)) return false
            connection.outputStream.use {
                it.write(JSONObject().put("data", armoredCommand).toString().toByteArray(Charsets.UTF_8))
            }
            val status = connection.responseCode
            if (status !in 200..299 ||
                connection.contentType?.substringBefore(';')?.trim() != "text/event-stream") {
                onReply(replyOf(status, connection))
                return false
            }
            val parser = VoiceV4SseParser(sid)
            val ready = VoiceV4ListenReadyGate()
            InputStreamReader(connection.inputStream, Charsets.UTF_8).use { reader ->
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
        finally { handle.release(connection); connection?.disconnect() }
    }

    private fun replyOf(status: Int, connection: HttpURLConnection): VoiceV4RelayReply {
        val body = runCatching {
            (if (status in 200..299) connection.inputStream else connection.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
        }.getOrDefault("")
        return VoiceV4RelayReply.parse(status, body)
    }

    private fun endpoint(domain: String) = BeamioSiEndpoint.postUrl(domain)?.let(BeamioSiEndpoint::parsePostUrl)

    internal fun connect(approved: URL): HttpURLConnection = approved.openConnection() as HttpURLConnection
}
