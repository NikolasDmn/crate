package crate.app.play

import android.content.Context
import crate.core.Song
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/** An account's queue as it was, so music picks up at the same second after a restart. */
@Serializable
data class SavedQueue(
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
        private fun file(context: Context, account: String) = File(context.filesDir, "queues/$account.json")

        fun exists(context: Context, account: String) = file(context, account).exists()

        fun load(context: Context, account: String): SavedQueue? =
            runCatching { json.decodeFromString<SavedQueue>(file(context, account).readText()) }.getOrNull()

        fun save(context: Context, account: String, queue: SavedQueue?) {
            val file = file(context, account)
            if (queue == null) {
                file.delete()
                return
            }
            file.parentFile?.mkdirs()
            val next = File(file.path + ".new")
            next.writeText(json.encodeToString(queue))
            next.renameTo(file)
        }
    }
}
