package com.joyconhands

import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

// ============================================================
// Трекер двух цветных маркеров (HSV-блобы):
// Left/синий-бирюзовый (cyan/blue) и Right/красный (red).
// Никакого MediaPipe/скелета ладони и масштаба запястья.
// ============================================================

/**
 * Настройки выделения цветных маркеров.
 * H — Android/OpenCV-диапазон 0..180, S и V — 0..255.
 * Если маркер плохо ловится при смазе — снижайте SAT/VAL_MIN;
 * если ловит одежду — сужайте HUE-диапазоны и повышайте SAT_MIN.
 */
object MarkerColorConfig {
    // Сине-бирюзовый маркер (cyan ~ 90, blue ~ 120).
    const val CYAN_HUE_MIN = 75f
    const val CYAN_HUE_MAX = 130f
    const val CYAN_SAT_MIN = 50f
    const val CYAN_VAL_MIN = 35f

    // Красный маркер: оба конца круга Hue (0..10 и 170..180).
    const val RED_HUE_LOW_MIN = 0f
    const val RED_HUE_LOW_MAX = 10f
    const val RED_HUE_HIGH_MIN = 170f
    const val RED_HUE_HIGH_MAX = 180f
    const val RED_SAT_MIN = 50f
    const val RED_VAL_MIN = 35f

    // Геометрические фильтры компактного блоба.
    const val MIN_AREA_FRAC = 0.00035f
    const val MAX_AREA_FRAC = 0.08f
    const val MIN_ASPECT = 0.35f
    const val MAX_ASPECT = 2.85f
    const val MIN_FILL = 0.22f

    // Штраф/запрет ложных срабатываний внизу кадра (воротник, манжеты, корпус).
    const val BODY_PENALTY_START = 0.68f
    const val BODY_REJECT_Y = 0.92f

    fun isCyan(h: Float, s: Float, v: Float): Boolean =
        h in CYAN_HUE_MIN..CYAN_HUE_MAX && s >= CYAN_SAT_MIN && v >= CYAN_VAL_MIN

    fun isRed(h: Float, s: Float, v: Float): Boolean =
        s >= RED_SAT_MIN && v >= RED_VAL_MIN && (
            (h >= RED_HUE_LOW_MIN && h <= RED_HUE_LOW_MAX) ||
                (h >= RED_HUE_HIGH_MIN && h <= RED_HUE_HIGH_MAX)
            )

    fun isMarker(color: MarkerColor, h: Float, s: Float, v: Float): Boolean =
        if (color == MarkerColor.CYAN) isCyan(h, s, v) else isRed(h, s, v)
}

enum class MarkerColor { CYAN, RED }

/** Источник位置/жеста руки. */
enum class HandSource {
    MARKER,    // HSV-маркеры (точная позиция, глубина)
    MEDIAPIPE, // MediaPipe hand landmarks (жесты, присутствие)
    JOY_CON    // Joy-Con IMU (ориентация, когда рука в пределах)
}

/** Результат детекции руки через MediaPipe. */
data class MediaPipeHandResult(
    val source: HandSource = HandSource.MEDIAPIPE,
    val handedness: String = "unknown", // "left" or "right"
    val gesture: String = "none",       // "open", "closed", "pointing", "fist", etc.
    val confidence: Float = 1.0f,
    val hasHand: Boolean = false,
    val palmX: Float = 0f,              // нормализованный центр ладони (0..1)
    val palmY: Float = 0f,
    val palmZ: Float = 0f,              // предполагаемая глубина от markers
    val fingersExtended: Int = 0,       // сколько пальцев Raised
    val pinchStrength: Float = 0f,      // сила пince (0..1)
    val wristX: Float = 0f,             // wrist в normalized coords
    val wristY: Float = 0f
)

data class Hsv(val h: Float, val s: Float, val v: Float)

/** Сырые данные найденного маркера (до alpha-beta фильтрации). */
data class RawMarkerInfo(
    val x: Float,
    val y: Float,
    val area: Float,
    val bboxW: Float,
    val bboxH: Float,
    val hue: Float,
    val sat: Float,
    val value: Float,
    val quality: Float
)

/**
 * Позиция маркера в нормализованных координатах кадра (0..1):
 * x уже зеркальный (как фронтальная камера для пользователя), y направлен вниз.
 * area — доля площади кадра, vx/vy — скорость в долях кадра в секунду.
 */
