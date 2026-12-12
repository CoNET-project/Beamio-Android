package com.beamio.app.embedded

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.security.DigestInputStream
import java.security.MessageDigest

/** Remembers the SHA-256 of the APK's bundled zip that was last activated. */
internal interface ActivatedAssetHashStore {
    fun get(): String?
    fun set(value: String)
}

/**
 * Documents-backed PWA bundle: `active/` (live), `staging/` (downloaded), `backup/` (rollback).
 *
 * Every candidate (APK zip, OTA download, staged update) must be a
 * `build:embedded` bundle (`PUBLIC_URL=/`). A web build (homepage `/app`)
 * loads `/app/static/...`, which the shell cannot serve, and shows only a
 * broken icon, so it never replaces `active/`.
 *
 * The bundled zip is the only source (no remote install, no staging, no "newer version is kept"). On every cold start `active/` must have
 * the same file contents as the bundled zip, otherwise it is replaced by it. The bundled zip itself must match
 * `expectedZipSha256` (BuildConfig.PWA_ZIP_SHA256); if it does not, or `active/` still differs after the
 * replacement, bootstrap fails and nothing is loaded (no fallback to an old `active/`).
 */
open class EmbeddedPwaBundleStore internal constructor(
    val rootDir: File,
    private val openBundledZip: () -> InputStream,
    private val activatedAssetHash: ActivatedAssetHashStore,
    private val expectedZipSha256: String? = null,
    /** BuildConfig.PWA_CONTENT_SHA256: content digest of the embedded ZIP, computed at build time. */
    private val expectedContentSha256: String? = null,
    /** BuildConfig.PWA_ZIP_VER: the embedded ZIP's version from pwa-embed.lock (logs and the OTA comparison only). */
    private val embeddedZipVer: String? = null,
    /** BuildConfig.VERSION_CODE: auxiliary record identity only (a test build may change the ZIP under the same code). */
    private val shellBuild: Long = 0L,
    private val statter: FileStatter = AndroidFileStatter,
    /** Install identity ("fit:" + PackageInfo.firstInstallTime); null = unknown (records are not written). */
    private val installId: String? = null,
) {
    constructor(context: Context, expectedZipSha256: String?) : this(
        context, expectedZipSha256, null, null, 0L, null,
    )

    constructor(
        context: Context,
        expectedZipSha256: String?,
        expectedContentSha256: String?,
        embeddedZipVer: String?,
        shellBuild: Long,
        installId: String?,
    ) : this(
        rootDir = File(context.applicationContext.filesDir, EmbeddedPwaConstants.ROOT_DIR_NAME),
        openBundledZip = {
            context.applicationContext.assets.open(EmbeddedPwaConstants.BUNDLE_ASSET_NAME)
        },
        activatedAssetHash = SharedPrefsAssetHashStore(context.applicationContext),
        expectedZipSha256 = expectedZipSha256?.lowercase()?.takeIf { it.isNotBlank() },
        expectedContentSha256 = expectedContentSha256?.lowercase()?.takeIf { SHA256_HEX.matches(it) },
        embeddedZipVer = embeddedZipVer?.takeIf { it.isNotBlank() },
        shellBuild = shellBuild,
        statter = AndroidFileStatter,
        installId = installId,
    )

    // One lock for the whole process, not per instance: a relaunched MainActivity makes a new host and
    // store while the first bootstrap may still be running on the same silentpass_pwa/ directory.
    private val lock = PROCESS_LOCK

    val activeDir: File = File(rootDir, "active")
    val stagingDir: File = File(rootDir, "staging")
    val backupDir: File = File(rootDir, "backup")
    private val bundledDir: File get() = File(rootDir, "bundled")

    private val record = ColdStartRecordFile(rootDir)
    internal val counters = ColdStartCounters()
    private val variant: String get() = VARIANT_STORE
    private val pin: String? get() = expectedZipSha256?.takeIf { SHA256_HEX.matches(it) }

    /** The last cold start's path ("fast" / "full") and miss reason, for logs and tests. */
    @Volatile internal var lastPath: String = ""
        private set
    @Volatile internal var lastReason: String = ""
        private set

    /** True after a bootstrap that selected a verified active (fast hit or a trusted full pass); a later trust miss is then a mismatch. */
    @Volatile private var expectTrusted = false

    fun bootstrapIfNeeded() {
        val t0 = System.nanoTime()
        val c0 = counters.snapshot()
        verifiedBundle = null
        activeCheck = null
        expectTrusted = false
        synchronized(lock) {
            rootDir.mkdirs()
            val miss = fastPathMissReason()
            if (miss == null) {
                // Fast path: no APK ZIP read, no unpack, no version comparison, no full digest. Bridge trust is
                // seeded only from BuildConfig constants; the first trust check still hashes active/ in full.
                verifiedBundle = VerifiedBundle(this, checkNotNull(pin), checkNotNull(expectedContentSha256))
                expectTrusted = true
                lastPath = "fast"
                lastReason = "hit"
                logColdStart("fast", "hit", t0, c0)
                return
            }
            lastPath = "full"
            lastReason = miss
            try {
                if (!record.invalidate()) {
                    // "Delete before change": a record that cannot be deleted blocks any change to active/. Open a
                    // complete active as it is (trust still needs a full digest), write nothing, retry next start.
                    Log.e(TAG, "coldstart record cannot be deleted; active/ is not changed this start")
                    if (pin != null && expectedContentSha256 != null) verifiedBundle = VerifiedBundle(this, pin!!, expectedContentSha256)
                    if (!hasCompleteBundle(activeDir)) throw IllegalStateException("coldstart record cannot be deleted and no complete active bundle")
                    return
                }
                bootstrapStoreLocked()
            } finally {
                logColdStart("full", miss, t0, c0)
            }
        }
    }

    private fun logColdStart(path: String, reason: String, t0: Long, c0: IntArray) {
        val c = counters.snapshot()
        Log.i(
            TAG,
            "coldstart path=$path variant=$variant zipRead=${c[0] - c0[0]} unpack=${c[1] - c0[1]} " +
                "compare=${c[2] - c0[2]} digest=${c[3] - c0[3]} reason=$reason ms=${(System.nanoTime() - t0) / 1_000_000}",
        )
    }

    /** null = fast-path hit; otherwise the miss reason. Reads only small files and lstat facts. */
    private fun fastPathMissReason(): String? {
        val pinNow = pin ?: return "no-pin"
        val contentNow = expectedContentSha256 ?: return "no-content-const"
        val install = installId ?: return "install-unknown"
        val rec = record.read() ?: return if (record.file.exists()) "parse-error" else "no-record"
        if (rec.ruleVersion != ColdStartRecord.RULE_VERSION) return "rule-changed"
        if (rec.variant != variant) return "variant-changed"
        if (rec.installId != install) return "install-changed"
        if (rec.embeddedZipSha256 != pinNow) return "zip-changed"
        if (rec.embeddedContentDigest != contentNow) return "content-const-changed"
        if (record.tmpFile.exists() || bundledDir.exists()) return "residue"
        if (backupDir.exists() || stagingDir.exists()) return "residue"
        if (!hasCompleteBundle(activeDir)) return "active-incomplete"
        val fp = activeFingerprintV2() ?: return "fingerprint-unknown"
        if (fp != rec.activeFingerprint) return "fingerprint-changed"
        if (rec.selectedOrigin != ColdStartRecord.ORIGIN_EMBEDDED || rec.selectedContentDigest != contentNow) return "selected-mismatch"
        return null
    }

    private fun activeFingerprintV2(): String? =
        bundleFingerprint(activeDir, statter, setOf(LOADED_SHA_MARKER, LOADED_CONTENT_MARKER))

    /** Writes the completion record after active/ is final and verified ("write after"); a failure only costs a full pass next time. */
    private fun commitRecordLocked(selectedDigest: String, decision: String, embeddedOutcome: String, network: String) {
        val pinNow = pin ?: return
        val contentNow = expectedContentSha256 ?: return
        val install = installId ?: return Unit.also { Log.w(TAG, "coldstart record not written: install identity unknown") }
        val fp = activeFingerprintV2() ?: return
        val ok = record.write(
            ColdStartRecord(
                ruleVersion = ColdStartRecord.RULE_VERSION,
                variant = variant,
                installId = install,
                shellBuild = shellBuild,
                embeddedZipSha256 = pinNow,
                embeddedContentDigest = contentNow,
                embeddedVer = embeddedZipVer,
                embeddedOutcome = embeddedOutcome,
                selectedOrigin = ColdStartRecord.ORIGIN_EMBEDDED,
                selectedContentDigest = selectedDigest,
                selectedVer = readUpdateInfo(activeDir)?.ver,
                otaSignedFile = null,
                otaSignedFileSha256 = null,
                otaKeyId = null,
                otaKeyTableId = null,
                otaZipSha256 = null,
                generation = generationCounter,
                network = network,
                activeFingerprint = fp,
                decision = decision,
                completedAtUtc = ColdStartRecord.nowUtc(),
            ),
        )
        if (!ok) Log.w(TAG, "coldstart record not written (next start runs the full pass)")
    }

    /** Reads every byte of the APK ZIP and returns its SHA-256 without unpacking (zipRead +1). */
    private fun hashBundledZipLocked(): String {
        counters.zipRead++
        val digest = MessageDigest.getInstance("SHA-256")
        openBundledZip().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) { val n = input.read(buf); if (n < 0) break; digest.update(buf, 0, n) }
        }
        return digest.digest().joinToString("") { b -> "%02x".format(b) }
    }

    /**
     * Unpacks the APK ZIP into `bundled/` and returns (full SHA-256, partial asset hash). zipRead +1, unpack +1.
     * ZipInputStream stops at the central directory; the rest is read so the SHA covers every byte.
     */
    private fun unpackBundledZipLocked(): Pair<String, String> {
        counters.zipRead++
        counters.unpack++
        val dir = bundledDir
        if (dir.exists()) dir.deleteRecursively()
        dir.mkdirs()
        val digest = MessageDigest.getInstance("SHA-256")
        var partialHash: String? = null
        openBundledZip().use { input ->
            DigestInputStream(input, digest).use { hashed ->
                EmbeddedPwaZip.unzip(object : FilterInputStream(hashed) { override fun close() {} }, dir)
                partialHash = (digest.clone() as MessageDigest).digest().joinToString("") { byte -> "%02x".format(byte) }
                val buf = ByteArray(64 * 1024)
                while (hashed.read(buf) >= 0) Unit
            }
        }
        val full = digest.digest().joinToString("") { byte -> "%02x".format(byte) }
        return full to (partialHash ?: full)
    }

    private fun countedDigest(dir: File): String {
        counters.fullDigest++
        processFullDigests++
        return contentDigest(dir)
    }

    /** Store-build activation failure: delete the record first, then active/ (pinning semantics: nothing is loaded). */
    private fun deleteActiveLocked() {
        record.invalidate()
        activeDir.deleteRecursively()
    }

    /**
     * Store build: the bundled zip is the only source of `active/`.
     *  1. `staging/` and `backup/` are discarded (no remote or interrupted bundle is ever promoted).
     *  2. The bundled zip's SHA-256 must equal [expectedZipSha256] (pinning); otherwise active/ is deleted, nothing loads.
     *  3. `active/` is kept, without unpacking, when its content digest equals the build-time constant
     *     [expectedContentSha256]; otherwise the ZIP is unpacked, checked against the constant and replaces active/
     *     (an active that cannot be proven equal to the pinned package is repaired).
     *  4. After the replacement `active/` must equal the bundled content; if not, it is deleted and bootstrap
     *     fails (the caller shows the unavailable page; no fallback to an old `active/`).
     *  5. The completion record is written last.
     */
    private fun bootstrapStoreLocked() {
        val discarded = listOf(stagingDir, backupDir).filter { it.exists() }
        discarded.forEach { it.deleteRecursively() }
        if (discarded.isNotEmpty()) {
            Log.w(TAG, "store bootstrap: discarded ${discarded.joinToString { it.name }} (remote PWA update disabled)")
        }
        bundledDir.deleteRecursively()

        val constant = expectedContentSha256
        val activeDigestNow = if (constant != null && hasCompleteBundle(activeDir) && usesEmbeddedAssetPaths(activeDir)) countedDigest(activeDir) else null
        val keepWithoutUnpack = constant != null && activeDigestNow == constant
        var zipSha: String
        try {
            zipSha = if (keepWithoutUnpack) hashBundledZipLocked() else unpackBundledZipLocked().first
        } catch (e: Exception) {
            bundledDir.deleteRecursively()
            // the APK zip could not be read this time. Load active/ only if it is provably the content this same
            // APK zip (expectedZipSha256) produced on an earlier start: both markers match and its files hash to the
            // recorded content digest, with no missing script. Otherwise nothing is loaded. Nothing is deleted either way.
            if (activeVerifiedForExpectedZipLocked()) {
                Log.w(TAG, "store bootstrap: bundled SilentPassUI.zip unreadable (${e.javaClass.simpleName}); loading active, verified as this APK's content")
                return
            }
            throw BundleIntegrityException("store bootstrap: bundled SilentPassUI.zip unreadable and active/ not verified; nothing loaded")
        }
        // Fail closed: a store build without an expected SHA (lock missing at build time) loads nothing.
        if (expectedZipSha256 == null || zipSha != expectedZipSha256) {
            bundledDir.deleteRecursively()
            deleteActiveLocked()
            throw BundleIntegrityException(
                "store bootstrap: bundled SilentPassUI.zip sha256 ${shortDigest(zipSha)} != expected ${shortDigest(expectedZipSha256)}; nothing loaded",
            )
        }

        val bundledDigest: String
        val bundledVersion: String?
        val source: String
        val previousActive: String?
        if (keepWithoutUnpack) {
            bundledDigest = checkNotNull(constant)
            bundledVersion = readUpdateInfo(activeDir)?.ver
            previousActive = activeDigestNow
            source = "kept"
        } else {
            if (!hasValidBundle(bundledDir)) {
                bundledDir.deleteRecursively()
                deleteActiveLocked()
                throw BundleIntegrityException("store bootstrap: bundled SilentPassUI.zip did not contain index.html")
            }
            if (!usesEmbeddedAssetPaths(bundledDir)) {
                bundledDir.deleteRecursively()
                deleteActiveLocked()
                throw webBuildError("Bundled SilentPassUI.zip")
            }
            val bundledLines = countedLines(bundledDir)
            bundledDigest = digestOfLines(bundledLines)
            if (constant != null && bundledDigest != constant) {
                bundledDir.deleteRecursively()
                deleteActiveLocked()
                throw BundleIntegrityException(
                    "store bootstrap: bundled content ${shortDigest(bundledDigest)} != build constant ${shortDigest(constant)}; nothing loaded",
                )
            }
            bundledVersion = readUpdateInfo(bundledDir)?.ver
            previousActive = if (activeDir.isDirectory) (activeDigestNow ?: countedDigest(activeDir)) else null
            if (previousActive == bundledDigest) {
                bundledDir.deleteRecursively()
                source = "kept"
            } else {
                if (!replaceActiveWithDirectoryLocked(bundledDir)) {
                    bundledDir.deleteRecursively()
                    deleteActiveLocked()
                    throw BundleIntegrityException("store bootstrap: failed to activate bundled SilentPassUI.zip")
                }
                backupDir.deleteRecursively()
                generationCounter++
                source = "bundled"
            }
            onStoreReplaced(activeDir)
            val loadedLines = countedLines(activeDir)
            val loadedDigest = digestOfLines(loadedLines)
            if (loadedDigest != bundledDigest) {
                deleteActiveLocked()
                throw BundleIntegrityException(
                    "store bootstrap: active/ content ${shortDigest(loadedDigest)} != bundled ${shortDigest(bundledDigest)} after replacement; " +
                        "${describeDifference(bundledLines, loadedLines)}; nothing loaded",
                )
            }
        }
        File(activeDir, LOADED_SHA_MARKER).writeText(zipSha)
        File(activeDir, LOADED_CONTENT_MARKER).writeText(bundledDigest)
        activatedAssetHash.set(zipSha)
        verifiedBundle = VerifiedBundle(this, zipSha, bundledDigest)
        Log.i(
            TAG,
            "store bootstrap: source=$source ver=$bundledVersion zipSha256=${shortDigest(zipSha)} " +
                "contentDigest=${shortDigest(bundledDigest)} previousActive=${previousActive?.let { shortDigest(it) } ?: "none"}",
        )
        val decision = when {
            source == "kept" -> "kept-identical"
            previousActive == null -> "installed-first"
            else -> "repaired-unverifiable"
        }
        expectTrusted = true
        commitRecordLocked(bundledDigest, decision, if (source == "kept") "identical" else "enabled", "n/a")
    }

    private fun countedLines(dir: File): List<String> {
        counters.fullDigest++
        processFullDigests++
        return contentLines(dir)
    }

    /**
 * Called after the store bootstrap replaced `active/`; does nothing in the app. (same rule as iOS
     * BEAMIO_TEST_HOOKS): the unit-test hook that simulates on-disk corruption lives only in the test source set, in a
     * subclass that overrides this method; release and store contain no test hook.
     */
    protected open fun onStoreReplaced(activeDir: File) {}

    /** Thrown when the store build cannot prove that `active/` is the bundled zip. Nothing must be loaded. */
    class BundleIntegrityException(message: String) : IllegalStateException(message)

    /**
     * Version of the active bundle, or null when it cannot be read (update.json missing, truncated or corrupt).
     * An unreadable version is unknown, never "0.0.0": callers must not compare or display a substitute.
     */
    fun activeVersion(): String? = readUpdateInfo(activeDir)?.ver

    /** Read-only embedded bundle proof before the cold process creates a WebView. */
    internal fun verifyActiveEmbeddedForColdWake(): String? = synchronized(lock) {
        val expectedContent = expectedContentSha256 ?: return@synchronized null
        val marker = runCatching { File(activeDir, LOADED_CONTENT_MARKER).readText().trim() }.getOrNull()
        if (expectedContent != marker || !activeVerifiedForExpectedZipLocked()) null else expectedZipSha256
    }

    /**
     * Replace the active bundle without ever deleting it first.
     *
     * Both directories live under the same app-private filesystem, so renameTo
     * is the closest available atomic commit primitive. If the process dies
     * between the two renames, bootstrapIfNeeded() restores backupDir.
     */
    private fun replaceActiveWithDirectoryLocked(candidateDir: File): Boolean {
        if (!hasInstallableBundle(candidateDir)) return false
        // "Delete before change": no completion record may survive a change to active/; if it cannot be deleted, refuse.
        if (!record.invalidate()) {
            Log.e(TAG, "coldstart record cannot be deleted; refusing to change active/")
            return false
        }
        activeCheck = null
        if (backupDir.exists() && !backupDir.deleteRecursively()) return false

        val hadActive = activeDir.exists()
        if (hadActive && !activeDir.renameTo(backupDir)) return false
        if (candidateDir.renameTo(activeDir)) {
            return true
        }

        if (hadActive && !activeDir.exists() && backupDir.exists()) {
            backupDir.renameTo(activeDir)
        }
        return false
    }

    /**
     * §25.52Y.38 item 2 (c) (iii) / (h), §25.52Y.41 item 2: the zip SHA-256 whose bytes active/ holds now, or null.
     * active/ must have exactly the content of the bundled zip verified at this process's bootstrap, or of a downloaded
     * bundle verified against the published update.json (B5 record). A partial or changed active/, or a downloaded bundle
     * without a record, gives null. The full content digest is recomputed whenever the file list, sizes or modification
     * times differ from the last check.
     */
    fun verifiedActiveZipSha256(): String? {
        var mismatch = false
        val result = synchronized(lock) {
            try {
                // Cache key: the same metadata fingerprint as the completion record (size, mtime, ctime, inode). A
                // same-size rewrite with the mtime restored still changes ctime, so it is never served from the cache.
                // Without a readable fingerprint nothing is cached and every check hashes active/ in full.
                val fp = activeFingerprintV2()
                if (fp != null) activeCheck?.takeIf { it.first == fp }?.let { return@synchronized it.second }
                val digest = if (activeDir.isDirectory) countedDigest(activeDir) else null
                val embedded = verifiedBundle?.takeIf { it.store === this }
                val sha = when {
                    digest == null -> null
                    embedded != null && embedded.contentDigest == digest -> embedded.zipSha256
                    else -> null
                }
                Log.i(TAG, "trust digest computed trusted=${sha != null} process_total=$processFullDigests")
                if (sha == null && digest != null && expectTrusted) {
                    // The bundle selected as verified no longer matches any trusted source (silently changed after
                    // start). The bridge stays closed, the completion record is deleted (next cold start repairs) and
                    // the page is taken down (trustMismatchListener → unavailable page with Retry).
                    expectTrusted = false
                    record.invalidate()
                    mismatch = true
                }
                activeCheck = if (fp != null) fp to sha else null
                sha
            } catch (_: Exception) {
                null
            }
        }
        if (mismatch) {
            Log.e(TAG, "trust mismatch: active/ is not the verified bundle; bridge closed, record deleted, page taken down")
            trustMismatchListener?.invoke()
        }
        return result
    }

    /** Last trust check of active/: its fingerprint and the zip SHA-256 it matched (null = none). */
    @Volatile private var activeCheck: Pair<String, String?>? = null

    /**
 *true when active/ is provably what this APK's bundled zip produced: `.loaded-sha256` equals
     * [expectedZipSha256], `.loaded-content-sha256` equals the current content digest of active/, and no script named by
     * index.html is missing.
     */
    private fun activeVerifiedForExpectedZipLocked(): Boolean = try {
        val expected = expectedZipSha256
        val zipMarker = File(activeDir, LOADED_SHA_MARKER).takeIf { it.isFile }?.readText()?.trim()
        val contentMarker = File(activeDir, LOADED_CONTENT_MARKER).takeIf { it.isFile }?.readText()?.trim()
        expected != null && zipMarker == expected && contentMarker != null &&
            hasCompleteBundle(activeDir) && usesEmbeddedAssetPaths(activeDir) && contentDigest(activeDir) == contentMarker
    } catch (_: Exception) {
        false
    }

    fun pendingUpdateVersion(): String? = null

    private fun hasValidBundle(dir: File): Boolean =
        File(dir, "index.html").isFile

    /**: [hasValidBundle] and every local script named by index.html exists (a missing script renders blank). */
    internal fun hasCompleteBundle(dir: File): Boolean = hasValidBundle(dir) && missingScripts(dir).isEmpty()

    /** Local `<script src>` paths of index.html that are not files under [dir] (absolute URLs are ignored). */
    internal fun missingScripts(dir: File): List<String> {
        val html = try { File(dir, "index.html").readText() } catch (_: Exception) { return listOf("index.html") }
        return SCRIPT_SRC.findAll(html).map { it.groupValues[1] }
            .filter { src -> !src.startsWith("//") && !Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:").containsMatchIn(src) }
            .map { it.removePrefix("/").substringBefore('?').substringBefore('#') }
            .filter { it.isNotEmpty() && !File(dir, it).isFile }
            .toList()
    }

    private fun usesEmbeddedAssetPaths(dir: File): Boolean {
        val html = try {
            File(dir, "index.html").readText()
        } catch (_: Exception) {
            return false
        }
        return indexHtmlUsesEmbeddedAssetPaths(html)
    }

    private fun hasInstallableBundle(dir: File): Boolean =
        hasValidBundle(dir) && usesEmbeddedAssetPaths(dir)

    private fun readUpdateInfo(dir: File): EmbeddedPwaUpdateInfo? {
        val file = File(dir, "update.json")
        if (!file.isFile) return null
        return try {
            val json = JSONObject(file.readText())
            EmbeddedPwaUpdateInfo(
                ver = json.getString("ver"),
                filename = json.getString("filename"),
            )
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Digest of a bundle directory's file contents: every regular file (relative path and SHA-256), sorted,
     * except the [LOADED_SHA_MARKER] written by the store bootstrap. Two directories with the same digest
     * serve the same bytes.
     */
    internal fun contentDigest(dir: File): String = digestOfLines(contentLines(dir))

    private fun digestOfLines(lines: List<String>): String {
        val all = MessageDigest.getInstance("SHA-256")
        lines.forEach { all.update((it + "\n").toByteArray(Charsets.UTF_8)) }
        return all.digest().joinToString("") { b -> "%02x".format(b) }
    }

    /** Paths only (never file contents) of the first entries that differ, for the mismatch log. */
    private fun describeDifference(expected: List<String>, actual: List<String>): String {
        val e = expected.toSet()
        val a = actual.toSet()
        val missing = expected.filter { it !in a }.take(3).map { shortEntry(it) }
        val extra = actual.filter { it !in e }.take(3).map { shortEntry(it) }
        return "entries bundled=${expected.size} active=${actual.size} onlyBundled=$missing onlyActive=$extra"
    }

    /** "path\u0000sha" -> "path sha8…" for logs (no full-length digest in shell logs). */
    private fun shortEntry(line: String): String {
        val i = line.indexOf('\u0000')
        return if (i < 0) line else line.substring(0, i) + " " + shortDigest(line.substring(i + 1))
    }

    private fun contentLines(dir: File): List<String> {
        val root = dir.canonicalFile
        return root.walkTopDown()
            .filter { it.isFile && it.name != LOADED_SHA_MARKER && it.name != LOADED_CONTENT_MARKER }
            .map { file ->
                val rel = file.canonicalFile.relativeTo(root).invariantSeparatorsPath
                val sha = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
                    .joinToString("") { b -> "%02x".format(b) }
                "$rel\u0000$sha"
            }
            .sorted()
            .toList()
    }

    private class SharedPrefsAssetHashStore(context: Context) : ActivatedAssetHashStore {
        private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        override fun get(): String? = prefs.getString(KEY_ACTIVATED_ASSET_SHA256, null)

        override fun set(value: String) {
            prefs.edit().putString(KEY_ACTIVATED_ASSET_SHA256, value).apply()
        }
    }

    /** In-memory trust record of the bundled zip verified by this process's bootstrap (see [verifiedActiveZipSha256]). */
    private class VerifiedBundle(val store: EmbeddedPwaBundleStore, val zipSha256: String, val contentDigest: String)

    companion object {
        private val PROCESS_LOCK = Any()
        private val SHA256_HEX = Regex("^[0-9a-f]{64}$")

        /** Process-wide: one bootstrap per process; set by it, read by [verifiedActiveZipSha256] under [PROCESS_LOCK]. */
        @Volatile private var verifiedBundle: VerifiedBundle? = null

        /** The zip SHA-256 active/ provably holds now (see the instance method), from the store that bootstrapped last. */
        fun currentVerifiedActiveZipSha256(): String? = verifiedBundle?.store?.verifiedActiveZipSha256()
        internal const val VARIANT_STORE = "store"

        /** Process-wide number of full content digests (bootstrap and trust checks), for the acceptance counts. */
        @Volatile internal var processFullDigests = 0

        /**
         * Called (on the checking thread) when a trust check finds that the active bundle selected as verified no longer
         * matches: the shell takes the page down and shows the unavailable page with Retry.
         */
        @Volatile var trustMismatchListener: (() -> Unit)? = null

        /** Process-wide count of active/ changes, for the record's generation (logs and tests only). */
        @Volatile private var generationCounter = 0L
        private const val TAG = "BeamioEmbeddedPwa"
        private const val PREFS_NAME = "embedded_pwa_bundle"
        private const val KEY_ACTIVATED_ASSET_SHA256 = "activated_asset_sha256"

        /** Written into `active/` by the store bootstrap: SHA-256 of the bundled zip it came from. */
        const val LOADED_SHA_MARKER = ".loaded-sha256"

        /**: content digest of active/ recorded by the store bootstrap, used only to verify active/ when the APK zip is unreadable. */
        const val LOADED_CONTENT_MARKER = ".loaded-content-sha256"

        private val SCRIPT_SRC = Regex("""<script\b[^>]*\bsrc\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)

        /**
         * `src`/`href` attribute values starting with `/app/` (any quoting).
         * Only attributes count: the embedded build's `fc:miniapp` meta JSON
         * legitimately contains `https://beamio.app/app/`.
         */
        private val WEB_BUILD_ASSET = Regex("""\b(?:src|href)\s*=\s*["']?/app/""", RegexOption.IGNORE_CASE)

        /**
         * False for a web build (`homepage: /app`); true for `build:embedded` (`PUBLIC_URL=/`).
         * Keep in sync with `scripts/checkEmbeddedPwaZip.sh` and the iOS shell.
         */
        fun indexHtmlUsesEmbeddedAssetPaths(html: String): Boolean =
            !WEB_BUILD_ASSET.containsMatchIn(html)

        private fun webBuildError(what: String) = IllegalStateException(
            "$what loads assets from /app/ (web build); rebuild with build:embedded (PUBLIC_URL=/)",
        )
    }
}

/**
 * (2026-11-14): shell logs and log-bound messages never carry a full 64-hex digest (the bundled ZIP SHA-256 and the
 * content digest change with every build and trip the T-131 LS-G1 log scan). Only the first 8 hex digits, then "…".
 */
internal fun shortDigest(h: String?): String = if (h == null) "null" else h.take(8) + "…"
