package com.beamio.app.s25preread

import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import network.conet.chat.nativekey.NativeWallet
import network.conet.chat.nativekey.NativeWalletVault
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
 * S25 B steps (plan PLAN r3 §八.14): wallet-entry scoped quarantine for the stage-A-then-G4 check.
 *
 *  - B-PRE (read only, no move): inventory of native_wallet_v1 and mnemonic_sets_v1 (names, sizes, sha256 of bytes, mtime), vault state
 *    category, wrap alias presence. Writes a manifest (names, sizes, digests, no content) to the test's private cacheDir. Decision:
 *      NO_ENTRY          no wallet control file and no store entry; records the starting point only, creates nothing.
 *      STOP_UNPROVEN     anything that cannot be classified, any residue (isolated, sealed, discard, retained, audit), or any wallet entry.
 *  - B-MOVE: moves the wallet control files of this round's account (only when walletProof() proves them, see below) into a new sibling
 *    directory native_wallet_v1.B-<UTC>. PGP files stay in place. Refuses when the target directory exists.
 *  - B-RESTORE: moves the wallet control files written since (G4) into native_wallet_v1.G4-<UTC>, moves the B entries back, and compares
 *    names, sizes and sha256 with the pre manifest, the PGP digests, the vault state category and the alias presence. Nothing is deleted.
 *
 * Gates on every step, all required: instrumentation argument s25Step names the step, and the target package is com.beamio.app.t168.acc.
 * B-MOVE and B-RESTORE also need forceStopConfirmed=1 (the device seat ran am force-stop on .acc first).
 * Output: fixed category keys through sendStatus only. No mnemonic, EOA, keyID, docId, title, content or key material is emitted.
 * No Log call. No run-as, no pm clear, no product hook.
 *
 * walletProof(): the wallet control files are the vault's own account record. Their account can only be read through the vault's
 * Ready state, which opens the phrase record (a decryption inside the SDK). No non-decrypting vault API exists at 93ffbfe8, and the
 * plaintext eoa field of wallet.v1.mnem is read only by a private SDK function. So the proof returns Unprovable and B-MOVE stops.
 * This is the open decision recorded in the receipt; the move and restore code is written but not reachable until a proof source is approved.
 */
@RunWith(AndroidJUnit4::class)
class S25BEntryTest {

    private val targetPackage = "com.beamio.app.t168.acc"
    private val utcRegex = Regex("^[0-9]{8}T[0-9]{6}Z$")
    private val fullAddressRegex = Regex("^0x[0-9a-fA-F]{40}$")
    private val qaIndexEntryRegex = Regex("^qa[A-Za-z0-9]{4,60}$")
    private val walletControlNames = setOf("wallet.v1.rec", "wallet.v1.ok", "wallet.v1.mnem", "wallet.v1.intent", "wallet.v1.commit")
    private val wrapAlias = "beamio.wallet.wrap.v1"
    private val pageAlias = "beamio.page.record.v1"
    private val nativeDirName = "native_wallet_v1"
    private val storeDirName = "mnemonic_sets_v1"

    private data class Entry(val name: String, val size: Long, val sha256: String, val mtime: Long)

    private sealed class WalletProof {
        class Proven(val names: List<String>) : WalletProof()
        class Unprovable(val reason: String) : WalletProof()
    }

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

    /** Children of a directory: name, size, sha256 of the bytes (DIR for a subdirectory), mtime. Empty when the directory is missing. */
    private fun inventory(dir: File): List<Entry> {
        if (!dir.isDirectory) return emptyList()
        val children = dir.listFiles() ?: return emptyList()
        return children.sortedBy { it.name }.map { child ->
            if (child.isDirectory) Entry(child.name, 0L, "DIR", child.lastModified())
            else Entry(child.name, child.length(), sha256(child), child.lastModified())
        }
    }

