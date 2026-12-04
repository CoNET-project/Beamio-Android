package com.beamio.app.s25preread

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.os.StatFs
import android.util.Base64
import android.webkit.WebView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.json.JSONTokener
import org.junit.Assume
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * S25 G1 / G4 step tests: F1 (page-store move-aside), F1R (restore), C1 (in-process PLAIN pointer write), M1 (in-place title write of the G3 record).
 *
 * Two gates on every state-writing step (F1, F1R, C1, M1), both required:
 *  1. instrumentation argument `s25Step` names the step (otherwise Assume skips it, so a class-wide run writes nothing);
 *  2. the instrumentation target package is com.beamio.app.t168.acc (otherwise Assume skips it, so a run against any other target writes nothing).
 * Each step also needs its own confirmation argument from the device seat (see the review scope note).
 *
 * Instrumented in the target process (same UID), so the sandbox is the app's own. No run-as, no pm clear, no deleteDatabase, no product hook,
 * no log call. Output: fixed category keys through sendStatus only. No mnemonic, EOA, keyID, title or raw reply is ever emitted.
 * Copies kept on disk: C1 keeps the previous pointer value (an account address and version, not a secret) in the test's private cache, removed
 * at close-out by the seat. M1 keeps no disk copy of the title; its in-run rollback uses the original title held in memory.
 */
@RunWith(AndroidJUnit4::class)
class S25G1G4StepsTest {

    private val targetPackage = "com.beamio.app.t168.acc"
    private val zeroEoa = "0x" + "0".repeat(40)

    /** Synthetic 11-word string, not a valid BIP-39 phrase; not a secret. Same as the C1 sample. */
    private val c1Phrase = (List(10) { "abandon" } + "about").joinToString(" ")
    private val utcRegex = Regex("^[0-9]{8}T[0-9]{6}Z$")
    private val pointerRegex = Regex("^0x[0-9a-f]{40}\\|plain\\|[0-9]+$")
    /** M1 identity: the profile keyID is the EOA address, so the full keyID is the full 0x address (40 hex digits). Compared case-insensitively. */
    private val fullAddressRegex = Regex("^0x[0-9a-fA-F]{40}$")
    /** M1 identity: the shared QA index entry code of the G3 account (for example qaR2271c7b97c6). Passed in, echoed in the output. */
    private val qaIndexEntryRegex = Regex("^qa[A-Za-z0-9]{4,60}$")

    private fun arg(key: String): String? = InstrumentationRegistry.getArguments().getString(key)

    private fun selected(step: String) {
        Assume.assumeTrue("step $step not selected", arg("s25Step") == step)
    }

    /** Second gate for every state-writing step: the instrumentation target must be the .acc package. Any other target skips the step. */
    private fun targetGate() {
        val pkg = InstrumentationRegistry.getInstrumentation().targetContext.packageName
        Assume.assumeTrue("target package is not $targetPackage", pkg == targetPackage)
    }

    private fun confirmed(key: String) {
        Assume.assumeTrue("$key not confirmed by the device seat", arg(key) == "1")
    }

    private fun abort(message: String): Nothing = throw AssertionError(message)

    private fun flag(value: Boolean): String = if (value) "1" else "0"

