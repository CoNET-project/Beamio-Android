package com.beamio.app

import network.conet.chat.media.MediaCaps
import network.conet.chat.media.MediaCapsSession
import network.conet.chat.opus.BeamioOpusCodec
import network.conet.chat.opus.OpusAudioPipe
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** The per-call SDK audio object as the shell uses it. [SdkOpusAudioObject] is the production implementation. */
internal interface VoiceV4AudioObject : AutoCloseable {
    fun offerPcm(pcm: ShortArray, rate: Int, tickMs: Long): Boolean
    fun drainOutgoing(): List<ByteArray>

    /** [frameIndex] is the BOPU header captureMs divided by 60. Transport sequence numbers are not used here. */
    fun receive(frameIndex: Long, container: ByteArray): Boolean
    fun pull(samples: Int): ShortArray

    /** Gaps the decoder recovered so far: (FEC, PLC). */
    fun recoveryCounts(): Pair<Int, Int> = 0 to 0
}

internal class SdkOpusAudioObject(private val pipe: OpusAudioPipe) : VoiceV4AudioObject {
    override fun offerPcm(pcm: ShortArray, rate: Int, tickMs: Long): Boolean = pipe.offerPcm(pcm, rate, tickMs)
    override fun drainOutgoing(): List<ByteArray> = pipe.drainOutgoing()
    override fun receive(frameIndex: Long, container: ByteArray): Boolean =
        pipe.receive(frameIndex, container) is network.conet.chat.opus.ReceiveResult.Accepted
    override fun pull(samples: Int): ShortArray = pipe.pull(samples)
    override fun recoveryCounts(): Pair<Int, Int> = pipe.recoveryCounts()
    override fun close() = pipe.close()
}

/** One packet for a media queue. [captureMs] is the CVC2 header captureMs; -1 means "use the send time". */
internal data class VoiceV4TimedFrame(val captureMs: Long, val container: ByteArray)

/**
 * Which path plays the call's audio: the path of the most recent non-heartbeat audio frame received.
 * It depends on what the peer sends, not on this side's send mode (addendum-rx-tx-decouple, item 3).
 */
internal enum class VoiceV4RxSource { NONE, OPUS, BPCM }

/** Fixed values of one call's Opus side. Numbers and enums only. */
internal data class VoiceV4OpusStats(
    val opusInitOk: Boolean,
    /** True once an Opus frame of this call was encoded here or accepted from the peer. */
    val usedOpus: Boolean,
    val rxSource: VoiceV4RxSource,
    val fec: Int,
    val plc: Int,
)

/**
 * Opus side of one V4 call on the Android shell: the SDK caps session decides the audio codec, the SDK audio object
 * encodes, decodes and plays out 60 ms frames, and this class does the 16 kHz <-> 48 kHz framing in between.
 *
 * - Audio time: each BOPU frame carries a captureMs on the 60 ms grid (addendum-audio-timeline). It rises by exactly 60
 *   per frame while frames flow. After an interruption it jumps forward to the smallest grid value not below the wall
 *   clock. The same value is the SDK tick on send and the frame index on receive (captureMs / 60).
 * - Opus is used only while the SDK caps session says "opus" (both sides declared it and it is still usable).
 * - Any local Opus failure drops the object, re-declares caps without opus and keeps the call on BPCM.
 * - After [close], every call returns nothing and nothing is delivered.
 *
 * Locks, always taken in the order [txLock], [rxLock], [capsLock]:
 * - [txLock] (capture thread): capture resampler, accumulator, captureMs timeline, encoding.
 * - [rxLock] (receive and playout threads): playback source and its seq, drop counts, decoding, playout resampler.
 * - [capsLock]: the caps session, the caps frames to send and the negotiated video codec.
 * The audio object is used under [txLock] or [rxLock] and is replaced or closed only while all three are held, so it is
 * never closed during an encode or a decode of this class. Neither side takes the other side's lock: a failure seen on
 * one side is handled by [failAudio] after that side's lock is released.
 * No Android types here, so the logic runs on the JVM with a fake audio object.
 */
