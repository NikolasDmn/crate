package crate.app

import androidx.compose.ui.test.ComposeTimeoutException
import android.os.PowerManager
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import androidx.media3.common.Player
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import androidx.test.ext.junit.runners.AndroidJUnit4
import crate.app.play.PlaybackService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.net.URL
import java.nio.ByteBuffer

/**
 * One evening of listening, against the server from testservers/start.py on the host:
 * a gapless album with the screen off, playlists, the queue, then no connection at all.
 *
 * "Continuous" is one signal cut into three files. The samples the player sends
 * to the audio output must be that signal, with nothing added or missing.
 */
@RunWith(AndroidJUnit4::class)
class ListeningTest {
    private val ear = Ear()
    private val ui = createAndroidComposeRule<MainActivity>()

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(object : ExternalResource() {
        override fun before() {
            PlaybackService.probe = ear
            shell("pm grant ${instrumentation.targetContext.packageName} android.permission.POST_NOTIFICATIONS")
        }

        override fun after() {
            shell("svc wifi enable")
            shell("svc data enable")
        }
    }).around(ui)

    @Test
    fun listen() {
        val original = URL("http://10.0.2.2:8000/continuous.pcm").readBytes()

        ui.shot("01-sign-in")
        ui.onNodeWithContentDescription("Server address").performTextInput("http://10.0.2.2:4533")
        ui.onNodeWithContentDescription("Name").performTextInput("tester")
        ui.onNodeWithContentDescription("Password").performTextInput("tester-password")
        ui.onNodeWithTag("sign-in").performClick()
        ui.waitFor(hasText("Recently added"), 60_000)

        ui.explaining {
            gapless(original)
            playlists()
            queue()
            offline(original)
        }
    }

    private fun gapless(original: ByteArray) {
        ui.tapTab("Library")
        ui.tapText("Albums")
        ui.waitFor(hasText("Low Tide"))
        ui.shot("02-albums")
        // Another order is picked from a list, and by name is put back for what follows.
        ui.tapText("By name")
        ui.shot("02-orders")
        ui.tapText("Newest first")
        ui.waitFor(hasText("Newest first"))
        ui.tapText("Newest first")
        ui.tapText("By name")
        ui.waitFor(hasText("By name"))
        ui.tapButton("Show as a list")
        ui.waitFor(hasText("Low Tide"))
        ui.shot("02-albums-list")
        ui.tapButton("Show covers")
        ui.tapText("Continuous")
        ui.waitFor(hasText("Part 3"))
        val before = playsOnServer() // the core tests may have played one of these songs
        ui.tapButton("Play album")
        ui.waitUntil(20_000) { ear.isPlaying }
        ui.shot("03-album")
        ui.tap(hasTestTag("mini-player"))
        ui.waitFor(hasContentDescription("Close player"))
        ui.shot("04-player")
        ui.tapButton("Lyrics")
        ui.waitFor(hasText("A steady tone"))
        ui.shot("05-lyrics")
        ui.tapButton("Close lyrics")

        shell("input keyevent KEYCODE_SLEEP")
        Thread.sleep(1_500)
        assertFalse("the screen must be off", interactive())
        ear.waitForEnd()
        assertFalse("the screen must have stayed off", interactive())
        ear.check(original)

        shell("input keyevent KEYCODE_WAKEUP")
        shell("wm dismiss-keyguard")
        Thread.sleep(2_000)
        ui.tapButton("Close player")
        // All three songs were heard to the end, so the server counts three plays.
        ui.waitUntil("plays on the server", 40_000) { playsOnServer() == before + 3 }
    }

    private fun playsOnServer() = ask("search3", "&query=Continuous&songCount=0&artistCount=0")
        .getJSONObject("searchResult3").getJSONArray("album").getJSONObject(0).optInt("playCount")

