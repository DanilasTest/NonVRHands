package com.joyconhands

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs

class HybridControlTest {

    private fun handPoints(
        wristX: Float, wristY: Float,
        indexX: Float, indexY: Float,
        middleX: Float, middleY: Float,
        pinkyX: Float, pinkyY: Float
    ): List<Landmark3> {
        val pts = ArrayList<Landmark3>(21)
        repeat(21) { pts.add(Landmark3(0.5f, 0.5f, 0f)) }
        pts[0] = Landmark3(wristX, wristY, 0f)
        pts[5] = Landmark3(indexX, indexY, 0f)
        pts[9] = Landmark3(middleX, middleY, 0f)
        pts[17] = Landmark3(pinkyX, pinkyY, 0f)
        return pts
    }

    /** Кадр кисти с заданной зеркальной X-координатой, Y и масштабом ладони. */
    private fun handAt(mirroredX: Float, y: Float, scale: Float = 1f): List<Landmark3> {
        val rawCenter = 1f - mirroredX
        val dx = 0.04f * scale
        val dy = 0.04f * scale
        return handPoints(
            rawCenter - dx, y + dy,
            rawCenter - dx * 1.2f, y - dy * 0.6f,
            rawCenter + dx, y - dy,
            rawCenter + dx * 1.3f, y - dy * 0.2f
        )
    }

    private fun putInt16(buf: ByteArray, off: Int, v: Int) {
        buf[off] = (v and 0xFF).toByte()
        buf[off + 1] = ((v shr 8) and 0xFF).toByte()
    }

    // ------------------------------------------------------------
    // MediaPipe-геометрия руки
    // ------------------------------------------------------------
    @Test
    fun handPoseMirrorsXAndEstimatesDepthFromWristToMiddleBase() {
        val pts = handPoints(0.2f, 0.8f, 0.25f, 0.65f, 0.3f, 0.6f, 0.4f, 0.7f)
        val pose = HandPoseEstimator.rawPose(pts)
        assertNotNull(pose)
        pose!!
        assertTrue(pose.detected)
        assertEquals(1f - (0.2f + 0.3f) * 0.5f, pose.x, 1e-4f)
        assertEquals((0.8f + 0.6f) * 0.5f, pose.y, 1e-4f)
        // span 0-9 = hypot(0.1, 0.2) > SPAN_NEAR -> максимум глубины.
        assertEquals(1f, pose.z, 1e-3f)
        assertTrue(pose.span > 0.2f)
        assertEquals(1f, pose.quat.let { it.x * it.x + it.y * it.y + it.z * it.z + it.w * it.w }, 1e-3f)

        // Близкая рука: маленький span -> глубина 0.
        val farPts = handPoints(0.5f, 0.5f, 0.51f, 0.5f, 0.52f, 0.5f, 0.53f, 0.5f)
        val nearPose = HandPoseEstimator.rawPose(farPts)!!
        assertEquals(0f, nearPose.z, 1e-3f)
        // Слишком мало точек — руки нет.
        assertNull(HandPoseEstimator.rawPose(pts.take(10)))
    }

    @Test
    fun palmOrientationUsesTriangleAndChangesWithTilt() {
        val neutral = handPoints(0.3f, 0.6f, 0.4f, 0.5f, 0.5f, 0.45f, 0.6f, 0.5f)
        val tilted = handPoints(0.3f, 0.6f, 0.4f, 0.58f, 0.5f, 0.45f, 0.6f, 0.3f)
        val a = HandPoseEstimator.rawPose(neutral)!!
        val b = HandPoseEstimator.rawPose(tilted)!!
        val diff = a.quat.conj().mul(b.quat).angle()
        assertTrue("orientation should change by tilt: diff=$diff", diff > 0.05f)
    }

