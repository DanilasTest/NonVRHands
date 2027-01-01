package com.joyconhands

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sqrt

class Math3DTest {

    private fun assertNear(expected: Float, actual: Float, eps: Float = 1e-4f) {
        assertTrue("expected $expected, got $actual", abs(expected - actual) <= eps)
    }

    private fun assertVec(expected: V3, actual: V3, eps: Float = 1e-4f) {
        assertNear(expected.x, actual.x, eps)
        assertNear(expected.y, actual.y, eps)
        assertNear(expected.z, actual.z, eps)
    }

    @Test
    fun vectorOps() {
        val a = V3(1f, 2f, 3f)
        val b = V3(4f, -5f, 6f)
        assertEquals(12f, a.dot(b), 1e-5f)
        assertVec(V3(27f, 6f, -13f), a.cross(b))
        assertVec(V3(5f, -3f, 9f), a + b)
        assertVec(V3(-3f, 7f, -3f), a - b)
        assertNear(sqrt(14f), a.len())
        assertNear(1f, a.norm().len())
        assertVec(V3(0f, 0f, 1f), V3.ZERO.norm())
        assertVec(V3(2f, 0f, 0f), V3(4f, 0f, 0f).clampLen(2f))
    }

    @Test
    fun quaternionRotate() {
        val q = Quat.fromAxisAngle(V3(0f, 0f, 1f), (PI / 2).toFloat())
        assertVec(V3(0f, 1f, 0f), q.rotate(V3(1f, 0f, 0f)))
        assertVec(V3(1f, 0f, 0f), q.rotateInv(V3(0f, 1f, 0f)))
        assertVec(V3(1f, 0f, 0f), Quat.ID.rotate(V3(1f, 0f, 0f)))
    }

    @Test
    fun quaternionCompositionAndIntegration() {
        val qx = Quat.fromAxisAngle(V3(1f, 0f, 0f), (PI / 2).toFloat())
        val qy = Quat.fromAxisAngle(V3(0f, 1f, 0f), (PI / 2).toFloat())
        val composed = qy.mul(qx)
        // Сначала поворот вокруг X (ось X неподвижна), затем вокруг Y: X -> -Z.
        assertVec(V3(0f, 0f, -1f), composed.rotate(V3(1f, 0f, 0f)))
        assertNear(1f, composed.norm().w.let { it * it + composed.x * composed.x + composed.y * composed.y + composed.z * composed.z })

        val start = Quat.ID
        val integrated = start.integrateLocal(V3(0f, 0f, (PI / 2).toFloat()), 1f)
        assertVec(V3(0f, 1f, 0f), integrated.rotate(V3(1f, 0f, 0f)))

        val worldIntegrated = start.integrateWorld(V3(0f, 0f, (PI / 2).toFloat()), 1f)
        assertVec(V3(0f, 1f, 0f), worldIntegrated.rotate(V3(1f, 0f, 0f)))
    }

    @Test
    fun slerpAndNlerpStayNormalized() {
        val a = Quat.ID
        val b = Quat.fromAxisAngle(V3(0f, 1f, 0f), PI.toFloat())
        val mid = Quat.slerp(a, b, 0.5f)
        assertNear(1f, mid.x * mid.x + mid.y * mid.y + mid.z * mid.z + mid.w * mid.w)
        assertVec(V3(0f, 0f, -1f), mid.rotate(V3(0f, 0f, 1f)), 1e-3f)
        val n = Quat.nlerp(a, b, 0.5f)
        assertNear(1f, n.x * n.x + n.y * n.y + n.z * n.z + n.w * n.w)
        // Близкие кватернионы: nlerp совпадает с линейной интерполяцией по направлению.
        val c = Quat.fromAxisAngle(V3(0f, 1f, 0f), 0.1f)
        assertNear(Quat.slerp(a, c, 0.3f).w, Quat.nlerp(a, c, 0.3f).w, 1e-3f)
    }

    @Test
    fun cameraProjectsAheadOfTarget() {
        val cam = Camera()
        cam.setViewport(1920f, 1080f, 52f)
        cam.lookAt(V3(0f, 0f, 0f), 4f, 0f, 0f)
        val center = cam.project(V3(0f, 0f, 0f))
        assertNotNull(center)
        assertNear(960f, center!!.x, 0.01f)
        assertNear(540f, center.y, 0.01f)
        assertNear(4f, center.z, 1e-3f)
        // Точка правее цели на экране тоже правее центра.
        val right = cam.project(V3(1f, 0f, 0f))
        assertNotNull(right)
        assertTrue(right!!.x > center.x)
        // Точка за камерой отсекается.
        assertNull(cam.project(V3(0f, 0f, 10f)))
    }
}
