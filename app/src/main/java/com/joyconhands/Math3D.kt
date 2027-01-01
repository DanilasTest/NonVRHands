package com.joyconhands

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

// ============================================================
// Базовая 3D-математика (чистый Kotlin, покрывается unit-тестами)
// ============================================================
data class V3(val x: Float, val y: Float, val z: Float) {
    operator fun plus(o: V3) = V3(x + o.x, y + o.y, z + o.z)
    operator fun minus(o: V3) = V3(x - o.x, y - o.y, z - o.z)
    operator fun times(s: Float) = V3(x * s, y * s, z * s)
    operator fun unaryMinus() = V3(-x, -y, -z)

    fun dot(o: V3) = x * o.x + y * o.y + z * o.z
    fun cross(o: V3) = V3(y * o.z - z * o.y, z * o.x - x * o.z, x * o.y - y * o.x)
    fun lenSq() = x * x + y * y + z * z
    fun len() = sqrt(lenSq())

    fun norm(): V3 {
        val l = len()
        return if (l > 1e-5f) V3(x / l, y / l, z / l) else V3(0f, 0f, 1f)
    }

    /** Безопасная нормализация: при нулевом векторе возвращает fallback. */
    fun normOr(fallback: V3): V3 {
        val l = len()
        return if (l > 1e-5f) V3(x / l, y / l, z / l) else fallback
    }

    fun clampLen(maxLen: Float): V3 {
        val l = len()
        return if (l > maxLen && l > 1e-5f) this * (maxLen / l) else this
    }

    companion object {
        val ZERO = V3(0f, 0f, 0f)
        val UP = V3(0f, 1f, 0f)
        val RIGHT = V3(1f, 0f, 0f)
        val FWD = V3(0f, 0f, -1f)

        fun lerp(a: V3, b: V3, t: Float) = a + (b - a) * t
    }
}

data class Quat(val x: Float, val y: Float, val z: Float, val w: Float) {
    fun norm(): Quat {
        val l = sqrt(x * x + y * y + z * z + w * w)
        return if (l > 1e-6f) Quat(x / l, y / l, z / l, w / l) else ID
    }

    fun conj() = Quat(-x, -y, -z, w)

    /** Произведение кватернионов: результат применяет сначала o, затем this. */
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

    fun rotateInv(v: V3) = conj().rotate(v)

    /** Интеграция угловой скорости (в радианах/сек) за dt. Угловая скорость в локальных осях. */
    fun integrateLocal(angularVelocity: V3, dt: Float): Quat {
        val w = angularVelocity.len()
        if (w < 1e-5f || dt <= 0f) return this
        val dq = fromAxisAngle(angularVelocity * (1f / w), w * dt)
        return mul(dq)
    }

    /** Интеграция угловой скорости в мировых осях. */
    fun integrateWorld(angularVelocity: V3, dt: Float): Quat {
        val w = angularVelocity.len()
        if (w < 1e-5f || dt <= 0f) return this
        val dq = fromAxisAngle(angularVelocity * (1f / w), w * dt)
        return dq.mul(this)
    }

    fun dot(o: Quat) = x * o.x + y * o.y + z * o.z + w * o.w

    /** Углы Эйлера порядка Y-X-Z: x=pitch, y=yaw, z=roll (радианы). */
    fun toEulerYXZ(): V3 {
        val m02 = 2f * (x * z + w * y)
        val m12 = 2f * (y * z - w * x)
        val m22 = 1f - 2f * (x * x + y * y)
        val m10 = 2f * (x * y + w * z)
        val m11 = 1f - 2f * (x * x + z * z)
        val pitch = kotlin.math.asin((-m12).coerceIn(-1f, 1f))
        val yaw = kotlin.math.atan2(m02, m22)
        val roll = kotlin.math.atan2(m10, m11)
        return V3(pitch, yaw, roll)
    }

    /** Угол поворота в радианах. */
    fun angle() = 2f * acos(abs(w).coerceIn(-1f, 1f))

