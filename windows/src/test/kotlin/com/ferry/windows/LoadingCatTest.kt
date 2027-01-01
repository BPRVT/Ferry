package com.ferry.windows

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Color

class LoadingCatTest {

    private val cat = LoadingCat(Color.GREEN)
    private fun LoadingCat.live(seconds: Double) = repeat((seconds * 60).toInt()) { advance(1 / 60.0) }

    /** A line of another length would make the cat jump about as it turns. */
    @Test fun `every pose is the same size`() = LoadingCat.POSES.forEachIndexed { i, art ->
        assertTrue("pose $i:\n$art", art.lines().size == 5 && art.lines().all { it.length == LoadingCat.COLUMNS })
    }

    @Test fun `turns while loading, then faces forwards and is happy`() {
        cat.setLoading(true)
        cat.live(4.0)
        assertFalse(cat.isFacingForwards)
        assertEquals("O.O", cat.eyes())
        cat.setLoading(false)
        cat.live(2.5)
        assertTrue(cat.isFacingForwards && cat.isHappy)
    }

    @Test fun `loading too short to see still makes one whole turn`() {
        cat.setLoading(true)
        cat.setLoading(false)
        cat.live(0.2)
        assertFalse(cat.isFacingForwards)
        cat.live(3.0)
        assertTrue(cat.isFacingForwards)
    }

    @Test fun `hops when clicked, spins when clicked in the air, and lands`() {
        cat.poke()
        cat.live(0.1)
        assertFalse(cat.isOnTheGround)
        cat.poke()
        cat.live(0.1)
        assertFalse(cat.isFacingForwards)
        cat.live(3.0)
        assertTrue(cat.isOnTheGround && cat.isFacingForwards)
    }

    @Test fun `likes being stroked, and sleeps when left alone`() {
        cat.stroke(200.0)
        assertEquals("^w^", cat.eyes())
        cat.live(LoadingCat.SLEEP_AFTER_S + 1)
        assertTrue(cat.isAsleep)
        cat.stroke(5.0)
        assertFalse(cat.isAsleep)
    }

    @Test fun `is sad without a network, and cheers up`() {
        cat.beSad()
        cat.live(1.0)
        assertEquals("u.u", cat.eyes())
        cat.setLoading(true)
        cat.setLoading(false)
        cat.live(2.5)
        assertTrue(cat.isHappy)
    }
}
