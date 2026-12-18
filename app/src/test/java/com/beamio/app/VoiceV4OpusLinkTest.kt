package com.beamio.app

import network.conet.chat.media.MediaCaps
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Fake SDK audio object: records what the shell hands it. No native library needed. */
private class FakeAudio(var failOffer: Boolean = false, var failPull: Boolean = false) : VoiceV4AudioObject {
    var offers = 0
    val ticks = ArrayList<Long>()
    var lastOfferSize = -1
    var lastOfferRate = -1
    var closes = 0
    var received = 0
    var pulls = 0
    val indices = ArrayList<Long>()
    private val queued = ArrayList<ByteArray>()

    override fun offerPcm(pcm: ShortArray, rate: Int, tickMs: Long): Boolean {
        if (failOffer) return false
        offers++
        ticks.add(tickMs)
        lastOfferSize = pcm.size
        lastOfferRate = rate
        queued.add(byteArrayOf(66, 79, 80, 85, 1))
        return true
    }

    override fun drainOutgoing(): List<ByteArray> {
        val out = queued.toList()
        queued.clear()
        return out
    }

    override fun receive(frameIndex: Long, container: ByteArray): Boolean {
        received++
        indices.add(frameIndex)
        return true
    }

    override fun pull(samples: Int): ShortArray {
        if (failPull) throw IllegalStateException("pull failed")
        pulls++
        return ShortArray(samples)
    }

    override fun close() {
        closes++
    }
}

class VoiceV4OpusLinkTest {
    // The SDK validates callId and sessionId as 32 lowercase hex digits.
    private val call = "a".repeat(32)
    private val session = "b".repeat(32)
    private val me = "0x1111111111111111111111111111111111111111"
    private val peer = "0x2222222222222222222222222222222222222222"
    private val bopu = byteArrayOf(66, 79, 80, 85)

    private fun peerCaps(now: Long, audioCodecs: Boolean = true): JSONObject {
        val obj = MediaCaps.build(MediaCaps.Local.androidDefault(), call, session, peer, now)
        if (!audioCodecs) obj.put("audioCodecs", JSONArray().put(JSONObject().put("codec", "bpcm")))
        return obj
    }

    private fun link(audio: FakeAudio?, wall: () -> Long = { 0L }) =
        VoiceV4OpusLink(call, session, me, peer, { audio }, wall)

    private fun kinds(frames: List<ByteArray>): List<String> = frames.map { String(it, Charsets.UTF_8) }

    @Test
    fun opusStaysOffUntilBothSidesDeclareIt() {
        val audio = FakeAudio()
        val l = link(audio)
        l.activate(1_000)
        assertFalse(l.opusActive())
        assertTrue(l.feedCapture(ShortArray(960), 960, 1_000).isEmpty())
        assertEquals(0, audio.offers)
    }

    @Test
    fun burstFollowsTheContractOffsets() {
        val l = link(FakeAudio())
        l.activate(1_000)
        assertEquals(0, l.takeCapsFrames(999).size)
        assertEquals(1, l.takeCapsFrames(1_000).size)
        assertEquals(0, l.takeCapsFrames(1_499).size)
        assertEquals(1, l.takeCapsFrames(1_500).size)
        assertEquals(1, l.takeCapsFrames(2_500).size)
        assertEquals(1, l.takeCapsFrames(5_000).size)
        assertEquals(1, l.takeCapsFrames(9_000).size)
        assertEquals(0, l.takeCapsFrames(20_000).size)
    }

    @Test
    fun mutualDeclarationNegotiatesOpusAndRepliesOnlyOnce() {
        val audio = FakeAudio()
        val l = link(audio)
        l.activate(1_000)
        l.takeCapsFrames(1_000)
        l.onRemoteCaps(peerCaps(1_000), 1_000)
        val first = l.takeCapsFrames(1_000)
        assertEquals(1, first.size) // the immediate reply to the first valid caps
        assertTrue(kinds(first)[0].contains(MediaCaps.TYPE))
        assertTrue(l.opusActive())
        l.onRemoteCaps(peerCaps(1_100), 1_100)
        assertEquals(0, l.takeCapsFrames(1_100).size)
    }

