package com.joyconhands

import kotlin.math.abs
import kotlin.math.exp

/**
 * Сцена гибридного управления:
 * - руки и их позиция/ориентация приходят только с камеры (MediaPipe);
 * - X/Y считаются от смещения относительно калиброванной нейтрали, Z — от
 *   изменения видимого масштаба ладони (0–9) относительно s0;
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
        var s0 = 0.12f
    }

    private class SmoothSpring(var current: V3) {
        var velocity = V3.ZERO

        fun snap(p: V3) {
            current = p
            velocity = V3.ZERO
        }

        /** Критически демпфированная пружина (SmoothDamp) по каждой оси. */
        fun update(target: V3, smoothTime: Float, dt: Float): V3 {
            val st = smoothTime.coerceAtLeast(1e-4f)
            val omega = 2f / st
            val x = omega * dt.coerceAtLeast(0f)
            val exp = 1f / (1f + x + 0.48f * x * x + 0.235f * x * x * x)

            fun damp(cur: Float, vel: Float, tar: Float): Pair<Float, Float> {
                val change = cur - tar
                val temp = (vel + omega * change) * dt
                val newVel = (vel - omega * temp) * exp
                val newCur = tar + (change + temp) * exp
                return newCur to newVel
            }

            val (cx, vx) = damp(current.x, velocity.x, target.x)
            val (cy, vy) = damp(current.y, velocity.y, target.y)
            val (cz, vz) = damp(current.z, velocity.z, target.z)
            current = V3(cx, cy, cz)
            velocity = V3(vx, vy, vz)
            return current
        }
    }

    private class HandMotion(val base: V3) {
        val calib = Calibration()
        val spring = SmoothSpring(base)
        var targetPos = base
        var cameraVel = V3.ZERO
        var targetStamp = 0f
        var hasTarget = false
    }

    private val leftMotion = HandMotion(leftHand.basePos)
    private val rightMotion = HandMotion(rightHand.basePos)

    private var cameraLeft: PalmPose? = null
    private var cameraRight: PalmPose? = null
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

    fun onCameraFrame(frame: HandTrackFrame) {
        cameraLeft = frame.left
        cameraRight = frame.right
        if (frame.left.detected) updateCameraTarget(frame.left, leftMotion)
        if (frame.right.detected) updateCameraTarget(frame.right, rightMotion)
    }

    fun setBluetoothGyroBound(side: Int, bound: Boolean) = chain(side).setBluetoothBound(bound)
    fun setUsbConnected(side: Int, connected: Boolean) = chain(side).setUsbConnected(connected)
    fun onBluetoothGyro(side: Int, timestampNanos: Long, wx: Float, wy: Float, wz: Float) =
        chain(side).onBluetoothGyro(timestampNanos, wx, wy, wz)
    fun onUsbGyroSamples(side: Int, samples: List<V3>) = chain(side).onUsbGyroSamples(samples)

    private fun chain(side: Int): SideRotationChain = if (side < 0) leftChain else rightChain

    private fun spanOf(p: PalmPose): Float =
        if (p.span > 1e-4f) p.span
        else HandPoseEstimator.SPAN_FAR + p.z.coerceIn(0f, 1f) * (HandPoseEstimator.SPAN_NEAR - HandPoseEstimator.SPAN_FAR)

    private fun applyDeadZone(v: Float, zone: Float): Float = when {
        abs(v) <= zone -> 0f
        v > 0f -> v - zone
        else -> v + zone
    }

    private fun updateCameraTarget(pose: PalmPose, motion: HandMotion) {
        val span = spanOf(pose)
        if (!motion.calib.ready) {
            motion.calib.ready = true
            motion.calib.x0 = pose.x
            motion.calib.y0 = pose.y
            motion.calib.s0 = span.coerceAtLeast(0.02f)
        }
        val cal = motion.calib
        val dx = applyDeadZone(pose.x - cal.x0, deadZone)
        val dy = applyDeadZone(pose.y - cal.y0, deadZone)
        val dzRatio = applyDeadZone(span / cal.s0 - 1f, depthDeadZone)

        val signX = if (invertX) -1f else 1f
        // Экранная ось Y направлена вниз, мировая — вверх: движение рук вниз даёт -Y.
        val signY = if (invertY) 1f else -1f
        val signZ = if (invertZ) -1f else 1f

        val offX = dx * sensX * signX
        val offY = dy * sensY * signY
        val offZ = dzRatio * sensZ * signZ

        val rawTarget = motion.base + V3(offX, offY, offZ)
        val target = V3(
            rawTarget.x.coerceIn(-physics.arenaHalfX + 0.18f, physics.arenaHalfX - 0.18f),
            rawTarget.y.coerceIn(0.28f, 1.75f),
            rawTarget.z.coerceIn(-physics.arenaHalfZ + 0.18f, physics.arenaHalfZ - 0.18f)
        )

        val now = sceneTime
        if (motion.hasTarget) {
            val elapsed = now - motion.targetStamp
            if (elapsed > 0.004f && elapsed < 0.5f) {
                val inst = ((target - motion.targetPos) * (1f / elapsed)).clampLen(3f)
                motion.cameraVel = V3.lerp(motion.cameraVel, inst, 0.45f)
            } else if (elapsed >= 0.5f) {
                motion.cameraVel = V3.ZERO
            }
        } else {
            motion.cameraVel = V3.ZERO
        }
        motion.targetPos = target
        motion.targetStamp = now
        motion.hasTarget = true
    }

    /** Калибровка нейтральной позы по текущему положению рук с камеры. */
    fun recenter() {
        calibrate(leftMotion, cameraLeft)
        calibrate(rightMotion, cameraRight)
        leftMotion.spring.snap(leftMotion.base)
        rightMotion.spring.snap(rightMotion.base)
        leftMotion.targetPos = leftMotion.base
        rightMotion.targetPos = rightMotion.base
        leftMotion.cameraVel = V3.ZERO
        rightMotion.cameraVel = V3.ZERO
        leftMotion.targetStamp = sceneTime
        rightMotion.targetStamp = sceneTime
        leftMotion.hasTarget = true
        rightMotion.hasTarget = true
        leftWorldPos = leftMotion.base
        rightWorldPos = rightMotion.base
        leftHand.basePos = leftMotion.base
        rightHand.basePos = rightMotion.base
        prevLeftPos = leftWorldPos
        prevRightPos = rightWorldPos
        leftVel = V3.ZERO
        rightVel = V3.ZERO
    }

    private fun calibrate(motion: HandMotion, pose: PalmPose?) {
        if (pose != null && pose.detected) {
            motion.calib.ready = true
            motion.calib.x0 = pose.x
            motion.calib.y0 = pose.y
            motion.calib.s0 = spanOf(pose).coerceAtLeast(0.02f)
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

        // 1. Ориентация и плавная позиция рук из камеры (цель -> SmoothDamp).
        updateHandFromCamera(-1, cameraLeft, leftMotion, safeDt)
        updateHandFromCamera(1, cameraRight, rightMotion, safeDt)

        prevLeftPos = leftWorldPos
        prevRightPos = rightWorldPos
        leftWorldPos = leftMotion.spring.current
        rightWorldPos = rightMotion.spring.current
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

    private fun updateHandFromCamera(
        side: Int,
        pose: PalmPose?,
        motion: HandMotion,
        dt: Float
    ) {
        val detected = pose?.detected == true
        if (side < 0) leftDetected = detected else rightDetected = detected
        if (detected && pose != null) {
            val chain = chain(side)
            chain.setPalm(pose.quat)
            val hand = if (side < 0) leftHand else rightHand
            hand.setOrientationClamped(pose.quat)
        }
        val age = sceneTime - motion.targetStamp
        if (age > 0.12f) motion.cameraVel = V3.ZERO
        val lead = age.coerceIn(0f, 0.05f)
        val predicted = motion.targetPos + motion.cameraVel * lead
        motion.spring.update(predicted, SMOOTH_TIME, dt)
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
        const val SMOOTH_TIME = 0.045f

        fun bodyLabel(body: RigidBody?): String = when (body?.shape) {
            is Shape.Sphere -> "мяч"
            is Shape.Box -> "куб"
            is Shape.TriPrism -> "треугольник"
            else -> "—"
        }
    }
}
