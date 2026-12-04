package com.beamio.app.s25preread

import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assume
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * S25 B steps (PLAN r3 §八.14 to §八.17; receipt r6). Wallet-entry scoped quarantine for the stage-A-then-G4 check.
 *
 *  - B-PRE (read only; no vault state read, nothing decrypted). Inventory of native_wallet_v1 (name, size, sha256, mtime) and mnemonic_sets_v1
 *    (name, size and mtime only, no content hash), wrap and page alias presence, and a manifest in the test's private cache. Phase `baseline` runs
 *    before the C1 write, phase `postC1` after it (with the C1 run suffix). Decision: NO_ENTRY | CLASSIFIED | STOP_UNPROVEN.
 *  - B-MOVE: walletProof is Unprovable on every path until the owner rules on attribution (receipt r6, PM ruling), so B-MOVE stops before any move.
 *    Its guards (digest checks, the anchored docId re-check, refusal of .isolated. and pgp names, pgp digests, verification after the move) stay in
 *    the code and are verified by reading only until then.
 *  - B-RESTORE (fresh process): moves everything G4 wrote in native_wallet_v1 aside into native_wallet_v1.G4-<UTC> (recorded first; same-named
 *    wallet control files and isolated copies included), moves the B entries back, and checks the name set, sizes, digests, PGP files,
 *    mnemonic_sets_v1 and the alias presence against the postC1 manifest. Nothing is deleted. NO_B_DIR is not a success.
 *  - B-RESTORE-SELFTEST: runs the move-aside and move-back sequence of B-RESTORE on synthetic files under cacheDir/s25b-selftest only.
 *
 * Gates on every step: instrumentation argument s25Step names the step and the target package is com.beamio.app.t168.acc. Confirmations
 * (forceStopConfirmed, bPreConfirmed, productEoaMatched, freshProcess) come from the device seat as "1".
 * Output: fixed category keys through sendStatus only. No mnemonic, EOA, keyID, docId, title, content, docId digest or key material is emitted.
 * No Log call. No run-as, no pm clear, no product hook.
 */
@RunWith(AndroidJUnit4::class)
class S25BEntryTest {

    private val targetPackage = "com.beamio.app.t168.acc"
    private val zeroEoa = "0x" + "0".repeat(40)
    private val utcRegex = Regex("^[0-9]{8}T[0-9]{6}Z$")
    private val fullAddressRegex = Regex("^0x[0-9a-fA-F]{40}$")
    private val qaIndexEntryRegex = Regex("^qa[A-Za-z0-9]{4,60}$")
    private val pointerRegex = Regex("^(0x[0-9a-f]{40})\\|(plain|v3)\\|([0-9]+)$")
    private val plainSetRegex = Regex("^set\\.(0x[0-9a-f]{40})\\.plain\\.[0-9]+\\.v1$")
    private val v3SetRegex = Regex("^set\\..+\\.v3\\..+\\.v1$")
    private val walletControlNames = setOf("wallet.v1.rec", "wallet.v1.ok", "wallet.v1.mnem", "wallet.v1.intent", "wallet.v1.commit")
    private val wrapAlias = "beamio.wallet.wrap.v1"
    private val pageAlias = "beamio.page.record.v1"
    private val nativeDirName = "native_wallet_v1"
    private val storeDirName = "mnemonic_sets_v1"

    /**
     * Policy for account store entries (plain set files of expectedKeyId). Independent review r2 §2.1: keeping them breaks the B isolation
     * premise, because the store is an account source. Fail closed until PM rules. false = STOP_UNPROVEN.
     */
    private val keepAccountStoreEntries = false

    private data class Entry(val name: String, val size: Long, val sha256: String, val mtime: Long)

    private data class PreManifest(
        val phase: String,
        val decision: String,
        val nativeDigest: String,
        val storeDigest: String,
        val wrapAlias: String,
        val pageAlias: String,
        val nativeEntries: List<Entry>,
        val storeEntries: List<Entry>,
    )

    private data class StoreVerdict(
        val stop: List<String>,
        val accountSets: Int,
        val c1Sets: Int,
        val pointer: String,
        val c1Verified: Boolean,
    )

    private data class Identity(val full: String, val bare: String)

    private class Proof(val ok: Boolean, val reason: String, val flags: Map<String, String>)

    private fun arg(key: String): String? = InstrumentationRegistry.getArguments().getString(key)

    private fun selected(step: String) {
        Assume.assumeTrue("step $step not selected", arg("s25Step") == step)
    }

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

    private fun report(values: Map<String, String>) {
        val bundle = Bundle()
        values.forEach { (key, value) -> bundle.putString(key, value) }
        InstrumentationRegistry.getInstrumentation().sendStatus(0, bundle)
    }

    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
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