data class MarkerPose(
    val x: Float,
    val y: Float,
    val area: Float = 0.01f,
    val vx: Float = 0f,
    val vy: Float = 0f,
    val detected: Boolean = true,
    val raw: RawMarkerInfo? = null,
    val bboxW: Float = 0f,
    val bboxH: Float = 0f
)

data class HandTrackFrame(
    val left: MarkerPose = MarkerPose(0.25f, 0.5f, detected = false),
    val right: MarkerPose = MarkerPose(0.75f, 0.5f, detected = false),
    val timestampSec: Float = 0f,
    val trackerHz: Float = 0f
)

/** Маленькое отладочное превью кадра (строится только при открытой справке). */
class MarkerPreview(
    val width: Int,
    val height: Int,
    val pixels: IntArray,
    val rotationDegrees: Int,
    val mirrorX: Boolean
)

/** Атомарный снимок результата фонового анализатора для рендера без блокировок. */
data class MarkerSnapshot(
    val frame: HandTrackFrame = HandTrackFrame(),
    val preview: MarkerPreview? = null,
    val sequence: Long = 0L
)

class MarkerAtomicState {
    private val ref = AtomicReference(MarkerSnapshot())

    fun get(): MarkerSnapshot = ref.get()
    fun set(snapshot: MarkerSnapshot) {
        ref.set(snapshot)
    }
}

/**
 * Адаптивный One Euro Filter (используется в рендере для 60 FPS интерполяции).
 * Значения по умолчанию: minCutoff=1.2, beta=0.08, dCutoff=1.0.
 */
class OneEuroFilter(
    var minCutoff: Float = 1.2f,
    var beta: Float = 0.08f,
    var dCutoff: Float = 1.0f
) {
    private var initialized = false
    private var xPrev = 0f
    private var dxPrev = 0f

    private fun alpha(cutoff: Float, dt: Float): Float {
        val tau = 1f / (2f * PI.toFloat() * max(cutoff, 1e-4f))
        return 1f / (1f + tau / max(dt, 1e-4f))
    }

    fun update(value: Float, dt: Float): Float {
        if (!initialized) {
            initialized = true
            xPrev = value
            dxPrev = 0f
            return value
        }
        val d = (value - xPrev) / max(dt, 1e-4f)
        val edx = dxPrev + alpha(dCutoff, dt) * (d - dxPrev)
        dxPrev = edx
        val cutoff = minCutoff + beta * abs(edx)
        val a = alpha(cutoff, dt)
        xPrev = xPrev + a * (value - xPrev)
        return xPrev
    }

    fun reset() {
        initialized = false
        xPrev = 0f
        dxPrev = 0f
    }
}

// ------------------------------------------------------------
// Прямое чтение YUV_420_888 из ByteBuffer (шаг 2 или 4)
// ------------------------------------------------------------
class MarkerHsvFrame(
    val width: Int,
    val height: Int,
    val hue: FloatArray,
    val sat: FloatArray,
    val value: FloatArray,
    val preview: MarkerPreview? = null
)

object MarkerYuvReader {
    const val DEFAULT_STEP = 4
    const val PREVIEW_DECIMATION = 2

    class YuvPlane(
        val buffer: ByteBuffer,
        val rowStride: Int,
        val pixelStride: Int
    )

