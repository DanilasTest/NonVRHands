package com.joyconhands

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max

/** Точка кисти из MediaPipe (нормализованные координаты кадра). */
data class Landmark3(val x: Float, val y: Float, val z: Float)

/** Положение и ориентация ладони после зеркалирования и сглаживания. */
data class PalmPose(
    val x: Float,
    val y: Float,
    val z: Float,
    val quat: Quat,
    val detected: Boolean
)

data class HandTrackFrame(val left: PalmPose, val right: PalmPose)

/** One Euro Filter для подавления дрожания координат и глубины. */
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

object HandPoseEstimator {
    const val LANDMARK_COUNT = 21
    const val SPAN_FAR = 0.06f
    const val SPAN_NEAR = 0.20f

    /**
     * Позиция ладони: среднее точек 0 (запястье) и 9 (основание среднего пальца),
     * X зеркалируется (1 - x). Глубина Z оценивается по видимому расстоянию 0-9.
     * Ориентация — по треугольнику 0 (запястье), 5 (указательный), 17 (мизинец).
     */
    fun rawPose(points: List<Landmark3>): PalmPose? {
        if (points.size < LANDMARK_COUNT) return null
        val wrist = points[0]
        val indexBase = points[5]
        val middleBase = points[9]
        val pinkyBase = points[17]

        val mx0 = 1f - wrist.x
        val mx9 = 1f - middleBase.x
        val x = (mx0 + mx9) * 0.5f
        val y = (wrist.y + middleBase.y) * 0.5f

        val span = hypot(middleBase.x - wrist.x, middleBase.y - wrist.y)
        val depth = ((span - SPAN_FAR) / (SPAN_NEAR - SPAN_FAR)).coerceIn(0f, 1f)

        // Векторы треугольника ладони в зеркальных координатах кадра.
        val p0 = V3(1f - wrist.x, wrist.y, wrist.z)
        val p5 = V3(1f - indexBase.x, indexBase.y, indexBase.z)
        val p17 = V3(1f - pinkyBase.x, pinkyBase.y, pinkyBase.z)
        val a = p5 - p0
        val b = p17 - p0

        var quat = Quat.ID
        if (a.lenSq() > 1e-8f && b.lenSq() > 1e-8f) {
            val xRaw = (a - b).normOr(V3.RIGHT)
            var yAxis = (a + b).normOr(V3.UP)
            yAxis = (yAxis - xRaw * yAxis.dot(xRaw)).normOr(V3.UP)
            val zRaw = xRaw.cross(yAxis).normOr(V3.FWD)
            val xAxis = yAxis.cross(zRaw).normOr(V3.RIGHT)

            // Оси камеры (X вправо, Y вниз, Z от камеры) -> мировые оси сцены
            // (X вправо, Y вверх от стола, Z к пользователю).
            fun toWorld(v: V3) = V3(v.x, -v.z, v.y)
            quat = Quat.fromBasis(toWorld(xAxis), toWorld(yAxis), toWorld(zRaw))
        }
        return PalmPose(x, y, depth, quat, true)
    }
}

/** Сглаживание двух рук и распределение на левую/правую. */
class HandTrackerState {
    private val lx = OneEuroFilter()
    private val ly = OneEuroFilter()
    private val lz = OneEuroFilter()
    private val rx = OneEuroFilter()
    private val ry = OneEuroFilter()
    private val rz = OneEuroFilter()

    private var leftPose = PalmPose(0.25f, 0.5f, 0.5f, Quat.ID, false)
    private var rightPose = PalmPose(0.75f, 0.5f, 0.5f, Quat.ID, false)
    private var lastTimestamp = 0f

    var frame = HandTrackFrame(leftPose, rightPose)
        private set

    fun update(rawHands: List<List<Landmark3>>, timestampSec: Float): HandTrackFrame {
        val dt = if (lastTimestamp == 0f) 1f / 30f else (timestampSec - lastTimestamp).coerceIn(0.005f, 0.1f)
        lastTimestamp = timestampSec

        val poses = rawHands.mapNotNull { HandPoseEstimator.rawPose(it) }.sortedBy { it.x }
        var rawLeft: PalmPose? = null
        var rawRight: PalmPose? = null
        if (poses.size == 1) {
            if (poses[0].x < 0.5f) rawLeft = poses[0] else rawRight = poses[0]
        } else if (poses.size >= 2) {
            rawLeft = poses.first()
            rawRight = poses.last()
        }

        leftPose = smoothSide(rawLeft, leftPose, lx, ly, lz, dt)
        rightPose = smoothSide(rawRight, rightPose, rx, ry, rz, dt)
        frame = HandTrackFrame(leftPose, rightPose)
        return frame
    }

    private fun smoothSide(
        raw: PalmPose?,
        prev: PalmPose,
        fx: OneEuroFilter,
        fy: OneEuroFilter,
        fz: OneEuroFilter,
        dt: Float
    ): PalmPose {
        if (raw == null) return prev.copy(detected = false)
        val sx = fx.update(raw.x, dt)
        val sy = fy.update(raw.y, dt)
        val sz = fz.update(raw.z, dt)
        val kRot = (1f - exp(-14f * dt)).coerceIn(0.05f, 0.6f)
        val q = if (prev.detected) Quat.slerp(prev.quat, raw.quat, kRot) else raw.quat
        return PalmPose(sx, sy, sz, q, true)
    }

    fun reset() {
        lx.reset(); ly.reset(); lz.reset()
        rx.reset(); ry.reset(); rz.reset()
        lastTimestamp = 0f
        leftPose = PalmPose(0.25f, 0.5f, 0.5f, Quat.ID, false)
        rightPose = PalmPose(0.75f, 0.5f, 0.5f, Quat.ID, false)
        frame = HandTrackFrame(leftPose, rightPose)
    }
}
