package com.joyconhands

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sqrt

class HybridControlTest {

    // ------------------------------------------------------------
    // Вспомогательные функции для синтетических HSV/YUV кадров
    // ------------------------------------------------------------
    private fun hsvFrame(w: Int = 160, h: Int = 120): MarkerHsvFrame {
        val n = w * h
        return MarkerHsvFrame(
            width = w,
            height = h,
            hue = FloatArray(n),
            sat = FloatArray(n),
            value = FloatArray(n) { 30f }
        )
    }

    private fun paintCircle(
        frame: MarkerHsvFrame,
        cxNorm: Float,
        cyNorm: Float,
        radiusPx: Float,
        hue: Float,
        sat: Float,
        value: Float
    ) {
        val w = frame.width
        val h = frame.height
        val cx = cxNorm * w
        val cy = cyNorm * h
        val r2 = radiusPx * radiusPx
        for (y in 0 until h) {
            val dy = (y + 0.5f) - cy
            for (x in 0 until w) {
                val dx = (x + 0.5f) - cx
                if (dx * dx + dy * dy <= r2) {
                    val i = y * w + x
                    frame.hue[i] = hue
                    frame.sat[i] = sat
                    frame.value[i] = value
                }
            }
        }
    }

    private fun blob(
        x: Float,
        y: Float,
        area: Float = 0.01f,
        quality: Float = 0.85f,
        hue: Float = 178f,
        sat: Float = 150f,
        value: Float = 150f
    ) = MarkerBlob(
        x = x, y = y, area = area,
        bboxW = 0.08f, bboxH = 0.08f, fill = 0.78f, aspect = 1f,
        hue = hue, sat = sat, value = value, quality = quality
    )

    private fun pose(
        x: Float,
        y: Float,
        area: Float = 0.01f,
        detected: Boolean = true,
        vx: Float = 0f,
        vy: Float = 0f,
        raw: RawMarkerInfo? = null,
        bboxW: Float = 0f,
        bboxH: Float = 0f
    ) = MarkerPose(x, y, area, vx, vy, detected, raw, bboxW, bboxH)

    private fun rawInfo(x: Float, y: Float, area: Float, hue: Float = 95f) =
        RawMarkerInfo(x, y, area, 0.08f, 0.08f, hue, 150f, 150f, 0.8f)

    private fun putInt16(buf: ByteArray, off: Int, v: Int) {
        buf[off] = (v and 0xFF).toByte()
        buf[off + 1] = ((v shr 8) and 0xFF).toByte()
    }

    private fun rgbToYuv(r: Int, g: Int, b: Int): Triple<Int, Int, Int> {
        val y = (0.299f * r + 0.587f * g + 0.114f * b).roundToInt().coerceIn(0, 255)
        val u = (-0.168736f * r - 0.331264f * g + 0.5f * b + 128f).roundToInt().coerceIn(0, 255)
        val v = (0.5f * r - 0.418688f * g - 0.081312f * b + 128f).roundToInt().coerceIn(0, 255)
        return Triple(y, u, v)
    }

    // ------------------------------------------------------------
    // HSV-детектор цветных маркеров
    // ------------------------------------------------------------
    @Test
    fun hsvDetectorFindsCyanAndRedBlobsWithMorphologyAndMotionBlur() {
        val frame = hsvFrame()
        // Смазанные (бледные) маркеры: S=70, V=55 должны проходить пороги.
        paintCircle(frame, 0.30f, 0.40f, 8f, 95f, 70f, 55f)   // cyan
        paintCircle(frame, 0.70f, 0.50f, 8f, 178f, 70f, 55f)  // red (верх круга Hue)
        paintCircle(frame, 0.20f, 0.78f, 8f, 6f, 72f, 58f)    // red (низ круга Hue)

        // Одиночный шумовой пиксель должен исчезнуть после erode+dilate.
        frame.hue[5 * frame.width + 5] = 95f
        frame.sat[5 * frame.width + 5] = 255f
        frame.value[5 * frame.width + 5] = 255f
        // Одиночный красный шумовой пиксель.
        frame.hue[7 * frame.width + 7] = 178f
        frame.sat[7 * frame.width + 7] = 255f
        frame.value[7 * frame.width + 7] = 255f

        val det = MarkerDetector().detect(frame)
        assertEquals("cyan blobs", 1, det.cyan.size)
        assertEquals("red blobs", 2, det.red.size)

        val c = det.cyan[0]
        assertEquals(0.30f, c.x, 0.03f)
        assertEquals(0.40f, c.y, 0.03f)
        assertTrue("area=${c.area}", c.area in 0.006f..0.020f)
        assertTrue("aspect=${c.aspect}", c.aspect in 0.8f..1.25f)
        assertEquals(95f, c.hue, 5f)
        assertTrue("sat=${c.sat}", c.sat >= 60f)

        val redHues = det.red.map { it.hue }
        assertTrue("wrap red ~178: $redHues", redHues.any { it > 160f })
        assertTrue("wrap red ~6: $redHues", redHues.any { it < 20f })
        assertTrue(det.red.all { it.area in 0.006f..0.020f })
    }

