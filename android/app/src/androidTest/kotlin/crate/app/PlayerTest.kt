package crate.app

import android.content.ComponentName
import android.os.Bundle
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.media3.common.Player
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.ext.junit.runners.AndroidJUnit4
import crate.app.play.Crossfader
import crate.app.play.PlaybackService
import crate.app.play.Sleep
import crate.app.play.SleepTimer
import crate.core.Crossfade
import crate.core.Song
import crate.core.Tone
import crate.core.Waveform
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The playing screen, and how a song sounds, starts and stops. */
@RunWith(AndroidJUnit4::class)
class PlayerTest {
    @get:Rule
    val ui = createAndroidComposeRule<MainActivity>()

    private val graph get() = ui.model.graph

    @Test
    fun theSeekBarShowsTheSong() {
        ui.waitFor(hasTestTag("tab-Home"), 30_000)
        ui.waitUntil("the library", 60_000) { ui.model.catalog.value?.songs.orEmpty().size > 8 }
        val all = ui.model.catalog.value!!
        val album = all.albums.first { it.name == "Night Bus Home" }
        ui.runOnUiThread {
            ui.model.playAlbum(album, all.songsOf(album))
            ui.model.playerOpen = true
        }
        val song = all.songsOf(album).first()
        var wave: Waveform? = null
        val began = System.currentTimeMillis()
        ui.waitUntil("measured", 30_000) { runBlocking { graph.waveforms.of(song) }.also { wave = it } != null }
        android.util.Log.i("crate-test", "WAVEFORM after ${System.currentTimeMillis() - began} ms: ${wave!!.fit(24).joinToString { "%.2f".format(it) }}")
        val bars = wave!!.bars
        val start = bars.take(20).average()
        val middle = bars.slice(80..130).average()
        assertTrue("quiet at first, was $start then $middle", start < middle / 2)
        ui.waitUntil("the middle", 15_000) { var at = 0L; ui.runOnUiThread { at = ui.model.player.positionMs }; at in 2_500..5_500 }
        ui.runOnUiThread { ui.model.player.toggle() }
        ui.shot("32-waveform")
        ui.runOnUiThread { ui.model.playerOpen = false }
    }

    @Test
    fun lyricsStayWhereTheyWereScrolled() {
        ui.waitFor(hasTestTag("tab-Home"), 30_000)
        ui.waitUntil("the library", 60_000) { ui.model.catalog.value?.songs.orEmpty().size > 8 }
        val song = ui.model.catalog.value!!.songs.first { it.album == "Night Bus Home" && it.track == 2 }
        val player = ui.model.player
        fun seen(line: String) = ui.onAllNodes(hasText(line)).fetchSemanticsNodes().isNotEmpty()
        ui.runOnUiThread { player.play(listOf(song), 0, "test"); ui.model.playerOpen = true; ui.model.lyricsOpen = true }
        ui.waitUntil("it plays", 20_000) { player.now.value.let { it?.song?.id == song.id && it.isPlaying } }
        // Over and over, so that there is always a line to follow.
        ui.runOnUiThread { player.repeat(); player.repeat() }
        ui.waitUntil("on repeat", 10_000) { player.now.value?.repeat == Player.REPEAT_MODE_ONE }
        try {
            ui.waitFor(hasText("Passing stop", substring = true), 20_000)
            repeat(4) { if (!seen("Passing stop 40")) ui.onNode(hasScrollToIndexAction()).performTouchInput { swipeUp() } }
            assertTrue("at the end", seen("Passing stop 40"))
            // Several lines go by meanwhile.
            val until = System.currentTimeMillis() + 2_500
            while (System.currentTimeMillis() < until) {
                assertTrue("left alone", seen("Passing stop 40"))
                Thread.sleep(200)
            }
            ui.waitUntil("following again", 20_000) { seen("Passing stop 1") }
        } finally {
            ui.runOnUiThread { player.repeat(); player.toggle(); ui.model.lyricsOpen = false; ui.model.playerOpen = false }
        }
    }

