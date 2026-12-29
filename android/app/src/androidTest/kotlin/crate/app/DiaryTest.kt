package crate.app

import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.media3.common.Player
import androidx.test.ext.junit.runners.AndroidJUnit4
import crate.app.data.Diaries
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.net.URL

/** Plays sent to the stand-in for ListenBrainz in testservers/crate_server.py. */
@RunWith(AndroidJUnit4::class)
class DiaryTest {
    @get:Rule
    val ui = createAndroidComposeRule<MainActivity>()

    private fun arrived() = JSONArray(URL("http://10.0.2.2:8124/test/listens").readText())
        .let { all -> (0 until all.length()).map { all.getJSONObject(it) } }

    private fun titles() = arrived().map { it.getJSONObject("track_metadata").getString("track_name") }

    private fun type(field: String, text: String) {
        ui.onNodeWithContentDescription(field).performScrollTo()
        ui.onNodeWithContentDescription(field).performTextClearance()
        ui.onNodeWithContentDescription(field).performTextInput(text)
    }

    @Test
    fun playsAreSentAndWaitForABusyServer() = ui.explaining {
        ui.waitFor(hasTestTag("tab-Home"), 30_000)
        val diaries = ui.model.graph.diaries
        ui.waitUntil("the library", 30_000) { ui.model.catalog.value?.albums?.isNotEmpty() == true }
        assertTrue(diaries.connected.value.isEmpty())

        ui.findSetting("Share what you play")
        ui.tapText("Share what you play")
        ui.waitFor(hasContentDescription("ListenBrainz token"))
        ui.shot("26-share-plays")
        type("ListenBrainz token", "wrong")
        type("Another address", "http://10.0.2.2:8124/test/listenbrainz")
        ui.onNodeWithTag("Connect ListenBrainz").performScrollTo().performClick()
        ui.waitFor(hasText("didn’t accept that token", substring = true))
        type("ListenBrainz token", "tester-token")
        ui.onNodeWithTag("Connect ListenBrainz").performScrollTo().performClick()
        ui.waitFor(hasText("Connected as tester"))

        val waiting = { diaries.connected.value.getValue(Diaries.Kind.LISTENBRAINZ).waiting.map { it.title } }
        URL("http://10.0.2.2:8124/test/busy?on=true").readText()
        val catalog = ui.model.catalog.value!!
        val tide = catalog.albums.first { it.name == "Low Tide" }
        val songs = catalog.songsOf(tide)
        assertEquals("repeat was switched off before the app was stopped", Player.REPEAT_MODE_OFF, ui.model.player.now.value!!.repeat)
        val before = System.currentTimeMillis() / 1000
        ui.runOnUiThread { ui.model.playAlbum(tide, songs) }
        ui.waitUntil("the first play waits", 60_000) { waiting() == listOf("Song 1") }
        Thread.sleep(2_000)
        assertEquals(emptyList<String>(), titles())
        ui.shot("27-plays-waiting")

        URL("http://10.0.2.2:8124/test/busy?on=false").readText()
        // The songs are three seconds long, so the third may have been played by now too.
        ui.waitUntil("both arrive after the second", 90_000) { titles().take(2) == listOf("Song 1", "Song 2") && waiting().isEmpty() }
        ui.runOnUiThread { ui.model.player.toggle() }
        val at = arrived().map { it.getLong("listened_at") }
        assertTrue("started at $at, test at $before", at[0] in before - 2..before + 15 && at[1] > at[0])

        ui.tapText("Connected as tester")
        ui.tap(hasTestTag("confirm-yes"))
        ui.waitFor(hasContentDescription("ListenBrainz token"))
        assertTrue(diaries.connected.value.isEmpty())
    }
}
