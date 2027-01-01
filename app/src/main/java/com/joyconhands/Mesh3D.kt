package com.joyconhands

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

// ============================================================
// Простые 3D-меши: мультяшные перчатки, платформа, тела физики
// ============================================================
class Face3(val verts: Array<V3>, val color: Int) {
    val center: V3 get() {
        var x = 0f; var y = 0f; var z = 0f
        for (v in verts) { x += v.x; y += v.y; z += v.z }
        val inv = 1f / verts.size
        return V3(x * inv, y * inv, z * inv)
    }

    fun normal(): V3 {
        val a = verts[0]
        val b = verts[1]
        val c = verts[2]
        return (b - a).cross(c - a).normOr(V3.UP)
    }
}

class Mesh3D {
    val faces = ArrayList<Face3>(256)

    fun clear() = faces.clear()

    fun addTri(a: V3, b: V3, c: V3, color: Int) {
        faces.add(Face3(arrayOf(a, b, c), color))
    }

    fun addQuad(a: V3, b: V3, c: V3, d: V3, color: Int) {
        faces.add(Face3(arrayOf(a, b, c, d), color))
    }
}

object MeshFactory {
    // Цвета сцены.
    val COL_GLOVE = 0xFFF7F9FC.toInt()
    val COL_GLOVE_SHADE = 0xFFDCE4F2.toInt()
    val COL_GLOVE_PAD = 0xFFE8EEF9.toInt()
    val COL_CUFF_LEFT = 0xFF1E88E5.toInt()
    val COL_CUFF_RIGHT = 0xFFE53935.toInt()
    val COL_CUFF_INNER = 0xFF1B2433.toInt()
    val COL_PLATFORM_TOP = 0xFF35507A.toInt()
    val COL_PLATFORM_SIDE = 0xFF22314B.toInt()
    val COL_BALL = 0xFFFF6B6B.toInt()
    val COL_CUBE = 0xFF4ECDC4.toInt()
    val COL_TRI = 0xFFFFD166.toInt()

    private const val PI_F = PI.toFloat()

    private fun spherePoint(theta: Float, phi: Float, rx: Float, ry: Float, rz: Float): V3 {
        val cp = cos(phi)
        return V3(cos(theta) * cp * rx, sin(phi) * ry, sin(theta) * cp * rz)
    }

    /** Эллипсоид с трансформацией local -> world через q и origin. */
    fun addEllipsoid(
        out: Mesh3D,
        origin: V3,
        q: Quat,
        center: V3,
        rx: Float,
        ry: Float,
        rz: Float,
        color: Int,
        lon: Int = 8,
        lat: Int = 4
    ) {
        fun world(theta: Float, phi: Float): V3 =
            origin + q.rotate(center + spherePoint(theta, phi, rx, ry, rz))

        for (iy in 0 until lat) {
            val phi0 = -PI_F / 2f + iy * PI_F / lat
            val phi1 = -PI_F / 2f + (iy + 1) * PI_F / lat
            val southPole = iy == 0
            val northPole = iy == lat - 1
            for (ix in 0 until lon) {
                val t0 = ix * 2f * PI_F / lon
                val t1 = (ix + 1) * 2f * PI_F / lon
                when {
                    southPole && northPole -> {}
                    southPole -> {
                        val p = world(t0, phi0)
                        val a = world(t0, phi1)
                        val b = world(t1, phi1)
                        out.addTri(p, b, a, color)
                    }
                    northPole -> {
                        val a = world(t0, phi0)
                        val b = world(t1, phi0)
                        val p = world(t0, phi1)
                        out.addTri(a, b, p, color)
                    }
                    else -> {
                        val a = world(t0, phi0)
                        val b = world(t1, phi0)
                        val c = world(t1, phi1)
                        val d = world(t0, phi1)
                        out.addQuad(a, b, c, d, color)
                    }
                }
            }
        }
    }

