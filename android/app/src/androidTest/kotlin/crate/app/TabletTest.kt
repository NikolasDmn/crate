package crate.app

import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Runs signed in, with the emulator's screen set to a tablet's size: on its side, or upright when it is higher than wide. */
@RunWith(AndroidJUnit4::class)
class TabletTest {
    @get:Rule
    val ui = createAndroidComposeRule<MainActivity>()

    @Test
    fun usesTheRoom() = ui.explaining {
        ui.waitFor(hasTestTag("tab-Library"), 30_000)
        val wide = ui.activity.resources.configuration.run { screenWidthDp > screenHeightDp }
        ui.waitUntil("the library", 30_000) { ui.model.catalog.value?.albums?.isNotEmpty() == true }
        val all = ui.model.catalog.value!!
        val album = all.albums.first { it.name == "Night Bus Home" }
        ui.runOnUiThread { ui.model.playAlbum(album, all.songsOf(album)) }
        ui.waitUntil("it plays", 30_000) { ui.model.player.now.value?.let { it.isPlaying && it.song.album == "Night Bus Home" } == true }
        if (wide) {
            ui.waitFor(hasTestTag("now-pane"))
            assertFalse(ui.shown(hasTestTag("mini-player")))
            ui.shot("22-tablet-home")
            ui.tap(hasText("Night drive") and hasAnyAncestor(hasTestTag("side-playlists")))
            ui.waitUntil("the playlist") { ui.model.pages.lastOrNull() is Page.OfPlaylist }
            ui.shot("23-tablet-playlist")
            ui.tap(hasText("Song 3") and hasAnyAncestor(hasTestTag("now-pane")))
            ui.waitUntil("a song from the pane", 15_000) { ui.model.player.now.value?.song?.title == "Song 3" }
            ui.runOnUiThread { ui.model.playerOpen = true }
            ui.shot("24-tablet-player")
        } else {
            ui.tapTab("Library")
            ui.waitFor(hasTestTag("mini-player"))
            assertFalse(ui.shown(hasTestTag("now-pane")))
            ui.tapText("Albums")
            ui.shot("25-tablet-upright")
        }
        ui.runOnUiThread { ui.model.player.toggle() }
    }
}
