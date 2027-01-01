package crate.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class PlaylistStepsTest {
    private fun String.songs() = map { "$it" }

    /** What a server does with the steps, checking that no song that stays is ever missing. */
    private fun run(from: List<String>, to: List<String>, steps: List<PlaylistStep>): List<String> {
        val list = from.toMutableList()
        val staying = from.filter { it in to }.toSet()
        for (step in steps) {
            when (step) {
                is PlaylistStep.Add -> list += step.songIds
                is PlaylistStep.Move -> {
                    list.remove(step.songId)
                    list.add(step.to, step.songId)
                }
                is PlaylistStep.Remove -> list.removeAll(step.songIds.toSet())
            }
            assertTrue(list.containsAll(staying))
        }
        return list
    }

    @Test fun `any list without repeats is reached`() {
        val random = Random(4)
        repeat(3_000) {
            val all = "abcdefghijkl".songs()
            val from = all.shuffled(random).take(random.nextInt(12))
            val to = all.shuffled(random).take(random.nextInt(12))
            assertEquals(to, run(from, to, playlistSteps(from, to)!!))
        }
    }

    @Test fun `only what changed is sent`() {
        assertEquals(emptyList<PlaylistStep>(), playlistSteps("abc".songs(), "abc".songs()))
        assertEquals(listOf(PlaylistStep.Add(listOf("d"))), playlistSteps("abc".songs(), "abcd".songs()))
        assertEquals(listOf(PlaylistStep.Move("a", 3)), playlistSteps("abcd".songs(), "bcda".songs()))
        assertEquals(listOf(PlaylistStep.Remove(listOf("b"))), playlistSteps("abc".songs(), "ac".songs()))
    }

    @Test fun `a song that is there twice stays when something else changes`() {
        assertEquals("abac".songs() + "d", run("abac".songs(), "abacd".songs(), playlistSteps("abac".songs(), "abacd".songs())!!))
        assertEquals(null, playlistSteps("abac".songs(), "bac".songs()))
        assertEquals(null, playlistSteps("abac".songs(), "aabc".songs())?.filterIsInstance<PlaylistStep.Move>()?.filter { it.songId == "a" }?.ifEmpty { null })
    }

    @Test fun `a new order for a long list is not sent song by song`() {
        val long = List(200) { "$it" }
        assertEquals(null, playlistSteps(long, long.reversed()))
    }
}
