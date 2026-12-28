package crate.app

import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Runs after ListeningTest, once the app has been killed: the queue and the place in it are still there. */
@RunWith(AndroidJUnit4::class)
class ResumeTest {
    @get:Rule
    val ui = createAndroidComposeRule<MainActivity>()

    @Test
    fun picksUpWhereItStopped() {
        ui.waitFor(hasText("Pick up where you left off"), 30_000)
        val queue = ui.model.player.queue.value
        assertEquals(listOf("Part 2", "Part 1", "Part 2", "Part 3", "Part 1"), queue.entries.take(10).map { it.song.title })
        assertEquals(1, queue.index)
        var at = 0L
        ui.runOnUiThread { at = ui.model.player.positionMs }
        assertTrue("stopped a few seconds in, was $at", at in 2_000..7_000)
        assertFalse("must not start by itself", ui.model.player.now.value!!.isPlaying)
        ui.shot("15-resume")
        ui.tap(hasContentDescription("Resume"))
        ui.waitUntil(15_000) { ui.model.player.now.value!!.isPlaying }
        ui.runOnUiThread { assertTrue("goes on from there", ui.model.player.positionMs >= at) }
    }
}
