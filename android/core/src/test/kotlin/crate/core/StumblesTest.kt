package crate.core

import crate.core.Stumbles.Step
import crate.core.Stumbles.Why
import org.junit.Test
import org.junit.Assert.assertEquals

class StumblesTest {
    private val stumbles = Stumbles()

    private fun next(why: Why, offline: Boolean = false, underWay: Boolean = false, here: Boolean = false) =
        stumbles.next(why, offline, underWay, here)

    @Test
    fun `waits longer and longer for a connection, then gives up`() {
        val waits = List(13) { next(Why.LOST) }
        assertEquals((listOf(2, 5, 10, 20, 30) + List(8) { 60 }).map { Step.Again(it) }, waits)
        assertEquals(Step.Stop, next(Why.LOST))
        stumbles.loaded()
        assertEquals(Step.Again(2), next(Why.LOST))
    }

    @Test
    fun `tries as long again when play is pressed after giving up`() {
        repeat(14) { next(Why.LOST) }
        repeat(4) { next(Why.GONE) }
        stumbles.asked()
        assertEquals(Step.Again(2), next(Why.LOST))
        assertEquals(Step.Next, next(Why.GONE))
    }

    @Test
    fun `without a network a song on the phone goes first`() {
        assertEquals(Step.NextHere, next(Why.LOST, offline = true, here = true))
        assertEquals(Step.Again(2), next(Why.LOST, offline = true, here = false))
    }

    @Test
    fun `a song that was playing gets a moment before it is left`() {
        val steps = List(3) { next(Why.LOST, offline = true, underWay = true, here = true) }
        assertEquals(listOf(Step.Again(2), Step.Again(5), Step.NextHere), steps)
    }

    @Test
    fun `a broken song is fetched once more, then skipped`() {
        assertEquals(Step.Again(0, fresh = true), next(Why.BROKEN))
        // It may load and then break at the same place.
        stumbles.loaded()
        assertEquals(Step.Next, next(Why.BROKEN))
        stumbles.moved()
        assertEquals(Step.Again(0, fresh = true), next(Why.BROKEN))
    }

    @Test
    fun `stops when one song after another is missing`() {
        val steps = List(4) { next(Why.GONE).also { stumbles.moved() } }
        assertEquals(listOf(Step.Next, Step.Next, Step.Next, Step.Stop), steps)
        stumbles.heard()
        assertEquals(Step.Next, next(Why.GONE))
    }

    @Test
    fun `stops at trouble that the next song would have too`() = assertEquals(Step.Stop, next(Why.OTHER, here = true))
}
