package com.joyconhands

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Bundle
import android.view.Choreographer
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

// ============================================================
// Математика
// ============================================================
data class V3(val x: Float, val y: Float, val z: Float) {
    operator fun plus(o: V3) = V3(x + o.x, y + o.y, z + o.z)
    operator fun minus(o: V3) = V3(x - o.x, y - o.y, z - o.z)
    operator fun times(s: Float) = V3(x * s, y * s, z * s)
    fun dot(o: V3) = x * o.x + y * o.y + z * o.z
    fun cross(o: V3) = V3(y * o.z - z * o.y, z * o.x - x * o.z, x * o.y - y * o.x)
    fun len() = sqrt(x * x + y * y + z * z)
    fun norm(): V3 {
        val l = len()
        return if (l > 1e-5f) V3(x / l, y / l, z / l) else V3(0f, 0f, 1f)
    }
}

data class Quat(val x: Float, val y: Float, val z: Float, val w: Float) {
    fun norm(): Quat {
        val l = sqrt(x * x + y * y + z * z + w * w)
        return if (l > 1e-6f) Quat(x / l, y / l, z / l, w / l) else ID
    }

    fun mul(o: Quat): Quat = Quat(
        w * o.x + x * o.w + y * o.z - z * o.y,
        w * o.y - x * o.z + y * o.w + z * o.x,
        w * o.z + x * o.y - y * o.x + z * o.w,
        w * o.w - x * o.x - y * o.y - z * o.z
    ).norm()

    fun rotate(v: V3): V3 {
        val qv = V3(x, y, z)
        val t = qv.cross(v) * 2f
        return v + t * w + qv.cross(t)
    }

    companion object {
        val ID = Quat(0f, 0f, 0f, 1f)

        fun fromAxisAngle(axis: V3, angle: Float): Quat {
            val a = axis.norm()
            val s = sin(angle / 2f)
            val c = cos(angle / 2f)
            return Quat(a.x * s, a.y * s, a.z * s, c).norm()
        }

        fun nlerp(a: Quat, b: Quat, t: Float): Quat {
            var bx = b.x
            var by = b.y
            var bz = b.z
            var bw = b.w
            val dot = a.x * bx + a.y * by + a.z * bz + a.w * bw
            if (dot < 0f) {
                bx = -bx
                by = -by
                bz = -bz
                bw = -bw
            }
            return Quat(
                a.x + (bx - a.x) * t,
                a.y + (by - a.y) * t,
                a.z + (bz - a.z) * t,
                a.w + (bw - a.w) * t
            ).norm()
        }
    }
}

// ============================================================
// 3D-геометрия руки
// ============================================================
data class Sphere3(val c: V3, val rx: Float, val ry: Float, val rz: Float)
data class Seg3(val a: V3, val b: V3, val rA: Float, val rB: Float)

class HandGeo {
    val palmSpheres = ArrayList<Sphere3>()
    val fingerSegs = ArrayList<Seg3>()
    var cuffA = V3(0f, 0f, 0f)
    var cuffB = V3(0f, 0f, 0f)
    var cuffR = 0.30f
}

class Hand3D(val isLeft: Boolean) {
    val basePos = V3(if (isLeft) -0.85f else 0.85f, 0.02f, 0f)
    val offset = V3(0f, 0f, 0f) // смещение от акселерометра
    val quat = Quat.ID            // поворот от гироскопа
    val curl = FloatArray(4)
    val target = FloatArray(4)

    fun setTargets(t: BooleanArray) {
        for (i in 0..3) target[i] = if (t[i]) 1f else 0f
    }

    fun update(dt: Float) {
        val k = (dt * 16f).coerceIn(0.05f, 0.45f)
        for (i in 0..3) curl[i] += (target[i] - curl[i]) * k
    }

