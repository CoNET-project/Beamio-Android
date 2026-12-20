package com.beamio.app

import network.conet.chat.media.MediaCaps
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceV4VideoPathTest {
    private fun plane(rowStride: Int, pixelStride: Int, vararg samples: Int) =
        VoiceV4YuvPlane(ByteArray(samples.size) { samples[it].toByte() }, rowStride, pixelStride)

    private val neutral = plane(1, 1, 128)

    /** A 2 by 2 picture from tightly packed planes. */
    private fun square(y: VoiceV4YuvPlane, u: VoiceV4YuvPlane = neutral, v: VoiceV4YuvPlane = neutral, rotation: Int = 0) =
        yuv420ToNv21(y, u, v, 0, 0, 2, 2, rotation)

    @Test fun redPixelGivesLimitedRangeYvuValues() {
        // Pure red in full-range (JFIF) BT.601 is Y 76, U 85, V 255; in limited range it is Y 81, U 90, V 240. V comes first.
        val nv = square(plane(2, 1, 76, 76, 76, 76), plane(1, 1, 85), plane(1, 1, 255))
        assertEquals(2, nv.width)
        assertEquals(2, nv.height)
        assertArrayEquals(byteArrayOf(81, 81, 81, 81, 240.toByte(), 90), nv.bytes)
    }

    @Test fun blackPixelGivesLimitedRangeBlack() {
        val nv = square(plane(2, 1, 0, 0, 0, 0))
        assertArrayEquals(byteArrayOf(16, 16, 16, 16, 128.toByte(), 128.toByte()), nv.bytes)
    }

    @Test fun rowStridePaddingIsSkipped() {
        // Stride 3: each row carries 2 samples and 1 padding byte that must not be read; the last row ends without padding.
        val nv = square(plane(3, 1, 255, 0, 99, 0, 0))
        assertEquals(235, nv.bytes[0].toInt() and 0xFF)
        assertEquals(16, nv.bytes[1].toInt() and 0xFF)
        assertEquals(16, nv.bytes[2].toInt() and 0xFF)
    }

    @Test fun rotation90MovesTopLeftToTopRight() {
        // Clockwise 90: the top-left source pixel lands at (1, 0); the bottom-left lands at (0, 0).
        val nv = square(plane(2, 1, 255, 0, 0, 0), rotation = 90)
        assertEquals(16, nv.bytes[0].toInt() and 0xFF)
        assertEquals(235, nv.bytes[1].toInt() and 0xFF)
    }

    @Test fun rotation270MovesTopRightToTopLeft() {
        // Counter-clockwise 90: the top-right source pixel lands at (0, 0).
        val nv = square(plane(2, 1, 0, 255, 0, 0), rotation = 270)
        assertEquals(235, nv.bytes[0].toInt() and 0xFF)
    }

    @Test fun rotation90SwapsDimensions() {
        // 4 wide, 2 tall becomes 2 wide, 4 tall.
        val nv = yuv420ToNv21(plane(4, 1, 0, 0, 0, 0, 0, 0, 0, 0), plane(2, 1, 128, 128), plane(2, 1, 128, 128), 0, 0, 4, 2, 90)
        assertEquals(2, nv.width)
        assertEquals(4, nv.height)
    }

    @Test fun oddSizeIsCroppedToEvenForNv21() {
        val nv = yuv420ToNv21(plane(3, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0), neutral, neutral, 0, 0, 3, 3, 0)
        assertEquals(2, nv.width)
        assertEquals(2, nv.height)
        assertEquals(6, nv.bytes.size)
    }

    @Test fun wholeFrameQueueRefusesSecondFrameWhileFirstIsPending() {
        val q = VoiceV4WholeFrameQueue<List<ByteArray>>()
        val a = listOf(byteArrayOf(1), byteArrayOf(2))
        assertTrue(q.offer(a))
        assertFalse(q.offer(listOf(byteArrayOf(3))))
        assertEquals(a, q.poll(10L))
        assertTrue(q.offer(listOf(byteArrayOf(4))))
        q.clear()
        assertNull(q.poll(10L))
    }

    @Test fun wholeFrameSendsEveryPacketInOrder() {
        val sent = ArrayList<String>()
        sendVoiceV4WholeFrame(listOf(byteArrayOf(1), byteArrayOf(2), byteArrayOf(3)), { false }) { sent.add(it[0].toString()) }
        assertEquals(listOf("1", "2", "3"), sent)
    }

    @Test fun wholeFrameStopsOnlyWhenClosed() {
        val sent = ArrayList<String>()
        var calls = 0
        sendVoiceV4WholeFrame(listOf(byteArrayOf(1), byteArrayOf(2), byteArrayOf(3)), { ++calls > 1 }) { sent.add(it[0].toString()) }
        assertEquals(listOf("1"), sent)
    }

    @Test fun pliTypeIsRecognisedOnlyExactly() {
        assertTrue(isVoiceV4PliType("voice_video_pli_v1"))
        assertFalse(isVoiceV4PliType("voice_video_enable_v1"))
        assertFalse(isVoiceV4PliType(""))
        assertFalse(isVoiceV4PliType(null))
    }

    @Test fun mediaRefusesBv01WhenNoH264IsAgreed() {
        val link = VoiceV4OpusLink("c".repeat(32), "d".repeat(32), "0x1111111111111111111111111111111111111111",
            "0x2222222222222222222222222222222222222222", { null }, local = MediaCaps.Local.androidDefault())
        assertNull(link.videoSendCodec())
        val media = VoiceV4AndroidMedia(VoiceV4MediaSender { _, _, _, _ -> true }, link) { }
        assertFalse(media.bv01Wanted())
        assertFalse(media.sendBv01Frame(ByteArray(6), 2, 2, 0L))
        media.close()
        assertFalse(media.sendBv01Frame(ByteArray(6), 2, 2, 0L))
        assertNull(link.videoSendCodec())
    }

    @Test fun pliControlDoesNotReachCapsWhenNoSenderExists() {
        val link = VoiceV4OpusLink("c".repeat(32), "d".repeat(32), "0x1111111111111111111111111111111111111111",
            "0x2222222222222222222222222222222222222222", { null })
        val media = VoiceV4AndroidMedia(VoiceV4MediaSender { _, _, _, _ -> true }, link) { }
        val pli = """{"type":"voice_video_pli_v1"}""".toByteArray(Charsets.UTF_8)
        media.receive(2, pli, 0L)                                     // must not throw; no sender to answer
        assertNull(link.videoSendCodec())
        media.close()
    }
}