    @Test
    fun sixteenKilohertzBlocksAreReframedToSixtyMillisecondOpusFrames() {
        val audio = FakeAudio()
        val l = link(audio)
        l.activate(1_000)
        l.onRemoteCaps(peerCaps(1_000), 1_000)
        assertTrue(l.opusActive())
        // 1280 + 1280 + 320 = 2880 samples at 16 kHz = three 960-sample blocks = three frames.
        val frames = l.feedCapture(ShortArray(1280), 1280, 1_000) + l.feedCapture(ShortArray(1280), 1280, 1_020) +
            l.feedCapture(ShortArray(320), 320, 1_040)
        assertEquals(3, frames.size)
        assertEquals(3, audio.offers)
        assertEquals(2880, audio.lastOfferSize)
        assertEquals(48_000, audio.lastOfferRate)
    }

    @Test
    fun peerWithoutAudioCodecsStaysOnBpcm() {
        val audio = FakeAudio()
        val l = link(audio)
        l.activate(1_000)
        l.onRemoteCaps(peerCaps(1_000, audioCodecs = false), 1_000)
        assertFalse(l.opusActive())
        assertTrue(l.feedCapture(ShortArray(960), 960, 1_000).isEmpty())
    }

    @Test
    fun localOpusFailureDropsTheObjectAndRedeclaresWithoutOpusOnce() {
        val audio = FakeAudio()
        val l = link(audio)
        l.activate(1_000)
        l.onRemoteCaps(peerCaps(1_000), 1_000)
        assertTrue(l.opusActive())
        l.takeCapsFrames(1_000) // drain the reply and the 0 ms burst frame before the failure
        audio.failOffer = true
        assertTrue(l.feedCapture(ShortArray(960), 960, 1_000).isEmpty())
        assertFalse(l.opusActive())
        assertEquals(1, audio.closes)
        val redeclared = l.takeCapsFrames(1_000).map { JSONObject(String(it, Charsets.UTF_8)) }
        assertEquals(1, redeclared.size)
        assertFalse(redeclared[0].getJSONArray("audioCodecs").toString().contains("opus"))
        // Once failed, no further Opus frames and no second re-declaration.
        assertTrue(l.feedCapture(ShortArray(960), 960, 1_100).isEmpty())
        assertEquals(0, l.takeCapsFrames(1_100).size)
    }

    @Test
    fun pullFailureAlsoFallsBackToBpcm() {
        val audio = FakeAudio()
        val l = link(audio)
        l.activate(1_000)
        l.onRemoteCaps(peerCaps(1_000), 1_000)
        audio.failPull = true
        assertNull(l.pullPcm16k(1_000))
        assertFalse(l.opusActive())
        assertEquals(1, audio.closes)
    }

    @Test
    fun playoutBlockIsSixtyMillisecondsOfSixteenKilohertzPcm() {
        val l = link(FakeAudio())
        l.activate(1_000)
        assertNull(l.pullPcm16k(1_000))
        l.onRemoteCaps(peerCaps(1_000), 1_000)
        assertNull(l.pullPcm16k(1_000)) // negotiated but no audio frame yet: the source is still NONE
        assertTrue(l.receiveOpus(0L, bopu, 1_000))
        assertEquals(960 * 2, l.pullPcm16k(1_000)!!.size)
    }

    @Test
    fun receiveOpusIsAcceptedWhenThisSideDeclaresOpusEvenBeforeNegotiation() {
        val audio = FakeAudio()
        val l = link(audio)
        l.activate(1_000)
        assertTrue(l.receiveOpus(60L, bopu, 1_000))
        assertEquals(1, audio.received)
        assertEquals(VoiceV4RxSource.OPUS, l.rxSource())
    }

    @Test
    fun closeRevokesEverythingAndIsIdempotent() {
        val audio = FakeAudio()
        val l = link(audio)
        l.activate(1_000)
        l.onRemoteCaps(peerCaps(1_000), 1_000)
        l.close()
        l.close()
        assertEquals(1, audio.closes)
        assertFalse(l.opusActive())
        assertTrue(l.feedCapture(ShortArray(960), 960, 1_000).isEmpty())
        assertFalse(l.receiveOpus(180L, bopu, 1_000))
        assertNull(l.pullPcm16k(1_000))
        assertEquals(0, l.takeCapsFrames(9_000).size)
    }

    @Test
    fun noNativeObjectMeansNoOpusAtAll() {
        val l = link(null)
        l.activate(1_000)
        l.onRemoteCaps(peerCaps(1_000), 1_000)
        assertFalse(l.opusActive())
    }