    private fun addTubeSegment(
        out: Mesh3D,
        a: V3,
        b: V3,
        rA: Float,
        rB: Float,
        color: Int,
        sides: Int,
        capTip: Boolean
    ) {
        val axis = b - a
        val len = axis.len()
        if (len < 1e-5f) return
        val dir = axis * (1f / len)
        val ref = if (abs(dir.z) < 0.9f) V3(0f, 0f, 1f) else V3(1f, 0f, 0f)
        val u = dir.cross(ref).normOr(V3.RIGHT)
        val v = dir.cross(u).norm()
        val ringA = Array(sides) { i ->
            val ang = i * 2f * PI_F / sides
            a + (u * cos(ang) + v * sin(ang)) * rA
        }
        val ringB = Array(sides) { i ->
            val ang = i * 2f * PI_F / sides
            b + (u * cos(ang) + v * sin(ang)) * rB
        }
        for (i in 0 until sides) {
            val j = (i + 1) % sides
            out.addQuad(ringA[i], ringA[j], ringB[j], ringB[i], color)
        }
        if (capTip) {
            val tip = b + dir * (rB * 0.85f)
            for (i in 0 until sides) {
                val j = (i + 1) % sides
                out.addTri(ringB[i], ringB[j], tip, color)
            }
        } else {
            // Небольшая крышка стыка, чтобы не было просветов между фалангами.
            val capCenter = b + dir * (rB * 0.15f)
            for (i in 0 until sides) {
                val j = (i + 1) % sides
                out.addTri(ringB[i], ringB[j], capCenter, color)
            }
        }
    }

    /** Полноценная мультяшная перчатка: ладонь, 4 пальца, манжета, накладки на тыльной стороне. */
    fun buildGlove(hand: Hand3D, out: Mesh3D) {
        val ts = if (hand.isLeft) 1f else -1f
        val q = hand.quat
        val origin = hand.worldPos
        val cuffColor = if (hand.isLeft) COL_CUFF_LEFT else COL_CUFF_RIGHT

        fun w(local: V3) = hand.toWorld(local)

        // Ладонь — крупный объёмный эллипсоид + основание под большой палец.
        addEllipsoid(
            out, origin, q, V3(0f, -0.12f, 0f),
            0.44f, 0.40f, 0.30f, COL_GLOVE, lon = 8, lat = 4
        )
        addEllipsoid(
            out, origin, q, V3(ts * 0.24f, -0.18f, 0.05f),
            0.24f, 0.28f, 0.24f, COL_GLOVE_SHADE, lon = 6, lat = 3
        )

        // Накладки на тыльной стороне кисти (фирменный вид мультяшной перчатки).
        val padXs = floatArrayOf(ts * 0.26f, ts * 0.08f, ts * -0.10f)
        for (px in padXs) {
            addEllipsoid(
                out, origin, q, V3(px, 0.10f, -0.26f),
                0.065f, 0.16f, 0.055f, COL_GLOVE_PAD, lon = 5, lat = 2
            )
        }

        // Манжета: раструб с цветным ободком и тёмным отверстием.
        val cuffTopY = -0.40f
        val cuffBottomY = -0.72f
        val topR = 0.295f
        val bottomR = 0.345f
        val sides = 12
        val ringTop = Array(sides) { i ->
            val a = i * 2f * PI_F / sides
            w(V3(cos(a) * topR, cuffTopY, sin(a) * topR))
        }
        val ringBottom = Array(sides) { i ->
            val a = i * 2f * PI_F / sides
            w(V3(cos(a) * bottomR, cuffBottomY, sin(a) * bottomR))
        }
        for (i in 0 until sides) {
            val j = (i + 1) % sides
            val c = if (i % 2 == 0) cuffColor else blend(cuffColor, 0xFF000000.toInt(), 0.12f)
            out.addQuad(ringTop[i], ringTop[j], ringBottom[j], ringBottom[i], c)
        }
        // Заглушка торца манжеты: полностью закрывает срез, чтобы он не выглядел
        // полой трубой при наклоне кисти в сторону камеры.
        val capBottom = w(V3(0f, cuffBottomY - 0.004f, 0f))
        val capColor = blend(cuffColor, 0xFF000000.toInt(), 0.18f)
        for (i in 0 until sides) {
            val j = (i + 1) % sides
            out.addTri(ringBottom[i], ringBottom[j], capBottom, capColor)
        }
        // Верхняя заглушка у ладони (скрыта ладонью, но закрывает геометрию).
        val capTop = w(V3(0f, cuffTopY, 0f))
        for (i in 0 until sides) {
            val j = (i + 1) % sides
            out.addTri(ringTop[j], ringTop[i], capTop, blend(cuffColor, 0xFF000000.toInt(), 0.30f))
        }

        // Пальцы: каждая фаланга — сужающаяся трубка, на конце скругление.
        val geo = hand.buildGeo()
        for (f in 0 until FINGER_COUNT) {
            val base = f * 3
            for (j in 0..2) {
                val seg = geo.fingerSegs[base + j]
                addTubeSegment(
                    out, seg.a, seg.b, seg.rA, seg.rB,
                    if ((f + j) % 2 == 0) COL_GLOVE else COL_GLOVE_SHADE,
                    sides = 6, capTip = j == 2
                )
            }
        }
        // Заглушка у основания каждого пальца (между ладонью и первой фалангой).
        for (f in 0 until FINGER_COUNT) {
            val seg = geo.fingerSegs[f * 3]
            addEllipsoid(
                out, seg.a, Quat.ID, V3.ZERO,
                seg.rA * 1.05f, seg.rA * 1.05f, seg.rA * 1.05f,
                COL_GLOVE_SHADE, lon = 5, lat = 2
            )
        }
    }