    @Test
    fun yuvReaderReadsPlanesDirectlyWithStrideStepAndHsv() {
        // Чистые цвета в HSV.
        val redHsv = MarkerYuvReader.rgbToHsv(255f, 0f, 0f)
        assertEquals(0f, redHsv.h, 1f)
        assertEquals(255f, redHsv.s, 1f)
        assertEquals(255f, redHsv.v, 1f)
        val cyanHsv = MarkerYuvReader.rgbToHsv(0f, 255f, 255f)
        assertEquals(90f, cyanHsv.h, 1f)
        val blueHsv = MarkerYuvReader.rgbToHsv(0f, 0f, 255f)
        assertEquals(120f, blueHsv.h, 1f)

        // YUV_420_888 с padding в rowStride: Y rowStride=10 при ширине 8,
        // U/V rowStride=6 при ширине 4, pixelStride=1.
        val w = 8
        val h = 8
        val (yy, uu, vv) = rgbToYuv(255, 0, 0)
        val yStride = 10
        val uvStride = 6
        val yBuf = ByteArray(h * yStride)
        for (y in 0 until h) for (x in 0 until w) yBuf[y * yStride + x] = yy.toByte()
        val uBuf = ByteArray(4 * uvStride)
        val vBuf = ByteArray(4 * uvStride)
        for (y in 0 until 4) for (x in 0 until 4) {
            uBuf[y * uvStride + x] = uu.toByte()
            vBuf[y * uvStride + x] = vv.toByte()
        }
        val yPlane = MarkerYuvReader.YuvPlane(ByteBuffer.wrap(yBuf), yStride, 1)
        val uPlane = MarkerYuvReader.YuvPlane(ByteBuffer.wrap(uBuf), uvStride, 1)
        val vPlane = MarkerYuvReader.YuvPlane(ByteBuffer.wrap(vBuf), uvStride, 1)

        val frame = MarkerYuvReader.read(
            width = w, height = h,
            yPlane = yPlane, uPlane = uPlane, vPlane = vPlane,
            step = 2, previewEnabled = false
        )
        assertEquals(4, frame.width)
        assertEquals(4, frame.height)
        for (i in frame.hue.indices) {
            val hh = frame.hue[i]
            val err = minOf(abs(hh), abs(hh - 180f))
            assertTrue("hue=$hh", err < 4f)
            assertTrue("sat=${frame.sat[i]}", frame.sat[i] > 200f)
            assertTrue("val=${frame.value[i]}", frame.value[i] > 200f)
        }

        // Превью строится только при запросе и имеет уменьшенный размер.
        val withPreview = MarkerYuvReader.read(
            width = w, height = h,
            yPlane = yPlane, uPlane = uPlane, vPlane = vPlane,
            step = 2, previewEnabled = true
        )
        val preview = withPreview.preview
        assertNotNull(preview)
        preview!!
        assertEquals(2, preview.width)
        assertEquals(2, preview.height)
        assertEquals(4, preview.pixels.size)
        assertTrue(preview.pixels.all { (it ushr 24) == 0xFF })
    }