    /**
     * Сэмплирует YUV_420_888 напрямую из ByteBuffer с шагом [step] (2 или 4).
     * Никаких Bitmap/JPEG/NV21 конвертаций на каждом кадре.
     */
    fun read(
        width: Int,
        height: Int,
        yPlane: YuvPlane,
        uPlane: YuvPlane,
        vPlane: YuvPlane,
        step: Int = DEFAULT_STEP,
        rotationDegrees: Int = 0,
        mirrorX: Boolean = true,
        previewEnabled: Boolean = false
    ): MarkerHsvFrame {
        val safeStep = if (step == 2) 2 else 4
        val sw = max(1, width / safeStep)
        val sh = max(1, height / safeStep)
        val n = sw * sh
        val hue = FloatArray(n)
        val sat = FloatArray(n)
        val value = FloatArray(n)

        val yBuf = yPlane.buffer
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer
        val yLimit = yBuf.limit()
        val uLimit = uBuf.limit()
        val vLimit = vBuf.limit()

        val dec = PREVIEW_DECIMATION
        val pw = (sw + dec - 1) / dec
        val ph = (sh + dec - 1) / dec
        val previewPixels = if (previewEnabled) IntArray(pw * ph) else null

        var idx = 0
        for (sy in 0 until sh) {
            val y = sy * safeStep
            val yRow = y * yPlane.rowStride
            val uvRowU = (y / 2) * uPlane.rowStride
            val uvRowV = (y / 2) * vPlane.rowStride
            val doPreviewRow = previewPixels != null && (sy % dec == 0)
            for (sx in 0 until sw) {
                val x = sx * safeStep
                val yIndex = yRow + x * yPlane.pixelStride
                val uIndex = uvRowU + (x / 2) * uPlane.pixelStride
                val vIndex = uvRowV + (x / 2) * vPlane.pixelStride
                val hsv = if (yIndex < yLimit && uIndex < uLimit && vIndex < vLimit) {
                    val yy = yBuf.get(yIndex).toInt() and 0xFF
                    val uu = uBuf.get(uIndex).toInt() and 0xFF
                    val vv = vBuf.get(vIndex).toInt() and 0xFF
                    yuvToHsv(yy, uu, vv)
                } else {
                    Hsv(0f, 0f, 0f)
                }
                hue[idx] = hsv.h
                sat[idx] = hsv.s
                value[idx] = hsv.v
                if (doPreviewRow && sx % dec == 0) {
                    previewPixels!![(sy / dec) * pw + (sx / dec)] = hsvToArgb(hsv.h, hsv.s, hsv.v)
                }
                idx++
            }
        }

        val preview = previewPixels?.let {
            MarkerPreview(pw, ph, it, rotationDegrees, mirrorX)
        }
        return MarkerHsvFrame(sw, sh, hue, sat, value, preview)
    }

    fun yuvToHsv(y: Int, u: Int, v: Int): Hsv {
        val yy = y.toFloat()
        val uu = (u - 128).toFloat()
        val vv = (v - 128).toFloat()
        val r = (yy + 1.402f * vv).coerceIn(0f, 255f)
        val g = (yy - 0.344136f * uu - 0.714136f * vv).coerceIn(0f, 255f)
        val b = (yy + 1.772f * uu).coerceIn(0f, 255f)
        return rgbToHsv(r, g, b)
    }

    fun rgbToHsv(r: Float, g: Float, b: Float): Hsv {
        val mx = max(r, max(g, b))
        val mn = min(r, min(g, b))
        val d = mx - mn
        var hDeg = 0f
        if (d > 1e-5f) {
            hDeg = when (mx) {
                r -> 60f * (((g - b) / d) % 6f)
                g -> 60f * ((b - r) / d + 2f)
                else -> 60f * ((r - g) / d + 4f)
            }
            if (hDeg < 0f) hDeg += 360f
        }
        val s = if (mx <= 1e-5f) 0f else (d / mx) * 255f
        return Hsv((hDeg / 2f).coerceIn(0f, 180f), s.coerceIn(0f, 255f), mx.coerceIn(0f, 255f))
    }

    private fun hsvToArgb(h: Float, s: Float, v: Float): Int {
        val hh = h.coerceIn(0f, 180f) * 2f
        val vv = v.coerceIn(0f, 255f) / 255f
        val ss = s.coerceIn(0f, 255f) / 255f
        val c = vv * ss
        val x = c * (1f - abs((hh / 60f) % 2f - 1f))
        val m = vv - c
        val rf: Float
        val gf: Float
        val bf: Float
        when {
            hh < 60f -> { rf = c; gf = x; bf = 0f }
            hh < 120f -> { rf = x; gf = c; bf = 0f }
            hh < 180f -> { rf = 0f; gf = c; bf = x }
            hh < 240f -> { rf = 0f; gf = x; bf = c }
            hh < 300f -> { rf = x; gf = 0f; bf = c }
            else -> { rf = c; gf = 0f; bf = x }
        }
        val r = ((rf + m) * 255f).roundToInt().coerceIn(0, 255)
        val g = ((gf + m) * 255f).roundToInt().coerceIn(0, 255)
        val b = ((bf + m) * 255f).roundToInt().coerceIn(0, 255)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }
}

