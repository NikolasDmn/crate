package crate.app

import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.media3.common.Player
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import crate.app.play.PlaybackService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URL
import java.nio.ByteBuffer

/**
 * One listening session, against the server from testservers/start.py on the host:
 * sign in, hear a gapless album with the screen off, download it, hear it again
 * with every network off.
 *
 * "Continuous" is one signal cut into three files. The samples the player sends
 * to the audio output must be that signal, with nothing added or missing.
 */
@RunWith(AndroidJUnit4::class)
class ListeningTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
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
    fun signInPlayWithScreenOffThenOffline() {
        val original = URL("http://10.0.2.2:8000/continuous.pcm").readBytes()

        shot("1-sign-in")
        ui.onNodeWithContentDescription("Server address").performTextInput("http://10.0.2.2:4533")
        ui.onNodeWithContentDescription("Name").performTextInput("tester")
        ui.onNodeWithContentDescription("Password").performTextInput("tester-password")
        ui.onNodeWithTag("sign-in").performClick()
        ui.waitUntil(30_000) { shown(hasText("Continuous")) }
        Thread.sleep(2_000)
        shot("2-library")

        ui.onNodeWithText("Continuous").performClick()
        ui.waitUntil(15_000) { shown(hasText("Part 3")) }
        ui.onNodeWithContentDescription("Play album").performClick()
        ui.waitUntil(20_000) { ear.isPlaying }
        Thread.sleep(1_000)
        shot("3-album")
        ui.onNodeWithTag("mini-player").performClick()
        ui.waitUntil(5_000) { shown(hasContentDescription("Close player")) }
        Thread.sleep(1_000)
        shot("4-player")

        shell("input keyevent KEYCODE_SLEEP")
        Thread.sleep(1_500)
        assertFalse("the screen must be off", interactive())
        ear.waitForEnd()
        assertFalse("the screen must have stayed off", interactive())
        ear.check(original)

        shell("input keyevent KEYCODE_WAKEUP")
        shell("wm dismiss-keyguard")
        Thread.sleep(2_000)
        ui.onNodeWithContentDescription("Close player").performClick()
        ui.waitUntil(5_000) { shown(hasText("Download")) }
        ui.onNodeWithText("Download").performClick()
        ui.waitUntil(60_000) { shown(hasText("On this phone")) }
        shot("5-downloaded")

        shell("svc wifi disable")
        shell("svc data disable")
        Thread.sleep(3_000)
        ui.activityRule.scenario.recreate()
        ui.waitUntil(30_000) { shown(hasContentDescription("Play album")) }
        ear.clear()
        ui.onNodeWithContentDescription("Play album").performClick()
        ui.waitUntil(10_000) { ear.isPlaying }
        ear.waitForEnd()
        ear.check(original)

        ui.onNodeWithContentDescription("Back").performClick()
        ui.waitUntil(30_000) { shown(hasText("Can’t reach your server", substring = true)) }
        ui.onNodeWithText("On this phone").performClick()
        ui.waitUntil(5_000) { shown(hasText("Continuous")) && !shown(hasText("Field Notes")) }
        shot("6-offline")
    }

    private fun shown(what: androidx.compose.ui.test.SemanticsMatcher) =
        ui.onAllNodes(what).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()

    private fun interactive() =
        instrumentation.targetContext.getSystemService(PowerManager::class.java).isInteractive

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
            .bufferedReader().use { it.readText() }

    private fun shot(name: String) {
        ui.waitForIdle()
        val folder = File(instrumentation.targetContext.getExternalFilesDir(null), "shots").apply { mkdirs() }
        val picture = instrumentation.uiAutomation.takeScreenshot() ?: return
        File(folder, "$name.png").outputStream().use { picture.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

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
