package com.joyconhands

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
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
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

// ============================================================
// Векторная и кватернионная математика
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
        return if (l > 0.00001f) V3(x / l, y / l, z / l) else V3(0f, 0f, 1f)
    }
}

data class Quat(val x: Float, val y: Float, val z: Float, val w: Float) {
    fun norm(): Quat {
        val l = sqrt(x * x + y * y + z * z + w * w)
        return if (l > 1e-6f) Quat(x / l, y / l, z / l, w / l) else ID
    }

    fun conj() = Quat(-x, -y, -z, w)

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
// Геометрия руки (как на скринах 1-3)
// ============================================================
data class Sphere3(val c: V3, val rx: Float, val ry: Float, val rz: Float)
data class Seg3(val a: V3, val b: V3, val rA: Float, val rB: Float)

class HandGeo {
    val palmSpheres = ArrayList<Sphere3>()
    val fingerSegs = ArrayList<Seg3>()
    var cuffA = V3(0f, 0f, 0f)
    var cuffB = V3(0f, 0f, 0f)
    var cuffR = 0.275f
}

class Hand3D(val isLeft: Boolean) {
    val pos = V3(if (isLeft) -0.92f else 0.92f, 0.02f, 0f)
    val curl = FloatArray(5)
    val target = FloatArray(5)

    fun setTargets(t: BooleanArray) {
        for (i in 0..4) target[i] = if (t[i]) 1f else 0f
    }

    fun update(dt: Float) {
        val k = (dt * 16f).coerceIn(0.05f, 0.45f)
        for (i in 0..4) curl[i] += (target[i] - curl[i]) * k
    }

    fun buildGeo(): HandGeo {
        val geo = HandGeo()
        val ts = if (isLeft) 1f else -1f

        // Ладонь: три пересекающихся сферы
        geo.palmSpheres.add(Sphere3(pos + V3(0f, -0.12f, 0f), 0.428f, 0.378f, 0.42f))
        geo.palmSpheres.add(Sphere3(pos + V3(0f, -0.35f, 0.01f), 0.347f, 0.223f, 0.31f))
        geo.palmSpheres.add(Sphere3(pos + V3(ts * 0.27f, -0.18f, 0.08f), 0.215f, 0.265f, 0.25f))

        // Манжета
        geo.cuffA = pos + V3(0f, -0.42f, 0f)
        geo.cuffB = pos + V3(0f, -0.70f, 0f)
        geo.cuffR = 0.275f

        // Пальцы: 0=большой, 1=указательный, 2=средний, 3=безымянный, 4=мизинец
        val baseX = floatArrayOf(ts * 0.39f, ts * 0.26f, ts * 0.09f, ts * -0.09f, ts * -0.26f)
        val baseY = floatArrayOf(-0.16f, 0.20f, 0.23f, 0.21f, 0.17f)
        val baseZ = floatArrayOf(0.06f, 0f, 0f, 0f, 0f)
        val spread = floatArrayOf(ts * -0.85f, ts * -0.05f, ts * -0.01f, ts * 0.04f, ts * 0.09f)
        val radius = floatArrayOf(0.098f, 0.092f, 0.097f, 0.091f, 0.083f)
        val lengths = arrayOf(
            floatArrayOf(0.25f, 0.21f, 0.17f),
            floatArrayOf(0.31f, 0.25f, 0.20f),
            floatArrayOf(0.34f, 0.27f, 0.21f),
            floatArrayOf(0.30f, 0.24f, 0.19f),
            floatArrayOf(0.24f, 0.19f, 0.16f)
        )

        for (f in 0..4) {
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
                geo.fingerSegs.add(Seg3(pos + p, pos + next, rA, rB))
                p = next
            }
        }

        return geo
    }
}

// ============================================================
// Вспомогательные 2D структуры
// ============================================================
data class P2(val x: Float, val y: Float)
data class Proj(val x: Float, val y: Float, val z: Float, val s: Float)
class DrawItem(val depth: Float, val draw: (android.graphics.Canvas) -> Unit)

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
// 3D View с рендером на Canvas + чтение Joy-Con + гироскоп телефона
// ============================================================
class HandView(context: Context) : View(context), SensorEventListener {

    private val density = resources.displayMetrics.density

    private val leftHand = Hand3D(true)
    private val rightHand = Hand3D(false)

