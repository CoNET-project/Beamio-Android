package com.beamio.app

import network.conet.chat.BeamioSiCipherPost
import org.json.JSONObject
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

/** Ordinary HTTP /post and SSE only. Network errors remain unknown, never a successful no-record. */
internal object VoiceV4RelayHttp {
    fun post(entryIp: String, armored: String): VoiceV4RelayReply {
        if (!com.beamio.app.qa.QaWriteGuard.nativeWriteAllowed("voice-v4-post", entryIp))
            return VoiceV4RelayReply.Unknown
        var connection: HttpURLConnection? = null
        return try {
            val url = BeamioSiCipherPost.postUrl(entryIp) ?: return VoiceV4RelayReply.Unknown
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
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
            }.getOrNull() ?: return VoiceV4RelayReply.Unknown
            VoiceV4RelayReply.parse(code, response)
        } catch (_: Exception) { VoiceV4RelayReply.Unknown }
        finally { connection?.disconnect() }
    }

    /** Blocking reader. The caller owns its worker thread and can close the returned connection on terminal. */
    fun listen(entryIp: String, armoredCommand: String, sid: String, live: () -> Boolean,
               onEvent: (VoiceV4SseParser.Event) -> Unit): Boolean {
        if (!com.beamio.app.qa.QaWriteGuard.nativeWriteAllowed("voice-v4-listen", entryIp)) return false
        var connection: HttpURLConnection? = null
        return try {
            val url = BeamioSiCipherPost.postUrl(entryIp) ?: return false
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 12_000
                readTimeout = 12_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Accept", "text/event-stream")
            }
            connection.outputStream.use {
                it.write(JSONObject().put("data", armoredCommand).toString().toByteArray(Charsets.UTF_8))
            }
            if (connection.responseCode !in 200..299) return false
            val parser = VoiceV4SseParser(sid)
            val ready = VoiceV4ListenReadyGate()
            InputStreamReader(connection.inputStream, Charsets.UTF_8).use { reader ->
                val buffer = CharArray(4096)
                while (live()) {
                    val count = reader.read(buffer)
                    if (count < 0) break
                    parser.feed(String(buffer, 0, count)).forEach { event ->
                        ready.observe(event)
                        if (ready.ready) onEvent(event)
                    }
                }
            }
            ready.ready
        } catch (_: Exception) { false }
        finally { connection?.disconnect() }
    }
}
