package crate.app

import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.graphics.BitmapFactory
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaBrowser
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionToken
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.util.concurrent.ListenableFuture
import crate.app.data.Recent
import crate.app.play.PlaybackService
import crate.app.play.PlayerWidget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit

/** Runs signed in: the library as Android Auto browses it, and the home screen widget. */
@RunWith(AndroidJUnit4::class)
class OutsideTest {
    @get:Rule
    val ui = createAndroidComposeRule<MainActivity>()

    private fun <T> main(block: () -> T): T {
        var result: T? = null
        ui.runOnUiThread { result = block() }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    private fun <T> ListenableFuture<T>.wait(): T = get(20, TimeUnit.SECONDS)

    /** A launcher that shows the player, as far as this app can tell: a stranger. */
    @Test
    fun strangersCanPressTheButtonsOnly() = main {
        val player = ExoPlayer.Builder(ui.activity).build()
        val session = MediaLibrarySession.Builder(ui.activity, player, object : MediaLibrarySession.Callback {}).setId("test").build()
        try {
            fun commands(trusted: Boolean) = PlaybackService.allow(
                session, MediaSession.ControllerInfo.createTestOnlyControllerInfo("some.launcher", 1, 1, 0, 0, trusted, Bundle.EMPTY, true),
            ).availablePlayerCommands
            val stranger = commands(trusted = false)
            listOf(
                Player.COMMAND_PLAY_PAUSE, Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_PREVIOUS,
                Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM, Player.COMMAND_GET_METADATA,
            ).forEach { assertTrue("command $it", stranger.contains(it)) }
            assertFalse(stranger.contains(Player.COMMAND_SET_MEDIA_ITEM) || stranger.contains(Player.COMMAND_CHANGE_MEDIA_ITEMS))
            assertTrue(commands(trusted = true).contains(Player.COMMAND_CHANGE_MEDIA_ITEMS))
        } finally {
            session.release()
            player.release()
        }
    }

    /** An album on the home screen: a tap plays it, and another one goes on with it instead of starting over. */
    @Test
    fun aTapOnTheHomeScreenPlaysTheAlbum() = ui.explaining {
        ui.waitFor(hasTestTag("tab-Library"), 30_000)
        ui.waitUntil("the library", 60_000) { ui.model.catalog.value?.albums.orEmpty().any { it.name == "Continuous" } }
        val library = ui.model.catalog.value!!
        val album = library.albums.first { it.name == "Continuous" }
        fun tap() = ui.runOnUiThread { ui.activity.startActivity(Pins.intent(ui.activity, Recent.Kind.ALBUM, album.id)) }
        fun playing(title: String) = ui.model.player.now.value?.let { it.isPlaying && it.song.title == title } == true
        val titles = library.songsOf(album).map { it.title }
        // Something else is in the queue first.
        main { ui.model.player.play(library.songs.filter { it.albumId != album.id }.take(1), 0, "Something else") }
        ui.waitUntil("something else", 20_000) { ui.model.player.now.value?.song?.albumId.let { it != null && it != album.id } }
        tap()
        ui.waitUntil("its first song plays", 20_000) { playing(titles[0]) }
        main { ui.model.player.next() }
        ui.waitUntil("the second one plays", 20_000) { playing(titles[1]) }
        main { ui.model.player.toggle() }
        ui.waitUntil("paused", 10_000) { ui.model.player.now.value?.isPlaying == false }
        tap()
        ui.waitUntil("the second one goes on", 20_000) { playing(titles[1]) }
        main { ui.model.player.toggle() }
    }

    @Test
    fun carAndWidget() = ui.explaining {
        ui.waitFor(hasTestTag("tab-Library"), 30_000)
        val app = ui.activity.applicationContext
        val browser = main { MediaBrowser.Builder(app, SessionToken(app, ComponentName(app, PlaybackService::class.java))).buildAsync() }.wait()
        fun list(id: String) = main { browser.getChildren(id, 0, 500, null) }.wait().value!!

        val root = main { browser.getLibraryRoot(null) }.wait().value!!
        val tabs = list(root.mediaId)
        assertEquals(listOf("Jump back in", "Playlists", "Albums", "Favourites"), tabs.map { it.mediaMetadata.title.toString() })
        val first = list(tabs[0].mediaId)
        assertEquals("Shuffle all", first.first().mediaMetadata.title.toString())
        val album = list(tabs[2].mediaId).single { it.mediaMetadata.title == "Continuous" }
        val cover = app.contentResolver.openInputStream(album.mediaMetadata.artworkUri!!)!!.use { BitmapFactory.decodeStream(it) }
        assertTrue("a real cover", cover.width > 100)
        val songs = list(album.mediaId)
        assertEquals(listOf("Part 1", "Part 2", "Part 3"), songs.map { it.mediaMetadata.title.toString() })

        fun choose(item: MediaItem) = main {
            browser.setMediaItem(item)
            browser.prepare()
            browser.play()
        }
        val shortcuts = list(tabs[2].mediaId).associateBy { it.mediaMetadata.title.toString() }
        val artists = list(shortcuts.getValue("Artists").mediaId)
        assertTrue("artists to pick from", artists.isNotEmpty())
        val theirs = list(artists.first().mediaId)
        assertEquals("Shuffle", theirs.first().mediaMetadata.title.toString())
        assertTrue("their albums", theirs.drop(1).isNotEmpty() && theirs.drop(1).all { it.mediaMetadata.isBrowsable == true })
        assertTrue("newest albums", list(shortcuts.getValue("Recently added").mediaId).isNotEmpty())

        choose(songs[1])
        ui.waitUntil("the album plays from its second song", 20_000) {
            ui.model.player.queue.value.entries.size == 3 && ui.model.player.now.value?.let { it.song.title == "Part 2" && it.isPlaying } == true
        }
        choose(MediaItem.Builder().setRequestMetadata(MediaItem.RequestMetadata.Builder().setSearchQuery("low tide").build()).build())
        ui.waitUntil("the album that was asked for", 20_000) { ui.model.player.now.value?.song?.album == "Low Tide" }
        // As if the list had got shorter since it was shown.
        val moved = songs[2].mediaId.replace("#2:", "#1:")
        assertTrue("says which song", moved != songs[2].mediaId)
        choose(songs[2].buildUpon().setMediaId(moved).build())
        ui.waitUntil("the chosen song, not the one in its place", 20_000) { ui.model.player.now.value?.song?.title == "Part 3" }
        choose(songs[0])
        ui.waitUntil("the first song again", 20_000) { ui.model.player.now.value?.song?.title == "Part 1" }

        val host = AppWidgetHost(app, 1)
        val manager = AppWidgetManager.getInstance(app)
        val id = host.allocateAppWidgetId()
        try {
            assertTrue(manager.bindAppWidgetIdIfAllowed(id, ComponentName(app, PlayerWidget::class.java)))
            val widget = main {
                host.startListening()
                host.createView(app, id, manager.getAppWidgetInfo(id)).also {
                    val dp = app.resources.displayMetrics.density
                    ui.activity.addContentView(it, FrameLayout.LayoutParams(-1, (90 * dp).toInt(), Gravity.CENTER))
                }
            }
            fun title() = main { widget.findViewById<TextView>(R.id.widget_title)?.text?.toString() }
            ui.waitUntil("the song on the widget", 20_000) { title() == "Part 1" }
            Thread.sleep(500)
            ui.shot("16-widget")
            main { widget.findViewById<View>(R.id.widget_next).performClick() }
            ui.waitUntil("the next song on the widget", 20_000) { title() == "Part 2" }
            main { widget.findViewById<View>(R.id.widget_play).performClick() }
            ui.waitUntil("a pause from the widget", 10_000) { ui.model.player.now.value?.isPlaying == false }
        } finally {
            host.deleteAppWidgetId(id)
            main { browser.release() }
        }

        ui.tapTab("Library")
        ui.tap(hasTestTag("mini-player"))
        ui.waitFor(hasContentDescription("Close player"))
        shell("settings put system accelerometer_rotation 0")
        shell("settings put system user_rotation 1")
        try {
            ui.waitUntil("the phone on its side", 15_000) { app.resources.displayMetrics.let { it.widthPixels > it.heightPixels } }
            Thread.sleep(2_000)
            ui.waitFor(hasContentDescription("Queue"))
            ui.shot("17-sideways")
        } finally {
            shell("settings put system user_rotation 0")
        }
    }
}