    // Состояния кнопок (индексы пальцев: 0=большой,1=указ,2=сред,3=безым,4=миз)
    private val leftHeld = BooleanArray(5)
    private val rightHeld = BooleanArray(5)
    // Крестовина через оси (hat switch): up, down, left, right
    private val leftHat = BooleanArray(4)

    private var swapXY = false
    private var leftConnected = false
    private var rightConnected = false
    private var lastDebug = "нажми кнопку Joy-Con"

    private val deviceSides = HashMap<Int, Int>() // -1 = L, +1 = R

    // Гироскоп телефона
    private var sensorManager: SensorManager? = null
    private var rotationSensor: Sensor? = null
    private var rawQuat = Quat.ID
    private var zeroQuat = Quat.ID
    private var needZero = true
    private var hasGyro = false
    private var camQuat = Quat.ID

    // Ручной поворот пальцем
    private var touchYaw = 0f
    private var touchPitch = 0f
    private var dragging = false
    private var lastTouchX = 0f
    private var lastTouchY = 0f

    // Кнопки интерфейса
    private val resetRect = RectF()
    private val swapRect = RectF()

    // Камера
    private var camPos = V3(0f, 0.02f, 4.5f)
    private var camRight = V3(1f, 0f, 0f)
    private var camUp = V3(0f, 1f, 0f)
    private var camFwd = V3(0f, 0f, -1f)
    private var focal = 1000f
    private var cx = 500f
    private var cy = 300f

    // Цикл
    private var running = false
    private var lastFrameNanos = 0L
    private var frameCounter = 0

    // Цвета
    private val COL_BG = Color.rgb(37, 43, 52)
    private val COL_OUTLINE = Color.rgb(8, 33, 74)
    private val COL_FILL_TOP = Color.rgb(226, 247, 255)
    private val COL_FILL_BOTTOM = Color.rgb(158, 211, 255)
    private val COL_HOLE = Color.rgb(18, 58, 107)

    // Кисти
    private val pFill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pOutline = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pGlow = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pHighlight = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pOvalFill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pOvalOutline = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pHole = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pGrid = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pText = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pTextSmall = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pHudBg = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pBtnFill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pBtnStroke = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pBtnText = Paint(Paint.ANTI_ALIAS_FLAG)

    init {
        isFocusable = true
        isFocusableInTouchMode = true

        pFill.style = Paint.Style.STROKE
        pFill.strokeCap = Paint.Cap.ROUND

        pOutline.style = Paint.Style.STROKE
        pOutline.strokeCap = Paint.Cap.ROUND
        pOutline.color = COL_OUTLINE

        pGlow.style = Paint.Style.STROKE
        pGlow.strokeCap = Paint.Cap.ROUND
        pGlow.color = Color.argb(48, 77, 166, 255)

        pHighlight.style = Paint.Style.STROKE
        pHighlight.strokeCap = Paint.Cap.ROUND
        pHighlight.color = Color.argb(145, 255, 255, 255)

        pOvalFill.style = Paint.Style.FILL
        pOvalFill.color = COL_FILL_TOP

        pOvalOutline.style = Paint.Style.STROKE
        pOvalOutline.color = COL_OUTLINE

        pHole.style = Paint.Style.FILL
        pHole.color = COL_HOLE

        pText.color = Color.rgb(216, 240, 255)
        pText.textSize = 11f * density

        pTextSmall.color = Color.rgb(142, 183, 219)
        pTextSmall.textSize = 9.5f * density

        pHudBg.color = Color.argb(205, 8, 14, 24)

        pBtnFill.color = Color.argb(220, 25, 55, 95)
        pBtnStroke.style = Paint.Style.STROKE
        pBtnStroke.color = Color.argb(220, 110, 190, 255)
        pBtnStroke.strokeWidth = 1.5f * density

        pBtnText.color = Color.rgb(216, 240, 255)
        pBtnText.textAlign = Paint.Align.CENTER
        pBtnText.textSize = 9.5f * density
    }

    // ------------------------------------------------------------
    // Запуск / остановка
    // ------------------------------------------------------------
    fun start() {
        if (running) return
        running = true

        if (sensorManager == null) {
            sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        }
        if (rotationSensor == null) {
            rotationSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
                ?: sensorManager?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        }
        rotationSensor?.let {
            sensorManager?.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }

        lastFrameNanos = 0L
        Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    fun stop() {
        if (!running) return
        running = false
        sensorManager?.unregisterListener(this)
        Choreographer.getInstance().removeFrameCallback(frameCallback)
    }

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running) return

