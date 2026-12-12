package com.beamio.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

class VoiceV4SumsTest {
    @Test fun packagedVectorsMatchSums() {
        val sumsUrl = javaClass.classLoader?.getResource("voice-v4/SHA256SUMS")
        checkNotNull(sumsUrl) { "voice-v4/SHA256SUMS missing" }
        val sumsPath = java.nio.file.Paths.get(sumsUrl.toURI())
        val root = sumsPath.parent
        val sums = Files.readAllBytes(sumsPath)
        val files = readManagedFiles(root)
        val actualPaths = listFiles(root)
        assertTrue("voice-v4 SHA256SUMS listed item missing or digest mismatch", verify(sums, files, actualPaths))
    }

    @Test fun changedByteFailsSums() {
        val (sums, files, actualPaths) = packageCopy()
        val changed = files.toMutableMap()
        val first = changed.keys.sorted().first()
        val bytes = changed.getValue(first).copyOf()
        bytes[0] = (bytes[0].toInt() xor 1).toByte()
        changed[first] = bytes
        assertFalse(verify(sums, changed, actualPaths))
    }

    @Test fun missingManifestEntryFailsSums() {
        val (sums, files, actualPaths) = packageCopy()
        val changed = files.toMutableMap()
        val removed = changed.keys.sorted().first()
        changed.remove(removed)
        assertFalse(verify(sums, changed, actualPaths - removed))
    }

    @Test fun unlistedPackageExtrasDoNotFailSums() {
        val (sums, files, actualPaths) = packageCopy()
        val changed = files.toMutableMap()
        changed["vectors/unlisted-extra.json"] = byteArrayOf(1, 2, 3)
        assertTrue(verify(sums, changed, actualPaths + "vectors/unlisted-extra.json"))
    }

    @Test fun sumsEntryWithoutFileFails() {
        val (sums, files, actualPaths) = packageCopy()
        val added = ("0".repeat(64) + "  vectors/missing-from-package.json\n").toByteArray()
        assertFalse(verify(sums + added, files, actualPaths))
    }

    private fun packageCopy(): Triple<ByteArray, Map<String, ByteArray>, Set<String>> {
        val sumsUrl = checkNotNull(javaClass.classLoader?.getResource("voice-v4/SHA256SUMS"))
        val sumsPath = java.nio.file.Paths.get(sumsUrl.toURI())
        val root = sumsPath.parent
        val files = readManagedFiles(root)
        return Triple(Files.readAllBytes(sumsPath), files, listFiles(root))
    }

    private fun readManagedFiles(root: Path): Map<String, ByteArray> {
        val paths = listFiles(root)
        return paths.associateWith { relative -> Files.readAllBytes(root.resolve(relative)) }
    }

    private fun listFiles(root: Path): Set<String> = Files.walk(root).use { stream ->
        stream.filter { Files.isRegularFile(it) }
            .map { root.relativize(it).toString().replace('\\', '/') }
            .filter { it != "SHA256SUMS" }
            .toList()
            .toSet()
    }

    private fun verify(sums: ByteArray, files: Map<String, ByteArray>, actualPaths: Set<String>): Boolean {
        val text = sums.toString(Charsets.UTF_8)
        val expected = linkedMapOf<String, String>()
        for (line in text.split('\n').filter { it.isNotEmpty() }) {
            val separator = line.indexOf("  ")
            if (separator != 64 || line.length <= separator + 2) return false
            val sha = line.substring(0, separator)
            val path = line.substring(separator + 2)
            if (!sha.matches(Regex("[0-9a-f]{64}")) || path.startsWith('/') || ".." in path.split('/')) return false
            if (expected.put(path, sha) != null) return false
        }
        if (!expected.keys.all { it in actualPaths && it in files }) return false
        return expected.all { (path, sha) -> sha256(files[path] ?: return false) == sha }
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }
}
