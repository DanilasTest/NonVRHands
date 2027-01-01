package com.joyconhands

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.exp

// ============================================================
// Чистая логика ввода Joy-Con (без Android-зависимостей)
// ============================================================
enum class InputButton {
    A, B, X, Y,
    DPAD_UP, DPAD_DOWN, DPAD_LEFT, DPAD_RIGHT,
    L1, R1, ZL, ZR, L3, R3
}

/**
 * Обход отсутствия BTN_DPAD_* в Generic.kl для hid-nintendo:
 * при KEYCODE_UNKNOWN драйвер отдаёт Linux scanCode 544..547.
 */
fun scanCodeToButton(scanCode: Int): InputButton? = when (scanCode) {
    544 -> InputButton.DPAD_UP
    545 -> InputButton.DPAD_DOWN
    546 -> InputButton.DPAD_LEFT
    547 -> InputButton.DPAD_RIGHT
    else -> null
}

/** Состояние кнопок и осей каждой Joy-Con (side: -1 = левая, +1 = правая). */
class HandInputState {
    private val pressedButtons = Array(2) { BooleanArray(InputButton.values().size) }
    // Итоговые сгибы 4 пальцев, вычисляются из pressedButtons.
    private val pressed = Array(2) { BooleanArray(FINGER_COUNT) }
    private val hatX = FloatArray(2)
    private val hatY = FloatArray(2)
    private val stickX = FloatArray(2)
    private val stickY = FloatArray(2)

    private fun idx(side: Int) = if (side < 0) 0 else 1

    fun press(side: Int, button: InputButton, down: Boolean) {
        pressedButtons[idx(side)][button.ordinal] = down
        rebuildFingers(idx(side))
    }

    private fun rebuildFingers(i: Int) {
        for (f in 0 until FINGER_COUNT) pressed[i][f] = false
        for (b in InputButton.values()) {
            if (pressedButtons[i][b.ordinal]) {
                val finger = fingerFor(b)
                if (finger >= 0) pressed[i][finger] = true
            }
        }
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

    fun isButtonPressed(side: Int, button: InputButton): Boolean =
        pressedButtons[idx(side)][button.ordinal]

    /** Курок захвата предмета: ZL для левой руки, ZR для правой. */
    fun triggerHeld(side: Int): Boolean =
        isButtonPressed(side, if (side < 0) InputButton.ZL else InputButton.ZR)

    /** Кнопка сброса центрального угла вращения: L3 / R3. */
    fun resetHeld(side: Int): Boolean =
        isButtonPressed(side, if (side < 0) InputButton.L3 else InputButton.R3)

    fun updateAxes(side: Int, hx: Float, hy: Float, sx: Float, sy: Float) {
        val i = idx(side)
        hatX[i] = hx
        hatY[i] = hy
        stickX[i] = sx
        stickY[i] = sy
    }

    fun stickX(side: Int): Float = stickX[idx(side)]
    fun stickY(side: Int): Float = stickY[idx(side)]
    fun hatX(side: Int): Float = hatX[idx(side)]
    fun hatY(side: Int): Float = hatY[idx(side)]

    /** Сброс ввода одной стороны (например, при отключении Joy-Con/USB). */
    fun releaseSide(side: Int) {
        val i = idx(side)
        for (f in 0 until FINGER_COUNT) pressed[i][f] = false
        for (b in pressedButtons[i].indices) pressedButtons[i][b] = false
        hatX[i] = 0f; hatY[i] = 0f; stickX[i] = 0f; stickY[i] = 0f
    }

    fun reset() {
        for (i in 0..1) {
            for (f in 0 until FINGER_COUNT) pressed[i][f] = false
            for (b in pressedButtons[i].indices) pressedButtons[i][b] = false
            hatX[i] = 0f; hatY[i] = 0f; stickX[i] = 0f; stickY[i] = 0f
        }
    }

    /** Итоговый набор согнутых пальцев: кнопки + (опционально) направление стика/крестовины. */
    fun computeTargets(side: Int, useAxes: Boolean, out: BooleanArray) {
        val i = idx(side)
        rebuildFingers(i)
        for (f in 0 until FINGER_COUNT) out[f] = if (f < out.size) pressed[i][f] else false
        if (!useAxes) return
        // Если активна крестовина/hat — используем только её (никакого дрейфа стика).
        val hatActive = abs(hatX[i]) > 0.5f || abs(hatY[i]) > 0.5f
        val ax = if (hatActive) hatX[i] else if (abs(stickX[i]) > 0.5f) stickX[i] else 0f
        val ay = if (hatActive) hatY[i] else if (abs(stickY[i]) > 0.5f) stickY[i] else 0f
        if (ax < 0f) out[FINGER_INDEX] = true
        if (ax > 0f) out[FINGER_RING] = true
        if (ay < 0f) out[FINGER_MIDDLE] = true
        if (ay > 0f) out[FINGER_THUMB] = true
    }
}

/** Камера плавно следует за центром двух рук и их средним направлением. */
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
