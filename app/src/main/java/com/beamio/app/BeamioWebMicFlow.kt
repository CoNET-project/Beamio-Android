package com.beamio.app

import android.view.KeyEvent
import android.view.MotionEvent
import android.webkit.PermissionRequest
import kotlin.math.hypot

/**
 * The chat voice message credential: one completed tap on the chat WebView. It is observed, never consumed.
 *
 * A new touch sequence (DOWN) voids any earlier credential. Scrolling past the touch slop, a second finger, a cancelled
 * sequence, a touch outside the WebView and the back key leave no credential. Enter or D-pad centre released counts as a
 * tap. The credential is spent by one grant and cleared when the device becomes busy, the activity stops, or the main
 * document changes. There is no time threshold.
 */
internal class BeamioWebMicCredential(private val slop: Float) {
    private var available = false
    private var tracking = false
    private var multiTouch = false
    private var downX = 0f
    private var downY = 0f

    fun onTouch(action: Int, pointerCount: Int, x: Float, y: Float, inWebView: Boolean) {
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                available = false
                multiTouch = false
                tracking = inWebView
                downX = x
                downY = y
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                multiTouch = true
                tracking = false
            }
            MotionEvent.ACTION_MOVE -> {
                if (tracking && (pointerCount > 1 || moved(x, y))) tracking = false
            }
            MotionEvent.ACTION_UP -> {
                if (tracking && !multiTouch && pointerCount == 1 && !moved(x, y)) available = true
                tracking = false
            }
            MotionEvent.ACTION_POINTER_UP -> {
                multiTouch = true
                tracking = false
            }
            MotionEvent.ACTION_CANCEL -> {
                available = false
                tracking = false
            }
        }
    }

    fun onKey(keyCode: Int, action: Int) {
        if (action == KeyEvent.ACTION_UP && keyCode in TAP_KEYS) available = true
    }

    fun onBack() {
        clear()
    }

    fun clear() {
        available = false
        tracking = false
    }

    /** True once for each credential: the grant spends it. */
    fun consume(): Boolean {
        val had = available
        available = false
        return had
    }

    private fun moved(x: Float, y: Float): Boolean = hypot(x - downX, y - downY) > slop

    private companion object {
        val TAP_KEYS = setOf(KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_DPAD_CENTER)
    }
}

/**
 * Decides the WebView media requests for the shell and holds the one request that waits for the system permission
 * dialog. The decision is taken again when the dialog returns.
 */
internal class BeamioWebMicFlow<R : Any>(private val env: Env<R>, slop: Float) {
    interface Env<R> {
        fun originTrusted(request: R): Boolean
        fun mainDocumentTrusted(): Boolean
        fun foreground(): Boolean
        fun callSignals(): BeamioWebMicGate.CallSignals
        fun pwaCallLive(): Boolean
        fun osGranted(resource: String): Boolean
        fun launchOsDialog(resources: Array<String>)
        fun grant(request: R, resources: Array<String>)
        fun deny(request: R)
        fun log(line: String)
    }

    private class Held<R>(
        val request: R,
        val original: Array<String>,
        val chatVoice: Boolean,
        val bound: Boolean,
    )

    private val credential = BeamioWebMicCredential(slop)
    private var held: Held<R>? = null

    fun onTouch(action: Int, pointerCount: Int, x: Float, y: Float, inWebView: Boolean) =
        credential.onTouch(action, pointerCount, x, y, inWebView)

    fun onKey(keyCode: Int, action: Int) = credential.onKey(keyCode, action)

    fun onBack() = credential.onBack()

    /** The device became busy (a call rings, dials or is live): no earlier credential survives it. */
    fun onBusy() = credential.clear()

    fun onRequest(request: R, resources: Array<String>) {
        val live = env.pwaCallLive()
        val chatVoice = resources.size == 1 && resources[0] == PermissionRequest.RESOURCE_AUDIO_CAPTURE && !live
        var bound = false
        val allowed: Array<String>
        if (chatVoice) {
            bound = credential.consume()
            allowed = voiceResources(request, bound) ?: emptyArray()
        } else {
            allowed = BeamioWebMicGate.allowedResources(resources, live)
            if (BeamioWebMicGate.refusesMicrophone(resources, allowed)) {
                env.log("PermissionRequest mic refused; no PWA-owned call resources=${resources.joinToString()}")
            }
        }
        if (allowed.isEmpty()) {
            env.deny(request)
            return
        }
        if (allowed.any { !env.osGranted(it) }) {
            held?.let { env.deny(it.request) } // deny the old request first, then hold the new one
            held = Held(request, resources, chatVoice, bound)
            env.launchOsDialog(allowed)
            return
        }
        finish(request, allowed, chatVoice)
    }

    /** The system permission dialog returned: decide again with the current state, then grant or deny once. */
    fun onOsResult() {
        val h = held ?: return
        held = null
        val now = if (h.chatVoice) {
            voiceResources(h.request, h.bound) ?: emptyArray()
        } else {
            BeamioWebMicGate.allowedResources(h.original, env.pwaCallLive())
        }
        val withOs = now.filter { env.osGranted(it) }.toTypedArray()
        if (withOs.isEmpty()) {
            env.deny(h.request)
            return
        }
        finish(h.request, withOs, h.chatVoice)
    }

    /** The WebView cancelled the request: a cancelled dialog never grants. */
    fun onCanceled(request: R) {
        if (held?.request === request) held = null
    }

    /** The activity stopped: the held chat voice request is denied and the credential is cleared. */
    fun onBackground() {
        credential.clear()
        val h = held ?: return
        if (h.chatVoice) {
            held = null
            env.deny(h.request)
        }
    }

    fun onMainDocumentChanged() = credential.clear()

    private fun voiceResources(request: R, bound: Boolean): Array<String>? {
        val signals = env.callSignals()
        val deny = BeamioWebMicGate.voiceMessageDeny(
            BeamioWebMicGate.VoiceInputs(
                micOnly = true,
                originTrusted = env.originTrusted(request),
                mainDocumentTrusted = env.mainDocumentTrusted(),
                foreground = env.foreground(),
                callBusy = signals.busy,
                credentialBound = bound,
            ),
        )
        if (signals.busy) credential.clear()
        if (deny == null) return arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
        env.log("PermissionRequest voice-message deny reason=${deny.tag}")
        return null
    }

    private fun finish(request: R, resources: Array<String>, chatVoice: Boolean) {
        if (chatVoice) env.log("PermissionRequest voice-message grant")
        env.grant(request, resources)
    }
}