    /** The test songs have no loudness tags. This one is louder than tagged songs are brought to. */
    @Test
    fun aLoudSongWithoutATagIsTurnedDown() {
        ui.waitFor(hasTestTag("tab-Home"), 30_000)
        ui.waitUntil("the library", 60_000) { ui.model.catalog.value?.songs.orEmpty().size > 8 }
        // The first song of each album is the same recording. Together they last long enough to watch.
        val songs = ui.model.catalog.value!!.songs.filter { it.track == 1 && it.album != "Continuous" }
        val song = songs.first()
        val context = ui.activity
        val built = MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync()
        ui.waitUntil("connected", 20_000) { built.isDone }
        val controller = built.get()
        fun volume(): Float {
            var now = 1f
            ui.runOnUiThread { now = controller.volume }
            return now
        }
        ui.runOnUiThread {
            graph.settings.change { it.copy(evenVolume = true, level = 0) }
            ui.model.player.play(songs, 0, "test")
        }
        try {
            var gain: Float? = null
            ui.waitUntil("measured", 30_000) { runBlocking { graph.waveforms.gainOf(song) }.also { gain = it } != null }
            android.util.Log.i("crate-test", "GAIN $gain")
            assertTrue("a loud song, was $gain", gain!! < -3f)
            val wanted = Math.pow(10.0, gain!! / 20.0).toFloat()
            ui.waitUntil("turned down", 30_000) { volume() in wanted - 0.02f..wanted + 0.02f }
            // An album in order is turned down as one: the next song doesn't change the level.
            val all = ui.model.catalog.value!!
            val album = all.songsOf(all.albums.first { it.name == "Low Tide" })
            ui.runOnUiThread { ui.model.player.play(album, 0, "Low Tide") }
            ui.waitUntil("the album turned down", 40_000) { ui.model.player.now.value?.song?.albumId == album[0].albumId && volume() < 0.7f }
            fun levelOf(at: Int): Float {
                ui.runOnUiThread { ui.model.player.run { jumpTo(queue.value.entries[at]) } }
                ui.waitUntil("song ${at + 1}", 20_000) { ui.model.player.now.value.let { it?.song?.id == album[at].id && it.isPlaying } }
                Thread.sleep(500)
                return volume()
            }
            val second = levelOf(1)
            assertTrue("turned down too, was $second", second < 0.7f)
            assertEquals(second, levelOf(2), 0.01f)
            ui.runOnUiThread { graph.settings.change { it.copy(evenVolume = false) } }
            ui.waitUntil("as it was made", 10_000) { volume() > 0.98f }
        } finally {
            ui.runOnUiThread {
                graph.settings.change { it.copy(evenVolume = true) }
                controller.pause()
                controller.release()
            }
        }
    }

    @Test
    fun tappingTheCoverTwiceJumpsWithinTheSong() {
        ui.waitFor(hasTestTag("tab-Home"), 30_000)
        ui.waitUntil("the library", 60_000) { ui.model.catalog.value?.songs.orEmpty().size > 8 }
        val long = ui.model.catalog.value!!.songs.first { it.album == "Continuous" && it.durationMs >= 7_000 }
        fun position(): Long {
            var at = -1L
            ui.runOnUiThread { at = ui.model.player.positionMs }
            return at
        }
        ui.runOnUiThread { ui.model.player.play(listOf(long), 0, "test") }
        ui.waitUntil("it plays", 20_000) { ui.model.player.now.value?.let { it.song.id == long.id && it.isPlaying } == true }
        ui.runOnUiThread { ui.model.player.toggle() }
        ui.waitUntil("paused", 10_000) { ui.model.player.now.value?.isPlaying == false }
        ui.runOnUiThread { ui.model.player.seek(5_000) }
        ui.waitUntil("in the middle", 10_000) { position() >= 4_000 }
        ui.runOnUiThread { ui.model.playerOpen = true }
        ui.waitFor(hasTestTag("player-cover"), 10_000)
        ui.onNodeWithTag("player-cover").performTouchInput { doubleClick(centerLeft + Offset(width / 5f, 0f)) }
        ui.waitUntil("back to the start", 10_000) { position() == 0L }
        ui.onNodeWithTag("player-cover").performTouchInput { doubleClick(centerRight - Offset(width / 5f, 0f)) }
        ui.waitUntil("on to the end", 10_000) { position() > 5_000 }
    }

