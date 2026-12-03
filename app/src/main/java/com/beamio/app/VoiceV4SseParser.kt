package com.beamio.app

import org.json.JSONObject
import java.util.Base64

/** Bounded parser for SI voice_ready and SSE B chunks on one bound receiving sid. */
internal class VoiceV4SseParser(private val sid: String) {
    sealed class Event {
        data object Ready : Event()
        data class Blob(val bytes: ByteArray) : Event()
    }
    private val pending = StringBuilder()
    private var dropping = false

    fun feed(chunk: String): List<Event> {
        pending.append(chunk)
        val events = ArrayList<Event>()
        while (true) {
            val crlf = pending.indexOf("\r\n\r\n")
            val lf = pending.indexOf("\n\n")
            val delimiter = when {
                crlf >= 0 && (lf < 0 || crlf <= lf) -> crlf to 4
                lf >= 0 -> lf to 2
                else -> null
            } ?: break
            val block = if (delimiter.first <= 65_536) pending.substring(0, delimiter.first) else null
            pending.delete(0, delimiter.first + delimiter.second)
            if (dropping) { dropping = false; continue }
            if (block != null) parse(block)?.let(events::add)
        }
        if (pending.length > 65_536) {
            pending.clear()
            dropping = true
        }
        return events
    }

    private fun parse(block: String): Event? = try {
        val data = block.lineSequence().map { it.trimEnd('\r') }
            .filter { it.startsWith("data:") }.map { it.removePrefix("data:").trim() }.joinToString("\n")
        val json = JSONObject(data)
        when {
            json.opt("ok") == true && json.optString("type") == "voice_ready" &&
                json.opt("listen") == 3 && json.opt("v") == 2 &&
                json.optString("sessionId") == sid -> Event.Ready
            json.optString("t") == "c" -> {
                val encoded = json.optString("d")
                if (encoded.length !in 344..11_948) null else {
                    val bytes = Base64.getDecoder().decode(encoded)
                    if (bytes.size !in 256..8960 || bytes.size % 256 != 0 ||
                        Base64.getEncoder().encodeToString(bytes) != encoded) null else Event.Blob(bytes)
                }
            }
            else -> null
        }
    } catch (_: Exception) { null }
}
