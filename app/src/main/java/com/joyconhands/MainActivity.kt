package com.joyconhands

import android.Manifest
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Choreographer
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.lifecycle.LifecycleOwner

// ============================================================
// View: камера (MediaPipe руки) + Joy-Con (кнопки, BT IMU, USB)
// + физика и 3D-рендер. Датчики смартфона не используются.
// ============================================================
class HandView(context: Context, lifecycleOwner: LifecycleOwner) : View(context) {

    private val density = resources.displayMetrics.density

    private val scene = SceneController()
    private val inputState = HandInputState()
    private val joyCon = JoyConManager(context.applicationContext, inputState, scene) { hudDirty = true }
    private val cameraTracker = CameraHandTracker(context.applicationContext, lifecycleOwner) { frame ->
        scene.onCameraFrame(frame)
        hudDirty = true
    }

    private val renderer = SceneRenderer(density)
    private val camera = Camera()
    private val rig = CameraRig().apply {
        target = V3(0f, 0.9f, 0f)
        yaw = 0f
        pitch = 0.30f
        distance = 5.5f
    }

    private val leftTargets = BooleanArray(FINGER_COUNT)
    private val rightTargets = BooleanArray(FINGER_COUNT)

    private var running = false
    private var cameraGranted = false
    private var lastFrameNanos = 0L
    private var hudTimer = 0f
    @Volatile private var hudDirty = true
    private var hudLines: List<Pair<String, Boolean>> = emptyList()

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        scene.physics.resetDemo()
        updateHud()
    }

    // ------------------------------------------------------------
    // Жизненный цикл и разрешение камеры
    // ------------------------------------------------------------
    fun setCameraPermission(granted: Boolean) {
        cameraGranted = granted
        if (running) {
            if (granted) cameraTracker.start() else cameraTracker.stop()
        }
        hudDirty = true
    }

    fun refreshDevices() {
        joyCon.refreshDevices()
        hudDirty = true
    }

    fun start() {
        if (running) return
        running = true
        joyCon.start()
        if (cameraGranted) cameraTracker.start()
        inputState.reset()
        for (i in 0 until FINGER_COUNT) {
            leftTargets[i] = false
            rightTargets[i] = false
        }
        scene.leftHand.setTargets(leftTargets)
        scene.rightHand.setTargets(rightTargets)
        lastFrameNanos = 0L
        hudDirty = true
        updateHud()
        Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    fun stop() {
        if (!running) return
        running = false
        Choreographer.getInstance().removeFrameCallback(frameCallback)
        cameraTracker.stop()
        joyCon.stop()
        inputState.reset()
        for (i in 0 until FINGER_COUNT) {
            leftTargets[i] = false
            rightTargets[i] = false
        }
        scene.leftHand.setTargets(leftTargets)
        scene.rightHand.setTargets(rightTargets)
        hudDirty = true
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
        // Сгибы 4 пальцев из кнопок/крестовины/стика соответствующей Joy-Con.
        inputState.computeTargets(-1, useAxes = true, out = leftTargets)
        inputState.computeTargets(1, useAxes = false, out = rightTargets)
        scene.leftHand.setTargets(leftTargets)
        scene.rightHand.setTargets(rightTargets)

        // Руки — из камеры; захват/вращение/физика — в SceneController.
        scene.update(dt, inputState)

        // Камера плавно следует за центром рук (стабильный yaw = 0).
        val center = (scene.leftWorldPos + scene.rightWorldPos) * 0.5f + V3(0f, 0.18f, 0f)
        rig.update(dt, center, V3(0f, 0f, 1f), 1f)

        hudTimer += dt
        if (hudTimer >= 0.2f || hudDirty) {
            hudTimer = 0f
            hudDirty = false
            updateHud()
        }
    }

    // ------------------------------------------------------------
    // Ввод
    // ------------------------------------------------------------
    fun handleScanCodeEvent(event: KeyEvent, button: InputButton): Boolean =
        joyCon.handleMappedButton(event, button)

    fun handleKeyEvent(event: KeyEvent): Boolean = joyCon.handleKeyEvent(event)

    fun handleMotionEvent(event: MotionEvent): Boolean = joyCon.handleMotionEvent(event)

    // ------------------------------------------------------------
    // HUD и отрисовка
    // ------------------------------------------------------------
    private fun updateHud() {
        val lDev = joyCon.leftName ?: "нет"
        val rDev = joyCon.rightName ?: "нет"
        val camLine = when {
            !cameraGranted -> "Камера: нет разрешения"
            cameraTracker.lastError != null -> "Камера: ${cameraTracker.lastError}"
            else -> "Камера: L=${if (scene.leftDetected) "да" else "—"} " +
                "R=${if (scene.rightDetected) "да" else "—"} " +
                "кадров=${cameraTracker.framesProcessed}"
        }
        val lines = ArrayList<Pair<String, Boolean>>(12)
        lines.add("L: $lDev   R: $rDev" to true)
        lines.add("Поворот: L=${scene.leftSource().label}  R=${scene.rightSource().label}" to false)
        lines.add(camLine to false)
        lines.add(
            "В руках: L=${SceneController.bodyLabel(scene.heldBody(-1))} " +
                "R=${SceneController.bodyLabel(scene.heldBody(1))}" to false
        )
        lines.add("ZL/ZR — захват/отпустить · L3/R3 — сброс угла" to false)
        lines.add("Крест/стик L · Y/X/B/A R — 4 пальца (без мизинца)" to false)
        lines.add("USB: ${joyCon.usbStatusLine()}" to false)
        for (d in joyCon.debugDeviceLines.take(4)) lines.add(d to false)
        hudLines = lines
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w < 10f || h < 10f) return

        camera.setViewport(w, h, 52f)
        camera.lookAt(rig.target, rig.distance, rig.yaw, rig.pitch)

        renderer.draw(canvas, camera, scene.leftHand, scene.rightHand, scene.physics, scene.gloveScale)
        renderer.drawHud(canvas, hudLines, w, h)
    }
}

