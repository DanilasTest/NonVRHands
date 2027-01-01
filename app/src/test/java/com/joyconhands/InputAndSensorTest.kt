package com.joyconhands

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs

class InputAndSensorTest {

    @Test
    fun buttonMappingCoversFourFingers() {
        val s = HandInputState()
        s.press(1, InputButton.A, true)
        s.press(1, InputButton.Y, true)
        s.press(1, InputButton.X, true)
        s.press(1, InputButton.B, true)
        val out = BooleanArray(FINGER_COUNT)
        s.computeTargets(1, useAxes = false, out = out)
        assertTrue(out.all { it })
        assertTrue(out.size == 4)
        s.press(1, InputButton.X, false)
        s.computeTargets(1, false, out)
        assertFalse(out[FINGER_MIDDLE])
        assertTrue(out[FINGER_INDEX] && out[FINGER_RING] && out[FINGER_THUMB])
    }

    @Test
    fun zlAndZrCurlThumbOnly() {
        val s = HandInputState()
        val out = BooleanArray(FINGER_COUNT)
        s.press(-1, InputButton.ZL, true)
        s.computeTargets(-1, false, out)
        assertTrue(out[FINGER_THUMB])
        assertFalse(out[FINGER_INDEX] || out[FINGER_MIDDLE] || out[FINGER_RING])
        s.press(-1, InputButton.ZL, false)
        s.press(1, InputButton.ZR, true)
        s.computeTargets(1, false, out)
        assertTrue(out[FINGER_THUMB])
        assertFalse(out[FINGER_INDEX] || out[FINGER_MIDDLE] || out[FINGER_RING])
        // L1/R1 и клик стика тоже дают большой палец, а не удалённый мизинец.
        s.press(1, InputButton.R1, true)
        s.computeTargets(1, false, out)
        assertTrue(out[FINGER_THUMB])
    }

    @Test
    fun leftStickAndHatDriveFingers() {
        val s = HandInputState()
        val out = BooleanArray(FINGER_COUNT)
        s.updateAxes(-1, 0f, -0.9f, 0f, -0.9f) // вверх
        s.computeTargets(-1, useAxes = true, out = out)
        assertTrue(out[FINGER_MIDDLE])
        assertFalse(out[FINGER_THUMB])
        s.updateAxes(-1, 0f, 0f, 0.9f, 0f) // стик вправо
        s.computeTargets(-1, true, out)
        assertTrue(out[FINGER_RING])
        assertFalse(out[FINGER_MIDDLE])
        // Для правой руки оси игнорируются.
        s.computeTargets(1, false, out)
        assertFalse(out.any { it })
        s.reset()
        s.computeTargets(-1, true, out)
        assertFalse(out.any { it })
    }

    @Test
    fun hatHasPriorityOverStickDrift() {
        val s = HandInputState()
        val out = BooleanArray(FINGER_COUNT)
        // D-pad вверх + дрейф стика вправо — должен согнуться только средний палец.
        s.updateAxes(-1, 0f, -1f, 0.7f, 0.1f)
        s.computeTargets(-1, true, out)
        assertTrue(out[FINGER_MIDDLE])
        assertFalse(out[FINGER_RING] || out[FINGER_INDEX] || out[FINGER_THUMB])
        // Все 4 направления крестовины.
        s.updateAxes(-1, 1f, 0f, 0f, 0f)
        s.computeTargets(-1, true, out)
        assertTrue(out[FINGER_RING])
        s.updateAxes(-1, -1f, 0f, 0f, 0f)
        s.computeTargets(-1, true, out)
        assertTrue(out[FINGER_INDEX])
        s.updateAxes(-1, 0f, 1f, 0f, 0f)
        s.computeTargets(-1, true, out)
        assertTrue(out[FINGER_THUMB])
    }

    @Test
    fun sensorGyroIntegrationIsTimestampBased() {
        val speed = (PI / 2).toFloat()
        // Редкие события по 50 мс (20 шагов = 1 с).
        val a = SensorFusion()
        var ts = 0L
        a.updateGyro(ts, 0f, speed, 0f)
        repeat(20) {
            ts += 50_000_000L
            a.updateGyro(ts, 0f, speed, 0f)
        }
        // Частые события по 20 мс (50 шагов = те же 1 с).
        val b = SensorFusion()
        var ts2 = 0L
        b.updateGyro(ts2, 0f, speed, 0f)
        repeat(50) {
            ts2 += 20_000_000L
            b.updateGyro(ts2, 0f, speed, 0f)
        }
        assertEquals(a.quat.angle(), b.quat.angle(), 0.01f)
        assertEquals((PI / 2).toFloat(), a.quat.angle(), 0.02f)
        // Поворот на 90° вокруг Y переводит X в -Z.
        val rotated = a.quat.rotate(V3(1f, 0f, 0f))
        assertTrue(abs(rotated.x) < 0.05f)
        assertTrue(abs(rotated.z + 1f) < 0.05f)
    }

    @Test
    fun accelerometerCorrectsDriftButKeepsConsistency() {
        val f = SensorFusion()
        // Истинный наклон 0.3 рад, но гироскоп «уехал» до 0.6 рад (дрейф).
        f.quat = Quat.fromAxisAngle(V3(0f, 0f, 1f), 0.6f)
        val trueLocalUp = Quat.fromAxisAngle(V3(0f, 0f, 1f), -0.3f).rotate(V3.UP)
        val before = f.quat.rotate(trueLocalUp)
        assertTrue(before.y < 0.97f)
        repeat(180) { i ->
            f.updateAccel((i + 1) * 16_000_000L, trueLocalUp.x, trueLocalUp.y, trueLocalUp.z)
        }
        val after = f.quat.rotate(trueLocalUp)
        assertTrue("worldUp=$after", after.y > 0.99f)
        // Угол кватерниона должен стать близок к истинному 0.3 рад.
        assertTrue(abs(f.quat.angle() - 0.3f) < 0.05f)
    }

    @Test
    fun offsetFollowsOrientationAndIsClamped() {
        val f = SensorFusion()
        f.updateGyro(1_000_000L, 0f, 0f, 0f)
        f.updateGyro(1_000_000_000L, 0f, 0f, 0f)
        val start = f.offset
        f.quat = Quat.fromAxisAngle(V3(0f, 1f, 0f), (PI / 2).toFloat())
        repeat(120) { f.updateOffset(1f / 60f) }
        assertTrue("offset=${f.offset}", f.offset.len() > 0.2f)
        assertTrue(f.offset.len() <= f.offsetRange + 1e-4f)
        assertTrue(start.len() < 1e-6f)
    }

    @Test
    fun cameraRigFollowsHandsAndTurnsShortestWay() {
        val rig = CameraRig()
        rig.yaw = 3.0f
        repeat(180) {
            rig.update(1f / 60f, V3(1f, 0.5f, -0.5f), V3(-0.2f, 0f, -1f))
        }
        assertTrue(abs(rig.target.x - 1f) < 0.02f)
        assertTrue(abs(rig.target.y - 0.5f) < 0.02f)
        assertTrue(abs(rig.target.z + 0.5f) < 0.02f)
        val expected = kotlin.math.atan2(-0.2f, -1f)
        var d = wrap(expected - rig.yaw)
        assertTrue("yaw=${rig.yaw}", abs(d) < 0.02f)
    }

    private fun wrap(a: Float): Float {
        var v = a
        val twoPi = (2.0 * PI).toFloat()
        while (v > PI) v -= twoPi
        while (v < -PI) v += twoPi
        return v
    }
}