    @Test
    fun theEndTimeCanCountDown() {
        ui.waitFor(hasTestTag("tab-Home"), 30_000)
        ui.waitUntil("the library", 60_000) { ui.model.catalog.value?.songs.orEmpty().size > 8 }
        val long = ui.model.catalog.value!!.songs.first { it.album == "Continuous" && it.durationMs >= 7_000 }
        ui.runOnUiThread { ui.model.player.play(listOf(long), 0, "test") }
        ui.waitUntil("it plays", 20_000) { ui.model.player.now.value?.song?.id == long.id }
        ui.runOnUiThread { ui.model.player.toggle() }
        ui.runOnUiThread { ui.model.playerOpen = true }
        ui.waitFor(hasTestTag("song-end"), 10_000)
        ui.onNodeWithTag("song-end").performClick()
        ui.waitFor(hasText("-0:0", substring = true), 10_000)
        ui.onNodeWithTag("song-end").performClick()
        ui.waitUntil("back to the length", 10_000) { ui.onAllNodes(hasText("-0:0", substring = true)).fetchSemanticsNodes().isEmpty() }
    }

    @Test
    fun aPausedSongComesBackSoftly() {
        ui.waitFor(hasTestTag("tab-Home"), 30_000)
        ui.waitUntil("the library", 60_000) { ui.model.catalog.value?.songs.orEmpty().size > 8 }
        val long = ui.model.catalog.value!!.songs.first { it.album == "Continuous" && it.durationMs >= 7_000 }
        ui.runOnUiThread { ui.model.player.play(listOf(long), 0, "test") }
        ui.waitUntil("it plays", 20_000) { ui.model.player.now.value?.let { it.song.id == long.id && it.isPlaying } == true }
        ui.runOnUiThread { ui.model.player.toggle() }
        ui.waitUntil("paused", 10_000) { ui.model.player.now.value?.isPlaying == false }
        ui.runOnUiThread { ui.model.player.seek(3_000) }
        val before = PlaybackService.softStarts
        ui.runOnUiThread { ui.model.player.toggle() }
        ui.waitUntil("brought up", 10_000) { PlaybackService.softStarts > before }
    }

    @Test
    fun aSleepTimerCanBeGivenMoreTime() {
        ui.waitFor(hasTestTag("tab-Home"), 30_000)
        SleepTimer.inMinutes(5)
        try {
            val first = SleepTimer.sleep.value as Sleep.At
            SleepTimer.addMinutes(first, 10)
            assertEquals(first.time + 600_000, (SleepTimer.sleep.value as Sleep.At).time)
        } finally {
            SleepTimer.off()
        }
    }

    @Test
    fun theSleepTimerStopsWhereTheAlbumEnds() {
        ui.waitFor(hasTestTag("tab-Home"), 30_000)
        ui.waitUntil("the library", 60_000) { ui.model.catalog.value?.songs.orEmpty().size > 8 }
        val songs = ui.model.catalog.value!!.songs
        val first = songs.first { it.album == "Field Notes" }
        val next = songs.first { it.albumId != first.albumId }
        ui.runOnUiThread {
            crate.app.play.SleepTimer.atEndOfAlbum()
            ui.model.player.play(listOf(first, next), 0, "Sleep")
        }
        ui.waitUntil("stopped before the other album", 60_000) {
            crate.app.play.SleepTimer.sleep.value == null && ui.model.player.now.value?.let { it.entry.song.id == first.id && !it.isPlaying } == true
        }
    }