            val dt = if (lastFrameNanos == 0L) {
                0.016f
            } else {
                ((frameTimeNanos - lastFrameNanos) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
            }
            lastFrameNanos = frameTimeNanos

            updateState(dt)
            invalidate()
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    // ------------------------------------------------------------
    // Сенсор
    // ------------------------------------------------------------
    override fun onSensorChanged(event: SensorEvent) {
        val v = event.values
        if (v.size >= 3) {
            val x = v[0]
            val y = v[1]
            val z = v[2]
            val w = if (v.size >= 4) v[3] else sqrt(max(0f, 1f - x * x - y * y - z * z))
            val l = sqrt(x * x + y * y + z * z + w * w)
            if (l > 1e-4f) {
                rawQuat = Quat(x / l, y / l, z / l, w / l)
                hasGyro = true
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
    }

    // ------------------------------------------------------------
    // Обновление состояния
    // ------------------------------------------------------------
    private fun updateState(dt: Float) {
        frameCounter++
        if (frameCounter % 45 == 0) refreshDevices()

        val targetsL = BooleanArray(5)
        targetsL[0] = leftHeld[0]
        targetsL[1] = leftHeld[1] || leftHat[2]
        targetsL[2] = leftHeld[2] || leftHat[0]
        targetsL[3] = leftHeld[3] || leftHat[3]
        targetsL[4] = leftHeld[4] || leftHat[1]
        leftHand.setTargets(targetsL)
        rightHand.setTargets(rightHeld)

        leftHand.update(dt)
        rightHand.update(dt)

        if (hasGyro) {
            if (needZero) {
                zeroQuat = rawQuat.conj()
                needZero = false
            }
            val rel = zeroQuat.mul(rawQuat)
            val touchQ = Quat.fromAxisAngle(V3(0f, 1f, 0f), touchYaw)
                .mul(Quat.fromAxisAngle(V3(1f, 0f, 0f), touchPitch))
            val targetQ = touchQ.mul(rel)
            camQuat = Quat.nlerp(camQuat, targetQ, 0.16f)
        }
    }

    private fun refreshDevices() {
        var foundL = false
        var foundR = false
        try {
            for (id in InputDevice.getDeviceIds()) {
                val dev = InputDevice.getDevice(id) ?: continue
                val n = (dev.name ?: "").lowercase()
                val isGame = ((dev.sources and InputDevice.SOURCE_GAMEPAD) != 0) ||
                    ((dev.sources and InputDevice.SOURCE_JOYSTICK) != 0) ||
                    n.contains("joy") || n.contains("nintendo")
                if (!isGame) continue
                val side = detectSide(id, dev)
                if (side < 0) foundL = true else foundR = true
            }
        } catch (_: Throwable) {
        }
        leftConnected = foundL
        rightConnected = foundR
    }

    private fun detectSide(deviceId: Int, device: InputDevice?): Int {
        deviceSides[deviceId]?.let { return it }
        val name = (device?.name ?: "").lowercase()
        val side = when {
            name.contains("left") || name.contains("(l)") || name.contains("joy-con l") -> -1
            name.contains("right") || name.contains("(r)") || name.contains("joy-con r") -> 1
            else -> if (!deviceSides.containsValue(-1)) -1 else 1
        }
        deviceSides[deviceId] = side
        return side
    }

    // ------------------------------------------------------------
    // Ввод с Joy-Con: кнопки и крестовина
    // ------------------------------------------------------------
    fun handleKeyEvent(event: KeyEvent): Boolean {
        val action = event.action
        if (action != KeyEvent.ACTION_DOWN && action != KeyEvent.ACTION_UP) return false

        val dev = event.device
        val name = (dev?.name ?: "").lowercase()
        val sources = dev?.sources ?: 0
        val isGame = ((sources and InputDevice.SOURCE_GAMEPAD) != 0) ||
            ((sources and InputDevice.SOURCE_JOYSTICK) != 0) ||
            name.contains("joy") || name.contains("nintendo") || name.contains("gamepad")
        if (!isGame) return false

        val side = detectSide(event.deviceId, dev)
        val kc = event.keyCode
        val sc = event.scanCode
        val pressed = action == KeyEvent.ACTION_DOWN
        lastDebug = "kc=$kc sc=$sc ${if (side < 0) "L" else "R"}"

        val finger = if (side < 0) mapLeft(kc, sc) else mapRight(kc, sc)
        if (finger >= 0) {
            val arr = if (side < 0) leftHeld else rightHeld
            if (side > 0 && swapXY && (finger == 1 || finger == 2)) {
                arr[3 - finger] = pressed
            } else {
                arr[finger] = pressed
            }
            return true
        }

        if (kc == KeyEvent.KEYCODE_DPAD_UP || kc == KeyEvent.KEYCODE_DPAD_DOWN ||
            kc == KeyEvent.KEYCODE_DPAD_LEFT || kc == KeyEvent.KEYCODE_DPAD_RIGHT
        ) {
            return true
        }
        return false
    }

    fun handleMotionEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_MOVE) {
            val dev = event.device ?: return false
            val n = (dev.name ?: "").lowercase()
            val sources = dev.sources
            val isGame = ((sources and InputDevice.SOURCE_GAMEPAD) != 0) ||
                ((sources and InputDevice.SOURCE_JOYSTICK) != 0) ||
                n.contains("joy") || n.contains("nintendo")
            if (!isGame) return false

            val side = detectSide(event.deviceId, dev)
            if (side < 0) {
                val hx = event.getAxisValue(MotionEvent.AXIS_HAT_X)
                val hy = event.getAxisValue(MotionEvent.AXIS_HAT_Y)
                val hasHat = dev.getMotionRange(MotionEvent.AXIS_HAT_X) != null ||
                    dev.getMotionRange(MotionEvent.AXIS_HAT_Y) != null
                if (hasHat || kotlin.math.abs(hx) > 0.01f || kotlin.math.abs(hy) > 0.01f) {
                    leftHat[0] = hy < -0.5f
                    leftHat[1] = hy > 0.5f
                    leftHat[2] = hx < -0.5f
                    leftHat[3] = hx > 0.5f
                    return true
                }
            }
        }
        return false
    }

    // Правая рука: ZR=большой(0), X=средний(2), Y=указательный(1), A=безымянный(3), B=мизинец(4)
    private fun mapRight(kc: Int, sc: Int): Int {
        if (kc == KeyEvent.KEYCODE_BUTTON_R1 || kc == KeyEvent.KEYCODE_BUTTON_R2 ||
            kc == KeyEvent.KEYCODE_BUTTON_7 || kc == KeyEvent.KEYCODE_BUTTON_8 ||
            sc == 311 || sc == 313 || sc == 0x137 || sc == 0x139
        ) return 0

        if (kc == KeyEvent.KEYCODE_BUTTON_A || kc == KeyEvent.KEYCODE_BUTTON_1 || sc == 304) return 4
        if (kc == KeyEvent.KEYCODE_BUTTON_B || kc == KeyEvent.KEYCODE_BUTTON_2 || sc == 305) return 3
        if (kc == KeyEvent.KEYCODE_BUTTON_X || kc == KeyEvent.KEYCODE_BUTTON_3 || sc == 308) return 1
        if (kc == KeyEvent.KEYCODE_BUTTON_Y || kc == KeyEvent.KEYCODE_BUTTON_4 || sc == 307) return 2
        return -1
    }

    // Левая рука: ZL=большой(0), ↑=средний(2), ←=указательный(1), →=безымянный(3), ↓=мизинец(4)
    private fun mapLeft(kc: Int, sc: Int): Int {
        if (kc == KeyEvent.KEYCODE_BUTTON_L1 || kc == KeyEvent.KEYCODE_BUTTON_L2 ||
            kc == KeyEvent.KEYCODE_BUTTON_5 || kc == KeyEvent.KEYCODE_BUTTON_6 ||
            sc == 310 || sc == 312 || sc == 0x136 || sc == 0x138
        ) return 0

        if (kc == KeyEvent.KEYCODE_DPAD_UP || kc == KeyEvent.KEYCODE_BUTTON_3 ||
            sc == 544 || sc == 103 || sc == 0x220 || sc == 0x52
        ) return 2

        if (kc == KeyEvent.KEYCODE_DPAD_DOWN || kc == KeyEvent.KEYCODE_BUTTON_1 ||
            sc == 545 || sc == 108 || sc == 0x221 || sc == 0x51
        ) return 4

        if (kc == KeyEvent.KEYCODE_DPAD_LEFT || kc == KeyEvent.KEYCODE_BUTTON_4 ||
            sc == 546 || sc == 105 || sc == 0x222 || sc == 0x50
        ) return 1

        if (kc == KeyEvent.KEYCODE_DPAD_RIGHT || kc == KeyEvent.KEYCODE_BUTTON_2 ||
            sc == 547 || sc == 106 || sc == 0x223 || sc == 0x4f
        ) return 3

        return -1
    }

    // ------------------------------------------------------------
    // Сенсор экрана: кнопки + вращение пальцем
    // ------------------------------------------------------------
    private fun updateButtons(w: Float) {
        val d = density
        val btnH = 34f * d
        val margin = 12f * d
        val gap = 8f * d
        val btnW2 = 96f * d
        val btnW1 = 118f * d

        resetRect.set(
            w - margin - btnW1 - gap - btnW2,
            margin,
            w - margin - gap - btnW2,
            margin + btnH
        )
        swapRect.set(
            w - margin - btnW2,
            margin,
            w - margin,
            margin + btnH
        )
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val w = width.toFloat()
        updateButtons(w)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (resetRect.contains(event.x, event.y)) {
                    resetGyro()
                    return true
                }
                if (swapRect.contains(event.x, event.y)) {
                    swapXY = !swapXY
                    return true
                }
                dragging = true
                lastTouchX = event.x
                lastTouchY = event.y
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (dragging) {
                    val dx = event.x - lastTouchX
                    val dy = event.y - lastTouchY
                    lastTouchX = event.x
                    lastTouchY = event.y
                    touchYaw += dx * 0.006f
                    touchPitch = (touchPitch + dy * 0.006f).coerceIn(-1.2f, 1.2f)
                    return true
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragging = false
                return true
            }
        }
        return true
    }

