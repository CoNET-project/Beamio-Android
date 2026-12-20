package com.beamio.app

import org.json.JSONObject
import java.util.concurrent.atomic.AtomicReference

/**
 * C3 `voiceV4NativeCallLive` (contract): the page learns whether this device has a call, so it can grey out its dial button.
 * "Live" is the shared busy function's answer ([BeamioNativeBusy]). The event carries only `{live}` (no account field) and
 * is sent only when the value changes; the single dispatch point is `MainActivity.publishNativeCallLiveIfChanged`.
 */
internal object BeamioNativeCallLive {
    const val EVENT = "voiceV4NativeCallLive"

    /** The value last reported to the page, by an event. Null until the first report. */
    private val reported = AtomicReference<Boolean?>(null)

    /** Records [live] as reported and says whether it differs from the value before (the first value always differs). */
    fun changed(live: Boolean): Boolean = reported.getAndSet(live) != live

    fun eventPayload(live: Boolean): JSONObject = JSONObject().put("action", EVENT).put("live", live)

    /** Pushes `{live}` through [send] only when the value differs from the one last reported. Returns true when it sent. */
    fun publishIfChanged(live: Boolean, send: (JSONObject) -> Unit): Boolean {
        if (!changed(live)) return false
        send(eventPayload(live))
        return true
    }

    /** C4: a query answer also tells the page the value, so the next event is compared with what the page now holds. */
    fun record(live: Boolean) {
        reported.set(live)
    }

    /** The query's `result`: `{live}` only. */
    fun queryResult(live: Boolean): JSONObject = JSONObject().put("live", live)
}
