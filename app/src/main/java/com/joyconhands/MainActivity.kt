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
    private val rig = CameraRig()
    private val inputState = HandInputState()
    private val leftFusion = SensorFusion()
    private val rightFusion = SensorFusion()

    private val leftTargets = BooleanArray(FINGER_COUNT)
    private val rightTargets = BooleanArray(FINGER_COUNT)
    private val capsules = ArrayList<HandCapsule>(32)

    private val inputManager = context.getSystemService(Context.INPUT_SERVICE) as InputManager

    private var leftDevice: InputDevice? = null
    private var rightDevice: InputDevice? = null
    private var leftSensorManager: SensorManager? = null
    private var rightSensorManager: SensorManager? = null
    private var leftSensorsBound = false
    private var rightSensorsBound = false
    private var deviceListenerRegistered = false

    private var prevLeftPos = leftHand.worldPos
    private var prevRightPos = rightHand.worldPos
    private var leftVel = V3.ZERO
    private var rightVel = V3.ZERO

    private var running = false
    private var lastFrameNanos = 0L
    private var hudTimer = 0f
    private var hudLines: List<Pair<String, Boolean>> = emptyList()

    private val leftSensorListener = makeSensorListener(leftFusion)
    private val rightSensorListener = makeSensorListener(rightFusion)

    private fun makeSensorListener(fusion: SensorFusion): SensorEventListener =
        object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                when (event.sensor.type) {
                    Sensor.TYPE_GYROSCOPE -> fusion.updateGyro(
                        event.timestamp,
                        event.values[0], event.values[1], event.values[2]
                    )
                    Sensor.TYPE_ACCELEROMETER -> fusion.updateAccel(
                        event.timestamp,
                        event.values[0], event.values[1], event.values[2]
                    )
                }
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
        unbindSensors(left = true)
        unbindSensors(left = false)
        if (deviceListenerRegistered) {
            try {
                inputManager.unregisterInputDeviceListener(inputDeviceListener)
            } catch (_: Throwable) {}
            deviceListenerRegistered = false
        }
        inputState.reset()
        syncInputTargets()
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

    private fun nameSide(lowerName: String): Int = when {
        lowerName.contains("left") || lowerName.contains("(l)") ||
            lowerName.contains("joy-con l") || lowerName.endsWith(" l") -> -1
        lowerName.contains("right") || lowerName.contains("(r)") ||
            lowerName.contains("joy-con r") || lowerName.endsWith(" r") -> 1
        else -> 0
    }

    fun refreshDevices() {
        var lDev: InputDevice? = null
        var rDev: InputDevice? = null
        val unspecified = ArrayList<InputDevice>(2)
        try {
            for (id in InputDevice.getDeviceIds()) {
                val dev = InputDevice.getDevice(id) ?: continue
                if (!isGameDevice(dev)) continue
                val side = nameSide((dev.name ?: "").lowercase())
                when (side) {
                    -1 -> if (lDev == null) lDev = dev
                    1 -> if (rDev == null) rDev = dev
                    else -> if (unspecified.size < 4) unspecified.add(dev)
                }
            }
        } catch (_: Throwable) {}
        for (dev in unspecified) {
            if (lDev == null) lDev = dev else if (rDev == null) rDev = dev
        }
        updateLeftDevice(lDev)
        updateRightDevice(rDev)
        updateHud()
    }

    private fun updateLeftDevice(dev: InputDevice?) {
        val same = dev?.id == leftDevice?.id
        if (!same) {
            unbindSensors(left = true)
            leftDevice = dev
            leftFusion.reset()
        }
        if (running && !leftSensorsBound) bindSensors(left = true)
    }

    private fun updateRightDevice(dev: InputDevice?) {
        val same = dev?.id == rightDevice?.id
        if (!same) {
            unbindSensors(left = false)
            rightDevice = dev
            rightFusion.reset()
        }
        if (running && !rightSensorsBound) bindSensors(left = false)
    }

    private fun bindSensors(left: Boolean) {
        if (Build.VERSION.SDK_INT < 31) return
        val dev = if (left) leftDevice else rightDevice
        if (dev == null) return
        try {
            val sm = dev.sensorManager ?: return
            val listener = if (left) leftSensorListener else rightSensorListener
            if (left) leftSensorManager = sm else rightSensorManager = sm
            var registered = false
            sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let {
                if (sm.registerListener(listener, it, SensorManager.SENSOR_DELAY_GAME)) registered = true
            }
            sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let {
                if (sm.registerListener(listener, it, SensorManager.SENSOR_DELAY_GAME)) registered = true
            }
            if (left) leftSensorsBound = registered else rightSensorsBound = registered
        } catch (_: Throwable) {
            if (left) leftSensorsBound = false else rightSensorsBound = false
        }
    }

    private fun unbindSensors(left: Boolean) {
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
        KeyEvent.KEYCODE_BUTTON_L1, KeyEvent.KEYCODE_BUTTON_L2, KeyEvent.KEYCODE_BUTTON_THUMBL -> InputButton.L1
        KeyEvent.KEYCODE_BUTTON_R1, KeyEvent.KEYCODE_BUTTON_R2, KeyEvent.KEYCODE_BUTTON_THUMBR -> InputButton.R1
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
    private fun updateHud() {
        val lName = leftDevice?.name ?: "нет"
        val rName = rightDevice?.name ?: "нет"
        val sensorL = if (leftSensorsBound) "OK" else "—"
        val sensorR = if (rightSensorsBound) "OK" else "—"
        hudLines = listOf(
            "L: $lName   R: $rName   гиро: $sensorL/$sensorR" to true,
            "ЛЕВАЯ: стик/крест — 4 пальца, L1/SL — мизинец" to false,
            "ПРАВАЯ: Y указ · X сред · B безым · A больш · R1/SR мизинец" to false,
            "Камера: центр двух рук + поворот по гироскопу" to false,
            "Физика: шарик · кубик · треугольник на платформе" to false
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

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (::handView.isInitialized && handView.handleMotionEvent(event)) return true
        return super.onGenericMotionEvent(event)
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
