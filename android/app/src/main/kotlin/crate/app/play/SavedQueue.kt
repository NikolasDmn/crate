package crate.app.play

import android.content.Context
import crate.core.Song
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/** The queue as it was, so music picks up at the same second after a restart. */
@Serializable
data class SavedQueue(
    val account: String,
    val entries: List<Entry>,
    val index: Int,
    val positionMs: Long,
    val shuffle: Boolean,
    val repeat: Int,
) {
    @Serializable
    data class Entry(val song: Song, val place: Double, val from: String, val added: Boolean)

    companion object {
        private val json = Json { ignoreUnknownKeys = true }
        private fun file(context: Context) = File(context.filesDir, "queue.json")

        fun exists(context: Context) = file(context).exists()

        fun load(context: Context): SavedQueue? =
            runCatching { json.decodeFromString<SavedQueue>(file(context).readText()) }.getOrNull()

        fun save(context: Context, queue: SavedQueue?) {
            val file = file(context)
            if (queue == null) {
                file.delete()
                return
            }
            val next = File(file.path + ".new")
            next.writeText(json.encodeToString(queue))
            next.renameTo(file)
        }
    }
}