    @Test
    fun onlyTypedMediaCapsCountAsCapsFrames() {
        assertTrue(VoiceV4OpusLink.isCapsFrame(peerCaps(1_000).toString().toByteArray()))
        assertFalse(VoiceV4OpusLink.isCapsFrame("{\"type\":\"voice_channel_ready_v3\"}".toByteArray()))
        assertFalse(VoiceV4OpusLink.isCapsFrame(byteArrayOf(66, 80, 67, 77, 0, 0, 0, 0)))
        assertFalse(VoiceV4OpusLink.isCapsFrame(bopu))
        assertFalse(VoiceV4OpusLink.isCapsFrame(ByteArray(0)))
    }

    // --- Receive timeline (addendum-audio-timeline): the index is captureMs / 60, never a transport seq. ---

    /** Opus active from the start, so receive is reachable. */
    private fun activeLink(audio: FakeAudio): VoiceV4OpusLink {
        val l = link(audio)
        l.activate(1_000)
        l.onRemoteCaps(peerCaps(1_000), 1_000)
        assertTrue(l.opusActive())
        return l
    }

    @Test
    fun capsAndHeartbeatFramesCreateNoFillFrames() {
        // Caps and BPCM heartbeats never reach the link, so they take no audio index. Consecutive BOPU timestamps
        // must reach the SDK as consecutive indices, with no gap to fill.
        val audio = FakeAudio()
        val l = activeLink(audio)
        for (t in listOf(0L, 60L, 120L, 180L, 240L)) assertTrue(l.receiveOpus(t, bopu, 1_000))
        assertEquals(listOf(0L, 1L, 2L, 3L, 4L), audio.indices)
        assertEquals(5, audio.received)
    }

    @Test
    fun oneLostBopuFrameIsHandedAsOneGap() {
        val audio = FakeAudio()
        val l = activeLink(audio)
        assertTrue(l.receiveOpus(0L, bopu, 1_000))
        assertTrue(l.receiveOpus(60L, bopu, 1_000))
        assertTrue(l.receiveOpus(180L, bopu, 1_000)) // the frame at 120 ms was lost
        assertEquals(listOf(0L, 1L, 3L), audio.indices)
    }

    @Test
    fun captureMsOffTheSixtyGridIsDroppedAndCounted() {
        val audio = FakeAudio()
        val l = activeLink(audio)
        assertFalse(l.receiveOpus(61L, bopu, 1_000))
        assertEquals(1, l.timelineDropCount)
        assertEquals(0, audio.received)
        assertTrue(l.receiveOpus(120L, bopu, 1_000))
        assertEquals(1, l.timelineDropCount)
        assertEquals(listOf(2L), audio.indices)
    }

    // --- Send timeline: +60 while frames flow; after an interruption, forward on the 60 grid. ---

    @Test
    fun senderStepsSixtyMillisecondsWhileFramesFlow() {
        var wall = 1_000_001L
        val audio = FakeAudio()
        val l = link(audio) { wall }
        l.activate(wall)
        l.onRemoteCaps(peerCaps(wall), wall)
        val captures = ArrayList<Long>()
        for (block in listOf(1_000_001L, 1_000_061L, 1_000_122L)) {
            wall = block
            captures.addAll(l.feedCapture(ShortArray(960), 960, wall).map { it.captureMs })
        }
        assertEquals(3, captures.size)
        captures.forEach { assertEquals(0L, it % 60L) }
        assertEquals(60L, captures[1] - captures[0])
        assertEquals(60L, captures[2] - captures[1])
        assertEquals(captures, audio.ticks) // the SDK tick is the same value that goes in the header
    }

    @Test
    fun senderJumpsForwardOnTheSixtyGridAfterAnInterruption() {
        var wall = 1_000_001L
        val audio = FakeAudio()
        val l = link(audio) { wall }
        l.activate(wall)
        l.onRemoteCaps(peerCaps(wall), wall)
        val first = l.feedCapture(ShortArray(960), 960, wall).single().captureMs
        wall += 1_000L // silence or a restart: a gap well over one frame period
        val after = l.feedCapture(ShortArray(960), 960, wall).single().captureMs
        assertEquals(0L, after % 60L)
        assertTrue("must move forward", after > first)
        assertTrue("must not be behind the wall clock", after >= wall)
        assertEquals(((wall + 59) / 60) * 60, after) // the smallest grid value not below the wall clock
    }

