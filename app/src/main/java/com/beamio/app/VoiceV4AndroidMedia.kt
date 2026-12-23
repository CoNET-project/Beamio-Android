package com.beamio.app

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.os.Build
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Process
import android.os.SystemClock
import android.util.Log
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

    /**
     * R1: frames the media on the calling thread (the sequence number is taken there) and returns the seal-and-send action.
     * The default is a deferred send; [VoiceV4CallRuntime] overrides it with the real framing.
     */
    fun prepareMedia(kind: Int, payload: ByteArray, captureMs: Long): (() -> Boolean)? =
        { sendMedia(kind, payload, captureMs, captureMs) }
}

/** Counts of one call's playout path. */
internal data class VoiceV4PlayoutStats(val interrupt: Int, val evict: Int)

/** Count tiers of the hangup summary: one fixed word per range. */
internal enum class VoiceV4CountTier { NONE, FEW, MANY, HEAVY }

/** none: 0 and below; few: 1 to 9; many: 10 to 99; heavy: 100 and above. */
internal fun voiceV4CountTier(n: Int): VoiceV4CountTier = when {
    n <= 0 -> VoiceV4CountTier.NONE
    n < 10 -> VoiceV4CountTier.FEW
    n < 100 -> VoiceV4CountTier.MANY
    else -> VoiceV4CountTier.HEAVY
}

