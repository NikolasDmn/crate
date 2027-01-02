package crate.app.ui

import androidx.annotation.DrawableRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.ColorUtils
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.palette.graphics.Palette
import coil3.SingletonImageLoader
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.toBitmap
import crate.app.Cover
import crate.app.R
import crate.app.AppModel
import crate.app.SongMenu
import crate.app.data.PhoneCopy
import crate.core.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun Icon(@DrawableRes id: Int, name: String?, modifier: Modifier = Modifier, color: Color = Paper, size: Dp = 24.dp) =
    Icon(painterResource(id), name, modifier.size(size), color)

@Composable
fun IconButton(
    @DrawableRes id: Int,
    name: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    color: Color = Paper,
    icon: Dp = 24.dp,
    size: Dp = 48.dp,
    fill: Color = Color.Transparent,
) {
    val touch = remember { MutableInteractionSource() }
    val ground by animateColorAsState(fill, label = "fill")
    Box(
        modifier.size(size).gives(touch).clip(CircleShape).background(ground)
            .clickable(touch, LocalIndication.current, role = Role.Button, onClick = onClick).semantics { contentDescription = name },
        contentAlignment = Alignment.Center,
    ) { ChangingIcon(id, color, icon) }
}

/** An album cover. Albums without one get the crate mark on a plain ground. */
@Composable
fun CoverArt(coverId: String?, modifier: Modifier = Modifier, corner: Dp = 6.dp) = Box(
    modifier.aspectRatio(1f).clip(RoundedCornerShape(corner)).background(Raised),
    contentAlignment = Alignment.Center,
) {
    if (coverId == null) {
        Icon(R.drawable.ic_logo_plain, null, color = Color(0xFF6A645E), size = 28.dp)
    } else {
        AsyncImage(model = Cover(coverId), contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.matchParentSize())
    }
}

/** A dark tone from the cover, deep enough that white text always reads on it. */
@Composable
fun coverTone(coverId: String?): Color {
    val context = LocalContext.current
    val plain = Color(0xFF38332F)
    var tone by remember { mutableStateOf(plain) }
    LaunchedEffect(coverId) {
        // Not the colour of the song before.
        if (coverId == null) return@LaunchedEffect run { tone = plain }
        val request = ImageRequest.Builder(context).data(Cover(coverId)).size(96).allowHardware(false).build()
        val result = SingletonImageLoader.get(context).execute(request) as? SuccessResult ?: return@LaunchedEffect
        tone = withContext(Dispatchers.Default) {
            val palette = Palette.from(result.image.toBitmap()).generate()
            val swatch = palette.vibrantSwatch ?: palette.darkVibrantSwatch ?: palette.mutedSwatch ?: palette.dominantSwatch
            val hsl = swatch?.hsl?.copyOf() ?: floatArrayOf(20f, 0.05f, 0.2f)
            hsl[1] = hsl[1].coerceAtMost(0.38f)
            hsl[2] = 0.27f
            Color(ColorUtils.HSLToColor(hsl))
        }
    }
    // Slides from one song's colour to the next.
    return animateColorAsState(tone, tween(450), label = "tone").value
}

fun Color.shade(amount: Float) = Color(red * amount, green * amount, blue * amount, 1f)

fun clock(ms: Long): String {
    val seconds = ms.coerceAtLeast(0) / 1000
    val h = seconds / 3600
    val rest = "%d:%02d".format(seconds / 60 % 60, seconds % 60)
    return if (h > 0) "%d:%02d:%02d".format(h, seconds / 60 % 60, seconds % 60) else rest
}

fun songs(count: Int) = if (count == 1) "1 song" else "$count songs"

fun size(bytes: Long): String = when {
    bytes >= 10_000_000_000 -> "%.0f GB".format(bytes / 1e9)
    bytes >= 1_000_000_000 -> "%.1f GB".format(bytes / 1e9)
    else -> "${(bytes + 500_000) / 1_000_000} MB"
}

/** A playlist's picture: the covers of its first four different albums. */
@Composable
fun Mosaic(songs: List<Song>, modifier: Modifier = Modifier, corner: Dp = 6.dp) {
    val covers = remember(songs) { songs.asSequence().mapNotNull { it.coverId }.distinct().take(4).toList() }
    if (covers.size < 4) {
        CoverArt(covers.firstOrNull(), modifier, corner)
        return
    }
    Column(modifier.aspectRatio(1f).clip(RoundedCornerShape(corner))) {
        covers.chunked(2).forEach { pair ->
            Row(Modifier.weight(1f)) { pair.forEach { CoverArt(it, Modifier.weight(1f), 0.dp) } }
        }
    }
}

@Composable
fun Chip(text: String, on: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) = Box(
    modifier.height(40.dp).clip(RoundedCornerShape(20.dp)).background(if (on) Paper else Raised)
        .clickable(role = Role.Tab, onClick = onClick).semantics { selected = on }.padding(horizontal = 14.dp),
    contentAlignment = Alignment.Center,
) { Label(text, size = 14.5.sp, weight = FontWeight.SemiBold, color = if (on) Ground else Paper) }

@Composable
fun Heading(text: String, modifier: Modifier = Modifier) =
    Label(text, modifier.padding(start = 16.dp, end = 16.dp, top = 22.dp, bottom = 10.dp).semantics { heading() }, 19.sp, FontWeight.Bold)

