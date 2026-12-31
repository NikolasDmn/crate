package crate.app.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.media.audiofx.AudioEffect
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import crate.app.AppModel
import crate.app.play.PlaybackService
import crate.core.Equaliser
import crate.core.Tone
import kotlin.math.roundToInt

private val speeds = listOf(0.5f, 0.75f, 0.9f, 1f, 1.1f, 1.25f, 1.5f, 2f)

private val overlaps = listOf(0, 3, 6, 10)

private val levels = listOf(-4 to "Quieter", 0 to "Standard", 4 to "Louder")

/** Everything that changes how music sounds. As installed, only the volume of loud songs is touched. */
@Composable
fun SoundScreen(model: AppModel) {
    val choices by model.graph.settings.choices.collectAsStateWithLifecycle()
    val output by model.graph.outputs.now.collectAsStateWithLifecycle()
    val tone = choices.tones[output.key] ?: Tone()
    fun set(next: Tone) = model.graph.settings.change { it.copy(tones = it.tones + (output.key to next)) }

    LazyColumn(Modifier.fillMaxSize().statusBarsPadding(), contentPadding = PaddingValues(bottom = 24.dp)) {
        item { TopBar("Sound", model::back) }
        item {
            Toggle("Even volume", "Louder songs are turned down to match. Albums keep their own quiet and loud parts.", choices.evenVolume) { on ->
                model.graph.settings.change { it.copy(evenVolume = on) }
            }
        }
        if (choices.evenVolume) item {
            Row(Modifier.padding(horizontal = 16.dp, vertical = 4.dp), Arrangement.spacedBy(8.dp)) {
                levels.forEach { (db, name) ->
                    Chip(name, choices.level == db) { model.graph.settings.change { it.copy(level = db) } }
                }
            }
        }
        item {
            Toggle("Equaliser", "For ${output.name}. Other headphones and speakers keep their own.", tone.on) { on -> set(tone.copy(on = on)) }
        }
        if (tone.on) {
            item {
                LazyRow(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(Tone.PRESETS.entries.toList(), key = { it.key }) { (name, bands) ->
                        Chip(name, tone.bands == bands) { set(tone.copy(bands = bands)) }
                    }
                }
            }
            item {
                Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp)) {
                    Equaliser.BANDS.forEachIndexed { i, pitch ->
                        Band(pitch, tone.bands[i], Modifier.weight(1f)) { value ->
                            // Read again: two fingers can move two bands at once.
                            model.graph.settings.change {
                                val latest = it.tones[output.key] ?: tone
                                it.copy(tones = it.tones + (output.key to latest.copy(bands = latest.bands.toMutableList().apply { this[i] = value })))
                            }
                        }
                    }
                }
            }
            item {
                Label("Turning a band up turns the rest down a little, so nothing distorts.", Modifier.padding(horizontal = 16.dp), 14.sp, color = Muted, lines = 2)
            }
        }
        item { PhoneEqualiser(model) }
        item { Heading("Speed") }
        item {
            LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(speeds) { speed ->
                    Chip(if (speed == 1f) "Normal" else "${"$speed".removeSuffix(".0")}×", choices.speed == speed) {
                        model.graph.settings.change { it.copy(speed = speed) }
                    }
                }
            }
        }
        item { Label("Voices and notes keep their pitch.", Modifier.padding(horizontal = 16.dp, vertical = 10.dp), 14.sp, color = Muted) }
        item {
            Toggle("Skip silence", "Jumps over long quiet stretches, such as the wait before a hidden track.", choices.skipSilence) { on ->
                model.graph.settings.change { it.copy(skipSilence = on) }
            }
        }
        item { Heading("Crossfade") }
        item {
            LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(overlaps) { seconds ->
                    Chip(if (seconds == 0) "Off" else "$seconds s", choices.crossfade == seconds) {
                        model.graph.settings.change { it.copy(crossfade = seconds) }
                    }
                }
            }
        }
        item { Label("Songs of one album are never mixed.", Modifier.padding(horizontal = 16.dp, vertical = 10.dp), 14.sp, color = Muted) }
    }
}

/** One slider, standing up. Goes in steps of half a decibel. */
@Composable
private fun Band(pitch: Int, value: Float, modifier: Modifier, change: (Float) -> Unit) {
    val set by rememberUpdatedState(change)
    val current by rememberUpdatedState(value)
    val shown by animateFloatAsState(value, label = "band")
    val name = if (pitch >= 1000) "${pitch / 1000}k" else "$pitch"
    fun step(raw: Float) = ((raw * 2).roundToInt() / 2f).coerceIn(-Equaliser.RANGE, Equaliser.RANGE)
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Label(if (value > 0) "+${"$value".removeSuffix(".0")}" else "$value".removeSuffix(".0").replace("-", "−"), size = 12.sp, color = Muted)
        Canvas(
            Modifier.fillMaxWidth().height(190.dp)
                .semantics {
                    contentDescription = if (pitch >= 1000) "${pitch / 1000} kilohertz" else "$pitch hertz"
                    stateDescription = "$value decibels"
                    progressBarRangeInfo = ProgressBarRangeInfo(value, -Equaliser.RANGE..Equaliser.RANGE, 47)
                    setProgress { set(step(it)); true }
                }
                .pointerInput(Unit) {
                    val edge = 12.dp.toPx()
                    fun at(y: Float) = step(Equaliser.RANGE - (y - edge) / (size.height - 2 * edge) * 2 * Equaliser.RANGE)
                    awaitEachGesture {
                        // Taken from the page, which would scroll otherwise.
                        val down = awaitFirstDown().also { it.consume() }
                        fun move(y: Float) = at(y).let { if (it != current) set(it) }
                        move(down.position.y)
                        drag(down.id) { change ->
                            move(change.position.y)
                            change.consume()
                        }
                    }
                },
        ) {
            val edge = 12.dp.toPx()
            val y = edge + (Equaliser.RANGE - shown) / (2 * Equaliser.RANGE) * (size.height - 2 * edge)
            val thick = 4.dp.toPx()
            drawLine(Track, Offset(center.x, edge), Offset(center.x, size.height - edge), thick, StrokeCap.Round)
            drawLine(Accent, center, Offset(center.x, y), thick, StrokeCap.Round)
            drawCircle(Paper, 8.dp.toPx(), Offset(center.x, y))
        }
        Label(name, size = 12.sp, color = Muted)
    }
}

/** Not every phone has one. Then there is nothing to show. */
@Composable
private fun PhoneEqualiser(model: AppModel) {
    val context = LocalContext.current
    val equaliser = remember {
        Intent(AudioEffect.ACTION_DISPLAY_AUDIO_EFFECT_CONTROL_PANEL)
            .putExtra(AudioEffect.EXTRA_AUDIO_SESSION, PlaybackService.audioSession)
            .putExtra(AudioEffect.EXTRA_PACKAGE_NAME, context.packageName)
            .putExtra(AudioEffect.EXTRA_CONTENT_TYPE, AudioEffect.CONTENT_TYPE_MUSIC)
            .takeIf { it.resolveActivity(context.packageManager) != null }
    }
    if (equaliser != null) Choice("Your phone’s own sound settings", "Opens the ones that came with it") {
        try {
            context.startActivity(equaliser)
        } catch (e: ActivityNotFoundException) {
            model.say("Your phone’s sound settings didn’t open")
        }
    }
}
