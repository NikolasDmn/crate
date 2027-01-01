package crate.app.data

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import androidx.core.content.edit
import crate.app.Graph
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.time.LocalDate

/**
 * Writes the backup to Downloads/crate once a week, where it outlives the app. Keeps the last four.
 * Android before 10 asks for a permission to write there, so older phones only have the backup made by hand.
 */
class WeeklyBackup(context: Context, private val graph: Graph) {
    private val resolver = context.contentResolver
    private val prefs = context.getSharedPreferences("backup", Context.MODE_PRIVATE)

    suspend fun ifDue() {
        if (!isPossible || !graph.settings.choices.value.weekly || graph.session.value == null) return
        if (System.currentTimeMillis() - prefs.getLong("at", 0) !in 0..WEEK) write()
    }

    /** True when there is a new backup. */
    suspend fun write(): Boolean = withContext(Dispatchers.IO) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                writeFile(graph.settings.backup().toByteArray())
                prefs.edit { putLong("at", System.currentTimeMillis()) }
                true
            } catch (e: Exception) {
                false // No room, or a phone without a Downloads folder. Tried again at the next start.
            }
        } else {
            false
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun writeFile(bytes: ByteArray) {
        val files = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val before = written()
        val about = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, "$NAME${LocalDate.now()}.json")
            put(MediaStore.Downloads.MIME_TYPE, "application/json")
            put(MediaStore.Downloads.RELATIVE_PATH, FOLDER)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val file = resolver.insert(files, about) ?: throw IOException("No room for a backup")
        try {
            resolver.openOutputStream(file)!!.use { it.write(bytes) }
            resolver.update(file, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
        } catch (e: IOException) {
            resolver.delete(file, null, null)
            throw e
        }
        // Only after the new one is safe.
        before.drop(KEEP - 1).forEach { resolver.delete(ContentUris.withAppendedId(files, it), null, null) }
    }

    /** The backups this installation wrote, the newest first. Android shows an app no others. */
    @RequiresApi(Build.VERSION_CODES.Q)
    private fun written(): List<Long> = resolver.query(
        MediaStore.Downloads.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.Downloads._ID),
        "${MediaStore.Downloads.RELATIVE_PATH} = ? AND ${MediaStore.Downloads.DISPLAY_NAME} LIKE ?", arrayOf("$FOLDER/", "$NAME%"),
        "${MediaStore.Downloads._ID} DESC",
    )?.use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getLong(0)) } }.orEmpty()

    companion object {
        val isPossible = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        private const val WEEK = 7 * 24 * 3600_000L
        private const val KEEP = 4
        private const val NAME = "crate-backup-"
        private val FOLDER = "${Environment.DIRECTORY_DOWNLOADS}/crate"
    }
}
