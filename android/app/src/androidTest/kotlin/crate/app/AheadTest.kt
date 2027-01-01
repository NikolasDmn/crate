package crate.app

import crate.core.Similar
import crate.core.AutoKeep
import crate.core.Listen
import androidx.compose.ui.test.hasContentDescription
import crate.app.play.SleepTimer
import crate.app.play.Sleep
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.performTextClearance
import crate.app.play.PlaybackService
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.geometry.Offset
import androidx.media3.session.SessionToken
import androidx.media3.session.MediaController
import androidx.media3.session.CommandButton
import android.os.Bundle
import android.content.ComponentName
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeRight
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import crate.app.SongMenu
import crate.app.Page
import crate.app.play.Crossfader
import crate.app.play.LookAhead
import crate.app.play.songUri
import crate.app.play.toMediaItem
import crate.core.Crossfade
import crate.core.Smart
import crate.core.Song
import crate.core.Tone
import crate.core.Waveform
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** A train and a tunnel: songs the player has not reached yet are here before the connection goes. */
@RunWith(AndroidJUnit4::class)
class AheadTest {
    @get:Rule
    val ui = createAndroidComposeRule<MainActivity>()

    private val graph get() = ui.model.graph

    private fun item(song: Song): MediaItem =
        song.toMediaItem().buildUpon().setUri(songUri(song.id)).setCustomCacheKey(graph.downloads.key(song.id)).build()

