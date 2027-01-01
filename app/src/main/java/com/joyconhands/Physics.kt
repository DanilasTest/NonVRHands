package com.joyconhands

import kotlin.math.max

// ============================================================
// Физика: твёрдые тела (шарик, кубик, треугольная призма),
// столкновения с платформой, стенами, руками и друг с другом.
// Чистый Kotlin: легко тестируется JUnit-тестами.
// ============================================================

sealed class Shape {
    abstract val boundingRadius: Float
    abstract val inertiaFactor: Float

    /** Опорные точки для контакта с плоскостью (в локальных координатах). */
    abstract fun contactVertices(): List<V3>

    object Sphere : Shape() {
        override val boundingRadius = 0.14f
        override val inertiaFactor = 0.4f
        override fun contactVertices() = emptyList<V3>()
    }

    data class Box(val hx: Float, val hy: Float, val hz: Float) : Shape() {
        override val boundingRadius = kotlin.math.sqrt(hx * hx + hy * hy + hz * hz)
        override val inertiaFactor = 0.35f
        override fun contactVertices(): List<V3> {
            val out = ArrayList<V3>(8)
            for (sx in -1..1) for (sy in -1..1) for (sz in -1..1) {
                out.add(V3(sx * hx, sy * hy, sz * hz))
            }
            return out
        }
    }

    /** Правильная треугольная призма (треугольник с толщиной). */
    data class TriPrism(val radius: Float, val halfY: Float) : Shape() {
        override val boundingRadius = kotlin.math.sqrt(radius * radius + halfY * halfY)
        override val inertiaFactor = 0.3f
        override fun contactVertices(): List<V3> {
            val out = ArrayList<V3>(6)
            for (i in 0..2) {
                val a = (i * 2f + 1f) * (Math.PI.toFloat() / 3f)
                val x = kotlin.math.cos(a) * radius
                val z = kotlin.math.sin(a) * radius
                out.add(V3(x, halfY, z))
                out.add(V3(x, -halfY, z))
            }
            return out
        }
    }
}

class RigidBody(
    val shape: Shape,
    pos: V3,
    quat: Quat = Quat.ID,
    mass: Float = 1f,
    val restitution: Float = 0.35f,
    val friction: Float = 0.55f
) {
    var pos = pos
    var vel = V3.ZERO
    var quat = quat
    var angVel = V3.ZERO
    var invMass = if (mass > 0f) 1f / mass else 0f
    var invInertia = if (mass > 0f) {
        1f / (mass * shape.inertiaFactor * shape.boundingRadius * shape.boundingRadius)
    } else 0f
    var onGround = false
    var resting = false

    /** 0 = свободное тело, -1 = удерживает левая рука, +1 = правая. */
    var heldBy: Int = 0

    val boundRadius: Float get() = shape.boundingRadius

    fun worldVertices(): List<V3> =
        shape.contactVertices().map { pos + quat.rotate(it) }

    fun pointVelocity(r: V3): V3 = vel + angVel.cross(r)

    fun applyImpulse(impulse: V3, contactWorld: V3) {
        if (invMass == 0f) return
        vel += impulse * invMass
        val r = contactWorld - pos
        angVel += r.cross(impulse) * invInertia
    }

    fun translate(delta: V3) {
        if (invMass != 0f) pos += delta
    }

    fun integrate(dt: Float, gravity: V3) {
        if (invMass == 0f) return
        if (!resting) {
            vel += gravity * dt
            // Лёгкое сопротивление воздуха.
            val drag = 1f - 0.02f * dt
            vel *= drag
            angVel *= 1f - 0.35f * dt
        }
        pos += vel * dt
        if (angVel.lenSq() > 1e-6f && !resting) {
            quat = quat.integrateWorld(angVel, dt)
        }
    }
}

/** Капсула руки для столкновения (отрезок + радиус) с оценкой скорости. */
data class HandCapsule(val a: V3, val b: V3, val radius: Float, val vel: V3 = V3.ZERO) {
    fun closestPoint(p: V3): V3 {
        val ab = b - a
        val l2 = ab.lenSq()
        if (l2 < 1e-8f) return a
        val t = ((p - a).dot(ab) / l2).coerceIn(0f, 1f)
        return a + ab * t
    }
}