// ------------------------------------------------------------
// HSV-детектор блобов + морфологическое открытие
// ------------------------------------------------------------
data class MarkerBlob(
    val x: Float,
    val y: Float,
    val area: Float,
    val bboxW: Float,
    val bboxH: Float,
    val fill: Float,
    val aspect: Float,
    val hue: Float,
    val sat: Float,
    val value: Float,
    val quality: Float
) {
    /** Перевод центра/рамки из ориентации сенсора в вертикальный зеркальный кадр. */
    fun transformed(rotationDegrees: Int, mirrorX: Boolean): MarkerBlob {
        var nx = x
        var ny = y
        var bw = bboxW
        var bh = bboxH
        when (((rotationDegrees % 360) + 360) % 360) {
            90 -> {
                nx = 1f - y
                ny = x
                val t = bw; bw = bh; bh = t
            }
            180 -> {
                nx = 1f - x
                ny = 1f - y
            }
            270 -> {
                nx = y
                ny = 1f - x
                val t = bw; bw = bh; bh = t
            }
        }
        if (mirrorX) nx = 1f - nx
        return copy(x = nx, y = ny, bboxW = bw, bboxH = bh)
    }
}

data class MarkerDetections(
    val cyan: List<MarkerBlob>,
    val red: List<MarkerBlob>
)

class MarkerDetector {
    private var cyanMask = BooleanArray(0)
    private var redMask = BooleanArray(0)
    private var tmpMask = BooleanArray(0)
    private var queue = IntArray(0)

    fun detect(frame: MarkerHsvFrame): MarkerDetections {
        val w = frame.width
        val h = frame.height
        val n = w * h
        ensure(n)
        val hue = frame.hue
        val sat = frame.sat
        val value = frame.value
        curHue = hue
        curSat = sat
        curVal = value
        for (i in 0 until n) {
            val hh = hue[i]
            val ss = sat[i]
            val vv = value[i]
            cyanMask[i] = MarkerColorConfig.isCyan(hh, ss, vv)
            redMask[i] = MarkerColorConfig.isRed(hh, ss, vv)
        }
        openMask(cyanMask, tmpMask, w, h)
        openMask(redMask, tmpMask, w, h)
        val cyan = extractBlobs(cyanMask, w, h)
        val red = extractBlobs(redMask, w, h)
        return MarkerDetections(cyan, red)
    }

    private fun ensure(n: Int) {
        if (cyanMask.size < n) {
            cyanMask = BooleanArray(n)
            redMask = BooleanArray(n)
            tmpMask = BooleanArray(n)
            queue = IntArray(n)
        }
    }

