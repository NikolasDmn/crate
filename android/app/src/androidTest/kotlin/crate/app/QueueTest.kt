package crate.app

import android.media.AudioManager
import android.media.ToneGenerator
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.media3.common.Player
import androidx.test.ext.junit.runners.AndroidJUnit4
import crate.app.data.Habit
import crate.app.play.Crossfader
import crate.app.play.Habits
import crate.app.play.Output
import crate.core.Similar
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** What comes next, and how it got there. */
@RunWith(AndroidJUnit4::class)
class QueueTest {
    @get:Rule
    val ui = createAndroidComposeRule<MainActivity>()

    private val graph get() = ui.model.graph

    /** What one test added by hand would come along to the queue of the next. */
    @After
    fun nothingIsLeft() = ui.runOnUiThread { ui.model.player.clearUpcoming() }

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
    fun anAddedSongThatWasHeardStaysBehind() {
        ui.waitFor(hasTestTag("tab-Home"), 30_000)
        ui.waitUntil("the library", 60_000) { ui.model.catalog.value?.songs.orEmpty().size > 8 }
        val songs = ui.model.catalog.value!!.songs.take(5)
        val player = ui.model.player
        fun plays(at: Int) = player.now.value?.let { it.isPlaying && it.song.id == songs[at].id } == true
        ui.runOnUiThread { player.play(songs.take(1), 0, "test") }
        ui.waitUntil("the first plays", 20_000) { plays(0) }
        ui.runOnUiThread { player.addToQueue(listOf(songs[1])) }
        ui.waitUntil("one is added", 10_000) { player.queue.value.upcoming.singleOrNull()?.added == true }
        ui.runOnUiThread { player.next() }
        ui.waitUntil("the added one plays", 20_000) { plays(1) }
        ui.runOnUiThread { player.seek(player.now.value!!.durationMs - 500) }
        ui.waitUntil("the queue has run out", 20_000) { player.now.value?.let { !it.isPlaying && !it.isLoading } == true }
        ui.runOnUiThread { player.resume() }
        ui.waitUntil("it starts over", 20_000) { plays(0) }
        ui.runOnUiThread { player.play(songs.subList(2, 5), 0, "test") }
        ui.waitUntil("only the new ones", 20_000) { player.queue.value.entries.map { it.song.id } == songs.subList(2, 5).map { it.id } }
    }

    @Test
    fun aSongAddedAfterTheEndIsNext() {
        ui.waitFor(hasTestTag("tab-Home"), 30_000)
        ui.waitUntil("the library", 60_000) { ui.model.catalog.value?.songs.orEmpty().size > 8 }
        val songs = ui.model.catalog.value!!.songs.take(3)
        val player = ui.model.player
        fun plays(at: Int) = player.now.value?.let { it.isPlaying && it.song.id == songs[at].id } == true
        ui.runOnUiThread { player.play(songs.take(2), 1, "test") }
        ui.waitUntil("the last plays", 20_000) { plays(1) }
        ui.runOnUiThread { player.seek(player.now.value!!.durationMs - 500) }
        ui.waitUntil("the queue has run out", 20_000) { player.now.value?.let { !it.isPlaying && !it.isLoading } == true }
        ui.runOnUiThread { player.addToQueue(listOf(songs[2])) }
        ui.waitUntil("one is added", 10_000) { player.queue.value.upcoming.size == 1 }
        ui.runOnUiThread { player.toggle() }
        ui.waitUntil("the added one plays", 20_000) { plays(2) }
    }