    fun buildSphere(body: RigidBody, out: Mesh3D) {
        val r = body.boundRadius
        addEllipsoid(out, body.pos, body.quat, V3.ZERO, r, r, r, COL_BALL, lon = 10, lat = 6)
    }

    fun buildBox(body: RigidBody, hx: Float, hy: Float, hz: Float, color: Int, out: Mesh3D) {
        val q = body.quat
        val p = body.pos
        fun corner(x: Float, y: Float, z: Float) = p + q.rotate(V3(x * hx, y * hy, z * hz))
        val v000 = corner(-1f, -1f, -1f)
        val v001 = corner(-1f, -1f, 1f)
        val v010 = corner(-1f, 1f, -1f)
        val v011 = corner(-1f, 1f, 1f)
        val v100 = corner(1f, -1f, -1f)
        val v101 = corner(1f, -1f, 1f)
        val v110 = corner(1f, 1f, -1f)
        val v111 = corner(1f, 1f, 1f)
        val dark = blend(color, 0xFF000000.toInt(), 0.16f)
        val light = blend(color, 0xFFFFFFFF.toInt(), 0.10f)
        out.addQuad(v011, v111, v110, v010, light)   // +Z
        out.addQuad(v001, v000, v100, v101, dark)    // -Z
        out.addQuad(v111, v101, v100, v110, color)   // +X
        out.addQuad(v011, v010, v000, v001, dark)    // -X
        out.addQuad(v111, v011, v001, v101, light)   // +Y
        out.addQuad(v010, v110, v100, v000, dark)    // -Y
    }

    fun buildTriPrism(body: RigidBody, radius: Float, halfY: Float, out: Mesh3D) {
        val q = body.quat
        val p = body.pos
        val angleOffset = PI_F / 2f
        val top = Array(3) { i ->
            val a = angleOffset + i * 2f * PI_F / 3f
            p + q.rotate(V3(cos(a) * radius, halfY, sin(a) * radius))
        }
        val bot = Array(3) { i ->
            val a = angleOffset + i * 2f * PI_F / 3f
            p + q.rotate(V3(cos(a) * radius, -halfY, sin(a) * radius))
        }
        out.addTri(top[0], top[1], top[2], blend(COL_TRI, 0xFFFFFFFF.toInt(), 0.12f))
        out.addTri(bot[0], bot[2], bot[1], blend(COL_TRI, 0xFF000000.toInt(), 0.16f))
        for (i in 0 until 3) {
            val j = (i + 1) % 3
            out.addQuad(top[i], top[j], bot[j], bot[i], COL_TRI)
        }
    }

    fun buildPlatform(halfX: Float, halfZ: Float, thickness: Float, out: Mesh3D) {
        val y0 = -thickness
        val y1 = 0f
        val x0 = -halfX; val x1 = halfX
        val z0 = -halfZ; val z1 = halfZ
        // Верх.
        out.addQuad(V3(x0, y1, z0), V3(x0, y1, z1), V3(x1, y1, z1), V3(x1, y1, z0), COL_PLATFORM_TOP)
        // Бортики/стороны.
        out.addQuad(V3(x0, y1, z1), V3(x0, y1, z0), V3(x0, y0, z0), V3(x0, y0, z1), COL_PLATFORM_SIDE)
        out.addQuad(V3(x1, y1, z0), V3(x1, y1, z1), V3(x1, y0, z1), V3(x1, y0, z0), COL_PLATFORM_SIDE)
        out.addQuad(V3(x0, y1, z0), V3(x1, y1, z0), V3(x1, y0, z0), V3(x0, y0, z0), COL_PLATFORM_SIDE)
        out.addQuad(V3(x1, y1, z1), V3(x0, y1, z1), V3(x0, y0, z1), V3(x1, y0, z1), COL_PLATFORM_SIDE)
    }

    fun blend(c1: Int, c2: Int, t: Float): Int {
        val r = ((c1 shr 16 and 0xFF) * (1f - t) + (c2 shr 16 and 0xFF) * t).toInt().coerceIn(0, 255)
        val g = ((c1 shr 8 and 0xFF) * (1f - t) + (c2 shr 8 and 0xFF) * t).toInt().coerceIn(0, 255)
        val b = ((c1 and 0xFF) * (1f - t) + (c2 and 0xFF) * t).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }
}
