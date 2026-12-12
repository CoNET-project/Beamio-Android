package com.beamio.app.embedded

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * review (ota-active-version-unknown-boundary-review-2026-11-17): an unreadable active version is unknown, never
 * "0.0.0". The bootstrap reinstalls the embedded ZIP so the active version is readable again, and a staged leftover is discarded.
 */
class EmbeddedPwaActiveVersionUnknownTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var root: File
    private var bundledZip: ByteArray? = null
    private val hashStore = object : ActivatedAssetHashStore {
        var value: String? = null
        override fun get(): String? = value
        override fun set(value: String) {
            this.value = value
        }
    }

    @Before
    fun setUp() {
        root = tmp.newFolder("silentpass_pwa")
    }

    /** Pinned like every production build (the embedded ZIP's SHA-256 from the lock), so it is a verified candidate. */
    private fun newStore() = EmbeddedPwaBundleStore(
        rootDir = root,
        openBundledZip = { ByteArrayInputStream(checkNotNull(bundledZip) { "no bundled zip" }) },
        activatedAssetHash = hashStore,
        expectedZipSha256 = bundledZip?.let { b -> MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) } },
    )

    /** Active bundle with a complete index and script. [version] null: update.json absent; [corrupt]: truncated JSON. */
    private fun writeBundle(dir: File, version: String?, corrupt: Boolean = false) {
        dir.mkdirs()
        File(dir, "index.html").writeText(indexHtml())
        File(dir, "static/js").mkdirs()
        File(dir, "static/js/main.js").writeText("// fixture")
        when {
            version == null -> Unit
            corrupt -> File(dir, "update.json").writeText("""{"ver":"$version""")
            else -> File(dir, "update.json").writeText(updateJson(version))
        }
    }

    private fun zipOf(version: String): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            mapOf(
                "index.html" to indexHtml(),
                "update.json" to updateJson(version),
                "static/js/main.js" to "// fixture",
            ).forEach { (name, body) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(body.toByteArray())
                zip.closeEntry()
            }
        }
        return OtaTestSigner.canonicalize(out.toByteArray())
    }

    private fun indexHtml() =
        """<!doctype html><html><head><link rel="icon" href="/favicon.ico"/>""" +
            """<script defer="defer" src="/static/js/main.js"></script>""" +
            """<link href="/static/css/main.css" rel="stylesheet"></head>""" +
            """<body><div id="root"></div></body></html>"""

    private fun updateJson(version: String) = """{"ver":"$version","filename":"SilentPassUI-$version.zip"}"""

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** A staged directory as an interrupted download would leave it (the store bootstrap discards it). */
    private fun writeStaged(store: EmbeddedPwaBundleStore, version: String) =
        writeBundle(store.stagingDir, version)

    // 1 unknown is not 0.0.0

    @Test
    fun corruptActiveUpdateJsonReadsAsUnknownNotZero() {
        writeBundle(File(root, "active"), "0.52.935", corrupt = true)
        val store = newStore()
        assertNull(store.activeVersion())
    }

    // Required case: active update.json corrupt -> the embedded 935 is reinstalled and active stays 935

    @Test
    fun corruptActiveIsRepairedToEmbedded935() {
        writeBundle(File(root, "active"), "0.52.935", corrupt = true)
        bundledZip = zipOf("0.52.935")
        hashStore.value = sha256(bundledZip!!)
        val store = newStore()
        assertNull(store.activeVersion())

        store.bootstrapIfNeeded()

        assertEquals("0.52.935", store.activeVersion())
        assertFalse(store.stagingDir.exists())
    }

    // Required case: update.json missing -> after start, embedded 935 is back and its version is readable

    @Test
    fun missingActiveUpdateJsonIsReinstalledAndVersionIsReadable() {
        writeBundle(File(root, "active"), null)
        bundledZip = zipOf("0.52.935")
        hashStore.value = sha256(bundledZip!!)
        val store = newStore()
        assertNull(store.activeVersion())

        store.bootstrapIfNeeded()

        assertEquals("0.52.935", store.activeVersion())
        assertTrue(File(store.activeDir, "update.json").isFile)
    }

    // Start-up path: a staged 936 must not replace an unknown active; the bootstrap reinstalls the embedded 935

    @Test
    fun bootstrapDiscardsStagedBundleWhenActiveVersionIsUnknown() {
        writeBundle(File(root, "active"), "0.52.935", corrupt = true)
        bundledZip = zipOf("0.52.935")
        hashStore.value = sha256(bundledZip!!)
        val store = newStore()
        writeStaged(store, "0.52.936")

        store.bootstrapIfNeeded()

        assertEquals("0.52.935", store.activeVersion())
        assertFalse(store.stagingDir.exists())
    }
}
