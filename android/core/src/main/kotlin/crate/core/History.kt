package crate.core

import kotlinx.serialization.Serializable
import java.io.File
import java.io.IOException

/** A song that was heard, and when. */
@Serializable
data class Listen(val songId: String, val at: Long)

/** What was listened to on this phone, kept apart for each account. One line is added for each play, and nothing is dropped. */
class History(private val folder: File) {
    private fun file(account: String) = File(folder, "$account/plays.txt")

    // Until 2027 this was one list, written again for each play and cut at 5,000.
    private fun oldFile(account: String) = File(folder, "$account/plays.json")

    /** The latest first. */
    @Synchronized
    fun read(account: String): List<Listen> {
        bringOver(account)
        return try {
            file(account).takeIf { it.exists() }?.readLines().orEmpty().mapNotNull(::listen).sortedByDescending { it.at }
        } catch (e: IOException) {
            emptyList()
        }
    }

    @Synchronized
    fun add(account: String, listen: Listen) {
        bringOver(account)
        append(account, listOf(listen))
    }

    /** Adds the ones that are not here yet. */
    @Synchronized
    fun addAll(account: String, listens: List<Listen>) {
        val known = read(account).toSet()
        append(account, listens.filter { it !in known }.distinct())
    }

    @Synchronized
    fun clear(account: String) {
        file(account).delete()
        oldFile(account).delete()
    }

    // Each line starts with its own line break, so one that was cut short spoils only itself.
    private fun append(account: String, listens: List<Listen>): Boolean = try {
        file(account).parentFile?.mkdirs()
        file(account).appendText(listens.joinToString("") { "\n${it.at} ${it.songId}" })
        true
    } catch (e: IOException) {
        false // A full phone. The music goes on.
    }

    private fun listen(line: String): Listen? {
        val at = line.substringBefore(' ').toLongOrNull() ?: return null
        return line.substringAfter(' ', "").takeIf { it.isNotEmpty() }?.let { Listen(it, at) }
    }

    private fun bringOver(account: String) {
        val old = oldFile(account)
        if (!old.exists()) return
        val listens = try {
            json.decodeFromString<List<Listen>>(old.readText())
        } catch (e: IllegalArgumentException) {
            old.renameTo(File(old.path + ".unreadable"))
            return
        } catch (e: IOException) {
            return
        }
        // Stopped halfway, this would run again: what came over already is not added twice.
        val here = try {
            file(account).takeIf { it.exists() }?.readLines().orEmpty().mapNotNullTo(mutableSetOf(), ::listen)
        } catch (e: IOException) {
            return
        }
        if (append(account, listens.filter { it !in here })) old.delete()
    }
}
