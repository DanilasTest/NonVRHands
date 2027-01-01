package com.joyconhands

import kotlin.math.exp

/**
 * Сцена гибридного управления:
 * - руки и их позиция/ориентация приходят только с камеры (MediaPipe);
 * - захват предметов курками ZL/ZR в магнитном радиусе курсора руки;
 * - вращение удерживаемого предмета по цепочке приоритетов:
 *   Bluetooth IMU Joy-Con -> USB-OTG IMU Joy-Con -> ориентация ладони с камеры.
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

    private var cameraLeft: PalmPose? = null
    private var cameraRight: PalmPose? = null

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
    }

    private val leftHold = HoldState()
    private val rightHold = HoldState()

    private val capsules = ArrayList<HandCapsule>(28)

    fun heldBody(side: Int): RigidBody? = if (side < 0) leftHold.body else rightHold.body

    fun leftSource(): RotationSource = leftChain.activeSource()
    fun rightSource(): RotationSource = rightChain.activeSource()

    fun onCameraFrame(frame: HandTrackFrame) {
        cameraLeft = frame.left
        cameraRight = frame.right
    }

    fun setBluetoothGyroBound(side: Int, bound: Boolean) = chain(side).setBluetoothBound(bound)
    fun setUsbConnected(side: Int, connected: Boolean) = chain(side).setUsbConnected(connected)
    fun onBluetoothGyro(side: Int, timestampNanos: Long, wx: Float, wy: Float, wz: Float) =
        chain(side).onBluetoothGyro(timestampNanos, wx, wy, wz)
    fun onUsbGyroSamples(side: Int, samples: List<V3>) = chain(side).onUsbGyroSamples(samples)

    private fun chain(side: Int): SideRotationChain = if (side < 0) leftChain else rightChain

    /** Перевод нормализованной ладони с камеры в мировые координаты сцены. */
    fun worldFromPose(pose: PalmPose): V3 {
        val spanX = physics.arenaHalfX * 2f * 0.9f
        val spanZ = physics.arenaHalfZ * 2f * 0.85f
        val x = (pose.x - 0.5f) * spanX
        val y = 0.32f + pose.z * 1.05f
        val z = (pose.y - 0.5f) * spanZ
        return V3(
            x.coerceIn(-physics.arenaHalfX + 0.15f, physics.arenaHalfX - 0.15f),
            y.coerceIn(0.26f, 1.65f),
            z.coerceIn(-physics.arenaHalfZ + 0.15f, physics.arenaHalfZ - 0.15f)
        )
    }

    /**
     * Главный шаг симуляции. Вызывается каждый кадр из UI-потока.
     */
    fun update(dt: Float, input: HandInputState) {
        // 1. Позиция и ориентация рук — только из камеры.
        val cl = cameraLeft
        if (cl != null) {
            leftDetected = cl.detected
            if (cl.detected) {
                leftWorldPos = worldFromPose(cl)
                leftChain.setPalm(cl.quat)
                leftHand.basePos = leftWorldPos
                leftHand.quat = cl.quat
            }
            leftHand.offset = V3.ZERO
        }
        val cr = cameraRight
        if (cr != null) {
            rightDetected = cr.detected
            if (cr.detected) {
                rightWorldPos = worldFromPose(cr)
                rightChain.setPalm(cr.quat)
                rightHand.basePos = rightWorldPos
                rightHand.quat = cr.quat
            }
            rightHand.offset = V3.ZERO
        }

        // 2. Ручная докрутка в фолбэке (стик/крестовина соответствующей Joy-Con).
        leftChain.updateManual(dt, input.stickX(-1), input.stickY(-1), input.hatX(-1), input.hatY(-1))
        rightChain.updateManual(dt, input.stickX(1), input.stickY(1), input.hatX(1), input.hatY(1))

        // 3. Сброс центрального угла по L3/R3 (по фронту нажатия).
        val resetL = input.resetHeld(-1)
        if (resetL && !prevResetLeft) resetRotationCenter(-1)
        prevResetLeft = resetL
        val resetR = input.resetHeld(1)
        if (resetR && !prevResetRight) resetRotationCenter(1)
        prevResetRight = resetR

        // 4. Захват/удержание/отпускание предметов.
        updateHold(-1, input.triggerHeld(-1), leftWorldPos, leftChain, leftHold, dt)
        updateHold(1, input.triggerHeld(1), rightWorldPos, rightChain, rightHold, dt)

        // 5. Сглаживание пальцев и физика.
        leftHand.update(dt)
        rightHand.update(dt)

        val invDt = 1f / dt.coerceAtLeast(0.001f)
        leftVel = ((leftWorldPos - prevLeftPos) * invDt).clampLen(6f)
        rightVel = ((rightWorldPos - prevRightPos) * invDt).clampLen(6f)
        prevLeftPos = leftWorldPos
        prevRightPos = rightWorldPos

        capsules.clear()
        if (leftDetected) capsules.addAll(leftHand.collisionCapsules(gloveScale, leftVel))
        if (rightDetected) capsules.addAll(rightHand.collisionCapsules(gloveScale, rightVel))
        physics.step(dt, capsules)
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
                body.heldBy = 0
                body.vel = V3.ZERO
                body.angVel = V3.ZERO
                body.resting = false
            }
            hold.body = null
            return
        }

        if (hold.body == null) {
            tryGrab(side, cursor, chain, hold)
        }
        val body = hold.body ?: return

        // Позиция следует за рукой с камеры (мягко, без рывков).
        val kPos = (1f - exp(-14f * dt)).coerceIn(0f, 1f)
        val target = clampHeldTarget(cursor, body)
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
    }

    private fun clampHeldTarget(cursor: V3, body: RigidBody): V3 {
        val r = body.boundRadius
        return V3(
            cursor.x.coerceIn(-physics.arenaHalfX + r, physics.arenaHalfX - r),
            cursor.y.coerceAtLeast(r + 0.03f).coerceAtMost(2.0f),
            cursor.z.coerceIn(-physics.arenaHalfZ + r, physics.arenaHalfZ - r)
        )
    }

    companion object {
        fun bodyLabel(body: RigidBody?): String = when (body?.shape) {
            is Shape.Sphere -> "мяч"
            is Shape.Box -> "куб"
            is Shape.TriPrism -> "треугольник"
            else -> "—"
        }
    }
}
