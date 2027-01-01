package com.joyconhands

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs

class InputMappingTest {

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
        assertTrue(s.triggerHeld(-1))
        assertFalse(s.triggerHeld(1))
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
    fun scanCodeMapsDpadWorkaround() {
        assertEquals(InputButton.DPAD_UP, scanCodeToButton(544))
        assertEquals(InputButton.DPAD_DOWN, scanCodeToButton(545))
        assertEquals(InputButton.DPAD_LEFT, scanCodeToButton(546))
        assertEquals(InputButton.DPAD_RIGHT, scanCodeToButton(547))
        assertNull(scanCodeToButton(0))
        assertNull(scanCodeToButton(548))
    }

    @Test
    fun releaseSideClearsOnlyOneHand() {
        val s = HandInputState()
        s.press(-1, InputButton.ZL, true)
        s.press(1, InputButton.ZR, true)
        s.updateAxes(-1, 1f, 0f, 0.8f, 0.1f)
        s.updateAxes(1, 0f, 0f, 0f, 0.9f)
        s.releaseSide(-1)
        val out = BooleanArray(FINGER_COUNT)
        s.computeTargets(-1, true, out)
        assertFalse(out.any { it })
        assertFalse(s.triggerHeld(-1))
        assertEquals(0f, s.hatX(-1), 0f)
        assertEquals(0f, s.stickX(-1), 0f)
        s.computeTargets(1, false, out)
        assertTrue(out[FINGER_THUMB])
        assertTrue(s.triggerHeld(1))
        assertEquals(0.9f, s.stickY(1), 1e-5f)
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