    @Test
    fun trackerSplitsHandsLeftRightAndHandlesMissingHand() {
        val tracker = HandTrackerState()
        // В сыром кадре фронтальной камеры левая рука имеет больший x; после зеркала — меньший.
        val rawLeft = handPoints(0.8f, 0.8f, 0.75f, 0.65f, 0.7f, 0.6f, 0.6f, 0.7f)
        val rawRight = handPoints(0.2f, 0.8f, 0.25f, 0.65f, 0.3f, 0.6f, 0.4f, 0.7f)
        val frame = tracker.update(listOf(rawRight, rawLeft), 0.033f)
        assertTrue(frame.left.detected && frame.right.detected)
        assertTrue("left x=${frame.left.x}", frame.left.x < 0.5f)
        assertTrue("right x=${frame.right.x}", frame.right.x > 0.5f)

        val one = tracker.update(listOf(rawLeft), 1.0f)
        assertTrue(one.left.detected)
        assertFalse(one.right.detected)

        val none = tracker.update(emptyList(), 2.0f)
        assertFalse(none.left.detected || none.right.detected)
    }

    @Test
    fun trackerKeepsIdentityAcrossCrossingWithHysteresis() {
        val tracker = HandTrackerState()
        var t = 0.033f
        tracker.update(listOf(handAt(0.30f, 0.5f), handAt(0.70f, 0.5f)), t)
        // Ведём левую руку вправо, правую влево; порядок детекций намеренно меняем.
        for (i in 1..14) {
            t += 0.033f
            val p = i / 14f
            val lx = 0.30f + 0.40f * p
            val rx = 0.70f - 0.40f * p
            val frame = tracker.update(listOf(handAt(rx, 0.5f), handAt(lx, 0.5f)), t)
            if (i == 14) {
                assertTrue(frame.left.detected && frame.right.detected)
                assertTrue("left should be rightmost after crossing: ${frame.left.x}", frame.left.x > 0.6f)
                assertTrue("right should be leftmost after crossing: ${frame.right.x}", frame.right.x < 0.4f)
            }
        }
    }

    @Test
    fun trackerHoldsBriefLossByInertiaAndRejectsOutliers() {
        val tracker = HandTrackerState()
        var t = 0.033f
        tracker.update(listOf(handAt(0.30f, 0.5f)), t)
        t += 0.033f
        val moving = tracker.update(listOf(handAt(0.34f, 0.5f)), t)
        val movingX = moving.left.x
        // Кратковременная потеря (6 кадров ≈ 200 мс): рука удерживается по инерции.
        var held = moving
        repeat(6) {
            t += 0.033f
            held = tracker.update(emptyList(), t)
        }
        assertTrue("hand should stay detected within 300 ms", held.left.detected)
        assertTrue("inertia should continue motion", held.left.x >= movingX - 1e-4f)
        // После таймаута удержания рука скрывается.
        repeat(6) {
            t += 0.033f
            held = tracker.update(emptyList(), t)
        }
        assertFalse(held.left.detected)

        // Выброс больше допустимой скорости за кадр игнорируется.
        val tr2 = HandTrackerState()
        var tt = 0.033f
        tr2.update(listOf(handAt(0.30f, 0.5f)), tt)
        tt += 0.033f
        tr2.update(listOf(handAt(0.31f, 0.5f)), tt)
        tt += 0.033f
        val out = tr2.update(listOf(handAt(0.95f, 0.5f)), tt)
        assertTrue(abs(out.left.x - 0.31f) < 0.12f)
    }

    @Test
    fun oneEuroFilterSmoothsAndResets() {
        val f = OneEuroFilter()
        assertEquals(0f, f.update(0f, 1f / 30f), 1e-5f)
        var v = 0f
        repeat(60) { v = f.update(1f, 1f / 60f) }
        assertTrue("filtered=$v", v > 0.5f && v <= 1.0001f)
        f.reset()
        assertEquals(5f, f.update(5f, 1f / 30f), 1e-4f)
    }

    // ------------------------------------------------------------
    // Калибровка, оси, мёртвая зона и инверсия
    // ------------------------------------------------------------
    private fun pose(x: Float, y: Float, span: Float, quat: Quat = Quat.ID) =
        PalmPose(x, y, 0.5f, quat, true, span)

