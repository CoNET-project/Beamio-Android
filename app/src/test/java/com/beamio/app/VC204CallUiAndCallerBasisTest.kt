package com.beamio.app

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * VC204: the incoming pair match of [InCallScreenModel.markConnected] (call id and session id) and the caller's own basis
 * taken from the account's group route in the voice transport. Synthetic store and synthetic relay table only; no RPC.
 */
class VC204CallUiAndCallerBasisTest {
    private val account = "0x" + "a1".repeat(20)
    private val other = "0x" + "c3".repeat(20)
    private val peerAddr = "0x" + "b2".repeat(20)
    private val addr = "0x" + "c3".repeat(20)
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
        dir = Files.createTempDirectory("vc204-call").toFile()
        // The context carries the verified table: the node table is read from its prefs, never from a stale empty one.
        BeamioVoiceV3.RelayNodes.attach(
            FakeContext(MapPrefs(mapOf("recipientEoaWeb" to account, "siNodesJson" to VoiceV4RelayTestFixtures.siNodesJson())), dir),
        )
        VoiceV4RelayTestFixtures.refreshNodeTable()
    }

    @After fun tearDown() {
        VoiceV4RelayTestFixtures.restoreNodeTableClock()
        InCallScreenModel.end()
        VoiceV4RelayTestFixtures.clear()
        dir.deleteRecursively()
    }

    /** The stored prefs: active account, stored own address ("" = blank), and the account's group route (null = none). */
    private fun prefs(acct: String, storedIp: String, route: String?): MutableMap<String, String> {
        val map = mutableMapOf(
            "recipientEoaWeb" to acct,
            "mailboxIp" to storedIp,
            "siNodesJson" to VoiceV4RelayTestFixtures.siNodesJson(),
        )
        if (route != null) map["mailboxRoutePublicArmor"] = route
        return map
    }

    /** Builds a voice transport: [prefs] is the stored state, [transport] the account the transport was built for. */
    private fun routing(prefs: Map<String, String>, transport: String, call: String, callee: Boolean): Any {
        // The same map object, not a copy: a test that edits its map after building the transport sees the edit.
        // Every caller's map carries siNodesJson (see prefs()).
        val ctx = FakeContext(MapPrefs(prefs), dir)
        val cls = Class.forName("com.beamio.app.VoiceV4HttpPort\$AndroidRouting")
        val ctor = cls.getDeclaredConstructor(Context::class.java, String::class.java, String::class.java, String::class.java,
            Boolean::class.javaPrimitiveType)
        ctor.isAccessible = true
        val routing = ctor.newInstance(ctx, transport, peerAddr, call, callee)
        val field = cls.getDeclaredField("verifiedPeerMailbox").apply { isAccessible = true }
        field.set(routing, BeamioAddressPgp.Keys("0x01", "PUB", "rk", nodes[1].armor, true))
        return routing
    }

    private fun candidates(routing: Any): List<BeamioVoiceV3.Relay> {
        val m = routing.javaClass.getDeclaredMethod("candidates").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        return m.invoke(routing) as List<BeamioVoiceV3.Relay>
    }

    /**
     * Calls markConnected the way the promote does: the real call id and the session id. A build with only one parameter
     * takes the call id alone.
     */
    private fun markConnectedAsPromote(callId: String, sessionId: String? = null): Boolean {
        val m = InCallScreenModel::class.java.declaredMethods.single { it.name == "markConnected" }
        val out = if (m.parameterCount == 2) m.invoke(InCallScreenModel, callId, sessionId.orEmpty())
        else m.invoke(InCallScreenModel, callId)
        return out as Boolean
    }

    // UI-1: the incoming screen is registered under the session id; promote passes the real call id and the session id.
    @Test fun ui1PromoteShapeTurnsConnected() {
        InCallScreenModel.end()
        val session = "vc204-sess-a"
        assertTrue(InCallScreenModel.beginIncomingConnecting(session, session, addr))
        assertTrue(markConnectedAsPromote("vc204-call-a", session))
        assertTrue(InCallScreenModel.isConnected())
        assertFalse(InCallScreenModel.isIncomingConnecting())
        assertTrue(InCallScreenModel.snapshot().answeredAtMs > 0L)
    }

    // UI-2 negative: neither id matches, so the screen stays connecting.
    @Test fun ui2NegativeBothIdsMismatchStaysConnecting() {
        InCallScreenModel.end()
        InCallScreenModel.beginIncomingConnecting("vc204-sess-b", "vc204-sess-b", addr)
        assertFalse(markConnectedAsPromote("vc204-call-other", "vc204-sess-other"))
        assertFalse(InCallScreenModel.isConnected())
        assertTrue(InCallScreenModel.isIncomingConnecting())
    }

    // UI-3 negative: a blank session id with a different call id is refused, as before.
    @Test fun ui3NegativeBlankSessionWithOtherCallStaysConnecting() {
        InCallScreenModel.end()
        InCallScreenModel.beginIncomingConnecting("vc204-sess-c", "vc204-sess-c", addr)
        assertFalse(markConnectedAsPromote("vc204-call-other", ""))
        assertFalse(InCallScreenModel.isConnected())
    }

    // UI-4: the dialer path, call id only and the same id, still connects.
    @Test fun ui4CallIdOnlySameIdStillConnects() {
        InCallScreenModel.end()
        InCallScreenModel.beginOutgoing("vc204-call-d", "", addr)
        assertTrue(markConnectedAsPromote("vc204-call-d"))
        assertTrue(InCallScreenModel.isConnected())
    }

    // UI-5: the promote in MainActivity passes both ids.
    @Test fun ui5MainActivityPassesSessionId() {
        val src = File("src/main/java/com/beamio/app/MainActivity.kt").readText()
        assertTrue(src.contains("InCallScreenModel.markConnected(call.callId, call.sessionId)"))
    }

    // RT-1: caller, blank stored address, the account's group route present: candidates exist and exclude the route's node
    // and the peer mailbox.
    @Test fun rt1CallerWithoutStoredAddressUsesGroupRoute() {
        val out = candidates(routing(prefs(account, "", nodes[0].armor), account, "vc204-call-rt1", callee = false))
        val peerIps = BeamioVoiceV3.RelayNodes.ipsOf(nodes[1].armor)
        assertTrue(out.isNotEmpty())
        assertTrue(out.none { it.ip == nodes[0].ip || it.ip in peerIps })
    }

    // RT-2 negative: caller, blank stored address, no group route: refuses.
    @Test fun rt2NegativeNoStoredAddressNoGroupRouteRefuses() {
        assertTrue(candidates(routing(prefs(account, "", null), account, "vc204-call-rt2", callee = false)).isEmpty())
    }

    // RT-3 negative: the stored active account differs from the transport account: refuses.
    @Test fun rt3NegativeStoredAccountDiffersRefuses() {
        assertTrue(candidates(routing(prefs(other, nodes[2].ip, nodes[0].armor), account, "vc204-call-rt3", callee = false))
            .isEmpty())
    }

    // RT-4: caller with a valid stored address and a group route: both own addresses are excluded.
    @Test fun rt4StoredAddressAndGroupRouteBothExcluded() {
        val stored = nodes[2].ip
        val out = candidates(routing(prefs(account, stored, nodes[0].armor), account, "vc204-call-rt4", callee = false))
        assertTrue(out.isNotEmpty())
        assertTrue(out.none { it.ip == nodes[0].ip || it.ip == stored })
    }

    // RT-5: the basis was read once; after the stored account changes, the cached route cannot bypass the account check.
    @Test fun rt5CachedRouteDoesNotBypassAccountCheck() {
        val map = prefs(account, nodes[2].ip, nodes[0].armor)
        val transport = routing(map, account, "vc204-call-rt5", callee = false)
        assertTrue(candidates(transport).isNotEmpty())
        map["recipientEoaWeb"] = other
        assertTrue(candidates(transport).isEmpty())
    }

    // LOG-1: the four fixed enumeration literals sit once each on a Log.i( line, with no string template.
    @Test fun log1VoiceV4HttpPortHasFourEnumLiterals() {
        val src = File("src/main/java/com/beamio/app/VoiceV4HttpPort.kt").readText()
        val lines = src.lines().filter { it.contains("voiceV4 enum relayPick") }
        assertEquals(4, lines.size)
        listOf("account_unavailable", "own_basis_missing", "peer_mailbox_missing", "no_candidate").forEach { cause ->
            val hit = lines.filter { it.contains("\"voiceV4 enum relayPick cause=$cause\"") }
            assertEquals(1, hit.size)
            assertTrue(hit[0].contains("Log.i("))
            assertFalse(hit[0].contains("\$"))
        }
    }
}
