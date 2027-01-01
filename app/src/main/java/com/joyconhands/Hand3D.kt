package com.joyconhands

import kotlin.math.cos
import kotlin.math.sin

// ============================================================
// 3D-геометрия мультяшной перчатки (4 пальца: большой, указательный, средний, безымянный)
// ============================================================
data class Sphere3(val c: V3, val rx: Float, val ry: Float, val rz: Float)
data class Seg3(val a: V3, val b: V3, val rA: Float, val rB: Float)

const val FINGER_COUNT = 4
const val FINGER_THUMB = 0
const val FINGER_INDEX = 1
const val FINGER_MIDDLE = 2
const val FINGER_RING = 3

class HandGeo {
    val palmSpheres = ArrayList<Sphere3>()
    val fingerSegs = ArrayList<Seg3>()
    var cuffA = V3(0f, 0f, 0f)
    var cuffB = V3(0f, 0f, 0f)
    var cuffR = 0.30f
}

class Hand3D(val isLeft: Boolean) {

    /** Базовая позиция руки в мире. */
    var basePos = V3(if (isLeft) -0.78f else 0.78f, 0.22f, 0f)

    /** Смещение от акселерометра (наклон/перемещение в пространстве). */
    var offset = V3.ZERO

    /** Ориентация кисти (мировые оси). */
    var quat = Quat.ID

    /**
     * Установить ориентацию с ограничением углов запястья (pitch/yaw/roll),
     * чтобы манжета не выворачивалась срезом в камеру.
     */
    fun setOrientationClamped(
        q: Quat,
        maxPitch: Float = 0.85f,
        maxYaw: Float = 1.0f,
        maxRoll: Float = 0.85f
    ) {
        val e = q.toEulerYXZ()
        val pitch = e.x.coerceIn(-maxPitch, maxPitch)
        val yaw = e.y.coerceIn(-maxYaw, maxYaw)
        val roll = e.z.coerceIn(-maxRoll, maxRoll)
        quat = Quat.fromEuler(yaw, pitch, roll)
    }

    /** Сглаженные и целевые сгибы 4 пальцев: 0=большой, 1=указательный, 2=средний, 3=безымянный. */
    val curl = FloatArray(FINGER_COUNT)
    val target = FloatArray(FINGER_COUNT)

    /** Текущая мировая позиция кисти. */
    val worldPos: V3 get() = basePos + offset

    fun setTargets(t: BooleanArray) {
        for (i in 0 until minOf(t.size, FINGER_COUNT)) target[i] = if (t[i]) 1f else 0f
        for (i in t.size until FINGER_COUNT) target[i] = 0f
    }

    fun setTarget(finger: Int, pressed: Boolean) {
        if (finger in 0 until FINGER_COUNT) target[finger] = if (pressed) 1f else 0f
    }

    fun update(dt: Float) {
        // Экспоненциальное сглаживание, независимое от FPS.
        val k = (1f - kotlin.math.exp(-dt * 14f)).coerceIn(0.02f, 0.5f)
        for (i in 0 until FINGER_COUNT) {
            curl[i] += (target[i] - curl[i]) * k
        }
    }

    fun toWorld(local: V3): V3 = basePos + offset + quat.rotate(local)

    fun dirToWorld(localDir: V3): V3 = quat.rotate(localDir)

    /**
     * Строит геометрию руки в мировых координатах.
     * [gloveScale] увеличивает/уменьшает перчатку целиком.
     */
    fun buildGeo(gloveScale: Float = 1f): HandGeo {
        val geo = HandGeo()
        val ts = if (isLeft) 1f else -1f
        val sc = gloveScale

        // Ладонь (объёмная, чуть асимметричная под большой палец).
        geo.palmSpheres.add(Sphere3(toWorld(V3(0f, -0.12f, 0f) * sc), 0.46f * sc, 0.40f * sc, 0.30f * sc))
        geo.palmSpheres.add(Sphere3(toWorld(V3(0f, -0.34f, 0.01f) * sc), 0.37f * sc, 0.25f * sc, 0.27f * sc))
        geo.palmSpheres.add(Sphere3(toWorld(V3(ts * 0.27f, -0.18f, 0.07f) * sc), 0.24f * sc, 0.29f * sc, 0.25f * sc))

        // Манжета.
        geo.cuffA = toWorld(V3(0f, -0.40f, 0f) * sc)
        geo.cuffB = toWorld(V3(0f, -0.70f, 0f) * sc)
        geo.cuffR = 0.30f * sc

        // 4 пальца: 0=большой, 1=указательный, 2=средний, 3=безымянный.
        // Раскладка ровная и зеркально-симметричная для левой и правой руки.
        val baseX = floatArrayOf(ts * 0.42f, ts * 0.26f, ts * 0.08f, ts * -0.10f)
        val baseY = floatArrayOf(-0.14f, 0.17f, 0.20f, 0.18f)
        val baseZ = floatArrayOf(0.07f, 0f, 0f, 0f)
        val spread = floatArrayOf(ts * -0.95f, ts * -0.04f, ts * 0.0f, ts * 0.04f)
        val radius = floatArrayOf(0.122f, 0.112f, 0.116f, 0.108f)
        val lengths = arrayOf(
            floatArrayOf(0.25f, 0.21f, 0.17f),
            floatArrayOf(0.30f, 0.24f, 0.20f),
            floatArrayOf(0.33f, 0.26f, 0.21f),
            floatArrayOf(0.30f, 0.24f, 0.19f)
        )

        for (f in 0 until FINGER_COUNT) {
            var p = V3(baseX[f], baseY[f], baseZ[f])
            var totalX = if (f == FINGER_THUMB) 0.12f else 0f
            val c = curl[f]

            for (j in 0..2) {
                val ang = if (f == FINGER_THUMB) {
                    when (j) {
                        0 -> 0.18f + c * 0.75f
                        1 -> c * 1.05f
                        else -> c * 0.90f
                    }
                } else {
                    when (j) {
                        0 -> 0.05f + c * 1.15f
                        1 -> 0.05f + c * 1.35f
                        else -> 0.03f + c * 1.05f
                    }
                }
                totalX += ang

                val y = cos(totalX)
                val z = sin(totalX)
                val sp = spread[f]
                // Небольшой разворот в сторону ладони при сгибании.
                val dir = V3(
                    -y * sin(sp),
                    y * cos(sp) - c * 0.10f * sin(totalX),
                    z
                ).norm()
                val next = p + dir * (lengths[f][j] * sc)

                val rA = radius[f] * sc * (1f - j * 0.08f)
                val rB = radius[f] * sc * (1f - (j + 1) * 0.075f)
                geo.fingerSegs.add(Seg3(toWorld(p), toWorld(next), rA, rB))
                p = next
            }
        }

        return geo
    }

    /** Капсулы для физики: ладонь + фаланги. */
    fun collisionCapsules(gloveScale: Float = 1f, velocity: V3 = V3.ZERO): List<HandCapsule> {
        val geo = buildGeo(gloveScale)
        val out = ArrayList<HandCapsule>(geo.fingerSegs.size + 1)
        val palmCenter = toWorld(V3(0f, -0.16f, 0f) * gloveScale)
        val palmTop = toWorld(V3(0f, 0.12f, 0f) * gloveScale)
        out.add(HandCapsule(palmCenter, palmTop, 0.34f * gloveScale, velocity))
        for (s in geo.fingerSegs) {
            out.add(HandCapsule(s.a, s.b, (s.rA + s.rB) * 0.5f, velocity))
        }
        return out
    }
}