    @Test
    fun cameraAxesUseCalibratedOffsetScaleDepthAndDeadZone() {
        val scene = SceneController()
        val input = HandInputState()
        val neutral = pose(0.5f, 0.5f, 0.12f)
        val neutralRight = pose(0.8f, 0.5f, 0.12f)
        scene.onCameraFrame(HandTrackFrame(neutral, neutralRight))
        repeat(30) { scene.update(1f / 60f, input) }
        assertEquals(-0.95f, scene.leftWorldPos.x, 0.01f)
        assertEquals(0.75f, scene.leftWorldPos.y, 0.01f)
        assertEquals(0f, scene.leftWorldPos.z, 0.01f)

        // Смещение X вправо, Y вниз по экрану => -Y в мире, масштаб +25% => Z.
        val moved = pose(0.55f, 0.55f, 0.15f)
        scene.onCameraFrame(HandTrackFrame(moved, neutralRight))
        repeat(150) { scene.update(1f / 60f, input) }
        assertEquals(-0.95f + (0.05f - 0.012f) * 4f, scene.leftWorldPos.x, 0.03f)
        assertEquals(0.75f - (0.05f - 0.012f) * 3.2f, scene.leftWorldPos.y, 0.03f)
        assertEquals((0.15f / 0.12f - 1f - 0.025f) * 1.8f, scene.leftWorldPos.z, 0.03f)

        // Мёртвая зона: малые отклонения не двигают руку.
        val scene2 = SceneController()
        scene2.onCameraFrame(HandTrackFrame(neutral, neutralRight))
        repeat(30) { scene2.update(1f / 60f, input) }
        scene2.onCameraFrame(HandTrackFrame(pose(0.508f, 0.508f, 0.121f), neutralRight))
        repeat(120) { scene2.update(1f / 60f, input) }
        assertEquals(-0.95f, scene2.leftWorldPos.x, 0.01f)
        assertEquals(0.75f, scene2.leftWorldPos.y, 0.01f)
        assertEquals(0f, scene2.leftWorldPos.z, 0.01f)

        // Инверсия осей.
        val scene3 = SceneController()
        scene3.invertX = true
        scene3.invertY = true
        scene3.invertZ = true
        scene3.onCameraFrame(HandTrackFrame(neutral, neutralRight))
        repeat(30) { scene3.update(1f / 60f, input) }
        scene3.onCameraFrame(HandTrackFrame(moved, neutralRight))
        repeat(150) { scene3.update(1f / 60f, input) }
        assertEquals(-0.95f - (0.05f - 0.012f) * 4f, scene3.leftWorldPos.x, 0.03f)
        assertEquals(0.75f + (0.05f - 0.012f) * 3.2f, scene3.leftWorldPos.y, 0.03f)
        assertEquals(-(0.15f / 0.12f - 1f - 0.025f) * 1.8f, scene3.leftWorldPos.z, 0.03f)

        // Recenter запоминает новую нейтраль.
        scene.recenter()
        repeat(5) { scene.update(1f / 60f, input) }
        assertEquals(-0.95f, scene.leftWorldPos.x, 0.02f)
        assertEquals(0.75f, scene.leftWorldPos.y, 0.02f)
        scene.onCameraFrame(HandTrackFrame(pose(0.60f, 0.55f, 0.15f), neutralRight))
        repeat(150) { scene.update(1f / 60f, input) }
        assertEquals(-0.95f + (0.05f - 0.012f) * 4f, scene.leftWorldPos.x, 0.03f)
    }

