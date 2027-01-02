package crate.app

import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import crate.app.data.PhoneCopy
import crate.app.play.LookAhead
import crate.app.play.songUri
import crate.app.play.toMediaItem
import crate.core.AutoKeep
import crate.core.Song
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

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

            // The app's own player doesn't wait for a song that can't come, when a later one is here.
            val absent = songs.first { it !in fresh }
            ui.runOnUiThread { graph.downloads.remove(listOf(absent)) }
            ui.waitUntil("its copy is gone", 30_000) { !graph.downloads.copies.value.has(absent) }
            graph.forgetStream(graph.downloads.key(absent.id))
            val here = fresh.drop(2).maxBy { it.durationMs }
            ui.runOnUiThread { ui.model.player.play(listOf(absent, here), 0, "A tunnel") }
            ui.waitUntil("the song that is here plays", 20_000) { ui.model.player.now.value?.let { it.isPlaying && it.song.id == here.id } == true }

            // With nothing here to go on with, it waits for the connection. These songs are short, and
            // the connection can be back before the phone says so, hence several.
            ui.runOnUiThread { ui.model.player.play(List(10) { absent }, 0, "A longer tunnel") }
            ui.waitUntil("it can't load", 20_000) { ui.model.player.problem.value != null }
        } finally {
            shell("svc wifi enable")
            shell("svc data enable")
            // The tests after this one share the emulator, and it takes a while to join again.
            for (i in 1..60) {
                if ("connected to" in shell("cmd wifi status")) break
                Thread.sleep(1_000)
            }
        }
        ui.waitUntil("music comes back by itself", 60_000) {
            ui.model.player.now.value?.isPlaying == true
        }
    }

    /** Hands out [real] a little at a time, and calls [before] each time. */
    private class Slow(private val real: DataSource, private val before: () -> Unit, private val closed: () -> Unit = {}) : DataSource by real {
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            before()
            return real.read(buffer, offset, minOf(length, 1_024))
        }

        override fun close() {
            closed()
            real.close()
        }
    }

    @Test
    fun aPickedSongGetsTheWholeConnection() {
        ui.waitFor(hasTestTag("tab-Home"), 30_000)
        ui.waitUntil("the library", 60_000) { ui.model.catalog.value?.songs.orEmpty().size > 8 }
        val songs = ui.model.catalog.value!!.songs
        val list = songs.filter { it.durationMs in 7_000..9_000 }.take(1) + songs.filter { it.durationMs in 2_000..4_000 }.take(3)
        assertEquals(4, list.size)
        ui.runOnUiThread { graph.downloads.remove(list) }
        ui.waitUntil("the copies are gone", 30_000) { list.none { graph.downloads.copies.value.has(it) } }
        val keys = list.map { graph.downloads.key(it.id) }
        keys.forEach(graph::forgetStream)

        val reads = AtomicInteger()
        val closed = AtomicInteger()
        val stuck = AtomicBoolean()
        val ahead = CacheDataSource.Factory().setCache(graph.streamSource.createDataSource().cache).setUpstreamDataSourceFactory {
            Slow(graph.source.createDataSource(), { reads.incrementAndGet(); Thread.sleep(200) }, { closed.incrementAndGet() })
        }
        val scope = CoroutineScope(Dispatchers.Main)
        lateinit var player: ExoPlayer
        try {
            ui.runOnUiThread {
                player = ExoPlayer.Builder(ui.activity)
                    .setMediaSourceFactory(DefaultMediaSourceFactory(DataSource.Factory {
                        Slow(graph.source.createDataSource(), { while (stuck.get()) Thread.sleep(50) })
                    }))
                    .setLoadControl(DefaultLoadControl.Builder().setBufferDurationsMs(5_500, 5_500, 500, 500).build()).build()
                player.setMediaItems(list.map(::item))
                player.prepare()
                player.play()
                scope.launch { LookAhead(ui.activity, graph, ahead::createDataSource).run { player } }
            }
            ui.waitUntil("a song is fetched ahead", 20_000) { reads.get() > 1 }
            val before = closed.get()
            stuck.set(true)
            ui.runOnUiThread { player.seekToDefaultPosition(3) }
            ui.waitUntil("fetching ahead stops", 10_000) { closed.get() > before }
            val then = reads.get()
            Thread.sleep(1_500)
            assertEquals("nothing else is fetched while the picked song loads", then, reads.get())
            stuck.set(false)
            var plays = false
            ui.waitUntil("the picked song plays", 20_000) {
                ui.runOnUiThread { plays = player.playbackState != Player.STATE_BUFFERING && player.playerError == null }
                plays
            }
        } finally {
            stuck.set(false)
            ui.runOnUiThread {
                scope.cancel()
                player.release()
            }
            keys.forEach(graph::forgetStream)
        }
    }

    @Test
    fun aMissingSongIsPassedOver() {
        ui.waitFor(hasTestTag("tab-Home"), 30_000)
        ui.waitUntil("the library", 60_000) { ui.model.catalog.value?.songs.orEmpty().size > 8 }
        val song = ui.model.catalog.value!!.songs.first { it.durationMs in 7_000..9_000 }
        val missing = song.copy(id = "00000000000000000000000000000000", title = "Not there")
        ui.runOnUiThread { ui.model.player.play(listOf(missing, song), 0, "Two songs") }
        ui.waitUntil("the next song plays", 30_000) { ui.model.player.now.value?.let { it.isPlaying && it.song.id == song.id } == true }
    }

    /** Navidrome answers for a song it doesn't have with a message, and a code that says all is well. */
    @Test
    fun aMessageIsNotKeptAsASong() {
        ui.waitFor(hasTestTag("tab-Home"), 30_000)
        ui.waitUntil("the library", 60_000) { ui.model.catalog.value?.songs.orEmpty().size > 8 }
        val missing = ui.model.catalog.value!!.songs.first().copy(id = "00000000000000000000000000000001", title = "Not there")
        fun state() = graph.downloads.copies.value[missing.id]?.state
        ui.runOnUiThread { graph.downloads.download(listOf(missing)) }
        try {
            ui.waitUntil("the download ends", 90_000) { state() == PhoneCopy.State.FAILED || state() == PhoneCopy.State.DONE }
            assertEquals(PhoneCopy.State.FAILED, state())
        } finally {
            ui.runOnUiThread { graph.downloads.remove(listOf(missing)) }
            ui.waitUntil("nothing is left of it", 30_000) { state() == null }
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
}