    private fun resetGyro() {
        touchYaw = 0f
        touchPitch = 0f
        camQuat = Quat.ID
        needZero = true
        leftHeld.fill(false)
        rightHeld.fill(false)
        leftHat.fill(false)
    }

    // ------------------------------------------------------------
    // Проекция 3D -> 2D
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

    // ------------------------------------------------------------
    // Рендер
    // ------------------------------------------------------------
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val w = width.toFloat()
        val h = height.toFloat()
        if (w < 10f || h < 10f) return

        canvas.drawColor(COL_BG)

        val aspect = w / h
        val fov = Math.toRadians(52.0).toFloat()
        val halfTan = tan(fov / 2f)

        val needW = 2.65f
        val needH = 2.15f
        val dist = max(needH / (2f * halfTan), needW / (2f * halfTan * aspect)) * 1.18f

        val center = V3(0f, 0.02f, 0f)
        val back = camQuat.rotate(V3(0f, 0f, 1f))
        camRight = camQuat.rotate(V3(1f, 0f, 0f))
        camUp = camQuat.rotate(V3(0f, 1f, 0f))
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

        val outlinePx = 3.1f * density
        for (item in items) {
            item.draw(canvas)
        }

        updateButtons(w)
        drawHud(canvas, w, h)
        drawButtons(canvas)
    }

    private fun drawGrid(canvas: Canvas) {
        pGrid.style = Paint.Style.STROKE
        pGrid.color = Color.argb(85, 95, 140, 185)
        pGrid.strokeWidth = 1.2f * density

        // Задняя стена
        val zWall = -2.2f
        for (i in -6..6) {
            val x = i * 0.8f
            drawLine3D(canvas, V3(x, -2.0f, zWall), V3(x, 4.0f, zWall))
        }
        for (j in -3..6) {
            val y = j * 0.8f
            drawLine3D(canvas, V3(-5.0f, y, zWall), V3(5.0f, y, zWall))
        }

        // Пол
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
        val outlinePx = 3.1f * density

        // Манжета
        val cuffA = project(geo.cuffA)
        val cuffB = project(geo.cuffB)
        if (cuffA != null && cuffB != null) {
            val rPx = ((geo.cuffR * cuffA.s) + (geo.cuffR * cuffB.s)) * 0.5f
            val depth = (cuffA.z + cuffB.z) * 0.5f + 0.08f

            items.add(DrawItem(depth) { c ->
                drawCapsule(c, cuffA.x, cuffA.y, cuffB.x, cuffB.y, rPx, outlinePx)

                // Ободок манжеты
                val rimX = cuffB.x
                val rimY = cuffB.y - rPx * 0.14f
                val rimRx = rPx * 0.86f
                val rimRy = rPx * 0.30f
                val rimRect = RectF(rimX - rimRx, rimY - rimRy, rimX + rimRx, rimY + rimRy)
                pOvalFill.color = COL_FILL_TOP
                c.drawOval(rimRect, pOvalFill)
                pOvalOutline.strokeWidth = outlinePx * 1.1f
                c.drawOval(rimRect, pOvalOutline)

                // Тёмное отверстие (как на 3 скрине)
                val holeRx = rPx * 0.52f
                val holeRy = rPx * 0.19f
                val holeRect = RectF(rimX - holeRx, rimY - holeRy, rimX + holeRx, rimY + holeRy)
                c.drawOval(holeRect, pHole)
            })
        }

        // Ладонь (выпуклая оболочка из спроецированных сфер)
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
            val depth = avgZ + 0.03f
            items.add(DrawItem(depth) { c ->
                drawHull(c, hull, outlinePx)
            })
        }

        // Пальцы
        for (seg in geo.fingerSegs) {
            val pa = project(seg.a) ?: continue
            val pb = project(seg.b) ?: continue
            val rPx = ((seg.rA * pa.s) + (seg.rB * pb.s)) * 0.5f
            val depth = (pa.z + pb.z) * 0.5f - 0.01f

            items.add(DrawItem(depth) { c ->
                drawCapsule(c, pa.x, pa.y, pb.x, pb.y, rPx, outlinePx)
            })
        }
    }

    private fun drawCapsule(
        canvas: Canvas,
        x1: Float, y1: Float,
        x2: Float, y2: Float,
        r: Float,
        outlinePx: Float
    ) {
        val w = max(r * 2f, 2f)

        pGlow.strokeWidth = w + outlinePx * 2.4f
        canvas.drawLine(x1, y1, x2, y2, pGlow)

        pOutline.strokeWidth = w + outlinePx * 2f
        canvas.drawLine(x1, y1, x2, y2, pOutline)

        pFill.strokeWidth = w
        pFill.shader = LinearGradient(
            x1 - r * 0.5f, y1 - r * 0.5f,
            x2 + r * 0.5f, y2 + r * 0.5f,
            COL_FILL_TOP, COL_FILL_BOTTOM,
            Shader.TileMode.CLAMP
        )
        canvas.drawLine(x1, y1, x2, y2, pFill)
        pFill.shader = null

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

        pGlow.strokeWidth = outlinePx * 2.6f
        canvas.drawPath(path, pGlow)

        pOvalFill.color = COL_FILL_TOP
        canvas.drawPath(path, pOvalFill)

        pOvalOutline.strokeWidth = outlinePx * 1.25f
        canvas.drawPath(path, pOvalOutline)
    }

    private fun drawHud(canvas: Canvas, w: Float, h: Float) {
        val d = density
        val pad = 7f * d
        val left = 10f * d
        val top = 10f * d

        val line1 = "L: ${if (leftConnected) "OK" else "нет"}   R: ${if (rightConnected) "OK" else "нет"}   Гиро: ${if (hasGyro) "OK" else "нет"}"
        val line2 = "R: ZR=бол  X=сред  Y=указ  A=безым  B=миз"
        val line3 = "L: ZL=бол  ↑=сред  ←=указ  →=безым  ↓=миз"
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

        canvas.drawRoundRect(
            RectF(left, top, left + boxW, top + boxH),
            8f * d, 8f * d, pHudBg
        )

        var y = top + 17f * d
        canvas.drawText(line1, left + pad, y, pText)
        y += 14f * d
        canvas.drawText(line2, left + pad, y, pTextSmall)
        y += 13f * d
        canvas.drawText(line3, left + pad, y, pTextSmall)
        y += 13f * d
        canvas.drawText(line4, left + pad, y, pTextSmall)
    }

    private fun drawButtons(canvas: Canvas) {
        val d = density
        val rx = 8f * d

        canvas.drawRoundRect(resetRect, rx, rx, pBtnFill)
        canvas.drawRoundRect(resetRect, rx, rx, pBtnStroke)

        canvas.drawRoundRect(swapRect, rx, rx, pBtnFill)
        canvas.drawRoundRect(swapRect, rx, rx, pBtnStroke)

        pBtnText.textSize = 9.5f * d
        val ty1 = resetRect.centerY() + pBtnText.textSize * 0.35f
        val ty2 = swapRect.centerY() + pBtnText.textSize * 0.35f

        canvas.drawText("СБРОС ГИРО", resetRect.centerX(), ty1, pBtnText)
        canvas.drawText(
            if (swapXY) "X/Y: СВАП" else "X/Y: НОРМ",
            swapRect.centerX(), ty2, pBtnText
        )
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