    /** Name-free file meta for the C1 run marker: size and mtime only (PM ruling for store files, receipt r6). */
    private fun metaOf(f: File): String = "${f.length()}|${f.lastModified()}"

    /** Native directory children: name, size, sha256 of the bytes (DIR for a subdirectory), mtime. Empty when the directory is missing. */
    private fun inventory(dir: File): List<Entry> {
        if (!dir.isDirectory) return emptyList()
        val children = dir.listFiles() ?: return emptyList()
        return children.sortedBy { it.name }.map { child ->
            if (child.isDirectory) Entry(child.name, 0L, "DIR", child.lastModified())
            else Entry(child.name, child.length(), sha256(child), child.lastModified())
        }
    }

    /** Store children: name, size and mtime only. No content is read or hashed (PM ruling, receipt r6); the sha256 field is the placeholder "-". */
    private fun inventoryStore(dir: File): List<Entry> {
        if (!dir.isDirectory) return emptyList()
        val children = dir.listFiles() ?: return emptyList()
        return children.sortedBy { it.name }.map { child ->
            Entry(child.name, if (child.isDirectory) 0L else child.length(), "-", child.lastModified())
        }
    }

    /** Digest over name, size and sha256 of each native entry, sorted by name. The same function is used for the manifest and for every check. */
    private fun digestOf(entries: List<Entry>): String {
        val md = MessageDigest.getInstance("SHA-256")
        entries.sortedBy { it.name }.forEach { md.update("${it.name}|${it.size}|${it.sha256}\n".toByteArray(Charsets.UTF_8)) }
        return md.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    /** Digest over name, size and mtime of each store entry (no content). */
    private fun storeDigestOf(entries: List<Entry>): String {
        val md = MessageDigest.getInstance("SHA-256")
        entries.sortedBy { it.name }.forEach { md.update("${it.name}|${it.size}|${it.mtime}\n".toByteArray(Charsets.UTF_8)) }
        return md.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    /** Category of a native-directory child name, from its name only. */
    private fun classifyNative(name: String): String = when {
        name in walletControlNames -> "WALLET_CONTROL"
        name.startsWith("pgp.v1.") -> "PGP_RECORD"
        name.contains("discard") -> "RESIDUE_DISCARD"
        name.contains(".isolated.") -> "RESIDUE_ISOLATED"
        name.contains("sealed") -> "RESIDUE_SEALED"
        name.contains("retained") -> "RESIDUE_RETAINED"
        name.contains("audit") -> "RESIDUE_AUDIT"
        else -> "UNCLASSIFIED"
    }

    private fun isStopClass(category: String): Boolean = category.startsWith("RESIDUE_") || category == "UNCLASSIFIED"

    /** Category of an entry that G4 wrote, from its name only. */
    private fun g4Kind(name: String): String = when {
        name.contains(".isolated.") -> "ISOLATED_COPY"
        name in walletControlNames -> "WALLET_CONTROL"
        else -> classifyNative(name)
    }

    private fun aliasPresent(alias: String): Boolean {
        val ks = KeyStore.getInstance("AndroidKeyStore")
        ks.load(null)
        return ks.containsAlias(alias)
    }

    private fun identityArgs(): Identity {
        val full = arg("expectedKeyId")?.takeIf { fullAddressRegex.matches(it) }
            ?: abort("expectedKeyId missing or not a full 0x address (no step)")
        arg("qaIndexEntry")?.takeIf { qaIndexEntryRegex.matches(it) } ?: abort("qaIndexEntry missing or malformed (no step)")
        return Identity(full = full.lowercase(), bare = full.lowercase().removePrefix("0x"))
    }

    private fun loadManifest(cacheDir: File, suffix: String): PreManifest? {
        val file = File(File(cacheDir, "s25b"), "pre-$suffix.manifest")
        if (!file.isFile) return null
        val lines = file.readLines(Charsets.UTF_8)
        fun value(key: String): String? = lines.firstOrNull { it.startsWith("$key=") }?.substringAfter("=")
        fun entries(prefix: String): List<Entry> = lines.filter { it.startsWith("$prefix|") }.map { line ->
            val p = line.split("|")
            Entry(p[1], p[2].toLong(), p[3], p[4].toLong())
        }
        val phase = value("PHASE") ?: return null
        val decision = value("DECISION") ?: return null
        val nativeDigest = value("NATIVE_DIGEST") ?: return null
        val storeDigest = value("STORE_DIGEST") ?: return null
        val wrap = value("WRAP_ALIAS") ?: return null
        val page = value("PAGE_ALIAS") ?: return null
        return PreManifest(phase, decision, nativeDigest, storeDigest, wrap, page, entries("NATIVE"), entries("STORE"))
    }

    /**
     * True only for postC1 with this run's C1 marker: the marker names the zero-EOA set, the current pointer and the .bak by name, size and mtime,
     * and each still matches. Nothing is read into the output; no content is hashed.
     */
    private fun c1Verified(phase: String, c1Suffix: String?, cacheDir: File, storeDir: File): Boolean {
        if (phase != "postC1" || c1Suffix == null || !utcRegex.matches(c1Suffix)) return false
        val dir = File(cacheDir, "s25g1g4")
        val marker = File(dir, "c1-run-$c1Suffix.marker")
        if (!marker.isFile) return false
        val kv = marker.readLines(Charsets.UTF_8).mapNotNull { line ->
            val i = line.indexOf('=')
            if (i > 0) line.substring(0, i) to line.substring(i + 1) else null
        }.toMap()
        if (kv["RUN"] != "C1" || kv["TS"] != c1Suffix || kv["SET"] != "set.$zeroEoa.plain.1.v1") return false
        val setFile = File(storeDir, "set.$zeroEoa.plain.1.v1")
        val pointer = File(storeDir, "current.v1")
        val bak = kv["BAK"] ?: return false
        if (bak == "none" || !setFile.isFile || !pointer.isFile) return false
        val bakFile = File(dir, bak)
        return bakFile.isFile &&
            metaOf(setFile) == kv["SET_META"] &&
            metaOf(pointer) == kv["CURRENT_META"] &&
            metaOf(bakFile) == kv["BAK_META"]
    }

    /**
     * Store classification (receipt r6, PM rule with the review r2 objection kept visible). Names, sizes and mtimes are read, and the current
     * pointer text (a public address and version, not key material). Set contents are not hashed. Account sets are STOP while
     * keepAccountStoreEntries is false. The all-zero EOA set is accepted only in postC1 with the run marker. v3 sets and anything else stop.
     */
    private fun classifyStore(
        store: List<Entry>,
        storeDir: File,
        expectedLower: String,
        phase: String,
        c1Suffix: String?,
        cacheDir: File,
    ): StoreVerdict {
        val stops = mutableListOf<String>()
        val c1Ok = c1Verified(phase, c1Suffix, cacheDir, storeDir)
        var accountSets = 0
        var c1Sets = 0
        var pointer = "absent"
        for (e in store) {
            val name = e.name
            val plain = plainSetRegex.matchEntire(name)
            when {
                name == "current.v1" -> {
                    val text = File(storeDir, name).readText(Charsets.UTF_8).trim()
                    val m = pointerRegex.matchEntire(text)
                    pointer = when {
                        m == null -> "invalid"
                        m.groupValues[2] != "plain" -> "v3"
                        m.groupValues[1] == expectedLower -> "account"
                        m.groupValues[1] == zeroEoa && m.groupValues[3] == "1" && c1Ok -> "c1"
                        else -> "other"
                    }
                    if (pointer != "account" && pointer != "c1") stops += "pointer_$pointer"
                }
                plain != null -> {
                    val eoa = plain.groupValues[1]
                    if (eoa == expectedLower) {
                        accountSets++
                        if (!keepAccountStoreEntries) stops += "account_set_policy"
                    } else if (eoa == zeroEoa && name == "set.$zeroEoa.plain.1.v1") {
                        if (phase != "postC1") {
                            stops += "c1_residue_at_baseline"
                        } else if (!c1Ok) {
                            stops += "c1_residue_without_marker"
                        } else {
                            c1Sets++
                        }
                    } else {
                        stops += "plain_set_other"
                    }
                }
                v3SetRegex.matches(name) -> stops += "v3_set"
                else -> stops += "store_unclassified"
            }
        }
        if (store.isNotEmpty() && store.none { it.name == "current.v1" }) stops += "pointer_absent_with_sets"
        return StoreVerdict(stops.distinct(), accountSets, c1Sets, pointer, c1Ok)
    }

    /**
     * Ownership proof for B-MOVE (receipt r6, PM ruling). Attribution is pending the owner's decision, so this is Unprovable on every path and
     * B-MOVE stops before any move. selfDeclaredProof (method A) is kept below for that ruling and is not on any call path.
     */
    private fun walletProof(): Proof = Proof(false, "unprovable_pending_owner_ruling", linkedMapOf())

    /**
     * Method A, kept for the owner's ruling and NOT called (receipt r6). Each wallet control file that is JSON names its account in the clear
     * top-level `eoa` (SDK 93ffbfe8: NativeWalletVault phraseReadable and recordOwnedBy read only that field). Nothing is decrypted here.
     */
    private fun selfDeclaredProof(nativeDir: File, expectedLower: String): Proof {
        val flags = linkedMapOf<String, String>()
        val present = (nativeDir.listFiles()?.map { it.name } ?: emptyList()).filter { it in walletControlNames }.toSet()
        fun declaredEoa(name: String): String? {
            val text = File(nativeDir, name).readText(Charsets.UTF_8)
            return runCatching { JSONObject(text).optString("eoa", "").lowercase() }.getOrNull()?.ifEmpty { null }
        }
        if ("wallet.v1.mnem" !in present) return Proof(false, "mnem_absent", flags)
        val mnemEoa = declaredEoa("wallet.v1.mnem")
        flags["SELF_MNEM_EOA"] = flag(mnemEoa == expectedLower)
        if (mnemEoa == null) return Proof(false, "mnem_eoa_undeclared", flags)
        if (mnemEoa != expectedLower) return Proof(false, "mnem_eoa_other", flags)
        for (name in listOf("wallet.v1.rec", "wallet.v1.intent", "wallet.v1.commit")) {
            if (name !in present) continue
            val short = name.removePrefix("wallet.v1.")
            val declared = declaredEoa(name)
            flags["SELF_${short.uppercase()}_EOA"] = flag(declared == expectedLower)
            if (declared != expectedLower) return Proof(false, "${short}_eoa_not_account", flags)
        }
        val markPresent = "wallet.v1.ok" in present
        flags["MARK_PRESENT"] = flag(markPresent)
        if (markPresent && "wallet.v1.rec" !in present) return Proof(false, "marker_without_rec", flags)
        return Proof(true, "self_declared_match", flags)
    }

    // ---------------------------------------------------------------------------------------------------------------------------------
    // B-PRE: read only. Phase baseline (before C1) or postC1 (after C1, with its run suffix). Manifest to cacheDir, decision, no move.
    // Required: expectedKeyId (full 0x address), qaIndexEntry, phase, and c1Suffix when phase=postC1.
    // ---------------------------------------------------------------------------------------------------------------------------------

    @Test
    fun bPreInventory() {
        selected("B-PRE")
        targetGate()
        val phase = arg("phase")?.takeIf { it == "baseline" || it == "postC1" } ?: abort("phase must be baseline or postC1 (no inventory)")
        val c1Suffix = if (phase == "postC1") {
            arg("c1Suffix")?.takeIf { utcRegex.matches(it) } ?: abort("c1Suffix missing for postC1 (no inventory)")
        } else {
            null
        }
        val identity = identityArgs()
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val ts = utcNow()
        val nativeDir = File(ctx.filesDir, nativeDirName)
        val storeDir = File(ctx.noBackupFilesDir, storeDirName)
        val nativeEntries = inventory(nativeDir)
        val storeEntries = inventoryStore(storeDir)
        val wrapPresent = aliasPresent(wrapAlias)
        val pagePresent = aliasPresent(pageAlias)
        val categories = nativeEntries.groupingBy { classifyNative(it.name) }.eachCount()
        val pgpForAccount = nativeEntries.count { it.name.startsWith("pgp.v1.") && it.name.contains(identity.bare) }
        val pgpOther = (categories["PGP_RECORD"] ?: 0) - pgpForAccount
        val walletCount = nativeEntries.count { it.name in walletControlNames }
        val residue = nativeEntries.count { isStopClass(classifyNative(it.name)) }
        val verdict = classifyStore(storeEntries, storeDir, identity.full, phase, c1Suffix, ctx.cacheDir)

        val stops = mutableListOf<String>()
        if (residue > 0) stops += "native_residue"
        // G4 reuses the wrap alias only while it is present (receipt r5 §4). Without it, a restored MNEM could not be opened.
        if (walletCount > 0 && !wrapPresent) stops += "wrap_alias_absent_with_wallet"
        stops += verdict.stop
        val decision = when {
            stops.isNotEmpty() -> "STOP_UNPROVEN"
            walletCount == 0 && storeEntries.isEmpty() -> "NO_ENTRY"
            else -> "CLASSIFIED"
        }

        val manifestDir = File(ctx.cacheDir, "s25b").apply { mkdirs() }
        val manifest = File(manifestDir, "pre-$ts.manifest")
        val lines = mutableListOf(
            "PHASE=$phase",
            "DECISION=$decision",
            "TS=$ts",
            "WRAP_ALIAS=${flag(wrapPresent)}",
            "PAGE_ALIAS=${flag(pagePresent)}",
            "NATIVE_DIGEST=${digestOf(nativeEntries)}",
            "STORE_DIGEST=${storeDigestOf(storeEntries)}",
        )
        nativeEntries.forEach { lines += "NATIVE|${it.name}|${it.size}|${it.sha256}|${it.mtime}" }
        storeEntries.forEach { lines += "STORE|${it.name}|${it.size}|${it.sha256}|${it.mtime}" }
        manifest.writeText(lines.joinToString("\n") + "\n", Charsets.UTF_8)

        report(
            linkedMapOf(
                "CASE" to "B-PRE",
                "PHASE" to phase,
                "RESULT" to decision,
                "REASON" to (if (stops.isEmpty()) "none" else stops.distinct().joinToString(",")),
                "TS" to ts,
                "WRAP_ALIAS" to flag(wrapPresent),
                "PAGE_ALIAS" to flag(pagePresent),
                "NATIVE_COUNT" to nativeEntries.size.toString(),
                "NATIVE_DIGEST" to digestOf(nativeEntries),
                "NATIVE_WALLET_CONTROL" to walletCount.toString(),
                "NATIVE_PGP_FOR_ACCOUNT" to pgpForAccount.toString(),
                "NATIVE_PGP_OTHER" to pgpOther.toString(),
                "NATIVE_RESIDUE" to residue.toString(),
                "STORE_COUNT" to storeEntries.size.toString(),
                "STORE_DIGEST" to storeDigestOf(storeEntries),
                "STORE_POINTER" to verdict.pointer,
                "STORE_ACCOUNT_SETS" to verdict.accountSets.toString(),
                "STORE_C1_SETS" to verdict.c1Sets.toString(),
                "C1_MARKER_VERIFIED" to flag(verdict.c1Verified),
                "MANIFEST" to "cache/s25b/${manifest.name}",
            ),
        )
        if (decision == "STOP_UNPROVEN") abort("B-PRE stopped: ${stops.distinct().joinToString(",")}")
    }

    // ---------------------------------------------------------------------------------------------------------------------------------
    // B-MOVE: stops as Unprovable on every path until the owner rules on attribution (receipt r6). The guards below are in place and only
    // verified by reading until then. Only wallet control files would move, into native_wallet_v1.B-<UTC>; PGP and store files never move.
    // Required: forceStopConfirmed=1, bPreConfirmed=1, productEoaMatched=1 (device seat, booleans only, RUNBOOK 9; receipt r6 §4 records that the
    //           product logs carry no EOA, so this flag cannot be set from them), bSuffix=<TS of the postC1 manifest>, expectedKeyId, qaIndexEntry.
    // The docId is not an argument: it is re-discovered in this step (receipt r6, PM ruling) and kept in process memory only.
    // ---------------------------------------------------------------------------------------------------------------------------------

    @Test
    fun bMoveWalletEntry() {
        selected("B-MOVE")
        targetGate()
        confirmed("forceStopConfirmed")
        confirmed("bPreConfirmed")
        confirmed("productEoaMatched")
        val identity = identityArgs()
        val bSuffix = arg("bSuffix")?.takeIf { utcRegex.matches(it) } ?: abort("bSuffix missing or malformed (no move)")
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val nativeDir = File(ctx.filesDir, nativeDirName)
        val storeDir = File(ctx.noBackupFilesDir, storeDirName)
        val bDir = File(ctx.filesDir, "$nativeDirName.B-$bSuffix")
        if (bDir.exists()) abort("B target directory exists (no move)")
        val pre = loadManifest(ctx.cacheDir, bSuffix) ?: abort("manifest for bSuffix missing (no move)")
        if (pre.phase != "postC1" || pre.decision != "CLASSIFIED") abort("manifest is not postC1 CLASSIFIED (no move)")

        fun stop(reason: String): Nothing {
            report(linkedMapOf("CASE" to "B-MOVE", "RESULT" to "STOP_UNPROVEN", "REASON" to reason, "BSUFFIX" to bSuffix))
            abort("B-MOVE stopped: $reason")
        }
        fun digestsSame(): Boolean =
            digestOf(inventory(nativeDir)) == pre.nativeDigest && storeDigestOf(inventoryStore(storeDir)) == pre.storeDigest

        // 1. Digests must equal the postC1 baseline before anything else.
        if (!digestsSame()) stop("digest_changed_before_check")
        if (inventory(nativeDir).none { it.name in walletControlNames }) {
            report(linkedMapOf("CASE" to "B-MOVE", "RESULT" to "NOTHING_TO_MOVE", "BSUFFIX" to bSuffix))
            return
        }
        // 2. Ownership proof. Unprovable until the owner rules (receipt r6): every path stops here, before the app is launched.
        val proof = walletProof()
        if (!proof.ok) {
            report(linkedMapOf("CASE" to "B-MOVE", "RESULT" to "STOP_UNPROVEN", "REASON" to proof.reason, "BSUFFIX" to bSuffix) + proof.flags)
            abort("B-MOVE stopped: ${proof.reason}")
        }
        // 3. Anchored docId re-check, read only (launches the app). Unique is required; the digests are checked again after the launch.
        val disc = S25G1G4StepsTest().discoverUniqueDoc(identity.full)
        if (disc !is DocDiscovery.Unique) stop("doc_" + ((disc as? DocDiscovery.Stop)?.reason ?: "unknown"))
        if (!digestsSame()) stop("changed_by_launch")
        // 4. Move only the wallet control files, into a new directory. Nothing is deleted.
        val now = inventory(nativeDir)
        val names = now.map { it.name }.filter { it in walletControlNames }
        if (names.any { it.contains(".isolated.") || it.startsWith("pgp.v1.") }) stop("moved_name_not_allowed")
        if (!bDir.mkdirs()) abort("B target directory could not be created (no move)")
        var moved = 0
        for (name in names) {
            if (!File(nativeDir, name).renameTo(File(bDir, name))) abort("move failed after $moved entries; directories kept")
            moved++
        }
        // 5. Verify: the moved files are gone from native_wallet_v1 and present in bDir with the same size and digest, PGP and store are unchanged,
        //    and the rest of native_wallet_v1 equals the baseline without the moved names.
        val nativePost = inventory(nativeDir)
        val storePost = inventoryStore(storeDir)
        val bNow = inventory(bDir)
        val byNamePre = now.associateBy { it.name }
        val pgpSame = pre.nativeEntries.filter { it.name.startsWith("pgp.v1.") }.all { p ->
            nativePost.any { it.name == p.name && it.size == p.size && it.sha256 == p.sha256 }
        }
        val movedGone = names.none { n -> nativePost.any { it.name == n } }
        val movedSame = names.all { n -> bNow.any { it.name == n && it.size == byNamePre[n]!!.size && it.sha256 == byNamePre[n]!!.sha256 } }
        val restSame = digestOf(nativePost) == digestOf(now.filter { it.name !in names })
        val storeSame = storeDigestOf(storePost) == pre.storeDigest
        val ok = pgpSame && movedGone && movedSame && restSame && storeSame
        report(
            linkedMapOf(
                "CASE" to "B-MOVE",
                "RESULT" to if (ok) "MOVED_VERIFIED" else "MOVED_MISMATCH",
                "MOVED" to moved.toString(),
                "PGP_UNCHANGED" to flag(pgpSame),
                "MOVED_GONE" to flag(movedGone),
                "MOVED_SAME" to flag(movedSame),
                "NATIVE_REST_SAME" to flag(restSame),
                "STORE_UNCHANGED" to flag(storeSame),
                "DOC_UNIQUE" to "1",
                "BSUFFIX" to bSuffix,
            ) + proof.flags,
        )
        if (!ok) abort("B-MOVE verification mismatch; directories kept")
    }

    /**
     * Steps 1 and 2 of B-RESTORE, shared with [bRestoreSelfTest]. Every entry of nativeDir that is not a PGP record of the postC1 set is G4
     * residue: it includes wallet control files that G4 rewrote under the names B-MOVE had taken, and the .isolated. copies and audit rows. Its
     * name, size, digest and kind are written to [record] first, then it moves whole into g4Dir. The B entries then move back. A name still
     * present at that point would be a conflict; the move-aside above makes it impossible, and the check stays as an assertion. Returns the
     * moved G4 entries. Nothing is deleted.
     */
    private fun g4AsideThenRestore(
        nativeDir: File,
        bDir: File,
        g4Dir: File,
        record: File,
        prePgpNames: Set<String>,
        bEntries: List<Entry>,
        fail: (String) -> Nothing,
    ): List<Entry> {
        val g4 = inventory(nativeDir).filter { it.name !in prePgpNames }
        if (g4.any { it.name.startsWith("pgp.v1.") }) fail("pgp_name_outside_manifest")
        if (g4.isNotEmpty()) {
            if (!g4Dir.mkdirs()) abort("G4 directory could not be created (no restore)")
            record.writeText(
                g4.joinToString("\n") { "G4|${it.name}|${it.size}|${it.sha256}|${g4Kind(it.name)}" } + "\n",
                Charsets.UTF_8,
            )
            var moved = 0
            for (e in g4) {
                if (!File(nativeDir, e.name).renameTo(File(g4Dir, e.name))) abort("G4 move failed after $moved entries; directories kept")
                moved++
            }
        }
        for (e in bEntries) {
            if (File(nativeDir, e.name).exists()) fail("name_conflict_on_restore")
            if (!File(bDir, e.name).renameTo(File(nativeDir, e.name))) abort("restore move failed; directories kept")
        }
        return g4
    }

    // ---------------------------------------------------------------------------------------------------------------------------------
    // B-RESTORE: run in a fresh process after force-stop, after G4. Moves what G4 wrote aside (recorded first), moves the B entries back, and
    // compares with the postC1 manifest. A missing B directory is NOT a success (NO_B_DIR stops the step). Nothing is deleted.
    // Required: forceStopConfirmed=1, freshProcess=1, bSuffix=<TS of the postC1 manifest>, g4Suffix=<UTC chosen by the seat for the G4 directory>.
    // ---------------------------------------------------------------------------------------------------------------------------------

    @Test
    fun bRestoreWalletEntry() {
        selected("B-RESTORE")
        targetGate()
        confirmed("forceStopConfirmed")
        confirmed("freshProcess")
        val bSuffix = arg("bSuffix")?.takeIf { utcRegex.matches(it) } ?: abort("bSuffix missing or malformed (no restore)")
        val g4Suffix = arg("g4Suffix")?.takeIf { utcRegex.matches(it) } ?: abort("g4Suffix missing or malformed (no restore)")
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val nativeDir = File(ctx.filesDir, nativeDirName)
        val storeDir = File(ctx.noBackupFilesDir, storeDirName)
        val bDir = File(ctx.filesDir, "$nativeDirName.B-$bSuffix")
        val g4Dir = File(ctx.filesDir, "$nativeDirName.G4-$g4Suffix")
        if (!bDir.isDirectory) {
            report(linkedMapOf("CASE" to "B-RESTORE", "RESULT" to "NO_B_DIR", "BSUFFIX" to bSuffix))
            abort("B-RESTORE: NO_B_DIR is not a success")
        }
        val pre = loadManifest(ctx.cacheDir, bSuffix) ?: abort("manifest for bSuffix missing (no restore)")
        if (pre.phase != "postC1" || pre.decision != "CLASSIFIED") abort("manifest is not postC1 CLASSIFIED (no restore)")
        if (g4Dir.exists()) abort("G4 target directory exists (no restore)")

        fun mismatch(reason: String): Nothing {
            report(linkedMapOf("CASE" to "B-RESTORE", "RESULT" to "RESTORE_MISMATCH", "REASON" to reason, "BSUFFIX" to bSuffix, "G4SUFFIX" to g4Suffix))
            abort("B-RESTORE mismatch: $reason; keep every directory and report the suffixes")
        }

        val preNames = pre.nativeEntries.map { it.name }.toSet()
        val prePgp = pre.nativeEntries.filter { it.name.startsWith("pgp.v1.") }
        val bEntries = inventory(bDir)
        if (bEntries.any { it.name !in walletControlNames || it.name !in preNames }) mismatch("b_entry_outside_manifest")

        // 1 and 2. G4 residue moves aside (recorded first), then the B entries move back. The same sequence is run by bRestoreSelfTest.
        val record = File(File(ctx.cacheDir, "s25b").apply { mkdirs() }, "restore-$bSuffix-$g4Suffix.manifest")
        val g4 = g4AsideThenRestore(nativeDir, bDir, g4Dir, record, prePgp.map { it.name }.toSet(), bEntries) { reason -> mismatch(reason) }

        // 3. Verify against the postC1 manifest.
        val restored = inventory(nativeDir)
        val restoredNames = restored.map { it.name }.toSet()
        val extra = restoredNames - preNames
        val missing = preNames - restoredNames
        val nameSetSame = extra.isEmpty() && missing.isEmpty()
        val namesSizesDigests = pre.nativeEntries.all { p ->
            restored.any { it.name == p.name && it.size == p.size && it.sha256 == p.sha256 }
        }
        val pgpSame = prePgp.all { p -> restored.any { it.name == p.name && it.sha256 == p.sha256 } }
        val storeSame = storeDigestOf(inventoryStore(storeDir)) == pre.storeDigest
        val aliasSame = flag(aliasPresent(wrapAlias)) == pre.wrapAlias && flag(aliasPresent(pageAlias)) == pre.pageAlias
        val bLeft = inventory(bDir).size
        val ok = nameSetSame && namesSizesDigests && pgpSame && storeSame && aliasSame && bLeft == 0
        val g4Categories = g4.groupingBy { g4Kind(it.name) }.eachCount()
        val extraCategories = extra.groupingBy { classifyNative(it) }.eachCount()
        report(
            linkedMapOf(
                "CASE" to "B-RESTORE",
                "RESULT" to if (ok) "RESTORED_VERIFIED" else "RESTORE_MISMATCH",
                "G4_MOVED" to g4.size.toString(),
                "G4_WALLET_CONTROL" to (g4Categories["WALLET_CONTROL"] ?: 0).toString(),
                "G4_ISOLATED_COPIES" to (g4Categories["ISOLATED_COPY"] ?: 0).toString(),
                "G4_OTHER" to (g4.size - (g4Categories["WALLET_CONTROL"] ?: 0) - (g4Categories["ISOLATED_COPY"] ?: 0)).toString(),
                "G4_RECORD" to (if (record.isFile) "cache/s25b/${record.name}" else "none"),
                "NAMESET_SAME" to flag(nameSetSame),
                "EXTRA_COUNT" to extra.size.toString(),
                "MISSING_COUNT" to missing.size.toString(),
                "EXTRA_CATEGORIES" to extraCategories.entries.sortedBy { it.key }.joinToString(",") { "${it.key}:${it.value}" }.ifEmpty { "none" },
                "NAMES_SIZES_DIGESTS" to flag(namesSizesDigests),
                "PGP_UNCHANGED" to flag(pgpSame),
                "STORE_SAME" to flag(storeSame),
                "ALIAS_SAME" to flag(aliasSame),
                "B_RESTORED" to bEntries.size.toString(),
                "B_DIR_LEFT" to bLeft.toString(),
                "BSUFFIX" to bSuffix,
                "G4SUFFIX" to g4Suffix,
            ),
        )
        if (!ok) mismatch("verification")
    }

    // ---------------------------------------------------------------------------------------------------------------------------------
    // B-RESTORE-SELFTEST (receipt r6; a new instrumentation step that needs the PM's decision before the device phase). It runs the same
    // move-aside and move-back sequence as B-RESTORE on synthetic files only, under cacheDir/s25b-selftest/<UTC>. It touches no
    // native_wallet_v1, no mnemonic_sets_v1 and no product data. Positive case: G4 rewrote the same-named wallet control files, so they are moved
    // aside first and the B entries return with no name conflict. Assertion: no abort on conflict, and every file is back where it belongs.
    // ---------------------------------------------------------------------------------------------------------------------------------

    @Test
    fun bRestoreSelfTest() {
        selected("B-RESTORE-SELFTEST")
        targetGate()
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(ctx.cacheDir, "s25b-selftest/${utcNow()}").apply { mkdirs() }
        val nativeDir = File(root, "native").apply { mkdirs() }
        val bDir = File(root, "native.B").apply { mkdirs() }
        val g4Dir = File(root, "native.G4")
        val record = File(root, "restore.manifest")
        val prePgp = setOf("pgp.v1.synthetic.rec")
        // Baseline: the PGP record stays in native; the wallet control files are in the B directory, as B-MOVE leaves them.
        File(nativeDir, "pgp.v1.synthetic.rec").writeText("pgp-synthetic", Charsets.UTF_8)
        File(bDir, "wallet.v1.rec").writeText("rec-before", Charsets.UTF_8)
        File(bDir, "wallet.v1.mnem").writeText("mnem-before", Charsets.UTF_8)
        // G4 rewrites: same-named wallet control files, one isolated copy and one audit row.
        File(nativeDir, "wallet.v1.rec").writeText("rec-after-g4", Charsets.UTF_8)
        File(nativeDir, "wallet.v1.mnem").writeText("mnem-after-g4", Charsets.UTF_8)
        File(nativeDir, "wallet.v1.rec.isolated.synthetic").writeText("copy", Charsets.UTF_8)
        File(nativeDir, "audit.synthetic").writeText("audit", Charsets.UTF_8)
        val g4 = g4AsideThenRestore(nativeDir, bDir, g4Dir, record, prePgp, inventory(bDir)) { reason ->
            report(linkedMapOf("CASE" to "B-RESTORE-SELFTEST", "RESULT" to "FAIL", "REASON" to reason))
            abort("B-RESTORE self-test: $reason")
        }
        val recBack = File(nativeDir, "wallet.v1.rec").takeIf { it.isFile }?.readText(Charsets.UTF_8) == "rec-before"
        val mnemBack = File(nativeDir, "wallet.v1.mnem").takeIf { it.isFile }?.readText(Charsets.UTF_8) == "mnem-before"
        val g4Kept = File(g4Dir, "wallet.v1.rec").takeIf { it.isFile }?.readText(Charsets.UTF_8) == "rec-after-g4"
        val pgpKept = File(nativeDir, "pgp.v1.synthetic.rec").isFile
        val bEmpty = bDir.list()?.isEmpty() == true
        val auditMoved = !File(nativeDir, "audit.synthetic").exists() && File(g4Dir, "audit.synthetic").isFile
        val ok = recBack && mnemBack && g4Kept && pgpKept && bEmpty && auditMoved && g4.size == 4
        report(
            linkedMapOf(
                "CASE" to "B-RESTORE-SELFTEST",
                "RESULT" to if (ok) "PASS" else "FAIL",
                "SAME_NAME_NO_CONFLICT" to flag(recBack && mnemBack),
                "G4_MOVED" to g4.size.toString(),
                "B_DIR_LEFT" to (bDir.list()?.size ?: -1).toString(),
            ),
        )
        if (!ok) abort("B-RESTORE self-test failed")
    }
}
