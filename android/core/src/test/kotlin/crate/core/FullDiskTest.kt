package crate.core

import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import java.io.File

class FullDiskTest {
    @Test
    fun aChangeThatCannotBeWrittenIsKeptAndReported() {
        val notAFolder = File.createTempFile("crate", "full").apply { deleteOnExit() }
        val store = LibraryStore(notAFolder)
        store.createPlaylist("Road", listOf("a"))
        assertTrue(store.unsaved.value)
        assertEquals(listOf("Road"), store.catalog.value?.playlists?.map { it.name })
    }
}