    /** Морфологическое открытие: erode 3x3, затем dilate 3x3. */
    private fun openMask(mask: BooleanArray, tmp: BooleanArray, w: Int, h: Int) {
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val p = row + x
                var on = x > 0 && y > 0 && x < w - 1 && y < h - 1 && mask[p]
                if (on) {
                    var ok = true
                    var dy = -1
                    while (dy <= 1 && ok) {
                        val r2 = (y + dy) * w
                        var dx = -1
                        while (dx <= 1) {
                            if (!mask[r2 + x + dx]) {
                                ok = false
                                break
                            }
                            dx++
                        }
                        dy++
                    }
                    on = ok
                }
                tmp[p] = on
            }
        }
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                var on = false
                var dy = -1
                while (dy <= 1 && !on) {
                    val yy = y + dy
                    if (yy in 0 until h) {
                        val r2 = yy * w
                        var dx = -1
                        while (dx <= 1) {
                            val xx = x + dx
                            if (xx in 0 until w && tmp[r2 + xx]) {
                                on = true
                                break
                            }
                            dx++
                        }
                    }
                    dy++
                }
                mask[row + x] = on
            }
        }
    }

    private fun extractBlobs(mask: BooleanArray, w: Int, h: Int): List<MarkerBlob> {
        val out = ArrayList<MarkerBlob>(4)
        val total = (w * h).toFloat()
        for (start in 0 until w * h) {
            if (!mask[start]) continue
            var head = 0
            var tail = 0
            queue[tail++] = start
            mask[start] = false
            var minX = w
            var maxX = -1
            var minY = h
            var maxY = -1
            var sumX = 0f
            var sumY = 0f
            var sumS = 0f
            var sumV = 0f
            var hueCos = 0f
            var hueSin = 0f
            var count = 0
            while (head < tail) {
                val p = queue[head++]
                val x = p % w
                val y = p / w
                count++
                sumX += x + 0.5f
                sumY += y + 0.5f
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
                val angle = (pixelHue(p) * 2f) * (PI.toFloat() / 180f)
                hueCos += cos(angle)
                hueSin += sin(angle)
                sumS += pixelSat(p)
                sumV += pixelVal(p)
                if (x > 0) {
                    val q = p - 1
                    if (mask[q]) { mask[q] = false; queue[tail++] = q }
                }
                if (x < w - 1) {
                    val q = p + 1
                    if (mask[q]) { mask[q] = false; queue[tail++] = q }
                }
                if (y > 0) {
                    val q = p - w
                    if (mask[q]) { mask[q] = false; queue[tail++] = q }
                }
                if (y < h - 1) {
                    val q = p + w
                    if (mask[q]) { mask[q] = false; queue[tail++] = q }
                }
            }
            val bwPx = (maxX - minX + 1)
            val bhPx = (maxY - minY + 1)
            val area = count / total
            if (area < MarkerColorConfig.MIN_AREA_FRAC || area > MarkerColorConfig.MAX_AREA_FRAC) continue
            val bboxW = bwPx / w.toFloat()
            val bboxH = bhPx / h.toFloat()
            val aspect = bboxW / bboxH.coerceAtLeast(1e-4f)
            if (aspect < MarkerColorConfig.MIN_ASPECT || aspect > MarkerColorConfig.MAX_ASPECT) continue
            val fill = count / (bwPx * bhPx).toFloat()
            if (fill < MarkerColorConfig.MIN_FILL) continue
            val quality = fill * exp(-0.7f * abs(ln(aspect)))
            var hue = ((atan2(hueSin, hueCos) / (2f * PI.toFloat())) * 180f)
            if (hue < 0f) hue += 180f
            out.add(
                MarkerBlob(
                    x = (sumX / count) / w,
                    y = (sumY / count) / h,
                    area = area,
                    bboxW = bboxW,
                    bboxH = bboxH,
                    fill = fill,
                    aspect = aspect,
                    hue = hue,
                    sat = sumS / count,
                    value = sumV / count,
                    quality = quality
                )
            )
        }
        out.sortByDescending { it.quality }
        return out
    }

    // В extractBlobs маска уже содержит только пиксели нужного цвета, поэтому
    // HSV-поля берутся из исходного кадра через ссылки, установленные в detect().
    private var curHue: FloatArray = FloatArray(0)
    private var curSat: FloatArray = FloatArray(0)
    private var curVal: FloatArray = FloatArray(0)

    private fun pixelHue(p: Int): Float = curHue[p]
    private fun pixelSat(p: Int): Float = curSat[p]
    private fun pixelVal(p: Int): Float = curVal[p]

    fun reset() {
        cyanMask.fill(false)
        redMask.fill(false)
        tmpMask.fill(false)
    }
}


/** Fusion of MediaPipe hand state + HSV marker position + Joy-Con input. */
class HandFusion(
    val markerPose: MarkerPose,       // от HSV-маркеров (primary position)
    val mediaPipe: MediaPipeHandResult, // от MediaPipe (gesture/hand state)
    val joyConInput: HandInputState   // от Joy-Con (finger curl, rotation)
) {
    /** Приоритет источников позиции: MARKER > MEDIAPIPE > JOY_CON */
    fun getEffectiveX(): Float = when {
        markerPose.detected && markerPose.area >= 1e-4f -> markerPose.x
        mediaPipe.hasHand && mediaPipe.confidence > 0.5f -> mediaPipe.palmX
        else -> 0.5f // fallback
    }

    fun getEffectiveY(): Float = when {
        markerPose.detected && markerPose.area >= 1e-4f -> markerPose.y
        mediaPipe.hasHand && mediaPipe.confidence > 0.5f -> mediaPipe.palmY
        else -> 0.5f
    }

    fun getEffectiveArea(): Float = markerPose.area

    /** Глубина от area markers: sqrt(area/area0) */
    fun getEffectiveZ(area0: Float = 0.01f): Float {
        val areaRatio = sqrt(coerceAtLeast(markerPose.area / area0, 1e-4f))
        return (areaRatio - 1f).coerceIn(-1f, 1f)
    }

    /** Есть лиGesture "grab" от MediaPipe или Joy-Con */
    fun getGrabIntensity(): Float {
        // Priority: MediaPipe gesture > Joy-Con trigger
        val mpGrab = when (mediaPipe.gesture) {
            "closed", "fist" -> 1.0f
            "pointing" -> 0.7f
            else -> 0f
        }
        val jcGrab = joyConInput.triggerHeld(0.toInt()) + joyConInput.triggerHeld(1.toInt()) // обе руки
        return maxOf(mpGrab, jcGrab.coerceIn(0f, 1f))
    }

    /** Есть ли "pointing" gesture */
    fun isPointing(): Boolean {
        return mediaPipe.gesture == "pointing" || 
               (joyConInput.isFingerExtended(0) && !joyConInput.isFingerExtended(1)) // упрощенная проверка
    }

    /** Кол-во raised пальцев */
    fun getExtendedFingers(): Int {
        return mediaPipe.fingersExtended
    }

    /** Есть ли рука в поле зрения */
    fun isHandDetected(): Boolean = markerPose.detected || mediaPipe.hasHand
}