class PhysicsWorld {
    val gravity = V3(0f, -9.81f, 0f)
    val bodies = ArrayList<RigidBody>()

    /** Плоскости арены: пол (y=0) и невидимые бортики, чтобы объекты не улетали с платформы. */
    val planes = ArrayList<Plane3>()

    var arenaHalfX = 2.4f
    var arenaHalfZ = 1.7f
    var wallRestitution = 0.25f
    var wallFriction = 0.35f
    var groundRestitution = 0.32f
    var groundFriction = 0.65f

    init {
        rebuildPlanes()
    }

    private fun rebuildPlanes() {
        planes.clear()
        planes.add(Plane3(V3.UP, 0f))
        // Внутренние нормали стен.
        planes.add(Plane3(V3(-1f, 0f, 0f), arenaHalfX))
        planes.add(Plane3(V3(1f, 0f, 0f), arenaHalfX))
        planes.add(Plane3(V3(0f, 0f, -1f), arenaHalfZ))
        planes.add(Plane3(V3(0f, 0f, 1f), arenaHalfZ))
    }

    fun add(body: RigidBody) {
        bodies.add(body)
    }

    fun resetDemo() {
        bodies.clear()
        // Шарик
        bodies.add(RigidBody(Shape.Sphere, V3(-0.72f, 0.9f, 0f), Quat.ID, mass = 1f, restitution = 0.45f))
        // Кубик
        bodies.add(RigidBody(Shape.Box(0.18f, 0.18f, 0.18f), V3(0f, 1.15f, 0f), Quat.ID, mass = 1.4f, restitution = 0.25f))
        // Треугольник
        bodies.add(RigidBody(Shape.TriPrism(0.26f, 0.07f), V3(0.72f, 1.0f, 0f), Quat.ID, mass = 1.1f, restitution = 0.25f))
    }

    fun step(dt: Float, handCapsules: List<HandCapsule>, substeps: Int = 2) {
        val h = (dt / substeps).coerceIn(0.0005f, 0.01f)
        repeat(substeps) {
            for (b in bodies) {
                if (b.heldBy == 0) b.integrate(h, gravity)
            }
            for (b in bodies) {
                if (b.heldBy == 0) collideBodyWithPlanes(b, h)
            }
            collideBodiesWithHands(handCapsules)
            collideBodyPairs()
            updateSleeping()
        }
    }

    private fun collideBodyWithPlanes(body: RigidBody, dt: Float) {
        body.onGround = false
        var deepest = 0f
        for (plane in planes) {
            val isFloor = plane.normal.y > 0.5f
            val e = if (isFloor) groundRestitution else wallRestitution
            val mu = if (isFloor) groundFriction else wallFriction

            if (body.shape is Shape.Sphere) {
                val r = body.shape.boundingRadius
                val support = body.pos - plane.normal * r
                val depth = -plane.distance(support)
                if (depth > 0f) {
                    resolveContact(body, plane.normal, support, e, mu)
                    if (isFloor) body.onGround = true
                    if (depth > deepest) deepest = depth
                }
                continue
            }

            for (v in body.worldVertices()) {
                val depth = -plane.distance(v)
                if (depth > 0f) {
                    resolveContact(body, plane.normal, v, e, mu)
                    if (isFloor) body.onGround = true
                    if (depth > deepest) deepest = depth
                }
            }
        }
        if (deepest > 0f) {
            body.pos += V3.UP * (deepest * 0.85f)
        }
    }

