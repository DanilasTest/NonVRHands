package com.joyconhands

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.input.InputManager
import android.os.Build
import android.os.Bundle
import android.view.Choreographer
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager

// ============================================================
// View: управление Joy-Con, физика, 3D-рендер
// ============================================================
class HandView(context: Context) : View(context) {

    private val density = resources.displayMetrics.density

    private val leftHand = Hand3D(true).apply { basePos = V3(-1.02f, 0.72f, 0.05f) }
    private val rightHand = Hand3D(false).apply { basePos = V3(1.02f, 0.72f, 0.05f) }
    private val gloveScale = 0.9f

    private val physics = PhysicsWorld()
    private val renderer = SceneRenderer(density)
    private val camera = Camera()
    private val rig = CameraRig().apply { target = V3(0f, 0.90f, 0f) }
    private val inputState = HandInputState()
    private val leftFusion = SensorFusion()
    private val rightFusion = SensorFusion()

    private val leftTargets = BooleanArray(FINGER_COUNT)
    private val rightTargets = BooleanArray(FINGER_COUNT)
    private val capsules = ArrayList<HandCapsule>(24)

    private val inputManager = context.getSystemService(Context.INPUT_SERVICE) as InputManager
    private val phoneSensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager

    private var leftDevice: InputDevice? = null
    private var rightDevice: InputDevice? = null
    private var leftSensorManager: SensorManager? = null
    private var rightSensorManager: SensorManager? = null
    private var leftSensorsBound = false
    private var rightSensorsBound = false
    private var phoneSensorsBound = false
    private var leftFallback = false
    private var rightFallback = false
    private var leftSensorSource = SRC_NONE
    private var rightSensorSource = SRC_NONE
    private var deviceListenerRegistered = false

    private var prevLeftPos = leftHand.worldPos
    private var prevRightPos = rightHand.worldPos
    private var leftVel = V3.ZERO
    private var rightVel = V3.ZERO

    private var running = false
    private var lastFrameNanos = 0L
    private var hudTimer = 0f
    private var hudLines: List<Pair<String, Boolean>> = emptyList()

