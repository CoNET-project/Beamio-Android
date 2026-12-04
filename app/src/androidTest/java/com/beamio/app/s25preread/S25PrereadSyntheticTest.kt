package com.beamio.app.s25preread

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.webkit.WebView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * S25 r7 synthetic PLAIN preread probe, through the real embedded WebView and the trusted bridge. No QA hooks.
 *
 * Target: com.beamio.app.t168.acc (instrumented in its own process, so the sandbox is the `.acc` app's own).
 * It writes only its own synthetic files (all-zero EOA) into mnemonic_sets_v1, then calls nativeMnemonicPreread.
 * Only the reply whose type is "ack" and whose reqId strictly equals this request's reqId is recorded. Every other
 * inbound message is counted and discarded (never stored, never output).
 * In finally it deletes its own set file and restores the original current.v1 bytes (held in memory only, never
 * logged or written out), or deletes current.v1 if none existed before.
 *
 * Output: fixed categories only, as instrumentation status keys
 *   CASE, RUN, CODE, MNEMONIC_TYPE, RESULT, MATCHED (1 = matched reply received, 0 = none), OTHER_MSGS (discarded count).
 * No mnemonic, length, EOA, payload, or raw reply is ever emitted.
 */
@RunWith(AndroidJUnit4::class)
class S25PrereadSyntheticTest {

    private val targetPackage = "com.beamio.app.t168.acc"
    private val zeroEoa = "0x" + "0".repeat(40)

    private data class Probe(val id: String, val phrase: String, val positiveControl: Boolean)

    /** The matched-or-not outcome of one request. [body] is the matched ack only; [others] is the discarded-message count. */
    private data class Reply(val matched: Boolean, val body: JSONObject?, val others: Int)

    /** C1: synthetic 11-word string (not a valid BIP-39 length; not a secret). Expectation is not preset: RESULT=RECORDED. */
    private val c1Phrase = (List(10) { "abandon" } + "about").joinToString(" ")

    /** C2: positive control, the public BIP-39 test vector with 12 words (not an account). RESULT=PASS|FAIL. */
    private val c2Phrase = (List(11) { "abandon" } + "about").joinToString(" ")

    private val probes = listOf(
        Probe("C1", c1Phrase, positiveControl = false),
        Probe("C2", c2Phrase, positiveControl = true),
    )

    @Test
    fun syntheticPlainPreread_c1_then_c2_twice_each() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(ctx.noBackupFilesDir, "mnemonic_sets_v1")
        val pointer = File(dir, "current.v1")
        val setFile = File(dir, "set.$zeroEoa.plain.1.v1")
        val originalPointer: ByteArray? = if (pointer.isFile) pointer.readBytes() else null
        try {
            dir.mkdirs()
            var index = 0
            for (probe in probes) {
                for (run in 1..2) {
                    writeSynthetic(pointer, setFile, probe.phrase)
                    report(runProbe(probe, run, reqId = 5000 + index))
                    index++
                }
            }
        } finally {
            setFile.delete()
            if (originalPointer != null) pointer.writeBytes(originalPointer) else pointer.delete()
        }
    }

    /** Synthetic PLAIN store in the on-disk format: current.v1 = `0x<eoa>|plain|<n>`, set file = phrase text, no trailing newline. */
    private fun writeSynthetic(pointer: File, setFile: File, phrase: String) {
        setFile.writeText(phrase, Charsets.UTF_8)
        pointer.writeText("$zeroEoa|plain|1", Charsets.UTF_8)
    }

    /** RESULT rule: C1 is only recorded (no preset expectation); C2 (positive control) passes only on ok + string. */
    private fun verdict(probe: Probe, pass: Boolean): String = when {
        !probe.positiveControl -> "RECORDED"
        pass -> "PASS"
        else -> "FAIL"
    }

    private fun runProbe(probe: Probe, run: Int, reqId: Int): Map<String, String> {
        val intent = Intent(Intent.ACTION_MAIN)
            .setComponent(ComponentName(targetPackage, "com.beamio.app.MainActivity"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ActivityScenario.launch<Activity>(intent).use { scenario ->
            val webView = awaitEmbeddedWebView(scenario)
                ?: return row(probe, run, "no_webview", "absent", verdict(probe, false), matched = false, others = 0)
            val reply = send(webView, JSONObject().put("type", "nativeMnemonicPreread").put("reqId", reqId).put("seq", run), reqId)
            if (!reply.matched) {
                return row(probe, run, "no_match", "absent", verdict(probe, false), matched = false, others = reply.others)
            }
            val result = reply.body?.optJSONObject("result")
            val code = if (result == null) "no_result" else sanitize(result.optString("code", "none"))
            val mnemonicType = when {
                result == null || !result.has("mnemonic") -> "absent"
                result.opt("mnemonic") is String -> "string"
                else -> "other"
            }
            val pass = code == "ok" && mnemonicType == "string"
            return row(probe, run, code, mnemonicType, verdict(probe, pass), matched = true, others = reply.others)
        }
    }

    private fun row(
        probe: Probe,
        run: Int,
        code: String,
        mnemonicType: String,
        result: String,
        matched: Boolean,
        others: Int,
    ): Map<String, String> =
        linkedMapOf(
            "CASE" to probe.id,
            "RUN" to run.toString(),
            "CODE" to code,
            "MNEMONIC_TYPE" to mnemonicType,
            "RESULT" to result,
            "MATCHED" to if (matched) "1" else "0",
            "OTHER_MSGS" to others.toString(),
        )

    /** Keeps only identifier-like codes (ok, confirmed_missing, read_error, ...); anything else becomes `other`. */
    private fun sanitize(raw: String): String {
        val cleaned = raw.filter { it.isLetterOrDigit() || it == '_' }.take(32)
        return if (cleaned.isEmpty()) "other" else cleaned
    }

    private fun report(values: Map<String, String>) {
        val bundle = Bundle()
        values.forEach { (key, value) -> bundle.putString(key, value) }
        InstrumentationRegistry.getInstrumentation().sendStatus(0, bundle)
    }

    /** The embedded page's WebView: its URL is on the app-assets origin. Polls up to 90 s for the bootstrap to load it. */
    private fun awaitEmbeddedWebView(scenario: ActivityScenario<Activity>): WebView? {
        val found = AtomicReference<WebView?>(null)
        val deadline = System.currentTimeMillis() + 90_000L
        while (System.currentTimeMillis() < deadline && found.get() == null) {
            scenario.onActivity { activity ->
                found.set(findWebView(activity.window.decorView) { it.url?.startsWith("https://appassets.androidplatform.net") == true })
            }
            if (found.get() == null) Thread.sleep(500)
        }
        return found.get()
    }

    private fun findWebView(root: android.view.View, match: (WebView) -> Boolean): WebView? {
        if (root is WebView && match(root)) return root
        if (root is android.view.ViewGroup) {
            for (i in 0 until root.childCount) {
                findWebView(root.getChildAt(i), match)?.let { return it }
            }
        }
        return null
    }

    /**
     * Sends one request from the trusted main frame. The page-side handler records only an inbound message with
     * type "ack" and reqId strictly equal to [reqId]; everything else only increments a counter (window.__rb_other).
     * Returns the matched ack (if any) and the discarded count, read once the wait ends (match or timeout).
     */
    private fun send(webView: WebView, request: JSONObject, reqId: Int): Reply {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            webView.evaluateJavascript(
                "(function(){var REQ=$reqId;window.__rb_match=null;window.__rb_other=0;" +
                    "window.BeamioShellRecord.onmessage=function(e){var d=e.data;" +
                    "if(typeof d==='string'){try{d=JSON.parse(d);}catch(_){d=null;}}" +
                    "if(d&&d.type==='ack'&&d.reqId===REQ){window.__rb_match=d;}else{window.__rb_other=(window.__rb_other||0)+1;}};" +
                    "window.BeamioShellRecord.postMessage(${JSONObject.quote(request.toString())});})();",
                null,
            )
        }
        val body = pollMatch(webView)
        val others = evaluateRaw(webView, "window.__rb_other||0")?.trim('"')?.toIntOrNull() ?: 0
        return Reply(matched = body != null, body = body, others = others)
    }

    /** Polls for the matched ack only. Null on timeout. */
    private fun pollMatch(webView: WebView): JSONObject? {
        val deadline = System.currentTimeMillis() + 15_000L
        while (System.currentTimeMillis() < deadline) {
            val raw = evaluateRaw(webView, "window.__rb_match")
            if (!raw.isNullOrEmpty() && raw != "null") {
                // evaluateJavascript returns a JSON-encoded value; decode a string wrapper if present, then parse the object.
                val inner = runCatching { org.json.JSONTokener(raw).nextValue() as? String }.getOrNull() ?: raw
                runCatching { JSONObject(inner) }.getOrNull()?.let { return it }
            }
            Thread.sleep(300)
        }
        return null
    }

    private fun evaluateRaw(webView: WebView, expr: String): String? {
        val raw = AtomicReference<String?>(null)
        val latch = CountDownLatch(1)
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            webView.evaluateJavascript(expr) { value ->
                raw.set(value)
                latch.countDown()
            }
        }
        latch.await(5, TimeUnit.SECONDS)
        return raw.get()
    }
}
