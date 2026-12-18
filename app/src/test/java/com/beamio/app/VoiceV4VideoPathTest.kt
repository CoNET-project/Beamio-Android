package com.beamio.app

import network.conet.chat.media.MediaCaps
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceV4VideoPathTest {
    private val red = byteArrayOf(-1, 0, 0, -1)     // R=255 G=0 B=0 A=255
    private val black = byteArrayOf(0, 0, 0, -1)

    private fun pixels(vararg px: ByteArray): ByteArray = px.fold(ByteArray(0)) { acc, p -> acc + p }

    @Test fun redPixelGivesLimitedRangeYvuValues() {
        // BT.601 limited range for pure red: Y 82, V 240, U 90.
        val nv = rgbaToNv21(pixels(red, red, red, red), 8, 2, 2, 0)
        assertEquals(2, nv.width)
        assertEquals(2, nv.height)
        assertArrayEquals(byteArrayOf(82, 82, 82, 82, 240.toByte(), 90), nv.bytes)
    }

    @Test fun blackPixelGivesLimitedRangeBlack() {
        val nv = rgbaToNv21(pixels(black, black, black, black), 8, 2, 2, 0)
        assertArrayEquals(byteArrayOf(16, 16, 16, 16, 128.toByte(), 128.toByte()), nv.bytes)
    }

    @Test fun rowStridePaddingIsSkipped() {
        // Stride 12 bytes: each row carries 8 bytes of pixels and 4 bytes of padding that must not be read.
        val padding = byteArrayOf(9, 9, 9, 9)
        val rgba = pixels(red, black, padding, black, black, padding)
        val nv = rgbaToNv21(rgba, 12, 2, 2, 0)
        assertEquals(82, nv.bytes[0].toInt() and 0xFF)
        assertEquals(16, nv.bytes[1].toInt() and 0xFF)
        assertEquals(16, nv.bytes[2].toInt() and 0xFF)
    }

    @Test fun rotation90MovesTopLeftToTopRight() {
        // Clockwise 90: the top-left source pixel lands at (1, 0); the bottom-left lands at (0, 0).
        val nv = rgbaToNv21(pixels(red, black, black, black), 8, 2, 2, 90)
        assertEquals(16, nv.bytes[0].toInt() and 0xFF)
        assertEquals(82, nv.bytes[1].toInt() and 0xFF)
    }

    @Test fun rotation270MovesTopRightToTopLeft() {
        // Counter-clockwise 90: the top-right source pixel lands at (0, 0).
        val nv = rgbaToNv21(pixels(black, red, black, black), 8, 2, 2, 270)
        assertEquals(82, nv.bytes[0].toInt() and 0xFF)
    }

    @Test fun rotation90SwapsDimensions() {
        val rgba = pixels(red, black, black, black, black, black)   // 3 wide, 2 tall
        val nv = rgbaToNv21(rgba, 12, 3, 2, 90)
        assertEquals(2, nv.width)
        assertEquals(2, nv.height)                                    // rotated frame: 2 wide, 3 tall, cropped to even
    }

    @Test fun oddSizeIsCroppedToEvenForNv21() {
        val row = pixels(black, black, black)
        val rgba = pixels(row, row, row)                              // 3 by 3
        val nv = rgbaToNv21(rgba, 12, 3, 3, 0)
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
