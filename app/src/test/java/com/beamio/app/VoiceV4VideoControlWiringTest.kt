package com.beamio.app

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** H44: the camera controls of this device, and the places the media and the in-call screen use them. */
class VoiceV4VideoControlWiringTest {
    private val call = "a".repeat(32)
    private val session = "b".repeat(32)
    private val me = "0x1111111111111111111111111111111111111111"
    private val peer = "0x2222222222222222222222222222222222222222"

    private fun source(name: String) = File("src/main/java/com/beamio/app/$name").readText()

    private fun accepted(frame: JSONObject, callId: String = call, sessionId: String = session, from: String = me) =
        VoiceV4MediaControl.accepts(frame, frame.toString().toByteArray().size, callId, sessionId, from, 50_000L)

    @Test fun builtControlsCarryTheContractFields() {
        val on = VoiceV4MediaControl.enable(call, session, me, 50_000L, 3)
        assertEquals(setOf("type", "callId", "sessionId", "from", "at", "v"), on.keys().asSequence().toSet())
        assertEquals("voice_video_enable_v1", on.getString("type"))
        val off = VoiceV4MediaControl.disable(call, session, me, 50_000L)
        assertEquals(setOf("type", "callId", "sessionId", "from", "at"), off.keys().asSequence().toSet())
        assertEquals("voice_video_disable_v1", off.getString("type"))
        assertTrue(accepted(on))
        assertTrue(accepted(off))
        assertTrue(accepted(VoiceV4MediaControl.enable(call, session, me, 50_000L, 2)))
    }

    @Test fun anotherCallSessionOrSenderIsRefused() {
        for (frame in listOf(VoiceV4MediaControl.enable(call, session, me, 50_000L, 3),
                VoiceV4MediaControl.disable(call, session, me, 50_000L))) {
            assertFalse(accepted(frame, callId = "c".repeat(32)))
            assertFalse(accepted(frame, sessionId = "d".repeat(32)))
            assertFalse(accepted(frame, from = peer))
        }
    }

    /** The real media object: a "camera off" takes the picture down, and late packets post nothing afterwards. */
    @Test fun mediaClearsOnOffAndPostsNothingForLatePackets() {
        val states = ArrayList<Boolean>()
        val pictures = ArrayList<Any?>()
        val link = VoiceV4OpusLink(call, session, me, peer, { null })
        val media = VoiceV4AndroidMedia({ _, _, _, _ -> true }, link, onPeerVideo = { states += it }) { pictures += it }
        fun control(json: JSONObject) = media.receive(2, json.toString().toByteArray(), 1L, 0L)
        control(VoiceV4MediaControl.disable(call, session, peer, 2_000L))
        assertEquals(listOf(false), states)
        assertEquals(listOf<Any?>(null), pictures)
        val late = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).put("BJPG".toByteArray()).array()
        media.receive(1, late, 2L, 1_900L)
        control(VoiceV4MediaControl.enable(call, session, peer, 3_000L, 3))
        control(VoiceV4MediaControl.disable(call, session, peer, 2_000L))
        assertEquals(listOf(false, true), states)
        assertEquals(listOf<Any?>(null), pictures)
        media.close()
    }

    @Test fun bothVideoPathsPassTheGateBeforeDecoding() {
        val media = source("VoiceV4AndroidMedia.kt")
        val receive = media.substringAfter("fun receive(kind: Int").substringBefore("fun markControlSeq(")
        val bv = receive.substringAfter("if (payload.hasMagic(\"BV01\")) {").substringBefore("val offset = when")
        assertTrue(bv.indexOf("peerVideo.admit(captureMs)") in 0 until bv.indexOf("bvRx.submit {"))
        assertTrue(bv.indexOf("peerVideo.wanted(captureMs)") in 0 until bv.indexOf("bvReceiver.accept("))
        assertTrue(bv.contains("bvReceiver.release()"))
        val jpeg = receive.substringAfter("val offset = when")
        assertTrue(jpeg.indexOf("peerVideo.admit(captureMs)") in 0 until jpeg.indexOf("BitmapFactory.decodeByteArray("))
        assertTrue(jpeg.contains("peerVideo.show(it, captureMs)"))
        assertFalse(jpeg.contains("let(onVideo)"))
        assertTrue(media.contains("VoiceV4RxGuard<Bitmap> { bitmap -> peerVideo.show(bitmap) }"))
    }

    @Test fun videoPacketsAreStampedUnderTheCameraLock() {
        val media = source("VoiceV4AndroidMedia.kt")
        val pumps = media.substringAfter("private fun pumpVideo()").substringBefore("companion object")
        assertEquals(2, pumps.split("localVideo.frame { captureMs -> runtime.prepareMedia(1,").size - 1)
        assertEquals(2, pumps.split("runtime.prepareMedia(1,").size - 1)
        // Closing the camera state takes no lock, so what was already framed is refused at the send.
        val videoPumps = pumps.substringBefore("private fun pumpAudio()")
        assertEquals(2, videoPumps.split("?.let { send -> { if (!closed.get()) send() } }").size - 1)
        val close = media.substringAfter("    fun close() {").substringBefore("\n    }\n")
        assertTrue(close.indexOf("closed.compareAndSet(false, true)") in 0 until close.indexOf("localVideo.close()"))
    }

    @Test fun theInCallScreenTellsTheCallWhenItsCameraChanges() {
        val screen = source("InCallActivity.kt")
        val start = screen.substringAfter("private fun startLocalVideo()").substringBefore("private fun stopLocalVideo(")
        assertTrue(start.contains("MainActivity.setVoiceV4LocalVideo(callId, sessionId, true)"))
        val stop = screen.substringAfter("private fun stopLocalVideo(").substringBefore("private fun refreshVideoUi()")
        assertTrue(stop.contains("MainActivity.setVoiceV4LocalVideo(callId, sessionId, false)"))
        assertTrue(source("MainActivity.kt").contains("?.setLocalVideo(on)"))
    }
}
