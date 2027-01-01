package com.joyconhands

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Surface
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.lifecycle.LifecycleOwner
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import java.nio.ByteBuffer
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Трекинг двух рук через CameraX (фронтальная камера) + MediaPipe Hand Landmarker.
 * Наружу отдаёт сглаженные PalmPose для левой/правой руки в главный поток.
 */
class CameraHandTracker(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val onFrame: (HandTrackFrame) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val mainExecutor = Executor { r -> mainHandler.post(r) }
    private val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val trackerState = HandTrackerState()
    private val lock = Any()

    @Volatile private var active = false
    @Volatile private var landmarker: HandLandmarker? = null
    @Volatile private var provider: ProcessCameraProvider? = null
    @Volatile var lastError: String? = null
        private set
    @Volatile var handsDetected: Int = 0
        private set
    @Volatile var framesProcessed: Int = 0
        private set
    @Volatile var qualityRejects: Int = 0
        private set
    private var lastTimestampMs = 0L
    private var lastInferenceMs = 0L

    fun start() {
        if (active) return
        active = true
        lastError = null
        try {
            val baseOptions = BaseOptions.builder()
                .setModelAssetPath(MODEL_ASSET)
                .setDelegate(Delegate.CPU)
                .build()
            val options = HandLandmarker.HandLandmarkerOptions.builder()
                .setBaseOptions(baseOptions)
                .setRunningMode(RunningMode.VIDEO)
                .setNumHands(2)
                // Раздельные пороги: первичное обнаружение строже, удержание трекинга мягче.
                .setMinHandDetectionConfidence(0.55f)
                .setMinHandPresenceConfidence(0.35f)
                .setMinTrackingConfidence(0.35f)
                .build()
            landmarker = HandLandmarker.createFromOptions(context.applicationContext, options)
            Log.i(TAG, "MediaPipe HandLandmarker создан, numHands=2, модель=$MODEL_ASSET")
        } catch (t: Throwable) {
            lastError = "MediaPipe: ${t.javaClass.simpleName}: ${t.message}"
            Log.e(TAG, "Не удалось создать HandLandmarker", t)
            active = false
            return
        }
        bindCamera()
    }

    private fun bindCamera() {
        try {
            val future = ProcessCameraProvider.getInstance(context)
            future.addListener({
                if (!active) return@addListener
                try {
                    val cameraProvider = future.get()
                    provider = cameraProvider
                    val displayRotation = try {
                        context.display?.rotation ?: Surface.ROTATION_0
                    } catch (_: Throwable) {
                        Surface.ROTATION_0
                    }
                    @Suppress("DEPRECATION")
                    val analysis = ImageAnalysis.Builder()
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                        .setTargetResolution(Size(640, 480))
                        .setTargetRotation(displayRotation)
                        .build()
                    analysis.setAnalyzer(analysisExecutor) { image -> processImage(image) }
                    cameraProvider.unbindAll()
                    val camera = cameraProvider.bindToLifecycle(
                        lifecycleOwner,
                        CameraSelector.DEFAULT_FRONT_CAMERA,
                        analysis
                    )
                    applySoftExposure(camera)
                    lastError = null
                    Log.i(TAG, "CameraX фронтальная камера привязана: RGBA_8888 640x480, " +
                        "displayRotation=$displayRotation (sensorOrientation учитывается CameraX), 2 руки")
                } catch (t: Throwable) {
                    lastError = "CameraX: ${t.javaClass.simpleName}: ${t.message}"
                    Log.e(TAG, "Ошибка привязки фронтальной камеры", t)
                }
            }, mainExecutor)
        } catch (t: Throwable) {
            lastError = "CameraX: ${t.javaClass.simpleName}: ${t.message}"
            Log.e(TAG, "Не удалось получить ProcessCameraProvider", t)
        }
    }

    private fun applySoftExposure(camera: androidx.camera.core.Camera) {
        try {
            val state = camera.cameraInfo.exposureState
            val range = state.exposureCompensationRange
            val step = state.exposureCompensationStep.toDouble()
            if (step > 1e-4) {
                val lo = range.lower.toInt()
                val hi = range.upper.toInt()
                val desired = kotlin.math.round((-0.5 / step).toFloat()).toInt()
                val index = desired.coerceIn(lo, hi)
                camera.cameraControl.setExposureCompensationIndex(index)
                Log.i(TAG, "Мягкая экспозиция: EV=${"%.2f".format(index * step)}, index=$index [$lo..$hi]")
            }
        } catch (t: Throwable) {
            Log.i(TAG, "Экспозицию настроить не удалось: ${t.message}")
        }
    }

    /** Проверка качества кадра по средней яркости (защита от пересвета/темноты). */
    private fun isExposureUsable(bitmap: Bitmap): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        if (w < 8 || h < 8) return false
        var sum = 0f
        var count = 0
        val steps = 6
        for (iy in 0 until steps) {
            val y = ((iy + 0.5f) * h / steps).toInt().coerceIn(0, h - 1)
            for (ix in 0 until steps) {
                val x = ((ix + 0.5f) * w / steps).toInt().coerceIn(0, w - 1)
                val c = bitmap.getPixel(x, y)
                val luma = 0.299f * ((c shr 16) and 0xFF) +
                    0.587f * ((c shr 8) and 0xFF) +
                    0.114f * (c and 0xFF)
                sum += luma
                count++
            }
        }
        val avg = sum / count.coerceAtLeast(1)
        return avg in 8f..247f
    }

    private fun processImage(image: ImageProxy) {
        try {
            if (!active) return
            val bitmap = rgbaToBitmap(image) ?: return
            val timestampMs = maxOf(SystemClock.uptimeMillis(), lastTimestampMs + 1)
            lastTimestampMs = timestampMs
            val timestampSec = timestampMs / 1000f

            if (!isExposureUsable(bitmap)) {
                qualityRejects++
                if (!bitmap.isRecycled) bitmap.recycle()
                return
            }
            // Когда обе/одна кисть уверенно отслеживаются, полный инференс идёт реже
            // (MediaPipe VIDEO сам ведёт ROI-трекинг, а рендер плавно экстраполирует).
            if (handsDetected > 0 && lastInferenceMs > 0L &&
                timestampMs - lastInferenceMs < TRACKED_INFERENCE_INTERVAL_MS
            ) {
                if (!bitmap.isRecycled) bitmap.recycle()
                return
            }
            lastInferenceMs = timestampMs
            val mpImage = BitmapImageBuilder(bitmap).build()
            val lm = landmarker
            if (lm == null) {
                if (!bitmap.isRecycled) bitmap.recycle()
                return
            }
            val result = synchronized(lock) { lm.detectForVideo(mpImage, timestampMs) }
            if (!bitmap.isRecycled) bitmap.recycle()

            val hands = result.landmarks().map { hand ->
                hand.map { p -> Landmark3(p.x(), p.y(), p.z()) }
            }
            val frame = trackerState.update(hands, timestampSec)
            handsDetected = hands.size
            framesProcessed++
            mainHandler.post { onFrame(frame) }
        } catch (t: Throwable) {
            Log.w(TAG, "Ошибка обработки кадра камеры: ${t.message}")
        } finally {
            image.close()
        }
    }

    /** ImageProxy в формате RGBA_8888 -> Bitmap с учётом rotationDegrees. */
    private fun rgbaToBitmap(image: ImageProxy): Bitmap? {
        val plane = image.planes.firstOrNull() ?: return null
        val width = image.width
        val height = image.height
        if (width <= 0 || height <= 0) return null
        val buffer: ByteBuffer = plane.buffer.duplicate()
        val rowStride = plane.rowStride
        val rowBytes = width * 4
        val raw = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        if (plane.pixelStride == 4 && rowStride == rowBytes) {
            buffer.rewind()
            raw.copyPixelsFromBuffer(buffer)
        } else {
            val out = ByteArray(rowBytes * height)
            val row = ByteArray(rowBytes)
            for (y in 0 until height) {
                val start = y * rowStride
                if (start + rowBytes > buffer.limit()) break
                buffer.position(start)
                buffer.get(row, 0, rowBytes)
                System.arraycopy(row, 0, out, y * rowBytes, rowBytes)
            }
            raw.copyPixelsFromBuffer(ByteBuffer.wrap(out))
        }
        val rotation = image.imageInfo.rotationDegrees
        if (rotation == 0) return raw
        return try {
            val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
            val rotated = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
            if (rotated !== raw) raw.recycle()
            rotated
        } catch (t: Throwable) {
            Log.w(TAG, "Не удалось повернуть кадр на $rotation°: ${t.message}")
            raw
        }
    }

    fun stop() {
        if (!active && landmarker == null) return
        active = false
        val p = provider
        provider = null
        try {
            mainHandler.post { p?.unbindAll() }
        } catch (_: Throwable) {}
        synchronized(lock) {
            try {
                landmarker?.close()
            } catch (_: Throwable) {}
            landmarker = null
        }
        trackerState.reset()
        handsDetected = 0
    }

    companion object {
        private const val TAG = "CameraHandTracker"
        private const val MODEL_ASSET = "hand_landmarker.task"
        private const val TRACKED_INFERENCE_INTERVAL_MS = 50L
    }
}
