package com.joyconhands

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin

// ============================================================
// Чистая логика управления и сенсоров (без Android-зависимостей)
// ============================================================
enum class InputButton { A, B, X, Y, DPAD_UP, DPAD_DOWN, DPAD_LEFT, DPAD_RIGHT, L1, R1, ZL, ZR, L3, R3 }

/** Состояние кнопок и осей каждой Joy-Con (side: -1 = левая, +1 = правая). */
class HandInputState {
    private val pressed = Array(2) { BooleanArray(FINGER_COUNT) }
    private val hatX = FloatArray(2)
    private val hatY = FloatArray(2)
    private val stickX = FloatArray(2)
    private val stickY = FloatArray(2)

    private fun idx(side: Int) = if (side < 0) 0 else 1

    fun press(side: Int, button: InputButton, down: Boolean) {
        val finger = fingerFor(button)
        if (finger >= 0) pressed[idx(side)][finger] = down
    }

    /**
     * Единая раскладка на 4 пальца:
     * - лицо/крестовина: низ/влево/вверх/вправо -> большой/указательный/средний/безымянный;
     * - ZL/ZR, L/R и клик стика -> большой палец.
     */
    fun fingerFor(button: InputButton): Int = when (button) {
        InputButton.A, InputButton.DPAD_DOWN -> FINGER_THUMB
        InputButton.Y, InputButton.DPAD_LEFT -> FINGER_INDEX
        InputButton.X, InputButton.DPAD_UP -> FINGER_MIDDLE
        InputButton.B, InputButton.DPAD_RIGHT -> FINGER_RING
        InputButton.L1, InputButton.R1, InputButton.ZL, InputButton.ZR,
        InputButton.L3, InputButton.R3 -> FINGER_THUMB
    }

    fun updateAxes(side: Int, hx: Float, hy: Float, sx: Float, sy: Float) {
        val i = idx(side)
        hatX[i] = hx
        hatY[i] = hy
        stickX[i] = sx
        stickY[i] = sy
    }

    fun reset() {
        for (i in 0..1) {
            for (f in 0 until FINGER_COUNT) pressed[i][f] = false
            hatX[i] = 0f; hatY[i] = 0f; stickX[i] = 0f; stickY[i] = 0f
        }
    }

    /** Итоговый набор согнутых пальцев: кнопки + (опционально) направление стика/крестовины. */
    fun computeTargets(side: Int, useAxes: Boolean, out: BooleanArray) {
        val i = idx(side)
        for (f in 0 until FINGER_COUNT) out[f] = pressed[i][f]
        if (!useAxes) return
        // Если активна крестовина/hat — используем только её (никакого дрейфа стика).
        val hatActive = kotlin.math.abs(hatX[i]) > 0.5f || kotlin.math.abs(hatY[i]) > 0.5f
        val ax = if (hatActive) hatX[i] else if (kotlin.math.abs(stickX[i]) > 0.5f) stickX[i] else 0f
        val ay = if (hatActive) hatY[i] else if (kotlin.math.abs(stickY[i]) > 0.5f) stickY[i] else 0f
        if (ax < 0f) out[FINGER_INDEX] = true
        if (ax > 0f) out[FINGER_RING] = true
        if (ay < 0f) out[FINGER_MIDDLE] = true
        if (ay > 0f) out[FINGER_THUMB] = true
    }
}

/**
 * Сенсорный фильтр Joy-Con:
 * - гироскоп интегрируется по реальным меткам времени (рад/с, локальные оси);
 * - акселерометр мягко корректирует дрейф (комплементарный фильтр);
 * - позиция рук в пространстве следует за ориентацией контроллера.
 */
class SensorFusion {
    var quat = Quat.ID
    var offset = V3.ZERO

    private var hasGyro = false
    private var lastGyroTs = 0L
    private var lastAccelTs = 0L
    private var localUp = V3(0f, 1f, 0f)
    private var hasAccel = false

