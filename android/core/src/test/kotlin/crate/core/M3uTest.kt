package crate.core

import org.junit.Assert.assertEquals
import org.junit.Test

class M3uTest {
    private fun song(id: String, title: String, artist: String, album: String = "Album", track: Int = 1) =
        Song(id, title, artist, "al-$album", album, artist, track = track, durationMs = 61_000, format = "flac")

    private val library = listOf(
        song("1", "Night Train", "Ana"), song("2", "Night Train", "Bo"), song("3", "Sigur Rós", "Bo"),
        song("4", "Lantern", "Cy", "One"), song("5", "Lantern", "Cy", "Two"),
    )

    private fun match(text: String) = M3u.match(M3u.read(text), library).let { found -> found.songs.map { it.id } to found.missing }

    @Test fun `what is written reads back as the same songs`() {
        val songs = listOf(library[4], library[1], library[0], library[4])
        assertEquals(listOf("5", "2", "1", "5") to 0, match(M3u.write(songs)))
    }

    @Test fun `files from elsewhere match by their names`() {
        assertEquals(listOf("3", "2") to 0, match("03. sigur ros.mp3\r\nMusic\\Bo\\Album\\1-02 - Night Train.flac\r\n"))
    }

    @Test fun `a file from an old player keeps its accents`() {
        val old = "Bo - Sigur Rós.mp3\n".toByteArray(charset("windows-1252"))
        assertEquals(listOf("3") to 0, match(M3u.text(old)))
        val cut = "Bo - Sigur Rós.mp3\nÓ".toByteArray().dropLast(1).toByteArray()
        assertEquals("Bo - Sigur Rós.mp3", M3u.text(cut).lines().first())
    }

    @Test fun `a song that could be two, or is not there, is left out`() {
        assertEquals(emptyList<String>() to 3, match("Night Train.mp3\n#EXTINF:1,Dee - Night Train\nx.mp3\nUnknown.mp3\n"))
    }
}
