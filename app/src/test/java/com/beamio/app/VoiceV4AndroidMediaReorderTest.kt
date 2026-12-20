package com.beamio.app

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource

class VoiceV4AndroidMediaReorderTest {
    @get:Rule val fixtures: ExternalResource = VoiceV4RelayTestFixtures.rule()

    @Test
    fun a2_v4_outOfOrderAudioReorderedAndControlMarkedNonAudio() {
        var now = 100L
        val released = mutableListOf<Long>()
        val queue = VoiceV4AudioReorderQueue(
            onReleased = { frames -> released += frames.map { it.first } },
            clockMs = { now },
        )
        queue.accept(0L, byteArrayOf(0))
        queue.accept(2L, byteArrayOf(2))
        queue.accept(1L, byteArrayOf(1))
        assertEquals(listOf(0L, 1L, 2L), released)

        queue.markNonAudio(3L)
        queue.accept(4L, byteArrayOf(4))
        assertEquals(listOf(0L, 1L, 2L, 4L), released)

        val wideSeq = 2_147_483_648L
        val wideReleased = mutableListOf<Long>()
        val wideQueue = VoiceV4AudioReorderQueue(
            onReleased = { frames -> wideReleased += frames.map { it.first } },
            clockMs = { now },
        )
        wideQueue.accept(wideSeq, byteArrayOf(8))
        assertEquals(listOf(wideSeq), wideReleased)
    }

    @Test
    fun a2_closeThenReceiveAndControlMarkDoNotRestartReorderTimer() {
        val wire = JSONObject(checkNotNull(javaClass.classLoader?.getResource("voice-v4/vectors/wire/offer-accept.json")).readText())
        val offer = wire.getJSONObject("offer")
        val accept = wire.getJSONObject("accept")
        val now = offer.getLong("createdAt") + 2_000L
        val port = object : VoiceV4CallRuntime.Port {
            override fun choose(exclude: Set<String>): String? = VoiceV4RelayTestFixtures.hostRelays
                .firstOrNull { it.domain.uppercase() !in exclude }?.domain
            override fun isKnown(relay: String): Boolean = VoiceV4RelayTestFixtures.hostRelays
                .any { it.domain.equals(relay, ignoreCase = true) }
            override fun cancel(sid: String) = Unit
            override fun listen(sid: String, relay: String, channel: JSONObject, nextPay: (Boolean) -> JSONObject?,
                                onReady: () -> Unit, onDrop: () -> Unit, onRelayFailed: () -> Unit,
                                onBlob: (ByteArray) -> Unit): Boolean = false
            override fun send(sid: String, relay: String, literal: ByteArray): VoiceV4RelayReply = VoiceV4RelayReply.Accepted
            override fun endDelivery(sid: String, relay: String): ((ByteArray) -> Unit)? = null
            override fun active() = Unit
            override fun terminal(cause: String) = Unit
            override fun close() = Unit
        }
        val runtime = checkNotNull(VoiceV4CallRuntime.create(
            offer, accept, offer.getString("from"), now, offer.getLong("createdAt"), port,
            { BeamioNativeEthSigner.signEip191("11".repeat(32), it) }, { now },
            admission = VoiceV4RelayTestFixtures.admission(),
         readySender = VoiceV4RelayTestFixtures.inlineReadySender))
        var videoCallbacks = 0
        // Opus disabled (no native object): this test keeps its original BPCM reorder behaviour.
        val link = VoiceV4OpusLink("c".repeat(32), "d".repeat(32), "0x1111111111111111111111111111111111111111", "0x2222222222222222222222222222222222222222", { null })
        val media = VoiceV4AndroidMedia(runtime, link) { videoCallbacks++ }
        val pcm = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
            .put("BPCM".toByteArray()).putInt(16_000).putShort(1).putShort(2).array()
        media.receive(0, pcm, 1L)
        media.receive(0, pcm, 3L) // leaves seq 2 missing and arms the production timer
        val deadline = System.nanoTime() + 1_000_000_000L
        while (Thread.getAllStackTraces().keys.none { it.name == "voice-v4-rx-reorder" && it.isAlive } &&
            System.nanoTime() < deadline) Thread.sleep(5)
        assertTrue("the held gap must arm the production reorder timer", Thread.getAllStackTraces().keys
            .any { it.name == "voice-v4-rx-reorder" && it.isAlive })

        media.close()
        media.receive(0, pcm, 4L)
        media.markControlSeq(2L)
        val stoppedDeadline = System.nanoTime() + 1_000_000_000L
        while (Thread.getAllStackTraces().keys.any { it.name == "voice-v4-rx-reorder" && it.isAlive } &&
            System.nanoTime() < stoppedDeadline) Thread.sleep(5)
        assertFalse("post-close media/control must not restart the timer", Thread.getAllStackTraces().keys
            .any { it.name == "voice-v4-rx-reorder" && it.isAlive })
        assertEquals(1, videoCallbacks) // close() only; post-close receive is ignored
    }
}