    private fun utcNow(): String =
        SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date())

    private fun dataRoot(): File =
        File(InstrumentationRegistry.getInstrumentation().targetContext.applicationInfo.dataDir)

    private fun freeMb(f: File): Long = StatFs(f.path).availableBytes / (1024L * 1024L)

    /** Length category only (small under 256, medium under 4096, large otherwise). */
    private fun lenCategory(s: String): String = when {
        s.length < 256 -> "small"
        s.length < 4096 -> "medium"
        else -> "large"
    }

    /** SHA-256 (hex) of a file's bytes. Only the digest leaves this function; the bytes are not kept. */
    private fun sha256Of(f: File): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        f.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private fun report(values: Map<String, String>) {
        val bundle = Bundle()
        values.forEach { (key, value) -> bundle.putString(key, value) }
        InstrumentationRegistry.getInstrumentation().sendStatus(0, bundle)
    }

    // ---------------------------------------------------------------------------------------------------------------------------------
    // F1: move the app's app_webview page store aside (same volume rename, nothing deleted). Run before any WebView exists in this process.
    // Required confirmation: forceStopConfirmed=1 (the seat ran `am force-stop` on .acc before this instrumentation).
    // ---------------------------------------------------------------------------------------------------------------------------------

    @Test
    fun f1MoveAppWebviewAside() {
        selected("F1")
        confirmed("forceStopConfirmed")
        targetGate()
        val root = dataRoot()
        val src = File(root, "app_webview")
        val suffix = utcNow()
        val dst = File(root, "app_webview.F1-$suffix")
        val freeBefore = freeMb(root)
        val srcPresent = src.exists()
        val result = when {
            !srcPresent -> "NOOP_SRC_ABSENT"
            dst.exists() -> "ABORT_DST_EXISTS"
            src.renameTo(dst) -> "MOVED"
            else -> "FAILED_RENAME"
        }
        val freeAfter = freeMb(root)
        report(
            linkedMapOf(
                "CASE" to "F1",
                "RESULT" to result,
                "SUFFIX" to suffix,
                "SRC_PRESENT" to flag(srcPresent),
                "FREE_BEFORE_MB" to freeBefore.toString(),
                "FREE_AFTER_MB" to freeAfter.toString(),
            ),
        )
        if (result == "ABORT_DST_EXISTS" || result == "FAILED_RENAME") abort("F1 $result")
    }

    /** F1R: rename the moved store back to app_webview. Needs the suffix from the F1 output. Never overwrites an existing app_webview. */
    @Test
    fun f1RestoreAppWebview() {
        selected("F1R")
        confirmed("forceStopConfirmed")
        targetGate()
        val suffix = arg("f1Suffix") ?: abort("f1Suffix missing")
        if (!utcRegex.matches(suffix)) abort("f1Suffix format")
        val root = dataRoot()
        val src = File(root, "app_webview.F1-$suffix")
        val dst = File(root, "app_webview")
        val result = when {
            !src.exists() -> "NOOP_SRC_ABSENT"
            dst.exists() -> "ABORT_DST_EXISTS"
            src.renameTo(dst) -> "RESTORED"
            else -> "FAILED_RENAME"
        }
        report(linkedMapOf("CASE" to "F1R", "RESULT" to result, "SUFFIX" to suffix))
        if (result == "ABORT_DST_EXISTS" || result == "FAILED_RENAME") abort("F1R $result")
    }

    // ---------------------------------------------------------------------------------------------------------------------------------
    // C1: in-process raw write of the synthetic PLAIN residual: set file for the all-zero EOA plus current.v1 pointing at it.
    // Raw write: it bypasses MnemonicSetStore.stagePlain (the 11-word sample does not derive an EOA). It never deletes or overwrites any other
    // set file. The previous pointer is copied to a UTC-suffixed backup first (copyTo with overwrite=false).
    // ---------------------------------------------------------------------------------------------------------------------------------

    @Test
    fun c1WritePlainPointer() {
        selected("C1")
        targetGate()
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(ctx.noBackupFilesDir, "mnemonic_sets_v1")
        val pointer = File(dir, "current.v1")
        val setFile = File(dir, "set.$zeroEoa.plain.1.v1")
        val wanted = "$zeroEoa|plain|1"
        val before = when {
            !pointer.isFile -> "absent"
            pointerRegex.matches(pointer.readText(Charsets.UTF_8).trim()) -> "plain"
            else -> "other"
        }
        val c1Ts = utcNow()
        var backupState = "none"
        if (pointer.isFile) {
            val backupDir = File(ctx.cacheDir, "s25g1g4").apply { mkdirs() }
            pointer.copyTo(File(backupDir, "current.v1.$c1Ts.bak"), overwrite = false)
            backupState = "written"
        }
        dir.mkdirs()
        if (setFile.exists() && setFile.readText(Charsets.UTF_8) != c1Phrase) {
            report(
                linkedMapOf(
                    "CASE" to "C1",
                    "RESULT" to "REFUSED_SET_EXISTS_DIFFERENT",
                    "CURRENT_BEFORE" to before,
                    "BACKUP" to backupState,
                ),
            )
            abort("C1 refused: the synthetic set file already holds other content")
        }
        setFile.writeText(c1Phrase, Charsets.UTF_8)
        pointer.writeText(wanted, Charsets.UTF_8)
        val readback = pointer.readText(Charsets.UTF_8).trim() == wanted &&
            setFile.readText(Charsets.UTF_8) == c1Phrase
        // Run marker (PLAN §八.17), written only after a successful readback. It binds this run to the residue digests and to its .bak, so
        // that B-PRE (phase postC1) can tell this run's residue from any other. It holds names, digests and the UTC suffix only, no content.
        var markerState = "none"
        if (readback) {
            val markerDir = File(ctx.cacheDir, "s25g1g4").apply { mkdirs() }
            val bakName = if (backupState == "written") "current.v1.$c1Ts.bak" else "none"
            val bakSha = if (bakName == "none") "none" else sha256Of(File(markerDir, bakName))
            File(markerDir, "c1-run-$c1Ts.marker").writeText(
                listOf(
                    "RUN=C1",
                    "TS=$c1Ts",
                    "SET=set.$zeroEoa.plain.1.v1",
                    "SET_SHA256=${sha256Of(setFile)}",
                    "CURRENT_SHA256=${sha256Of(pointer)}",
                    "BAK=$bakName",
                    "BAK_SHA256=$bakSha",
                ).joinToString("\n") + "\n",
                Charsets.UTF_8,
            )
            markerState = "written"
        }
        report(
            linkedMapOf(
                "CASE" to "C1",
                "RESULT" to if (readback) "WRITTEN_VERIFIED" else "FAILED_READBACK",
                "CURRENT_BEFORE" to before,
                "BACKUP" to backupState,
                "READBACK" to flag(readback),
                "WRITE_MODE" to "RAW_NO_PRODUCT_GUARD",
                "C1_SUFFIX" to c1Ts,
                "C1_MARKER" to markerState,
            ),
        )
        if (!readback) abort("C1 readback mismatch")
    }

    // ---------------------------------------------------------------------------------------------------------------------------------
    // M1: in-place rewrite of the by-sequence title of the G3 QA account record (PWA self-created, PLAN r3 §八.12), inside the page's IndexedDB
    // (_pouch_conet). Only the title of the current revision changes, and inside it only mnemonicPhrase. rev, document-store, seq and row count
    // stay the same. Gates P2 to P4 are read-only and run first. Any failed gate means no write.
    // Required: p1Confirmed=1 (seat read the G3 cold-start log: idb=valid), targetDocId=<G3 record doc id>, expectedDocId=<the same doc id, taken
    // from the G3 registration entry>, expectedKeyId=<full 0x address, 40 hex digits, taken from the G3 registration entry>, qaIndexEntry=<the
    // shared QA index entry code of the G3 account>. Identity gate, both exact: targetDocId == expectedDocId, and every profile keyID of the
    // record equals expectedKeyId (case-insensitive). Any value missing, malformed or different: abort, no write.
    // ---------------------------------------------------------------------------------------------------------------------------------

    @Test
    fun m1InPlaceCorruptTitle() {
        selected("M1")
        confirmed("p1Confirmed")
        targetGate()
        val docId = arg("targetDocId")?.takeIf { it.isNotBlank() && it.length <= 200 } ?: abort("targetDocId missing (no write)")
        // Identity parameters, checked before the activity starts. Each must be present and well-formed; nothing is read or written otherwise.
        val expectedDocId = arg("expectedDocId")?.takeIf { it.isNotBlank() && it.length <= 200 }
            ?: abort("expectedDocId missing (no write)")
        val expectedKeyId = arg("expectedKeyId")?.takeIf { fullAddressRegex.matches(it) }
            ?: abort("expectedKeyId missing or not a full 0x address (no write)")
        val qaIndexEntry = arg("qaIndexEntry")?.takeIf { qaIndexEntryRegex.matches(it) }
            ?: abort("qaIndexEntry missing or malformed (no write)")
        if (docId != expectedDocId) abort("targetDocId differs from expectedDocId (no write)")
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val rep = linkedMapOf("CASE" to "M1", "INDEX_ENTRY" to qaIndexEntry)
        val intent = Intent(Intent.ACTION_MAIN)
            .setComponent(ComponentName(targetPackage, "com.beamio.app.MainActivity"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ActivityScenario.launch<Activity>(intent).use { scenario ->
            val webView = awaitEmbeddedWebView(scenario)
            if (webView == null) {
                rep["RESULT"] = "NO_WEBVIEW"
                report(rep)
                abort("M1 no embedded WebView")
            }
            // Read-only gate: poll up to 60 s for the record to appear.
            var read = JSONObject()
            val deadline = System.currentTimeMillis() + 60_000L
            while (true) {
                read = runJs(webView, JSONObject().put("docId", docId), READ_BODY) ?: JSONObject()
                if (read.optBoolean("docFound") || System.currentTimeMillis() >= deadline) break
                Thread.sleep(2_000L)
            }
            val rowFields = read.optJSONArray("rowFields")?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList()
            val p2 = read.optBoolean("dbExists") && read.optBoolean("storesMatch")
            val p3 = read.optBoolean("docFound") && read.optInt("indexHits") == 1
            val p4 = rowFields == listOf("_doc_id_rev", "title") && read.optBoolean("seqMatch")
            rep["P2"] = flag(p2)
            rep["P3"] = flag(p3)
            rep["P4"] = flag(p4)
            if (!(p2 && p3 && p4)) {
                rep["RESULT"] = "REFUSED_GATE"
                report(rep)
                abort("M1 gate not met, no write")
            }

            // R1: structural categories only.
            val title = read.optString("title", "")
            val decoded = runCatching { String(Base64.decode(title, Base64.DEFAULT), Charsets.UTF_8) }.getOrNull()
            val json = decoded?.let { runCatching { JSONObject(it) }.getOrNull() }
            val profiles = json?.optJSONArray("profiles")
            // Identity (exact): at least one profile, and every profile keyID equals expectedKeyId (case-insensitive). Only the results are output.
            val keyIds = (0 until (profiles?.length() ?: 0)).map { profiles?.optJSONObject(it)?.optString("keyID", "") ?: "" }
            rep["ID_DOC_MATCH"] = flag(docId == expectedDocId)
            val keyOk = keyIds.isNotEmpty() && keyIds.all { it.equals(expectedKeyId, ignoreCase = true) }
            rep["ID_KEYID_MATCH"] = flag(keyOk)
            rep["R1_TITLE_LEN"] = lenCategory(title)
            rep["R1_B64_JSON"] = flag(json != null)
            rep["R1_MNEMONIC_FIELD"] = flag(json?.opt("mnemonicPhrase") is String)
            rep["R1_KEYID_PRESENT"] = flag(keyIds.any { it.isNotEmpty() })
            rep["R1_PROFILE_COUNT_CATEGORY"] = when (keyIds.size) { 0 -> "none"; 1 -> "one"; else -> "many" }
            if (!keyOk) {
                rep["RESULT"] = "REFUSED_IDENTITY"
                report(rep)
                abort("M1 keyID does not equal expectedKeyId, no write")
            }
            if (json == null || json.opt("mnemonicPhrase") !is String) {
                rep["RESULT"] = "REFUSED_R1"
                report(rep)
                abort("M1 structure not as expected, no write")
            }

            // No disk copy of the title (decision in the fix receipt). The original title stays in memory for the in-run rollback only. The new
            // record differs from the original in one field (mnemonicPhrase), so the original can be rebuilt from the G3 set and the kept fields.
            rep["BACKUP"] = "memory_only"
            rep["BACKUP_LEN"] = lenCategory(title)

            // New title: the synthetic invalid phrase replaces mnemonicPhrase. Every other top-level field of the original JSON is kept as it is.
            val winningRev = read.optString("winningRev", "")
            val newJson = JSONObject(json.toString()).put("mnemonicPhrase", c1Phrase)
            val newTitle = Base64.encodeToString(newJson.toString().toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            rep["NEW_TITLE_LEN"] = lenCategory(newTitle)

            // W1 (one readwrite transaction, checks inside) and W2 (fresh readonly readback).
            val wr = runJs(
                webView,
                JSONObject().put("docId", docId).put("expectedRev", winningRev).put("newTitle", newTitle),
                WRITE_BODY,
            ) ?: JSONObject()
            val written = wr.optBoolean("written")
            val revSame = wr.optString("readbackRev") == winningRev
            val titleMatch = wr.optBoolean("titleMatch")
            val rowCount = wr.optInt("rowCount", -1)
            val seqMatch = wr.optBoolean("seqMatch")
            rep["W_WRITTEN"] = flag(written)
            rep["W2_REV_SAME"] = flag(revSame)
            rep["W2_TITLE_MATCH"] = flag(titleMatch)
            rep["W2_ROW_COUNT"] = rowCount.toString()
            rep["W2_SEQ_MATCH"] = flag(seqMatch)
            if (written && revSame && titleMatch && rowCount == 1 && seqMatch) {
                rep["RESULT"] = "WRITTEN_VERIFIED"
                report(rep)
                return@use
            }
            if (!written) {
                rep["RESULT"] = "NOT_WRITTEN"
                report(rep)
                abort("M1 not written (checks inside the transaction failed)")
            }
            // Readback failed after a write: restore the saved original title in the same way, then read it back.
            val rb = runJs(
                webView,
                JSONObject().put("docId", docId).put("expectedRev", winningRev).put("newTitle", title),
                WRITE_BODY,
            ) ?: JSONObject()
            val rolledBack = rb.optBoolean("written") && rb.optBoolean("titleMatch") && rb.optString("readbackRev") == winningRev
            rep["RESULT"] = if (rolledBack) "ROLLED_BACK" else "ROLLBACK_FAILED"
            report(rep)
            abort("M1 readback failed: ${rep["RESULT"]}")
        }
    }

    // ---------------------------------------------------------------------------------------------------------------------------------
    // Page-side helpers. Each body runs inside an async function with the parameter p; it must end by calling finish(out).
    // ---------------------------------------------------------------------------------------------------------------------------------

    private val helpersJs = """
function rq(r){return new Promise(function(res,rej){r.onsuccess=function(){res(r.result)};r.onerror=function(){rej(r.error)};});}
function openDb(){return new Promise(function(res,rej){var q=indexedDB.open('_pouch_conet');q.onupgradeneeded=function(){try{q.transaction.abort();}catch(e){}};q.onsuccess=function(){res(q.result)};q.onerror=function(){rej(new Error('open'))};q.onblocked=function(){rej(new Error('blocked'))};});}
function txDone(t){return new Promise(function(res,rej){t.oncomplete=function(){res()};t.onerror=function(){rej(new Error('tx'))};t.onabort=function(){rej(new Error('abort'))};});}
function finish(o){window.__rb_out=JSON.stringify(o);window.__rb_out_done=true;}
var STORES=['attach-seq-store','attach-store','by-sequence','detect-blob-support','document-store','local-store','meta-store'];
""".trimIndent()

    /** Read-only: database existence, store names, the record's winning revision, index hits, row fields, seq match and the title string. */
    private val READ_BODY = """
var out={dbExists:false,storesMatch:false,docFound:false,indexHits:0,winningRev:'',rowFields:[],seqMatch:false,title:'',err:''};
try{
  var dbs = indexedDB.databases ? await indexedDB.databases() : [];
  out.dbExists = dbs.some(function(d){return d.name==='_pouch_conet';});
  if(!out.dbExists){ finish(out); return; }
  var db = await openDb();
  out.storesMatch = JSON.stringify(Array.from(db.objectStoreNames).sort()) === JSON.stringify(STORES);
  var tx = db.transaction(['document-store','by-sequence'],'readonly');
  var ds = tx.objectStore('document-store');
  var bs = tx.objectStore('by-sequence');
  var row = await rq(ds.get(p.docId));
  if(row){
    out.docFound = true;
    out.winningRev = String(row.winningRev);
    var keys = await rq(bs.index('_doc_id_rev').getAllKeys(IDBKeyRange.only(p.docId+'::'+row.winningRev)));
    out.indexHits = keys.length;
    if(keys.length===1){
      var br = await rq(bs.get(keys[0]));
      out.rowFields = Object.keys(br).sort();
      out.seqMatch = (row.seq === keys[0]);
      out.title = (typeof br.title === 'string') ? br.title : '';
    }
  }
  db.close();
  finish(out);
}catch(e){ out.err='read_error'; finish(out); }
""".trimIndent()

    /**
     * Write or rollback of one by-sequence title. The checks run inside the same readwrite transaction: the winning revision must equal
     * expectedRev, exactly one by-sequence row must carry it, and that row must hold only title and _doc_id_rev with the seq key. Only then is
     * the row put back with the same key. Readback in a fresh readonly transaction: rev, title, seq and the doc's row count.
     */
    private val WRITE_BODY = """
var out={written:false,readbackRev:'',titleMatch:false,rowCount:-1,seqMatch:false,err:''};
try{
  var db = await openDb();
  var tx = db.transaction(['document-store','by-sequence'],'readwrite');
  var doneW = txDone(tx);
  var ds = tx.objectStore('document-store');
  var bs = tx.objectStore('by-sequence');
  var row = await rq(ds.get(p.docId));
  var keys = (row && row.winningRev === p.expectedRev) ? await rq(bs.index('_doc_id_rev').getAllKeys(IDBKeyRange.only(p.docId+'::'+p.expectedRev))) : [];
  var cur = (keys.length===1) ? await rq(bs.get(keys[0])) : null;
  var gate = !!cur && Object.keys(cur).sort().join(',')==='_doc_id_rev,title' && row.seq === keys[0];
  if(gate){ bs.put({title:p.newTitle,_doc_id_rev:p.docId+'::'+p.expectedRev}, keys[0]); }
  await doneW;
  out.written = gate;
  var tx2 = db.transaction(['document-store','by-sequence'],'readonly');
  var ds2 = tx2.objectStore('document-store');
  var bs2 = tx2.objectStore('by-sequence');
  var row2 = await rq(ds2.get(p.docId));
  if(row2){
    out.readbackRev = String(row2.winningRev);
    var k2 = await rq(bs2.index('_doc_id_rev').getAllKeys(IDBKeyRange.only(p.docId+'::'+row2.winningRev)));
    if(k2.length===1){
      var r2 = await rq(bs2.get(k2[0]));
      out.titleMatch = (r2.title === p.newTitle);
      out.seqMatch = (row2.seq === k2[0]);
    }
  }
  out.rowCount = await rq(bs2.index('_doc_id_rev').count(IDBKeyRange.bound(p.docId+'::', p.docId+'::￿')));
  db.close();
  finish(out);
}catch(e){ out.err='write_error'; finish(out); }
""".trimIndent()

    /** Evaluates [body] in the page with parameters [params]; returns the JSON object it finishes with, or null on timeout. */
    private fun runJs(webView: WebView, params: JSONObject, body: String): JSONObject? {
        val script = "(function(){window.__rb_out_done=false;window.__rb_out=null;" +
            "(async function(p){" + helpersJs + body + "})(" + params.toString() + ")" +
            ".catch(function(e){window.__rb_out=JSON.stringify({err:'js_error'});window.__rb_out_done=true;});})();"
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            webView.evaluateJavascript(script, null)
        }
        val deadline = System.currentTimeMillis() + 60_000L
        while (System.currentTimeMillis() < deadline) {
            if (evaluateRaw(webView, "window.__rb_out_done===true") == "true") {
                val raw = evaluateRaw(webView, "window.__rb_out") ?: return null
                val inner = runCatching { JSONTokener(raw).nextValue() as? String }.getOrNull() ?: return null
                return runCatching { JSONObject(inner) }.getOrNull()
            }
            Thread.sleep(300L)
        }
        return null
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

    // ---------------------------------------------------------------------------------------------------------------------------------
    // P-DOC: read-only discovery of the page-record docId whose profile keyID equals the full registered address (ADDRESS). Plan PLAN r3 §八.16.
    // No write and no key: the JS side decodes each by-sequence title in memory and returns only docId, profile keyIDs (public addresses) and
    // parse flags; the title never leaves the page. The output holds counts and, when exactly one record matches, its length and a SHA-256
    // prefix. The plaintext docId is printed only with revealDocId=1 (default off).
    // Any other outcome (no database, no match, several matches, unparsed or unindexed rows) is STOP_UNPROVEN: no docId is registered.
    // Required: expectedKeyId=<full 0x address, from the restricted ADDRESS field>, qaIndexEntry=<shared index code>.
    // Launches the app on its home entry only (the Transaction History page is not opened).
    // ---------------------------------------------------------------------------------------------------------------------------------

    /** Read-only discovery over document-store. Each winning by-sequence title is decoded in JS; only docId, keyIDs and flags return. */
    private val DISCOVER_BODY = """
var out={dbExists:false,storesMatch:false,docs:[],err:''};
try{
  var dbs = indexedDB.databases ? await indexedDB.databases() : [];
  out.dbExists = dbs.some(function(d){return d.name==='_pouch_conet';});
  if(!out.dbExists){ finish(out); return; }
  var db = await openDb();
  out.storesMatch = JSON.stringify(Array.from(db.objectStoreNames).sort()) === JSON.stringify(STORES);
  var tx = db.transaction(['document-store','by-sequence'],'readonly');
  var ds = tx.objectStore('document-store');
  var bs = tx.objectStore('by-sequence');
  var ids = await rq(ds.getAllKeys());
  for (var i=0;i<ids.length;i++){
    var docId = String(ids[i]);
    var row = await rq(ds.get(ids[i]));
    var rec = {docId:docId, indexHits:0, seqMatch:false, parsed:false, keyIds:[]};
    if(row){
      var hk = await rq(bs.index('_doc_id_rev').getAllKeys(IDBKeyRange.only(docId+'::'+String(row.winningRev))));
      rec.indexHits = hk.length;
      if(hk.length===1){
        var br = await rq(bs.get(hk[0]));
        rec.seqMatch = (row.seq === hk[0]);
        var t = (br && typeof br.title==='string') ? br.title : '';
        try{
          var j = JSON.parse(decodeURIComponent(escape(atob(t))));
          rec.parsed = true;
          var pr = Array.isArray(j.profiles) ? j.profiles : [];
          rec.keyIds = pr.map(function(x){ return (x && typeof x.keyID==='string') ? x.keyID : ''; });
        }catch(e){ rec.parsed = false; }
      }
    }
    out.docs.push(rec);
  }
  db.close();
  finish(out);
}catch(e){ out.err='read_error'; finish(out); }
""".trimIndent()

    /**
     * Anchored discovery, shared by P-DOC and by the B-MOVE re-check (receipt r5). Launches the app on its home entry only, reads
     * document-store and by-sequence in the page, and returns Unique only when exactly one record has index hit 1, seq match, a parsed title,
     * and profile keyIDs that all equal [expectedKeyId] (case-insensitive). The keyID and the docId come from the same record. Read only.
     */
    internal fun discoverUniqueDoc(expectedKeyId: String): DocDiscovery {
        val intent = Intent(Intent.ACTION_MAIN)
            .setComponent(ComponentName(targetPackage, "com.beamio.app.MainActivity"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return ActivityScenario.launch<Activity>(intent).use { scenario ->
            val webView = awaitEmbeddedWebView(scenario) ?: return@use DocDiscovery.Stop("no_webview", 0, 0, 0, 0)
            var read = JSONObject()
            val deadline = System.currentTimeMillis() + 60_000L
            while (true) {
                read = runJs(webView, JSONObject(), DISCOVER_BODY) ?: JSONObject()
                if (read.optBoolean("dbExists") || System.currentTimeMillis() >= deadline) break
                Thread.sleep(2_000L)
            }
            if (!read.optBoolean("dbExists") || !read.optBoolean("storesMatch") || read.optString("err", "").isNotEmpty()) {
                return@use DocDiscovery.Stop("db_unavailable", 0, 0, 0, 0)
            }
            val docs = read.optJSONArray("docs")
            val list = (0 until (docs?.length() ?: 0)).map { docs!!.getJSONObject(it) }
            val clean = list.filter { it.optInt("indexHits") == 1 && it.optBoolean("seqMatch") && it.optBoolean("parsed") }
            val matches = clean.filter { d ->
                val arr = d.optJSONArray("keyIds")
                val ids = (0 until (arr?.length() ?: 0)).map { arr!!.optString(it, "") }
                ids.isNotEmpty() && ids.all { it.equals(expectedKeyId, ignoreCase = true) }
            }
            val total = list.size
            val parsed = list.count { it.optBoolean("parsed") }
            if (matches.size == 1) {
                DocDiscovery.Unique(matches[0].optString("docId", ""), total, parsed, clean.size)
            } else {
                DocDiscovery.Stop(if (matches.isEmpty()) "no_match" else "multi_match", total, parsed, clean.size, matches.size)
            }
        }
    }

    @Test
    fun pDiscoverDocId() {
        selected("P-DOC")
        targetGate()
        val expectedKeyId = arg("expectedKeyId")?.takeIf { fullAddressRegex.matches(it) }
            ?: abort("expectedKeyId missing or not a full 0x address (no read)")
        val qaIndexEntry = arg("qaIndexEntry")?.takeIf { qaIndexEntryRegex.matches(it) }
            ?: abort("qaIndexEntry missing or malformed (no read)")
        val reveal = arg("revealDocId") == "1"
        val rep = linkedMapOf("CASE" to "P-DOC", "INDEX_ENTRY" to qaIndexEntry, "REVEAL_DOC_ID" to reveal.toString())
        when (val d = discoverUniqueDoc(expectedKeyId)) {
            is DocDiscovery.Stop -> {
                rep["RESULT"] = "STOP_UNPROVEN"
                rep["REASON"] = d.reason
                rep["DOC_TOTAL"] = d.total.toString()
                rep["DOC_PARSED"] = d.parsed.toString()
                rep["DOC_CLEAN_INDEX"] = d.clean.toString()
                rep["MATCH_COUNT"] = d.matches.toString()
                report(rep)
                abort("P-DOC: docId not unique (${d.reason}); no docId registered")
            }
            is DocDiscovery.Unique -> {
                rep["RESULT"] = "DOC_UNIQUE"
                rep["DOC_TOTAL"] = d.total.toString()
                rep["DOC_PARSED"] = d.parsed.toString()
                rep["DOC_CLEAN_INDEX"] = d.clean.toString()
                rep["MATCH_COUNT"] = "1"
                rep["DOC_ID_LEN"] = d.docId.length.toString()
                rep["DOC_ID_SHA256_16"] = docDigest16(d.docId)
                // The plaintext docId is printed only with revealDocId=1 (default off; PM decision, receipt r5 §6).
                if (reveal) rep["DOC_ID"] = d.docId
                report(rep)
            }
        }
    }
}

/** Result of [S25G1G4StepsTest.discoverUniqueDoc]: counts and the matched docId only. No keyID and no title leave the page. */
internal sealed class DocDiscovery {
    internal class Unique(val docId: String, val total: Int, val parsed: Int, val clean: Int) : DocDiscovery()
    internal class Stop(val reason: String, val total: Int, val parsed: Int, val clean: Int, val matches: Int) : DocDiscovery()
}

/** SHA-256 of the docId, first 16 hex digits. This digest is what the B-MOVE argument carries, never the docId itself. */
internal fun docDigest16(docId: String): String =
    java.security.MessageDigest.getInstance("SHA-256").digest(docId.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }.take(16)
