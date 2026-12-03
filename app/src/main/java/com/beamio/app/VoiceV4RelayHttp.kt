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

    fun postJson(entryDomain: String, armored: String,
                 connect: (URL) -> HttpURLConnection = ::connect): JSONObject? =
        postResponse(entryDomain, armored, connect) { code, body ->
            if (code in 200..299) JSONObject(body) else null
        }

    private fun <T> postResponse(entryDomain: String, armored: String, connect: (URL) -> HttpURLConnection,
                                 decode: (Int, String) -> T?): T? {
        val url = endpoint(entryDomain) ?: return null
        if (!com.beamio.app.qa.QaWriteGuard.nativeWriteAllowed("voice-v4-post", url.host)) return null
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

    /** Blocking reader. The caller owns its worker thread and can close the returned connection on terminal. */
    fun listen(entryDomain: String, armoredCommand: String, sid: String, live: () -> Boolean,
               onEvent: (VoiceV4SseParser.Event) -> Unit, handle: ListenHandle = ListenHandle(),
               connect: (URL) -> HttpURLConnection = ::connect): Boolean {
        val url = endpoint(entryDomain) ?: return false
        if (!com.beamio.app.qa.QaWriteGuard.nativeWriteAllowed("voice-v4-listen", url.host)) return false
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
            if (connection.responseCode !in 200..299 ||
                connection.contentType?.substringBefore(';')?.trim() != "text/event-stream") return false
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

    private fun endpoint(domain: String) = BeamioSiEndpoint.postUrl(domain)?.let(BeamioSiEndpoint::parsePostUrl)

    internal fun connect(approved: URL): HttpURLConnection = approved.openConnection() as HttpURLConnection
}
