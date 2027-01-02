package crate.app

import android.app.NotificationManager
import android.content.Intent
import crate.app.play.GuestService
import android.net.Uri
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.net.HttpURLConnection
import java.net.URL

/** Runs signed in: the optional crate server from testservers/crate_server.py, from first link to disconnecting. */
@RunWith(AndroidJUnit4::class)
class ExtrasTest {
    @get:Rule
    val ui = createAndroidComposeRule<MainActivity>()

    @Test
    fun connectSearchPlayAndKeep() = ui.explaining {
        ui.waitFor(hasTestTag("tab-Search"), 30_000)
        ui.tapTab("Search")
        ui.onNodeWithContentDescription("Search your music").performTextInput("lantern")
        ui.waitFor(hasText("No results for", substring = true))
        Thread.sleep(2_000)
        assertFalse("no trace of YouTube without a crate server", ui.shown(hasText("YouTube", substring = true)))

        val code = URL("http://10.0.2.2:8124/test/code").readText()
        val link = Uri.parse("crate://connect").buildUpon()
            .appendQueryParameter("server", "http://10.0.2.2:8124").appendQueryParameter("code", code).build()
        ui.runOnUiThread { ui.activity.startActivity(Intent(Intent.ACTION_VIEW, link).setPackage(ui.activity.packageName)) }
        ui.waitFor(hasTestTag("connect-crate"))
        ui.tap(hasTestTag("connect-crate"))
        ui.waitFor(hasText("YouTube is on", substring = true), 20_000)

        // Again without a code: the account on the music server is enough.
        ui.runOnUiThread { ui.model.graph.crate.disconnect() }
        ui.waitFor(hasTestTag("connect-crate"))
        assertFalse("no code is asked for", ui.shown(hasContentDescription("Code")))
        ui.onNodeWithContentDescription("Crate address").performTextInput("http://10.0.2.2:8124")
        ui.shot("18-crate-server")
        ui.tap(hasTestTag("connect-crate"))
        ui.waitFor(hasText("YouTube is on", substring = true), 20_000)

        ui.tapTab("Search")
        ui.waitFor(hasText("lantern two"), 20_000)
        ui.shot("19-youtube")
        ui.tapText("lantern two")
        ui.waitUntil("a song from YouTube plays", 60_000) {
            ui.model.player.now.value?.let { it.isPlaying && it.song.title == "lantern two" } == true
        }
        ui.tapButton("More for lantern two")
        ui.tapText("Add to playlist")
        ui.tapText("Night drive")
        ui.waitUntil("the song on the server's playlist", 90_000) { onServer("Night drive")?.last() == "lantern two" }
        ui.waitUntil("the song in the library", 30_000) {
            ui.model.catalog.value!!.songs.any { it.title == "lantern two" } && ui.model.graph.crate.tasks.value.isEmpty()
        }

        // A guest scans the code, looks for a song and puts it on the queue, with a browser and nothing else.
        ui.runOnUiThread { ui.model.playerOpen = true; ui.model.queueOpen = true }
        ui.tapButton("Let guests add songs")
        ui.tapText("Start")
        ui.waitFor(hasText("Scan to add songs"), 20_000)
        ui.shot("40-guests")
        // It goes on answering while the app is out of sight, and says so.
        val notices = ui.activity.getSystemService(NotificationManager::class.java)
        fun told() = notices.activeNotifications.any { it.notification.channelId == GuestService.CHANNEL }
        ui.waitUntil("the notification", 10_000) { told() }
        val page = ui.model.graph.guests.open.value!!.page
        val wanted = ui.model.catalog.value!!.songs.first { it.title != "lantern two" }
        // A song that would have come later anyway moves up when a guest asks for it.
        val others = ui.model.catalog.value!!.songs.filter { it.id != wanted.id }.take(3)
        ui.runOnUiThread { ui.model.player.play(listOf(others[0], others[1], wanted, others[2]), 0, "test") }
        ui.waitUntil("four are queued", 20_000) { ui.model.player.queue.value.entries.size == 4 }
        ui.runOnUiThread { ui.model.player.toggle() }
        val shown = URL("$page?q=${Uri.encode(wanted.title)}").readText()
        assertTrue("the guest sees the song: $shown", wanted.title in shown)
        val adding = URL(page).openConnection() as HttpURLConnection
        adding.doOutput = true
        adding.outputStream.use { it.write("id=${Uri.encode(wanted.id)}&q=".toByteArray()) }
        val said = adding.inputStream.bufferedReader().readText()
        assertTrue("the guest is told: $said", "Added to the queue" in said)
        ui.waitFor(hasText("1 song added"))
        ui.runOnUiThread { ui.model.playerOpen = true; ui.model.queueOpen = true }
        ui.waitFor(hasText("Added by guests"))
        assertEquals(listOf(wanted, others[1], others[2]).map { it.id }, ui.model.player.queue.value.upcoming.map { it.song.id })
        ui.shot("41-added-by-guests")
        ui.runOnUiThread { ui.model.player.clearUpcoming() } // or the song comes along to the next queue
        ui.runOnUiThread { ui.model.queueOpen = false; ui.model.playerOpen = false }
        ui.tapText("Stop")
        ui.waitFor(hasText("Start"))
        ui.waitUntil("the notification is gone", 10_000) { !told() }

        // The same from crate's own web page, picked by whoever owns this phone. The queue has run out by now,
        // so the music goes on with it.
        ui.runOnUiThread { ui.model.player.resume() }
        ui.waitUntil("it plays again", 15_000) { ui.model.player.now.value?.isPlaying == true }
        ui.runOnUiThread { ui.model.player.seek(ui.model.player.now.value!!.durationMs - 500) }
        ui.waitUntil("the queue has run out", 15_000) {
            ui.model.player.queue.value.upcoming.isEmpty() && ui.model.player.now.value?.let { !it.isPlaying && !it.isLoading } == true
        }
        val picking = URL("http://10.0.2.2:8124/listen/api/queue").openConnection() as HttpURLConnection
        picking.doOutput = true
        picking.setRequestProperty("Content-Type", "application/json")
        picking.outputStream.use { it.write("""{"item_id":"${wanted.id}"}""".toByteArray()) }
        assertEquals(200, picking.responseCode)
        ui.waitUntil("the song from the web page plays", 15_000) {
            ui.model.player.now.value?.let { it.isPlaying && it.entry.song.id == wanted.id && it.entry.added && !it.entry.byGuest } == true
        }
        ui.runOnUiThread { ui.model.player.clearUpcoming() }

        // A song from YouTube that is played a lot by now. Asking for its FLAC ends at the stand-in for Lidarr.
        URL("http://10.0.2.2:8124/test/upgrade?video=video000002").readText()
        ui.findSetting(SettingsPart.CONNECTIONS, "FLAC upgrades")
        ui.tapText("FLAC upgrades")
        ui.waitFor(hasText("Get FLAC"), 20_000)
        ui.shot("28-upgrades")
        ui.tapButton("Not now, lantern two")
        ui.waitFor(hasText("Nothing to upgrade", substring = true))
        ui.tapText("Undo")
        ui.tapText("Get FLAC")
        ui.waitFor(hasText("Yes, get it"), 30_000)
        ui.shot("29-upgrade-question")
        ui.tapText("Yes, get it")
        ui.waitFor(hasText("now a FLAC", substring = true), 30_000)
        ui.tapTab("Search")

        ui.runOnUiThread { ui.model.graph.crate.disconnect() }
        ui.onNodeWithContentDescription("Search your music").performTextClearance()
        ui.onNodeWithContentDescription("Search your music").performTextInput("lantern")
        ui.waitFor(hasText("lantern two"))
        Thread.sleep(1_500)
        assertFalse(ui.shown(hasText("YouTube", substring = true)))
        // Leaves nothing for the next test: once the queue has run out, the button would start it over.
        ui.runOnUiThread {
            if (ui.model.player.now.value?.isPlaying == true) ui.model.player.toggle()
            ui.model.player.clearUpcoming()
        }
    }
}
