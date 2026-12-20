package com.beamio.app

import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Surface
import androidx.activity.ComponentActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors

/**
 * Front camera → JPEG frames for the in-call video uplink. Same output as iOS
 * `BeamioInCallVideoCapture`: about 5 fps, long edge about 320 px, JPEG quality
 * 35, frames over 48 KB skipped.
 */
object BeamioInCallVideoCapture {
    private const val TAG = "BeamioInCallVideo"
    private const val FRAME_INTERVAL_MS = 200L
    /** BV01 path: about 15 frames per second from the camera (project default 12 to 15 fps). */
    private const val RAW_FRAME_INTERVAL_MS = 66L
    private const val LONG_EDGE = 320
    private const val JPEG_QUALITY = 35
    /**
     * The SI relay rejects a frame whose base64 payload exceeds 12 000 chars
     * (≈ 8.9 KB raw incl. AES + BJPG header), so every JPEG must stay below this.
     */
    private const val MAX_JPEG_BYTES = 8_800
    private val QUALITY_STEPS = intArrayOf(JPEG_QUALITY, 28, 22, 16)

    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private var provider: ProcessCameraProvider? = null
    /** Use cases of the bound session, kept so the target rotation can follow the display without a rebind. */
    private var analysisCase: ImageAnalysis? = null
    private var previewCase: Preview? = null
    @Volatile private var targetRotation = Surface.ROTATION_0
    private var startGeneration = 0L
    @Volatile private var onFrame: ((ByteArray, Int, Int) -> Unit)? = null
    /** NV21 sink for the BV01 path, used only while [rawWanted] says so. Arguments: NV21, width, height, captureMs. */
    @Volatile private var rawSink: ((ByteArray, Int, Int, Long) -> Unit)? = null
    @Volatile private var rawWanted: () -> Boolean = { false }
    @Volatile private var lastFrameAt = 0L
    /** Scale + JPEG time of the frame being handed to the sink (for `[VideoStats]`). */
    @Volatile var lastEncodeMs = -1L
        private set

    val isRunning: Boolean get() = onFrame != null