    // ------------------------------------------------------------
    // Трекеры маркеров: скрещивание, скорость, потеря, одежда
    // ------------------------------------------------------------
    @Test
    fun pipelineTracksCrossingMarkersWithoutSwapOrSpeedClip() {
        val pipeline = MarkerTrackingPipeline()
        var t = 0f
        var last = HandTrackFrame()
        // Скрещивание: левый cyan идёт вправо, правый red — влево, скорость 3 доли/с
        // (выше старого жёсткого лимита 2.6/с).
        for (i in 0..6) {
            t += 1f / 30f
            val frame = hsvFrame()
            val lx = 0.25f + 0.10f * i
            val rx = 0.75f - 0.10f * i
            paintCircle(frame, lx, 0.50f, 8f, 95f, 130f, 130f)
            paintCircle(frame, rx, 0.50f, 8f, 178f, 130f, 130f)
            last = pipeline.update(frame, t, rotationDegrees = 0, mirrorX = false)
        }
        assertTrue("left detected", last.left.detected)
        assertTrue("right detected", last.right.detected)
        assertNotNull("left raw", last.left.raw)
        assertNotNull("right raw", last.right.raw)
        // Цвета независимы: после скрещивания cyan остаётся «левой» рукой справа,
        // red — «правой» рукой слева; перескока и склейки нет.
        assertEquals(0.85f, last.left.raw!!.x, 0.06f)
        assertEquals(0.15f, last.right.raw!!.x, 0.06f)
        assertTrue("left=${last.left.x} right=${last.right.x}", last.left.x > 0.65f && last.right.x < 0.35f)
    }