    @Test
    fun anAddedSongThatWasFadedOutStaysBehind() {
        ui.waitFor(hasTestTag("tab-Home"), 30_000)
        ui.waitUntil("the library", 60_000) { ui.model.catalog.value?.songs.orEmpty().size > 8 }
        val songs = ui.model.catalog.value!!.songs
        val added = songs.first { it.album == "Continuous" && it.durationMs >= 7_000 }
        val first = songs.first { it.album == "Paper Moons" }
        val others = songs.filter { it.id != added.id && it.id != first.id }.take(3)
        val player = ui.model.player
        fun plays(id: String) = player.now.value?.let { it.isPlaying && it.song.id == id } == true
        graph.settings.change { it.copy(crossfade = 3) }
        try {
            ui.runOnUiThread { player.play(listOf(first), 0, "test") }
            ui.waitUntil("the first plays", 20_000) { plays(first.id) }
            ui.runOnUiThread { player.repeat(); player.addToQueue(listOf(added)) }
            ui.waitUntil("one is added", 10_000) { player.queue.value.upcoming.singleOrNull()?.added == true && player.now.value?.repeat == Player.REPEAT_MODE_ALL }
            val before = Crossfader.done
            ui.runOnUiThread { player.next() }
            ui.waitUntil("the added one plays", 20_000) { plays(added.id) }
            ui.runOnUiThread { player.seek(500) }
            ui.waitUntil("it runs into the first", 30_000) { Crossfader.done > before && plays(first.id) }
            ui.runOnUiThread { player.play(others, 0, "test") }
            ui.waitUntil("another queue", 20_000) { plays(others[0].id) }
            assertEquals(others.map { it.id }, player.queue.value.entries.map { it.song.id })
        } finally {
            graph.settings.change { it.copy(crossfade = 0) }
            ui.runOnUiThread { player.repeat(); player.repeat() }
        }
    }