    // ------------------------------------------------------------
    // Приоритет источников вращения и сброс угла
    // ------------------------------------------------------------
    @Test
    fun rotationPriorityIsBluetoothThenUsbThenCamera() {
        val chain = SideRotationChain()
        assertEquals(RotationSource.PALM_FALLBACK, chain.activeSource())

        // Привязанный сенсор без данных ещё не даёт вращения.
        chain.setBluetoothBound(true)
        assertEquals(RotationSource.PALM_FALLBACK, chain.activeSource())
        chain.onBluetoothGyro(1_000_000_000L, 0f, 1f, 0f)
        chain.onBluetoothGyro(1_016_000_000L, 0f, 1f, 0f)
        assertEquals(RotationSource.BLUETOOTH_GYRO, chain.activeSource())
        assertTrue(chain.currentDelta().angle() > 0.005f)

        // USB подключён, но Bluetooth IMU имеет приоритет.
        chain.setUsbConnected(true)
        chain.onUsbGyroSamples(listOf(V3(0f, 0f, 1f)))
        assertEquals(RotationSource.BLUETOOTH_GYRO, chain.activeSource())

        // Bluetooth пропал -> USB гироскоп.
        chain.setBluetoothBound(false)
        assertEquals(RotationSource.USB_GYRO, chain.activeSource())
        assertTrue(chain.currentDelta().angle() > 0.001f)

        // USB пропал -> ориентация ладони с камеры + ручная докрутка.
        chain.setUsbConnected(false)
        assertEquals(RotationSource.PALM_FALLBACK, chain.activeSource())
        chain.setPalm(Quat.fromAxisAngle(V3.UP, 0.4f))
        assertEquals(0f, chain.currentDelta().angle(), 0.02f)
        chain.setPalm(Quat.fromAxisAngle(V3.UP, 0.9f))
        assertEquals(0.5f, chain.currentDelta().angle(), 0.05f)
        chain.updateManual(0.1f, 1f, 0f, 0f, 0f)
        assertTrue(chain.currentDelta().angle() > 0.01f)
        chain.resetCenter()
        assertEquals(0f, chain.currentDelta().angle(), 0.02f)

        // После сброса центра новая ориентация ладони снова даёт дельту.
        chain.setPalm(Quat.fromAxisAngle(V3.UP, 1.4f))
        chain.updateManual(0.1f, 1f, 0f, 0f, 0f)
        assertTrue(chain.currentDelta().angle() > 0.05f)
        chain.resetCenter()
        assertEquals(0f, chain.currentDelta().angle(), 0.02f)
    }

    @Test
    fun usbProtocolBuildsInitReportsAndParsesFullReport() {
        val init = JoyConUsbProtocol.enableImuReports(0)
        assertEquals(2, init.size)
        assertEquals(0x01, init[0][0].toInt() and 0xFF)
        assertEquals(0, init[0][1].toInt() and 0xFF)
        assertEquals(0x40, init[0][10].toInt() and 0xFF)
        assertEquals(0x01, init[0][11].toInt() and 0xFF)
        assertEquals(0x03, init[1][10].toInt() and 0xFF)
        assertEquals(0x30, init[1][11].toInt() and 0xFF)
        assertEquals(1, init[1][1].toInt() and 0xFF)

        val buf = ByteArray(64)
        buf[0] = 0x30
        buf[3] = (0x08 or 0x80).toByte() // A + ZR
        buf[4] = 0x08.toByte() // L3
        buf[5] = 0x80.toByte() // ZL
        buf[6] = 0x00; buf[7] = 0x08; buf[8] = 0x80.toByte() // левый стик в центре
        buf[9] = 0x00; buf[10] = 0x08; buf[11] = 0x80.toByte() // правый стик в центре
        putInt16(buf, 19, 1000)
        putInt16(buf, 21, -2000)
        putInt16(buf, 23, 500)
        val parsed = JoyConUsbProtocol.parseFullReport(buf)
        assertNotNull(parsed)
        parsed!!
        assertTrue(InputButton.ZL in parsed.leftButtons)
        assertTrue(InputButton.ZR in parsed.rightButtons)
        assertTrue(InputButton.A in parsed.rightButtons)
        assertTrue(InputButton.L3 in parsed.leftButtons)
        assertEquals(0f, parsed.leftStickX, 0.01f)
        assertEquals(0f, parsed.rightStickY, 0.01f)
        assertEquals(3, parsed.gyroSamples.size)
        val expected = 1000f * JoyConUsbProtocol.GYRO_DPS_PER_LSB * (PI.toFloat() / 180f)
        assertEquals(expected, parsed.gyroSamples[0].x, 1e-5f)
        assertEquals(-2f * expected, parsed.gyroSamples[0].y, 1e-4f)
        assertNull(JoyConUsbProtocol.parseFullReport(ByteArray(64)))
    }