    @Test
    fun markerTrackerHoldsOcclusionAndIgnoresClothing() {
        val tracker = ColorMarkerTracker(MarkerColor.RED)
        var t = 0f
        var p = tracker.step(emptyList(), t)
        assertFalse(p.detected)

        // Равномерное движение вправо, чтобы alpha-beta набрал скорость.
        for (i in 0..8) {
            t += 1f / 30f
            p = tracker.step(listOf(blob(0.40f + 0.02f * i, 0.40f)), t)
        }
        assertTrue(p.detected)
        val xBefore = p.x
        assertTrue("velocity should be positive: ${p.vx}", p.vx > 0.1f)

        // Воротник/манжета внизу: только ложный красный блоб — удержание по инерции.
        t += 1f / 30f
        val held = tracker.step(listOf(blob(0.52f, 0.88f, area = 0.05f, quality = 0.95f)), t)
        assertTrue("should hold briefly", held.detected)
        assertNull("clothing must not be accepted", held.raw)
        assertTrue("should continue by inertia: $xBefore -> ${held.x}", held.x >= xBefore - 1e-4f)

        // Есть и настоящий маркер, и красная одежда — выбирается маркер в ROI.
        t += 1f / 30f
        val predicted = held.x + held.vx * (1f / 30f)
        val candid = tracker.step(
            listOf(
                blob(0.52f, 0.86f, area = 0.05f, quality = 0.95f),
                blob(predicted, 0.40f, area = 0.01f, quality = 0.70f)
            ),
            t
        )
        assertNotNull("real marker should win ROI", candid.raw)
        assertEquals(0.40f, candid.raw!!.y, 0.03f)
        assertTrue(abs(candid.x - predicted) < 0.12f)

        // Длительная потеря -> снимаем detected.
        repeat(12) {
            t += 1f / 30f
            p = tracker.step(emptyList(), t)
        }
        assertFalse(p.detected)

        // Повторный захват.
        t += 1f / 30f
        val reacquired = tracker.step(listOf(blob(0.70f, 0.35f)), t)
        assertTrue(reacquired.detected)
        assertNotNull(reacquired.raw)
        assertEquals(0.70f, reacquired.x, 0.03f)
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
    // Калибровка, оси, sqrt(area/area0), мёртвая зона и инверсия
    // ------------------------------------------------------------
    @Test
    fun cameraAxesUseCalibratedOffsetAreaDepthAndDeadZone() {
        val scene = SceneController()
        val input = HandInputState()
        val dt = 1f / 60f
        val neutral = pose(0.5f, 0.5f, 0.01f)
        val neutralRight = pose(0.8f, 0.5f, 0.01f)
        scene.onCameraFrame(HandTrackFrame(neutral, neutralRight))
        repeat(30) { scene.update(dt, input) }
        assertEquals(-0.95f, scene.leftWorldPos.x, 0.01f)
        assertEquals(0.75f, scene.leftWorldPos.y, 0.01f)
        assertEquals(0f, scene.leftWorldPos.z, 0.01f)

        // X вправо, Y вниз по экрану => -Y в мире, площадь x2 => sqrt(2) глубина.
        val moved = pose(0.55f, 0.55f, 0.02f)
        scene.onCameraFrame(HandTrackFrame(moved, neutralRight))
        repeat(150) { scene.update(dt, input) }
        val expectedDepth = (sqrt(2f) - 1f - 0.025f) * 1.8f
        assertEquals(-0.95f + (0.05f - 0.012f) * 4f, scene.leftWorldPos.x, 0.03f)
        assertEquals(0.75f - (0.05f - 0.012f) * 3.2f, scene.leftWorldPos.y, 0.03f)
        assertEquals(expectedDepth, scene.leftWorldPos.z, 0.03f)

        // Мёртвая зона: малые отклонения не двигают руку.
        val scene2 = SceneController()
        scene2.onCameraFrame(HandTrackFrame(neutral, neutralRight))
        repeat(30) { scene2.update(dt, input) }
        scene2.onCameraFrame(HandTrackFrame(pose(0.508f, 0.508f, 0.0101f), neutralRight))
        repeat(120) { scene2.update(dt, input) }
        assertEquals(-0.95f, scene2.leftWorldPos.x, 0.01f)
        assertEquals(0.75f, scene2.leftWorldPos.y, 0.01f)
        assertEquals(0f, scene2.leftWorldPos.z, 0.01f)

        // Инверсия осей.
        val scene3 = SceneController()
        scene3.invertX = true
        scene3.invertY = true
        scene3.invertZ = true
        scene3.onCameraFrame(HandTrackFrame(neutral, neutralRight))
        repeat(30) { scene3.update(dt, input) }
        scene3.onCameraFrame(HandTrackFrame(moved, neutralRight))
        repeat(150) { scene3.update(dt, input) }
        assertEquals(-0.95f - (0.05f - 0.012f) * 4f, scene3.leftWorldPos.x, 0.03f)
        assertEquals(0.75f + (0.05f - 0.012f) * 3.2f, scene3.leftWorldPos.y, 0.03f)
        assertEquals(-expectedDepth, scene3.leftWorldPos.z, 0.03f)

        // Recenter запоминает новую нейтраль (x0, y0, area0).
        scene.recenter()
        repeat(5) { scene.update(dt, input) }
        assertEquals(-0.95f, scene.leftWorldPos.x, 0.02f)
        assertEquals(0.75f, scene.leftWorldPos.y, 0.02f)
        assertEquals(0f, scene.leftWorldPos.z, 0.02f)
        // Та же площадь, что при калибровке -> Z остаётся 0; X сдвинут на 0.05.
        scene.onCameraFrame(HandTrackFrame(pose(0.60f, 0.55f, 0.02f), neutralRight))
        repeat(150) { scene.update(dt, input) }
        assertEquals(-0.95f + (0.05f - 0.012f) * 4f, scene.leftWorldPos.x, 0.03f)
        assertEquals(0f, scene.leftWorldPos.z, 0.03f)
    }

    @Test
    fun sceneExtrapolatesBetweenCameraFramesThroughOneEuro() {
        val scene = SceneController()
        val input = HandInputState()
        val dt = 1f / 60f
        val neutralRight = pose(0.8f, 0.5f, 0.01f)
        scene.onCameraFrame(HandTrackFrame(pose(0.5f, 0.5f, 0.01f), neutralRight))
        repeat(30) { scene.update(dt, input) }
        val baseX = scene.leftWorldPos.x

        // Кадр приходит 30 Гц, но между кадрами рендер экстраполирует вперёд.
        val moving = pose(0.5f, 0.5f, 0.01f, vx = 0.55f)
        scene.onCameraFrame(HandTrackFrame(moving, neutralRight))
        scene.update(dt, input)
        val x1 = scene.leftWorldPos.x
        repeat(3) { scene.update(dt, input) }
        val x2 = scene.leftWorldPos.x
        assertTrue("extrapolation should move right: base=$baseX x1=$x1 x2=$x2", x2 > x1 + 0.005f)
        assertTrue("x1 should move from base: $baseX -> $x1", x1 > baseX)
    }

    // ------------------------------------------------------------
    // Приоритет источников вращения и сброс угла
    // ------------------------------------------------------------
    @Test
    fun rotationPriorityIsBluetoothThenUsbThenManual() {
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

        // USB пропал -> ручная докрутка стиком/крестовиной.
        chain.setUsbConnected(false)
        assertEquals(RotationSource.PALM_FALLBACK, chain.activeSource())
        chain.updateManual(0.1f, 1f, 0f, 0f, 0f)
        assertTrue(chain.currentDelta().angle() > 0.01f)
        chain.resetCenter()
        assertEquals(0f, chain.currentDelta().angle(), 0.02f)
        chain.updateManual(0.1f, -1f, 0f, 0f, 0f)
        assertTrue(chain.currentDelta().angle() > 0.05f)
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
        buf[6] = 0x00; buf[7] = 0x08; buf[8] = 0x80.toByte()
        buf[9] = 0x00; buf[10] = 0x08; buf[11] = 0x80.toByte()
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
    // Захват, следование за маркером, вращение и отпускание
    // ------------------------------------------------------------
    @Test
    fun grabFollowsMarkerRotatesByGyroResetsAndDrops() {
        val scene = SceneController()
        scene.physics.resetDemo()
        val ball = scene.physics.bodies[0]
        assertTrue(ball.shape is Shape.Sphere)

        val neutralLeft = pose(0.5f, 0.5f, 0.01f)
        val neutralRight = pose(0.8f, 0.5f, 0.01f)
        scene.onCameraFrame(HandTrackFrame(neutralLeft, neutralRight))
        val input = HandInputState()
        val dt = 1f / 60f
        scene.update(dt, input)
        assertEquals(0, ball.heldBy)

        input.press(-1, InputButton.ZL, true)
        scene.update(dt, input)
        assertEquals(-1, ball.heldBy)
        assertSame(ball, scene.heldBody(-1))

        // Ведём маркер: сдвиг X/Y и рост площади -> Z.
        val moved = pose(0.65f, 0.40f, 0.015f)
        scene.onCameraFrame(HandTrackFrame(moved, neutralRight))
        repeat(120) { scene.update(dt, input) }
        val cursor = scene.leftWorldPos
        assertTrue("cursor=${cursor}", cursor.y > 0.95f && cursor.z > 0.25f)
        assertTrue("dist=${(ball.pos - cursor).len()}", (ball.pos - cursor).len() < 0.35f)
        assertTrue("held y=${ball.pos.y}", ball.pos.y > 1.0f)

        // BT IMU приоритетнее ручной докрутки.
        scene.setBluetoothGyroBound(-1, true)
        val beforeQuat = ball.quat
        var t = 2_000_000_000L
        scene.onBluetoothGyro(-1, t, 0f, 2f, 0f)
        repeat(20) {
            t += 16_000_000L
            scene.onBluetoothGyro(-1, t, 0f, 2f, 0f)
            scene.onCameraFrame(HandTrackFrame(moved, neutralRight))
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

        // Отпускаем ZL и уводим маркер — предмет падает на пол.
        input.press(-1, InputButton.ZL, false)
        scene.onCameraFrame(HandTrackFrame(pose(0.05f, 0.95f, 0.015f), neutralRight))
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
        val neutralLeft = pose(0.5f, 0.5f, 0.01f)
        val neutralRight = pose(0.8f, 0.5f, 0.01f)
        scene.onCameraFrame(HandTrackFrame(neutralLeft, neutralRight))
        repeat(20) { scene.update(dt, input) }

        // Ведём правый красный маркер к кубу (0, 1.15, 0) с зажатым ZR.
        val nearCube = pose(0.5505f, 0.363f, 0.01f)
        input.press(1, InputButton.ZR, true)
        scene.onCameraFrame(HandTrackFrame(neutralLeft, nearCube))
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
        scene.onCameraFrame(HandTrackFrame(neutralLeft, neutralRight))
        repeat(240) { scene.update(dt, input) }
        assertTrue("cube floor y=${cube.pos.y}", cube.pos.y < 0.4f)
        val minY = cube.worldVertices().minOf { it.y }
        assertTrue("cube minY=$minY", abs(minY) < 0.08f)
    }

    @Test
    fun joyConStickMovesHandAndIgnoresCamera() {
        val scene = SceneController()
        val input = HandInputState()
        val dt = 1f / 60f
        val neutralLeft = pose(0.5f, 0.5f, 0.01f)
        val neutralRight = pose(0.8f, 0.5f, 0.01f)
        scene.onCameraFrame(HandTrackFrame(neutralLeft, neutralRight))
        repeat(20) { scene.update(dt, input) }

        scene.setControllerConnected(-1, true)
        // Камера больше не двигает левую руку.
        scene.onCameraFrame(HandTrackFrame(pose(0.75f, 0.2f, 0.02f), neutralRight))
        repeat(30) { scene.update(dt, input) }
        assertEquals(-0.95f, scene.leftWorldPos.x, 0.02f)
        assertEquals(0.75f, scene.leftWorldPos.y, 0.02f)
        assertTrue(scene.leftDetected)

        // Стик вправо/вверх двигает руку по X/Y, Z не меняется.
        input.updateAxes(-1, 0f, 0f, 0.8f, -0.8f)
        repeat(30) { scene.update(dt, input) }
        assertTrue("x should move right: ${scene.leftWorldPos.x}", scene.leftWorldPos.x > -0.3f)
        assertTrue("y should move up: ${scene.leftWorldPos.y}", scene.leftWorldPos.y > 1.0f)
        assertEquals(0f, scene.leftWorldPos.z, 0.02f)

        // L1 + стик вверх/вниз двигает руку по глубине, а не по Y.
        val yBefore = scene.leftWorldPos.y
        input.press(-1, InputButton.L1, true)
        input.updateAxes(-1, 0f, 0f, 0f, -0.9f)
        repeat(30) { scene.update(dt, input) }
        assertTrue("z should move into scene: ${scene.leftWorldPos.z}", scene.leftWorldPos.z < -0.35f)
        assertEquals(yBefore, scene.leftWorldPos.y, 0.12f)
    }

    @Test
    fun joyConGrabAndThrowFollowsStickVelocity() {
        val scene = SceneController()
        scene.physics.resetDemo()
        val ball = scene.physics.bodies[0]
        val input = HandInputState()
        val dt = 1f / 60f
        scene.setControllerConnected(-1, true)
        repeat(5) { scene.update(dt, input) }

        input.press(-1, InputButton.ZL, true)
        scene.update(dt, input)
        assertEquals(-1, ball.heldBy)
        val heldQuat = ball.quat

        // Ведём руку стиком вверх-вправо с зажатым ZL.
        input.updateAxes(-1, 0f, 0f, 0.8f, -0.8f)
        repeat(30) { scene.update(dt, input) }
        assertTrue("ball follows hand: y=${ball.pos.y} x=${ball.pos.x}", ball.pos.y > 1.1f && ball.pos.x > -0.6f)
        assertTrue(
            "stick must not rotate held object",
            ball.quat.mul(heldQuat.conj()).angle() < 0.01f
        )

        // Отпускаем курок на движении — предмет должен получить скорость руки.
        input.press(-1, InputButton.ZL, false)
        scene.update(dt, input)
        assertEquals(0, ball.heldBy)
        assertTrue("throw speed=${ball.vel.len()}", ball.vel.len() > 0.8f)
        assertTrue("throw direction x=${ball.vel.x}", ball.vel.x > 0.2f)
        assertTrue("throw direction y=${ball.vel.y}", ball.vel.y > 0.2f)

        // Без движения руки отпускание не подбрасывает предмет.
        val scene2 = SceneController()
        scene2.physics.resetDemo()
        val ball2 = scene2.physics.bodies[0]
        val input2 = HandInputState()
        scene2.setControllerConnected(-1, true)
        repeat(5) { scene2.update(dt, input2) }
        input2.press(-1, InputButton.ZL, true)
        repeat(20) { scene2.update(dt, input2) }
        assertEquals(-1, ball2.heldBy)
        input2.press(-1, InputButton.ZL, false)
        scene2.update(dt, input2)
        assertTrue("no stick motion => no throw: vel=${ball2.vel}", ball2.vel.len() < 0.5f)
    }

    @Test
    fun rightJoyConUsesR1ForDepthAndZRForGrab() {
        val scene = SceneController()
        scene.physics.resetDemo()
        val input = HandInputState()
        val dt = 1f / 60f
        repeat(5) { scene.update(dt, input) }
        scene.setControllerConnected(1, true)

        input.press(1, InputButton.ZR, true)
        scene.update(dt, input)
        val held = scene.heldBody(1)
        assertNotNull(held)

        input.press(1, InputButton.R1, true)
        input.updateAxes(1, 0f, 0f, 0f, -0.9f)
        repeat(30) { scene.update(dt, input) }
        assertTrue("right z should move: ${scene.rightWorldPos.z}", scene.rightWorldPos.z < -0.35f)
        assertEquals(1, held!!.heldBy)
        assertTrue("held triangle follows depth: z=${held.pos.z}", held.pos.z < -0.3f)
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
    fun rotationPriorityChooseOrderIsBluetoothUsbFallback() {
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
