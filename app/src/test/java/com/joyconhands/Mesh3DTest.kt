package com.joyconhands

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class Mesh3DTest {

    @Test
    fun gloveMeshIsRichAndFinite() {
        val hand = Hand3D(false)
        val mesh = Mesh3D()
        MeshFactory.buildGlove(hand, mesh)
        assertTrue("faces=${mesh.faces.size}", mesh.faces.size > 120)
        for (f in mesh.faces) {
            assertTrue(f.verts.size == 3 || f.verts.size == 4)
            for (v in f.verts) {
                assertTrue(v.x.isFinite() && v.y.isFinite() && v.z.isFinite())
                assertTrue(abs(v.x - hand.worldPos.x) < 1.5f)
                assertTrue(abs(v.y - hand.worldPos.y) < 1.2f)
                assertTrue(abs(v.z) < 1.0f)
            }
        }
    }

    @Test
    fun leftAndRightGlovesMirrored() {
        val l = Mesh3D()
        val r = Mesh3D()
        MeshFactory.buildGlove(Hand3D(true), l)
        MeshFactory.buildGlove(Hand3D(false), r)
        val lCenter = l.faces.map { it.center }.reduce { a, b -> a + b } * (1f / l.faces.size)
        val rCenter = r.faces.map { it.center }.reduce { a, b -> a + b } * (1f / r.faces.size)
        assertTrue(lCenter.x < 0f)
        assertTrue(rCenter.x > 0f)
        assertTrue(abs(lCenter.x + rCenter.x) < 0.05f)
    }

    @Test
    fun physicsMeshesProduced() {
        val ball = RigidBody(Shape.Sphere, V3(0f, 0.5f, 0f))
        val sphereMesh = Mesh3D()
        MeshFactory.buildSphere(ball, sphereMesh)
        assertTrue(sphereMesh.faces.size >= 30)
        for (v in sphereMesh.faces.flatMap { it.verts.asList() }) {
            val d = (v - ball.pos).len()
            assertTrue("d=$d", d <= ball.boundRadius + 1e-3f && d >= ball.boundRadius * 0.5f)
        }

        val cube = RigidBody(Shape.Box(0.18f, 0.18f, 0.18f), V3(0f, 0.5f, 0f))
        val cubeMesh = Mesh3D()
        MeshFactory.buildBox(cube, 0.18f, 0.18f, 0.18f, MeshFactory.COL_CUBE, cubeMesh)
        assertEquals(6, cubeMesh.faces.size)
        assertTrue(cubeMesh.faces.all { it.verts.size == 4 })

        val tri = RigidBody(Shape.TriPrism(0.26f, 0.07f), V3(0f, 0.5f, 0f))
        val triMesh = Mesh3D()
        MeshFactory.buildTriPrism(tri, 0.26f, 0.07f, triMesh)
        assertEquals(5, triMesh.faces.size)
        assertTrue(triMesh.faces.any { it.verts.size == 3 })
        assertTrue(triMesh.faces.any { it.verts.size == 4 })
    }

    @Test
    fun platformMeshCoversArena() {
        val mesh = Mesh3D()
        MeshFactory.buildPlatform(2.4f, 1.7f, 0.18f, mesh)
        assertEquals(5, mesh.faces.size)
        val top = mesh.faces.first()
        assertTrue(top.verts.all { it.y == 0f })
        assertTrue(top.verts.any { abs(it.x - 2.4f) < 1e-4f })
    }

    @Test
    fun gloveFollowsHandTransform() {
        val hand = Hand3D(false)
        val a = Mesh3D()
        MeshFactory.buildGlove(hand, a)
        hand.offset = V3(0f, 0.5f, 0f)
        val b = Mesh3D()
        MeshFactory.buildGlove(hand, b)
        val ca = a.faces.map { it.center }.reduce { x, y -> x + y } * (1f / a.faces.size)
        val cb = b.faces.map { it.center }.reduce { x, y -> x + y } * (1f / b.faces.size)
        assertTrue(abs((cb - ca).y - 0.5f) < 1e-3f)
        assertTrue(abs((cb - ca).x) < 1e-3f)
    }

    @Test
    fun colorBlendWorks() {
        val c = MeshFactory.blend(0xFF000000.toInt(), 0xFFFFFFFF.toInt(), 0.5f)
        assertEquals(0xFF7F7F7F.toInt(), c)
    }
}