    // ------------------------------------------------------------
    // Захват, следование за камерой, вращение и отпускание
    // ------------------------------------------------------------
    @Test
    fun grabFollowsCameraRotatesByGyroResetsAndDrops() {
        val scene = SceneController()
        scene.physics.resetDemo()
        val ball = scene.physics.bodies[0]
        assertTrue(ball.shape is Shape.Sphere)

        val neutralLeft = pose(0.5f, 0.5f, 0.12f)
        val neutralRight = pose(0.8f, 0.5f, 0.12f)
        scene.onCameraFrame(HandTrackFrame(neutralLeft, neutralRight))
        val input = HandInputState()
        val dt = 1f / 60f
        scene.update(dt, input)
        assertEquals(0, ball.heldBy)

        input.press(-1, InputButton.ZL, true)
        scene.update(dt, input)
        assertEquals(-1, ball.heldBy)
        assertSame(ball, scene.heldBody(-1))

        // Ведём руку камерой: сдвиг X и масштаб ладони (глубина).
        val moved = pose(0.65f, 0.40f, 0.15f)
        scene.onCameraFrame(HandTrackFrame(moved, neutralRight))
        repeat(120) { scene.update(dt, input) }
        val cursor = scene.leftWorldPos
        assertTrue("cursor=${cursor}", cursor.y > 0.95f && cursor.z > 0.25f)
        assertTrue("dist=${(ball.pos - cursor).len()}", (ball.pos - cursor).len() < 0.35f)
        assertTrue("held y=${ball.pos.y}", ball.pos.y > 1.0f)

        // BT IMU приоритетнее камеры.
        scene.setBluetoothGyroBound(-1, true)
        val beforeQuat = ball.quat
        var t = 2_000_000_000L
        scene.onBluetoothGyro(-1, t, 0f, 2f, 0f)
        repeat(20) {
            t += 16_000_000L
            scene.onBluetoothGyro(-1, t, 0f, 2f, 0f)
            // Ладонь специально крутим камерой — при активном BT IMU это не должно влиять.
            scene.onCameraFrame(
                HandTrackFrame(moved.copy(quat = Quat.fromAxisAngle(V3.RIGHT, 0.5f)), neutralRight)
            )
            scene.update(dt, input)
        }
        assertEquals(RotationSource.BLUETOOTH_GYRO, scene.leftSource())
        val gyroAngle = ball.quat.conj().mul(beforeQuat).angle()
        assertTrue("gyro rotation angle=$gyroAngle", gyroAngle > 0.2f)

        // Сброс центрального угла по L3 — без скачка, затем вращение от новой нейтрали.
        val beforeReset = ball.quat
        input.press(-1, InputButton.L3, true)
        scene.update(dt, input)
        input.press(-1, InputButton.L3, false)
        assertTrue("reset jump", ball.quat.conj().mul(beforeReset).angle() < 0.05f)
        val afterReset = ball.quat
        repeat(10) {
            t += 16_000_000L
            scene.onBluetoothGyro(-1, t, 0f, 2f, 0f)
            scene.update(dt, input)
        }
        val postResetAngle = ball.quat.conj().mul(afterReset).angle()
        assertTrue("rotation after reset=$postResetAngle", postResetAngle > 0.1f)

        // Отпускаем ZL и уводим руку — предмет падает на пол.
        input.press(-1, InputButton.ZL, false)
        scene.onCameraFrame(HandTrackFrame(pose(0.05f, 0.95f, 0.12f), neutralRight))
        val releaseY = ball.pos.y
        repeat(150) { scene.update(dt, input) }
        assertEquals(0, ball.heldBy)
        assertTrue("ball should drop: y=${ball.pos.y} from $releaseY", ball.pos.y < releaseY - 0.15f)
        assertTrue(ball.pos.y.isFinite() && ball.quat.w.isFinite())
    }

