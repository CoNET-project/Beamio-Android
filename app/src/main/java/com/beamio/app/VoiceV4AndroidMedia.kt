package com.beamio.app

import android.annotation.SuppressLint
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.SystemClock
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Android device boundary for the PWA's BPCM and BJPG media payloads. */
internal class VoiceV4AndroidMedia(
    private val runtime: VoiceV4CallRuntime,
    private val onVideo: (android.graphics.Bitmap?) -> Unit,
) {
    private val closed = AtomicBoolean(false)
    private val captureStarted = AtomicBoolean(false)
    private val outgoingAudio = ArrayBlockingQueue<ByteArray>(2)
    private val incomingAudio = ArrayBlockingQueue<ByteArray>(4)
    private val outgoingVideo = ArrayBlockingQueue<ByteArray>(1)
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
        thread("play", ::play)
        thread("tx-audio") {
            pump(outgoingAudio, 0)
        }
        thread("tx-video") {
            pump(outgoingVideo, 1)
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
                    val samples = if (muted) ByteArray(320) else pcm.copyOf(count and -2)
                    offerLatest(outgoingAudio, ByteBuffer.allocate(8 + samples.size).order(ByteOrder.LITTLE_ENDIAN)
                        .put(byteArrayOf(66, 80, 67, 77)).putInt(RATE).put(samples).array())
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

    fun receive(kind: Int, payload: ByteArray, seq: Long) {
        if (closed.get()) return
        when (kind) {
            0 -> {
                pcm(payload)?.let { rxReorder.accept(seq, it) }
                syncReorderTimer()
            }
            1 -> {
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

    fun close() {
        if (!closed.compareAndSet(false, true)) return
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
            if (!closed.get()) runtime.sendMedia(kind, packet, System.currentTimeMillis())
        }
    }

    private fun thread(name: String, block: () -> Unit) {
        Thread({ runCatching(block) }, "voice-v4-$name").apply { isDaemon = true }.start()
    }

    private fun offerLatest(queue: ArrayBlockingQueue<ByteArray>, packet: ByteArray) {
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