    // Holds a few seconds only, so the next songs can't come from the player itself.
    private fun player() = ExoPlayer.Builder(ui.activity)
        .setMediaSourceFactory(DefaultMediaSourceFactory(graph.playbackSource))
        .setLoadControl(DefaultLoadControl.Builder().setBufferDurationsMs(5_500, 5_500, 500, 500).build()).build()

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
    fun aSongTellsAboutItsFile() {
        ui.waitFor(hasTestTag("tab-Home"), 30_000)
        ui.waitUntil("the library", 60_000) { ui.model.catalog.value?.songs.orEmpty().size > 8 }
        val song = ui.model.catalog.value!!.songs.first { it.format == "flac" }
        ui.runOnUiThread { ui.model.menu = SongMenu(song) }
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

    @Test
    fun aSongTakenOffTheQueueComesBack() {
        ui.waitFor(hasTestTag("tab-Home"), 30_000)
        ui.waitUntil("the library", 60_000) { ui.model.catalog.value?.songs.orEmpty().size > 8 }
        val songs = ui.model.catalog.value!!.songs.take(4)
        fun queued() = ui.model.player.queue.value.entries.map { it.song.id }
        ui.runOnUiThread { ui.model.player.play(songs, 0, "test") }
        ui.waitUntil("four queued", 20_000) { queued() == songs.map { it.id } }
        ui.runOnUiThread { ui.model.player.toggle() }
        ui.runOnUiThread { ui.model.unqueue(ui.model.player.queue.value.entries[2]) }
        ui.waitUntil("one less", 10_000) { queued().size == 3 }
        ui.runOnUiThread { ui.model.undo() }
        ui.waitUntil("back in its place", 10_000) { queued() == songs.map { it.id } }
    }

    @Test
    fun aDownloadBringsItsLyrics() {
        ui.waitFor(hasTestTag("tab-Home"), 30_000)
        ui.waitUntil("the library", 60_000) { ui.model.catalog.value?.songs.orEmpty().size > 8 }
        val song = ui.model.catalog.value!!.songs.first { it.album == "Continuous" && it.title == "Part 1" }
        ui.runOnUiThread { graph.downloads.remove(listOf(song)) }
        ui.waitUntil("the copy is gone", 30_000) { !graph.downloads.copies.value.has(song) }
        ui.runOnUiThread { graph.downloads.download(listOf(song)) }
        ui.waitUntil("its words are here", 30_000) { graph.savedLyrics(song.id) != null }
    }

    @Test
    fun somethingLikeAnAlbumIsOtherMusic() {
        ui.waitFor(hasTestTag("tab-Home"), 30_000)
        ui.waitUntil("the library", 60_000) { ui.model.catalog.value?.songs.orEmpty().size > 8 }
        // The test library has no genres and repeats its titles, so only a part of an album leaves something alike.
        val album = ui.model.catalog.value!!.songs.filter { it.album == "Field Notes" }.take(1)
        // Without its server the app offers only downloaded songs, and these are not.
        ui.waitUntil("the server answers", 60_000) { !graph.sync.state.value.noServer }
        ui.runOnUiThread { ui.model.moreLikeThese("Field Notes", album) }
        // A note is gone again long before the wait gives up, so each one is kept.
        val notes = mutableSetOf<String>()
        try {
            ui.waitUntil("a queue of other songs", 30_000) {
                ui.model.note?.text?.let(notes::add)
                val queue = ui.model.player.queue.value.entries
                queue.firstOrNull()?.from == "Like Field Notes" && queue.none { entry -> album.any { it.id == entry.song.id } }
            }
        } catch (e: Throwable) {
            val queue = ui.model.player.queue.value
            val songs = ui.model.catalog.value!!.songs
            throw AssertionError(
                "notes=$notes, fits=${Similar.pick(ui.model.catalog.value!!, album, emptyList(), 40, emptySet()).size}, asked for ${album.map { "${it.title} by ${it.albumArtist}" }}, noServer=${graph.sync.state.value.noServer}, " +
                    "songs=${songs.size}, loose=${songs.filter { it.loose }.map { "${it.title}/${it.albumId}" }}, index=${queue.index}, " +
                    "queue=${queue.entries.map { "${it.song.title} by ${it.song.albumArtist} from ${it.from}" }}", e,
            )
        }
        ui.runOnUiThread { ui.model.player.toggle() }
    }

    @Test
    fun moreLikeThePlayingSongLeavesWhatWasPlayedBehind() {
        ui.waitFor(hasTestTag("tab-Home"), 30_000)
        ui.waitUntil("the library", 60_000) { ui.model.catalog.value?.songs.orEmpty().size > 8 }
        val songs = ui.model.catalog.value!!.songs
        ui.runOnUiThread { ui.model.player.shuffled(songs, "test") }
        ui.waitUntil("all queued", 20_000) { ui.model.player.queue.value.entries.size == songs.size }
        ui.runOnUiThread { ui.model.player.toggle() }
        // By an artist with more songs: after a shuffle some places hold a song that nothing is like.
        val at = ui.model.player.queue.value.entries.withIndex().filter { it.value.song.artist == "Ada Finch" }[1].index
        ui.runOnUiThread { ui.model.player.jumpTo(ui.model.player.queue.value.entries[at]) }
        ui.waitUntil("further on", 10_000) { ui.model.player.queue.value.index == at }
        ui.runOnUiThread { ui.model.player.toggle() }
        val playing = ui.model.player.queue.value.entries[at].song
        ui.waitUntil("it is the playing one", 10_000) { ui.model.player.now.value?.song?.id == playing.id }
        ui.runOnUiThread { ui.model.moreLike(playing) }
        try {
            ui.waitUntil("more like it", 30_000) {
                ui.model.player.queue.value.upcoming.firstOrNull()?.from == "Like ${playing.title}"
            }
        } catch (e: Throwable) {
            val queue = ui.model.player.queue.value
            throw AssertionError(
                "asked for ${playing.title}, now=${ui.model.player.now.value?.song?.title}, index=${queue.index}, " +
                    "queue=${queue.entries.map { "${it.song.title} from ${it.from}" }}", e,
            )
        }
        Thread.sleep(1_000)
        assertTrue(ui.model.player.queue.value.upcoming.all { it.from == "Like ${playing.title}" })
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
    fun theQueueSaysHowMuchIsToCome() {
        ui.waitFor(hasTestTag("tab-Home"), 30_000)
        ui.waitUntil("the library", 60_000) { ui.model.catalog.value?.songs.orEmpty().size > 8 }
        val songs = ui.model.catalog.value!!.songs.take(4)
        ui.runOnUiThread { ui.model.player.play(songs, 0, "test") }
        ui.waitUntil("all queued", 20_000) { ui.model.player.queue.value.upcoming.size == 3 }
        ui.runOnUiThread { ui.model.player.toggle() }
        ui.runOnUiThread { ui.model.playerOpen = true; ui.model.queueOpen = true }
        ui.waitFor(hasText("3 songs left, ", substring = true), 10_000)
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
    fun aSongSwipedLeftPlaysNext() {
        ui.waitFor(hasTestTag("tab-Home"), 30_000)
        ui.waitUntil("the library", 60_000) { ui.model.catalog.value?.songs.orEmpty().size > 8 }
        val songs = ui.model.catalog.value!!.songs
        val part = songs.first { it.album == "Continuous" && it.title == "Part 3" }
        ui.runOnUiThread { ui.model.player.play(songs.filter { it.album == "Paper Moons" }, 0, "test") }
        ui.waitUntil("it plays", 20_000) { ui.model.player.now.value?.song?.album == "Paper Moons" }
        ui.runOnUiThread { ui.model.player.toggle() }
        ui.tapTab("Search")
        ui.onNodeWithContentDescription("Search your music").performTextInput("part 3")
        ui.waitFor(hasText("Part 3") and hasClickAction(), 10_000)
        ui.onAllNodes(hasText("Part 3") and hasClickAction()).onFirst().performTouchInput { swipeLeft() }
        ui.waitUntil("it is next", 10_000) { ui.model.player.queue.value.upcoming.firstOrNull()?.song?.id == part.id }
        ui.onNodeWithContentDescription("Search your music").performTextClearance()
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
    fun favouritesAreDownloadedWhenAsked() {
        ui.waitFor(hasTestTag("tab-Home"), 30_000)
        ui.waitUntil("the library", 60_000) { ui.model.catalog.value?.songs.orEmpty().size > 8 }
        val song = ui.model.catalog.value!!.songs.first { it.album == "Paper Moons" && !it.favourite }
        try {
            ui.runOnUiThread { ui.model.keepSet(AutoKeep.FAVOURITES, true) }
            ui.runOnUiThread { ui.model.favourite(song) }
            ui.waitUntil("it is downloaded", 60_000) { ui.model.graph.downloads.copies.value.has(song) }
        } finally {
            ui.runOnUiThread {
                ui.model.keepSet(AutoKeep.FAVOURITES, false)
                ui.model.favourite(song)
                ui.model.removeCopies(listOf(song))
            }
        }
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
        ui.waitUntil("nothing left", 10_000) {
            ui.onAllNodes(hasText("Part 1") and hasClickAction()).fetchSemanticsNodes().isEmpty()
        }
        ui.onNodeWithContentDescription("Find in playlist").performTextClearance()
        ui.onNodeWithContentDescription("Find in playlist").performTextInput("part 1")
        ui.waitUntil("it is there", 10_000) {
            ui.onAllNodes(hasText("Part 1") and hasClickAction()).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun aClearedQueueComesBack() {
        ui.waitFor(hasTestTag("tab-Home"), 30_000)
        ui.waitUntil("the library", 60_000) { ui.model.catalog.value?.songs.orEmpty().size > 8 }
        val songs = ui.model.catalog.value!!.songs.take(4)
        fun queued() = ui.model.player.queue.value.entries.map { it.song.id }
        ui.runOnUiThread { ui.model.player.play(songs, 0, "test") }
        ui.waitUntil("four queued", 20_000) { queued() == songs.map { it.id } }
        ui.runOnUiThread { ui.model.player.toggle() }
        ui.runOnUiThread { ui.model.clearQueue() }
        ui.waitUntil("only the playing one", 10_000) { queued() == listOf(songs[0].id) }
        ui.runOnUiThread { ui.model.undo() }
        ui.waitUntil("all back", 10_000) { queued() == songs.map { it.id } }
    }

    @Test
    fun moreLikeASongFillsTheQueue() {
        ui.waitFor(hasTestTag("tab-Home"), 30_000)
        ui.waitUntil("the library", 60_000) { ui.model.catalog.value?.songs.orEmpty().size > 8 }
        val song = ui.model.catalog.value!!.songs.first { it.album == "Field Notes" }
        ui.runOnUiThread { ui.model.moreLike(song) }
        try {
            ui.waitUntil("a queue that starts with it", 30_000) {
                ui.model.player.queue.value.entries.let { it.size > 1 && it.first().song.id == song.id && it[1].from == "Like ${song.title}" }
            }
        } catch (e: Throwable) {
            val queue = ui.model.player.queue.value
            throw AssertionError(
                "wanted ${song.title}, noServer=${graph.sync.state.value.noServer}, index=${queue.index}, size=${queue.entries.size}, " +
                    "queue=${queue.entries.take(3).map { "${it.song.title} from ${it.from}" }}", e,
            )
        }
        ui.runOnUiThread { ui.model.player.toggle() }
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
    fun albumsAreShuffledWhole() {
        ui.waitFor(hasTestTag("tab-Home"), 30_000)
        ui.waitUntil("the library", 60_000) { ui.model.catalog.value?.songs.orEmpty().size > 8 }
        val library = ui.model.catalog.value!!
        ui.runOnUiThread { ui.model.shuffleAlbums(library) }
        ui.waitUntil("every album, each in one piece", 30_000) {
            val queue = ui.model.player.queue.value.entries
            val runs = queue.map { it.song.albumId }.fold(listOf<String>()) { runs, id -> if (runs.lastOrNull() == id) runs else runs + id }
            queue.firstOrNull()?.from == "Albums, shuffled" && runs.size == runs.distinct().size && runs.size > 1
        }
        ui.runOnUiThread { ui.model.player.toggle() }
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
    fun theIconShortcutShufflesEverything() {
        ui.waitFor(hasTestTag("tab-Home"), 30_000)
        ui.waitUntil("the library", 60_000) { ui.model.catalog.value?.songs.orEmpty().size > 8 }
        val songs = ui.model.catalog.value!!.songs.size
        ui.runOnUiThread { ui.model.shuffleEverything(favourites = false) }
        ui.waitUntil("everything, shuffled", 30_000) {
            ui.model.player.queue.value.entries.let { it.size == songs && it.first().from == "Everything" }
        }
        ui.runOnUiThread { ui.model.player.toggle() }
    }

    @Test
    fun aPlaylistFillsItself() {
        ui.waitFor(hasTestTag("tab-Home"), 30_000)
        ui.waitUntil("the library", 60_000) { ui.model.catalog.value?.songs.orEmpty().size > 8 }
        ui.tapTab("Library")
        ui.tapText("Playlists")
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
    fun theEqualiserWorksWhilePlaying() {
        ui.findSetting("Sound")
        ui.tapText("Sound")
        val songs = ui.model.catalog.value!!.songs
        ui.runOnUiThread { ui.model.player.play(songs, 0, "Everything") }
        ui.waitUntil("it plays", 20_000) { ui.model.player.now.value?.isPlaying == true }
        ui.tapText("Equaliser")
        ui.tapText("More bass")
        ui.waitUntil("remembered") { graph.settings.choices.value.tones[graph.outputs.now.value.key]?.bands == Tone.PRESETS["More bass"] }
        ui.tapText("1.25×")
        ui.shot("33-sound")
        Thread.sleep(2_000)
        assertTrue("still plays", ui.model.player.now.value!!.isPlaying)
        ui.tapText("Normal")
        ui.tapText("Equaliser")
        ui.waitUntil("off again") { graph.settings.choices.value.let { it.speed == 1f && it.tones.values.none { tone -> tone.on } } }
        ui.runOnUiThread { ui.model.player.toggle() }
    }

    @Test
    fun musicGoesOnWhenAskedTo() {
        ui.waitFor(hasTestTag("tab-Home"), 30_000)
        ui.waitUntil("the library", 60_000) { ui.model.catalog.value?.songs.orEmpty().size > 8 }
        val song = ui.model.catalog.value!!.songs.first { it.album == "Paper Moons" }
        graph.settings.change { it.copy(goOn = true) }
        try {
            ui.runOnUiThread { ui.model.player.play(listOf(song), 0, "One song") }
            // What an earlier test left playing gets similar songs too, the moment the setting is on.
            ui.waitUntil("more songs", 30_000) {
                ui.model.player.queue.value.entries.let { it.size > 1 && it.first().song.id == song.id }
            }
            val more = ui.model.player.queue.value.entries.drop(1)
            assertTrue(more.all { it.from == "Similar songs" && it.song.id != song.id })
            ui.waitUntil("the next one plays", 20_000) { ui.model.player.now.value?.song?.id == more.first().song.id }
        } finally {
            graph.settings.change { it.copy(goOn = false) }
            ui.runOnUiThread { ui.model.player.toggle() }
        }
    }

    @Test
    fun smallerFilesOnMobileData() {
        ui.waitFor(hasTestTag("tab-Home"), 30_000)
        ui.waitUntil("the library", 60_000) { ui.model.catalog.value?.songs.orEmpty().size > 8 }
        // One of the long songs, so there is room to jump ahead in it.
        val song = ui.model.catalog.value!!.songs.first { it.durationMs in 7_000..9_000 }
        // Earlier tests may have it on the phone already.
        ui.runOnUiThread { graph.downloads.remove(listOf(song)) }
        ui.waitUntil("the copy is gone", 30_000) { !graph.downloads.copies.value.has(song) }
        graph.forgetStream(graph.downloads.key(song.id))
        graph.settings.change { it.copy(smallOnMobile = true) }
        val real = graph.metered
        graph.metered = { true }
        try {
            val key = graph.downloads.key(song.id)
            // Fetched whole, as songs ahead are. The player itself keeps nothing of a file that
            // is converted as it goes, because its size isn't known until the end.
            val spec = DataSpec.Builder().setUri(songUri(song.id)).setKey(key).build()
            CacheWriter(graph.streamSource.createDataSource(), spec, null, null).cache()
            assertTrue("all of it is here", graph.holds(key))
            val size = graph.streamSource.createDataSource().run {
                try { open(spec) } finally { close() }
            }
            android.util.Log.i("crate-test", "SMALL $size instead of ${song.sizeBytes} bytes")
            assertTrue(size in 1..song.sizeBytes / 2)
            ui.runOnUiThread { ui.model.player.play(listOf(song), 0, "One song") }
            ui.waitUntil("it plays", 20_000) { ui.model.player.now.value?.let { it.isPlaying && it.song.id == song.id } == true }
            ui.runOnUiThread { ui.model.player.seek(4_000) }
            var at = 0L
            ui.waitUntil("it can jump", 10_000) { ui.runOnUiThread { at = ui.model.player.positionMs }; at >= 4_000 }
        } finally {
            graph.metered = real
            graph.settings.change { it.copy(smallOnMobile = false) }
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
    fun aWholeAlbumGoesOntoTheQueue() {
        ui.waitFor(hasTestTag("tab-Home"), 30_000)
        ui.waitUntil("the library", 60_000) { ui.model.catalog.value?.songs.orEmpty().size > 8 }
        val all = ui.model.catalog.value!!
        val tide = all.albums.first { it.name == "Low Tide" }
        val first = all.songs.first { it.album == "Paper Moons" }
        ui.runOnUiThread { ui.model.player.play(listOf(first), 0, "One song") }
        ui.waitUntil("it plays", 20_000) { ui.model.player.now.value?.song?.id == first.id }
        ui.runOnUiThread { ui.model.open(Page.OfAlbum(tide)) }
        ui.tapButton("More for Low Tide")
        ui.tapText("Add to queue")
        val wanted = listOf(first.id) + all.songsOf(tide).map { it.id }
        ui.waitUntil("the album is queued", 10_000) { ui.model.player.queue.value.entries.map { it.song.id } == wanted }
        val swiped = all.songsOf(tide)[1]
        ui.onAllNodes(hasText(swiped.title) and hasClickAction()).onFirst().performTouchInput { swipeRight() }
        ui.waitUntil("the swiped song is queued", 10_000) { ui.model.player.queue.value.entries.map { it.song.id } == wanted + swiped.id }
        // Two songs picked one by one go onto the queue together.
        val third = all.songsOf(tide)[2]
        ui.tapButton("More for ${swiped.title}")
        ui.tapText("Select several")
        ui.onAllNodes(hasText(third.title) and hasClickAction()).onFirst().performClick()
        ui.waitFor(hasText("2 selected"))
        ui.tapButton("What to do with them")
        ui.tapText("Add to queue")
        ui.waitUntil("both are queued", 10_000) {
            ui.model.player.queue.value.entries.map { it.song.id } == wanted + swiped.id + swiped.id + third.id && ui.model.selected.isEmpty()
        }
        ui.runOnUiThread { ui.model.player.toggle() }
    }

    @Test
    fun theNextSongsPlayWithoutAConnection() {
        ui.waitFor(hasTestTag("tab-Home"), 30_000)
        ui.waitUntil("the library", 60_000) { ui.model.catalog.value?.songs.orEmpty().size > 8 }
        val songs = ui.model.catalog.value!!.songs
        // A long one to start on, so there is time to fetch, then short ones.
        val long = songs.filter { it.durationMs in 7_000..9_000 }.take(1)
        val fresh = long + songs.filter { it.durationMs in 2_000..4_000 }.take(4)
        assertEquals("song lengths were ${songs.map { it.durationMs }}", 5, fresh.size)
        // Earlier tests download and play the same songs. Take them off the phone first.
        ui.runOnUiThread { graph.downloads.remove(fresh) }
        ui.waitUntil("the copies are gone", 30_000) { fresh.none { graph.downloads.copies.value.has(it) } }
        val keys = fresh.map { graph.downloads.key(it.id) }
        keys.forEach(graph::forgetStream)
        val before = keys.map { graph.holds(it) }

        val scope = CoroutineScope(Dispatchers.Main)
        lateinit var first: ExoPlayer
        ui.runOnUiThread {
            first = player()
            first.setMediaItems(fresh.map(::item))
            first.prepare()
            first.play()
            scope.launch { LookAhead(ui.activity, graph).run { first } }
        }
        var reached = 0
        ui.waitUntil("the songs after the next one are here", 40_000) {
            ui.runOnUiThread { reached = first.currentMediaItemIndex }
            keys.drop(2).all { graph.holds(it) }
        }
        android.util.Log.i("crate-test", "AHEAD before=$before while playing song ${reached + 1} of 5")
        assertTrue("well before their turn", reached <= 1)
        ui.runOnUiThread {
            scope.cancel()
            first.release()
        }

        shell("svc wifi disable")
        shell("svc data disable")
        try {
            Thread.sleep(3_000)
            var problem: PlaybackException? = null
            var ended = false
            lateinit var second: ExoPlayer
            ui.runOnUiThread {
                second = player()
                second.addListener(object : Player.Listener {
                    override fun onPlayerError(error: PlaybackException) { problem = error }
                    override fun onPlaybackStateChanged(state: Int) { if (state == Player.STATE_ENDED) ended = true }
                })
                second.setMediaItems(fresh.drop(2).map(::item))
                second.prepare()
                second.play()
            }
            ui.waitUntil("three songs play offline", 60_000) { ended || problem != null }
            assertEquals(null, problem)
            ui.runOnUiThread { second.release() }
        } finally {
            shell("svc wifi enable")
            shell("svc data enable")
            // The tests after this one share the emulator, and it takes a while to join again.
            for (i in 1..60) {
                if ("connected to" in shell("cmd wifi status")) break
                Thread.sleep(1_000)
            }
        }
    }
}