    @Test
    fun grabbedCubeStaysOutsideHandResetsAndFallsToFloor() {
        val scene = SceneController()
        val cube = RigidBody(
            Shape.Box(0.18f, 0.18f, 0.18f),
            V3(0f, 1.15f, 0f),
            mass = 1.4f,
            restitution = 0.25f
        )
        scene.physics.add(cube)
        val input = HandInputState()
        val dt = 1f / 60f
        val neutralRight = pose(0.8f, 0.5f, 0.12f)
        scene.onCameraFrame(HandTrackFrame(pose(0.5f, 0.5f, 0.12f), neutralRight))
        repeat(20) { scene.update(dt, input) }

        // Ведём правую руку к кубу (0, 1.15, 0) с зажатым ZR: магнитный захват
        // сработает при входе в радиус, а ладонь не растолкает куб заранее.
        val nearCube = pose(0.5505f, 0.363f, 0.12f)
        input.press(1, InputButton.ZR, true)
        scene.onCameraFrame(HandTrackFrame(pose(0.5f, 0.5f, 0.12f), nearCube))
        repeat(150) { scene.update(dt, input) }
        assertEquals(1, cube.heldBy)
        val dist = (cube.pos - scene.rightWorldPos).len()
        assertTrue("palm must stay outside cube face: dist=$dist", dist >= 0.28f)

        // Сброс куба освобождает его и возвращает в исходную точку.
        cube.pos = V3(0.4f, 1.2f, 0.2f)
        val reset = scene.resetCube()
        assertSame(cube, reset)
        assertEquals(0, cube.heldBy)
       assertEquals(0f, cube.pos.x, 1e-4f)
        assertEquals(1.15f, cube.pos.y, 1e-4f)
        assertNull(scene.heldBody(1))
        input.press(1, InputButton.ZR, false)

        // Уводим руки и даём кубу упасть на пол сетки (y = 0).
        scene.onCameraFrame(HandTrackFrame(pose(0.5f, 0.5f, 0.12f), neutralRight))
        repeat(240) { scene.update(dt, input) }
        assertTrue("cube floor y=${cube.pos.y}", cube.pos.y < 0.4f)
        val minY = cube.worldVertices().minOf { it.y }
        assertTrue("cube minY=$minY", abs(minY) < 0.08f)
    }

    @Test
    fun gluedBodyIgnoresGravityWhileHeldByScene() {
        val physics = PhysicsWorld()
        val body = RigidBody(Shape.Box(0.18f, 0.18f, 0.18f), V3(0f, 1.5f, 0f), mass = 1.2f)
        body.heldBy = 1
        physics.add(body)
        val start = body.pos
        repeat(120) { physics.step(1f / 60f, emptyList()) }
        assertEquals(start, body.pos)
        body.heldBy = 0
        repeat(180) { physics.step(1f / 60f, emptyList()) }
        assertTrue("held body should fall after release: y=${body.pos.y}", body.pos.y < 0.8f)
    }

    @Test
    fun rotationPriorityChooseOrderIsBluetoothUsbPalm() {
        assertEquals(RotationSource.BLUETOOTH_GYRO, RotationPriority.choose(true, true))
        assertEquals(RotationSource.USB_GYRO, RotationPriority.choose(false, true))
        assertEquals(RotationSource.PALM_FALLBACK, RotationPriority.choose(false, false))
        assertEquals(
            listOf(
                RotationSource.BLUETOOTH_GYRO,
                RotationSource.USB_GYRO,
                RotationSource.PALM_FALLBACK
            ),
            RotationSource.values().toList()
        )
    }
}
