package com.joyconhands

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sqrt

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
    var grabRadius = 1.05f

    // Параметры отображения камеры в мир (настраиваемые, отображаются в отчёте).
    var sensX = 4.0f
    var sensY = 3.2f
    var sensZ = 1.8f
    var deadZone = 0.012f
    var depthDeadZone = 0.025f
    var invertX = false
    var invertY = false
    var invertZ = false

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
        var manualMode = false
        var manualVel = V3.ZERO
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
        /** Сглаженная скорость руки для броска при отпускании. */
        var followVel = V3.ZERO
        var lastCursor = V3.ZERO
    }

    private val leftHold = HoldState()
    private val rightHold = HoldState()
    private val controllerConnected = BooleanArray(2)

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
        rightMotion.latest = frame.right
    }

    fun setBluetoothGyroBound(side: Int, bound: Boolean) = chain(side).setBluetoothBound(bound)
    fun setUsbConnected(side: Int, connected: Boolean) = chain(side).setUsbConnected(connected)
    fun onBluetoothGyro(side: Int, timestampNanos: Long, wx: Float, wy: Float, wz: Float) =
        chain(side).onBluetoothGyro(timestampNanos, wx, wy, wz)
    fun onUsbGyroSamples(side: Int, samples: List<V3>) = chain(side).onUsbGyroSamples(samples)

    private fun chain(side: Int): SideRotationChain = if (side < 0) leftChain else rightChain

    private fun motion(side: Int): HandMotion = if (side < 0) leftMotion else rightMotion

    /**
     * Подключение Joy-Con переводит соответствующую руку в ручной режим:
     * камера перестаёт перезаписывать её позицию, рука управляется стиком.
     */
    fun setControllerConnected(side: Int, connected: Boolean) {
        val index = if (side < 0) 0 else 1
        if (controllerConnected[index] == connected) return
        controllerConnected[index] = connected
        val m = motion(side)
        m.manualVel = V3.ZERO
        if (connected) {
            m.manualMode = true
            m.worldPos = clampHand(m.base)
            m.detected = false
        } else {
            m.manualMode = false
        }
    }

    private fun clampHand(pos: V3): V3 = V3(
        pos.x.coerceIn(-physics.arenaHalfX + 0.18f, physics.arenaHalfX - 0.18f),
        pos.y.coerceIn(0.28f, 1.75f),
        pos.z.coerceIn(-physics.arenaHalfZ + 0.18f, physics.arenaHalfZ - 0.18f)
    )

    private fun applyStickMove(side: Int, motion: HandMotion, input: HandInputState, dt: Float) {
        val shoulder = input.isButtonPressed(side, if (side < 0) InputButton.L1 else InputButton.R1)
        val rawX = input.stickX(side)
        // Физический стик вверх даёт отрицательный Y; переводим в мировое +Y.
        val rawUp = -input.stickY(side)
        val mag = sqrt(rawX * rawX + rawUp * rawUp)
        if (mag >= MANUAL_STICK_DEADZONE) {
            motion.manualMode = true
            val magnitude = ((mag - MANUAL_STICK_DEADZONE) / (1f - MANUAL_STICK_DEADZONE))
                .coerceIn(0f, 1f)
            val curved = magnitude * magnitude
            val dirX = rawX / mag
            val dirUp = rawUp / mag
            val moveX = dirX * curved * MANUAL_MOVE_SPEED
            val moveY = if (shoulder) 0f else dirUp * curved * MANUAL_MOVE_SPEED
            val moveZ = if (shoulder) -dirUp * curved * MANUAL_DEPTH_SPEED else 0f
            val desired = V3(moveX, moveY, moveZ)
            val k = (1f - exp(-22f * dt)).coerceIn(0f, 1f)
            motion.manualVel = V3.lerp(motion.manualVel, desired, k)
        } else {
            val k = (1f - exp(-30f * dt)).coerceIn(0f, 1f)
            motion.manualVel = V3.lerp(motion.manualVel, V3.ZERO, k)
        }
        if (motion.manualVel.lenSq() > 1e-6f) {
            motion.worldPos = clampHand(motion.worldPos + motion.manualVel * dt)
        }
    }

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
        leftMotion.manualVel = V3.ZERO
        rightMotion.manualVel = V3.ZERO
        leftMotion.detected = !leftMotion.manualMode && leftMotion.latest?.detected == true
        rightMotion.detected = !rightMotion.manualMode && rightMotion.latest?.detected == true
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
                hold.followVel = V3.ZERO
                hold.lastCursor = V3.ZERO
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

        // 1. Позиция рук: камера (если Joy-Con не активен) либо стик Joy-Con.
        updateHandFromCamera(-1, leftMotion, safeDt)
        updateHandFromCamera(1, rightMotion, safeDt)
        applyStickMove(-1, leftMotion, input, safeDt)
        applyStickMove(1, rightMotion, input, safeDt)

        prevLeftPos = leftWorldPos
        prevRightPos = rightWorldPos
        leftWorldPos = leftMotion.worldPos
        rightWorldPos = rightMotion.worldPos
        leftDetected = leftMotion.detected || leftMotion.manualMode
        rightDetected = rightMotion.detected || rightMotion.manualMode
        leftHand.basePos = leftWorldPos
        rightHand.basePos = rightWorldPos
        leftHand.offset = V3.ZERO
        rightHand.offset = V3.ZERO

        val invDt = 1f / safeDt
        leftVel = ((leftWorldPos - prevLeftPos) * invDt).clampLen(6f)
        rightVel = ((rightWorldPos - prevRightPos) * invDt).clampLen(6f)

        // 2. Ручная докрутка в фолбэке (крестовина/hat Joy-Con), стик двигает руку.
        leftChain.updateManual(safeDt, 0f, 0f, input.hatX(-1), input.hatY(-1))
        rightChain.updateManual(safeDt, 0f, 0f, input.hatX(1), input.hatY(1))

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
        // В ручном режиме неподвижная рука тоже не толкает: иначе стартовая
        // позиция Joy-Con-руки расталкивала бы предметы ещё до захвата.
        val leftPush = !leftMotion.manualMode || leftMotion.manualVel.lenSq() > 0.02f
        val rightPush = !rightMotion.manualMode || rightMotion.manualVel.lenSq() > 0.02f
        if (leftDetected && leftPush && !input.triggerHeld(-1)) {
            capsules.addAll(leftHand.collisionCapsules(gloveScale, leftVel))
        }
        if (rightDetected && rightPush && !input.triggerHeld(1)) {
            capsules.addAll(rightHand.collisionCapsules(gloveScale, rightVel))
        }
        physics.step(safeDt, capsules)
    }

    private fun updateHandFromCamera(side: Int, motion: HandMotion, dt: Float) {
        val pose = motion.latest
        val detected = pose?.detected == true && !motion.manualMode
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
                body.vel = if (hold.followVel.len() > 0.35f) {
                    (hold.followVel * 0.85f).clampLen(5f)
                } else {
                    V3.ZERO
                }
                body.angVel = V3.ZERO
                body.resting = false
            }
            hold.body = null
            hold.contactOffsetLocal = V3.ZERO
            hold.followVel = V3.ZERO
            hold.lastCursor = V3.ZERO
            return
        }

        if (hold.body == null) {
            tryGrab(side, cursor, chain, hold)
        }
        val body = hold.body ?: return

        if (dt > 1e-4f) {
            val cursorVel = ((cursor - hold.lastCursor) * (1f / dt)).clampLen(6f)
            val kVel = (1f - exp(-18f * dt)).coerceIn(0f, 1f)
            hold.followVel = V3.lerp(hold.followVel, cursorVel, kVel)
        }
        hold.lastCursor = cursor

        // Позиция следует за рукой; точка контакта фиксирована на грани тела.
        val kPos = (1f - exp(-22f * dt)).coerceIn(0f, 1f)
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
        hold.followVel = V3.ZERO
        hold.lastCursor = cursor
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
        const val EXTRAPOLATION_LEAD_SEC = 0.045f
        const val MAX_EXTRAPOLATION_AGE = 0.180f
        const val MANUAL_STICK_DEADZONE = 0.12f
        const val MANUAL_MOVE_SPEED = 2.8f
        const val MANUAL_DEPTH_SPEED = 2.0f

        fun bodyLabel(body: RigidBody?): String = when (body?.shape) {
            is Shape.Sphere -> "мяч"
            is Shape.Box -> "куб"
            is Shape.TriPrism -> "треугольник"
            else -> "—"
        }
    }
}
