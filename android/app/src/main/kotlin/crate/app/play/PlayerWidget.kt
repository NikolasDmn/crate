package crate.app.play

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Shader
import android.net.Uri
import android.view.KeyEvent
import android.view.View
import android.widget.RemoteViews
import androidx.core.graphics.createBitmap
import androidx.core.graphics.scale
import androidx.media3.session.MediaButtonReceiver
import crate.app.MainActivity
import crate.app.R
import crate.app.data.CoverProvider
import okhttp3.Request
import crate.app.graph
import crate.core.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The middle of a cover, [side] pixels wide and high. Reads from storage or the server. */
internal fun squareCover(context: Context, coverId: String, side: Int): Bitmap? = runCatching {
    val bytes = if (coverId.startsWith("https://")) {
        // A song from YouTube, whose cover is not the library's.
        context.graph.http.newCall(Request.Builder().url(coverId).build()).execute().use { if (it.isSuccessful) it.body.bytes() else return null }
    } else {
        val address: Uri = CoverProvider.address(context, coverId) ?: return null
        context.contentResolver.openInputStream(address)?.use { it.readBytes() } ?: return null
    }
    val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, size)
    val options = BitmapFactory.Options().apply { inSampleSize = (minOf(size.outWidth, size.outHeight) / side).coerceAtLeast(1) }
    val read = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
    val square = minOf(read.width, read.height)
    Bitmap.createBitmap(read, (read.width - square) / 2, (read.height - square) / 2, square, square).scale(side, side)
}.getOrNull()

/** Starts the music again from a headphone button or the widget, but only when there is a queue to play. */
class PlayButtonReceiver : MediaButtonReceiver() {
    override fun shouldStartForegroundService(context: Context, intent: Intent) = SavedQueue.exists(context, context.graph.accountKey)
}

/** The playing song on the home screen. */
class PlayerWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        val pending = goAsync()
        context.graph.scope.launch {
            try {
                val saved = withContext(Dispatchers.IO) {
                    SavedQueue.load(context, context.graph.accountKey)?.let { it.entries.getOrNull(it.index)?.song }
                }
                draw(context, shown ?: Shown(saved, false))
            } finally {
                pending.finish()
            }
        }
    }

    private data class Shown(val song: Song?, val playing: Boolean)

    companion object {
        // What the player said last, while the app is running.
        private var shown: Shown? = null

        /** Main thread. Cheap when nothing changed or no widget is out. */
        fun show(context: Context, song: Song?, playing: Boolean) {
            val next = Shown(song, playing)
            if (next == shown) return
            shown = next
            val app = context.applicationContext
            app.graph.scope.launch { draw(app, next) }
        }

        private suspend fun draw(context: Context, what: Shown) {
            val manager = AppWidgetManager.getInstance(context) ?: return
            val me = ComponentName(context, PlayerWidget::class.java)
            if (manager.getAppWidgetIds(me).isEmpty()) return
            val cover = withContext(Dispatchers.IO) { what.song?.coverId?.let { cover(context, it) } }
            // Another song may have started while its cover was read.
            if (shown != null && shown != what) return
            val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
            val views = RemoteViews(context.packageName, R.layout.widget_player)
            views.setOnClickPendingIntent(android.R.id.background, open)
            if (what.song != null) {
                views.setTextViewText(R.id.widget_title, what.song.title)
                views.setTextViewText(R.id.widget_artist, what.song.artist)
            }
            if (cover != null) views.setImageViewBitmap(R.id.widget_cover, cover) else views.setImageViewResource(R.id.widget_cover, R.drawable.ic_logo)
            views.setImageViewResource(R.id.widget_play, if (what.playing) R.drawable.ic_pause else R.drawable.ic_play)
            views.setContentDescription(R.id.widget_play, context.getString(if (what.playing) R.string.pause else R.string.play))
            views.setOnClickPendingIntent(R.id.widget_play, if (what.song == null) open else playButton(context))
            // Android lets a widget skip songs only while the player runs.
            val skip = if (what.playing) View.VISIBLE else View.GONE
            views.setViewVisibility(R.id.widget_previous, skip)
            views.setViewVisibility(R.id.widget_next, skip)
            views.setOnClickPendingIntent(R.id.widget_previous, toPlayer(context, KeyEvent.KEYCODE_MEDIA_PREVIOUS))
            views.setOnClickPendingIntent(R.id.widget_next, toPlayer(context, KeyEvent.KEYCODE_MEDIA_NEXT))
            manager.updateAppWidget(me, views)
        }

        private fun button(code: Int) = Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(KeyEvent.ACTION_DOWN, code))

        private fun playButton(context: Context) = PendingIntent.getBroadcast(
            context, 0, button(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE).setClass(context, PlayButtonReceiver::class.java), PendingIntent.FLAG_IMMUTABLE,
        )

        private fun toPlayer(context: Context, code: Int) = PendingIntent.getService(
            context, code, button(code).setClass(context, PlaybackService::class.java), PendingIntent.FLAG_IMMUTABLE,
        )

        private fun cover(context: Context, coverId: String): Bitmap? = squareCover(context, coverId, SIDE)?.let { square ->
            createBitmap(SIDE, SIDE).also { round ->
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { shader = BitmapShader(square, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) }
                Canvas(round).drawRoundRect(0f, 0f, SIDE.toFloat(), SIDE.toFloat(), CORNER, CORNER, paint)
            }
        }

        private const val SIDE = 224
        private const val CORNER = 56f
    }
}
