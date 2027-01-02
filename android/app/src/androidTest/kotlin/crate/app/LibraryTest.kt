package crate.app

import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import crate.core.Listen
import crate.core.Smart
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Finding songs, and the lists that are kept of them. */
@RunWith(AndroidJUnit4::class)
class LibraryTest {
    @get:Rule
    val ui = createAndroidComposeRule<MainActivity>()

    private val graph get() = ui.model.graph

    @Test
    fun aSongTellsAboutItsFile() {
        ui.waitFor(hasTestTag("tab-Home"), 30_000)
        ui.waitUntil("the library", 60_000) { ui.model.catalog.value?.songs.orEmpty().size > 8 }
        val song = ui.model.catalog.value!!.songs.first { it.format == "flac" }
        ui.runOnUiThread { ui.model.menu = SongMenu(song) }
        ui.tapText("More")
        ui.waitFor(hasText("Details"))
        ui.onNodeWithText("Details").performScrollTo().performClick()
        ui.waitFor(hasText("Bit rate", substring = true))
        ui.shot("36-details")
        ui.runOnUiThread { ui.model.details = null }
    }

    @Test
    fun searchRemembers() {
        ui.waitFor(hasTestTag("tab-Home"), 30_000)
        ui.waitUntil("the library", 60_000) { ui.model.catalog.value?.songs.orEmpty().size > 8 }
        ui.tapTab("Search")
        ui.onNodeWithContentDescription("Search your music").performTextInput("finch")
        ui.onNodeWithContentDescription("Search your music").performImeAction()
        ui.tapButton("Clear search")
        ui.waitFor(hasText("Recent"))
        ui.shot("37-recent-searches")
        ui.tapText("finch")
        ui.waitUntil("searched again", 10_000) { ui.model.typed == "finch" }
        ui.tapButton("Clear search")
        ui.tapText("Clear recent searches")
        ui.waitUntil("forgotten", 10_000) { graph.settings.choices.value.searches.isEmpty() }
        ui.runOnUiThread { ui.model.typed = "" }
    }

    @Test
    fun aBackupBringsThingsBack() {
        ui.waitFor(hasTestTag("tab-Home"), 30_000)
        val mine = Smart("kept-in-a-file", "From a file")
        ui.runOnUiThread { graph.settings.change { it.copy(smart = it.smart + mine, loved = it.loved + "loved-one") } }
        val file = graph.settings.backup()
        assertTrue("no token in the file", graph.session.value!!.token !in file)
        ui.runOnUiThread { graph.settings.change { it.copy(smart = emptyList(), loved = emptySet()) } }
        ui.runOnUiThread { ui.model.restoreText("{}") }
        assertTrue("not a backup changes nothing", graph.settings.choices.value.smart.isEmpty())
        ui.runOnUiThread { ui.model.restoreText(file) }
        ui.waitUntil("back again", 10_000) {
            graph.settings.choices.value.let { mine in it.smart && "loved-one" in it.loved }
        }
        ui.runOnUiThread { graph.settings.change { it.copy(smart = emptyList(), loved = it.loved - "loved-one") } }
    }

    @Test
    fun theWeeklyBackupHoldsListsAndHistory() {
        ui.waitFor(hasTestTag("tab-Home"), 30_000)
        val heard = Listen("heard-once", 1)
        graph.history.add(graph.accountKey, heard)
        assertTrue("written to Downloads", runBlocking { graph.weekly.write() })
        val file = graph.settings.backup()
        graph.history.clear(graph.accountKey)
        assertTrue(graph.settings.restore(file))
        assertTrue("the history is back", heard in graph.history.read(graph.accountKey))
        assertTrue("no lists among the preferences", "\"smart\":[{" !in ui.activity.getSharedPreferences("settings", 0).getString("choices", "")!!)
    }

    @Test
    fun anArtistsPageStartsWithWhatYouPlayMost() {
        ui.waitFor(hasTestTag("tab-Home"), 30_000)
        ui.waitUntil("the library", 60_000) { ui.model.catalog.value?.songs.orEmpty().size > 8 }
        val artist = ui.model.catalog.value!!.artists.first { it.albums.isNotEmpty() }
        val song = ui.model.catalog.value!!.songsOf(artist.albums.first()).first()
        ui.runOnUiThread { ui.model.player.play(listOf(song), 0, "test") }
        ui.waitUntil("a play counted", 30_000) { (ui.model.catalog.value?.song(song.id)?.plays ?: 0) > 0 }
        ui.runOnUiThread { ui.model.open(Page.OfArtist(artist.name)) }
        ui.waitFor(hasText("Played most"), 10_000)
    }

    @Test
    fun whatWasHeardIsInTheHistory() {
        ui.waitFor(hasTestTag("tab-Home"), 30_000)
        ui.waitUntil("the library", 60_000) { ui.model.catalog.value?.songs.orEmpty().size > 8 }
        val song = ui.model.catalog.value!!.songs.first { it.album == "Continuous" && it.title == "Part 2" }
        ui.runOnUiThread { ui.model.player.play(listOf(song), 0, "test") }
        ui.waitUntil("written down", 30_000) {
            ui.model.graph.history.read(ui.model.graph.accountKey).firstOrNull()?.songId == song.id
        }
        ui.runOnUiThread { ui.model.open(Page.History) }
        ui.waitFor(hasText("Today"), 10_000)
        ui.waitFor(hasText("Part 2"), 10_000)
        ui.tapText("7 days")
        // The first heading. "Top songs" is further down than a small screen draws.
        ui.waitFor(hasText("Top artists"), 10_000)
    }