// ============================================================
// Activity
// ============================================================
class MainActivity : ComponentActivity() {

    private lateinit var handView: HandView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.i(
            TAG,
            "Запуск: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE}) " +
                "Android ${Build.VERSION.RELEASE} SDK ${Build.VERSION.SDK_INT}"
        )
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        hideSystemUi()

        handView = HandView(this, this)
        setContentView(handView)
        handView.setCameraPermission(hasCameraPermission())
        ensurePermissions()
    }

    private fun hasCameraPermission(): Boolean =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun ensurePermissions() {
        val needed = ArrayList<String>(3)
        if (!hasCameraPermission()) needed.add(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT >= 31) {
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.BLUETOOTH_CONNECT)
            }
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.BLUETOOTH_SCAN)
            }
        }
        if (needed.isNotEmpty()) {
            requestPermissions(needed.toTypedArray(), REQ_PERMISSIONS)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMISSIONS && ::handView.isInitialized) {
            handView.setCameraPermission(hasCameraPermission())
            handView.refreshDevices()
        }
    }

    override fun onResume() {
        super.onResume()
        hideSystemUi()
        if (::handView.isInitialized) {
            handView.setCameraPermission(hasCameraPermission())
            handView.start()
        }
    }

    override fun onPause() {
        super.onPause()
        if (::handView.isInitialized) handView.stop()
    }

    /**
     * Обход hid-nintendo/Generic.kl: D-pad приходит как KEYCODE_UNKNOWN
     * с Linux scanCode 544..547 (BTN_DPAD_UP/DOWN/LEFT/RIGHT).
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (::handView.isInitialized) {
            if (event.keyCode == KeyEvent.KEYCODE_UNKNOWN) {
                val mapped = scanCodeToButton(event.scanCode)
                if (mapped != null && handView.handleScanCodeEvent(event, mapped)) return true
            }
            if (handView.handleKeyEvent(event)) return true
        }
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
        private const val TAG = "MainActivity"
        private const val REQ_PERMISSIONS = 10
    }
}
