package crate.app

import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import java.io.File
import java.net.URL

typealias Ui = AndroidComposeTestRule<ActivityScenarioRule<MainActivity>, MainActivity>

val instrumentation = InstrumentationRegistry.getInstrumentation()

fun shell(command: String): String =
    ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
        .bufferedReader().use { it.readText() }

fun Ui.shown(what: SemanticsMatcher) = onAllNodes(what).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()

fun Ui.waitFor(what: SemanticsMatcher, ms: Long = 15_000) = waitUntil("shown: ${what.description}", ms) { shown(what) }

fun Ui.tap(what: SemanticsMatcher) {
    waitFor(what)
    onAllNodes(what).onFirst().performClick()
}

fun Ui.tapText(text: String) = tap(hasText(text))
fun Ui.tapButton(name: String) = tap(hasContentDescription(name))
fun Ui.tapTab(name: String) = tap(hasTestTag("tab-$name"))

/** Brings a row of a long page into view. */
fun Ui.scrollTo(row: String) {
    waitFor(hasScrollToNodeAction())
    onAllNodes(hasScrollToNodeAction()).onFirst().performScrollToNode(hasText(row, substring = true))
}

/** Opens one of the pages of Settings and brings a row into view. */
fun Ui.findSetting(part: SettingsPart, row: String) {
    tapTab("Home")
    runOnUiThread { model.open(Page.OfSettings(part)) }
    waitFor(hasText(part.title))
    waitUntil("its rows", 10_000) { onAllNodes(hasScrollToNodeAction()).fetchSemanticsNodes().size == 1 }
    scrollTo(row)
}

val Ui.model get() = ViewModelProvider(activity)[AppModel::class.java]

fun Ui.shot(name: String) {
    waitForIdle()
    Thread.sleep(700) // covers fade in
    val folder = File(instrumentation.targetContext.getExternalFilesDir(null), "shots").apply { mkdirs() }
    val picture = instrumentation.uiAutomation.takeScreenshot() ?: return
    File(folder, "$name.png").outputStream().use { picture.compress(Bitmap.CompressFormat.PNG, 100, it) }
}

/** Asks the test server itself, past the app. */
fun ask(method: String, query: String = ""): JSONObject =
    JSONObject(URL("http://10.0.2.2:4533/rest/$method?u=tester&p=tester-password&v=1.16.1&c=test&f=json$query").readText())
        .getJSONObject("subsonic-response")

/** The titles on a playlist, as the server has it, or null when there is no such playlist. */
fun onServer(playlist: String): List<String>? {
    val lists = ask("getPlaylists").getJSONObject("playlists").optJSONArray("playlist") ?: return null
    val id = (0 until lists.length()).map { lists.getJSONObject(it) }.firstOrNull { it.getString("name") == playlist }?.getString("id") ?: return null
    // It can be deleted between the two questions.
    val songs = (ask("getPlaylist", "&id=$id").optJSONObject("playlist") ?: return null).optJSONArray("entry") ?: return emptyList()
    return (0 until songs.length()).map { songs.getJSONObject(it).getString("title") }
}

/** Leaves what was on the screen in the log when [steps] fail. */
fun Ui.explaining(steps: () -> Unit) = try {
    steps()
} catch (e: Throwable) {
    val texts = runCatching {
        onAllNodes(SemanticsMatcher("any") { true }).fetchSemanticsNodes().flatMap { node ->
            node.config.getOrElse(SemanticsProperties.Text) { emptyList() }.map { it.text } +
                node.config.getOrElse(SemanticsProperties.ContentDescription) { emptyList() }.map { "[$it]" }
        }
    }.getOrElse { listOf("$it") }
    android.util.Log.i("crate-test", "SCREEN ${texts.joinToString(" | ").take(3_000)}")
    android.util.Log.i("crate-test", "PLAYER ${runCatching { model.player.now.value?.let { "${it.song.title}: playing=${it.isPlaying} loading=${it.isLoading}" } }}")
    throw e
}