    // ---- Receive decoupled from the local send mode (addendum-rx-tx-decouple, items 2-4; r5 item 1) ----

    /** A BPCM audio frame body: 8-byte header (magic, rate) then 2560 bytes of non-zero PCM (80 ms at 16 kHz). */
    private fun bpcmAudio(n: Int): ByteArray {
        val out = ByteArray(8 + 2560)
        out[0] = 66; out[1] = 80; out[2] = 67; out[3] = 77
        out[4] = 0x80.toByte(); out[5] = 0x3E; out[6] = 0; out[7] = 0 // 16000 Hz
        for (i in 8 until out.size) out[i] = (1 + (n + i) % 100).toByte()
        return out
    }


    @Test
    fun t1PeerSwitchedFirstIsAcceptedAndPlayedBeforeThisSideNegotiates() {
        val audio = FakeAudio()
        val l = link(audio)
        l.activate(1_000) // declared opus; the peer's caps have not arrived, so this side still sends BPCM
        assertFalse(l.opusActive())
        var accepted = 0
        for (k in 0 until 20) if (l.receiveOpus(60L * k, bopu, 1_000)) accepted++
        assertEquals("all 20 peer BOPU frames accepted", 20, accepted)
        assertEquals("the SDK got all 20", 20, audio.received)
        assertEquals("no timeline or local drops", 0, l.timelineDropCount + l.noLocalOpusDropCount)
        assertEquals("the Opus path plays", 30, (0 until 30).count { l.pullPcm16k(1_000) != null })
    }

    @Test
    fun t2ThisSideSwitchedFirstPeerBpcmAudioIsPlayedNotTakenAsHeartbeat() {
        val audio = FakeAudio()
        val l = activeLink(audio) // this side sends BOPU; the peer still sends BPCM
        var played = 0
        for (n in 0 until 20) if (l.onRxBpcm(false, 1_000, n + 1L)) played++
        assertEquals("all 20 peer BPCM audio frames go to the PCM path", 20, played)
        assertEquals(VoiceV4RxSource.BPCM, l.rxSource())
        assertEquals("no BPCM payload reaches the Opus decoder", 0, audio.received)
        assertNull("the Opus path is silent while BPCM carries the audio", l.pullPcm16k(1_000))
    }

    /** BPCM seq 1..20, BOPU seq 21..70, BPCM 71..90, BOPU 91..140 (the T3 order of addendum-rx-tx-decouple-2). */
    @Test
    fun t3BackAndForthSwitchesPlayEachSegmentAndDrainsOnlyTheLeavingOpusPath() {
        val audio = FakeAudio()
        val l = link(audio)
        l.activate(1_000)
        var bpcmPlayed = 0
        var opusAccepted = 0
        fun bpcm(from: Long, count: Int) { for (k in 0 until count) if (l.onRxBpcm(false, 1_000, from + k)) bpcmPlayed++ }
        fun bopu(from: Long, count: Int) { for (k in 0 until count) if (l.receiveOpus(60L * (from + k), bopu, 1_000, from + k)) opusAccepted++ }
        bpcm(1L, 20)
        bopu(21L, 50)
        val pullsBeforeLeavingOpus = audio.pulls
        bpcm(71L, 20) // leaving Opus: its playout buffer is emptied (8 blocks)
        assertEquals("the Opus buffer is drained when BPCM takes over", 8, audio.pulls - pullsBeforeLeavingOpus)
        bopu(91L, 50)
        assertEquals("each BPCM segment played", 40, bpcmPlayed)
        assertEquals("each BOPU segment accepted", 100, opusAccepted)
        assertEquals("no BOPU payload to the PCM path, no BPCM payload to the decoder", 100, audio.received)
        assertEquals(0, l.staleSourceDropCount())
    }

