package com.beamio.app

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import network.conet.chat.BeamioSiCipherPost
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Offline cases for the callee own basis that the transport takes for its call. Synthetic store and synthetic relay
 * table only. The verified peer mailbox is seeded through the routing's own cache field, so no RPC runs.
 */
class CalleeOwnBasisTest {
    private val account = "0x" + "a1".repeat(20)
    private val peerAddr = "0x" + "b2".repeat(20)
    private val callId = "callee-call-" + System.nanoTime()
    private val otherCallId = "other-call-" + System.nanoTime()
    private val secondCallId = "second-call-" + System.nanoTime()
    private lateinit var dir: File

    private class MapPrefs(private val map: Map<String, String>) : SharedPreferences {
        override fun getAll(): MutableMap<String, *> = map.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = key?.let { map[it] } ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = defValue
        override fun getLong(key: String?, defValue: Long): Long = defValue
        override fun getFloat(key: String?, defValue: Float): Float = defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = defValue
        override fun contains(key: String?): Boolean = key != null && map.containsKey(key)
        override fun edit(): SharedPreferences.Editor = throw UnsupportedOperationException("read-only fake")
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    }

    private class FakeContext(private val prefs: SharedPreferences, private val files: File) : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
        override fun getFilesDir(): File = files
    }

    private val nodes: List<BeamioVoiceV3.Relay> get() = BeamioVoiceV3.RelayNodes.all()

    @Before fun setUp() {
        VoiceV4RelayTestFixtures.install()
        dir = Files.createTempDirectory("callee-own-basis").toFile()
        BeamioVoiceV3.RelayNodes.attach(context(mapOf("recipientEoaWeb" to account)))
        VoiceV4RelayTestFixtures.refreshNodeTable()
    }

    @After fun tearDown() {
        VoiceV4RelayTestFixtures.restoreNodeTableClock()
        VoiceV4RelayTestFixtures.clear()
        dir.deleteRecursively()
    }

    /** Every context carries the verified table in its prefs, the only node source the shell reads. */
    private fun context(prefs: Map<String, String>): Context =
        FakeContext(MapPrefs(prefs + ("siNodesJson" to VoiceV4RelayTestFixtures.siNodesJson())), dir)

    /**
     * Builds the routing for a transport. [callee] is the construction-time identity (the real code derives it from payer and
     * account). [storedIp] is the stored own address ("" = blank). [cachePeer] seeds the verified peer.
     */
    private fun routing(acct: String, call: String, storedIp: String, cachePeer: Boolean, callee: Boolean,
                        peer: String = peerAddr): Any {
        val ctx = context(mapOf("recipientEoaWeb" to acct, "mailboxIp" to storedIp))
        val cls = Class.forName("com.beamio.app.VoiceV4HttpPort\$AndroidRouting")
        val ctor = cls.getDeclaredConstructor(Context::class.java, String::class.java, String::class.java, String::class.java,
            Boolean::class.javaPrimitiveType)
        ctor.isAccessible = true
        val routing = ctor.newInstance(ctx, acct, peer, call, callee)
        if (cachePeer) {
            val field = cls.getDeclaredField("verifiedPeerMailbox").apply { isAccessible = true }
            field.set(routing, BeamioAddressPgp.Keys("0x01", "PUB", "rk", nodes[1].armor, true))
        }
        return routing
    }

    private fun candidates(routing: Any): List<BeamioVoiceV3.Relay> {
        val m = routing.javaClass.getDeclaredMethod("candidates").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        return m.invoke(routing) as List<BeamioVoiceV3.Relay>
    }

    /** Records a same-call basis as forOffer does after selection: own route = node 0, so own IP = node 0's IP. */
    private fun recordCalleeBasis(acct: String, call: String, ownRoute: String = nodes[0].armor): Set<String> {
        val ownIps = VoiceV4CalleeRelays.ownBasisIps(nodes, ownRoute, "")
        VoiceV4CalleeRelays.CallOwnBasis.recordBasis(call, acct, ownIps)
        return ownIps
    }

    /** Positive: same-call basis recorded, blank stored address. Candidates are non-empty and exclude both mailboxes. */
    @Test fun positiveBasisGivesCandidatesExcludingBothMailboxes() {
        val ownIps = recordCalleeBasis(account, callId)
        val peerIps = BeamioVoiceV3.RelayNodes.ipsOf(nodes[1].armor)
        val out = candidates(routing(account, callId, "", cachePeer = true, callee = true))
        assertTrue(out.isNotEmpty())
        assertTrue(out.none { it.ip in ownIps || it.ip in peerIps })
    }

    /** Negative: a callee transport with no same-call basis recorded. Refuse (empty). */
    @Test fun negativeNoSameCallBasisRefuses() {
        assertTrue(candidates(routing(account, callId, "", cachePeer = true, callee = true)).isEmpty())
    }

    /** Negative: peer lookup has no result (malformed peer address, so searchKey returns before any RPC). Refuse. */
    @Test fun negativePeerLookupFailureRefuses() {
        recordCalleeBasis(account, callId)
        assertTrue(candidates(routing(account, callId, "", cachePeer = false, callee = true, peer = "not-an-address")).isEmpty())
    }

    /** Negative: account switch. The basis belongs to another account, so the call refuses. */
    @Test fun negativeAccountSwitchRefuses() {
        val other = "0x" + "c3".repeat(20)
        recordCalleeBasis(account, callId)
        assertNull(VoiceV4CalleeRelays.CallOwnBasis.basisFor(callId, other))
        assertTrue(candidates(routing(other, callId, "", cachePeer = true, callee = true)).isEmpty())
    }

    /** Negative: call mismatch. The basis was recorded for another call, so this callId has no basis and refuses. */
    @Test fun negativeCallMismatchRefuses() {
        recordCalleeBasis(account, otherCallId)
        assertTrue(candidates(routing(account, callId, "", cachePeer = true, callee = true)).isEmpty())
    }

    /** Negative: empty local basis. No route armor that matches any node gives an empty set, refused at selection. */
    @Test fun negativeEmptyLocalBasisRefusesAtSelection() {
        assertTrue(VoiceV4CalleeRelays.ownBasisIps(nodes, "UNKNOWN-ARMOR", "").isEmpty())
    }

    /** Regression: caller transport with a valid stored address keeps the stored-address exclusion as before. */
    @Test fun regressionCallerWithStoredAddressUnchanged() {
        val stored = nodes[0].ip
        val out = candidates(routing(account, "caller-call", stored, cachePeer = true, callee = false))
        assertTrue(out.isNotEmpty())
        assertTrue(out.none { it.ip == stored })
        assertNotNull(out)
    }

    /** Regression: caller transport with blank stored address keeps the old refusal. */
    @Test fun regressionCallerBlankStoredStillRefuses() {
        assertEquals(0, candidates(routing(account, "caller-call", "", cachePeer = true, callee = false)).size)
    }

    /** Clear: the entry is removed, so the basis is gone for the account that recorded it. */
    @Test fun clearRemovesEntry() {
        recordCalleeBasis(account, callId)
        VoiceV4CalleeRelays.CallOwnBasis.clear(callId)
        assertNull(VoiceV4CalleeRelays.CallOwnBasis.basisFor(callId, account))
    }

    /** Clear, key case: a callee transport constructed before the clear refuses after it and never falls back to the stored address. */
    @Test fun constructedBeforeClearRefusesWithoutFallback() {
        recordCalleeBasis(account, callId)
        val stored = nodes[2].ip
        val early = routing(account, callId, stored, cachePeer = true, callee = true)
        assertTrue(candidates(early).isNotEmpty())
        VoiceV4CalleeRelays.CallOwnBasis.clear(callId)
        assertTrue(candidates(early).isEmpty())
    }

    /** Clear, race: a callee transport constructed after the clear still refuses and does not take the caller path. */
    @Test fun constructedAfterClearRefusesWithoutFallback() {
        recordCalleeBasis(account, callId)
        VoiceV4CalleeRelays.CallOwnBasis.clear(callId)
        assertTrue(candidates(routing(account, callId, nodes[2].ip, cachePeer = true, callee = true)).isEmpty())
    }

    /** Clear: clearing one call does not affect the basis of another callee call. */
    @Test fun clearingOneCallLeavesAnotherCallBasis() {
        recordCalleeBasis(account, callId)
        recordCalleeBasis(account, secondCallId)
        VoiceV4CalleeRelays.CallOwnBasis.clear(callId)
        assertNull(VoiceV4CalleeRelays.CallOwnBasis.basisFor(callId, account))
        assertNotNull(VoiceV4CalleeRelays.CallOwnBasis.basisFor(secondCallId, account))
        assertTrue(candidates(routing(account, secondCallId, "", cachePeer = true, callee = true)).isNotEmpty())
    }

    /** Clear: the caller path is unaffected by clearing a callee call of the same account. */
    @Test fun callerPathUnaffectedByClearingCallee() {
        val stored = nodes[0].ip
        recordCalleeBasis(account, callId)
        VoiceV4CalleeRelays.CallOwnBasis.clear(callId)
        val out = candidates(routing(account, "caller-call", stored, cachePeer = true, callee = false))
        assertTrue(out.isNotEmpty())
        assertTrue(out.none { it.ip == stored })
    }

    /** Clear: repeated clears are harmless and keep the refusal. */
    @Test fun repeatedClearIsHarmless() {
        recordCalleeBasis(account, callId)
        VoiceV4CalleeRelays.CallOwnBasis.clear(callId)
        VoiceV4CalleeRelays.CallOwnBasis.clear(callId)
        VoiceV4CalleeRelays.CallOwnBasis.clear("never-recorded")
        assertNull(VoiceV4CalleeRelays.CallOwnBasis.basisFor(callId, account))
        assertTrue(candidates(routing(account, callId, "", cachePeer = true, callee = true)).isEmpty())
    }

    /** Identity: the callee is the payer equal to the local account, ignoring case and blanks; a peer payer is a caller. */
    @Test fun calleeIdentityFromPayerAndAccount() {
        assertTrue(VoiceV4CalleeRelays.isCalleeTransport(account, account))
        assertTrue(VoiceV4CalleeRelays.isCalleeTransport(" " + account.uppercase() + " ", account))
        assertFalse(VoiceV4CalleeRelays.isCalleeTransport(peerAddr, account))
        assertFalse(VoiceV4CalleeRelays.isCalleeTransport("", ""))
        assertFalse(VoiceV4CalleeRelays.isCalleeTransport("", account))
    }

    /** Pure helper, four combinations: callee uses only the same-call basis; caller uses only its group-route basis. */
    @Test fun ownBasisFourCombinations() {
        val basis = setOf("203.0.113.9")
        val callerSet = setOf(nodes[0].ip)
        assertEquals(basis, VoiceV4CalleeRelays.ownBasis(true, basis, callerSet))
        assertNull(VoiceV4CalleeRelays.ownBasis(true, null, callerSet))
        assertNull(VoiceV4CalleeRelays.ownBasis(true, emptySet(), callerSet))
        assertEquals(callerSet, VoiceV4CalleeRelays.ownBasis(false, basis, callerSet))
        assertNull(VoiceV4CalleeRelays.ownBasis(false, basis, null))
        assertNull(VoiceV4CalleeRelays.ownBasis(false, basis, emptySet()))
    }
}