    fun buildGeo(): HandGeo {
        val geo = HandGeo()
        val ts = if (isLeft) 1f else -1f
        val p0 = basePos + offset

        // Ладонь (объёмная)
        geo.palmSpheres.add(Sphere3(p0 + V3(0f, -0.12f, 0f), 0.48f, 0.42f, 0.46f))
        geo.palmSpheres.add(Sphere3(p0 + V3(0f, -0.35f, 0.01f), 0.38f, 0.26f, 0.34f))
        geo.palmSpheres.add(Sphere3(p0 + V3(ts * 0.27f, -0.18f, 0.08f), 0.25f, 0.30f, 0.28f))

        // Манжета
        geo.cuffA = p0 + V3(0f, -0.42f, 0f)
        geo.cuffB = p0 + V3(0f, -0.72f, 0f)
        geo.cuffR = 0.30f

        // 4 пальца: 0=большой, 1=указательный, 2=средний, 3=безымянный
        val baseX = floatArrayOf(ts * 0.42f, ts * 0.28f, ts * 0.10f, ts * -0.10f)
        val baseY = floatArrayOf(-0.16f, 0.20f, 0.23f, 0.21f)
        val baseZ = floatArrayOf(0.06f, 0f, 0f, 0f)
        val spread = floatArrayOf(ts * -0.85f, ts * -0.05f, ts * -0.01f, ts * 0.04f)
        val radius = floatArrayOf(0.125f, 0.118f, 0.124f, 0.116f)
        val lengths = arrayOf(
            floatArrayOf(0.27f, 0.23f, 0.19f),
            floatArrayOf(0.33f, 0.27f, 0.22f),
            floatArrayOf(0.36f, 0.29f, 0.23f),
            floatArrayOf(0.32f, 0.26f, 0.21f)
        )

        for (f in 0..3) {
            var p = V3(baseX[f], baseY[f], baseZ[f])
            var totalX = if (f == 0) 0.12f else 0f
            val c = curl[f]

            for (j in 0..2) {
                val ang = if (f == 0) {
                    when (j) {
                        0 -> 0.18f + c * 0.80f
                        1 -> c * 1.10f
                        else -> c * 0.95f
                    }
                } else {
                    when (j) {
                        0 -> 0.06f + c * 1.15f
                        1 -> 0.06f + c * 1.35f
                        else -> 0.03f + c * 1.05f
                    }
                }
                totalX += ang

                val y = cos(totalX)
                val z = sin(totalX)
                val sp = spread[f]
                val dir = V3(-y * sin(sp), y * cos(sp), z)
                val next = p + dir * lengths[f][j]

                val rA = radius[f] * (1f - j * 0.08f)
                val rB = radius[f] * (1f - (j + 1) * 0.075f)
                geo.fingerSegs.add(Seg3(p0 + p, p0 + next, rA, rB))
                p = next
            }
        }

        return geo
    }
}

// ============================================================
// 2D-вспомогательные
// ============================================================
data class P2(val x: Float, val y: Float)
data class Proj(val x: Float, val y: Float, val z: Float, val s: Float)
class DrawItem(val depth: Float, val draw: (Canvas) -> Unit)

private fun cross2(o: P2, a: P2, b: P2): Float =
    (a.x - o.x) * (b.y - o.y) - (a.y - o.y) * (b.x - o.x)

private fun convexHull(points: List<P2>): List<P2> {
    if (points.size <= 2) return points
    val pts = points.sortedWith(compareBy({ it.x }, { it.y }))
    val lower = ArrayList<P2>()
    for (p in pts) {
        while (lower.size >= 2 && cross2(lower[lower.size - 2], lower.last(), p) <= 0f) {
            lower.removeAt(lower.size - 1)
        }
        lower.add(p)
    }
    val upper = ArrayList<P2>()
    for (i in pts.indices.reversed()) {
        val p = pts[i]
        while (upper.size >= 2 && cross2(upper[upper.size - 2], upper.last(), p) <= 0f) {
            upper.removeAt(upper.size - 1)
        }
        upper.add(p)
    }
    lower.removeAt(lower.size - 1)
    upper.removeAt(upper.size - 1)
    return lower + upper
}

// ============================================================
// View: рендер + сенсоры Joy-Con
// ============================================================
class HandView(context: Context) : View(context), SensorEventListener {

    private val density = resources.displayMetrics.density
    private val leftHand = Hand3D(true)
    private val rightHand = Hand3D(false)

    // Состояния кнопок: 0=большой,1=указательный,2=средний,3=безымянный
    private val leftHeld = BooleanArray(4)
    private val rightHeld = BooleanArray(4)
    private val leftHat = BooleanArray(4) // up, down, left, right