    private fun applySensorEvent(fusion: SensorFusion, event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_GYROSCOPE, Sensor.TYPE_GYROSCOPE_UNCALIBRATED -> fusion.updateGyro(
                event.timestamp,
                event.values[0], event.values[1], event.values[2]
            )
            Sensor.TYPE_ACCELEROMETER -> fusion.updateAccel(
                event.timestamp,
                event.values[0], event.values[1], event.values[2]
            )
        }
    }

    private fun makeSensorListener(fusion: SensorFusion): SensorEventListener =
        object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) = applySensorEvent(fusion, event)
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
        }

    private val leftSensorListener = makeSensorListener(leftFusion)
    private val rightSensorListener = makeSensorListener(rightFusion)

    private val phoneSensorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            if (leftFallback && leftSensorSource == SRC_PHONE) applySensorEvent(leftFusion, event)
            if (rightFallback && rightSensorSource == SRC_PHONE) applySensorEvent(rightFusion, event)
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    private val inputDeviceListener = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(deviceId: Int) = refreshDevices()
        override fun onInputDeviceRemoved(deviceId: Int) = refreshDevices()
        override fun onInputDeviceChanged(deviceId: Int) = refreshDevices()
    }

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        physics.resetDemo()
        updateHud()
    }

    // ------------------------------------------------------------
    // Жизненный цикл
    // ------------------------------------------------------------
    fun start() {
        if (running) return
        running = true
        if (!deviceListenerRegistered) {
            try {
                inputManager.registerInputDeviceListener(inputDeviceListener, null)
                deviceListenerRegistered = true
            } catch (_: Throwable) {}
        }
        refreshDevices()
        syncInputTargets()
        prevLeftPos = leftHand.worldPos
        prevRightPos = rightHand.worldPos
        leftVel = V3.ZERO
        rightVel = V3.ZERO
        lastFrameNanos = 0L
        updateHud()
        Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    fun stop() {
        if (!running) return
        running = false
        Choreographer.getInstance().removeFrameCallback(frameCallback)
        unbindControllerSensors(left = true)
        unbindControllerSensors(left = false)
        leftFallback = false
        rightFallback = false
        leftSensorSource = SRC_NONE
        rightSensorSource = SRC_NONE
        updatePhoneSensors()
        if (deviceListenerRegistered) {
            try {
                inputManager.unregisterInputDeviceListener(inputDeviceListener)
            } catch (_: Throwable) {}
            deviceListenerRegistered = false
        }
        inputState.reset()
        syncInputTargets()
        updateHud()
    }

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running) return
            val dt = if (lastFrameNanos == 0L) {
                1f / 60f
            } else {
                ((frameTimeNanos - lastFrameNanos) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
            }
            lastFrameNanos = frameTimeNanos
            updateFrame(dt)
            invalidate()
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    private fun updateFrame(dt: Float) {
        // Ориентация и смещение рук от гироскопа/акселерометра.
        leftFusion.updateOffset(dt)
        rightFusion.updateOffset(dt)
        leftHand.quat = leftFusion.quat
        rightHand.quat = rightFusion.quat
        leftHand.offset = leftFusion.offset
        rightHand.offset = rightFusion.offset
        leftHand.update(dt)
        rightHand.update(dt)

        // Скорость рук для передачи импульса объектам.
        val lp = leftHand.worldPos
        val rp = rightHand.worldPos
        val invDt = 1f / dt
        leftVel = ((lp - prevLeftPos) * invDt).clampLen(6f)
        rightVel = ((rp - prevRightPos) * invDt).clampLen(6f)
        prevLeftPos = lp
        prevRightPos = rp

        // Физика: руки как набор капсул.
        capsules.clear()
        capsules.addAll(leftHand.collisionCapsules(gloveScale, leftVel))
        capsules.addAll(rightHand.collisionCapsules(gloveScale, rightVel))
        physics.step(dt, capsules)

        // Камера смотрит на центр двух рук и поворачивается за их средним направлением.
        val center = (lp + rp) * 0.5f + V3(0f, 0.18f, 0f)
        val fwdL = leftHand.quat.rotate(V3(0f, 0f, 1f))
        val fwdR = rightHand.quat.rotate(V3(0f, 0f, 1f))
        val avgForward = (fwdL + fwdR).normOr(V3(0f, 0f, 1f))
        val span = (lp - rp).len()
        val distScale = (span / 2.15f).coerceIn(0.85f, 1.25f)
        rig.update(dt, center, avgForward, distScale)

        hudTimer += dt
        if (hudTimer >= 0.2f) {
            hudTimer = 0f
            updateHud()
        }
    }

    // ------------------------------------------------------------
    // Устройства и сенсоры
    // ------------------------------------------------------------
    private fun isGameDevice(dev: InputDevice?): Boolean {
        if (dev == null) return false
        val name = (dev.name ?: "").lowercase()
        val sources = dev.sources
        return (sources and InputDevice.SOURCE_GAMEPAD) != 0 ||
            (sources and InputDevice.SOURCE_JOYSTICK) != 0 ||
            name.contains("joy") || name.contains("nintendo")
    }

    private fun nameSide(lowerName: String): Int {
        val hasL = lowerName.contains("(l)") || lowerName.contains("joy-con l") ||
            lowerName.contains("joycon l") || lowerName.endsWith(" l") || lowerName.contains("left")
        val hasR = lowerName.contains("(r)") || lowerName.contains("joy-con r") ||
            lowerName.contains("joycon r") || lowerName.endsWith(" r") || lowerName.contains("right")
        return when {
            hasL && !hasR -> -1
            hasR && !hasL -> 1
            else -> 0
        }
    }

    fun refreshDevices() {
        val candidates = ArrayList<InputDevice>(4)
        try {
            for (id in InputDevice.getDeviceIds()) {
                val dev = InputDevice.getDevice(id) ?: continue
                if (isGameDevice(dev)) candidates.add(dev)
            }
        } catch (_: Throwable) {}

        var lDev: InputDevice? = null
        var rDev: InputDevice? = null
        // 1. Явные имена (Joy-Con (L)/(R), Left/Right).
        for (d in candidates) {
            when (nameSide((d.name ?: "").lowercase())) {
                -1 -> if (lDev == null) lDev = d
                1 -> if (rDev == null) rDev = d
            }
        }
        // 2. Сохраняем уже назначенные стороны, если устройство всё ещё подключено.
        for (d in candidates) {
            if (lDev == null && d.id == leftDevice?.id) lDev = d
            if (rDev == null && d.id == rightDevice?.id) rDev = d
        }
        // 3. Неопознанные устройства распределяем по свободным сторонам.
        for (d in candidates) {
            if (d.id == lDev?.id || d.id == rDev?.id) continue
            if (nameSide((d.name ?: "").lowercase()) != 0) continue
            if (lDev == null) lDev = d else if (rDev == null) rDev = d
        }
        updateLeftDevice(lDev)
        updateRightDevice(rDev)
        updateHud()
    }

    private fun updateLeftDevice(dev: InputDevice?) {
        val same = dev?.id == leftDevice?.id
        if (!same) {
            unbindControllerSensors(left = true)
            leftDevice = dev
            leftFusion.reset()
        }
        if (running) ensureSideSensors(left = true)
    }

    private fun updateRightDevice(dev: InputDevice?) {
        val same = dev?.id == rightDevice?.id
        if (!same) {
            unbindControllerSensors(left = false)
            rightDevice = dev
            rightFusion.reset()
        }
        if (running) ensureSideSensors(left = false)
    }

    /** Привязывает сенсоры Joy-Con; при их отсутствии включает резерв с телефона. */
    private fun ensureSideSensors(left: Boolean) {
        if (!running) return
        val already = if (left) leftSensorsBound else rightSensorsBound
        var source = SRC_NONE
        if (already) {
            source = SRC_CONTROLLER
            if (left) leftFallback = false else rightFallback = false
        } else {
            val ok = bindControllerSensors(left)
            if (ok) {
                source = SRC_CONTROLLER
                if (left) leftFallback = false else rightFallback = false
            } else {
                if (left) leftFallback = true else rightFallback = true
            }
        }
        updatePhoneSensors()
        if (source == SRC_NONE) {
            val fallback = if (left) leftFallback else rightFallback
            source = if (fallback && phoneSensorsBound) SRC_PHONE else SRC_NONE
        }
        if (left) leftSensorSource = source else rightSensorSource = source
    }

    private fun bindControllerSensors(left: Boolean): Boolean {
        if (Build.VERSION.SDK_INT < 31) return false
        val dev = if (left) leftDevice else rightDevice
        if (dev == null) return false
        return try {
            val sm = dev.sensorManager ?: return false
            val listener = if (left) leftSensorListener else rightSensorListener
            val gyro = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
                ?: sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE_UNCALIBRATED)
                ?: return false
            if (!sm.registerListener(listener, gyro, SensorManager.SENSOR_DELAY_GAME)) return false
            sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let {
                sm.registerListener(listener, it, SensorManager.SENSOR_DELAY_GAME)
            }
            if (left) {
                leftSensorManager = sm
                leftSensorsBound = true
            } else {
                rightSensorManager = sm
                rightSensorsBound = true
            }
            true
        } catch (_: Throwable) {
            if (left) leftSensorsBound = false else rightSensorsBound = false
            false
        }
    }

    private fun unbindControllerSensors(left: Boolean) {
        val sm = if (left) leftSensorManager else rightSensorManager
        val listener = if (left) leftSensorListener else rightSensorListener
        if (sm != null) {
            try {
                sm.unregisterListener(listener)
            } catch (_: Throwable) {}
        }
        if (left) {
            leftSensorManager = null
            leftSensorsBound = false
        } else {
            rightSensorManager = null
            rightSensorsBound = false
        }
    }

    private fun updatePhoneSensors() {
        val need = running && (leftFallback || rightFallback)
        if (need && !phoneSensorsBound) {
            try {
                val gyro = phoneSensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
                    ?: phoneSensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE_UNCALIBRATED)
                if (gyro != null) {
                    val ok = phoneSensorManager.registerListener(
                        phoneSensorListener, gyro, SensorManager.SENSOR_DELAY_GAME
                    )
                    if (ok) {
                        phoneSensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let {
                            phoneSensorManager.registerListener(
                                phoneSensorListener, it, SensorManager.SENSOR_DELAY_GAME
                            )
                        }
                        phoneSensorsBound = true
                    }
                }
            } catch (_: Throwable) {
                phoneSensorsBound = false
            }
        }
        if (!need && phoneSensorsBound) {
            try {
                phoneSensorManager.unregisterListener(phoneSensorListener)
            } catch (_: Throwable) {}
            phoneSensorsBound = false
        }
    }

    private fun resolveSide(deviceId: Int, dev: InputDevice?): Int {
        if (deviceId == leftDevice?.id) return -1
        if (deviceId == rightDevice?.id) return 1
        refreshDevices()
        if (deviceId == leftDevice?.id) return -1
        if (deviceId == rightDevice?.id) return 1
        return nameSide((dev?.name ?: "").lowercase())
    }

    // ------------------------------------------------------------
    // Ввод
    // ------------------------------------------------------------
    private fun buttonForKey(keyCode: Int): InputButton? = when (keyCode) {
        KeyEvent.KEYCODE_BUTTON_A -> InputButton.A
        KeyEvent.KEYCODE_BUTTON_B -> InputButton.B
        KeyEvent.KEYCODE_BUTTON_X -> InputButton.X
        KeyEvent.KEYCODE_BUTTON_Y -> InputButton.Y
        KeyEvent.KEYCODE_DPAD_UP -> InputButton.DPAD_UP
        KeyEvent.KEYCODE_DPAD_DOWN -> InputButton.DPAD_DOWN
        KeyEvent.KEYCODE_DPAD_LEFT -> InputButton.DPAD_LEFT
        KeyEvent.KEYCODE_DPAD_RIGHT -> InputButton.DPAD_RIGHT
        KeyEvent.KEYCODE_BUTTON_L1 -> InputButton.L1
        KeyEvent.KEYCODE_BUTTON_R1 -> InputButton.R1
        KeyEvent.KEYCODE_BUTTON_L2 -> InputButton.ZL
        KeyEvent.KEYCODE_BUTTON_R2 -> InputButton.ZR
        KeyEvent.KEYCODE_BUTTON_THUMBL -> InputButton.L3
        KeyEvent.KEYCODE_BUTTON_THUMBR -> InputButton.R3
        else -> null
    }

    fun handleKeyEvent(event: KeyEvent): Boolean {
        val action = event.action
        if (action != KeyEvent.ACTION_DOWN && action != KeyEvent.ACTION_UP) return false
        val dev = event.device ?: return false
        if (!isGameDevice(dev)) return false
        val side = resolveSide(event.deviceId, dev)
        if (side == 0) return false
        val button = buttonForKey(event.keyCode) ?: return false
        inputState.press(side, button, action == KeyEvent.ACTION_DOWN)
        syncInputTargets()
        return true
    }

    private fun applyDeadzone(v: Float): Float = if (kotlin.math.abs(v) < 0.18f) 0f else v

    fun handleMotionEvent(event: MotionEvent): Boolean {
        if (event.action != MotionEvent.ACTION_MOVE && event.action != MotionEvent.ACTION_DOWN) return false
        val dev = event.device ?: return false
        if (!isGameDevice(dev)) return false
        val side = resolveSide(event.deviceId, dev)
        if (side == 0) return false
        val hx = event.getAxisValue(MotionEvent.AXIS_HAT_X)
        val hy = event.getAxisValue(MotionEvent.AXIS_HAT_Y)
        val sx = applyDeadzone(event.getAxisValue(MotionEvent.AXIS_X))
        val sy = applyDeadzone(event.getAxisValue(MotionEvent.AXIS_Y))
        inputState.updateAxes(side, hx, hy, sx, sy)
        syncInputTargets()
        return true
    }

    private fun syncInputTargets() {
        inputState.computeTargets(-1, useAxes = true, out = leftTargets)
        inputState.computeTargets(1, useAxes = false, out = rightTargets)
        leftHand.setTargets(leftTargets)
        rightHand.setTargets(rightTargets)
    }

    // ------------------------------------------------------------
    // HUD и отрисовка
    // ------------------------------------------------------------
    private fun sensorLabel(source: Int): String = when (source) {
        SRC_CONTROLLER -> "джойкон"
        SRC_PHONE -> "телефон"
        else -> "нет"
    }

    private fun updateHud() {
        val lName = leftDevice?.name ?: "нет"
        val rName = rightDevice?.name ?: "нет"
        hudLines = listOf(
            "L: $lName   R: $rName" to true,
            "Гиро: L=${sensorLabel(leftSensorSource)}  R=${sensorLabel(rightSensorSource)}" to false,
            "ЛЕВАЯ: крест/стик ↑сред ←указ →безым ↓больш · ZL больш" to false,
            "ПРАВАЯ: Y указ · X сред · B безым · A больш · ZR больш" to false,
            "Камера: центр двух рук + поворот по гироскопу" to false
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w < 10f || h < 10f) return

        camera.setViewport(w, h, 52f)
        camera.lookAt(rig.target, rig.distance, rig.yaw, rig.pitch)

        renderer.draw(canvas, camera, leftHand, rightHand, physics, gloveScale)
        renderer.drawHud(canvas, hudLines, w, h)
    }

    companion object {
        private const val SRC_NONE = 0
        private const val SRC_CONTROLLER = 1
        private const val SRC_PHONE = 2
    }
}