    @Test
    fun aSongIsFoundByALineOfItsLyrics() {
        ui.waitFor(hasTestTag("tab-Home"), 30_000)
        ui.waitUntil("the library", 60_000) { ui.model.catalog.value?.songs.orEmpty().size > 8 }
        val song = ui.model.catalog.value!!.songs.first { it.album == "Continuous" && it.title == "Part 1" }
        runBlocking { graph.lyricsOf(song.id) }
        ui.tapTab("Search")
        ui.onNodeWithContentDescription("Search your music").performTextInput("little noise")
        ui.waitFor(hasText("with a little noise", substring = true), 10_000)
        ui.onNodeWithContentDescription("Search your music").performTextClearance()
    }

    @Test
    fun aSongIsFoundInALongPlaylist() {
        ui.waitFor(hasTestTag("tab-Home"), 30_000)
        ui.waitUntil("the library", 60_000) { ui.model.catalog.value?.songs.orEmpty().size > 8 }
        val songs = ui.model.catalog.value!!.songs
        ui.runOnUiThread { ui.model.createPlaylist("A long one", songs + songs) }
        ui.waitUntil("made", 30_000) { ui.model.catalog.value?.playlists.orEmpty().any { it.name == "A long one" } }
        val list = ui.model.catalog.value!!.playlists.first { it.name == "A long one" }
        ui.runOnUiThread { ui.model.open(Page.OfPlaylist(list.id)) }
        ui.waitFor(hasContentDescription("Find in playlist"), 10_000)
        ui.onNodeWithContentDescription("Find in playlist").performTextInput("no such song")
        // By the button that only its row has: the small player can show the song as well.
        ui.waitUntil("nothing left", 10_000) { !ui.shown(hasContentDescription("More for Part 1")) }
        ui.onNodeWithContentDescription("Find in playlist").performTextClearance()
        ui.onNodeWithContentDescription("Find in playlist").performTextInput("part 1")
        ui.waitFor(hasContentDescription("More for Part 1"), 10_000)
    }

    @Test
    fun aPlaylistFillsItself() {
        ui.waitFor(hasTestTag("tab-Home"), 30_000)
        ui.waitUntil("the library", 60_000) { ui.model.catalog.value?.songs.orEmpty().size > 8 }
        ui.tapTab("Library")
        ui.tapText("Playlists")
        ui.tapButton("New playlist")
        ui.tapText("New smart playlist")
        ui.onNodeWithContentDescription("Name").performTextInput("Everything lately")
        ui.shot("34-rules")
        ui.tapText("Save")
        ui.waitFor(hasText("Edit rules"))
        ui.shot("35-fills-itself")
        ui.tapText("Edit rules")
        ui.onNodeWithText("Delete playlist").performScrollTo().performClick()
        ui.waitUntil("it is gone", 10_000) { graph.settings.choices.value.smart.isEmpty() }
    }

    @Test
    fun aDeletedPlaylistComesBack() {
        ui.waitFor(hasTestTag("tab-Home"), 30_000)
        ui.waitUntil("the library", 60_000) { ui.model.catalog.value?.songs.orEmpty().size > 8 }
        val songs = ui.model.catalog.value!!.songs.take(3)
        ui.runOnUiThread { ui.model.createPlaylist("Short lived", songs) }
        ui.waitUntil("on the server", 30_000) { onServer("Short lived")?.size == 3 }
        val list = ui.model.catalog.value!!.playlists.first { it.name == "Short lived" }
        fun here() = ui.model.catalog.value!!.playlists.any { it.name == "Short lived" }
        ui.runOnUiThread { ui.model.open(Page.OfPlaylist(list.id)) }
        ui.tapButton("More for Short lived")
        ui.shot("38-playlist-menu")
        ui.tapText("Delete playlist")
        ui.waitUntil("gone", 10_000) { !here() }
        ui.tapText("Undo")
        ui.waitUntil("back", 10_000) { here() }
        ui.runOnUiThread { ui.model.delete(list) }
        ui.waitUntil("gone from the server", 60_000) { onServer("Short lived") == null }
        ui.tapTab("Library")
        ui.tapButton("More for your library")
        ui.tapText("Deleted playlists")
        ui.shot("39-deleted-playlists")
        ui.tapText("Short lived")
        ui.waitUntil("made again", 30_000) { onServer("Short lived")?.size == 3 }
    }

    @Test
    fun aNewPlaylistKeepsItsDownloadsAndItsHeart() {
        ui.waitFor(hasTestTag("tab-Home"), 30_000)
        ui.waitUntil("the library", 60_000) { ui.model.catalog.value?.songs.orEmpty().size > 8 }
        val store = graph.store.value!!
        var made = ""
        ui.runOnUiThread {
            made = store.createPlaylist("Brand new", ui.model.catalog.value!!.songs.take(1).map { it.id })
            graph.settings.change { it.copy(kept = it.kept + made, loved = it.loved + made) }
            graph.sync.soon()
        }
        ui.waitUntil("the lists know its new id", 30_000) {
            val id = store.settled(made)
            val choices = graph.settings.choices.value
            id != made && id in choices.kept && id in choices.loved && made !in choices.kept + choices.loved
        }
        ui.runOnUiThread {
            graph.settings.change { it.copy(kept = it.kept - store.settled(made), loved = it.loved - store.settled(made)) }
            store.deletePlaylist(made)
        }
    }
}