    /** T6 forward: BPCM 1..20, BOPU 21..30, a late BPCM with seq 20, BOPU 31..60. */
    @Test
    fun t6LateBpcmAcrossTheSwitchToOpusIsDroppedAndOpusIsNotCleared() {
        val audio = FakeAudio()
        val l = link(audio)
        l.activate(1_000)
        for (k in 1L..20L) assertTrue(l.onRxBpcm(false, 1_000, k))
        for (k in 21L..30L) assertTrue(l.receiveOpus(60L * k, bopu, 1_000, k))
        assertEquals(VoiceV4RxSource.OPUS, l.rxSource())
        val pullsBefore = audio.pulls
        assertFalse("the late BPCM frame (seq 20 < 30) is dropped", l.onRxBpcm(false, 1_000, 20L))
        assertEquals("counted as stale", 1, l.staleSourceDropCount())
        assertEquals("the source stays Opus", VoiceV4RxSource.OPUS, l.rxSource())
        assertEquals("the Opus buffer is not cleared by the late frame", pullsBefore, audio.pulls)
        for (k in 31L..60L) assertTrue(l.receiveOpus(60L * k, bopu, 1_000, k))
        assertEquals("BOPU 21..60 all accepted", 40, audio.received)
        assertEquals("BOPU 21..60 all played", 30, (0 until 30).count { l.pullPcm16k(1_000) != null })
    }

    /** T6 backward: BOPU 1..20, BPCM 21..30, a late BOPU with seq 20, BPCM 31..60. */
    @Test
    fun t6LateBopuAcrossTheSwitchToBpcmIsDroppedAndBpcmIsNotCleared() {
        val audio = FakeAudio()
        val l = link(audio)
        l.activate(1_000)
        for (k in 1L..20L) assertTrue(l.receiveOpus(60L * k, bopu, 1_000, k))
        for (k in 21L..30L) assertTrue(l.onRxBpcm(false, 1_000, k))
        assertEquals(VoiceV4RxSource.BPCM, l.rxSource())
        val pullsBefore = audio.pulls
        assertFalse("the late BOPU frame (seq 20 <= 30) is dropped", l.receiveOpus(60L * 20, bopu, 1_000, 20L))
        assertEquals(1, l.staleSourceDropCount())
        assertEquals("the source stays BPCM", VoiceV4RxSource.BPCM, l.rxSource())
        assertEquals("no Opus payload reaches the decoder from the late frame", 20, audio.received)
        assertEquals("the Opus buffer is not drained again by the late frame", pullsBefore, audio.pulls)
        var bpcmPlayed = 0
        for (k in 31L..60L) if (l.onRxBpcm(false, 1_000, k)) bpcmPlayed++
        assertEquals("BPCM 31..60 all played", 30, bpcmPlayed)
    }

    /** A mute heartbeat frame of the given total size: "BPCM" magic, rate, then zero bytes (r5c shapes 10, 328, 648). */
    private fun heartbeatOf(size: Int): ByteArray = ByteArray(size).also {
        it[0] = 66; it[1] = 80; it[2] = 67; it[3] = 77
        if (size > 5) { it[4] = 0x80.toByte(); it[5] = 0x3E }
    }

    @Test
    fun t4OpusSourceSurvivesTwoSecondsOfHeartbeatOnlyInEveryShape() {
        for (size in listOf(10, 328, 648)) {
            val audio = FakeAudio()
            val l = activeLink(audio)
            for (k in 0 until 50) assertTrue(l.receiveOpus(60L * k, bopu, 1_000, k.toLong()))
            assertEquals(VoiceV4RxSource.OPUS, l.rxSource())
            val hb = heartbeatOf(size)
            assertTrue("shape $size is a mute heartbeat", VoiceV4AndroidMedia.isMuteHeartbeat(hb))
            // Heartbeat seqs are above the Opus seqs, as they are on the wire, so a wrong switch would show.
            // Two seconds of mute heartbeat: liveness only, not played.
            assertFalse(l.onRxBpcm(VoiceV4AndroidMedia.isMuteHeartbeat(hb), 4_000, 100L))
            assertFalse(l.onRxBpcm(VoiceV4AndroidMedia.isMuteHeartbeat(hb), 5_000, 101L))
            assertEquals("shape $size keeps the Opus source", VoiceV4RxSource.OPUS, l.rxSource())
            assertEquals(5_000L, l.heartbeatLivenessMs())
            assertEquals(0, audio.pulls)
            // The Opus frames resume on the grid after the gap.
            for (k in 0 until 50) assertTrue(l.receiveOpus(60L * (50 + 33 + k), bopu, 5_000, (50 + 33 + k).toLong()))
            assertEquals("last 50 all accepted, shape $size", 100, audio.received)
            assertEquals(VoiceV4RxSource.OPUS, l.rxSource())
        }
    }