    companion object {
        val ID = Quat(0f, 0f, 0f, 1f)

        fun fromAxisAngle(axis: V3, angle: Float): Quat {
            val a = axis.norm()
            val s = sin(angle / 2f)
            val c = cos(angle / 2f)
            return Quat(a.x * s, a.y * s, a.z * s, c).norm()
        }

        fun fromEuler(yaw: Float, pitch: Float, roll: Float): Quat {
            val qy = fromAxisAngle(V3.UP, yaw)
            val qx = fromAxisAngle(V3.RIGHT, pitch)
            val qz = fromAxisAngle(V3(0f, 0f, 1f), roll)
            return qy.mul(qx).mul(qz)
        }

        /** Кватернион из ортонормированного базиса (столбцы xAxis, yAxis, zAxis). */
        fun fromBasis(xAxis: V3, yAxis: V3, zAxis: V3): Quat {
            val x = xAxis.normOr(V3.RIGHT)
            val y = yAxis.normOr(V3.UP)
            val z = zAxis.normOr(V3.FWD)
            val m00 = x.x; val m01 = y.x; val m02 = z.x
            val m10 = x.y; val m11 = y.y; val m12 = z.y
            val m20 = x.z; val m21 = y.z; val m22 = z.z
            val tr = m00 + m11 + m22
            val q = if (tr > 0f) {
                val s = kotlin.math.sqrt(tr + 1f) * 2f
                Quat((m21 - m12) / s, (m02 - m20) / s, (m10 - m01) / s, 0.25f * s)
            } else if (m00 > m11 && m00 > m22) {
                val s = kotlin.math.sqrt(1f + m00 - m11 - m22) * 2f
                Quat(0.25f * s, (m01 + m10) / s, (m02 + m20) / s, (m21 - m12) / s)
            } else if (m11 > m22) {
                val s = kotlin.math.sqrt(1f + m11 - m00 - m22) * 2f
                Quat((m01 + m10) / s, 0.25f * s, (m12 + m21) / s, (m02 - m20) / s)
            } else {
                val s = kotlin.math.sqrt(1f + m22 - m00 - m11) * 2f
                Quat((m02 + m20) / s, (m12 + m21) / s, 0.25f * s, (m10 - m01) / s)
            }
            return q.norm()
        }

        fun nlerp(a: Quat, b: Quat, t: Float): Quat {
            var bx = b.x
            var by = b.y
            var bz = b.z
            var bw = b.w
            if (a.dot(b) < 0f) {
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

        fun slerp(a: Quat, b: Quat, t: Float): Quat {
            var bb = b
            var d = a.dot(b)
            if (d < 0f) {
                bb = Quat(-b.x, -b.y, -b.z, -b.w)
                d = -d
            }
            if (d > 0.9995f) return nlerp(a, bb, t)
            val theta = acos(d.coerceIn(-1f, 1f))
            val st = sin(theta)
            val wa = sin((1f - t) * theta) / st
            val wb = sin(t * theta) / st
            return Quat(
                a.x * wa + bb.x * wb,
                a.y * wa + bb.y * wb,
                a.z * wa + bb.z * wb,
                a.w * wa + bb.w * wb
            ).norm()
        }
    }
}

/** Плоскость в 3D: dot(normal, p) + d = 0. */
data class Plane3(val normal: V3, val d: Float) {
    fun distance(p: V3) = normal.dot(p) + d
}

/** Проекция точки на экран. */
data class Proj(val x: Float, val y: Float, val z: Float, val s: Float)

/** Перспективная камера с орбитой вокруг цели. */
class Camera {
    var pos = V3(0f, 0.4f, 4.5f)
    var right = V3(1f, 0f, 0f)
    var up = V3(0f, 1f, 0f)
    var fwd = V3(0f, 0f, -1f)
    var focal = 1000f
    var cx = 500f
    var cy = 300f
    var width = 1000f
    var height = 600f

    fun lookAt(target: V3, distance: Float, yaw: Float, pitch: Float) {
        val cp = cos(pitch)
        val dir = V3(sin(yaw) * cp, sin(pitch), cos(yaw) * cp)
        pos = target + dir * distance
        fwd = (target - pos).normOr(V3.FWD)
        right = fwd.cross(V3.UP).normOr(V3.RIGHT)
        up = right.cross(fwd).norm()
    }

    fun setViewport(w: Float, h: Float, fovDeg: Float) {
        width = w
        height = h
        val fov = Math.toRadians(fovDeg.toDouble()).toFloat()
        val halfTan = kotlin.math.tan(fov / 2f)
        focal = (h / 2f) / halfTan
        cx = w / 2f
        cy = h / 2f
    }

    fun depth(p: V3): Float {
        val d = p - pos
        return d.dot(fwd)
    }

    fun project(p: V3): Proj? {
        val dx = p.x - pos.x
        val dy = p.y - pos.y
        val dz = p.z - pos.z
        val z = dx * fwd.x + dy * fwd.y + dz * fwd.z
        if (z <= 0.12f) return null
        val x = dx * right.x + dy * right.y + dz * right.z
        val y = dx * up.x + dy * up.y + dz * up.z
        val s = focal / z
        return Proj(cx + x * s, cy - y * s, z, s)
    }
}
