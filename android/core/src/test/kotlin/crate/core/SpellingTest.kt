package crate.core

import org.junit.Assert.assertEquals
import org.junit.Test

class SpellingTest {
    private fun song(title: String, artist: String = "Someone") =
        Song(title, title, artist, "a", "Album", artist, durationMs = 200_000)

    private val catalog = Catalog(
        songs = listOf(song("Χάρτινο το φεγγαράκι", "Μελίνα"), song("さくら"), song("カタカナ しゃしん"), song("Teardrop", "Massive Attack")),
    )

    private fun titles(typed: String) = catalog.search(typed).songs.map { it.title }

    @Test
    fun greekIsFoundFromLatinLetters() {
        assertEquals(listOf("Χάρτινο το φεγγαράκι"), titles("hartino"))
        assertEquals(listOf("Χάρτινο το φεγγαράκι"), titles("chartino melina"))
    }

    @Test
    fun voicedKanaAreNotReadAsTheirPlainOnes() {
        assertEquals("gakkou", Spelling.latin(Catalog.plain("がっこう")))
        assertEquals("gandamu panda", Spelling.latin(Catalog.plain("ガンダム パンダ")))
        // Written the long way, with the two dots as a letter of their own.
        assertEquals("gakkou", Spelling.latin(Catalog.plain("か\u3099っこう")))
        assertEquals("pati faito chenji", Spelling.latin(Catalog.plain("パーティー ファイト チェンジ")))
    }

    @Test
    fun kanaIsFoundFromRomaji() {
        assertEquals(listOf("さくら"), titles("sakura"))
        assertEquals(listOf("カタカナ しゃしん"), titles("katakana shashin"))
    }

    @Test
    fun oneSlipIsForgiven() {
        assertEquals(listOf("Teardrop"), titles("teardorp"))
        assertEquals(listOf("Teardrop"), titles("masive"))
        assertEquals(emptyList<String>(), titles("trdp"))
    }
}
