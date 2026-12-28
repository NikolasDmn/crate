package crate.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class PlaylistMergeTest {
    private fun merge(base: String, phone: String, server: String) =
        mergePlaylist(base.map { "$it" }, phone.map { "$it" }, server.map { "$it" })

    private fun check(base: String, phone: String, server: String, expected: String) =
        assertEquals(expected, merge(base, phone, server).songIds.joinToString(""))

    @Test fun `a change on one side only is taken as it is`() {
        check("abc", "abc", "cxa", "cxa")
        check("abc", "cxa", "abc", "cxa")
    }

    @Test fun `songs added on both sides are kept`() {
        val both = merge("abc", "abcx", "abcy").songIds
        assertEquals(listOf("a", "b", "c"), both.take(3))
        assertEquals(setOf("x", "y"), both.drop(3).toSet())
        check("abc", "axbc", "abyc", "axbyc")
        check("abc", "abcx", "abcx", "abcx")
    }

    @Test fun `songs removed on either side go`() {
        check("abcd", "acd", "abc", "ac")
        check("abc", "ab", "abcx", "abx")
    }

    @Test fun `a removed song stays when the other side moved it`() {
        check("abcd", "bcd", "bcda", "bcda")
        check("abcd", "dabc", "abc", "dabc")
    }

    @Test fun `one new order wins over additions`() {
        check("abc", "cba", "abcx", "cxba")
        check("abc", "abcx", "cba", "cxba")
    }

    @Test fun `with two new orders the phone's is used and it is said so`() {
        val merged = merge("abcd", "dcba", "badc")
        assertEquals("dcba", merged.songIds.joinToString(""))
        assertTrue(merged.otherOrderLost)
        assertFalse(merge("abcd", "dcba", "abcdx").otherOrderLost)
    }

    @Test fun `a song that is on the list twice stays twice`() {
        check("aba", "abax", "yaba", "yabax")
        check("aba", "ab", "abac", "abc")
    }

    @Test fun `random edits never lose or repeat a song`() {
        val random = Random(4)
        repeat(20_000) {
            val base = List(random.nextInt(8)) { "abcdef"[random.nextInt(6)].toString() }
            fun edited(mark: String) = base.toMutableList().apply {
                repeat(random.nextInt(4)) { step ->
                    when (random.nextInt(3)) {
                        0 -> add(random.nextInt(size + 1), "$mark$step")
                        1 -> if (isNotEmpty()) removeAt(random.nextInt(size))
                        else -> if (isNotEmpty()) add(random.nextInt(size), removeAt(random.nextInt(size)))
                    }
                }
            }
            val phone = edited("p")
            val server = edited("s")
            val merged = mergePlaylist(base, phone, server).songIds
            val what = "$base / $phone / $server gave $merged"
            assertTrue(what, (phone + server).filter { it.length == 2 }.all { it in merged })
            for (song in base.toSet()) {
                val counts = listOf(phone, server).map { list -> list.count { it == song } }
                assertTrue(what, merged.count { it == song } in counts.min()..counts.max())
            }
            // Sending the result and merging again must change nothing.
            assertEquals(what, merged, mergePlaylist(base, merged, merged).songIds)
            assertEquals(what, merged, mergePlaylist(merged, merged, merged).songIds)
        }
    }
}
