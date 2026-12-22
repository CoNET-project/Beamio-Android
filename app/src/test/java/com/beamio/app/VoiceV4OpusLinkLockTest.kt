package com.beamio.app

import network.conet.chat.media.MediaCaps
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The send, receive and caps locks of [VoiceV4OpusLink] are separate: a send blocked inside the SDK must not stop the
 * receive side, and close waits for the send in progress before it releases the audio object. Every wait is bounded.
 */
class VoiceV4OpusLinkLockTest {
    private val call = "a".repeat(32)
    private val session = "b".repeat(32)
    private val me = "0x1111111111111111111111111111111111111111"
    private val peer = "0x2222222222222222222222222222222222222222"

    /** Fake SDK object whose offer blocks until [release] is counted down. */
    private class BlockingAudio : VoiceV4AudioObject {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var closes = 0

        override fun offerPcm(pcm: ShortArray, rate: Int, tickMs: Long): Boolean {
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
            return true
        }

        override fun drainOutgoing(): List<ByteArray> = emptyList()
        override fun receive(frameIndex: Long, container: ByteArray): Boolean = true
        override fun pull(samples: Int): ShortArray = ShortArray(samples)
        override fun close() { closes++ }
    }

    /** An established link with Opus negotiated on both sides, so the send path reaches the SDK. */
    private fun negotiatedLink(audio: BlockingAudio): VoiceV4OpusLink {
        val l = VoiceV4OpusLink(call, session, me, peer, { audio }, { 1_000L })
        l.activate(1_000L)
        l.takeCapsFrames(1_000L) // the first local caps go out before the peer's, as in VoiceV4OpusLinkTest
        l.onRemoteCaps(MediaCaps.build(MediaCaps.Local.androidDefault(), call, session, peer, 1_000L), 1_000L)
        assertTrue(l.opusActive())
        return l
    }

    @Test(timeout = 10_000)
    fun receiveSideReturnsWhileASendIsBlockedInTheSdk() {
        val audio = BlockingAudio()
        val l = negotiatedLink(audio)
        val sender = Thread { l.feedCapture(ShortArray(960), 960, 1_000L) }
        sender.start()
        assertTrue("the send reached the SDK", audio.entered.await(2, TimeUnit.SECONDS))

        val receiverDone = AtomicBoolean(false)
        val receiver = Thread {
            l.receiveOpus(0L, ByteArray(8), 1_000L)
            l.pullPcm16k(1_000L)
            l.rxSource()
            l.stats()
            receiverDone.set(true)
        }
        receiver.start()
        receiver.join(2_000L)
        assertTrue("receive, pull, rxSource and stats return while the send is blocked", receiverDone.get())

        audio.release.countDown()
        sender.join(2_000L)
        assertFalse(sender.isAlive)
    }

    @Test(timeout = 10_000)
    fun closeWaitsForTheSendInProgressBeforeItReleasesTheAudioObject() {
        val audio = BlockingAudio()
        val l = negotiatedLink(audio)
        val sender = Thread { l.feedCapture(ShortArray(960), 960, 1_000L) }
        sender.start()
        assertTrue("the send reached the SDK", audio.entered.await(2, TimeUnit.SECONDS))

        val closer = Thread { l.close() }
        closer.start()
        closer.join(300L)
        assertTrue("close does not run while the send is in progress", closer.isAlive)
        assertEquals(0, audio.closes)

        audio.release.countDown()
        closer.join(2_000L)
        sender.join(2_000L)
        assertFalse(closer.isAlive)
        assertEquals(1, audio.closes)
    }

    @Test(timeout = 10_000)
    fun statsIsReadableFromAnotherThreadWhileTheLinkIsClosed() {
        val audio = BlockingAudio()
        val l = negotiatedLink(audio)
        l.close()
        val done = AtomicBoolean(false)
        val reader = Thread {
            l.stats()
            l.rxSource()
            done.set(true)
        }
        reader.start()
        reader.join(2_000L)
        assertTrue("stats and rxSource answer after close", done.get())
        assertEquals(1, audio.closes)
    }
}
