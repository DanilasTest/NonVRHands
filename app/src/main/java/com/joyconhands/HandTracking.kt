package com.joyconhands

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max

/** Точка кисти из MediaPipe (нормализованные координаты кадра). */
data class Landmark3(val x: Float, val y: Float, val z: Float)

/**
 * Положение и ориентация ладони после зеркалирования и сглаживания.
 * x/y — нормализованный кадр (x уже зеркальный), z — глубина 0..1,
 * span — видимый размер ладони (расстояние 0–9) для расчёта глубины по масштабу.
 */
data class PalmPose(
    val x: Float,
    val y: Float,
    val z: Float,
    val quat: Quat,
    val detected: Boolean,
    val span: Float = 0f
)

data class HandTrackFrame(
    val left: PalmPose,
    val right: PalmPose,
    val timestampSec: Float = 0f
)

/** Адаптивный One Euro Filter для подавления дрожания и отсутствия отставания при взмахе. */
class OneEuroFilter(
    var minCutoff: Float = 0.8f,
    var beta: Float = 0.15f,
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
     * X зеркалируется (1 - x) под фронтальную камеру. Глубина Z оценивается по
     * видимому расстоянию 0-9; span сохраняется для калибровки масштаба.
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
        return PalmPose(x, y, depth, quat, true, span)
    }
}

/**
 * Стабилизация двух рук:
 * - сопоставление кистей с прошлыми позициями nearest-neighbor + гистерезис смены
 *   стороны на несколько кадров (руки не меняются местами при скрещивании);
 * - отдельные адаптивные One-Euro фильтры X/Y/Z/масштаба;
 * - отбрасывание выбросов по максимальной скорости за кадр;
 * - инерционное удержание до holdTimeoutSec при кратковременной потере;
 * - мягкое ограничение координат у краёв кадра.
 */
