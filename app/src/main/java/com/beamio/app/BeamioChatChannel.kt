package com.beamio.app

import android.net.Uri
import android.os.SystemClock
import android.util.Log
import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject

/**
 * `window.BeamioChat` (scheme 1; spec r3er §25.52AA.10): the chat-module
 * channel with origin and main-frame checks. WebViewCompat.addWebMessageListener with the only allowed origin
 * https://appassets.androidplatform.net.
 *
 * Page -> shell: `BeamioChat.postMessage(JSON.stringify(cmd))`, cmd as for CashTreesAndroid.chatModuleCommand
 * (`{type, reqId, ...}`); a sign answer is `{type:"chatModuleSignResponse", reqId, ok, signature?, error?}`.
 * Shell -> page: `BeamioChat.onmessage` receives JSON strings equal to the cashtreesandroid event detail
 * (`{action:"chatModuleEvent", event}` / `{action:"chatModuleSignRequest", ...}`).
 * Order: origin and main frame, then JSON, then reqId (inside the shared command path). Each refusal is answered once.
 * A message that is not a string (spec r3et §25.52CT.5) counts as malformed JSON: bad_request with reqId null.
 * The legacy CashTreesAndroid.chatModuleCommand stays (top-level origin gate) until the page has switched.
 */
object BeamioChatChannel {
    const val JS_NAME = "BeamioChat"
    const val SIGN_RESPONSE = "chatModuleSignResponse"

    private val main by lazy { Handler(Looper.getMainLooper()) }