// ============================================================
// Activity
// ============================================================
class MainActivity : Activity() {

    private lateinit var handView: HandView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        hideSystemUi()

        handView = HandView(this)
        setContentView(handView)
        ensureBluetoothPermissions()
    }

    private fun ensureBluetoothPermissions() {
        if (Build.VERSION.SDK_INT < 31) return
        val needed = ArrayList<String>(2)
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.BLUETOOTH_SCAN)
        }
        if (needed.isNotEmpty()) {
            requestPermissions(needed.toTypedArray(), REQ_BLUETOOTH)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_BLUETOOTH && ::handView.isInitialized) {
            handView.refreshDevices()
        }
    }

    override fun onResume() {
        super.onResume()
        hideSystemUi()
        if (::handView.isInitialized) handView.start()
    }

    override fun onPause() {
        super.onPause()
        if (::handView.isInitialized) handView.stop()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (::handView.isInitialized && handView.handleKeyEvent(event)) return true
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (::handView.isInitialized && handView.handleMotionEvent(event)) return true
        return super.dispatchGenericMotionEvent(event)
    }

    @Suppress("DEPRECATION")
    private fun hideSystemUi() {
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_FULLSCREEN
            )
    }

    companion object {
        private const val REQ_BLUETOOTH = 10
    }
}
