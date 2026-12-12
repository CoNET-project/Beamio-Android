package com.beamio.app.embedded

import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.security.MessageDigest

/**
 * Test-only helpers for the store tests: a canonical ZIP writer and the shell's own content digest. No signing.
 */
internal object OtaTestSigner {
    fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** beamio-tree-v1 of a zip, computed with the shell's own content digest after unpacking. */
    fun contentDigestOfZip(zip: ByteArray): String {
        val dir = Files.createTempDirectory("ota-cd").toFile()
        try {
            EmbeddedPwaZip.unzip(ByteArrayInputStream(zip), dir)
            return EmbeddedPwaBundleStore(Files.createTempDirectory("ota-cd-root").toFile(), { ByteArrayInputStream(zip) }, object : ActivatedAssetHashStore {
                override fun get(): String? = null
                override fun set(value: String) {}
            }).contentDigest(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    /**
     * Canonical ZIP (spec v2 §5): entries in order, local headers contiguous from 0, no data descriptors, no comments,
     * names written as given (validity is the reader's job). [level] 0 still deflates (method 8); [stored] uses method 0.
     */
    fun canonicalZip(entries: List<Pair<String, ByteArray>>, level: Int = 6, stored: Boolean = false,
                     declaredSize: Map<String, Long> = emptyMap()): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val central = java.io.ByteArrayOutputStream()
        fun le16(o: java.io.OutputStream, v: Int) { o.write(v and 0xff); o.write((v ushr 8) and 0xff) }
        fun le32(o: java.io.OutputStream, v: Long) { le16(o, (v and 0xffff).toInt()); le16(o, ((v ushr 16) and 0xffff).toInt()) }
        for ((name, data) in entries) {
            val crc = java.util.zip.CRC32().apply { update(data) }.value
            val body = if (stored) data else {
                val d = java.util.zip.Deflater(level, true)
                d.setInput(data); d.finish()
                val bo = java.io.ByteArrayOutputStream(); val buf = ByteArray(8192)
                while (!d.finished()) { val n = d.deflate(buf); bo.write(buf, 0, n) }
                d.end(); bo.toByteArray()
            }
            val nb = name.toByteArray(Charsets.UTF_8)
            val method = if (stored) 0 else 8
            val off = out.size().toLong()
            val usize = declaredSize[name] ?: data.size.toLong()
            le32(out, 0x04034b50); le16(out, 20); le16(out, 0); le16(out, method); le16(out, 0); le16(out, 0x21)
            le32(out, crc); le32(out, body.size.toLong()); le32(out, usize); le16(out, nb.size); le16(out, 0)
            out.write(nb); out.write(body)
            le32(central, 0x02014b50); le16(central, 0x0314); le16(central, 20); le16(central, 0); le16(central, method)
            le16(central, 0); le16(central, 0x21); le32(central, crc); le32(central, body.size.toLong()); le32(central, usize)
            le16(central, nb.size); le16(central, 0); le16(central, 0); le16(central, 0); le16(central, 0)
            le32(central, 0x81a4L shl 16); le32(central, off); central.write(nb)
        }
        val cdOff = out.size().toLong()
        val cd = central.toByteArray()
        out.write(cd)
        le32(out, 0x06054b50); le16(out, 0); le16(out, 0); le16(out, entries.size); le16(out, entries.size)
        le32(out, cd.size.toLong()); le32(out, cdOff); le16(out, 0)
        return out.toByteArray()
    }

    /** Rewrites any zip (e.g. from ZipOutputStream, which writes data descriptors) in canonical form; directories dropped. */
    fun canonicalize(zip: ByteArray, level: Int = 6): ByteArray {
        val entries = ArrayList<Pair<String, ByteArray>>()
        java.util.zip.ZipInputStream(ByteArrayInputStream(zip)).use { zin ->
            var e = zin.nextEntry
            while (e != null) {
                if (!e.isDirectory) entries.add(e.name to zin.readBytes())
                e = zin.nextEntry
            }
        }
        return canonicalZip(entries, level)
    }
}
