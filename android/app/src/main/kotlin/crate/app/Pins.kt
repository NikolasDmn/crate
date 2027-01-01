package crate.app

import android.content.Context
import android.content.Intent
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import crate.app.data.Recent
import crate.app.play.squareCover
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Albums and playlists on the phone's home screen, next to its apps. A tap plays them. */
object Pins {
    const val PLAY = "crate.app.PLAY"
    const val KIND = "kind"
    const val ID = "id"

    fun intent(context: Context, kind: Recent.Kind, id: String): Intent =
        Intent(context, MainActivity::class.java).setAction(PLAY).putExtra(KIND, kind.name).putExtra(ID, id)

    /** Android asks the person where it should go. False when the home screen takes none. */
    suspend fun add(context: Context, kind: Recent.Kind, id: String, name: String, coverId: String?): Boolean {
        if (!ShortcutManagerCompat.isRequestPinShortcutSupported(context)) return false
        val cover = withContext(Dispatchers.IO) { coverId?.let { squareCover(context, it, SIDE) } }
        val pin = ShortcutInfoCompat.Builder(context, "$kind $id")
            .setShortLabel(name.ifBlank { "crate" })
            .setIcon(cover?.let(IconCompat::createWithAdaptiveBitmap) ?: IconCompat.createWithResource(context, R.drawable.ic_shortcut_resume))
            .setIntent(intent(context, kind, id))
            .build()
        return ShortcutManagerCompat.requestPinShortcut(context, pin, null)
    }

    private const val SIDE = 432
}
