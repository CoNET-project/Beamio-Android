package com.beamio.app.embedded

import com.beamio.app.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.FileTime
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Store-build cold start: same-content identity, install identity, rule version, staging discard and canonical ZIP names.
 * The shell does not download or activate a PWA update; the bundled ZIP is its only source.
 */
class EmbeddedPwaSelectionTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var root: File
    private val hashStore = object : ActivatedAssetHashStore {
        var value: String? = null
        override fun get(): String? = value
        override fun set(value: String) { this.value = value }
    }

    private val jvmStatter = FileStatter { f ->
        try {
            val a = Files.readAttributes(f.toPath(), "unix:size,lastModifiedTime,ctime,ino,mode", LinkOption.NOFOLLOW_LINKS)
            val mode = (a["mode"] as Int)
            FileStat((a["size"] as Long), (a["lastModifiedTime"] as FileTime).to(TimeUnit.NANOSECONDS),
                (a["ctime"] as FileTime).to(TimeUnit.NANOSECONDS), (a["ino"] as Long),
                (mode and 0xF000) == 0xA000, (mode and 0xF000) == 0x8000, (mode and 0xF000) == 0x4000)
        } catch (_: Exception) {
            null
        }
    }

    @Before
    fun setUp() {
        root = tmp.newFolder("silentpass_pwa")
    }

    private class Pkg(val zip: ByteArray, val sha: String, val content: String, val ver: String)

    private fun pkg(ver: String, extra: String = ""): Pkg {
        val zip = zipOf(ver, extra)
        return Pkg(zip, OtaTestSigner.sha256(zip), OtaTestSigner.contentDigestOfZip(zip), ver)
    }

    private fun store(p: Pkg, build: Long = 191, install: String? = "fit:1000",
                      opener: (() -> java.io.InputStream)? = null) =
        EmbeddedPwaBundleStore(
            rootDir = root, openBundledZip = opener ?: { ByteArrayInputStream(p.zip) }, activatedAssetHash = hashStore,
            expectedZipSha256 = p.sha, expectedContentSha256 = p.content, embeddedZipVer = p.ver,
            shellBuild = build, statter = jvmStatter, installId = install,
        )

    private fun record() = ColdStartRecordFile(root).read()
    private fun recordFile() = File(root, ColdStartRecord.FILE_NAME)
    /** Brings active/ to a signed OTA bundle at [ver] (embedded [base] installed first, then staged + promoted). */
    // 3 same content, other zip container bytes: zip-changed, same full content digest -> kept-identical, no unpack
    @Test
    fun sameContentOtherZipBytesIsKeptIdentical() {
        val a = pkg("0.53.48")
        store(a).bootstrapIfNeeded()
        // same files, different zip container bytes (other compression level): same content digest
        val repacked = repack(a.zip)
        val b = Pkg(repacked, OtaTestSigner.sha256(repacked), OtaTestSigner.contentDigestOfZip(repacked), "0.53.48")
        assertEquals(a.content, b.content)
        val t = store(b)
        t.bootstrapIfNeeded()
        assertEquals("zip-changed", t.lastReason)
        assertEquals("kept-identical", record()?.decision)
        assertEquals(0, t.counters.unpack)
    }
    // 4 reinstall resets the ZIP check record (install identity); unknown identity writes no record
    @Test
    fun reinstallResetsRecordAndUnknownInstallWritesNothing() {
        val p = pkg("0.53.48")
        store(p, install = "fit:1000").bootstrapIfNeeded()
        val s = store(p, install = "fit:2000")
        s.bootstrapIfNeeded()
        assertEquals("install-changed", s.lastReason)
        assertEquals("fit:2000", record()?.installId)
        recordFile().delete()
        val u = store(p, install = null)
        u.bootstrapIfNeeded()
        assertFalse(recordFile().exists())
        assertEquals("install-unknown", store(p, install = null).also { it.bootstrapIfNeeded() }.lastReason)
    }

    // 5 rule version change is a miss
    @Test
    fun ruleVersionChangeIsAMiss() {
        val p = pkg("0.53.48")
        store(p).bootstrapIfNeeded()
        val rec = checkNotNull(record())
        ColdStartRecordFile(root).write(rec.copy(ruleVersion = 1))
        val s = store(p)
        s.bootstrapIfNeeded()
        assertEquals("rule-changed", s.lastReason)
    }

    // 7 a forged staging directory is discarded by the store bootstrap and never trusted
    @Test
    fun stagingIsDiscardedAndNeverTrusted() {
        val p = pkg("0.53.48")
        store(p).bootstrapIfNeeded()
        val active = File(root, "active")
        val forged = tmp.newFolder("forged")
        EmbeddedPwaZip.unzip(ByteArrayInputStream(zipOf("0.53.60", "forged")), forged)
        File(forged, "update.json").writeText("""{"ver":"0.53.60","filename":"SilentPassUI-0.53.60.zip","sig":"ok"}""")
        forged.copyRecursively(File(root, "staging"))
        val s = store(p)
        s.bootstrapIfNeeded()
        assertEquals("0.53.48", s.activeVersion())
        assertFalse(File(root, "staging").exists())
        // the forged bundle as active is unverifiable, never trusted
        active.deleteRecursively(); forged.copyRecursively(active)
        assertNull(store(p).verifiedActiveZipSha256())
    }
    // 12 the embedded content digest is the same full value on iOS (treeDigest of the frozen 0.53.84 ZIP,
    // = scripts/pwa-tree-digest.sh over the unzipped tree; cross-checked against 0.53.75 ZIP = 12eb4934...)
    @Test
    fun embeddedContentDigestEqualsIosTreeDigestFullLength() {
        assertEquals("7620f41180772c1b08d8b8ab3affe6bf76f3e07368f5bdda19ce0407e3243dc4", BuildConfig.PWA_ZIP_SHA256)
        assertEquals("d3e76f3a619ae1cf5f22b80823295f3e54fe618fe251d6b6db2d671bfca6725f", BuildConfig.PWA_CONTENT_SHA256)
    }

    // 13 the store build records network n/a and has no OTA state
    @Test
    fun storeRecordsNetworkNotApplicable() {
        val s = store(pkg("0.53.48"))
        s.bootstrapIfNeeded()
        assertEquals("n/a", record()?.network)
    }
    private fun zipOf(version: String, extra: String = ""): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            val files = linkedMapOf(
                "index.html" to """<!doctype html><html><head><script defer="defer" src="/static/js/main.js"></script></head><body><div id="root"></div></body></html>""",
                "update.json" to """{"ver":"$version","filename":"SilentPassUI-$version.zip"}""",
                "static/js/main.js" to "// fixture",
            )
            if (extra.isNotEmpty()) files["static/extra-$extra.txt"] = extra
            files.forEach { (name, body) -> zip.putNextEntry(ZipEntry(name)); zip.write(body.toByteArray()); zip.closeEntry() }
        }
        return OtaTestSigner.canonicalize(out.toByteArray())
    }

    private fun repack(zip: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            z.setLevel(0)
            java.util.zip.ZipInputStream(ByteArrayInputStream(zip)).use { zin ->
                var e = zin.nextEntry
                while (e != null) {
                    val data = zin.readBytes()
                    z.putNextEntry(ZipEntry(e.name)); z.write(data); z.closeEntry()
                    e = zin.nextEntry
                }
            }
        }
        return OtaTestSigner.canonicalize(out.toByteArray(), 0)
    }

}