    @Test
    fun t4bMixedHeartbeatShapesAmongOpusFramesLeaveSourceAndBufferAlone() {
        val audio = FakeAudio()
        val l = activeLink(audio)
        val shapes = listOf(10, 328, 648)
        var bopuSent = 0
        var heartbeatsSent = 0
        var recognised = 0
        for (k in 0 until 60) {
            assertTrue(l.receiveOpus(60L * k, bopu, 1_000, k.toLong()))
            bopuSent++
            if (k % 2 == 0) {
                val hb = heartbeatOf(shapes[(k / 2) % 3])
                heartbeatsSent++
                if (VoiceV4AndroidMedia.isMuteHeartbeat(hb)) recognised++
                assertFalse(l.onRxBpcm(VoiceV4AndroidMedia.isMuteHeartbeat(hb), 1_000L + k, 100L + k))
            }
        }
        assertEquals("every mixed heartbeat is recognised", heartbeatsSent, recognised)
        assertEquals(VoiceV4RxSource.OPUS, l.rxSource())
        assertEquals("no stale drops", 0, l.staleSourceDropCount())
        assertEquals("Opus buffer not drained", 0, audio.pulls)
        assertEquals("all Opus frames accepted", bopuSent, audio.received)
    }

    @Test
    fun zeroBodyBpcmOf650BytesIsAudioNotHeartbeat() {
        val frame = heartbeatOf(650)
        assertFalse(VoiceV4AndroidMedia.isMuteHeartbeat(frame))
        val audio = FakeAudio()
        val l = activeLink(audio)
        assertTrue(l.receiveOpus(0L, bopu, 1_000, 0L))
        assertEquals(VoiceV4RxSource.OPUS, l.rxSource())
        assertTrue(l.onRxBpcm(VoiceV4AndroidMedia.isMuteHeartbeat(frame), 1_000, 60L))
        assertEquals("a 650-byte zero BPCM frame is audio and switches the source", VoiceV4RxSource.BPCM, l.rxSource())
    }

    @Test
    fun t5WithoutLocalOpusBopuIsDroppedAndCountedAndBpcmStillPlays() {
        val l = link(null)
        l.activate(1_000)
        var accepted = 0
        for (k in 0 until 20) if (l.receiveOpus(60L * k, bopu, 1_000)) accepted++
        assertEquals(0, accepted)
        assertEquals("dropped and counted", 20, l.noLocalOpusDropCount)
        assertEquals(VoiceV4RxSource.NONE, l.rxSource())
        assertTrue("BPCM still plays", l.onRxBpcm(false, 1_000, 1L))
        assertEquals(VoiceV4RxSource.BPCM, l.rxSource())
    }

    @Test
    fun muteHeartbeatIsAnEvenZeroBodyOfOneToThreeHundredTwentySamples() {
        for (size in listOf(10, 328, 648)) assertTrue("size $size", VoiceV4AndroidMedia.isMuteHeartbeat(heartbeatOf(size)))
        for (size in listOf(8, 9, 11, 650, 2568)) assertFalse("size $size", VoiceV4AndroidMedia.isMuteHeartbeat(heartbeatOf(size)))
        assertFalse(VoiceV4AndroidMedia.isMuteHeartbeat(bpcmAudio(0)))
        assertFalse("not zero after the header", VoiceV4AndroidMedia.isMuteHeartbeat(heartbeatOf(328).also { it[100] = 1 }))
        assertFalse("not BPCM", VoiceV4AndroidMedia.isMuteHeartbeat(heartbeatOf(328).also { it[0] = 0 }))
    }

    /**
     * Item 3(a): the caps burst is decided by the link's take loop alone (capsTick every 50 ms). With no capture started,
     * no audio and no peer frames, it still emits the five offsets (0, 500, 1500, 4000, 8000 ms after activation).
     */
    @Test
    fun capsBurstRunsOnTheTakeLoopWithoutCaptureOrAudio() {
        val l = link(null)
        l.activate(1_000)
        val sendAt = ArrayList<Long>()
        var t = 1_000L
        while (t <= 10_000L) {
            l.takeCapsFrames(t).forEach { sendAt.add(t) }
            t += 50L
        }
        // the first take at or after each offset: 0, 500, 1500, 4000 and 8000 ms after activation
        assertEquals(listOf(1_000L, 1_500L, 2_500L, 5_000L, 9_000L), sendAt)
        assertTrue("the 8000 ms entry is sent", sendAt.last() >= 9_000L)
    }
}