    @Test
    fun headphonesDontStartMusicOverAVideo() {
        val audio = ui.activity.getSystemService(AudioManager::class.java)
        val output = Output("bluetooth Test", "Test")
        ui.runOnUiThread { if (ui.model.player.now.value?.isPlaying == true) ui.model.player.toggle() }
        graph.settings.change { it.copy(habits = it.habits + (output.key to Habit(play = true))) }
        val video = ToneGenerator(AudioManager.STREAM_MUSIC, 10)
        try {
            ui.waitUntil("it is quiet", 20_000) { !audio.isMusicActive }
            assertTrue("starts when it is quiet", runBlocking { Habits.greet(ui.activity, output) })
            video.startTone(ToneGenerator.TONE_SUP_DIAL)
            ui.waitUntil("another app plays", 10_000) { audio.isMusicActive }
            assertFalse("leaves it alone", runBlocking { Habits.greet(ui.activity, output) })
        } finally {
            video.release()
            graph.settings.change { it.copy(habits = it.habits - output.key) }
        }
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
        ui.tapText("More")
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
    fun whatWasAddedByHandOutlivesTheAlbum() {
        ui.waitFor(hasTestTag("tab-Home"), 30_000)
        ui.waitUntil("the library", 60_000) { ui.model.catalog.value?.songs.orEmpty().size > 8 }
        val songs = ui.model.catalog.value!!.songs.take(7).map { it.id }
        val all = ui.model.catalog.value!!.songs.take(7)
        fun queued() = ui.model.player.queue.value.entries.map { it.song.id }
        ui.runOnUiThread { ui.model.player.play(all.take(2), 0, "first") }
        ui.waitUntil("two queued", 20_000) { queued() == songs.take(2) }
        ui.runOnUiThread { ui.model.player.toggle(); ui.model.player.addToQueue(all.subList(2, 4)) }
        ui.waitUntil("two more by hand", 10_000) { queued().size == 4 }
        ui.runOnUiThread { ui.model.player.play(all.subList(4, 7), 1, "second") }
        // The second of the new ones plays, then the two that were added, then the last.
        ui.waitUntil("they come along", 20_000) { queued() == listOf(songs[4], songs[5], songs[2], songs[3], songs[6]) }
        assertTrue(ui.model.player.queue.value.let { it.index == 1 && it.upcoming.map { one -> one.added } == listOf(true, true, false) })
        ui.runOnUiThread { ui.model.player.toggle() }
    }

    @Test
    fun aQueueThatWasPlayedOverComesBack() {
        ui.waitFor(hasTestTag("tab-Home"), 30_000)
        ui.waitUntil("the library", 60_000) { ui.model.catalog.value?.songs.orEmpty().size > 8 }
        val all = ui.model.catalog.value!!.songs
        val player = ui.model.player
        fun queued() = player.queue.value.entries.map { it.song.id }
        ui.runOnUiThread { player.shuffled(all.take(6), "Long list") }
        ui.waitUntil("six queued", 20_000) { queued().size == 6 && player.now.value?.shuffle == true }
        ui.runOnUiThread { player.jumpTo(player.queue.value.entries[2]) }
        ui.waitUntil("the third plays", 20_000) { player.queue.value.index == 2 && player.now.value?.isPlaying == true }
        ui.runOnUiThread { player.toggle() }
        val order = queued()
        ui.runOnUiThread { player.play(all.subList(6, 8), 0, "Another list") }
        ui.waitUntil("the other list", 20_000) { queued() == all.subList(6, 8).map { it.id } }
        ui.runOnUiThread { player.toggle(); ui.model.playerOpen = true; ui.model.queueOpen = true }
        ui.waitFor(hasText("Back to Long list"), 10_000)
        ui.shot("queue-back")
        ui.tapText("Back to Long list")
        // In the same mixed order, at the same song.
        ui.waitUntil("the long list again", 20_000) {
            queued() == order && player.queue.value.index == 2 && player.now.value?.shuffle == true
        }
        ui.waitFor(hasText("Back to Another list"), 10_000)
        Thread.sleep(1_000) // a late switch would have mixed it by now
        assertTrue(queued() == order)
        ui.runOnUiThread { player.toggle() }
    }

    @Test
    fun shuffleOnRepeatIsMixedAgainEachRound() {
        ui.waitFor(hasTestTag("tab-Home"), 30_000)
        ui.waitUntil("the library", 60_000) { ui.model.catalog.value?.songs.orEmpty().size > 8 }
        val player = ui.model.player
        fun queued() = player.queue.value.entries.map { it.entry }
        fun repeats(mode: Int) {
            repeat(3) {
                if (player.now.value?.repeat == mode) return
                val before = player.now.value?.repeat
                ui.runOnUiThread { player.repeat() }
                ui.waitUntil("another way to repeat", 10_000) { player.now.value?.repeat != before }
            }
        }
        // The same few songs over and over, so that an unchanged order can't be luck.
        val many = ui.model.catalog.value!!.songs.take(8).let { it + it + it }
        ui.runOnUiThread { player.shuffled(many, "Round and round") }
        ui.waitUntil("all queued", 20_000) { queued().size == many.size && player.now.value?.shuffle == true }
        repeats(Player.REPEAT_MODE_ALL)
        try {
            val order = queued()
            Thread.sleep(1_000)
            assertEquals("mixed once, not twice", order, queued())
            ui.runOnUiThread { player.jumpTo(player.queue.value.entries.last()) }
            // The new round can show for a moment before the old one is gone.
            ui.waitUntil("a new order", 20_000) { queued().let { it != order && it.size == order.size && it.toSet() == order.toSet() } }
            val mixed = player.queue.value
            assertTrue(
                "at ${mixed.index} of ${mixed.entries.size}",
                mixed.index == order.lastIndex && mixed.entries.map { it.entry }.takeLast(2) == order.takeLast(2),
            )
        } finally {
            repeats(Player.REPEAT_MODE_OFF)
            ui.runOnUiThread { player.toggle() }
        }
    }

    @Test
    fun aHugeListIsQueuedAroundTheSongThatWasPicked() {
        ui.waitFor(hasTestTag("tab-Home"), 30_000)
        ui.waitUntil("the library", 60_000) { ui.model.catalog.value?.songs.orEmpty().size > 8 }
        val songs = ui.model.catalog.value!!.songs.take(9)
        val huge = List(15_000) { songs[it % songs.size] }
        val player = ui.model.player
        fun place() = player.queue.value.run { entries.getOrNull(index)?.place }
        for (at in listOf(0, 7_001, 11_999)) {
            ui.runOnUiThread { player.play(huge, at, "Huge $at") }
            ui.waitUntil("song $at", 60_000) { player.queue.value.entries.firstOrNull()?.from == "Huge $at" && place() == at.toDouble() }
            assertTrue(player.queue.value.entries.size == 5_000)
            assertTrue(player.queue.value.run { entries[index].song.id } == huge[at].id)
        }
        ui.runOnUiThread { player.shuffled(huge, "Huge, mixed") }
        ui.waitUntil("mixed", 60_000) { player.queue.value.entries.let { it.size == 5_000 && it.first().from == "Huge, mixed" } }
        ui.runOnUiThread { player.toggle(); player.play(songs.take(2), 0, "Short") }
        ui.waitUntil("a short one again", 60_000) { player.queue.value.entries.size == 2 }
        ui.runOnUiThread { player.toggle() }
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
}
