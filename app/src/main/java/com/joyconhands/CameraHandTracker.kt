package com.joyconhands

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.Handler
import android.os.Looper
import android.util.Log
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
                .setRunningMode(RunningMode.IMAGE)
                .setNumHands(2)
                .setMinHandDetectionConfidence(0.5f)
                .setMinHandPresenceConfidence(0.5f)
                .setMinTrackingConfidence(0.5f)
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
                    val analysis = ImageAnalysis.Builder()
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                        .build()
                    analysis.setAnalyzer(analysisExecutor) { image -> processImage(image) }
                    cameraProvider.unbindAll()
                    cameraProvider.bindToLifecycle(
                        lifecycleOwner,
                        CameraSelector.DEFAULT_FRONT_CAMERA,
                        analysis
                    )
                    lastError = null
                    Log.i(TAG, "CameraX фронтальная камера привязана (RGBA_8888, 2 руки)")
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

    private fun processImage(image: ImageProxy) {
        try {
            if (!active) return
            val bitmap = rgbaToBitmap(image) ?: return
            val timestampSec = if (image.imageInfo.timestamp > 0L) {
                image.imageInfo.timestamp / 1_000_000_000f
            } else {
                System.nanoTime() / 1_000_000_000f
            }
            val mpImage = BitmapImageBuilder(bitmap).build()
            val lm = landmarker
            if (lm == null) {
                if (!bitmap.isRecycled) bitmap.recycle()
                return
            }
            val result = synchronized(lock) { lm.detect(mpImage) }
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
    }
}