    private fun playlists() {
        ui.tapButton("More for Part 2")
        ui.waitFor(hasText("Play next"))
        ui.shot("06-song-menu")
        ui.tapText("Add to playlist")
        ui.tapText("New playlist")
        ui.waitFor(hasContentDescription("Name"))
        ui.onNodeWithContentDescription("Name").performTextInput("Night drive")
        ui.tapText("Create")
        ui.waitUntil("the playlist on the server", 30_000) { onServer("Night drive") == listOf("Part 2") }

        ui.tapButton("Add album to playlist")
        ui.tapText("Night drive")
        ui.waitUntil("four songs on the server", 40_000) { onServer("Night drive") == listOf("Part 2", "Part 1", "Part 2", "Part 3") }
        ui.tapTab("Library")
        ui.tapText("Playlists")
        ui.tapText("Night drive")
        ui.waitFor(hasText("4 songs", substring = true))
        ui.tapButton("Add to favourite playlists")
        ui.waitFor(hasContentDescription("Remove from favourite playlists"))
        ui.shot("07-playlist")

        // Drag the last song to the top.
        ui.tapButton("Change the order")
        ui.waitFor(hasContentDescription("Move Part 3"))
        ui.onNodeWithContentDescription("Move Part 3").performTouchInput {
            down(center)
            repeat(24) { moveBy(Offset(0f, -62.dp.toPx() * 3.2f / 24)); advanceEventTime(16) }
            up()
        }
        ui.shot("08-reorder")
        ui.tapText("Done")
        val moved = listOf("Part 3", "Part 2", "Part 1", "Part 2")
        // This step has failed now and then: say which order did arrive, to tell a missed drag from a missed upload.
        try {
            ui.waitUntil("the new order on the server", 40_000) { onServer("Night drive") == moved }
        } catch (e: ComposeTimeoutException) {
            throw AssertionError("the server has ${onServer("Night drive")}, not $moved", e)
        }
        ui.tapText("Undo")
        ui.waitUntil("the old order on the server", 40_000) { onServer("Night drive") == listOf("Part 2", "Part 1", "Part 2", "Part 3") }

        ui.tapText("Download")
        ui.waitFor(hasText("Downloaded"), 60_000)
        ui.tapButton("Back")
    }

    private fun queue() {
        ui.tapText("Songs")
        ui.waitFor(hasText("Part 1"))
        ui.shot("09-songs")
        ui.tapTab("Search")
        ui.onNodeWithContentDescription("Search your music").performTextInput("paper")
        ui.waitFor(hasText("Paper Moons"))
        ui.shot("10-search")
        ui.tapText("Paper Moons")
        ui.tapButton("Play album")
        ui.waitUntil(20_000) { ear.isPlaying }
        ui.runOnUiThread { ui.model.player.toggle() } // the songs are shorter than the steps below
        ui.waitUntil(10_000) { !ear.isPlaying }
        ui.tapTab("Library")
        ui.tapText("Albums")
        ui.tapText("Field Notes")
        ui.tapButton("More for Song 3")
        ui.tapText("Add to queue")
        ui.tap(hasTestTag("mini-player"))
        ui.tapButton("Queue")
        ui.waitFor(hasText("Added by you"))
        ui.shot("11-queue")
        assertEquals(listOf("Song 1", "Song 3", "Song 2", "Song 3"), titles())
        ui.tapButton("Close queue")
        ui.tapButton("Close player")

        // A queue far larger than what fits in one message between the app and its player.
        val began = System.currentTimeMillis()
        ui.runOnUiThread {
            ui.model.player.clearUpcoming() // what was added by hand would come along
            val songs = ui.model.catalog.value!!.songs
            ui.model.player.play(List(3_000) { songs[it % songs.size] }, 1_500, "Everything")
        }
        ui.waitUntil(20_000) { ear.isPlaying }
        val heard = System.currentTimeMillis() - began
        ui.waitUntil("the long queue", 40_000) { ui.model.player.queue.value.entries.size == 3_000 }
        android.util.Log.i("crate-test", "QUEUE of 3000: playing after $heard ms, shown after ${System.currentTimeMillis() - began} ms")
        ui.runOnUiThread { ui.model.player.toggle() }
        ui.waitUntil(10_000) { !ear.isPlaying }
        val at = ui.model.player.queue.value.index
        assertTrue("plays from the chosen song on, was at $at", at in 1_500..1_510)
        ui.runOnUiThread { ui.model.player.shuffle() }
        ui.waitUntil("shuffled", 40_000) { ui.model.player.queue.value.let { it.index == 0 && it.entries.size == 3_000 } }
        ui.runOnUiThread { ui.model.player.shuffle() }
        ui.waitUntil("back in order", 40_000) { ui.model.player.queue.value.let { it.index == at && it.entries.size == 3_000 } }
        assertEquals(List(3_000) { it.toDouble() }, ui.model.player.queue.value.entries.map { it.place })
        // Bluetooth copies the list at every change and runs out of memory over one like this.
        val shared = shell("dumpsys media_session").lines().filter { "size=" in it }
        android.util.Log.i("crate-test", "SHARED QUEUE ${shared.joinToString { it.trim() }}")
        assertFalse("$shared", shared.any { "size=3000" in it })
    }

