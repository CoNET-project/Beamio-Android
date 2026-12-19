package com.beamio.app

import org.json.JSONObject

/**
 * Process-level, bounded record of the start keys already acted on (shell A, two-channel dedupe). LRU by access: when
 * [capacity] is exceeded the least recently used key is dropped first. A dropped key seen again is allowed again; that is
 * a known limit. The SDK's startFromStore stays the idempotency guard for the account. Lives only as long as the process.
 */
internal class StartOnceGate(private val capacity: Int = 64) {
    private val seen = object : LinkedHashMap<String, Boolean>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean = size > capacity
    }

    /** True only for the first claim of [key] while it is still remembered. A repeat refreshes its place. */
    @Synchronized
    fun claim(key: String): Boolean {
        if (seen[key] != null) return false
        seen[key] = true
        return true
    }

    /** Gives [key] back after its start was not reported, so the next trigger may start again (VC202 plan C). */
    @Synchronized
    fun release(key: String) {
        seen.remove(key)
    }
}

/**
 * The cold-start attempt and its bounded retries (protocol 2/3). The first call to [takeAttempt] is the cold start of
 * the process. A retry is allowed only after an attempt that has finished without starting the SDK, and each event class
 * ([Event]) gets exactly one retry per process. While an attempt is still in flight no retry is taken. There are no timers.
 */
internal class ColdStartRetry {
    enum class Event { FOREGROUND, UNLOCK }

    private var attempted = false
    private var inFlight = false
    private var started = false
    private val fired = HashSet<Event>()

    /** True once per process: the caller then runs the cold start. */
    @Synchronized
    fun takeAttempt(): Boolean {
        if (attempted) return false
        attempted = true
        inFlight = true
        return true
    }

    /** True once per [event] class, and only when the last attempt finished without starting the SDK. */
    @Synchronized
    fun takeRetry(event: Event): Boolean {
        if (!attempted || inFlight || started) return false
        return fired.add(event)
    }

    /** Called when an attempt has finished. [ok] is true only if the SDK reported the start. */
    @Synchronized
    fun recordResult(ok: Boolean) {
        inFlight = false
        if (ok) started = true
    }
}

/**
 * Start keys for the shell's triggers. Each key names one event, so the same event seen on either channel, or twice on
 * one channel, starts the SDK once. Pure functions: the callers decide what to do with the key.
 */
internal object ChatStartKeys {
    fun ackKey(command: String, reqId: String): String = "start|$command|$reqId"

    /** [key] within one page generation: the same event in another generation is a different key (see [ChatStartCore]). */
    fun scoped(generation: Long, key: String): String = "g$generation|$key"

    /** The bare ack of the SDK's chat envelope `{action:"chatModuleEvent", event:{...}}`, or null when there is no `event`. */
    fun unwrapAck(emitted: JSONObject): JSONObject? = emitted.optJSONObject("event")

    /**
     * The start key of a bare ack from either channel, or null when the ack must not start the SDK ([ChatStartTrigger.shouldStart]).
     * The same ack on the window channel and on the chat channel gives the same key, so it starts the SDK once.
     */
    fun startKey(command: String, ack: JSONObject, expectedReqId: String?): String? {
        if (!ChatStartTrigger.shouldStart(command, ack, expectedReqId)) return null
        return ackKey(command, expectedReqId ?: return null)
    }

    /**
     * The SDK's `nativeAccountCreateResult` with ok true, read from its envelope `{action:"chatModuleEvent", event:{...}}`
     * (the shape the module's nativeObserver receives). A failed result, another type, or a missing reqId gives null.
     */
    fun nativeCreateKey(emitted: JSONObject): String? {
        val event = emitted.optJSONObject("event") ?: return null
        if (event.optString("type") != "nativeAccountCreateResult") return null
        if (!event.optBoolean("ok", false)) return null
        val id = reqIdText(event.opt("reqId")) ?: return null
        return ackKey("nativeAccountCreateResult", id)
    }

    /** The shell's own `accountCreateRegister` answer. Only an ok answer with a reqId gives a key. */
    fun accountRegisterKey(reqId: Any?, ack: JSONObject): String? {
        if (!ack.optBoolean("ok", false)) return null
        val id = reqIdText(reqId) ?: return null
        return ackKey("accountCreateRegister", id)
    }

    private fun reqIdText(raw: Any?): String? {
        if (raw == null || raw == JSONObject.NULL) return null
        return raw.toString().trim().takeIf { it.isNotEmpty() }
    }
}
