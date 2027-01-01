package crate.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import crate.app.AppModel
import crate.core.ServerAddress
import okhttp3.HttpUrl.Companion.toHttpUrl
import android.content.Intent
import androidx.compose.ui.platform.LocalContext

/** The code guests scan to add songs to the queue, from any phone and without an account. */
@Composable
fun GuestsScreen(model: AppModel) {
    val open by model.graph.guests.open.collectAsStateWithLifecycle()
    val page = open
    Column(Modifier.fillMaxSize().statusBarsPadding().verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
        TopBar("Guests", model::back)
        if (page == null) {
            Label("Guests scan a code to add songs to your queue", Modifier.padding(horizontal = 24.dp, vertical = 12.dp), 15.sp, color = Muted, lines = 2)
            if (model.openingGuests) Label("Opening…", Modifier.padding(16.dp), color = Muted)
            else TextButton(model::startGuests) { Label("Start", weight = FontWeight.Bold) }
            return@Column
        }
        Label("Scan to add songs", Modifier.padding(top = 12.dp), 19.sp, FontWeight.Bold)
        if (remember(page.page) { ServerAddress.isHomeNetwork(page.page.toHttpUrl().host) })
            Label("Guests need to be on your Wi-Fi", Modifier.padding(top = 4.dp), 14.sp, color = Muted)
        Code(page.page, Modifier.padding(24.dp).widthIn(max = 320.dp).fillMaxWidth().aspectRatio(1f))
        Label(if (page.lost) "No connection" else "${songs(page.added)} added", size = 15.sp)
        val context = LocalContext.current
        TextButton({
            val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, page.page)
            context.startActivity(Intent.createChooser(send, null))
        }, Modifier.padding(top = 8.dp)) { Label("Share link", weight = FontWeight.Bold) }
        TextButton(model.graph.guests::stop, Modifier.padding(bottom = 24.dp)) { Label("Stop", weight = FontWeight.Bold) }
    }
}

// Dark on light with a clear margin, whatever the theme: cameras read that best.
@Composable
private fun Code(text: String, modifier: Modifier) {
    val squares = remember(text) { QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0) }
    Canvas(modifier.clip(RoundedCornerShape(12.dp)).background(Color.White).semantics { contentDescription = "QR code" }) {
        val side = size.width / squares.width
        for (x in 0 until squares.width) for (y in 0 until squares.height) {
            // Half a pixel over, so that no hairlines show between squares.
            if (squares[x, y]) drawRect(Color.Black, Offset(x * side, y * side), Size(side + 0.5f, side + 0.5f))
        }
    }
}
