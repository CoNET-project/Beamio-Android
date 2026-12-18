package com.beamio.app

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.SystemClock
import network.conet.chat.media.Bv01VideoReceiver
import network.conet.chat.media.Bv01VideoSender
import network.conet.chat.media.MediaFrameKind
import network.conet.chat.media.MediaKind
import network.conet.chat.media.VideoAccept
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Sends one CVC2 media or caps frame for this call. [VoiceV4CallRuntime] implements it. */
internal fun interface VoiceV4MediaSender {
    fun sendMedia(kind: Int, payload: ByteArray, nowMs: Long, captureMs: Long): Boolean
}

/** Android device boundary for the PWA's BPCM and BJPG media payloads, and the Opus path when caps agree. */
internal class VoiceV4AndroidMedia(
    private val runtime: VoiceV4MediaSender,
    private val link: VoiceV4OpusLink,
    private val onVideo: (android.graphics.Bitmap?) -> Unit,
) {
    private val closed = AtomicBoolean(false)
    private val captureStarted = AtomicBoolean(false)
    private val outgoingAudio = ArrayBlockingQueue<VoiceV4TimedFrame>(2)
    private val incomingAudio = ArrayBlockingQueue<ByteArray>(4)
    private val outgoingVideo = ArrayBlockingQueue<ByteArray>(1)
    /** BV01 frames, whole: a frame is queued or dropped as a unit, and its packets go out in order. */
    private val bvFrames = VoiceV4WholeFrameQueue<List<ByteArray>>()
    private var bvSender: Bv01VideoSender? = null
    private var bvDropPending = false
    private val bvReceiver = Bv01VideoReceiver(
        link.callId, link.sessionId, link.localEoa,
        onControl = { obj -> offerLatest(outgoingCaps, obj.toString().toByteArray(Charsets.UTF_8)) },
        onPicture = { picture ->
            onVideo(Bitmap.createBitmap(picture.argb, picture.width, picture.height, Bitmap.Config.ARGB_8888))
        },
    )
    private val outgoingCaps = ArrayBlockingQueue<ByteArray>(8)
    private var frameId = 0
    private val devices = Any()
    private val reorderLock = Any()
    private val reorderExecutor = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "voice-v4-rx-reorder").apply { isDaemon = true }
    }
    private val rxReorder = VoiceV4AudioReorderQueue(::enqueueReleasedAudio)
    private var reorderTask: ScheduledFuture<*>? = null
    private var recorder: AudioRecord? = null
    private var track: AudioTrack? = null

    fun start() {
        link.activate(System.currentTimeMillis())
        scheduleTicks()
        thread("play", ::play)
        thread("tx-audio") {
            pumpAudio()
        }
        thread("tx-video") {
            pump(outgoingVideo, 1)
        }
        thread("tx-bv01") {
            pumpBv01()
        }
        thread("tx-caps") {
            pump(outgoingCaps, 2)
        }
        capture()
    }

    @SuppressLint("MissingPermission")
    fun capture() {
        if (closed.get() || !captureStarted.compareAndSet(false, true)) return
        thread("mic") {
            var record: AudioRecord? = null
            try {
                val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                if (min <= 0) return@thread
                record = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, maxOf(min, PCM_BYTES * 2))
                synchronized(devices) {
                    if (record.state != AudioRecord.STATE_INITIALIZED || closed.get()) return@thread
                    recorder = record
                    record.startRecording()
                }
                val pcm = ByteArray(PCM_BYTES)
                var lastMutedAt = 0L
                while (!closed.get()) {
                    val count = record.read(pcm, 0, pcm.size, AudioRecord.READ_BLOCKING)
                    if (count <= 0) break
                    val now = SystemClock.elapsedRealtime()
                    val muted = InCallScreenModel.isMuted()
                    if (muted && now - lastMutedAt < 1_000L) continue
                    if (muted) lastMutedAt = now
                    if (!muted && link.opusActive()) {
                        val n = count and -2
                        val shorts = ShortArray(n / 2)
                        ByteBuffer.wrap(pcm, 0, n).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(shorts)
                        // Failure fallback uses wall-clock time (caps at); not the elapsed-realtime capture clock.
                        link.feedCapture(shorts, shorts.size, System.currentTimeMillis()).forEach { offerLatest(outgoingAudio, it) }
                        continue
                    }
                    val samples = if (muted) ByteArray(320) else pcm.copyOf(count and -2)
                    offerLatest(outgoingAudio, VoiceV4TimedFrame(-1L, ByteBuffer.allocate(8 + samples.size).order(ByteOrder.LITTLE_ENDIAN)
                        .put(byteArrayOf(66, 80, 67, 77)).putInt(RATE).put(samples).array()))
                }
            } finally {
                synchronized(devices) {
                    recorder = null
                    record?.let { runCatching { it.stop() }; it.release() }
                }
                captureStarted.set(false)
            }
        }
    }

    fun receive(kind: Int, payload: ByteArray, seq: Long, captureMs: Long = 0L) {
        if (closed.get()) return
        when (kind) {
            0 -> {
                when (MediaFrameKind.classify(payload)) {
                    // BOPU goes to the Opus object only, never to the PCM reorder path. Its sequence number is consumed
                    // here so the PCM gate does not wait for it. A switch to Opus clears the PCM path (source rule).
                    MediaKind.BOPU -> {
                        val before = link.rxSource()
                        link.receiveOpus(captureMs, payload, System.currentTimeMillis(), seq)
                        if (before != VoiceV4RxSource.OPUS && link.rxSource() == VoiceV4RxSource.OPUS) rxReorder.reset()
                        rxReorder.markNonAudio(seq)
                        syncReorderTimer()
                        return
                    }
                    // BPCM is played unless it is a mute heartbeat while the source is Opus (liveness only, not played).
                    MediaKind.BPCM -> if (!link.onRxBpcm(isMuteHeartbeat(payload), System.currentTimeMillis(), seq)) {
                        rxReorder.markNonAudio(seq)
                        syncReorderTimer()
                        return
                    }
                    else -> Unit
                }
                pcm(payload)?.let { rxReorder.accept(seq, it) }
                syncReorderTimer()
            }
            2 -> {
                val obj = runCatching { JSONObject(String(payload, Charsets.UTF_8)) }.getOrNull() ?: return
                if (isVoiceV4PliType(obj.optString("type"))) {
                    // The peer lost a reference: the sender answers with a keyframe, limited to one per second inside the SDK.
                    synchronized(this) { bvSender?.requestKeyframe(System.currentTimeMillis()) }
                    return
                }
                link.onRemoteCaps(obj, System.currentTimeMillis())
            }
            1 -> {
                // BV01 first: CONSUMED and REJECTED end here; PASSTHROUGH falls through to the BJPG and BJP2 path.
                when (bvReceiver.accept(VoiceV4Bv01.PEER_DIRECTION, System.currentTimeMillis(), payload)) {
                    VideoAccept.CONSUMED, VideoAccept.REJECTED -> return
                    VideoAccept.PASSTHROUGH -> Unit
                }
                val offset = when {
                    payload.hasMagic("BJPG") -> 12
                    payload.hasMagic("BJP2") -> 20
                    else -> return
                }
                if (payload.size <= offset) return
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(payload, offset, payload.size - offset, bounds)
                if (bounds.outWidth !in 1..1024 || bounds.outHeight !in 1..1024) return
                BitmapFactory.decodeByteArray(payload, offset, payload.size - offset)?.let(onVideo)
            }
        }
    }

    fun markControlSeq(seq: Long) {
        if (closed.get()) return
        rxReorder.markNonAudio(seq)
        syncReorderTimer()
    }

    private fun enqueueReleasedAudio(frames: List<Pair<Long, ByteArray>>) {
        frames.forEach { (_, pcm) -> if (!closed.get()) offerLatest(incomingAudio, pcm) }
    }

    private fun syncReorderTimer() {
        synchronized(reorderLock) {
            if (closed.get() || reorderExecutor.isShutdown) return
            reorderTask?.cancel(false)
            reorderTask = null
            val deadline = rxReorder.nextHoldDeadlineMs() ?: return
            val delay = maxOf(0L, deadline - System.nanoTime() / 1_000_000L)
            reorderTask = reorderExecutor.schedule({
                rxReorder.onHoldTimeout()
                syncReorderTimer()
            }, delay, TimeUnit.MILLISECONDS)
        }
    }

    @Synchronized fun video(jpeg: ByteArray, width: Int, height: Int): Boolean {
        if (closed.get() || jpeg.size !in 1..8892 || width !in 1..1024 || height !in 1..1024) return false
        val payload = ByteBuffer.allocate(12 + jpeg.size).order(ByteOrder.LITTLE_ENDIAN)
            .put(byteArrayOf(66, 74, 80, 71)).putShort(width.toShort()).putShort(height.toShort())
            .putInt(++frameId).put(jpeg).array()
        offerLatest(outgoingVideo, payload)
        return true
    }

    /** True when the negotiated video codec is H.264 and the camera may hand over NV21 frames. */
    fun bv01Wanted(): Boolean = !closed.get() && link.videoSendCodec() == VoiceV4Bv01.CAPS_H264

    /**
     * One camera frame as NV21 for the BV01 sender. Returns false when H.264 is not agreed. The frame's packets are
     * queued whole; when the single slot is busy the whole frame is dropped and the sender downgrades and forces a
     * keyframe after the call returns, never from inside its own callback.
     */
    @Synchronized fun sendBv01Frame(nv21: ByteArray, width: Int, height: Int, captureMs: Long): Boolean {
        if (!bv01Wanted()) return false
        val sender = bvSender ?: Bv01VideoSender(
            codec = VoiceV4Bv01.CODEC_H264, fps = 15, bitrateBps = 400_000, maxEdge = VoiceV4Bv01.MAX_EDGE,
            onFrame = { packets, _, _, _ -> if (!bvFrames.offer(packets)) bvDropPending = true },
        ).also { bvSender = it }
        sender.submitNv21(nv21, width, height, captureMs)
        if (bvDropPending) {
            bvDropPending = false
            sender.reportBacklog()
        }
        return true
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        // Revoke the Opus object first: late callbacks return nothing after this point.
        link.close()
        synchronized(this) {
            bvSender?.release()
            bvSender = null
        }
        bvReceiver.release()
        bvFrames.clear()
        synchronized(devices) {
            runCatching { recorder?.stop() }
            track?.let { player ->
                runCatching { player.pause() }
                runCatching { player.flush() }
                runCatching { player.stop() }
            }
        }
        synchronized(reorderLock) {
            reorderTask?.cancel(false)
            reorderTask = null
            rxReorder.reset()
        }
        reorderExecutor.shutdownNow()
        outgoingAudio.clear()
        incomingAudio.clear()
        outgoingVideo.clear()
        onVideo(null)
    }

    private fun scheduleTicks() {
        runCatching {
            reorderExecutor.scheduleAtFixedRate({ runCatching { capsTick() } }, 0L, 50L, TimeUnit.MILLISECONDS)
            reorderExecutor.scheduleAtFixedRate({ runCatching { playoutTick() } }, 60L, 60L, TimeUnit.MILLISECONDS)
        }
    }

    private fun capsTick() {
        if (closed.get()) return
        link.takeCapsFrames(System.currentTimeMillis()).forEach { offerLatest(outgoingCaps, it) }
        bvReceiver.tick(System.currentTimeMillis())
    }

    private fun playoutTick() {
        if (closed.get()) return
        link.pullPcm16k(System.currentTimeMillis())?.let { offerLatest(incomingAudio, it) }
    }

    private fun play() {
        val min = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (min <= 0) return
        val player = AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setTransferMode(AudioTrack.MODE_STREAM).setBufferSizeInBytes(maxOf(min, PCM_BYTES * 2)).build()
        try {
            synchronized(devices) {
                if (closed.get() || player.state != AudioTrack.STATE_INITIALIZED) return
                track = player
                player.play()
            }
            while (!closed.get()) {
                val next = incomingAudio.poll(200, TimeUnit.MILLISECONDS) ?: continue
                synchronized(devices) {
                    if (!closed.get()) player.write(next, 0, next.size, AudioTrack.WRITE_NON_BLOCKING)
                }
            }
        } finally {
            synchronized(devices) {
                track = null
                runCatching { player.stop() }
                player.release()
            }
        }
    }

    private fun pump(queue: ArrayBlockingQueue<ByteArray>, kind: Int) {
        while (!closed.get()) {
            val packet = queue.poll(200, TimeUnit.MILLISECONDS) ?: continue
            if (!closed.get()) System.currentTimeMillis().let { runtime.sendMedia(kind, packet, it, it) }
        }
    }

    private fun pumpBv01() {
        while (!closed.get()) {
            val frame = bvFrames.poll(200L) ?: continue
            sendVoiceV4WholeFrame(frame, { closed.get() }) { packet ->
                System.currentTimeMillis().let { runtime.sendMedia(1, packet, it, it) }
            }
        }
    }

    private fun pumpAudio() {
        while (!closed.get()) {
            val frame = outgoingAudio.poll(200, TimeUnit.MILLISECONDS) ?: continue
            if (!closed.get()) {
                val now = System.currentTimeMillis()
                // BOPU frames carry their own captureMs; BPCM frames (captureMs -1) keep the send time.
                runtime.sendMedia(0, frame.container, now, if (frame.captureMs >= 0L) frame.captureMs else now)
            }
        }
    }

    private fun thread(name: String, block: () -> Unit) {
        Thread({ runCatching(block) }, "voice-v4-$name").apply { isDaemon = true }.start()
    }

    private fun <T> offerLatest(queue: ArrayBlockingQueue<T>, packet: T) {
        if (!queue.offer(packet)) {
            queue.poll()
            queue.offer(packet)
        }
    }

    companion object {
        private const val RATE = 16_000
        private const val PCM_BYTES = RATE * 2 * 80 / 1_000

        private fun ByteArray.hasMagic(magic: String): Boolean =
            size >= magic.length && magic.indices.all { this[it] == magic[it].code.toByte() }

        /**
         * The receiver's mute heartbeat shape (r5c, addendum-heartbeat-shape-r2): a BPCM frame that starts with the
         * "BPCM" magic, has a total length of 10 to 648 bytes (8-byte header, then 1 to 320 16-bit samples), an even
         * length, and only zero bytes after the header. The web sender sends 10 bytes, Android 328 bytes and the iOS
         * host 648 bytes. Real BPCM audio is 2560 bytes (80 ms), so it never falls in this range.
         */
        internal fun isMuteHeartbeat(payload: ByteArray): Boolean =
            payload.hasMagic("BPCM") && payload.size in 10..648 && payload.size % 2 == 0 &&
                (8 until payload.size).all { payload[it] == 0.toByte() }

        internal fun pcm(payload: ByteArray): ByteArray? {
            val tagged = payload.hasMagic("BPCM")
            val offset = if (tagged) 8 else 0
            if ((payload.size - offset) !in 4..8904 || (payload.size - offset) % 2 != 0 ||
                payload.hasMagic("BJPG") || payload.hasMagic("BJP2")) return null
            if (!tagged) return payload
            val buffer = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
            val rate = buffer.getInt(4)
            if (rate !in 8_000..48_000) return null
            if (rate == RATE) return payload.copyOfRange(offset, payload.size)
            val count = (payload.size - offset) / 2
            val resampled = ByteBuffer.allocate(count * RATE / rate * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until resampled.capacity() / 2) {
                resampled.putShort(buffer.getShort(offset + (i * rate / RATE) * 2))
            }
            return resampled.array()
        }
    }
}

/** Production V4 audio sequence gate; keeps tests on the same accept/marker/timeout path as playback. */
internal class VoiceV4AudioReorderQueue(
    private val onReleased: (List<Pair<Long, ByteArray>>) -> Unit,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private val lock = Any()
    private val buffer = BeamioVoiceRxReorderBuffer()

    fun accept(seq: Long, pcm: ByteArray) {
        val released = synchronized(lock) { buffer.accept(seq, pcm, clockMs()) }
        if (released.isNotEmpty()) onReleased(released)
    }

    fun markNonAudio(seq: Long) {
        val released = synchronized(lock) { buffer.markNonAudio(seq, clockMs()) }
        if (released.isNotEmpty()) onReleased(released)
    }

    fun onHoldTimeout() {
        val released = synchronized(lock) { buffer.onHoldTimeout(clockMs()) }
        if (released.isNotEmpty()) onReleased(released)
    }

    fun nextHoldDeadlineMs(): Long? = synchronized(lock) { buffer.nextHoldDeadlineMs() }
    fun reset() = synchronized(lock) { buffer.reset() }
}
