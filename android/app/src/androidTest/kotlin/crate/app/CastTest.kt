package crate.app

import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import crate.app.play.Casting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * There is no Chromecast to test with. This checks what can be: with casting switched on and nothing to cast
 * to, the player behaves as before and shows no button.
 */
@RunWith(AndroidJUnit4::class)
class CastTest {
    @get:Rule
    val ui = createAndroidComposeRule<MainActivity>()

    @Test
    fun changesNothingWithoutASpeaker() = ui.explaining {
        assumeTrue("this emulator has Google Play services", Casting.isPossible(ui.activity))
        ui.waitFor(hasTestTag("tab-Home"), 30_000)
        ui.waitUntil("the library", 30_000) { ui.model.catalog.value?.albums?.isNotEmpty() == true }
        val all = ui.model.catalog.value!!
        val album = all.albums.first { it.name == "Low Tide" }
        fun queue() = ui.model.player.queue.value.entries.map { it.song.title }
        fun now() = ui.model.player.now.value
        ui.runOnUiThread { ui.model.playAlbum(album, all.songsOf(album)) }
        ui.waitUntil("it plays", 30_000) { now()?.isPlaying == true }
        // Switched on while music plays: the queue stays.
        ui.runOnUiThread { ui.model.graph.settings.change { it.copy(cast = true) } }
        Thread.sleep(3_000)
        ui.waitUntil("it plays on", 10_000) { now()?.isPlaying == true && queue().size == 3 }
        ui.runOnUiThread { ui.model.playerOpen = true }
        Thread.sleep(2_000)
        assertFalse(ui.shown(hasTestTag("cast")))
        ui.runOnUiThread { ui.model.playAlbum(album, all.songsOf(album), 0) }
        ui.waitUntil("the first song", 10_000) { now()?.song?.title == "Song 1" }
        ui.runOnUiThread { ui.model.shuffle() }
        ui.waitUntil("shuffled", 10_000) { now()?.shuffle == true }
        ui.waitUntil("everything is still there", 10_000) { queue().sorted() == listOf("Song 1", "Song 2", "Song 3") }
        ui.runOnUiThread { ui.model.shuffle() }
        ui.waitUntil("back in order", 10_000) { now()?.shuffle == false && queue() == listOf("Song 1", "Song 2", "Song 3") }
        ui.runOnUiThread { ui.model.player.next() }
        ui.waitUntil("another song", 10_000) { now()?.isPlaying == true }
        ui.runOnUiThread { ui.model.player.toggle() }
        ui.waitUntil("paused", 10_000) { now()?.isPlaying == false }
        assertEquals(3, queue().size)
        ui.runOnUiThread { ui.model.graph.settings.change { it.copy(cast = false) } }
    }
}
