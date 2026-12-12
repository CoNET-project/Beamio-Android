package com.beamio.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Production wiring of the pre-connect reject, read from the source. The default port is the chat SDK's preparer
 * (a port answering null would send nothing), and the three entry points that send a reject are the ones that
 * reach the once-per-call sender: the user's decline, the busy reply, and the decline after a process restart.
 */
class VoiceV4PreconnectPortWiringTest {
    private fun src(name: String) = File("src/main/java/com/beamio/app/$name").readText()

    @Test
    fun theProductionPortIsBoundToTheChatSdkPreparer() {
        val text = src("VoiceV4PreconnectReject.kt")
        val start = text.indexOf("internal object VoiceV4PreconnectRejects")
        assertTrue("missing the host object", start >= 0)
        val end = text.indexOf("private val io = ", start)
        assertTrue("missing the executor after the port", end > start)
        val port = text.substring(start, end)
        assertTrue(
            "the port calls the SDK preparer",
            port.contains("BeamioConetChatModule.voiceV4PreparePreconnectReject(context, offer, reason)"),
        )
        assertTrue(
            "the SDK report is copied field for field into the shell type",
            port.contains("VoiceV4PreparedReject(it.text, it.localEoa, it.callerUserPgp, it.callerRoute)"),
        )
        assertFalse("the production port never answers null", port.contains("done(null)"))
        assertTrue(text.contains("import network.conet.chat.voiceV4PreparePreconnectReject"))
    }

    @Test
    fun theUserDeclineBusyReplyAndRestartDeclineReachTheSender() {
        val main = src("MainActivity.kt")
        assertTrue(
            "the user's decline before connect",
            main.contains("if (held != null) VoiceV4PreconnectRejects.declineByUser(context, held)"),
        )
        assertTrue(
            "the busy reply",
            main.contains("c.args.optJSONObject(\"offer\")?.let { VoiceV4PreconnectRejects.rejectBusy(applicationContext, it) }"),
        )
        val signaling = src("BeamioNativeVoiceSignaling.kt")
        assertTrue(
            "the decline after a process restart",
            signaling.contains("VoiceV4PreconnectRejects.declineHeldBlocking(app, held)"),
        )
    }
}
