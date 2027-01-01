package com.joyconhands

import android.content.Context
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
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Трекинг двух цветных маркеров через CameraX (фронтальная камера):
 * Left = сине-бирюзовый (cyan/blue), Right = красный.
 * Кадр YUV_420_888 читается напрямую из ByteBuffer с шагом step (2/4),
 * HSV-анализ и alpha-beta трекинг идут в фоновом потоке. Результат
 * публикуется в атомарный MarkerAtomicState, рендер его не блокирует.
 */
class CameraHandTracker(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val mainExecutor = Executor { r -> mainHandler.post(r) }
    private val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val pipeline = MarkerTrackingPipeline()
    private val atomic = MarkerAtomicState()

    @Volatile private var active = false
    @Volatile private var provider: ProcessCameraProvider? = null
    @Volatile var lastError: String? = null
        private set
    @Volatile var framesProcessed: Int = 0
        private set
    @Volatile var trackerHz: Float = 0f
        private set

    /** Включает сбор маленького превью для PiP (только при открытой справке). */
    @Volatile var previewEnabled: Boolean = false

    private var lastTimestampMs = 0L
    private var lastAnalysisMs = 0L
    private var sequence = 0L

    fun latest(): MarkerSnapshot = atomic.get()

    fun start() {
        if (active) return
        active = true
        lastError = null
        lastTimestampMs = 0L
        lastAnalysisMs = 0L
        trackerHz = 0f
        framesProcessed = 0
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
                        .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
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
                    Log.i(
                        TAG,
                        "CameraX фронтальная камера привязана: YUV_420_888 640x480 " +
                            "step=${MarkerYuvReader.DEFAULT_STEP}, displayRotation=$displayRotation, " +
                            "маркеры cyan/red"
                    )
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

    private fun processImage(image: ImageProxy) {
        try {
            if (!active) return
            val planes = image.planes
            if (planes.size < 3) return
            val yPlane = MarkerYuvReader.YuvPlane(planes[0].buffer, planes[0].rowStride, planes[0].pixelStride)
            val uPlane = MarkerYuvReader.YuvPlane(planes[1].buffer, planes[1].rowStride, planes[1].pixelStride)
            val vPlane = MarkerYuvReader.YuvPlane(planes[2].buffer, planes[2].rowStride, planes[2].pixelStride)
            val rotation = image.imageInfo.rotationDegrees

            // Прямое чтение YUV_420_888 из ByteBuffer с шагом 2 или 4.
            val hsv = MarkerYuvReader.read(
                width = image.width,
                height = image.height,
                yPlane = yPlane,
                uPlane = uPlane,
                vPlane = vPlane,
                step = MarkerYuvReader.DEFAULT_STEP,
                rotationDegrees = rotation,
                mirrorX = true,
                previewEnabled = previewEnabled
            )

            val timestampMs = maxOf(SystemClock.uptimeMillis(), lastTimestampMs + 1)
            lastTimestampMs = timestampMs
            val timestampSec = timestampMs / 1000f

            val frame = pipeline.update(
                frame = hsv,
                timestampSec = timestampSec,
                rotationDegrees = rotation,
                mirrorX = true
            )

            if (lastAnalysisMs > 0L) {
                val dtSec = (timestampMs - lastAnalysisMs) / 1000f
                if (dtSec > 0.002f && dtSec < 1f) {
                    val instHz = 1f / dtSec
                    trackerHz = if (trackerHz <= 0f) instHz else trackerHz + (instHz - trackerHz) * 0.12f
                }
            }
            lastAnalysisMs = timestampMs
            framesProcessed++
            sequence++
            val snapshot = MarkerSnapshot(
                frame = frame.copy(trackerHz = trackerHz),
                preview = hsv.preview,
                sequence = sequence
            )
            atomic.set(snapshot)
        } catch (t: Throwable) {
            Log.w(TAG, "Ошибка обработки кадра камеры: ${t.message}")
        } finally {
            image.close()
        }
    }

    fun stop() {
        if (!active && provider == null) return
        active = false
        val p = provider
        provider = null
        try {
            mainHandler.post { p?.unbindAll() }
        } catch (_: Throwable) {}
        pipeline.reset()
        atomic.set(MarkerSnapshot())
        trackerHz = 0f
        lastAnalysisMs = 0L
    }

    companion object {
        private const val TAG = "CameraHandTracker"
    }
}