    private fun digestOf(entries: List<Entry>): String {
        val md = MessageDigest.getInstance("SHA-256")
        entries.sortedBy { it.name }.forEach { md.update("${it.name}|${it.size}|${it.sha256}\n".toByteArray(Charsets.UTF_8)) }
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

    /** Vault state as a category only: NoKey, Ready or Locked. Ready is reached through the SDK's own read (see the header). */
    private fun vaultStateCategory(ctx: android.content.Context): String =
        when (NativeWallet.vault(ctx).state()) {
            is NativeWalletVault.State.NoKey -> "NoKey"
            is NativeWalletVault.State.Ready -> "Ready"
            is NativeWalletVault.State.Locked -> "Locked"
        }

    private fun aliasPresent(alias: String): Boolean {
        val ks = KeyStore.getInstance("AndroidKeyStore")
        ks.load(null)
        return ks.containsAlias(alias)
    }

    /**
     * The attribution proof for the wallet control files of this round's account. Its only possible source at 93ffbfe8 is a read that
     * opens the phrase record, which is not allowed here. Returns Unprovable until a non-decrypting source is approved by the PM.
     * The full identity (expectedKeyId, expectedDocId, qaIndexEntry) is needed for that source and is checked by the callers.
     */
    private fun walletProof(): WalletProof =
        WalletProof.Unprovable("no_approved_non_decrypt_account_source")

    // ---------------------------------------------------------------------------------------------------------------------------------
    // B-PRE: read only. Inventory, state category, alias presence, manifest to cacheDir, decision (NO_ENTRY or STOP_UNPROVEN).
    // Required: expectedKeyId (full 0x address), expectedDocId, qaIndexEntry (same format rules as M1).
    // ---------------------------------------------------------------------------------------------------------------------------------

    @Test
    fun bPreInventory() {
        selected("B-PRE")
        targetGate()
        val identity = identityArgs()
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val ts = utcNow()
        val nativeDir = File(ctx.filesDir, nativeDirName)
        val storeDir = File(ctx.noBackupFilesDir, storeDirName)
        val nativeEntries = inventory(nativeDir)
        val storeEntries = inventory(storeDir)
        val state = vaultStateCategory(ctx)
        val wrapPresent = aliasPresent(wrapAlias)
        val pagePresent = aliasPresent(pageAlias)

        val categories = nativeEntries.groupingBy { classifyNative(it.name) }.eachCount()
        val pgpForAccount = nativeEntries.count { it.name.startsWith("pgp.v1.") && it.name.contains(identity.bare) }
        val pgpOther = categories["PGP_RECORD"]?.minus(pgpForAccount) ?: 0
        val walletPresent = nativeEntries.any { it.name in walletControlNames }
        val storePresent = storeEntries.isNotEmpty()
        val stopResidue = nativeEntries.any { isStopClass(classifyNative(it.name)) }

        val manifestDir = File(ctx.cacheDir, "s25b").apply { mkdirs() }
        val manifest = File(manifestDir, "pre-$ts.manifest")
        val lines = mutableListOf("STATE=$state", "WRAP_ALIAS=${flag(wrapPresent)}", "PAGE_ALIAS=${flag(pagePresent)}")
        nativeEntries.forEach { lines += "NATIVE|${it.name}|${it.size}|${it.sha256}|${it.mtime}" }
        storeEntries.forEach { lines += "STORE|${it.name}|${it.size}|${it.sha256}|${it.mtime}" }
        manifest.writeText(lines.joinToString("\n") + "\n", Charsets.UTF_8)

        val decision = when {
            stopResidue -> "STOP_UNPROVEN"
            walletPresent || storePresent -> "STOP_UNPROVEN"
            else -> "NO_ENTRY"
        }
        val reason = when {
            stopResidue -> "unclassified_or_residue_present"
            walletPresent || storePresent -> "wallet_entry_present_proof_unavailable"
            else -> "none"
        }
        report(
            linkedMapOf(
                "CASE" to "B-PRE",
                "RESULT" to decision,
                "REASON" to reason,
                "TS" to ts,
                "VAULT_STATE" to state,
                "WRAP_ALIAS" to flag(wrapPresent),
                "PAGE_ALIAS" to flag(pagePresent),
                "NATIVE_COUNT" to nativeEntries.size.toString(),
                "NATIVE_DIGEST" to digestOf(nativeEntries),
                "NATIVE_WALLET_CONTROL" to nativeEntries.count { it.name in walletControlNames }.toString(),
                "NATIVE_PGP_FOR_ACCOUNT" to pgpForAccount.toString(),
                "NATIVE_PGP_OTHER" to pgpOther.toString(),
                "NATIVE_RESIDUE" to nativeEntries.count { isStopClass(classifyNative(it.name)) }.toString(),
                "STORE_COUNT" to storeEntries.size.toString(),
                "MANIFEST" to "cache/s25b/${manifest.name}",
            ),
        )
    }

    // ---------------------------------------------------------------------------------------------------------------------------------
    // B-MOVE: refuses unless the proof holds. Moves only wallet control files into native_wallet_v1.B-<UTC>. PGP never moves.
    // Required: forceStopConfirmed=1, bPreConfirmed=1, bSuffix=<UTC of the B-PRE manifest>, expectedKeyId, expectedDocId, qaIndexEntry.
    // ---------------------------------------------------------------------------------------------------------------------------------

    @Test
    fun bMoveWalletEntry() {
        selected("B-MOVE")
        targetGate()
        confirmed("forceStopConfirmed")
        confirmed("bPreConfirmed")
        val identity = identityArgs()
        val bSuffix = arg("bSuffix")?.takeIf { utcRegex.matches(it) } ?: abort("bSuffix missing or malformed (no move)")
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val nativeDir = File(ctx.filesDir, nativeDirName)
        val bDir = File(ctx.filesDir, "$nativeDirName.B-$bSuffix")
        if (bDir.exists()) abort("B target directory exists (no move)")
        val pre = File(File(ctx.cacheDir, "s25b"), "pre-$bSuffix.manifest")
        if (!pre.isFile) abort("pre manifest missing (no move)")
        val before = inventory(nativeDir)
        if (before.none { it.name in walletControlNames }) {
            report(linkedMapOf("CASE" to "B-MOVE", "RESULT" to "NOTHING_TO_MOVE", "BSUFFIX" to bSuffix))
            return
        }
        val proof = walletProof()
        if (proof is WalletProof.Unprovable) {
            report(
                linkedMapOf(
                    "CASE" to "B-MOVE",
                    "RESULT" to "STOP_UNPROVEN",
                    "REASON" to proof.reason,
                    "NATIVE_WALLET_CONTROL" to before.count { it.name in walletControlNames }.toString(),
                    "KEY_ID_LEN" to identity.full.length.toString(),
                ),
            )
            abort("B-MOVE stopped: ${proof.reason}")
        }
        val names = (proof as WalletProof.Proven).names
        val byName = before.associateBy { it.name }
        if (names.any { it !in walletControlNames || byName[it] == null }) abort("proof names outside wallet control files (no move)")
        // Moved names keep their own names, and none may contain .isolated. (the SDK writes audit rows for such names at start).
        // pgp.v1.* files never move.
        if (names.any { it.contains(".isolated.") || it.startsWith("pgp.v1.") }) abort("moved name is .isolated. or a pgp file (no move)")
        if (!bDir.mkdirs()) abort("B target directory could not be created (no move)")
        var moved = 0
        for (name in names) {
            if (!File(nativeDir, name).renameTo(File(bDir, name))) abort("move failed after $moved entries; directories kept")
            moved++
        }
        val after = inventory(nativeDir)
        val afterByName = after.associateBy { it.name }
        val pgpSame = before.filter { it.name.startsWith("pgp.v1.") }.all { p -> afterByName[p.name]?.sha256 == p.sha256 }
        val movedGone = names.none { afterByName.containsKey(it) }
        val movedSame = names.all { n -> inventory(bDir).any { it.name == n && it.sha256 == byName[n]!!.sha256 && it.size == byName[n]!!.size } }
        report(
            linkedMapOf(
                "CASE" to "B-MOVE",
                "RESULT" to if (pgpSame && movedGone && movedSame) "MOVED_VERIFIED" else "MOVED_MISMATCH",
                "MOVED" to moved.toString(),
                "PGP_UNCHANGED" to flag(pgpSame),
                "MOVED_GONE" to flag(movedGone),
                "MOVED_SAME" to flag(movedSame),
                "BSUFFIX" to bSuffix,
            ),
        )
        if (!(pgpSame && movedGone && movedSame)) abort("B-MOVE verification mismatch; directories kept")
    }

    // ---------------------------------------------------------------------------------------------------------------------------------
    // B-RESTORE: run in a fresh process after force-stop. Moves G4 wallet files aside, moves the B entries back, compares everything with the
    // pre manifest. Nothing is deleted; any mismatch stops and keeps every directory.
    // Required: forceStopConfirmed=1, bSuffix=<UTC of the B-PRE manifest>, g4Suffix=<UTC chosen by the seat for the G4 directory>.
    // ---------------------------------------------------------------------------------------------------------------------------------

    @Test
    fun bRestoreWalletEntry() {
        selected("B-RESTORE")
        targetGate()
        confirmed("forceStopConfirmed")
        val bSuffix = arg("bSuffix")?.takeIf { utcRegex.matches(it) } ?: abort("bSuffix missing or malformed (no restore)")
        val g4Suffix = arg("g4Suffix")?.takeIf { utcRegex.matches(it) } ?: abort("g4Suffix missing or malformed (no restore)")
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val nativeDir = File(ctx.filesDir, nativeDirName)
        val bDir = File(ctx.filesDir, "$nativeDirName.B-$bSuffix")
        val g4Dir = File(ctx.filesDir, "$nativeDirName.G4-$g4Suffix")
        if (!bDir.isDirectory) {
            report(linkedMapOf("CASE" to "B-RESTORE", "RESULT" to "NO_B_DIR", "BSUFFIX" to bSuffix))
            return
        }
        val pre = File(File(ctx.cacheDir, "s25b"), "pre-$bSuffix.manifest")
        if (!pre.isFile) abort("pre manifest missing (no restore)")
        val preLines = pre.readLines(Charsets.UTF_8)
        val preState = preLines.first { it.startsWith("STATE=") }.removePrefix("STATE=")
        val preWrap = preLines.first { it.startsWith("WRAP_ALIAS=") }.removePrefix("WRAP_ALIAS=")
        val prePage = preLines.first { it.startsWith("PAGE_ALIAS=") }.removePrefix("PAGE_ALIAS=")
        val preNative = preLines.filter { it.startsWith("NATIVE|") }.map { it.split("|") }
            .map { Entry(it[1], it[2].toLong(), it[3], it[4].toLong()) }
        val preByName = preNative.associateBy { it.name }
        val bEntries = inventory(bDir)
        if (bEntries.any { it.name !in preByName }) abort("B directory holds a name not in the pre manifest (no restore)")
        if (g4Dir.exists()) abort("G4 target directory exists (no restore)")

        // 1. Everything in native_wallet_v1 that the pre manifest does not name was written by G4: wallet control files, .isolated. copies
        //    of residue (the storage seat r2: G4 copies the REC residue to .isolated. files), audit rows. All of it moves aside whole, and its
        //    names, sizes and digests go into the record before any move. Nothing is deleted or merged.
        val g4Current = inventory(nativeDir).filter { it.name !in preByName.keys }
        var g4Moved = 0
        val g4Record = File(File(ctx.cacheDir, "s25b").apply { mkdirs() }, "restore-$bSuffix-$g4Suffix.manifest")
        if (g4Current.isNotEmpty()) {
            if (!g4Dir.mkdirs()) abort("G4 directory could not be created (no restore)")
            g4Record.writeText(
                g4Current.joinToString("\n") { e ->
                    val kind = if (e.name.contains(".isolated.")) "ISOLATED_COPY" else classifyNative(e.name)
                    "G4|${e.name}|${e.size}|${e.sha256}|$kind"
                } + "\n",
                Charsets.UTF_8,
            )
            for (e in g4Current) {
                if (!File(nativeDir, e.name).renameTo(File(g4Dir, e.name))) abort("G4 move failed after $g4Moved entries; directories kept")
                g4Moved++
            }
        }
        // 2. B entries move back. A name that already exists in native_wallet_v1 stops the step.
        for (e in bEntries) {
            if (File(nativeDir, e.name).exists()) abort("name conflict on restore; directories kept")
            if (!File(bDir, e.name).renameTo(File(nativeDir, e.name))) abort("restore move failed; directories kept")
        }
        // 3. Verify against the pre manifest.
        val restored = inventory(nativeDir).associateBy { it.name }
        val namesSizesDigests = preNative.filter { it.name in walletControlNames || it.name in bEntries.map { b -> b.name } }
            .all { p -> restored[p.name]?.let { it.size == p.size && it.sha256 == p.sha256 } == true }
        val pgpSame = preNative.filter { it.name.startsWith("pgp.v1.") }.all { p -> restored[p.name]?.sha256 == p.sha256 }
        val postState = vaultStateCategory(ctx)
        val postWrap = flag(aliasPresent(wrapAlias))
        val postPage = flag(aliasPresent(pageAlias))
        val stateSame = postState == preState
        val aliasSame = postWrap == preWrap && postPage == prePage
        // The name set after restore equals the pre set: nothing from G4 is left in native_wallet_v1, and nothing from the pre set is missing.
        val nameSetSame = restored.keys == preByName.keys
        val ok = namesSizesDigests && pgpSame && stateSame && aliasSame && nameSetSame
        report(
            linkedMapOf(
                "CASE" to "B-RESTORE",
                "RESULT" to if (ok) "RESTORED_VERIFIED" else "RESTORE_MISMATCH",
                "G4_MOVED" to g4Moved.toString(),
                "G4_ISOLATED_COPIES" to g4Current.count { it.name.contains(".isolated.") }.toString(),
                "G4_RECORD" to (if (g4Record.isFile) "cache/s25b/${g4Record.name}" else "none"),
                "NAMESET_SAME" to flag(nameSetSame),
                "B_RESTORED" to bEntries.size.toString(),
                "NAMES_SIZES_DIGESTS" to flag(namesSizesDigests),
                "PGP_UNCHANGED" to flag(pgpSame),
                "STATE_PRE" to preState,
                "STATE_POST" to postState,
                "STATE_SAME" to flag(stateSame),
                "ALIAS_SAME" to flag(aliasSame),
                "B_DIR_LEFT" to inventory(bDir).size.toString(),
                "BSUFFIX" to bSuffix,
                "G4SUFFIX" to g4Suffix,
            ),
        )
        if (!ok) abort("B-RESTORE mismatch: keep every directory and report the suffixes")
    }

    private data class Identity(val full: String, val bare: String)

    /** Full identity arguments, checked for format before any step runs. Bare = the 40 hex digits without 0x, lower case. */
    private fun identityArgs(): Identity {
        val full = arg("expectedKeyId")?.takeIf { fullAddressRegex.matches(it) }
            ?: abort("expectedKeyId missing or not a full 0x address (no step)")
        arg("expectedDocId")?.takeIf { it.isNotBlank() && it.length <= 200 } ?: abort("expectedDocId missing (no step)")
        arg("qaIndexEntry")?.takeIf { qaIndexEntryRegex.matches(it) } ?: abort("qaIndexEntry missing or malformed (no step)")
        return Identity(full = full.lowercase(), bare = full.lowercase().removePrefix("0x"))
    }
}