@Composable
fun Message(text: String) = Label(text, Modifier.padding(horizontal = 16.dp, vertical = 24.dp), color = Muted, lines = 6)

/** The top of a page that is not a tab. */
@Composable
fun TopBar(title: String, back: () -> Unit, end: @Composable () -> Unit = {}) = Row(
    Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically,
) {
    IconButton(R.drawable.ic_back, "Back", back)
    Label(title, Modifier.weight(1f).semantics { heading() }, 22.sp, FontWeight.Bold)
    end()
}

/** One line in a list: a picture, two lines of text, and what fits at the end. */
@Composable
fun Line(
    title: String,
    about: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    color: Color = Paper,
    onLongClick: (() -> Unit)? = null,
    end: @Composable RowScope.() -> Unit = {},
    picture: @Composable BoxScope.() -> Unit,
) = Row(
    modifier.fillMaxWidth().heightIn(min = 62.dp)
        .combinedClickable(role = Role.Button, onLongClick = onLongClick, onClick = onClick).padding(start = 16.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    Box(Modifier.size(46.dp)) { picture() }
    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
        Label(title, weight = FontWeight.SemiBold, color = color)
        if (about.isNotEmpty()) Label(about, size = 14.sp, color = Muted)
    }
    end()
}

/** A song in any list, with its state on this phone and its menu. */
@Composable
fun SongLine(model: AppModel, song: Song, copy: PhoneCopy?, playing: Boolean, menu: SongMenu = SongMenu(song), play: () -> Unit) {
    val picking = model.selected.isNotEmpty()
    val picked = picking && model.selected.any { it.id == song.id }
    Line(
        song.title, song.artist, if (picking) ({ model.select(song) }) else play,
        Modifier.swipesToQueue({ model.queue(song) }, { model.playNext(song) }).then(if (picking) Modifier.semantics { selected = picked } else Modifier),
        if (playing) Accent else Paper, onLongClick = { if (picking) model.select(song) else model.menu = menu },
        end = {
            CopyMark(copy)
            if (picking) PickMark(picked) else IconButton(R.drawable.ic_more, "More for ${song.title}", { model.menu = menu }, color = Muted, icon = 22.dp)
        },
    ) {
        CoverArt(song.coverId)
        if (playing) Box(Modifier.matchParentSize().clip(RoundedCornerShape(6.dp))) {
            val now by model.player.now.collectAsStateWithLifecycle()
            PlayingBars(now?.isPlaying == true)
        }
    }
}

/** The circle that says whether a song is picked. It takes the place of the song's menu. */
@Composable
fun PickMark(picked: Boolean) = Box(Modifier.size(48.dp), Alignment.Center) {
    val shape = Modifier.size(22.dp).clip(CircleShape)
    if (picked) Box(shape.background(Accent), Alignment.Center) { Icon(R.drawable.ic_check, null, color = Ground, size = 16.dp) }
    else Box(shape.border(2.dp, Muted, CircleShape))
}

@Composable
fun CopyMark(copy: PhoneCopy?) {
    when (copy?.state) {
        PhoneCopy.State.DONE -> Image(painterResource(R.drawable.ic_on_phone), "On this phone", Modifier.size(16.dp))
        PhoneCopy.State.FAILED -> Label("Failed", size = 13.sp, color = Accent)
        PhoneCopy.State.DOWNLOADING -> Label("${(copy.fraction * 100).toInt()}%", size = 13.sp, color = Muted)
        else -> Unit
    }
}

/** Asks for a line of text, such as a playlist's name. */
@Composable
fun AskName(title: String, start: String, action: String, onDone: (String?) -> Unit) {
    var name by remember { mutableStateOf(start) }
    AlertDialog(
        onDismissRequest = { onDone(null) },
        containerColor = Raised,
        title = { Label(title, size = 20.sp, weight = FontWeight.Bold) },
        text = {
            OutlinedTextField(
                name, { name = it }, Modifier.fillMaxWidth().semantics { contentDescription = "Name" }, singleLine = true,
                textStyle = TextStyle(fontFamily = Grotesk, fontSize = 17.sp),
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
            )
        },
        confirmButton = {
            TextButton({ onDone(name) }, enabled = name.isNotBlank()) {
                Label(action, weight = FontWeight.Bold, color = if (name.isNotBlank()) Paper else Muted)
            }
        },
        dismissButton = { TextButton({ onDone(null) }) { Label("Cancel") } },
    )
}

@Composable
fun Confirm(title: String, text: String, action: String, keep: String, onDone: (Boolean) -> Unit) = AlertDialog(
    onDismissRequest = { onDone(false) },
    containerColor = Raised,
    title = { Label(title, size = 20.sp, weight = FontWeight.Bold, lines = 2) },
    text = { Label(text, color = Muted, lines = 6) },
    confirmButton = { TextButton({ onDone(true) }, Modifier.testTag("confirm-yes")) { Label(action, weight = FontWeight.Bold) } },
    dismissButton = { TextButton({ onDone(false) }) { Label(keep) } },
)

@Composable
fun Notice(text: String, modifier: Modifier = Modifier) = Box(
    modifier.clip(RoundedCornerShape(12.dp)).background(Raised).padding(14.dp),
) { Label(text, size = 15.sp, lines = 5) }
