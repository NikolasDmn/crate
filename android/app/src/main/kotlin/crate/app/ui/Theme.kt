package crate.app.ui

import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import crate.app.R

/** Set from the settings: a screen that is off where nothing is drawn. */
var pureBlack by mutableStateOf(false)
val Ground: Color get() = if (pureBlack) Color.Black else Color(0xFF151413)
val Raised = Color(0xFF23201E)
val Paper = Color(0xFFF4F1EB)
val Muted = Color(0xFFADA89F)
val Accent = Color(0xFFEE6B53)
val Track = Color(0xFF34302D)

val Grotesk = FontFamily(
    Font(R.font.schibsted_regular, FontWeight.Normal),
    Font(R.font.schibsted_medium, FontWeight.Medium),
    Font(R.font.schibsted_semibold, FontWeight.SemiBold),
    Font(R.font.schibsted_bold, FontWeight.Bold),
    Font(R.font.schibsted_extrabold, FontWeight.ExtraBold),
)

@Composable
fun CrateTheme(content: @Composable () -> Unit) = MaterialTheme(
    colorScheme = darkColorScheme(
        primary = Paper, onPrimary = Ground, secondary = Accent, background = Ground, onBackground = Paper,
        surface = Ground, onSurface = Paper, surfaceContainerHigh = Raised, onSurfaceVariant = Muted, outline = Color(0xFF7C766E),
    ),
    content = content,
)

/** One line of text by default, in the app's own typeface. */
@Composable
fun Label(
    text: String,
    modifier: Modifier = Modifier,
    size: TextUnit = 16.sp,
    weight: FontWeight = FontWeight.Normal,
    color: Color = Paper,
    lines: Int = 1,
) = Text(
    text = text,
    modifier = modifier,
    color = color,
    maxLines = lines,
    overflow = TextOverflow.Ellipsis,
    style = TextStyle(fontFamily = Grotesk, fontSize = size, fontWeight = weight, lineHeight = size * 1.25f),
)