    var complementGain = 1.2f
    var accelLowPass = 6f
    var offsetRange = 0.55f
    var gyroDeadzone = 0.015f

    fun updateGyro(timestampNanos: Long, wx: Float, wy: Float, wz: Float) {
        if (hasGyro && timestampNanos > lastGyroTs) {
            val dt = ((timestampNanos - lastGyroTs) / 1_000_000_000.0).toFloat().coerceIn(0f, 0.05f)
            if (dt > 0f) {
                val w = V3(wx, wy, wz)
                if (w.len() >= gyroDeadzone) {
                    quat = quat.integrateLocal(w, dt)
                }
            }
        }
        lastGyroTs = timestampNanos
        hasGyro = true
    }

    fun updateAccel(timestampNanos: Long, ax: Float, ay: Float, az: Float) {
        val len = V3(ax, ay, az).len()
        if (len < 0.2f) return
        val measuredUp = V3(ax, ay, az) * (1f / len)
        if (!hasAccel) {
            localUp = measuredUp
            hasAccel = true
            lastAccelTs = timestampNanos
            return
        }
        var dt = 0.016f
        if (lastAccelTs != 0L && timestampNanos > lastAccelTs) {
            dt = ((timestampNanos - lastAccelTs) / 1_000_000_000.0).toFloat().coerceIn(0f, 0.05f)
        }
        lastAccelTs = timestampNanos
        val alpha = (1f - exp(-accelLowPass * dt)).coerceIn(0.01f, 0.9f)
        localUp = V3.lerp(localUp, measuredUp, alpha).normOr(V3.UP)

        // Комплементарная коррекция: worldUp = quat * localUp должен смотреть в V3.UP.
        val worldUp = quat.rotate(localUp)
        val axis = worldUp.cross(V3.UP)
        val sinAngle = axis.len()
        if (sinAngle > 1e-4f) {
            val angle = kotlin.math.asin(sinAngle.coerceIn(-1f, 1f))
            val gain = (1f - exp(-complementGain * dt)).coerceIn(0f, 0.2f)
            val correction = Quat.fromAxisAngle(axis * (1f / sinAngle), angle * gain)
            quat = correction.mul(quat)
        }
    }

    /** Плавно двигает руку в пространстве вслед за наклоном/поворотом контроллера. */
    fun updateOffset(dt: Float) {
        val fwd = quat.rotate(V3(0f, 0f, 1f))
        val target = V3(-fwd.x * offsetRange, -fwd.y * offsetRange, -fwd.z * offsetRange * 0.35f)
        val k = (1f - exp(-8f * dt)).coerceIn(0f, 0.5f)
        offset = V3.lerp(offset, target, k).clampLen(offsetRange)
    }

    fun reset() {
        quat = Quat.ID
        offset = V3.ZERO
        hasGyro = false
        lastGyroTs = 0L
        lastAccelTs = 0L
        localUp = V3(0f, 1f, 0f)
        hasAccel = false
    }
}

/** Камера следит за центром двух рук и поворачивается за их средним направлением. */
class CameraRig {
    var target = V3(0f, 0.35f, 0f)
    var yaw = 0f
    var pitch = 0.30f
    var distance = 5.4f

    fun update(dt: Float, center: V3, averageForward: V3, distScale: Float = 1f) {
        val k = (1f - exp(-5.5f * dt)).coerceIn(0f, 0.5f)
        target = V3.lerp(target, center, k)

        val fwd = V3(averageForward.x, 0f, averageForward.z)
        if (fwd.lenSq() > 1e-4f) {
            val desiredYaw = atan2(fwd.x, fwd.z)
            var diff = desiredYaw - yaw
            while (diff > Math.PI.toFloat()) diff -= (2.0 * Math.PI).toFloat()
            while (diff < -Math.PI.toFloat()) diff += (2.0 * Math.PI).toFloat()
            yaw += diff * k
        }
        distance += ((5.4f * distScale) - distance) * k
    }
}