/** Android device boundary for the PWA's BPCM and BJPG media payloads, and the Opus path when caps agree. */
internal class VoiceV4AndroidMedia(
    private val runtime: VoiceV4MediaSender,
    private val link: VoiceV4OpusLink,
    /** V10: the peer's camera state from its enable/disable control (true = on), applied with the same stale rule as iOS. */
    private val onPeerVideo: (Boolean) -> Unit = {},
    private val onVideo: (android.graphics.Bitmap?) -> Unit,
) {
    /** H44: every peer video control and picture passes through this gate before it reaches the screen. */
    private val peerVideo = VoiceV4PeerVideo<android.graphics.Bitmap>(onPeerVideo, onVideo)
    /** H44: set when the peer turns its camera off; the BV01 worker then drops the decoder before its next packet. */
    private val bvResetWanted = AtomicBoolean(false)
    /** H44: this side's camera controls and video packet times. */
    private val localVideo = VoiceV4LocalVideo(System::currentTimeMillis, ::laterVideoControl, ::sendVideoControl)
    private val closed = AtomicBoolean(false)
    private val captureStarted = AtomicBoolean(false)
    private val outgoingAudio = ArrayBlockingQueue<VoiceV4TimedFrame>(2)
    /** Released BPCM waiting for the playout thread; bounded by duration, every drop counted. */
    private val incomingAudio = VoiceV4PlayoutBacklog()
    private val playoutPacer = VoiceV4PlayoutPacer(
        backlog = incomingAudio,
        opusActive = { link.rxSource() == VoiceV4RxSource.OPUS },
        pullOpus = { link.pullPcm16k(System.currentTimeMillis()) },
        isClosed = { closed.get() },
    )
    private val outgoingVideo = ArrayBlockingQueue<ByteArray>(1)
    /** BV01 frames, whole: a frame is queued or dropped as a unit, and its packets go out in order. */
    private val bvFrames = VoiceV4WholeFrameQueue<List<ByteArray>>(BV01_PACKET_SLOTS)
    /** V5: four packet slots are reserved before a BV01 frame is encoded and returned after it is sent or dropped. */
    private val bvSlots = VoiceV4SlotLedger(BV01_PACKET_SLOTS)
    /** P5: the four-slot reservation of one BV01 frame (see VoiceV4VideoHold); touched only on the encode thread. */
    private val bvHold = VoiceV4VideoHold(bvSlots, BV01_PACKET_SLOTS)
    /** Q1: owns the BV01 sender on one thread of its own; an encode failure discards it and the next frame builds a new one. */
    private val bvEncode = VoiceV4VideoEncodeWorker<Bv01VideoSender>(
        create = {
            Bv01VideoSender(
                codec = VoiceV4Bv01.CODEC_H264, fps = 15, bitrateBps = 400_000, maxEdge = VoiceV4Bv01.MAX_EDGE,
                onFrame = { packets, _, _, _ -> bvHold.unit(packets) { !closed.get() && bvFrames.offer(it) } },
            )
        },
        release = { it.release() },
        requestKeyframe = { it.requestKeyframe(System.currentTimeMillis()) },
        reserve = { bvHold.reserve() },
        finish = { bvHold.finish() },
        onFailure = { Log.i("BeamioVoiceCall", "voiceV4 enum videoEncode result=failed") },
        // Default priority: below capture, playout and the send pumps.
        executor = Executors.newSingleThreadExecutor { task ->
            Thread({
                prioritize(Process.THREAD_PRIORITY_DEFAULT)
                task.run()
            }, "voice-v4-tx-bv01-encode").apply { isDaemon = true }
        },
    )
    /** R2: BV01 packets of one frame are sent concurrently on this pool; the four slots bound the work. */
    private val videoSendPool = Executors.newFixedThreadPool(4) { task ->
        Thread(task, "voice-v4-tx-bv01-send").apply { isDaemon = true }
    }
    /** R1: eight in-flight audio sends; a frame with no free slot is dropped before any sequence number is taken. */
    private val audioSlots = VoiceV4SlotLedger(8)
    private val audioSendPool = Executors.newFixedThreadPool(8) { task ->
        Thread(task, "voice-v4-tx-audio-send").apply { isDaemon = true }
    }
    /** BPCM wire frame: "BPCM", sample rate (little endian), samples. */
    private fun bpcmFrame(samples: ByteArray): ByteArray =
        ByteBuffer.allocate(8 + samples.size).order(ByteOrder.LITTLE_ENDIAN)
            .put(byteArrayOf(66, 80, 67, 77)).putInt(RATE).put(samples).array()

    /** A1: speech effects attached to the call's recorder, released on close. */
    private val effects = ArrayList<android.media.audiofx.AudioEffect>()
    private val bvReceiver = Bv01VideoReceiver(
        link.callId, link.sessionId, link.localEoa,
        onControl = { obj -> offerLatest(outgoingCaps, obj.toString().toByteArray(Charsets.UTF_8)) },
        // P3: no picture is made or delivered once the call is closed.
        onPicture = { picture ->
            if (!rxGuard.isClosed()) {
                rxGuard.picture(Bitmap.createBitmap(picture.argb, picture.width, picture.height, Bitmap.Config.ARGB_8888))
            }
        },
    )
    /** P3: the receive guard; decoded pictures reach the screen only through it, and only while the call is open. */
    private val rxGuard = VoiceV4RxGuard<Bitmap> { bitmap -> peerVideo.show(bitmap) }
    /** R5c: BV01 accept, tick and release run on this one serial worker; the caller never waits on decode. */
    private val bvRx = VoiceV4SerialQueue(
        capacity = BV01_RX_QUEUE_CAPACITY,
        onOverflow = { requestPeerKeyframe() },
        executor = Executors.newSingleThreadExecutor { task -> Thread(task, "voice-v4-rx-bv01").apply { isDaemon = true } },
    )
    private val outgoingCaps = ArrayBlockingQueue<ByteArray>(8)
    /** P4: BJPG and control frames share one bounded pool; each kind has two slots. BJPG may drop; control waits in its queue. */
    private val mediaSendPool = Executors.newFixedThreadPool(4) { task ->
        Thread(task, "voice-v4-tx-media").apply { isDaemon = true }
    }
    private val videoSlots = VoiceV4SlotLedger(2)
    private val capsSlots = VoiceV4SlotLedger(2)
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
        // Fixed enum only (SEAM §4): whether the SDK audio object came up at all.
        if (link.stats().opusInitOk) {
            Log.i("BeamioVoiceCall", "voiceV4 enum opusInit result=ok")
        } else {
            Log.i("BeamioVoiceCall", "voiceV4 enum opusInit result=fail")
        }
        link.activate(System.currentTimeMillis())
        scheduleTicks()
        thread("play", ::play)
        thread("tx-audio") {
            prioritize(Process.THREAD_PRIORITY_MORE_FAVORABLE)
            pumpAudio()
        }
        thread("tx-video") {
            prioritize(Process.THREAD_PRIORITY_MORE_FAVORABLE)
            pumpVideo()
        }
        thread("tx-bv01") {
            prioritize(Process.THREAD_PRIORITY_MORE_FAVORABLE)
            pumpBv01()
        }
        thread("tx-caps") {
            prioritize(Process.THREAD_PRIORITY_MORE_FAVORABLE)
            VoiceV4Uplink.pumpWaiting(outgoingCaps, capsSlots, mediaSendPool, { !closed.get() }) { packet ->
                runtime.prepareMedia(2, packet, System.currentTimeMillis())?.let { send -> { if (!closed.get()) send() } }
            }
        }
        capture()
    }

    @SuppressLint("MissingPermission")
    fun capture() {
        if (closed.get() || !captureStarted.compareAndSet(false, true)) return
        thread("mic") {
            prioritize(Process.THREAD_PRIORITY_AUDIO)
            var record: AudioRecord? = null
            try {
                val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                if (min <= 0) return@thread
                record = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, maxOf(min, PCM_BYTES * 2))
                synchronized(devices) {
                    if (record.state != AudioRecord.STATE_INITIALIZED || closed.get()) return@thread
                    recorder = record
                    attachSpeechEffects(record.audioSessionId)
                    record.startRecording()
                }
                // R3: 20 ms blocks (640 bytes). Opus takes each block; BPCM accumulates to a 160 ms packet.
                val pcm = ByteArray(CAPTURE_BLOCK_BYTES)
                val bpcm = java.io.ByteArrayOutputStream()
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
                    if (muted) {
                        // Silence clears what was accumulated; the heartbeat is the iOS shape: 640 zero bytes, 648 in all.
                        bpcm.reset()
                        offerLatest(outgoingAudio, VoiceV4TimedFrame(-1L, bpcmFrame(ByteArray(640))))
                        continue
                    }
                    bpcm.write(pcm, 0, count and -2)
                    while (bpcm.size() >= PCM_BYTES) {
                        val all = bpcm.toByteArray()
                        bpcm.reset()
                        bpcm.write(all, PCM_BYTES, all.size - PCM_BYTES)
                        offerLatest(outgoingAudio, VoiceV4TimedFrame(-1L, bpcmFrame(all.copyOf(PCM_BYTES))))
                    }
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
                    bvEncode.peerKeyframe()
                    return
                }
                // V10: the peer's enable/disable control sets its video state at once (and allows rotation); no picture is added.
                val peerVideoOn = when (obj.optString("type")) {
                    "voice_video_enable_v1" -> true
                    "voice_video_disable_v1" -> false
                    else -> null
                }
                if (peerVideoOn != null && peerVideo.control(peerVideoOn, obj.optLong("at", 0L))) bvResetWanted.set(true)
                link.onRemoteCaps(obj, System.currentTimeMillis())
                // The negotiated codec, logged when it changes (Opus needs both caps): fixed enums only.
                val codecNow = if (link.opusActive()) 1 else 0
                if (codecLogged.getAndSet(codecNow) != codecNow) {
                    if (codecNow == 1) {
                        Log.i("BeamioVoiceCall", "voiceV4 enum codecChange codec=opus")
                    } else {
                        Log.i("BeamioVoiceCall", "voiceV4 enum codecChange codec=bpcm")
                    }
                    when (link.rxSource()) {
                        VoiceV4RxSource.NONE -> Log.i("BeamioVoiceCall", "voiceV4 enum codecChange rxSource=none")
                        VoiceV4RxSource.OPUS -> Log.i("BeamioVoiceCall", "voiceV4 enum codecChange rxSource=opus")
                        VoiceV4RxSource.BPCM -> Log.i("BeamioVoiceCall", "voiceV4 enum codecChange rxSource=bpcm")
                    }
                }
            }
            1 -> {
                // BV01 (magic checked before queuing) goes to the serial worker and ends here; other payloads fall through
                // to the BJPG and BJP2 path, as the SDK's PASSTHROUGH does.
                if (payload.hasMagic("BV01")) {
                    if (!peerVideo.admit(captureMs)) return
                    bvRx.submit {
                        rxGuard.run {
                            // H44: the camera may have gone off while this packet waited.
                            if (peerVideo.wanted(captureMs)) {
                                // Pictures still inside the decoder from before the "off" must not come out after it.
                                if (bvResetWanted.compareAndSet(true, false)) bvReceiver.release()
                                bvReceiver.accept(VoiceV4Bv01.PEER_DIRECTION, System.currentTimeMillis(), payload)
                            }
                        }
                    }
                    return
                }
                val offset = when {
                    payload.hasMagic("BJPG") -> 12
                    payload.hasMagic("BJP2") -> 20
                    else -> return
                }
                if (payload.size <= offset || !peerVideo.admit(captureMs)) return
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(payload, offset, payload.size - offset, bounds)
                if (bounds.outWidth !in 1..1024 || bounds.outHeight !in 1..1024) return
                BitmapFactory.decodeByteArray(payload, offset, payload.size - offset)?.let { peerVideo.show(it, captureMs) }
            }
        }
    }

    fun markControlSeq(seq: Long) {
        if (closed.get()) return
        rxReorder.markNonAudio(seq)
        syncReorderTimer()
    }

    private fun enqueueReleasedAudio(frames: List<Pair<Long, ByteArray>>) {
        frames.forEach { (_, pcm) -> if (!closed.get()) incomingAudio.offer(pcm) }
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

    /** H44: tells the peer that this side's camera went on or off. */
    fun setLocalVideo(on: Boolean) {
        if (closed.get()) return
        if (on) {
            // The first picture after the camera returns is a keyframe: the peer may have dropped its decoder.
            bvEncode.noteLost()
            localVideo.on()
        } else {
            localVideo.off()
            outgoingVideo.clear()
        }
    }

    private fun sendVideoControl(enable: Boolean, at: Long) {
        val frame = if (enable) {
            val v = if (link.videoSendCodec() == VoiceV4Bv01.CAPS_H264) 3 else 2
            VoiceV4MediaControl.enable(link.callId, link.sessionId, link.localEoa, at, v)
        } else {
            VoiceV4MediaControl.disable(link.callId, link.sessionId, link.localEoa, at)
        }
        offerLatest(outgoingCaps, frame.toString().toByteArray(Charsets.UTF_8))
    }

    /** Repeats of "camera off" run on the call's scheduler, which [close] shuts down. */
    private fun laterVideoControl(delayMs: Long, action: () -> Unit) {
        runCatching { reorderExecutor.schedule({ runCatching(action) }, delayMs, TimeUnit.MILLISECONDS) }
    }

    @Synchronized fun video(jpeg: ByteArray, width: Int, height: Int): Boolean {
        if (closed.get() || localVideo.isOff() || jpeg.size !in 1..8892 || width !in 1..1024 || height !in 1..1024) return false
        val payload = ByteBuffer.allocate(12 + jpeg.size).order(ByteOrder.LITTLE_ENDIAN)
            .put(byteArrayOf(66, 74, 80, 71)).putShort(width.toShort()).putShort(height.toShort())
            .putInt(++frameId).put(jpeg).array()
        offerLatest(outgoingVideo, payload)
        return true
    }

    /** True when the negotiated video codec is H.264 and the camera may hand over NV21 frames. */
    fun bv01Wanted(): Boolean = !closed.get() && link.videoSendCodec() == VoiceV4Bv01.CAPS_H264

    /**
     * One camera frame as NV21 for the BV01 sender. Returns false when H.264 is not agreed. The encode thread takes over [nv21];
     * the caller must not write to it again. This returns at once: a frame that finds another one waiting, or no four free slots,
     * is dropped before encoding and still counts as handled, so the caller does not fall back to JPEG for it.
     */
    fun sendBv01Frame(nv21: ByteArray, width: Int, height: Int, captureMs: Long): Boolean {
        if (!bv01Wanted()) return false
        // H44: a frame that arrives after the camera went off is dropped here and counts as handled.
        if (localVideo.isOff()) return true
        bvEncode.submit { sender -> sender.submitNv21(nv21, width, height, captureMs) }
        return true
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        // Six fixed lines per call, read before the Opus object is revoked: enums and count tiers only.
        val opus = link.stats()
        val playout = playoutStats()
        if (opus.usedOpus) {
            Log.i("BeamioVoiceCall", "voiceV4 enum hangup codec=opus")
        } else {
            Log.i("BeamioVoiceCall", "voiceV4 enum hangup codec=bpcm")
        }
        when (opus.rxSource) {
            VoiceV4RxSource.NONE -> Log.i("BeamioVoiceCall", "voiceV4 enum hangup rxSource=none")
            VoiceV4RxSource.OPUS -> Log.i("BeamioVoiceCall", "voiceV4 enum hangup rxSource=opus")
            VoiceV4RxSource.BPCM -> Log.i("BeamioVoiceCall", "voiceV4 enum hangup rxSource=bpcm")
        }
        when (voiceV4CountTier(opus.fec)) {
            VoiceV4CountTier.NONE -> Log.i("BeamioVoiceCall", "voiceV4 enum hangup fec=none")
            VoiceV4CountTier.FEW -> Log.i("BeamioVoiceCall", "voiceV4 enum hangup fec=few")
            VoiceV4CountTier.MANY -> Log.i("BeamioVoiceCall", "voiceV4 enum hangup fec=many")
            VoiceV4CountTier.HEAVY -> Log.i("BeamioVoiceCall", "voiceV4 enum hangup fec=heavy")
        }
        when (voiceV4CountTier(opus.plc)) {
            VoiceV4CountTier.NONE -> Log.i("BeamioVoiceCall", "voiceV4 enum hangup plc=none")
            VoiceV4CountTier.FEW -> Log.i("BeamioVoiceCall", "voiceV4 enum hangup plc=few")
            VoiceV4CountTier.MANY -> Log.i("BeamioVoiceCall", "voiceV4 enum hangup plc=many")
            VoiceV4CountTier.HEAVY -> Log.i("BeamioVoiceCall", "voiceV4 enum hangup plc=heavy")
        }
        when (voiceV4CountTier(playout.interrupt)) {
            VoiceV4CountTier.NONE -> Log.i("BeamioVoiceCall", "voiceV4 enum hangup interrupt=none")
            VoiceV4CountTier.FEW -> Log.i("BeamioVoiceCall", "voiceV4 enum hangup interrupt=few")
            VoiceV4CountTier.MANY -> Log.i("BeamioVoiceCall", "voiceV4 enum hangup interrupt=many")
            VoiceV4CountTier.HEAVY -> Log.i("BeamioVoiceCall", "voiceV4 enum hangup interrupt=heavy")
        }
        when (voiceV4CountTier(playout.evict)) {
            VoiceV4CountTier.NONE -> Log.i("BeamioVoiceCall", "voiceV4 enum hangup evict=none")
            VoiceV4CountTier.FEW -> Log.i("BeamioVoiceCall", "voiceV4 enum hangup evict=few")
            VoiceV4CountTier.MANY -> Log.i("BeamioVoiceCall", "voiceV4 enum hangup evict=many")
            VoiceV4CountTier.HEAVY -> Log.i("BeamioVoiceCall", "voiceV4 enum hangup evict=heavy")
        }
        // Revoke the Opus object first: late callbacks return nothing after this point.
        link.close()
        // H44: no camera repeat and no peer picture of this call survives it.
        localVideo.close()
        peerVideo.close()
        // The encode thread finishes its current frame, skips a waiting one and releases the sender; nothing waits for it here.
        bvEncode.close()
        // P3: the guard closes first, so queued work decodes nothing; R5c: release is the final task, exactly once.
        rxGuard.close()
        bvRx.close { bvReceiver.release() }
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
        audioSendPool.shutdownNow()
        videoSendPool.shutdownNow()
        mediaSendPool.shutdownNow()
        synchronized(devices) { effects.forEach { runCatching { it.release() } }; effects.clear() }
        outgoingAudio.clear()
        incomingAudio.close()
        outgoingVideo.clear()
        onVideo(null)
    }

    private fun scheduleTicks() {
        runCatching {
            reorderExecutor.scheduleAtFixedRate({ runCatching { capsTick() } }, 0L, 50L, TimeUnit.MILLISECONDS)
        }
    }

    private fun capsTick() {
        if (closed.get()) return
        link.takeCapsFrames(System.currentTimeMillis()).forEach { offerLatest(outgoingCaps, it) }
        bvRx.submit(dropNotice = false) { rxGuard.run { bvReceiver.tick(System.currentTimeMillis()) } }
    }

    /** Counts of the playout path: times it ran dry, and queued blocks dropped. Not for the audio threads. */
    /** Last codec written to the log: -1 none yet, 0 bpcm, 1 opus. */
    private val codecLogged = java.util.concurrent.atomic.AtomicInteger(-1)

    fun playoutStats(): VoiceV4PlayoutStats =
        VoiceV4PlayoutStats(playoutPacer.underrunCount, incomingAudio.evictedCount)

    /**
     * The playout thread. It runs until the call closes; a track whose write fails (route change, dead object) is
     * released here, after the write returned, and a new one is built with a growing pause.
     */
    private fun play() {
        prioritize(Process.THREAD_PRIORITY_AUDIO)
        var pauseMs = TRACK_RETRY_MIN_MS
        while (!closed.get()) {
            val wrote = runCatching { playOnTrack() }.getOrDefault(false)
            if (closed.get()) break
            if (wrote) pauseMs = TRACK_RETRY_MIN_MS
            Thread.sleep(pauseMs)
            pauseMs = minOf(pauseMs * 2, TRACK_RETRY_MAX_MS)
        }
    }

    /** One AudioTrack from creation to release. True when it took at least one block. */
    private fun playOnTrack(): Boolean {
        val min = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (min <= 0) return false
        val player = AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setTransferMode(AudioTrack.MODE_STREAM).setBufferSizeInBytes(maxOf(min, TRACK_BUFFER_BYTES)).build()
        var wrote = false
        try {
            synchronized(devices) {
                if (closed.get() || player.state != AudioTrack.STATE_INITIALIZED) return false
                // P2/Q3: from API 31 the track starts at one frame, before play(). A failure here must not end the playout thread.
                if (Build.VERSION.SDK_INT >= 31) runCatching { player.setStartThresholdInFrames(1) }
                track = player
                player.play()
            }
            playoutPacer.attach(object : VoiceV4PlayoutTrack {
                // Blocking and outside the device lock, so a close can still stop the track.
                override fun write(bytes: ByteArray, offset: Int, length: Int): Int =
                    player.write(bytes, offset, length, AudioTrack.WRITE_BLOCKING)

                override fun headFrames(): Int = player.playbackHeadPosition
            })
            while (!closed.get()) {
                when (playoutPacer.step(SystemClock.elapsedRealtime())) {
                    VoiceV4PlayoutStep.IDLE -> incomingAudio.awaitData(VoiceV4PlayoutPacer.IDLE_WAIT_MS)
                    VoiceV4PlayoutStep.ERROR -> return wrote
                    else -> wrote = true
                }
            }
            return wrote
        } finally {
            synchronized(devices) {
                track = null
                runCatching { player.stop() }
                player.release()
            }
        }
    }

    /** P4: BJPG frames; with no free slot the frame is dropped (video may drop). */
    private fun pumpVideo() {
        while (!closed.get()) {
            val packet = outgoingVideo.poll(200, TimeUnit.MILLISECONDS) ?: continue
            VoiceV4Uplink.submitOne(packet, videoSlots, mediaSendPool) { p ->
                localVideo.frame { captureMs -> runtime.prepareMedia(1, p, captureMs) }
                    ?.let { send -> { if (!closed.get()) send() } }
            }
        }
    }

    private fun pumpBv01() {
        while (!closed.get()) {
            val frame = bvFrames.poll(200L) ?: continue
            // R2: packets are framed in order here; they are then sent concurrently and each returns its slot.
            VoiceV4Uplink.sendFrame(frame, bvSlots, videoSendPool, { packet ->
                localVideo.frame { captureMs -> runtime.prepareMedia(1, packet, captureMs) }
                    ?.let { send -> { if (!closed.get()) send() } }
            }) {
                // A frame that could not be framed is lost: the next frame is a keyframe.
                bvEncode.noteLost()
            }
        }
    }

    private fun pumpAudio() {
        while (!closed.get()) {
            val frame = outgoingAudio.poll(200, TimeUnit.MILLISECONDS) ?: continue
            if (closed.get()) continue
            // R1: a slot is taken first; with none free the frame is dropped and no sequence number is used.
            VoiceV4Uplink.submitOne(frame, audioSlots, audioSendPool) { f ->
                // BOPU frames carry their own captureMs; BPCM frames (captureMs -1) keep the send time.
                val captureMs = if (f.captureMs >= 0L) f.captureMs else System.currentTimeMillis()
                runtime.prepareMedia(0, f.container, captureMs)?.let { send -> { if (!closed.get()) send() } }
            }
        }
    }

    /** A1: echo cancellation, noise suppression and automatic gain on the call's recorder; each result is a fixed literal. */
    private fun attachSpeechEffects(sessionId: Int) {
        when (attachEffect { if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(sessionId) else null }) {
            "on" -> Log.i("BeamioVoiceCall", "voiceV4 enum mediaEffect aec=on")
            "off" -> Log.i("BeamioVoiceCall", "voiceV4 enum mediaEffect aec=off")
            else -> Log.i("BeamioVoiceCall", "voiceV4 enum mediaEffect aec=unavailable")
        }
        when (attachEffect { if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(sessionId) else null }) {
            "on" -> Log.i("BeamioVoiceCall", "voiceV4 enum mediaEffect ns=on")
            "off" -> Log.i("BeamioVoiceCall", "voiceV4 enum mediaEffect ns=off")
            else -> Log.i("BeamioVoiceCall", "voiceV4 enum mediaEffect ns=unavailable")
        }
        when (attachEffect { if (AutomaticGainControl.isAvailable()) AutomaticGainControl.create(sessionId) else null }) {
            "on" -> Log.i("BeamioVoiceCall", "voiceV4 enum mediaEffect agc=on")
            "off" -> Log.i("BeamioVoiceCall", "voiceV4 enum mediaEffect agc=off")
            else -> Log.i("BeamioVoiceCall", "voiceV4 enum mediaEffect agc=unavailable")
        }
    }

    /** Creates and enables one effect; returns "on", "off" (created, not enabled) or "unavailable". */
    private fun attachEffect(create: () -> android.media.audiofx.AudioEffect?): String {
        val effect = runCatching(create).getOrNull() ?: return "unavailable"
        val on = runCatching { effect.setEnabled(true); effect.enabled }.getOrDefault(false)
        effects.add(effect)
        return if (on) "on" else "off"
    }

    /** V8: asks the peer for a keyframe through the same PLI message the BV01 path uses; best effort. */
    fun requestPeerKeyframe() {
        val pli = VoiceV4MediaControl.pli(link.callId, link.sessionId, link.localEoa, System.currentTimeMillis())
        offerLatest(outgoingCaps, pli.toString().toByteArray(Charsets.UTF_8))
    }

    private fun prioritize(priority: Int) {
        runCatching { Process.setThreadPriority(priority) }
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
        /** R3: one capture block, 20 ms of 16 kHz mono 16-bit. */
        internal const val CAPTURE_BLOCK_BYTES = 640
        /** R5c: waiting BV01 receive tasks before new packets are dropped (the SDK receiver has no bound of its own). */
        internal const val BV01_RX_QUEUE_CAPACITY = 256
        /** Packets of one BV01 frame that may be in flight; also the most frames that can wait for the send pump. */
        private const val BV01_PACKET_SLOTS = 4
        private const val RATE = 16_000
        /** A6: one BPCM packet is 160 ms (5120 bytes), as iOS 134 sends; receivers still accept the older 80 ms packets. */
        private const val PCM_BYTES = RATE * 2 * 160 / 1_000
        /** Playout track buffer: 180 ms (three 60 ms blocks), so the blocking write paces the thread closely. */
        private const val TRACK_BUFFER_BYTES = RATE * 2 * 180 / 1_000
        private const val TRACK_RETRY_MIN_MS = 100L
        private const val TRACK_RETRY_MAX_MS = 1_000L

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
