package com.joyconhands

import android.Manifest
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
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
import java.util.Locale

// ============================================================
// View: камера (два цветных маркера cyan/red) + Joy-Con (кнопки, BT IMU, USB)
// + физика и 3D-рендер. Датчики смартфона не используются.
// ============================================================
class HandView(context: Context, lifecycleOwner: LifecycleOwner) : View(context) {

    private val density = resources.displayMetrics.density

    private val scene = SceneController()
    private val inputState = HandInputState()
    private val joyCon = JoyConManager(context.applicationContext, inputState, scene) { hudDirty = true }
    private val cameraTracker = CameraHandTracker(context, lifecycleOwner)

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
    private var helpVisible = false
    private var renderHz = 0f
    private var lastSnapshotSeq = -1L

    private var pipBitmap: Bitmap? = null
    private var pipPixelsSeq = -1L
    private val pBitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val pPipBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xE60B1220.toInt()
    }
    private val pPipBorder = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xFF7FB3D5.toInt()
    }
    private val pPipCyan = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xFF20E0FF.toInt()
    }
    private val pPipRed = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xFFFF4040.toInt()
    }
    private val pPipText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.LEFT
    }
    private val pPipStatusBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xCC0C1220.toInt()
    }
    private val pipRect = RectF()
    private val pipBoxRect = RectF()

    private class TouchButton(val id: String, val label: String) {
        val rect = RectF()
    }

    private val touchButtons = listOf(
        TouchButton("help", "?"),
        TouchButton("recenter", "Recenter"),
        TouchButton("cube", "Сброс куба"),
        TouchButton("invx", "InvX"),
        TouchButton("invy", "InvY"),
        TouchButton("invz", "InvZ")
    )
    private var pressedButtonId: String? = null
    private val pButton = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val pButtonText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
    }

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
        val instHz = 1f / dt.coerceAtLeast(0.001f)
        renderHz = if (renderHz <= 0f) instHz else renderHz + (instHz - renderHz) * 0.1f

        // Атомарный снимок фонового трекера: без блокировки рендера.
        val snapshot = cameraTracker.latest()
        if (snapshot.sequence != lastSnapshotSeq) {
            lastSnapshotSeq = snapshot.sequence
            scene.onCameraFrame(snapshot.frame)
        }

        // Сгибы 4 пальцев: только кнопки/крестовина, стик двигает руку.
        inputState.computeTargets(-1, useAxes = false, out = leftTargets)
        inputState.computeTargets(1, useAxes = false, out = rightTargets)
        scene.leftHand.setTargets(leftTargets)
        scene.rightHand.setTargets(rightTargets)

        // Joy-Con в руках: стик двигает руку, камера её не перезаписывает.
        scene.setControllerConnected(-1, joyCon.isConnected(-1))
        scene.setControllerConnected(1, joyCon.isConnected(1))

        // Движение рук, захват/бросок, вращение и физика — в SceneController.
        scene.update(dt, inputState)

        // Камера плавно следует за центром рук (стабильный yaw = 0).
        val center = (scene.leftWorldPos + scene.rightWorldPos) * 0.5f + V3(0f, 0.18f, 0f)
        rig.update(dt, center, V3(0f, 0f, 1f), 1f)

        hudTimer += dt
        if (hudTimer >= (if (helpVisible) 0.1f else 0.2f) || hudDirty) {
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
    private fun fmtRaw(p: MarkerPose): String {
        val r = p.raw ?: return "raw x=— y=— area=—"
        return String.format(Locale.US, "raw x=%.3f y=%.3f area=%.4f", r.x, r.y, r.area)
    }

    private fun fmtFiltered(p: MarkerPose): String =
        String.format(Locale.US, "filt x=%.3f y=%.3f area=%.4f", p.x, p.y, p.area)

    private fun fmtHsv(p: MarkerPose): String {
        val r = p.raw ?: return "HSV —"
        return String.format(Locale.US, "HSV H=%.0f S=%.0f V=%.0f", r.hue, r.sat, r.value)
    }

    private fun updateHud() {
        val lDev = joyCon.leftName ?: "нет"
        val rDev = joyCon.rightName ?: "нет"
        val snapshot = cameraTracker.latest()
        val frame = snapshot.frame
        val camLine = when {
            !cameraGranted -> "Камера: нет разрешения"
            cameraTracker.lastError != null -> "Камера: ${cameraTracker.lastError}"
            else -> "Камера: L=${if (scene.leftDetected) "да" else "—"} " +
                "R=${if (scene.rightDetected) "да" else "—"} " +
                "кадров=${cameraTracker.framesProcessed}"
        }
        val lines = ArrayList<Pair<String, Boolean>>(24)
        lines.add("L: $lDev   R: $rDev" to true)
        lines.add("Поворот: L=${scene.leftSource().label}  R=${scene.rightSource().label}" to false)
        lines.add(camLine to false)
        lines.add(
            "В руках: L=${SceneController.bodyLabel(scene.heldBody(-1))} " +
                "R=${SceneController.bodyLabel(scene.heldBody(1))}" to false
        )
        lines.add(
            "Inv X=${if (scene.invertX) "вкл" else "выкл"} " +
                "Y=${if (scene.invertY) "вкл" else "выкл"} " +
                "Z=${if (scene.invertZ) "вкл" else "выкл"} · " +
                "? — справка" to false
        )
        lines.add("Стик — рука X/Y · L1/R1 + стик ↑↓ — глубина" to true)
        lines.add("ZL/ZR — взять/бросить · гироскоп — вращение предмета" to false)
        lines.add("USB: ${joyCon.usbStatusLine()}" to false)
        for (d in joyCon.debugDeviceLines.take(1)) lines.add(d to false)
        if (helpVisible) {
            lines.add("— Управление —" to true)
            lines.add("ZL/ZR — взять/бросить (скорость руки задаёт бросок)" to false)
            lines.add("Стик L/R — рука по X/Y · L1/R1 + стик ↑↓ — глубина" to false)
            lines.add("L3/R3 — сброс центра поворота; гироскоп — вращение" to false)
            lines.add("L: крест — пальцы · R: Y/X/B/A — пальцы" to false)
            lines.add("R или Recenter — сброс рук/нейтраль камеры" to false)
            lines.add("Сброс куба — вернуть куб на место; InvX/Y/Z — инверсия осей" to false)
            lines.add("Камера: L=cyan/blue, R=red; Z=sqrt(area/area0)" to false)
            lines.add(
                String.format(
                    Locale.US,
                    "FPS: трекер=%.1f Гц · рендер=%.1f Гц",
                    frame.trackerHz,
                    renderHz
                ) to true
            )
            lines.add("L cyan  ${fmtRaw(frame.left)}" to false)
            lines.add("        ${fmtFiltered(frame.left)}  ${fmtHsv(frame.left)}" to false)
            lines.add("R red   ${fmtRaw(frame.right)}" to false)
            lines.add("        ${fmtFiltered(frame.right)}  ${fmtHsv(frame.right)}" to false)
        }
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
        if (helpVisible) drawDebugPip(canvas, w, h)
        drawTouchButtons(canvas, w, h)
    }

    /** Отладочное PiP-превью камеры с рамками маркеров и HSV-статусом. */
    private fun drawDebugPip(canvas: Canvas, w: Float, h: Float) {
        val snapshot = cameraTracker.latest()
        val d = density
        val pipW = 158f * d
        val pipH = 118f * d
        val margin = 12f * d
        pipRect.set(w - pipW - margin, margin, w - margin, margin + pipH)

        canvas.drawRoundRect(pipRect, 8f * d, 8f * d, pPipBg)

        val pv = snapshot.preview
        if (pv != null && pv.width > 0 && pv.height > 0) {
            var bmp = pipBitmap
            if (bmp == null || bmp.width != pv.width || bmp.height != pv.height) {
                pipBitmap?.recycle()
                bmp = Bitmap.createBitmap(pv.width, pv.height, Bitmap.Config.ARGB_8888)
                pipBitmap = bmp
                pipPixelsSeq = -1L
            }
            val bitmap = bmp
            if (bitmap != null) {
                if (pipPixelsSeq != snapshot.sequence) {
                    bitmap.setPixels(pv.pixels, 0, pv.width, 0, 0, pv.width, pv.height)
                    pipPixelsSeq = snapshot.sequence
                }
            canvas.save()
            canvas.clipRect(pipRect)
            canvas.translate(pipRect.centerX(), pipRect.centerY())
            val rot = ((pv.rotationDegrees % 360) + 360) % 360
            canvas.rotate(rot.toFloat())
            if (pv.mirrorX) canvas.scale(-1f, 1f)
            val swap = rot == 90 || rot == 270
            val dw = if (swap) pipRect.height() else pipRect.width()
            val dh = if (swap) pipRect.width() else pipRect.height()
            val dst = RectF(-dw * 0.5f, -dh * 0.5f, dw * 0.5f, dh * 0.5f)
            if (bitmap != null) canvas.drawBitmap(bitmap, null, dst, pBitmapPaint)
            canvas.restore()
            }
        }

        drawPipBox(canvas, snapshot.frame.left, pPipCyan, "L", d)
        drawPipBox(canvas, snapshot.frame.right, pPipRed, "R", d)

        // Строка HSV-статуса внизу превью.
        val statusH = 15f * d
        val statusTop = pipRect.bottom - statusH
        canvas.drawRect(pipRect.left, statusTop, pipRect.right, pipRect.bottom, pPipStatusBg)
        pPipText.textSize = 9f * d
        val lr = snapshot.frame.left.raw
        val rr = snapshot.frame.right.raw
        val lTxt = if (lr != null) {
            String.format(Locale.US, "L H=%.0f S=%.0f V=%.0f", lr.hue, lr.sat, lr.value)
        } else "L —"
        val rTxt = if (rr != null) {
            String.format(Locale.US, "R H=%.0f S=%.0f V=%.0f", rr.hue, rr.sat, rr.value)
        } else "R —"
        val baseline = statusTop + statusH - 4f * d
        canvas.drawText(lTxt, pipRect.left + 5f * d, baseline, pPipText)
        pPipText.textAlign = Paint.Align.RIGHT
        canvas.drawText(rTxt, pipRect.right - 5f * d, baseline, pPipText)
        pPipText.textAlign = Paint.Align.LEFT

        pPipBorder.strokeWidth = 1.5f * d
        canvas.drawRoundRect(pipRect, 8f * d, 8f * d, pPipBorder)
    }

    private fun drawPipBox(
        canvas: Canvas,
        pose: MarkerPose,
        paint: Paint,
        label: String,
        d: Float
    ) {
        val raw = pose.raw
        if (raw == null && !pose.detected) return
        val nx = raw?.x ?: pose.x
        val ny = raw?.y ?: pose.y
        val cx = pipRect.left + nx * pipRect.width()
        val cy = pipRect.top + ny * pipRect.height()
        val bw = ((raw?.bboxW?.takeIf { it > 0f } ?: pose.bboxW) * pipRect.width()).coerceAtLeast(16f * d)
        val bh = ((raw?.bboxH?.takeIf { it > 0f } ?: pose.bboxH) * pipRect.height()).coerceAtLeast(16f * d)
        val hw = (bw * 0.5f).coerceAtLeast(8f * d)
        val hh = (bh * 0.5f).coerceAtLeast(8f * d)
        pipBoxRect.set(cx - hw, cy - hh, cx + hw, cy + hh)
        paint.strokeWidth = 2f * d
        canvas.drawRect(pipBoxRect, paint)
        pPipText.textSize = 10f * d
        val ty = (pipBoxRect.top - 2f * d).coerceIn(pipRect.top + 10f * d, pipRect.bottom - 18f * d)
        canvas.drawText(label, pipBoxRect.left.coerceIn(pipRect.left + 3f * d, pipRect.right - 12f * d), ty, pPipText)
    }

    private fun drawTouchButtons(canvas: Canvas, w: Float, h: Float) {
        val d = density
        val gap = 6f * d
        val padX = 10f * d
        val bh = 32f * d
        pButtonText.textSize = 12f * d
        val widths = touchButtons.map { pButtonText.measureText(it.label) + padX * 2f }
        val total = widths.sum() + gap * (touchButtons.size - 1)
        var x = ((w - total) * 0.5f).coerceAtLeast(gap)
        val top = h - bh - 10f * d
        for ((i, btn) in touchButtons.withIndex()) {
            val bw = widths[i]
            btn.rect.set(x, top, x + bw, top + bh)
            val active = when (btn.id) {
                "help" -> helpVisible
                "invx" -> scene.invertX
                "invy" -> scene.invertY
                "invz" -> scene.invertZ
                "recenter" -> pressedButtonId == "recenter"
                else -> pressedButtonId == btn.id
            }
            pButton.color = if (active) 0xFF2F80ED.toInt() else 0xCC17233A.toInt()
            canvas.drawRoundRect(btn.rect, 10f * d, 10f * d, pButton)
            val baseline = btn.rect.centerY() - (pButtonText.descent() + pButtonText.ascent()) * 0.5f
            canvas.drawText(btn.label, btn.rect.centerX(), baseline, pButtonText)
            x += bw + gap
        }
    }

    fun recenter() {
        scene.recenter()
        hudDirty = true
        updateHud()
    }

    fun resetCube() {
        scene.resetCube()
        hudDirty = true
        updateHud()
    }

    private fun onTouchButton(id: String) {
        when (id) {
            "help" -> {
                helpVisible = !helpVisible
                cameraTracker.previewEnabled = helpVisible
            }
            "recenter" -> recenter()
            "cube" -> resetCube()
            "invx" -> scene.invertX = !scene.invertX
            "invy" -> scene.invertY = !scene.invertY
            "invz" -> scene.invertZ = !scene.invertZ
        }
        hudDirty = true
        updateHud()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val hit = touchButtons.firstOrNull { it.rect.contains(event.x, event.y) }
                if (hit != null) {
                    pressedButtonId = hit.id
                    invalidate()
                    return true
                }
            }
            MotionEvent.ACTION_UP -> {
                val id = pressedButtonId
                pressedButtonId = null
                if (id != null) {
                    val hit = touchButtons.firstOrNull { it.id == id }
                    if (hit != null && hit.rect.contains(event.x, event.y)) {
                        performClick()
                        onTouchButton(id)
                    }
                    invalidate()
                    return true
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                if (pressedButtonId != null) {
                    pressedButtonId = null
                    invalidate()
                    return true
                }
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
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
        permissions: Array<String>,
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
            if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_R) {
                handView.recenter()
                return true
            }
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