/** Объединенный стейт руки для SceneController. */
data class HandTrackingState(
    val x: Float = 0.5f,
    val y: Float = 0.5f,
    val area: Float = 0.01f,
    val z: Float = 0f,
    val source: HandSource = HandSource.MARKER,
    val gesture: String = "none",
  val confidence: Float = 1.0f,
    val detected: Boolean = true,
    val rawMediaPipe: MediaPipeHandResult? = null
)
class ColorMarkerTracker(
    val color: MarkerColor,
    var alphaPos: Float = 0.62f,
    var betaPos: Float = 0.15f,
    var alphaArea: Float = 0.35f,
    var betaArea: Float = 0.05f,
    var holdTimeoutSec: Float = 0.28f
) {
    private var initialized = false
    private var x = 0f
    private var y = 0f
    private var area = 0.01f
    private var vx = 0f
    private var vy = 0f
    private var vArea = 0f
    private var lastTimestamp = 0f
    private var missedSec = 0f
    private var lastBboxW = 0f
    private var lastBboxH = 0f

    var pose = MarkerPose(0f, 0f, 0.01f, detected = false)
        private set

    fun reset() {
        initialized = false
        x = 0f; y = 0f; area = 0.01f
        vx = 0f; vy = 0f; vArea = 0f
        lastTimestamp = 0f
        missedSec = 0f
        lastBboxW = 0f; lastBboxH = 0f
        pose = MarkerPose(0f, 0f, 0.01f, detected = false)
    }

    fun step(blobs: List<MarkerBlob>, timestampSec: Float): MarkerPose {
        val hasPrev = lastTimestamp > 0f && timestampSec > lastTimestamp
        val rawDt = if (hasPrev) (timestampSec - lastTimestamp).coerceIn(0.005f, 0.25f) else 1f / 30f
        val dt = rawDt
        lastTimestamp = timestampSec

        val predX = x + vx * dt
        val predY = y + vy * dt
        val predArea = (area + vArea * dt).coerceAtLeast(MIN_TRACK_AREA)
        val lostTooLong = !initialized || missedSec > holdTimeoutSec
        val speed = hypot(vx, vy)
        // ROI расширяется со скоростью и временем потери, а не режется жёстким лимитом.
        val roi = (0.16f + speed * (dt + 0.08f) + missedSec * (0.15f + speed * 0.4f))
            .coerceIn(0.16f, 0.90f)

        var chosen: MarkerBlob? = null
        var bestScore = Float.NEGATIVE_INFINITY
        for (b in blobs) {
            // Красный воротник/манжеты внизу кадра: жёстко отсекаем у самого низа,
            // если текущий трек не находится там же.
            if (b.y > MarkerColorConfig.BODY_REJECT_Y && predY < 0.82f) continue
            // Крупный красный блоб у корпуса при стабильном треке — почти всегда
            // воротник/манжета, а не наш маркер с плавно меняющейся площадью.
            if (!lostTooLong && initialized && b.y > 0.72f && b.area > predArea * 2.0f) continue
            val dist = hypot(b.x - predX, b.y - predY)
            var score = b.quality
            if (!lostTooLong) {
                val t = dist / roi
                score *= exp(-2.0f * t * t)
            } else {
                score *= 1f / (1f + dist * 0.8f)
            }
            score *= bodyPenalty(b.y)
            val expected = predArea.coerceAtLeast(1e-5f)
            val areaRatio = (b.area / expected).coerceAtLeast(1e-3f)
            score *= exp(-0.65f * abs(ln(areaRatio)).coerceAtMost(2f))
            // Резко выпавшие из ROI/траектории блобы не принимаем, пока трек жив.
            if (!lostTooLong && score < MIN_CANDIDATE_SCORE) continue
            if (score > bestScore) {
                bestScore = score
                chosen = b
            }
        }

        if (chosen != null) {
            val b = chosen!!
            if (!initialized || missedSec > holdTimeoutSec) {
                x = b.x
                y = b.y
                area = b.area
                vx = 0f
                vy = 0f
                vArea = 0f
                initialized = true
            } else {
                val rx = b.x - predX
                val ry = b.y - predY
                x = predX + alphaPos * rx
                y = predY + alphaPos * ry
                if (dt > 1e-4f) {
                    vx += betaPos * rx / dt
                    vy += betaPos * ry / dt
                }
                val ra = b.area - predArea
                area = (predArea + alphaArea * ra).coerceAtLeast(MIN_TRACK_AREA)
                if (dt > 1e-4f) vArea += betaArea * ra / dt
            }
            if (!x.isFinite() || !y.isFinite() || !area.isFinite()) {
                x = b.x; y = b.y; area = b.area
                vx = 0f; vy = 0f; vArea = 0f
            }
            if (!vx.isFinite()) vx = 0f
            if (!vy.isFinite()) vy = 0f
            if (!vArea.isFinite()) vArea = 0f
            missedSec = 0f
            lastBboxW = b.bboxW
            lastBboxH = b.bboxH
            val raw = RawMarkerInfo(
                x = b.x, y = b.y, area = b.area,
                bboxW = b.bboxW, bboxH = b.bboxH,
                hue = b.hue, sat = b.sat, value = b.value,
                quality = b.quality
            )
            pose = MarkerPose(
                x = x, y = y, area = area,
                vx = vx, vy = vy,
                detected = true,
                raw = raw,
                bboxW = lastBboxW,
                bboxH = lastBboxH
            )
        } else if (initialized) {
            missedSec += rawDt
            if (missedSec <= holdTimeoutSec) {
                // Кратковременная потеря/перекрытие/смаз: продолжаем по инерции.
                x = predX
                y = predY
                area = predArea
                val decay = exp(-3.2f * dt)
                vx *= decay
                vy *= decay
                vArea *= decay
                pose = MarkerPose(
                    x = x, y = y, area = area,
                    vx = vx, vy = vy,
                    detected = true,
                    raw = null,
                    bboxW = lastBboxW,
                    bboxH = lastBboxH
                )
            } else {
                vx = 0f; vy = 0f; vArea = 0f
                pose = MarkerPose(
                    x = x, y = y, area = area,
                    vx = 0f, vy = 0f,
                    detected = false,
                    raw = null,
                    bboxW = lastBboxW,
                    bboxH = lastBboxH
                )
            }
        } else {
            missedSec += rawDt
            pose = MarkerPose(
                x = predX, y = predY, area = area.coerceAtLeast(MIN_TRACK_AREA),
                vx = 0f, vy = 0f, detected = false,
                raw = null, bboxW = 0f, bboxH = 0f
            )
        }
        return pose
    }

    private fun bodyPenalty(y: Float): Float {
        val start = MarkerColorConfig.BODY_PENALTY_START
        if (y <= start) return 1f
        val t = ((y - start) / (1f - start)).coerceIn(0f, 1f)
        return (1f - 0.85f * t * t).coerceAtLeast(0.12f)
    }

    companion object {
        const val MIN_TRACK_AREA = 1e-5f
        const val MIN_CANDIDATE_SCORE = 0.015f
    }
}

/** Два независимых трекера: Left = cyan/blue, Right = red. */
class MarkerTrackingPipeline(
    val detector: MarkerDetector = MarkerDetector(),
    val leftTracker: ColorMarkerTracker = ColorMarkerTracker(MarkerColor.CYAN),
    val rightTracker: ColorMarkerTracker = ColorMarkerTracker(MarkerColor.RED)
) {
    fun update(
        frame: MarkerHsvFrame,
        timestampSec: Float,
        rotationDegrees: Int = 0,
        mirrorX: Boolean = true
    ): HandTrackFrame {
        val detections = detector.detect(frame)
        val cyan = detections.cyan.map { it.transformed(rotationDegrees, mirrorX) }
        val red = detections.red.map { it.transformed(rotationDegrees, mirrorX) }
        val left = leftTracker.step(cyan, timestampSec)
        val right = rightTracker.step(red, timestampSec)
        return HandTrackFrame(left, right, timestampSec)
    }

    fun reset() {
        detector.reset()
        leftTracker.reset()
        rightTracker.reset()
    }
}
