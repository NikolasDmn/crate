package crate.app

import android.accessibilityservice.AccessibilityService
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import crate.app.data.Updates
import crate.core.AppRelease
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Fetches builds from on-device.sh's own web server and stops where Android asks the person. */
@RunWith(AndroidJUnit4::class)
class UpdateTest {
    @get:Rule
    val ui = createAndroidComposeRule<MainActivity>()

    private fun offer(build: Int, path: String): Updates.State {
        val updates = ui.model.graph.updates
        ui.runOnUiThread { updates.install(AppRelease(build, "http://10.0.2.2:8001/$path")) }
        ui.waitUntil("build $build fetched", 60_000) { updates.state.value !is Updates.State.Fetching }
        return updates.state.value
    }

    @Test
    fun handsOverOnlyBuildsWithItsOwnKey() {
        val other = offer(98, "androidTest/debug/app-debug-androidTest.apk")
        assertTrue("another app is refused: $other", other is Updates.State.Foreign)
        val missing = offer(97, "nothing.apk")
        assertTrue("$missing", missing is Updates.State.Failed)
        ui.tapTab("Home")
        ui.tapButton("Settings")
        ui.scrollTo("Daily update check")
        ui.waitFor(hasText("Download stopped", substring = true))

        val mine = offer(99, "debug/app-debug.apk")
        assertTrue("its own build is accepted: $mine", mine is Updates.State.Ready)
        // Android's own page is in front now, about installing from this app.
        val before = System.currentTimeMillis()
        while (shell("dumpsys activity activities").lines().none { "topResumedActivity" in it && "io.github.nikolasdmn.crate" !in it }) {
            assertTrue("Android asks about installing", System.currentTimeMillis() - before < 15_000)
            Thread.sleep(500)
        }
        instrumentation.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
        instrumentation.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
    }
}