    private fun offline(original: ByteArray) {
        ui.tapTab("Home")
        ui.tapButton("Downloads")
        ui.waitFor(hasText("Download automatically"))
        ui.shot("12-downloads")
        ui.tapTab("Home")
        ui.waitFor(hasText("Continue listening"))
        ui.waitFor(hasText("Favourite playlists"))
        ui.shot("13-home")
        // Down to the end, where all of the mixes are in view. A row that is half hidden can't be tapped in a test.
        repeat(2) { ui.onAllNodes(hasScrollAction()).onFirst().performTouchInput { swipeUp() } }
        ui.shot("30-home-more")
        ui.tapText("Most played")
        ui.waitFor(hasContentDescription("Play most played"))
        ui.shot("31-mix")
        ui.tapButton("Back")
        // The page comes back where it was left. What says the server is gone is at its top.
        ui.onAllNodes(hasScrollAction()).onFirst().performScrollToIndex(0)

        shell("svc wifi disable")
        shell("svc data disable")
        Thread.sleep(3_000)
        ui.activityRule.scenario.recreate()
        ui.waitFor(hasText("Offline", substring = true), 40_000)
        ui.shot("14-offline")
        ui.tapTab("Library")
        ui.tapText("Albums")
        ui.tapText("On this phone")
        ui.waitUntil(5_000) { !ui.shown(hasText("Field Notes")) }
        ui.tapText("Continuous")
        ui.waitFor(hasText("Downloaded"))
        ear.clear()
        ui.tapButton("Play album")
        ui.waitUntil(10_000) { ear.isPlaying }
        ear.waitForEnd()
        ear.check(original)

        // Made without a connection, sent once there is one.
        ui.tapButton("More for Part 1")
        ui.tapText("Add to playlist")
        ui.tapText("Night drive")
        shell("svc wifi enable")
        shell("svc data enable")
        Thread.sleep(8_000)
        ui.activityRule.scenario.recreate()
        ui.waitUntil("the offline change on the server", 60_000) { onServer("Night drive")?.size == 5 }

        // What ResumeTest expects to find after the app was killed.
        ui.tapTab("Library")
        ui.tapText("Playlists")
        ui.tapText("Night drive")
        ui.tapButton("Play playlist")
        ear.clear()
        ui.waitUntil(10_000) { ear.isPlaying }
        ui.runOnUiThread { ui.model.player.next() }
        Thread.sleep(4_000)
        ui.runOnUiThread { ui.model.player.toggle() }
        Thread.sleep(1_500)
    }

    private fun titles() = ui.model.player.queue.value.entries.map { it.song.title }

    private fun interactive() =
        instrumentation.targetContext.getSystemService(PowerManager::class.java).isInteractive

    /** Hears what the player sends to the phone's audio output. */
    private inner class Ear : PlaybackService.Probe, TeeAudioProcessor.AudioBufferSink {
        private val heard = ByteArrayOutputStream()
        private lateinit var player: ExoPlayer

        @Volatile var isPlaying = false
        @Volatile private var ended = false
        @Volatile private var outputs = 0
        @Volatile private var underruns = 0
        @Volatile private var error: String? = null

        override val processors: Array<AudioProcessor> = arrayOf(TeeAudioProcessor(this))

        override fun onPlayer(player: ExoPlayer) {
            this.player = player
            player.addAnalyticsListener(object : AnalyticsListener {
                override fun onIsPlayingChanged(time: AnalyticsListener.EventTime, playing: Boolean) {
                    isPlaying = playing
                }

                override fun onPlaybackStateChanged(time: AnalyticsListener.EventTime, state: Int) {
                    ended = state == Player.STATE_ENDED
                }

                override fun onPlayerError(time: AnalyticsListener.EventTime, problem: androidx.media3.common.PlaybackException) {
                    error = "$problem, ${problem.cause}"
                }

                override fun onAudioTrackInitialized(time: AnalyticsListener.EventTime, config: AudioSink.AudioTrackConfig) {
                    outputs++
                }

                override fun onAudioUnderrun(time: AnalyticsListener.EventTime, size: Int, sizeMs: Long, sinceMs: Long) {
                    underruns++
                }
            })
        }

        override fun flush(sampleRateHz: Int, channelCount: Int, encoding: Int) = Unit

        override fun handleBuffer(buffer: ByteBuffer) = synchronized(heard) {
            val bytes = ByteArray(buffer.remaining())
            buffer.get(bytes)
            heard.write(bytes)
        }

        fun clear() = synchronized(heard) {
            heard.reset()
            ended = false
            outputs = 0
            underruns = 0
        }

        fun waitForEnd() {
            val limit = System.currentTimeMillis() + 90_000
            while (!ended && error == null && System.currentTimeMillis() < limit) Thread.sleep(200)
            assertEquals("no playback error", null, error)
            assertEquals("the album must reach its end", true, ended)
        }

        fun check(original: ByteArray) {
            val bytes = synchronized(heard) { heard.toByteArray() }
            val first = bytes.indices.firstOrNull { it >= original.size || bytes[it] != original[it] }
            android.util.Log.i(
                "crate-test",
                "GAPLESS heard=${bytes.size} original=${original.size} firstDifference=$first outputs=$outputs underruns=$underruns",
            )
            assertEquals("samples heard", original.size, bytes.size)
            assertEquals("first sample that differs", null, first)
            assertEquals("one audio output for the whole album", 1, outputs)
        }
    }
}