    @Test
    fun aLongRecordingGoesOnWhereItWasLeft() {
        ui.waitFor(hasTestTag("tab-Home"), 30_000)
        ui.waitUntil("the library", 60_000) { ui.model.catalog.value?.songs.orEmpty().size > 8 }
        val songs = ui.model.catalog.value!!.songs
        val long = songs.first { it.album == "Continuous" && it.durationMs >= 7_000 }
        val other = songs.first { it.album == "Field Notes" }
        fun playing(id: String) = ui.model.player.now.value?.let { it.entry.song.id == id && it.isPlaying } == true
        // The player answers only on the main thread.
        fun position(): Long {
            var at = 0L
            ui.runOnUiThread { at = ui.model.player.positionMs }
            return at
        }
        // The test songs are seconds long.
        val usual = crate.app.play.PlaybackService.longSong
        crate.app.play.PlaybackService.longSong = 7_000
        try {
            ui.runOnUiThread { ui.model.player.play(listOf(long), 0, "Long") }
            ui.waitUntil("the long one playing", 30_000) { playing(long.id) }
            ui.runOnUiThread { ui.model.player.seek(5_000) }
            ui.waitUntil("further on", 10_000) { position() >= 5_000 }
            ui.runOnUiThread { ui.model.player.play(listOf(other), 0, "Long") }
            ui.waitUntil("something else", 30_000) { playing(other.id) }
            ui.runOnUiThread { ui.model.player.play(listOf(long), 0, "Long") }
            // Sooner than it could have got there by playing from the start.
            ui.waitUntil("back where it was", 4_000) { playing(long.id) && position() >= 5_000 }
        } finally {
            crate.app.play.PlaybackService.longSong = usual
        }
        ui.runOnUiThread { ui.model.player.toggle() }
    }

    @Test
    fun theEqualiserWorksWhilePlaying() {
        ui.waitFor(hasTestTag("tab-Home"), 30_000)
        ui.waitUntil("the library", 60_000) { ui.model.catalog.value?.songs.orEmpty().size > 8 }
        val songs = ui.model.catalog.value!!.songs
        ui.runOnUiThread { ui.model.player.play(songs, 0, "Everything") }
        ui.waitUntil("it plays", 20_000) { ui.model.player.now.value?.isPlaying == true }
        ui.runOnUiThread { ui.model.playerOpen = true }
        ui.tap(hasContentDescription("Sound", substring = true))
        ui.waitFor(hasText("Crossfade"))
        ui.tapText("Equaliser")
        ui.tapText("More bass")
        ui.waitUntil("remembered") { graph.settings.choices.value.tones[graph.outputs.now.value.key]?.bands == Tone.PRESETS["More bass"] }
        ui.scrollTo("Mono")
        ui.tapText("1.25×")
        ui.shot("33-sound")
        Thread.sleep(2_000)
        assertTrue("still plays", ui.model.player.now.value!!.isPlaying)
        ui.tapText("Normal")
        ui.scrollTo("Equaliser")
        ui.tapText("Equaliser")
        ui.waitUntil("off again") { graph.settings.choices.value.let { it.speed == 1f && it.tones.values.none { tone -> tone.on } } }
        // The button on the playing screen says what is on.
        ui.runOnUiThread { graph.settings.change { it.copy(crossfade = 6) } }
        ui.runOnUiThread { ui.model.back() }
        try {
            ui.waitFor(hasContentDescription("Sound, 6 s crossfade"))
            ui.shot("40-sound-button")
        } finally {
            graph.settings.change { it.copy(crossfade = 0) }
            ui.runOnUiThread { ui.model.player.toggle(); ui.model.playerOpen = false }
        }
    }

    @Test
    fun songsOfDifferentAlbumsRunIntoEachOther() {
        ui.waitFor(hasTestTag("tab-Home"), 30_000)
        ui.waitUntil("the library", 60_000) { ui.model.catalog.value?.songs.orEmpty().size > 8 }
        val songs = ui.model.catalog.value!!.songs
        // A long one to fade out of, with another from its own album and one from elsewhere.
        val long = songs.first { it.album == "Continuous" && it.durationMs >= 7_000 }
        val sameAlbum = songs.first { it.albumId == long.albumId && it.id != long.id }
        val other = songs.first { it.album == "Paper Moons" }
        graph.settings.change { it.copy(crossfade = 3) }
        try {
            fun playWithTimeToGetReady(next: Song) {
                ui.runOnUiThread { ui.model.player.play(listOf(long, next), 0, "Two songs") }
                ui.waitUntil("it plays", 20_000) { ui.model.player.now.value?.let { it.isPlaying && it.song.id == long.id } == true }
                ui.runOnUiThread { ui.model.player.seek(500) }
                ui.waitUntil("the next one", 20_000) { ui.model.player.now.value?.song?.id == next.id }
            }
            val before = Crossfader.done
            playWithTimeToGetReady(other)
            try {
                ui.waitUntil("the two overlap", 10_000) { Crossfader.done == before + 1 }
            } catch (e: Throwable) {
                throw AssertionError("now=${ui.model.player.now.value?.let { "${it.song.title} playing=${it.isPlaying}" }}\n" + shell("logcat -d -s Crossfade").takeLast(2_500), e)
            }
            assertTrue("still plays", ui.model.player.now.value!!.isPlaying)
            playWithTimeToGetReady(sameAlbum)
            Thread.sleep(1_000)
            assertEquals("an album is left alone", before + 1, Crossfader.done)
            // A join fitted to the two songs.
            graph.settings.change { it.copy(crossfade = Crossfade.SMART) }
            playWithTimeToGetReady(other)
            ui.waitUntil("fitted, they overlap", 10_000) { Crossfader.done == before + 2 }
        } finally {
            graph.settings.change { it.copy(crossfade = 0) }
            ui.runOnUiThread { ui.model.player.toggle() }
        }
    }