class HandTrackerState(
    var holdTimeoutSec: Float = 0.30f,
    var maxSpeedPerSec: Float = 2.6f,
    var maxJumpFloor: Float = 0.12f,
    var swapHysteresisFrames: Int = 3
) {
    private class SideState(initialX: Float, initialY: Float, initialZ: Float) {
        // minCutoff 0.8 / beta 0.15 для X/Y; 0.6 / 0.10 для глубины/масштаба.
        val fx = OneEuroFilter(0.8f, 0.15f, 1.0f)
        val fy = OneEuroFilter(0.8f, 0.15f, 1.0f)
        val fz = OneEuroFilter(0.6f, 0.10f, 1.0f)
        val fSpan = OneEuroFilter(0.6f, 0.10f, 1.0f)
        var pose = PalmPose(initialX, initialY, initialZ, Quat.ID, false)
        var vx = 0f
        var vy = 0f
        var holdElapsed = 0f
        var everTracked = false
        var rejectedFrames = 0
        var wasLost = false
        var forceSnap = false
        // Сырая траектория для nearest-neighbor и прогноза при скрещивании.
        var hasLastRaw = false
        var lastRawX = 0f
        var lastRawY = 0f
        var rawVx = 0f
        var rawVy = 0f
        var lastRawTime = 0f
    }

    private val left = SideState(0.25f, 0.5f, 0.5f)
    private val right = SideState(0.75f, 0.5f, 0.5f)
    private var lastTimestamp = 0f
    private var swapCandidateFrames = 0
    private var preferSwap = false

    var frame = HandTrackFrame(left.pose, right.pose)
        private set

    fun update(rawHands: List<List<Landmark3>>, timestampSec: Float): HandTrackFrame {
        val dt = if (lastTimestamp == 0f) 1f / 30f else (timestampSec - lastTimestamp).coerceIn(0.005f, 0.1f)
        val rawDt = if (lastTimestamp == 0f) 1f / 30f else (timestampSec - lastTimestamp).coerceAtLeast(0.005f)
        lastTimestamp = timestampSec

        val poses = rawHands.mapNotNull { HandPoseEstimator.rawPose(it) }.sortedBy { it.x }
        var rawLeft: PalmPose? = null
        var rawRight: PalmPose? = null

        if (poses.size == 1) {
            val p = poses[0]
            val dL = distToSide(p, left, timestampSec)
            val dR = distToSide(p, right, timestampSec)
            when {
                left.everTracked && right.everTracked -> if (dL <= dR) rawLeft = p else rawRight = p
                left.everTracked -> if (dL < 0.25f || p.x < 0.5f) rawLeft = p else rawRight = p
                right.everTracked -> if (dR < 0.25f || p.x >= 0.5f) rawRight = p else rawLeft = p
                p.x < 0.5f -> rawLeft = p
                else -> rawRight = p
            }
        } else if (poses.size >= 2) {
            val p0 = poses[0]
            val p1 = poses[1]
            // Nearest-neighbor по прогнозу сырой позиции с учётом скорости:
            // при скрещивании кисти не путаются местами.
            val costNormal = distToSide(p0, left, timestampSec) + distToSide(p1, right, timestampSec)
            val costSwap = distToSide(p0, right, timestampSec) + distToSide(p1, left, timestampSec)
            val bothTracked = left.everTracked && right.everTracked
            var pendingHold = false
            if (!bothTracked) {
                preferSwap = costSwap < costNormal
                swapCandidateFrames = 0
            } else {
                // Гистерезис: смена соответствия рук принимается только после
                // нескольких подряд кадров с устойчиво лучшим сопоставлением.
                val wantSwap = costSwap < costNormal
                if (wantSwap != preferSwap) {
                    swapCandidateFrames++
                    if (swapCandidateFrames >= swapHysteresisFrames) {
                        preferSwap = wantSwap
                        swapCandidateFrames = 0
                        left.forceSnap = true
                        right.forceSnap = true
                    } else {
                        pendingHold = true
                    }
                } else {
                    swapCandidateFrames = 0
                }
            }
            if (pendingHold) {
                // Короткая задержка перед сменой соответствия: ведём кисти по
                // инерции, не назначая их заведомо неверной стороне.
                left.forceSnap = true
                right.forceSnap = true
            } else if (preferSwap) {
                rawLeft = p1
                rawRight = p0
            } else {
                rawLeft = p0
                rawRight = p1
            }
        }

        // Проверка выброса по допустимой скорости за кадр.
        rawLeft = rejectOutlier(rawLeft, left, timestampSec)
        rawRight = rejectOutlier(rawRight, right, timestampSec)

        val holdDt = rawDt.coerceAtMost(0.5f)
        left.pose = smoothSide(left, rawLeft, dt, holdDt, timestampSec)
        right.pose = smoothSide(right, rawRight, dt, holdDt, timestampSec)
        frame = HandTrackFrame(left.pose, right.pose, timestampSec)
        return frame
    }

    private fun distSq(a: PalmPose, b: PalmPose): Float {
        val dx = a.x - b.x
        val dy = a.y - b.y
        return dx * dx + dy * dy
    }

    private fun distToSide(p: PalmPose, side: SideState, now: Float): Float {
        if (side.hasLastRaw) {
            val elapsed = (now - side.lastRawTime).coerceIn(0f, 0.25f)
            val px = side.lastRawX + side.rawVx * elapsed
            val py = side.lastRawY + side.rawVy * elapsed
            val dx = p.x - px
            val dy = p.y - py
            return dx * dx + dy * dy
        }
        return distSq(p, side.pose)
    }

    private fun rejectOutlier(raw: PalmPose?, side: SideState, now: Float): PalmPose? {
        if (raw == null) return null
        if (!side.everTracked || !side.hasLastRaw || side.rejectedFrames >= 3) {
            side.rejectedFrames = 0
            return raw
        }
        val elapsed = (now - side.lastRawTime).coerceIn(0.005f, 0.25f)
        val px = side.lastRawX + side.rawVx * elapsed
        val py = side.lastRawY + side.rawVy * elapsed
        val jump = hypot(raw.x - px, raw.y - py)
        val maxJump = max(maxJumpFloor, maxSpeedPerSec * elapsed)
        if (jump > maxJump) {
            side.rejectedFrames++
            return null
        }
        side.rejectedFrames = 0
        return raw
    }

    private fun recordRaw(side: SideState, raw: PalmPose, now: Float) {
        if (side.hasLastRaw) {
            val elapsed = (now - side.lastRawTime).coerceIn(0.005f, 0.25f)
            val nvx = ((raw.x - side.lastRawX) / elapsed).coerceIn(-3f, 3f)
            val nvy = ((raw.y - side.lastRawY) / elapsed).coerceIn(-3f, 3f)
            side.rawVx += (nvx - side.rawVx) * 0.65f
            side.rawVy += (nvy - side.rawVy) * 0.65f
        } else {
            side.rawVx = 0f
            side.rawVy = 0f
        }
        side.lastRawX = raw.x
        side.lastRawY = raw.y
        side.lastRawTime = now
        side.hasLastRaw = true
    }

    private fun smoothSide(side: SideState, raw: PalmPose?, dt: Float, holdDt: Float, now: Float): PalmPose {
        val prev = side.pose
        if (raw != null) {
            recordRaw(side, raw, now)
            if (!prev.detected || side.wasLost || side.forceSnap) {
                side.fx.reset(); side.fy.reset(); side.fz.reset(); side.fSpan.reset()
                side.vx = 0f; side.vy = 0f
                side.wasLost = false
                side.forceSnap = false
            }
            val spanIn = spanOf(raw)
            val sx = softClamp(side.fx.update(raw.x, dt))
            val sy = softClamp(side.fy.update(raw.y, dt))
            val sz = side.fz.update(raw.z, dt).coerceIn(0f, 1f)
            val ss = side.fSpan.update(spanIn, dt).coerceAtLeast(0.01f)
            if (prev.detected) {
                val nvx = ((sx - prev.x) / max(dt, 1e-3f)).coerceIn(-3f, 3f)
                val nvy = ((sy - prev.y) / max(dt, 1e-3f)).coerceIn(-3f, 3f)
                side.vx += (nvx - side.vx) * 0.55f
                side.vy += (nvy - side.vy) * 0.55f
            } else {
                side.vx = 0f; side.vy = 0f
            }
            val kRot = (1f - exp(-14f * dt)).coerceIn(0.05f, 0.6f)
            val q = if (prev.detected) Quat.slerp(prev.quat, raw.quat, kRot) else raw.quat
            side.holdElapsed = 0f
            side.everTracked = true
            return PalmPose(sx, sy, sz, q, true, ss)
        }

        // Нет нового наблюдения: сначала удерживаем по инерции, затем скрываем.
        side.holdElapsed += holdDt
        if (prev.detected && side.holdElapsed <= holdTimeoutSec) {
            val decay = exp(-dt * 6f)
            val nx = softClamp(prev.x + side.vx * dt)
            val ny = softClamp(prev.y + side.vy * dt)
            side.vx *= decay
            side.vy *= decay
            side.everTracked = true
            return prev.copy(x = nx, y = ny, detected = true)
        }
        if (prev.detected) side.wasLost = true
        side.vx = 0f; side.vy = 0f
        // Сбрасываем фильтры, чтобы при возврате руки позиция подхватилась без рывка.
        side.fx.reset(); side.fy.reset(); side.fz.reset(); side.fSpan.reset()
        return prev.copy(detected = false)
    }

    private fun spanOf(p: PalmPose): Float =
        if (p.span > 1e-4f) p.span
        else HandPoseEstimator.SPAN_FAR + p.z.coerceIn(0f, 1f) * (HandPoseEstimator.SPAN_NEAR - HandPoseEstimator.SPAN_FAR)

    /** Мягкое ограничение у краёв кадра вместо обрыва трекинга. */
    private fun softClamp(v: Float): Float {
        val lo = 0.04f
        val hi = 0.96f
        val knee = 0.12f
        return when {
            v < lo -> (lo + (v - lo) * knee).coerceAtLeast(0.005f)
            v > hi -> (hi + (v - hi) * knee).coerceAtMost(0.995f)
            else -> v
        }
    }

    fun reset() {
        left.fx.reset(); left.fy.reset(); left.fz.reset(); left.fSpan.reset()
        right.fx.reset(); right.fy.reset(); right.fz.reset(); right.fSpan.reset()
        left.pose = PalmPose(0.25f, 0.5f, 0.5f, Quat.ID, false)
        right.pose = PalmPose(0.75f, 0.5f, 0.5f, Quat.ID, false)
        for (s in listOf(left, right)) {
            s.vx = 0f; s.vy = 0f; s.holdElapsed = 0f
            s.everTracked = false; s.wasLost = false; s.forceSnap = false
            s.rejectedFrames = 0; s.hasLastRaw = false
            s.rawVx = 0f; s.rawVy = 0f
        }
        lastTimestamp = 0f
        swapCandidateFrames = 0
        preferSwap = false
        frame = HandTrackFrame(left.pose, right.pose)
    }
}