    private var leftDevice: InputDevice? = null
    private var rightDevice: InputDevice? = null
    private var leftSensorManager: SensorManager? = null
    private var rightSensorManager: SensorManager? = null

    private var lastDebug = "нажми кнопку Joy-Con"

    // Камера
    private var camPos = V3(0f, 0.02f, 4.5f)
    private var camRight = V3(1f, 0f, 0f)
    private var camUp = V3(0f, 1f, 0f)
    private var camFwd = V3(0f, 0f, -1f)
    private var focal = 1000f
    private var cx = 500f
    private var cy = 300f

    private var running = false
    private var lastFrameNanos = 0L

    // Цвета (белые мультяшные)
    private val COL_BG = Color.rgb(30, 34, 42)
    private val COL_OUTLINE = Color.BLACK
    private val COL_FILL_TOP = Color.WHITE
    private val COL_FILL_BOTTOM = Color.rgb(225, 225, 225)
    private val COL_HOLE = Color.BLACK

    private val pFill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pOutline = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pShadow = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pHighlight = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pOvalFill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pOvalOutline = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pHole = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pGrid = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pText = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pTextSmall = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pHudBg = Paint(Paint.ANTI_ALIAS_FLAG)

    private val leftSensorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            when (event.sensor.type) {
                Sensor.TYPE_GYROSCOPE -> {
                    val w = V3(event.values[0], event.values[1], event.values[2])
                    val angle = w.len() * 0.016f
                    if (angle > 1e-4f) {
                        val dq = Quat.fromAxisAngle(w.norm(), angle)
                        leftHand.quat = dq.mul(leftHand.quat)
                    }
                }
                Sensor.TYPE_ACCELEROMETER -> {
                    val ax = event.values[0]
                    val ay = event.values[1]
                    val az = event.values[2]
                    val roll = atan2(ax, az)
                    val pitch = atan2(ay, az)
                    leftHand.offset = V3(roll * 0.35f, -pitch * 0.35f, 0f)
                }
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    private val rightSensorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            when (event.sensor.type) {
                Sensor.TYPE_GYROSCOPE -> {
                    val w = V3(event.values[0], event.values[1], event.values[2])
                    val angle = w.len() * 0.016f
                    if (angle > 1e-4f) {
                        val dq = Quat.fromAxisAngle(w.norm(), angle)
                        rightHand.quat = dq.mul(rightHand.quat)
                    }
                }
                Sensor.TYPE_ACCELEROMETER -> {
                    val ax = event.values[0]
                    val ay = event.values[1]
                    val az = event.values[2]
                    val roll = atan2(ax, az)
                    val pitch = atan2(ay, az)
                    rightHand.offset = V3(roll * 0.35f, -pitch * 0.35f, 0f)
                }
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    init {
        isFocusable = true
        isFocusableInTouchMode = true

        pFill.style = Paint.Style.STROKE
        pFill.strokeCap = Paint.Cap.ROUND

        pOutline.style = Paint.Style.STROKE
        pOutline.strokeCap = Paint.Cap.ROUND
        pOutline.color = COL_OUTLINE

        pShadow.style = Paint.Style.STROKE
        pShadow.strokeCap = Paint.Cap.ROUND
        pShadow.color = Color.argb(35, 0, 0, 0)

        pHighlight.style = Paint.Style.STROKE
        pHighlight.strokeCap = Paint.Cap.ROUND
        pHighlight.color = Color.argb(190, 255, 255, 255)

        pOvalFill.style = Paint.Style.FILL
        pOvalFill.color = COL_FILL_TOP

        pOvalOutline.style = Paint.Style.STROKE
        pOvalOutline.color = COL_OUTLINE

        pHole.style = Paint.Style.FILL
        pHole.color = COL_HOLE

        pText.color = Color.WHITE
        pText.textSize = 11f * density

        pTextSmall.color = Color.LTGRAY
        pTextSmall.textSize = 9.5f * density

        pHudBg.color = Color.argb(210, 10, 12, 18)
    }

    fun start() {
        if (running) return
        running = true
        refreshDevices()
        lastFrameNanos = 0L
        Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    fun stop() {
        if (!running) return
        running = false
        unregisterSensors()
        Choreographer.getInstance().removeFrameCallback(frameCallback)
    }

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running) return
            val dt = if (lastFrameNanos == 0L) 0.016f
            else ((frameTimeNanos - lastFrameNanos) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
            lastFrameNanos = frameTimeNanos

            leftHand.update(dt)
            rightHand.update(dt)
            invalidate()
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    // ------------------------------------------------------------
    // Устройства и сенсоры
    // ------------------------------------------------------------
    private fun refreshDevices() {
        var lDev: InputDevice? = null
        var rDev: InputDevice? = null
        try {
            for (id in InputDevice.getDeviceIds()) {
                val dev = InputDevice.getDevice(id) ?: continue
                val n = (dev.name ?: "").lowercase()
                val isGame = ((dev.sources and InputDevice.SOURCE_GAMEPAD) != 0) ||
                    ((dev.sources and InputDevice.SOURCE_JOYSTICK) != 0) ||
                    n.contains("joy") || n.contains("nintendo")
                if (!isGame) continue
                val side = detectSide(id, dev)
                if (side < 0) lDev = dev else rDev = dev
            }
        } catch (_: Throwable) {}

        if (lDev != leftDevice) {
            leftDevice = lDev
            leftSensorManager?.let { unregisterSensors(it, leftSensorListener) }
            leftSensorManager = if (Build.VERSION.SDK_INT >= 31 && lDev != null) {
                lDev.getSensorManager()
            } else null
            leftSensorManager?.let { registerSensors(it, leftSensorListener) }
        }
        if (rDev != rightDevice) {
            rightDevice = rDev
            rightSensorManager?.let { unregisterSensors(it, rightSensorListener) }
            rightSensorManager = if (Build.VERSION.SDK_INT >= 31 && rDev != null) {
                rDev.getSensorManager()
            } else null
            rightSensorManager?.let { registerSensors(it, rightSensorListener) }
        }
    }

    private fun registerSensors(sm: SensorManager, listener: SensorEventListener) {
        sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let {
            sm.registerListener(listener, it, SensorManager.SENSOR_DELAY_GAME)
        }
        sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let {
            sm.registerListener(listener, it, SensorManager.SENSOR_DELAY_GAME)
        }
    }

    private fun unregisterSensors(sm: SensorManager, listener: SensorEventListener) {
        sm.unregisterListener(listener)
    }

    private fun unregisterSensors() {
        leftSensorManager?.let { unregisterSensors(it, leftSensorListener) }
        rightSensorManager?.let { unregisterSensors(it, rightSensorListener) }
    }

    private fun detectSide(deviceId: Int, device: InputDevice?): Int {
        val name = (device?.name ?: "").lowercase()
        return when {
            name.contains("left") || name.contains("(l)") || name.contains("joy-con l") -> -1
            name.contains("right") || name.contains("(r)") || name.contains("joy-con r") -> 1
            else -> if (leftDevice == null) -1 else 1
        }
    }

    override fun onSensorChanged(event: SensorEvent) {}

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    // ------------------------------------------------------------
    // Кнопки
    // ------------------------------------------------------------
    fun handleKeyEvent(event: KeyEvent): Boolean {
        val action = event.action
        if (action != KeyEvent.ACTION_DOWN && action != KeyEvent.ACTION_UP) return false

        val dev = event.device
        val name = (dev?.name ?: "").lowercase()
        val sources = dev?.sources ?: 0
        val isGame = ((sources and InputDevice.SOURCE_GAMEPAD) != 0) ||
            ((sources and InputDevice.SOURCE_JOYSTICK) != 0) ||
            name.contains("joy") || name.contains("nintendo")
        if (!isGame) return false

        val side = detectSide(event.deviceId, dev)
        val kc = event.keyCode
        val pressed = action == KeyEvent.ACTION_DOWN

        val finger = if (side < 0) mapLeft(kc) else mapRight(kc)
        if (finger >= 0) {
            val arr = if (side < 0) leftHeld else rightHeld
            arr[finger] = pressed
            return true
        }
        return false
    }

    // Правая рука: X→средний(2), Y→указательный(1), A→безымянный(3), B→большой(0)
    private fun mapRight(kc: Int): Int = when (kc) {
        KeyEvent.KEYCODE_BUTTON_X -> 2
        KeyEvent.KEYCODE_BUTTON_Y -> 1
        KeyEvent.KEYCODE_BUTTON_A -> 3
        KeyEvent.KEYCODE_BUTTON_B -> 0
        else -> -1
    }

    // Левая рука: вверх→средний(2), влево→указательный(1), вправо→безымянный(3), вниз→большой(0)
    private fun mapLeft(kc: Int): Int = when (kc) {
        KeyEvent.KEYCODE_DPAD_UP -> 2
        KeyEvent.KEYCODE_DPAD_LEFT -> 1
        KeyEvent.KEYCODE_DPAD_RIGHT -> 3
        KeyEvent.KEYCODE_DPAD_DOWN -> 0
        else -> -1
    }

    fun handleMotionEvent(event: MotionEvent): Boolean {
        if (event.action != MotionEvent.ACTION_MOVE) return false
        val dev = event.device ?: return false
        val n = (dev.name ?: "").lowercase()
        val isGame = ((dev.sources and InputDevice.SOURCE_GAMEPAD) != 0) ||
            ((dev.sources and InputDevice.SOURCE_JOYSTICK) != 0) ||
            n.contains("joy") || n.contains("nintendo")
        if (!isGame) return false

        val side = detectSide(event.deviceId, dev)
        if (side < 0) {
            val hx = event.getAxisValue(MotionEvent.AXIS_HAT_X)
            val hy = event.getAxisValue(MotionEvent.AXIS_HAT_Y)
            leftHat[0] = hy < -0.5f
            leftHat[1] = hy > 0.5f
            leftHat[2] = hx < -0.5f
            leftHat[3] = hx > 0.5f

            // Обновляем target левой руки с учётом hat
            val t = BooleanArray(4)
            t[0] = leftHeld[0] || leftHat[1] // вниз → большой
            t[1] = leftHeld[1] || leftHat[2] // влево → указательный
            t[2] = leftHeld[2] || leftHat[0] // вверх → средний
            t[3] = leftHeld[3] || leftHat[3] // вправо → безымянный
            leftHand.setTargets(t)
            return true
        } else {
            // Для правой руки стики игнорируем
            val t = BooleanArray(4)
            t[0] = rightHeld[0]
            t[1] = rightHeld[1]
            t[2] = rightHeld[2]
            t[3] = rightHeld[3]
            rightHand.setTargets(t)
            return true
        }
    }

    // ------------------------------------------------------------
    // Рендер
    // ------------------------------------------------------------
    private fun project(p: V3): Proj? {
        val dx = p.x - camPos.x
        val dy = p.y - camPos.y
        val dz = p.z - camPos.z
        val z = dx * camFwd.x + dy * camFwd.y + dz * camFwd.z
        if (z <= 0.12f) return null
        val x = dx * camRight.x + dy * camRight.y + dz * camRight.z
        val y = dx * camUp.x + dy * camUp.y + dz * camUp.z
        val s = focal / z
        return Proj(cx + x * s, cy - y * s, z, s)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w < 10f || h < 10f) return

        canvas.drawColor(COL_BG)

        val aspect = w / h
        val fov = Math.toRadians(52.0).toFloat()
        val halfTan = tan(fov / 2f)

        val needW = 2.75f
        val needH = 2.25f
        val dist = max(needH / (2f * halfTan), needW / (2f * halfTan * aspect)) * 1.18f

        val center = V3(0f, 0.02f, 0f)
        val back = Quat.ID.rotate(V3(0f, 0f, 1f))
        camRight = Quat.ID.rotate(V3(1f, 0f, 0f))
        camUp = Quat.ID.rotate(V3(0f, 1f, 0f))
        camFwd = back * -1f
        camPos = center + back * dist
        focal = (h / 2f) / halfTan
        cx = w / 2f
        cy = h / 2f

        drawGrid(canvas)

        val items = ArrayList<DrawItem>()
        collectHandItems(items, leftHand.buildGeo())
        collectHandItems(items, rightHand.buildGeo())
        items.sortByDescending { it.depth }

        for (item in items) item.draw(canvas)

        drawHud(canvas, w, h)
    }

    private fun drawGrid(canvas: Canvas) {
        pGrid.style = Paint.Style.STROKE
        pGrid.color = Color.argb(75, 95, 140, 185)
        pGrid.strokeWidth = 1.2f * density

        val zWall = -2.2f
        for (i in -6..6) {
            val x = i * 0.8f
            drawLine3D(canvas, V3(x, -2.0f, zWall), V3(x, 4.0f, zWall))
        }
        for (j in -3..6) {
            val y = j * 0.8f
            drawLine3D(canvas, V3(-5.0f, y, zWall), V3(5.0f, y, zWall))
        }

        val yFloor = -1.4f
        for (i in -6..6) {
            val x = i * 0.8f
            drawLine3D(canvas, V3(x, yFloor, -2.2f), V3(x, yFloor, 3.5f))
        }
        for (j in 0..7) {
            val z = -2.2f + j * 0.8f
            drawLine3D(canvas, V3(-5.0f, yFloor, z), V3(5.0f, yFloor, z))
        }
    }

    private fun drawLine3D(canvas: Canvas, a: V3, b: V3) {
        val pa = project(a) ?: return
        val pb = project(b) ?: return
        canvas.drawLine(pa.x, pa.y, pb.x, pb.y, pGrid)
    }

    private fun collectHandItems(items: ArrayList<DrawItem>, geo: HandGeo) {
        val outlinePx = 4.2f * density

        // Манжета
        val cuffA = project(geo.cuffA)
        val cuffB = project(geo.cuffB)
        if (cuffA != null && cuffB != null) {
            val rPx = ((geo.cuffR * cuffA.s) + (geo.cuffR * cuffB.s)) * 0.5f
            val depth = (cuffA.z + cuffB.z) * 0.5f + 0.08f
            items.add(DrawItem(depth) { c ->
                drawCapsule(c, cuffA.x, cuffA.y, cuffB.x, cuffB.y, rPx, outlinePx)
                // Ободок и отверстие
                val rimX = cuffB.x
                val rimY = cuffB.y - rPx * 0.14f
                val rimRx = rPx * 0.86f
                val rimRy = rPx * 0.30f
                val rimRect = RectF(rimX - rimRx, rimY - rimRy, rimX + rimRx, rimY + rimRy)
                pOvalFill.color = COL_FILL_TOP
                c.drawOval(rimRect, pOvalFill)
                pOvalOutline.strokeWidth = outlinePx * 1.1f
                c.drawOval(rimRect, pOvalOutline)
                val holeRx = rPx * 0.52f
                val holeRy = rPx * 0.19f
                val holeRect = RectF(rimX - holeRx, rimY - holeRy, rimX + holeRx, rimY + holeRy)
                c.drawOval(holeRect, pHole)
            })
        }

        // Ладонь
        val hullPts = ArrayList<P2>()
        var avgZ = 0f
        var count = 0
        for (s in geo.palmSpheres) {
            val pc = project(s.c) ?: continue
            avgZ += pc.z
            count++
            val rx = s.rx * pc.s
            val ry = s.ry * pc.s
            for (k in 0 until 12) {
                val a = k * (Math.PI.toFloat() * 2f / 12f)
                hullPts.add(P2(pc.x + cos(a) * rx, pc.y + sin(a) * ry))
            }
        }
        if (count > 0 && hullPts.size >= 3) {
            avgZ /= count
            val hull = convexHull(hullPts)
            items.add(DrawItem(avgZ + 0.03f) { c -> drawHull(c, hull, outlinePx) })
        }

        // Пальцы
        for (seg in geo.fingerSegs) {
            val pa = project(seg.a) ?: continue
            val pb = project(seg.b) ?: continue
            val rPx = ((seg.rA * pa.s) + (seg.rB * pb.s)) * 0.5f
            val depth = (pa.z + pb.z) * 0.5f - 0.01f
            items.add(DrawItem(depth) { c -> drawCapsule(c, pa.x, pa.y, pb.x, pb.y, rPx, outlinePx) })
        }
    }

    private fun drawCapsule(canvas: Canvas, x1: Float, y1: Float, x2: Float, y2: Float, r: Float, outlinePx: Float) {
        val w = max(r * 2f, 2f)

        // Тень
        pShadow.strokeWidth = w + outlinePx * 2.6f
        canvas.drawLine(x1 + outlinePx * 0.3f, y1 + outlinePx * 0.3f, x2 + outlinePx * 0.3f, y2 + outlinePx * 0.3f, pShadow)

        // Обводка
        pOutline.strokeWidth = w + outlinePx * 2f
        canvas.drawLine(x1, y1, x2, y2, pOutline)

        // Заливка с градиентом
        pFill.strokeWidth = w
        pFill.shader = LinearGradient(
            x1 - r * 0.5f, y1 - r * 0.5f,
            x2 + r * 0.5f, y2 + r * 0.5f,
            COL_FILL_TOP, COL_FILL_BOTTOM,
            Shader.TileMode.CLAMP
        )
        canvas.drawLine(x1, y1, x2, y2, pFill)
        pFill.shader = null

        // Блик
        if (r > 4f) {
            val dx = x2 - x1
            val dy = y2 - y1
            val len = sqrt(dx * dx + dy * dy)
            if (len > 1f) {
                val nx = -dy / len * r * 0.35f
                val ny = dx / len * r * 0.35f
                pHighlight.strokeWidth = r * 0.34f
                canvas.drawLine(x1 + nx, y1 + ny, x2 + nx, y2 + ny, pHighlight)
            }
        }
    }

    private fun drawHull(canvas: Canvas, pts: List<P2>, outlinePx: Float) {
        if (pts.size < 3) return
        val path = Path()
        val last = pts.last()
        val first = pts.first()
        path.moveTo((last.x + first.x) * 0.5f, (last.y + first.y) * 0.5f)
        for (i in pts.indices) {
            val curr = pts[i]
            val next = pts[(i + 1) % pts.size]
            val mx = (curr.x + next.x) * 0.5f
            val my = (curr.y + next.y) * 0.5f
            path.quadTo(curr.x, curr.y, mx, my)
        }
        path.close()

        // Тень
        canvas.save()
        canvas.translate(outlinePx * 0.3f, outlinePx * 0.3f)
        pShadow.strokeWidth = outlinePx * 2.8f
        canvas.drawPath(path, pShadow)
        canvas.restore()

        // Заливка с градиентом
        val bounds = RectF()
        path.computeBounds(bounds, true)
        pOvalFill.shader = LinearGradient(
            bounds.left, bounds.top, bounds.right, bounds.bottom,
            COL_FILL_TOP, COL_FILL_BOTTOM, Shader.TileMode.CLAMP
        )
        canvas.drawPath(path, pOvalFill)
        pOvalFill.shader = null

        // Обводка
        pOvalOutline.strokeWidth = outlinePx * 1.25f
        canvas.drawPath(path, pOvalOutline)
    }

    private fun drawHud(canvas: Canvas, w: Float, h: Float) {
        val d = density
        val pad = 7f * d
        val left = 10f * d
        val top = 10f * d

        val line1 = "L: ${if (leftDevice != null) "OK" else "нет"}   R: ${if (rightDevice != null) "OK" else "нет"}"
        val line2 = "R: X=сред  Y=указ  A=безым  B=бол"
        val line3 = "L: ↑=сред  ←=указ  →=безым  ↓=бол"
        val line4 = lastDebug

        pText.textSize = 11f * d
        pTextSmall.textSize = 9.5f * d

        val maxW = max(
            pText.measureText(line1),
            max(
                pTextSmall.measureText(line2),
                max(pTextSmall.measureText(line3), pTextSmall.measureText(line4))
            )
        )
        val boxW = maxW + pad * 2f
        val boxH = 72f * d

        canvas.drawRoundRect(RectF(left, top, left + boxW, top + boxH), 8f * d, 8f * d, pHudBg)

        var y = top + 17f * d
        canvas.drawText(line1, left + pad, y, pText)
        y += 14f * d
        canvas.drawText(line2, left + pad, y, pTextSmall)
        y += 13f * d
        canvas.drawText(line3, left + pad, y, pTextSmall)
        y += 13f * d
        canvas.drawText(line4, left + pad, y, pTextSmall)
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

        if (Build.VERSION.SDK_INT >= 31) {
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), 10)
            }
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
}
