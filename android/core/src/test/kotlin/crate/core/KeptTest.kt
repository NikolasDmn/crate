package crate.core

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class KeptTest {
    @get:Rule val folder = TemporaryFolder()

    private fun file() = KeptFile(File(folder.root, "lists/me.json"), ListSerializer(String.serializer()))

    @Test fun `what was written is read again`() {
        assertEquals(null, file().read())
        assertTrue(file().write(listOf("a", "b")))
        assertEquals(listOf("a", "b"), file().read())
    }

    @Test fun `a file that cannot be read is put aside`() {
        file().write(listOf("a"))
        File(folder.root, "lists/me.json").writeText("[\"a")
        assertEquals(null, file().read())
        file().write(listOf("new"))
        val aside = File(folder.root, "lists").listFiles()!!.single { "unreadable" in it.name }
        assertEquals("[\"a", aside.readText())
        assertEquals(listOf("new"), file().read())
    }

    @Test fun `without room the old file stays`() {
        folder.newFile("lists") // where the folder should go
        assertFalse(file().write(listOf("a")))
    }

    @Test fun `plays are added one by one, the latest first`() {
        val history = History(folder.root)
        history.add("me", Listen("a", 1))
        history.add("me", Listen("b", 2))
        history.add("you", Listen("c", 3))
        assertEquals(listOf(Listen("b", 2), Listen("a", 1)), history.read("me"))
        history.addAll("me", listOf(Listen("a", 1), Listen("z", 0)))
        assertEquals(listOf("b", "a", "z"), history.read("me").map { it.songId })
        history.clear("me")
        assertEquals(emptyList<Listen>(), history.read("me"))
        assertEquals(1, history.read("you").size)
    }

    @Test fun `the older list comes over once`() {
        File(folder.newFolder("me"), "plays.json").writeText("""[{"songId":"b","at":2},{"songId":"a","at":1}]""")
        val history = History(folder.root)
        history.add("me", Listen("c", 3))
        assertEquals(listOf("c", "b", "a"), history.read("me").map { it.songId })
        assertFalse(File(folder.root, "me/plays.json").exists())
    }

    @Test fun `a line that was cut short spoils only itself`() {
        val history = History(folder.root)
        history.add("me", Listen("a", 1))
        File(folder.root, "me/plays.txt").appendText("\n12")
        history.add("me", Listen("b", 2))
        assertEquals(listOf("b", "a"), history.read("me").map { it.songId })
    }
}