internal class VoiceV4OpusLink(
    internal val callId: String,
    internal val sessionId: String,
    internal val localEoa: String,
    peerEoa: String,
    factory: () -> VoiceV4AudioObject?,
    /** Wall-clock milliseconds: the caps time base and the BOPU captureMs timeline. */
    private val wallMs: () -> Long = { System.currentTimeMillis() },
    /** Local caps advertised to the peer. The shell passes the video-capable set when the camera path is wired. */
    local: MediaCaps.Local = MediaCaps.Local.androidDefault(),
) {
    private val txLock = Any()
    private val rxLock = Any()
    private val capsLock = Any()

    /** Written under all three locks. */
    @Volatile
    private var closed = false

    /** Written under all three locks (and at construction). */
    @Volatile
    private var audio: VoiceV4AudioObject? = factory()
    private val opusInitOk = audio != null
    private var recovery = 0 to 0

    // capsLock
    private val caps = MediaCapsSession(
        callId, sessionId, localEoa.lowercase(), peerEoa.lowercase(), local,
        opusReady = audio != null,
    )
    private val outCaps = ArrayDeque<ByteArray>()
    private var negotiatedVideo: String? = null

    // txLock
    private val capture = VoiceV4Resampler()
    private val accum = ShortArray(FRAME_16K)
    private var accumCount = 0
    private var lastCaptureMs = -1L
    private var lastEmitWallMs = 0L

    // rxLock (the volatile ones are also read without it)
    private val playout = VoiceV4Resampler()
    private var timelineDrops = 0
    private var noLocalDrops = 0
    @Volatile
    private var rxSource = VoiceV4RxSource.NONE
    private var heartbeatLivenessMs = -1L
    private var rxSourceSeq = -1L
    private var staleSourceDrops = 0

    @Volatile
    private var usedOpus = false

    /** BOPU frames refused because their captureMs is not on the 60 ms grid. */
    val timelineDropCount: Int get() = synchronized(rxLock) { timelineDrops }

    /** BOPU frames refused because this side has no Opus object (not declared, or failed locally). */
    val noLocalOpusDropCount: Int get() = synchronized(rxLock) { noLocalDrops }

    /** Playback source of the call's audio, from the most recent non-heartbeat audio frame. */
    fun rxSource(): VoiceV4RxSource = rxSource

    /** Time of the last mute heartbeat received while Opus carries the audio (liveness only), or -1. */
    fun heartbeatLivenessMs(): Long = synchronized(rxLock) { heartbeatLivenessMs }

    /** Audio frames of the other kind dropped because their seq is below the seq that set the current source. */
    fun staleSourceDropCount(): Int = synchronized(rxLock) { staleSourceDrops }

    /** The call's fixed values; still readable after [close]. Not for the audio threads. */
    fun stats(): VoiceV4OpusStats {
        synchronized(capsLock) {
            val counts = audio?.let { runCatching { it.recoveryCounts() }.getOrNull() } ?: recovery
            return VoiceV4OpusStats(opusInitOk, usedOpus, rxSource, counts.first, counts.second)
        }
    }

    /** Media is active: the caps burst starts from this instant (section 3A.4). */
    fun activate(nowMs: Long) {
        synchronized(capsLock) {
            if (!closed) caps.activate(nowMs)
        }
    }

    /** Caps frames to send now: any due burst entries, replies and re-declarations, in order. */
    fun takeCapsFrames(nowMs: Long): List<ByteArray> {
        synchronized(capsLock) {
            if (closed) return emptyList()
            val out = ArrayList<ByteArray>()
            while (outCaps.isNotEmpty()) out.add(outCaps.removeFirst())
            caps.due(nowMs).forEach { out.add(bytes(it)) }
            return out
        }
    }

    /** A verified kind 2 caps object from the peer. */
    fun onRemoteCaps(obj: JSONObject, nowMs: Long) {
        synchronized(capsLock) {
            if (closed) return
            val result = caps.onRemote(obj, nowMs)
            if (result is MediaCapsSession.RemoteResult.Accepted) {
                negotiatedVideo = result.videoCodec
                result.reply?.let { outCaps.addLast(bytes(it)) }
            }
        }
    }

    /** The video codec this side sends with, from the last accepted caps; null when none is agreed. */
    fun videoSendCodec(): String? = synchronized(capsLock) { if (closed) null else negotiatedVideo }

    /** True only while Opus carries this call's audio. */
    fun opusActive(): Boolean {
        synchronized(capsLock) { return activeLocked() }
    }

    /** One capture block of 16 kHz PCM (any length). Returns one timed BOPU frame per complete 60 ms block. */
    fun feedCapture(samples: ShortArray, count: Int, nowMs: Long): List<VoiceV4TimedFrame> {
        val out = ArrayList<VoiceV4TimedFrame>()
        var failed: VoiceV4AudioObject? = null
        synchronized(txLock) { failed = feedCaptureLocked(samples, count, out) }
        failed?.let { failAudio(it, nowMs) }
        return out
    }

    /** Appends the frames to [out]. Returns the audio object when it failed, else null. */
    private fun feedCaptureLocked(
        samples: ShortArray,
        count: Int,
        out: MutableList<VoiceV4TimedFrame>,
    ): VoiceV4AudioObject? {
        if (closed || !opusActive()) {
            accumCount = 0
            return null
        }
        var i = 0
        while (i < count) {
            val take = minOf(FRAME_16K - accumCount, count - i)
            System.arraycopy(samples, i, accum, accumCount, take)
            accumCount += take
            i += take
            if (accumCount == FRAME_16K) {
                accumCount = 0
                val obj = audio ?: return null
                val captureMs = nextCaptureLocked()
                val wide = capture.up(accum)
                val ok = runCatching { obj.offerPcm(wide, BeamioOpusCodec.SAMPLE_RATE_HZ, captureMs) }.getOrDefault(false)
                val drained = if (ok) runCatching { obj.drainOutgoing() }.getOrNull() else null
                if (drained == null) return obj
                if (drained.isNotEmpty()) usedOpus = true
                drained.forEach { out.add(VoiceV4TimedFrame(captureMs, it)) }
            }
        }
        return null
    }

    /**
     * Next BOPU captureMs. While frames flow it is the previous value plus 60. After a gap (interruption, restart,
     * degrade and return) it is the smallest multiple of 60 not below the wall clock, and always above the previous
     * value. It never goes back.
     */
    private fun nextCaptureLocked(): Long {
        val wall = wallMs()
        val resumed = lastCaptureMs < 0 || wall - lastEmitWallMs > GAP_MS
        val wallFloor = (wall + FRAME_MS - 1) / FRAME_MS * FRAME_MS
        val next = if (resumed) maxOf(wallFloor, lastCaptureMs + FRAME_MS) else lastCaptureMs + FRAME_MS
        lastCaptureMs = next
        lastEmitWallMs = wall
        return next
    }

    /**
     * A received BOPU container with its CVC2 header captureMs. A captureMs off the 60 ms grid is dropped and counted,
     * and never reaches the SDK. Without a local Opus object the frame is dropped and counted; otherwise it goes to the
     * SDK whatever the negotiated send mode is (addendum-rx-tx-decouple, item 2), and the playback source becomes Opus.
     * The SDK receives captureMs / 60 as the frame index. False when the frame was not taken.
     */
    fun receiveOpus(captureMs: Long, container: ByteArray, nowMs: Long, seq: Long = captureMs / FRAME_MS): Boolean {
        var failed: VoiceV4AudioObject? = null
        val taken = synchronized(rxLock) {
            if (closed) return false
            if (captureMs < 0L || captureMs % FRAME_MS != 0L) {
                timelineDrops++
                return false
            }
            val obj = audio
            if (obj == null) {
                noLocalDrops++
                return false
            }
            // An Opus frame never drains the Opus buffer, so admission cannot fail here.
            if (!admitAudioLocked(VoiceV4RxSource.OPUS, seq).admitted) return false
            val accepted = runCatching { obj.receive(captureMs / FRAME_MS, container) }.getOrNull()
            if (accepted == null) failed = obj
            if (accepted == true) usedOpus = true
            accepted == true
        }
        failed?.let { failAudio(it, nowMs) }
        return taken
    }

    /**
     * A received BPCM frame. Returns true when it goes to the PCM path. A mute heartbeat while the playback source is
     * Opus only counts as liveness and returns false. A heartbeat never changes the source. Other BPCM audio goes
     * through [admitAudioLocked] by its seq; false when it is a stale frame of the other kind.
     */
    fun onRxBpcm(heartbeat: Boolean, nowMs: Long, seq: Long): Boolean {
        val admission = synchronized(rxLock) {
            if (closed) return false
            if (heartbeat) {
                if (rxSource != VoiceV4RxSource.OPUS) return true
                heartbeatLivenessMs = nowMs
                return false
            }
            admitAudioLocked(VoiceV4RxSource.BPCM, seq)
        }
        admission.failed?.let { failAudio(it, nowMs) }
        return admission.admitted
    }

    /**
     * Source by CVC2 seq (addendum-rx-tx-decouple-2, item 1). The source is the kind of the non-heartbeat audio frame
     * with the highest seq; [rxSourceSeq] is that seq.
     *  - A frame of the current kind joins its buffer and raises [rxSourceSeq] if its seq is higher.
     *  - A frame of the other kind with a seq above [rxSourceSeq] switches the source. Switching to BPCM empties the
     *    Opus playout buffer (8 blocks of 60 ms, drained now). Switching to Opus is followed by the media's reset of
     *    the PCM reorder buffer.
     *  - A frame of the other kind with a seq at or below [rxSourceSeq] was sent before the switch and arrived late:
     *    it is dropped and counted; the source and the buffers are unchanged.
     * Not admitted when the frame must be dropped.
     */
    private fun admitAudioLocked(kind: VoiceV4RxSource, seq: Long): Admission {
        if (rxSource == VoiceV4RxSource.NONE) {
            rxSource = kind
            rxSourceSeq = seq
            return Admission(true)
        }
        if (kind == rxSource) {
            if (seq > rxSourceSeq) rxSourceSeq = seq
            return Admission(true)
        }
        if (seq <= rxSourceSeq) {
            staleSourceDrops++
            return Admission(false)
        }
        val failed = if (kind == VoiceV4RxSource.BPCM) drainOpusLocked() else null
        rxSource = kind
        rxSourceSeq = seq
        return Admission(true, failed)
    }

    /** Returns the audio object when it failed, else null. */
    private fun drainOpusLocked(): VoiceV4AudioObject? {
        val obj = audio ?: return null
        repeat(CAPACITY_BLOCKS) {
            if (runCatching { obj.pull(FRAME_48K) }.isFailure) return obj
        }
        return null
    }

    /**
     * One 60 ms playout block as 16 kHz little-endian PCM16, or null when the playback source is not Opus. The object is
     * pulled on every tick, so while the PCM path carries the audio the Opus buffer stays empty.
     */
    fun pullPcm16k(nowMs: Long): ByteArray? {
        var failed: VoiceV4AudioObject? = null
        val block = synchronized(rxLock) {
            if (closed) return null
            val obj = audio ?: return null
            val wide = runCatching { obj.pull(FRAME_48K) }.getOrNull()
            if (wide == null) {
                failed = obj
                null
            } else if (rxSource != VoiceV4RxSource.OPUS) {
                null
            } else {
                val narrow = playout.down(wide)
                val buffer = ByteBuffer.allocate(narrow.size * 2).order(ByteOrder.LITTLE_ENDIAN)
                narrow.forEach { buffer.putShort(it) }
                buffer.array()
            }
        }
        failed?.let { failAudio(it, nowMs) }
        return block
    }

    fun close() {
        synchronized(txLock) {
            synchronized(rxLock) {
                synchronized(capsLock) {
                    if (closed) return
                    closed = true
                    releaseAudioLocked()
                    outCaps.clear()
                    accumCount = 0
                }
            }
        }
    }

    /** Holds [capsLock]. */
    private fun activeLocked(): Boolean =
        !closed && audio != null && caps.audioCodecForNextFrame() == "opus"

    /**
     * Local Opus failure: close the object, re-declare without opus once, stay on BPCM. Called with none of the three
     * locks held. A second report for the same object does nothing.
     */
    private fun failAudio(failed: VoiceV4AudioObject, nowMs: Long) {
        synchronized(txLock) {
            synchronized(rxLock) {
                synchronized(capsLock) {
                    if (closed || audio !== failed) return
                    releaseAudioLocked()
                    accumCount = 0
                    outCaps.addLast(bytes(caps.onLocalOpusFailure(nowMs)))
                }
            }
        }
    }

    /** Holds all three locks: keeps the recovery counts, then closes the object. */
    private fun releaseAudioLocked() {
        val obj = audio ?: return
        runCatching { recovery = obj.recoveryCounts() }
        runCatching { obj.close() }
        audio = null
    }

    private fun bytes(obj: JSONObject): ByteArray = obj.toString().toByteArray(Charsets.UTF_8)

    private class Admission(val admitted: Boolean, val failed: VoiceV4AudioObject? = null)

    companion object {
        const val FRAME_16K: Int = 960
        const val FRAME_48K: Int = 2880
        const val FRAME_MS: Long = 60L

        /** Opus playout capacity (480 ms) in 60 ms blocks. */
        private const val CAPACITY_BLOCKS: Int = 8

        /** A gap this long between two BOPU frames counts as an interruption. */
        const val GAP_MS: Long = 300L

        /** Production audio object: one SDK pipe per call, with the same wall-clock milliseconds as the timeline. */
        fun sdkFactory(): () -> VoiceV4AudioObject? = {
            runCatching {
                SdkOpusAudioObject(OpusAudioPipe(BeamioOpusCodec()) { System.currentTimeMillis() })
            }.getOrNull()
        }

        /** Kind 2 payload is a caps object only when it is JSON of type voice_media_caps_v1. */
        fun isCapsFrame(payload: ByteArray): Boolean {
            if (payload.isEmpty() || payload[0] != '{'.code.toByte()) return false
            val obj = runCatching { JSONObject(String(payload, Charsets.UTF_8)) }.getOrNull() ?: return false
            return obj.optString("type") == MediaCaps.TYPE
        }
    }
}
