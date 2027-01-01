package com.joyconhands

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class PhysicsTest {

    private fun simulate(world: PhysicsWorld, seconds: Float, hands: List<HandCapsule> = emptyList()) {
        val dt = 1f / 60f
        val steps = (seconds / dt).toInt()
        repeat(steps) { world.step(dt, hands) }
    }

    @Test
    fun sphereFallsAndRestsOnPlatform() {
        val world = PhysicsWorld()
        val ball = RigidBody(Shape.Sphere, V3(0f, 1.2f, 0f), mass = 1f)
        world.add(ball)
        simulate(world, 4f)
        assertTrue("ball y=${ball.pos.y}", abs(ball.pos.y - Shape.Sphere.boundingRadius) < 0.04f)
        assertTrue("ball should be slow, vel=${ball.vel.len()}", ball.vel.len() < 0.15f)
        assertTrue(ball.onGround)
    }

    @Test
    fun cubeAndTriangleRestOnPlatform() {
        val world = PhysicsWorld()
        val cube = RigidBody(Shape.Box(0.18f, 0.18f, 0.18f), V3(-0.4f, 1.0f, 0f), mass = 1.4f)
        val tri = RigidBody(Shape.TriPrism(0.26f, 0.07f), V3(0.5f, 1.0f, 0f), mass = 1.1f)
        world.add(cube)
        world.add(tri)
        simulate(world, 5f)
        // Нижняя точка должна быть около пола, тело не провалилось.
        val cubeMinY = cube.worldVertices().minOf { it.y }
        val triMinY = tri.worldVertices().minOf { it.y }
        assertTrue("cube minY=$cubeMinY", abs(cubeMinY) < 0.05f)
        assertTrue("tri minY=$triMinY", abs(triMinY) < 0.05f)
        assertTrue(cube.pos.y > 0.12f)
        assertTrue(tri.pos.y > 0.03f)
    }

    @Test
    fun wallsKeepBodiesOnPlatform() {
        val world = PhysicsWorld()
        val ball = RigidBody(Shape.Sphere, V3(0f, 0.5f, 0f), mass = 1f)
        ball.vel = V3(8f, 0f, 5f)
        world.add(ball)
        simulate(world, 4f)
        assertTrue("x=${ball.pos.x}", ball.pos.x <= world.arenaHalfX + 0.02f)
        assertTrue("z=${ball.pos.z}", ball.pos.z <= world.arenaHalfZ + 0.02f)
        assertTrue(ball.pos.x > -world.arenaHalfX - 0.02f)
        assertTrue(ball.pos.y >= Shape.Sphere.boundingRadius - 0.05f)
    }

    @Test
    fun handCapsulePushesSphere() {
        val world = PhysicsWorld()
        val ball = RigidBody(Shape.Sphere, V3(0f, 0.14f, 0f), mass = 1f)
        world.add(ball)
        val hand = HandCapsule(V3(-0.3f, 0.14f, 0f), V3(-0.15f, 0.14f, 0f), 0.16f, V3(2f, 0f, 0f))
        world.step(1f / 60f, listOf(hand))
        assertTrue("ball should be pushed right, x=${ball.pos.x}", ball.pos.x > 0.05f)
        assertTrue("ball should gain velocity, vel=${ball.vel}", ball.vel.x > 0.5f)
    }

    @Test
    fun bodiesCollideWithEachOther() {
        val world = PhysicsWorld()
        val a = RigidBody(Shape.Sphere, V3(-0.1f, 0.5f, 0f), mass = 1f)
        val b = RigidBody(Shape.Sphere, V3(0.1f, 0.5f, 0f), mass = 1f)
        world.add(a)
        world.add(b)
        world.step(1f / 60f, emptyList())
        assertTrue("bodies should separate", b.pos.x - a.pos.x > 0.2f)
    }

    @Test
    fun simulationIsStableAndFinite() {
        val world = PhysicsWorld()
        world.resetDemo()
        val dt = 1f / 60f
        repeat(600) {
            world.step(dt, listOf(HandCapsule(V3(0f, 0.5f, 0f), V3(0f, 0.1f, 0f), 0.2f, V3(0f, 0f, 0f))))
        }
        for (b in world.bodies) {
            assertTrue(b.pos.x.isFinite() && b.pos.y.isFinite() && b.pos.z.isFinite())
            assertTrue(b.quat.w.isFinite() && b.quat.x.isFinite())
            assertTrue(b.pos.y < 3f)
            assertEquals(1f, b.quat.let { it.x * it.x + it.y * it.y + it.z * it.z + it.w * it.w }, 0.01f)
        }
    }
}
