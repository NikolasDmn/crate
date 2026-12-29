package crate.app

import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import crate.app.data.PhoneCopy
import crate.app.data.Recent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import androidx.media3.common.Player
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Runs last, signed in to Navidrome: a second server beside it, each with its own library, queue and downloads. */
@RunWith(AndroidJUnit4::class)
class ServersTest {
    @get:Rule
    val ui = createAndroidComposeRule<MainActivity>()

    private fun settings(row: String) {
        ui.tapTab("Home")
        ui.tapButton("Settings")
        ui.waitFor(hasScrollAction())
        ui.onAllNodes(hasScrollAction()).onFirst().performScrollToNode(hasText(row, substring = true))
    }

    private fun playing(title: String) = ui.waitUntil("$title plays", 30_000) {
        ui.model.player.now.value?.let { it.isPlaying && it.song.title == title } == true
    }

    private fun done(ids: Collection<String>) = ui.model.graph.downloads.copies.value.let { copies ->
        ids.all { copies[it]?.state == PhoneCopy.State.DONE }
    }

    private fun repeat(mode: Int) = ui.waitUntil("repeat mode $mode", 10_000) {
        (ui.model.player.now.value?.repeat == mode).also {
            if (!it) ui.runOnUiThread { ui.model.player.repeat() }
            Thread.sleep(500)
        }
    }

    @Test
    fun twoServersSideBySide() = ui.explaining {
        ui.waitFor(hasTestTag("tab-Home"), 30_000)
        val graph = ui.model.graph
        ui.waitUntil("the first library", 30_000) { ui.model.catalog.value?.albums?.isNotEmpty() == true }
        val first = ui.model.catalog.value!!
        val tide = first.albums.first { it.name == "Low Tide" }
        ui.runOnUiThread { ui.model.playAlbum(tide, first.songsOf(tide), 1) }
        playing("Song 2")
        // The songs are short: without this the next one starts while the form is filled in.
        repeat(Player.REPEAT_MODE_ONE)
        ui.waitUntil("downloads were read", 20_000) { graph.downloads.used.value > 0 }
        val copies = graph.downloads.copies.value.keys
        val firstKey = graph.accountKey

        settings("Add a server")
        ui.tapText("Add a server")
        ui.waitFor(hasContentDescription("Server address"))
        ui.onNodeWithContentDescription("Server address").performTextInput("http://10.0.2.2:8096")
        ui.onNodeWithContentDescription("Name").performTextInput("tester")
        ui.onNodeWithContentDescription("Password").performTextInput("tester-password")
        ui.shot("20-add-a-server")
        ui.onNodeWithTag("sign-in").performScrollTo().performClick()
        ui.waitUntil("the second library", 60_000) {
            graph.accountKey != firstKey && ui.model.catalog.value?.songs?.isNotEmpty() == true
        }
        ui.waitFor(hasText("Recently added"), 20_000)
        assertEquals("http://10.0.2.2:8096", graph.session.value!!.baseUrl.trimEnd('/'))
        ui.waitUntil("the first server's queue is put away", 15_000) { ui.model.player.queue.value.entries.isEmpty() }
        assertTrue(graph.downloads.copies.value.isEmpty())
        assertTrue(graph.settings.choices.value.recent.isEmpty())

        val second = ui.model.catalog.value!!
        val moons = second.albums.first { it.name == "Paper Moons" }
        val songs = second.songsOf(moons)
        ui.runOnUiThread { ui.model.playAlbum(moons, songs) }
        playing("Song 1")
        ui.waitUntil("sound from the second server", 20_000) {
            var at = 0L
            ui.runOnUiThread { at = ui.model.player.positionMs }
            at > 1_500
        }
        settings("Add a server")
        ui.waitFor(hasText("tester at 10.0.2.2:4533", substring = true))
        ui.shot("21-servers")

        // Back to the first while the second one's album is still downloading.
        ui.runOnUiThread { graph.downloads.download(songs) }
        ui.tap(hasText("tester at 10.0.2.2:4533", substring = true))
        ui.waitUntil("the first one's queue", 20_000) { ui.model.player.now.value?.song?.id == first.songsOf(tide)[1].id }
        assertEquals(firstKey, graph.accountKey)
        assertEquals(3, ui.model.player.queue.value.entries.size)
        assertFalse("switching must not start music", ui.model.player.now.value!!.isPlaying)
        assertEquals(copies, graph.downloads.copies.value.keys)
        assertEquals(Recent(Recent.Kind.ALBUM, tide.id), graph.settings.choices.value.recent.first())
        val only = graph.downloads.copies.value.values.filter { it.state == PhoneCopy.State.DONE }.sumOf { it.song.sizeBytes }
        ui.waitUntil("the second one's downloads finish in the background", 60_000) {
            graph.downloads.used.value == only + songs.sumOf { it.sizeBytes }
        }

        ui.runOnUiThread { ui.model.switchTo(graph.accounts.value.last()) }
        ui.waitUntil("its copies are there", 15_000) { done(songs.map { it.id }) }
        ui.waitUntil("and its queue", 15_000) { ui.model.player.now.value?.song?.id == songs[0].id }

        // Signing out takes only this server's things along.
        settings("Sign out")
        ui.tapText("Sign out")
        ui.tap(hasText("Sign out") and hasTestTag("confirm-yes"))
        ui.waitUntil("back on the first server", 20_000) { graph.accountKey == firstKey && graph.accounts.value.size == 1 }
        ui.waitUntil("only the second one's copies are gone", 30_000) { graph.downloads.used.value == only }
        assertEquals(copies, graph.downloads.copies.value.keys)
        ui.waitUntil("its queue is still there", 15_000) { ui.model.player.now.value?.song?.id == first.songsOf(tide)[1].id }
        ui.runOnUiThread { ui.model.player.toggle() }
        playing("Song 2")
        ui.runOnUiThread { ui.model.player.toggle() }
        repeat(Player.REPEAT_MODE_OFF)
    }
}