    @Test
    fun theHeartOutsideTheAppWorks() {
        ui.waitFor(hasTestTag("tab-Home"), 30_000)
        ui.waitUntil("the library", 60_000) { ui.model.catalog.value?.songs.orEmpty().size > 8 }
        val song = ui.model.catalog.value!!.songs.first { !it.favourite }
        val context = ui.activity
        val built = MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync()
        ui.waitUntil("connected", 20_000) { built.isDone }
        val controller = built.get()
        ui.runOnUiThread { ui.model.player.play(listOf(song), 0, "test") }
        fun heart() = controller.mediaButtonPreferences.singleOrNull()
        ui.waitUntil("an empty heart", 20_000) {
            var found = false
            ui.runOnUiThread { found = heart()?.icon == CommandButton.ICON_HEART_UNFILLED }
            found
        }
        ui.runOnUiThread { controller.sendCustomCommand(heart()!!.sessionCommand!!, Bundle.EMPTY) }
        ui.waitUntil("a full one, and a favourite", 20_000) {
            var full = false
            ui.runOnUiThread { full = heart()?.icon == CommandButton.ICON_HEART_FILLED }
            full && ui.model.catalog.value!!.song(song.id)!!.favourite
        }
        ui.runOnUiThread {
            controller.sendCustomCommand(heart()!!.sessionCommand!!, Bundle.EMPTY)
            controller.pause()
        }
        ui.waitUntil("put back", 20_000) { !ui.model.catalog.value!!.song(song.id)!!.favourite }

        // Shuffle and repeat join the heart when asked for, and do what they say.
        fun icons() = controller.mediaButtonPreferences.map { it.icon }
        fun press(icon: Int) = controller.sendCustomCommand(controller.mediaButtonPreferences.first { it.icon == icon }.sessionCommand!!, Bundle.EMPTY)
        fun seen(what: String, done: () -> Boolean) = ui.waitUntil(what, 20_000) {
            var found = false
            ui.runOnUiThread { found = done() }
            found
        }
        ui.runOnUiThread { graph.settings.change { it.copy(notificationModes = true) } }
        seen("three buttons") { icons().size == 3 }
        ui.runOnUiThread { press(CommandButton.ICON_SHUFFLE_OFF) }
        seen("shuffle on") { controller.shuffleModeEnabled && CommandButton.ICON_SHUFFLE_ON in icons() }
        ui.runOnUiThread { press(CommandButton.ICON_SHUFFLE_ON) }
        seen("shuffle off") { !controller.shuffleModeEnabled }
        ui.runOnUiThread { press(CommandButton.ICON_REPEAT_OFF) }
        seen("repeating everything") { controller.repeatMode == Player.REPEAT_MODE_ALL && CommandButton.ICON_REPEAT_ALL in icons() }
        ui.runOnUiThread {
            controller.repeatMode = Player.REPEAT_MODE_OFF
            graph.settings.change { it.copy(notificationModes = false) }
        }
        seen("only the heart") { icons().size == 1 }
        ui.runOnUiThread { controller.release() }
    }
}