    private fun resolveContact(
        body: RigidBody,
        normal: V3,
        contact: V3,
        restitution: Float,
        friction: Float
    ) {
        val r = contact - body.pos
        val v = body.pointVelocity(r)
        val vn = v.dot(normal)
        if (vn >= 0f) return
        val rn = r.cross(normal)
        val denom = body.invMass + body.invInertia * rn.lenSq()
        if (denom <= 1e-9f) return
        val e = if (vn < -1.5f) restitution else 0f
        val jn = -(1f + e) * vn / denom
        val impulseN = normal * jn
        body.applyImpulse(impulseN, contact)

        // Кулоновское трение.
        val v2 = body.pointVelocity(r)
        val vt = v2 - normal * v2.dot(normal)
        val vtLen = vt.len()
        if (vtLen > 1e-4f) {
            val t = vt * (1f / vtLen)
            val rt = r.cross(t)
            val denomT = body.invMass + body.invInertia * rt.lenSq()
            if (denomT > 1e-9f) {
                var jt = -v2.dot(t) / denomT
                val maxJt = friction * jn
                jt = jt.coerceIn(-maxJt, maxJt)
                body.applyImpulse(t * jt, contact)
            }
        }
        if (normal.y > 0.5f && body.vel.y > -0.05f) {
            body.onGround = true
        }
    }

    private fun collideBodiesWithHands(capsules: List<HandCapsule>) {
        if (capsules.isEmpty()) return
        for (body in bodies) {
            if (body.invMass == 0f || body.heldBy != 0) continue
            val br = body.boundRadius
            for (cap in capsules) {
                val closest = cap.closestPoint(body.pos)
                val diff = body.pos - closest
                val dist = diff.len()
                val minDist = br + cap.radius
                if (dist >= minDist) continue
                val n = if (dist > 1e-4f) diff * (1f / dist) else V3.UP
                val contact = body.pos - n * br
                val r = contact - body.pos
                val bodyV = body.pointVelocity(r)
                val relV = bodyV - cap.vel
                val vn = relV.dot(n)
                if (vn < 0f) {
                    val rn = r.cross(n)
                    val denom = body.invMass + body.invInertia * rn.lenSq()
                    val e = if (vn < -1.2f) 0.25f else 0f
                    val j = -(1f + e) * vn / denom
                    body.applyImpulse(n * j, contact)
                    // Трение руки.
                    val vAfter = body.pointVelocity(r)
                    val vt = vAfter - n * vAfter.dot(n)
                    val l = vt.len()
                    if (l > 1e-4f) {
                        val t = vt * (1f / l)
                        val rt = r.cross(t)
                        val denT = body.invMass + body.invInertia * rt.lenSq()
                        var jt = -vAfter.dot(t) / denT
                        val maxJt = 0.45f * j
                        jt = jt.coerceIn(-maxJt, maxJt)
                        body.applyImpulse(t * jt, contact)
                    }
                }
                body.translate(n * ((minDist - dist) * 0.65f))
                body.resting = false
            }
        }
    }

    private fun collideBodyPairs() {
        for (i in 0 until bodies.size) {
            val a = bodies[i]
            for (j in i + 1 until bodies.size) {
                val b = bodies[j]
                if (a.invMass == 0f && b.invMass == 0f) continue
                if (a.heldBy != 0 || b.heldBy != 0) continue
                val delta = b.pos - a.pos
                val dist = delta.len()
                val minDist = a.boundRadius + b.boundRadius
                if (dist >= minDist || dist < 1e-5f) continue
                val n = delta * (1f / dist)
                val pen = minDist - dist
                val invSum = a.invMass + b.invMass
                if (invSum <= 1e-9f) continue
                a.translate(-n * (pen * a.invMass / invSum * 0.8f))
                b.translate(n * (pen * b.invMass / invSum * 0.8f))
                val rv = b.vel - a.vel
                val vn = rv.dot(n)
                if (vn < 0f) {
                    val e = minOf(a.restitution, b.restitution)
                    val jImp = -(1f + e) * vn / invSum
                    a.vel -= n * (jImp * a.invMass)
                    b.vel += n * (jImp * b.invMass)
                }
                a.resting = false
                b.resting = false
            }
        }
    }

    private fun updateSleeping() {
        for (b in bodies) {
            if (b.invMass == 0f || b.heldBy != 0) continue
            val slow = b.vel.lenSq() < 0.0025f && b.angVel.lenSq() < 0.05f
            if (b.onGround && slow) {
                // Гасим микродрожание на полу.
                b.vel = b.vel * 0.86f
                b.angVel = b.angVel * 0.8f
                b.resting = b.vel.lenSq() < 0.0006f && b.angVel.lenSq() < 0.01f
            } else {
                b.resting = false
            }
        }
    }
}