    /** One thread for the SDK chat commands, in order. Never the main thread (see the ANR note in attach). */
    private val sdkExecutor: java.util.concurrent.ExecutorService by lazy {
        java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "beamio-chat-cmd").apply { isDaemon = true } }
    }

    fun attach(webView: WebView, onCommand: (String, (JSONObject) -> Unit) -> Unit, onSignResponse: (String) -> Unit,
               captureUnlock: (JSONObject) -> (() -> Boolean)?,
               captureImagePage: () -> (() -> Boolean) = { { false } }) {
        var imagePage: network.conet.chat.ChatImageDocument? = null
        var imageFrame: JavaScriptReplyProxy? = null
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return
        WebViewCompat.addWebMessageListener(webView, JS_NAME, setOf(ChatOriginGate.TRUSTED)) { _: WebView, message: WebMessageCompat, sourceOrigin: Uri, isMainFrame: Boolean, reply: JavaScriptReplyProxy ->
            // AA.10 / CT.5: every page message is a JSON string; anything else (an ArrayBuffer) is malformed -> bad_request.
            val data = if (message.type == WebMessageCompat.TYPE_STRING) runCatching { message.data }.getOrNull() else null
            val own: (String) -> Unit = { s -> main.post { runCatching { reply.postMessage(s) } } }
            when (val d = decide(data, sourceOrigin.toString(), isMainFrame)) {
                // A refusal goes back to the frame that sent it and never becomes the event target.
                is Decision.Answer -> own(JSONObject().put("action", "chatModuleEvent").put("event", d.event).toString())
                is Decision.Sign -> { latest = reply; onSignResponse(d.json) }
                is Decision.Command -> {
                    // Single-image commands keep the original verified frame. Never replace latest.
                    val image = d.image
                    if (image != null) {
                        val id = BridgeReqId.valid(image.opt("reqId")) as? Number ?: return@addWebMessageListener
                        val page = imagePage?.takeIf { it.active() && imageFrame === reply } ?: run {
                            val current = captureImagePage()
                            if (!current()) return@addWebMessageListener
                            imagePage?.invalidate()
                            imageFrame = reply
                            network.conet.chat.ChatImageDocument(current).also { imagePage = it }
                        }
                        val sink = scopedReply(reply, id.toLong(), page::active)
                        val context = webView.context.applicationContext
                        sdkExecutor.execute {
                            if (page.active()) network.conet.chat.BeamioConetChatModule.handleImageUpload(context,image,page,sink)
                        }
                        return@addWebMessageListener
                    }
                    // AA.10: SDK events (acks and async events) go to the most recent main-frame reply proxy; after a
                    // reload the new page's first message takes over.
                    latest = reply
                    // 182 follow-up (2026-11-20): same-launch correlation logs. Names, reqId, times and error codes only.
                    // Bound unlock replies alone follow the original main-frame request.
                    val scoped = d.unlock?.let { request ->
                        val id = BridgeReqId.valid(request.opt("reqId"))
                        val guard = captureUnlock(request)
                        if (id is Number && guard != null) scopedReply(reply, id.toLong(), guard)
                        else { _: JSONObject -> Unit } // no proven owner: never fall back to latest
                    }
                    val head = ReqCorrelation.head(d.json)
                    val t0 = SystemClock.elapsedRealtime()
                    head?.let { (t, r) -> Log.i(ReqCorrelation.TAG, ReqCorrelation.enqueued("chat", t, r)) }
                    // ANR fix (S25 176, 2026-11-17): the SDK call runs on one background thread, in arrival order. The SDK's first
                    // command can read the keystore (migrateLegacy, state()); on the main thread that froze input for 10 s.
                    sdkExecutor.execute {
                        val t1 = SystemClock.elapsedRealtime()
                        head?.let { (t, r) -> Log.i(ReqCorrelation.TAG, ReqCorrelation.started("chat", t, r, t1 - t0)) }
                        val answered = java.util.concurrent.atomic.AtomicBoolean(false)
                        onCommand(d.json) { payload ->
                            head?.let { (t, r) ->
                                // The first ack only (one reply line per command); acks and events after it are not logged.
                                if (ReqCorrelation.isAck(payload) && answered.compareAndSet(false, true)) {
                                    ReqCorrelation.reply("chat", t, r, SystemClock.elapsedRealtime() - t0, payload)
                                        ?.let { Log.i(ReqCorrelation.TAG, it) }
                                }
                            }
                            if (scoped != null) scoped(payload) else toLatest(payload.toString())
                        }
                    }
                }
            }
        }
    }

    /** The reply proxy of the most recent accepted main-frame message (AA.10 async event target). */
    @Volatile private var latest: JavaScriptReplyProxy? = null

    private fun toLatest(s: String) { main.post { runCatching { latest?.postMessage(s) } } }

    private fun scopedReply(original: JavaScriptReplyProxy, id: Long, current: () -> Boolean): (JSONObject) -> Unit {
        val consumed = java.util.concurrent.atomic.AtomicBoolean(false)
        return { payload ->
            val event = payload.optJSONObject("event")
            if (event != null && event.opt("type") == "ack") {
                val rid: Long? = when (val r = event.opt("reqId")) {
                    is Int -> r.toLong()
                    is Long -> r
                    else -> null
                }
                if (rid == id && consumed.compareAndSet(false, true)) {
                    val snapshot = payload.toString()
                    main.post {
                        if (current()) {
                            runCatching { original.postMessage(snapshot) }
                        }
                    }
                }
            }
        }
    }

    sealed class Decision {
        /** The shell answers by itself (origin_refused or bad_request) and nothing reaches the SDK. */
        class Answer(val event: JSONObject) : Decision()
        class Sign(val json: String) : Decision()
        class Command(val json: String, val unlock: JSONObject? = null, val image: JSONObject? = null) : Decision()
    }

    /** Pure decision, testable on the JVM: origin and main frame first, then JSON; reqId is checked in the command path. */
    fun decide(data: String?, sourceOrigin: String, isMainFrame: Boolean): Decision {
        val origin = ChatOriginGate.originOf(sourceOrigin) ?: sourceOrigin.trimEnd('/')
        if (!isMainFrame || origin != ChatOriginGate.TRUSTED) {
            return Decision.Answer(ack(data?.let { BridgeReqId.fromJsonText(it) }, ChatOriginGate.ERROR))
        }
        val body = data?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return Decision.Answer(ack(null, "bad_request"))
        if (body.optString("type") == SIGN_RESPONSE) return Decision.Sign(data)
        val command = body.optJSONObject("command") ?: body
        // chatFileUpload (FILE-568) shares the single-image route: the SDK's handleImageUpload picks the file lane by name.
        val commandType = command.opt("type")
        if (commandType == "chatImageUpload" || commandType == "chatFileUpload") return Decision.Command(data,image=command)
        return Decision.Command(data, command.takeIf { VoiceV4UnlockBridge.isBound(it) && it.has("generation") })
    }

    private fun ack(reqId: Any?, error: String): JSONObject =
        JSONObject().put("type", "ack").put("reqId", reqId ?: JSONObject.NULL).put("ok", false).put("error", error)
}
