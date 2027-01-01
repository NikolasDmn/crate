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

/** The code guests scan to add songs to the queue. */
@Composable
fun GuestsScreen(model: AppModel) {
    val server = model.guests
    Column(Modifier.fillMaxSize().statusBarsPadding().verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
        TopBar("Guests", model::back)
        if (server == null) {
            TextButton(model::letGuestsAdd) { Label("Start", weight = FontWeight.Bold) }
            return@Column
        }
        val added by server.desk.added.collectAsStateWithLifecycle()
        Label("Scan to add songs", Modifier.padding(top = 12.dp), 19.sp, FontWeight.Bold)
        Label("Guests need to be on the same Wi-Fi", Modifier.padding(top = 4.dp), 14.sp, color = Muted)
        Code(server.address, Modifier.padding(24.dp).widthIn(max = 320.dp).fillMaxWidth().aspectRatio(1f))
        Label(server.address, Modifier.padding(horizontal = 16.dp), 13.sp, color = Muted, lines = 2)
        Label("${songs(added)} added", Modifier.padding(top = 16.dp), 15.sp)
        TextButton(model::stopGuests, Modifier.padding(top = 8.dp, bottom = 24.dp)) { Label("Stop", weight = FontWeight.Bold) }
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