    /**
     * Bind the front camera to [activity]'s lifecycle. [preview] shows the
     * local picture. [onResult] runs on the main thread.
     */
    fun start(
        activity: ComponentActivity,
        preview: PreviewView?,
        frameSink: (ByteArray, Int, Int) -> Unit,
        rawSink: ((ByteArray, Int, Int, Long) -> Unit)? = null,
        rawWanted: () -> Boolean = { false },
        highResolution: Boolean = false,
        onResult: (Result<Unit>) -> Unit,
    ) {
        val generation = ++startGeneration
        val future = ProcessCameraProvider.getInstance(activity)
        future.addListener({
            if (generation != startGeneration) return@addListener
            val result = runCatching {
                val cameraProvider = future.get()
                provider = cameraProvider
                val selector = if (cameraProvider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA)) {
                    CameraSelector.DEFAULT_FRONT_CAMERA
                } else {
                    CameraSelector.DEFAULT_BACK_CAMERA
                }
                val rotation = targetRotation
                val analysis = ImageAnalysis.Builder()
                    .setTargetRotation(rotation)
                    .setResolutionSelector(
                        ResolutionSelector.Builder()
                            .setResolutionStrategy(
                                ResolutionStrategy(
                                    if (highResolution) Size(480, 360) else Size(LONG_EDGE, 240),
                                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
                                ),
                            )
                            .build(),
                    )
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(
                        if (highResolution) ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888
                        else ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888,
                    )
                    .build()
                analysis.setAnalyzer(analysisExecutor) { image -> handleFrame(image) }
                val useCases = mutableListOf<androidx.camera.core.UseCase>(analysis)
                var previewUseCase: Preview? = null
                if (preview != null) {
                    previewUseCase = Preview.Builder().setTargetRotation(rotation).build().also {
                        it.surfaceProvider = preview.surfaceProvider
                    }
                    useCases += previewUseCase
                }
                cameraProvider.unbindAll()
                onFrame = frameSink
                this.rawSink = rawSink
                this.rawWanted = rawWanted
                analysisCase = analysis
                previewCase = previewUseCase
                lastFrameAt = 0L
                cameraProvider.bindToLifecycle(activity, selector, *useCases.toTypedArray())
                Unit
            }
            if (result.isFailure) {
                onFrame = null
                Log.w(TAG, "camera start failed: ${result.exceptionOrNull()?.message}")
            } else {
                Log.i(TAG, "camera started")
            }
            onResult(result)
        }, ContextCompat.getMainExecutor(activity))
    }

    /** Stop frames and release the camera. Safe to call when not running. */
    fun stop() {
        startGeneration++
        onFrame = null
        rawSink = null
        rawWanted = { false }
        analysisCase = null
        previewCase = null
        runCatching { provider?.unbindAll() }
        provider = null
        Log.i(TAG, "camera stopped")
    }

    /**
     * Follow the display rotation without rebinding the camera. CameraX fixes the
     * target rotation of a bound use case, so after the screen turns the frames
     * would stay sideways. Before a start, the value is used for the next bind.
     */
    fun updateTargetRotation(displayRotation: Int) {
        val target = InCallCaptureTargetRotation.forDisplayRotation(displayRotation)
        targetRotation = target
        analysisCase?.setTargetRotation(target)
        previewCase?.setTargetRotation(target)
    }

    private fun handleFrame(image: ImageProxy) {
        try {
            val sink = onFrame ?: return
            val now = SystemClock.elapsedRealtime()
            val raw = rawSink
            val rawActive = raw != null && rawWanted()
            if (now - lastFrameAt < (if (rawActive) RAW_FRAME_INTERVAL_MS else FRAME_INTERVAL_MS)) return
            lastFrameAt = now
            if (raw != null && rawActive) {
                val nv21 = toNv21(image) ?: return
                raw(nv21.bytes, nv21.width, nv21.height, System.currentTimeMillis())
                return
            }
            val jpeg = encode(image) ?: return
            lastEncodeMs = SystemClock.elapsedRealtime() - now
            sink(jpeg.first, jpeg.second.width, jpeg.second.height)
        } catch (e: Exception) {
            Log.w(TAG, "frame encode failed: ${e.message}")
        } finally {
            image.close()
        }
    }

    /** The camera planes as upright NV21 for the BV01 sender, in an array of its own. Rotation follows the image info. */
    private fun toNv21(image: ImageProxy): VoiceV4Nv21? {
        val planes = image.planes
        if (image.format != ImageFormat.YUV_420_888 || planes.size < 3) return null
        val crop = image.cropRect
        return yuv420ToNv21(
            copyPlane(planes[0]), copyPlane(planes[1]), copyPlane(planes[2]),
            crop.left, crop.top, crop.width(), crop.height(), image.imageInfo.rotationDegrees,
        )
    }

    private fun copyPlane(plane: ImageProxy.PlaneProxy): VoiceV4YuvPlane {
        val buffer = plane.buffer.duplicate()
        buffer.rewind()
        val bytes = ByteArray(buffer.remaining())
        buffer.get(bytes)
        return VoiceV4YuvPlane(bytes, plane.rowStride, plane.pixelStride)
    }

    /** Upright, long edge ≤ [LONG_EDGE], JPEG. Returns null when the frame is too large. */
    private fun encode(image: ImageProxy): Pair<ByteArray, Size>? {
        val raw = image.toBitmap()
        val rotation = image.imageInfo.rotationDegrees
        val longEdge = maxOf(raw.width, raw.height)
        val scale = if (longEdge > LONG_EDGE) LONG_EDGE.toFloat() / longEdge else 1f
        val matrix = Matrix().apply {
            postScale(scale, scale)
            if (rotation != 0) postRotate(rotation.toFloat())
        }
        var frame = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
        if (frame !== raw) raw.recycle()
        try {
            // Step quality down, then scale down, until the frame fits the relay limit.
            repeat(3) {
                for (q in QUALITY_STEPS) {
                    val out = ByteArrayOutputStream()
                    frame.compress(Bitmap.CompressFormat.JPEG, q, out)
                    val bytes = out.toByteArray()
                    if (bytes.size in 65 until MAX_JPEG_BYTES) {
                        return bytes to Size(frame.width, frame.height)
                    }
                }
                val smaller = Bitmap.createScaledBitmap(
                    frame,
                    (frame.width * 0.8f).toInt().coerceAtLeast(16),
                    (frame.height * 0.8f).toInt().coerceAtLeast(16),
                    true,
                )
                if (smaller !== frame) frame.recycle()
                frame = smaller
            }
            return null
        } finally {
            frame.recycle()
        }
    }
}
