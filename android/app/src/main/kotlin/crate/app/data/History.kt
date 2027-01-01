package crate.app.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/** A song that was heard, and when. */
@Serializable
data class Listen(val songId: String, val at: Long)

/** What was listened to on this phone, the latest first, kept apart for each account. */
class History(private val folder: File) {
    private fun file(account: String) = File(folder, "$account/plays.json")

    @Synchronized
    fun read(account: String): List<Listen> =
        runCatching { Json.decodeFromString<List<Listen>>(file(account).readText()) }.getOrDefault(emptyList())

    @Synchronized
    fun add(account: String, listen: Listen) {
        val all = (listOf(listen) + read(account)).take(LONGEST)
        val file = file(account)
        file.parentFile?.mkdirs()
        // Written beside it first, so that a phone that dies halfway keeps the old list.
        val next = File(file.path + ".new")
        // On a full phone the old list stays.
        runCatching { next.writeText(Json.encodeToString(all)) }.onSuccess { next.renameTo(file) }.onFailure { next.delete() }
    }

    @Synchronized
    fun clear(account: String) {
        file(account).delete()
    }

    private companion object {
        const val LONGEST = 5_000
    }
}
