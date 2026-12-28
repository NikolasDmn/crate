package crate.app.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.ColorUtils
import androidx.palette.graphics.Palette
import coil3.SingletonImageLoader
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.toBitmap
import crate.app.Cover
import crate.app.R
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
) = Box(
    modifier.size(size).clip(CircleShape).background(fill).clickable(role = Role.Button, onClick = onClick),
    contentAlignment = Alignment.Center,
) { Icon(id, name, color = color, size = icon) }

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
    var tone by remember { mutableStateOf(Color(0xFF38332F)) }
    LaunchedEffect(coverId) {
        if (coverId == null) return@LaunchedEffect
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
    return tone
}

fun Color.shade(amount: Float) = Color(red * amount, green * amount, blue * amount, 1f)

fun clock(ms: Long): String {
    val seconds = ms.coerceAtLeast(0) / 1000
    val h = seconds / 3600
    val rest = "%d:%02d".format(seconds / 60 % 60, seconds % 60)
    return if (h > 0) "%d:%02d:%02d".format(h, seconds / 60 % 60, seconds % 60) else rest
}

@Composable
fun Notice(text: String, modifier: Modifier = Modifier) = Box(
    modifier.clip(RoundedCornerShape(12.dp)).background(Raised).padding(14.dp),
) { Label(text, size = 15.sp, lines = 5) }
