package com.joyconhands

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs

class Hand3DTest {

    @Test
    fun leftAndRightHandsAreMirrored() {
        val l = Hand3D(true)
        val r = Hand3D(false)
        assertTrue(l.worldPos.x < 0f)
        assertTrue(r.worldPos.x > 0f)
        val lg = l.buildGeo()
        val rg = r.buildGeo()
        assertEquals(lg.fingerSegs.size, rg.fingerSegs.size)
        assertEquals(5 * 3, lg.fingerSegs.size)
        // Большой палец смотрит внутрь (к центру между руками): у левой — вправо, у правой — влево.
        assertTrue(lg.fingerSegs.first().a.x > l.worldPos.x)
        assertTrue(rg.fingerSegs.first().a.x < r.worldPos.x)
    }

    @Test
    fun fingersSmoothlyCurlTowardTargets() {
        val hand = Hand3D(false)
        hand.setTargets(booleanArrayOf(true, false, true, false, true))
        assertTrue(hand.target[0] == 1f && hand.target[2] == 1f && hand.target[4] == 1f)
        assertTrue(hand.target[1] == 0f)
        val dt = 1f / 60f
        repeat(60) { hand.update(dt) }
        assertEquals(1f, hand.curl[0], 0.02f)
        assertEquals(0f, hand.curl[1], 0.02f)
        assertEquals(1f, hand.curl[4], 0.02f)
        // Согнутый палец не должен уходить далеко от ладони.
        val geo = hand.buildGeo()
        val extended = Hand3D(false).apply {
            setTarget(1, false)
            update(1f)
        }.buildGeo()
        val curled = Hand3D(false).apply {
            setTarget(1, true)
            update(1f)
            update(1f)
            update(1f)
        }.buildGeo()
        // Сравниваем дальность кончиков от центра кисти: согнутый ближе.
        val center = hand.worldPos
        val extFar = extended.fingerSegs.filterIndexed { i, _ -> i / 3 == 1 }.maxOf { (it.b - center).len() }
        val curlFar = curled.fingerSegs.filterIndexed { i, _ -> i / 3 == 1 }.maxOf { (it.b - center).len() }
        assertTrue("curled=$curlFar extended=$extFar", curlFar < extFar)
    }

    @Test
    fun rotationAndOffsetMoveHandInSpace() {
        val hand = Hand3D(false)
        val before = hand.buildGeo().fingerSegs.first().b
        hand.quat = Quat.fromAxisAngle(V3(0f, 1f, 0f), (PI / 2).toFloat())
        val rotated = hand.buildGeo().fingerSegs.first().b
        assertTrue(abs((rotated - hand.worldPos).len() - (before - hand.worldPos).len()) < 1e-3f)
        hand.offset = V3(0.2f, 0.3f, -0.1f)
        val shifted = hand.buildGeo().fingerSegs.first().b
        assertTrue((shifted - rotated - V3(0.2f, 0.3f, -0.1f)).len() < 1e-3f)
    }

    @Test
    fun setTargetsIgnoresUnusedSlotsAndResetsOthers() {
        val hand = Hand3D(true)
        hand.setTargets(booleanArrayOf(true, true, false, false, true))
        assertTrue(hand.target[4] == 1f)
        hand.setTargets(booleanArrayOf(true))
        assertFalse(hand.target[1] > 0f)
        assertFalse(hand.target[4] > 0f)
    }

    @Test
    fun collisionCapsulesCoverPalmAndFiveFingers() {
        val hand = Hand3D(false)
        val caps = hand.collisionCapsules(1f, V3(1f, 0f, 0f))
        assertEquals(1 + 5 * 3, caps.size)
        assertTrue(caps.all { it.vel == V3(1f, 0f, 0f) })
        assertTrue(caps.any { it.radius > 0.3f })
    }
}
