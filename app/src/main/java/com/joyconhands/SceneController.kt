package com.joyconhands

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sqrt
import com.joyconhands.HandSource
import com.joyconhands.MediaPipeHandResult
import com.joyconhands.HandFusion
import com.joyconhands.HandTrackingState

/**
 * Сцена гибридного управления:
 * - руки следуют за двумя цветными маркерами с камеры (Left cyan/blue, Right red);
 * - X/Y — от смещения маркера относительно калибровки Recenter (x0, y0);
 * - Z — от сглаженного sqrt(area / area0) относительно калибровки Recenter;
 * - в рендере позиция мягко интерполируется/экстраполируется One-Euro фильтром;
 * - захват предметов курками ZL/ZR в магнитном радиусе курсора руки;
 * - вращение удерживаемого предмета по цепочке приоритетов:
 *   Bluetooth IMU Joy-Con -> USB-OTG IMU Joy-Con -> ручная докрутка стиком/крестовиной.
 * Датчики смартфона не используются.
 */
class SceneController(
    val physics: PhysicsWorld = PhysicsWorld(),
    val gloveScale: Float = 0.9f
) {
    val leftHand = Hand3D(true).apply { basePos = V3(-0.95f, 0.75f, 0f) }
    val rightHand = Hand3D(false).apply { basePos = V3(0.95f, 0.75f, 0f) }

    val leftChain = SideRotationChain()
    val rightChain = SideRotationChain()

    var leftWorldPos = leftHand.basePos
        private set
    var rightWorldPos = rightHand.basePos
        private set
    var leftDetected = false
        private set
    var rightDetected = false
        private set

    /** Мягкий магнитный радиус захвата предмета курсором руки. */
    var grabRadius = 0.9f

    // Параметры отображения камеры в мир (настраиваемые, отображаются в отчёте).
    var sensX = 4.0f
    var sensY = 3.2f
    var sensZ = 1.8f
    var deadZone = 0.012f
    var depthDeadZone = 0.025f
    var invertX = false
    var invertY = false
    var invertZ = false

    /** Источник位ции руки на текущий момент. */
    var handSource: HandSource = HandSource.MARKER

    /** Текущий стейт руки с fusión результатами. */
    var handTrackingState: HandTrackingState = HandTrackingState()

    /** Новый кадр с данными от MarkerTrackingPipeline и опционально MediaPipe. */
    fun onCameraFrame(frame: HandTrackFrame, mediaPipe: MediaPipeHandResult? = null) {
        leftMotion.latest = frame.left
        leftMotion.frameAge = 0f
        rightMotion.latest = frame.right
        rightMotion.frameAge = 0f

        // Fuse MediaPipe hand state with HSV marker position
        val fusion = HandFusion(
            markerPose = frame.left,
            mediaPipe = mediaPipe ?: MediaPipeHandResult(),
            joyConInput = inputState
        )
        handTrackingState = HandTrackingState(
            x = fusion.getEffectiveX(),
            y = fusion.getEffectiveY(),
            area = fusion.getEffectiveArea(),
            z = fusion.getEffectiveZ(),
            source = fusion.handSource,
            gesture = fusion.mediaPipe.gesture,
            confidence = fusion.mediaPipe.confidence,
            detected = fusion.isHandDetected(),
            rawMediaPipe = fusion.mediaPipe
        )
        handSource = fusion.handSource
    }

    private class Calibration {
        var ready = false
        var x0 = 0.5f
        var y0 = 0.5f
        var area0 = 0.01f
    }

    private class HandMotion(val base: V3) {
        val calib = Calibration()
        // Рендер-фильтры: minCutoff=1.2, beta=0.08 (см. OneEuroFilter).
        val fx = OneEuroFilter(1.2f, 0.08f, 1.0f)
        val fy = OneEuroFilter(1.2f, 0.08f, 1.0f)
        val fa = OneEuroFilter(1.2f, 0.08f, 1.0f)
        var latest: MarkerPose? = null
        var frameAge = 0f
        var filteredX = 0.5f
        var filteredY = 0.5f
        var filteredArea = 0.01f
        var hasFiltered = false
        var wasDetected = false
        var detected = false
        var worldPos = base
    }

    private val leftMotion = HandMotion(leftHand.basePos)
    private val rightMotion = HandMotion(rightHand.basePos)

    private var sceneTime = 0f
    private var prevLeftPos = leftWorldPos
    private var prevRightPos = rightWorldPos
    private var leftVel = V3.ZERO
    private var rightVel = V3.ZERO
    private var prevResetLeft = false
    private var prevResetRight = false

    private class HoldState {
        var body: RigidBody? = null
        var baseQuat = Quat.ID
        var refDelta = Quat.ID
        var lastSource = RotationSource.PALM_FALLBACK
        /** Точка контакта на грани/поверхности предмета в локальных осях тела. */
        var contactOffsetLocal = V3.ZERO
    }

    private val leftHold = HoldState()
    private val rightHold = HoldState()

    private val capsules = ArrayList<HandCapsule>(28)

    fun heldBody(side: Int): RigidBody? = if (side < 0) leftHold.body else rightHold.body

    fun leftSource(): RotationSource = leftChain.activeSource()
    fun rightSource(): RotationSource = rightChain.activeSource()

    /**
     * Новый кадр маркеров из фонового анализатора. Вызывать только при
     * изменении sequence снимка; рендер сам экстраполирует позицию между кадрами.
     */
    fun onCameraFrame(frame: HandTrackFrame) {
        leftMotion.latest = frame.left
        leftMotion.frameAge = 0f
        rightMotion.latest = frame.right
        rightMotion.frameAge = 0f
    }

    fun setBluetoothGyroBound(side: Int, bound: Boolean) = chain(side).setBluetoothBound(bound)
    fun setUsbConnected(side: Int, connected: Boolean) = chain(side).setUsbConnected(connected)
    fun onBluetoothGyro(side: Int, timestampNanos: Long, wx: Float, wy: Float, wz: Float) =
        chain(side).onBluetoothGyro(timestampNanos, wx, wy, wz)
    fun onUsbGyroSamples(side: Int, samples: List<V3>) = chain(side).onUsbGyroSamples(samples)

    private fun chain(side: Int): SideRotationChain = if (side < 0) leftChain else rightChain

    private fun applyDeadZone(v: Float, zone: Float): Float = when {
        abs(v) <= zone -> 0f
        v > 0f -> v - zone
        else -> v + zone
    }

    private fun softFrame(v: Float): Float = v.coerceIn(0f, 1f)

    /** Калибровка нейтральной позы по текущему положению маркеров с камеры. */
    fun recenter() {
        calibrateMotion(leftMotion)
        calibrateMotion(rightMotion)
        leftMotion.frameAge = 0f
        rightMotion.frameAge = 0f
        leftMotion.worldPos = leftMotion.base
        rightMotion.worldPos = rightMotion.base
        leftMotion.detected = leftMotion.latest?.detected == true
        rightMotion.detected = rightMotion.latest?.detected == true
        leftWorldPos = leftMotion.base
        rightWorldPos = rightMotion.base
        leftHand.basePos = leftMotion.base
        rightHand.basePos = rightMotion.base
        prevLeftPos = leftWorldPos
        prevRightPos = rightWorldPos
        leftVel = V3.ZERO
        rightVel = V3.ZERO
    }

    private fun calibrateMotion(motion: HandMotion) {
        val pose = motion.latest
        if (pose != null && pose.detected && motion.hasFiltered) {
            motion.calib.ready = true
            motion.calib.x0 = motion.filteredX
            motion.calib.y0 = motion.filteredY
            motion.calib.area0 = motion.filteredArea.coerceAtLeast(1e-4f)
            // Гасим накопленную скорость на момент калибровки, чтобы не было сдвига.
            motion.latest = pose.copy(
                x = motion.filteredX,
                y = motion.filteredY,
                area = motion.filteredArea,
                vx = 0f,
                vy = 0f
            )
        } else {
            motion.calib.ready = false
        }
    }

    /** Сброс куба в исходную позицию (в том числе если он удерживается). */
    fun resetCube(): RigidBody? {
        for (hold in listOf(leftHold, rightHold)) {
            val b = hold.body
            if (b != null && b.shape is Shape.Box) {
                b.heldBy = 0
                b.vel = V3.ZERO
                b.angVel = V3.ZERO
                hold.body = null
                hold.contactOffsetLocal = V3.ZERO
            }
        }
        var cube = physics.bodies.firstOrNull { it.shape is Shape.Box }
        if (cube == null) {
            physics.resetDemo()
            cube = physics.bodies.firstOrNull { it.shape is Shape.Box }
        }
        cube?.let {
            it.pos = V3(0f, 1.15f, 0f)
            it.quat = Quat.ID
            it.vel = V3.ZERO
            it.angVel = V3.ZERO
            it.resting = false
            it.onGround = false
            it.heldBy = 0
        }
        return cube
    }

    /**
     * Главный шаг симуляции. Вызывается каждый кадр рендера (60 FPS).
     */
    fun update(dt: Float, input: HandInputState) {
        val safeDt = dt.coerceIn(0.001f, 0.05f)
        sceneTime += safeDt

        // 1. Позиция рук из камеры: экстраполяция по скорости маркера + One-Euro.
        updateHandFromCamera(-1, leftMotion, safeDt)
        updateHandFromCamera(1, rightMotion, safeDt)

        prevLeftPos = leftWorldPos
        prevRightPos = rightWorldPos
        leftWorldPos = leftMotion.worldPos
        rightWorldPos = rightMotion.worldPos
        leftDetected = leftMotion.detected
        rightDetected = rightMotion.detected
        leftHand.basePos = leftWorldPos
        rightHand.basePos = rightWorldPos
        leftHand.offset = V3.ZERO
        rightHand.offset = V3.ZERO

        val invDt = 1f / safeDt
        leftVel = ((leftWorldPos - prevLeftPos) * invDt).clampLen(6f)
        rightVel = ((rightWorldPos - prevRightPos) * invDt).clampLen(6f)

        // 2. Ручная докрутка в фолбэке (стик/крестовина соответствующей Joy-Con).
        leftChain.updateManual(safeDt, input.stickX(-1), input.stickY(-1), input.hatX(-1), input.hatY(-1))
        rightChain.updateManual(safeDt, input.stickX(1), input.stickY(1), input.hatX(1), input.hatY(1))

        // 3. Сброс центрального угла по L3/R3 (по фронту нажатия).
        val resetL = input.resetHeld(-1)
        if (resetL && !prevResetLeft) resetRotationCenter(-1)
        prevResetLeft = resetL
        val resetR = input.resetHeld(1)
        if (resetR && !prevResetRight) resetRotationCenter(1)
        prevResetRight = resetR

        // 4. Захват/удержание/отпускание предметов.
        updateHold(-1, input.triggerHeld(-1), leftWorldPos, leftChain, leftHold, safeDt)
        updateHold(1, input.triggerHeld(1), rightWorldPos, rightChain, rightHold, safeDt)

        // 5. Сглаживание пальцев и физика.
        leftHand.update(safeDt)
        rightHand.update(safeDt)

        capsules.clear()
        // Пока курок захвата удерживается, ладонь не расталкивает предметы —
        // иначе она отбрасывала бы цель до срабатывания магнитного захвата.
        if (leftDetected && !input.triggerHeld(-1)) {
            capsules.addAll(leftHand.collisionCapsules(gloveScale, leftVel))
        }
        if (rightDetected && !input.triggerHeld(1)) {
            capsules.addAll(rightHand.collisionCapsules(gloveScale, rightVel))
        }
        physics.step(safeDt, capsules)
    }

    private fun updateHandFromCamera(side: Int, motion: HandMotion, dt: Float) {
        val pose = motion.latest
        val detected = pose?.detected == true
        if (detected && pose != null) {
            if (!motion.wasDetected) {
                motion.fx.reset()
                motion.fy.reset()
                motion.fa.reset()
                motion.hasFiltered = false
            }
            val age = motion.frameAge.coerceAtMost(MAX_EXTRAPOLATION_AGE)
            val lead = EXTRAPOLATION_LEAD_SEC + age
            val predX = softFrame(pose.x + pose.vx * lead)
            val predY = softFrame(pose.y + pose.vy * lead)
            val predArea = pose.area.coerceAtLeast(1e-5f)

            val fx = motion.fx.update(predX, dt)
            val fy = motion.fy.update(predY, dt)
            val fa = motion.fa.update(predArea, dt)
            motion.filteredX = softFrame(fx)
            motion.filteredY = softFrame(fy)
            motion.filteredArea = fa.coerceAtLeast(1e-5f)
            motion.hasFiltered = true
            motion.wasDetected = true
            motion.detected = true

            if (!motion.calib.ready) {
                motion.calib.ready = true
                motion.calib.x0 = motion.filteredX
                motion.calib.y0 = motion.filteredY
                motion.calib.area0 = motion.filteredArea.coerceAtLeast(1e-4f)
            }
            motion.worldPos = mapMarkerToWorld(motion)
            motion.frameAge = (motion.frameAge + dt).coerceAtMost(MAX_EXTRAPOLATION_AGE + 0.05f)
        } else {
            motion.wasDetected = false
            motion.detected = false
        }
        if (side < 0) {
            leftMotion.detected = motion.detected
        } else {
            rightMotion.detected = motion.detected
        }
    }

    private fun mapMarkerToWorld(motion: HandMotion): V3 {
        val cal = motion.calib
        val dx = applyDeadZone(motion.filteredX - cal.x0, deadZone)
        val dy = applyDeadZone(motion.filteredY - cal.y0, deadZone)
        // Глубина: sqrt(area / area0) относительно калибровки Recenter.
        val areaRatio = sqrt(motion.filteredArea / cal.area0.coerceAtLeast(1e-4f))
        val dzRatio = applyDeadZone(areaRatio - 1f, depthDeadZone)

        val signX = if (invertX) -1f else 1f
        // Экранная ось Y направлена вниз, мировая — вверх: движение маркера вниз даёт -Y.
        val signY = if (invertY) 1f else -1f
        val signZ = if (invertZ) -1f else 1f

        val raw = motion.base + V3(
            dx * sensX * signX,
            dy * sensY * signY,
            dzRatio * sensZ * signZ
        )
        return V3(
            raw.x.coerceIn(-physics.arenaHalfX + 0.18f, physics.arenaHalfX - 0.18f),
            raw.y.coerceIn(0.28f, 1.75f),
            raw.z.coerceIn(-physics.arenaHalfZ + 0.18f, physics.arenaHalfZ - 0.18f)
        )
    }

    fun resetRotationCenter(side: Int) {
        val chain = chain(side)
        val hold = if (side < 0) leftHold else rightHold
        chain.resetCenter()
        hold.body?.let { body ->
            // Текущая ориентация предмета становится новой нейтральной — без скачка.
            hold.baseQuat = body.quat
            hold.lastSource = chain.activeSource()
            hold.refDelta = chain.currentDelta()
        }
    }

    private fun updateHold(
        side: Int,
        trigger: Boolean,
        cursor: V3,
        chain: SideRotationChain,
        hold: HoldState,
        dt: Float
    ) {
        if (!trigger) {
            hold.body?.let { body ->
                if (body.heldBy == side) body.heldBy = 0
                body.vel = V3.ZERO
                body.angVel = V3.ZERO
                body.resting = false
            }
            hold.body = null
            hold.contactOffsetLocal = V3.ZERO
            return
        }

        if (hold.body == null) {
            tryGrab(side, cursor, chain, hold)
        }
        val body = hold.body ?: return

        // Позиция следует за рукой с камеры; точка контакта фиксирована на грани тела.
        val kPos = (1f - exp(-14f * dt)).coerceIn(0f, 1f)
        val contactWorld = body.quat.rotate(hold.contactOffsetLocal)
        val desiredBodyPos = cursor - contactWorld
        val target = clampBodyTarget(desiredBodyPos, body)
        body.pos = V3.lerp(body.pos, target, kPos)
        body.vel = V3.ZERO
        body.angVel = V3.ZERO
        body.resting = false

        // При смене активного источника (например, камера -> BT IMU) не прыгаем.
        val source = chain.activeSource()
        val delta = chain.currentDelta()
        if (source != hold.lastSource) {
            hold.lastSource = source
            hold.baseQuat = body.quat
            hold.refDelta = delta
        }
        val relative = delta.mul(hold.refDelta.conj())
        val desired = relative.mul(hold.baseQuat)
        val kRot = (1f - exp(-12f * dt)).coerceIn(0f, 1f)
        body.quat = Quat.slerp(body.quat, desired, kRot)
    }

    private fun tryGrab(side: Int, cursor: V3, chain: SideRotationChain, hold: HoldState) {
        var best: RigidBody? = null
        var bestDist = grabRadius
        for (body in physics.bodies) {
            if (body.heldBy != 0) continue
            val d = (body.pos - cursor).len()
            if (d <= bestDist) {
                bestDist = d
                best = body
            }
        }
        val body = best ?: return
        body.heldBy = side
        body.vel = V3.ZERO
        body.angVel = V3.ZERO
        body.resting = false
        hold.body = body
        hold.baseQuat = body.quat
        hold.lastSource = chain.activeSource()
        hold.refDelta = chain.currentDelta()
        hold.contactOffsetLocal = computeContactOffset(body, cursor, 0.16f * gloveScale)
    }

    /**
     * Фиксирует точку контакта на грани куба (или поверхности другого тела) в
     * локальных координатах тела, чтобы ладонь оставалась снаружи и не проваливалась.
     */
    private fun computeContactOffset(body: RigidBody, cursor: V3, handRadius: Float): V3 {
        val local = body.quat.rotateInv(cursor - body.pos)
        return when (val shape = body.shape) {
            is Shape.Box -> {
                val hx = shape.hx
                val hy = shape.hy
                val hz = shape.hz
                val clamped = V3(
                    local.x.coerceIn(-hx, hx),
                    local.y.coerceIn(-hy, hy),
                    local.z.coerceIn(-hz, hz)
                )
                val outside = local - clamped
                if (outside.lenSq() > 1e-6f) {
                    clamped + outside.norm() * handRadius
                } else {
                    // Курсор внутри куба: выбираем ближайшую грань и выносим руку наружу.
                    val dx = hx - abs(local.x)
                    val dy = hy - abs(local.y)
                    val dz = hz - abs(local.z)
                    when {
                        dx <= dy && dx <= dz -> {
                            val s = if (local.x >= 0f) 1f else -1f
                            V3(s * (hx + handRadius), local.y, local.z)
                        }
                        dy <= dz -> {
                            val s = if (local.y >= 0f) 1f else -1f
                            V3(local.x, s * (hy + handRadius), local.z)
                        }
                        else -> {
                            val s = if (local.z >= 0f) 1f else -1f
                            V3(local.x, local.y, s * (hz + handRadius))
                        }
                    }
                }
            }
            is Shape.Sphere -> {
                val dir = local.normOr(V3.UP)
                dir * (shape.boundingRadius + handRadius)
            }
            is Shape.TriPrism -> {
                val dir = local.normOr(V3.UP)
                dir * (shape.boundingRadius + handRadius)
            }
        }
    }

    private fun clampBodyTarget(pos: V3, body: RigidBody): V3 {
        val r = body.boundRadius
        val halfHeight = when (val s = body.shape) {
            is Shape.Sphere -> s.boundingRadius
            is Shape.Box -> s.hy
            is Shape.TriPrism -> s.halfY
        }
        return V3(
            pos.x.coerceIn(-physics.arenaHalfX + r, physics.arenaHalfX - r),
            pos.y.coerceAtLeast(halfHeight + 0.02f).coerceAtMost(2.0f),
            pos.z.coerceIn(-physics.arenaHalfZ + r, physics.arenaHalfZ - r)
        )
    }

    companion object {
        const val EXTRAPOLATION_LEAD_SEC = 0.035f
        const val MAX_EXTRAPOLATION_AGE = 0.060f

        fun bodyLabel(body: RigidBody?): String = when (body?.shape) {
            is Shape.Sphere -> "мяч"
            is Shape.Box -> "куб"
            is Shape.TriPrism -> "треугольник"
            else -> "—"
        }
    }
}
