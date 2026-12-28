package crate.app.data

import android.content.Context
import crate.app.Graph
import crate.core.Album
import crate.core.ServerError
import crate.core.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File

/** The album list, shown from the phone at once and then refreshed from the server. */
class Library(context: Context, private val graph: Graph) {
    private val folder = File(context.filesDir, "library")
    private val songs = mutableMapOf<String, List<Song>>()

    private val _albums = MutableStateFlow<List<Album>?>(null)
    val albums: StateFlow<List<Album>?> = _albums.asStateFlow()

    private fun file() = File(folder, "${graph.accountKey}.json")

    suspend fun open() {
        if (_albums.value != null) return
        val file = file()
        _albums.value = withContext(Dispatchers.IO) {
            runCatching { Json.decodeFromString<List<Album>>(file.readText()) }.getOrNull()
        }
    }

    suspend fun refresh() {
        val server = graph.server ?: return
        val file = file()
        val fresh = server.albums()
        if (graph.server !== server) return
        songs.clear()
        _albums.value = fresh
        withContext(Dispatchers.IO) {
            folder.mkdirs()
            val next = File(folder, "${file.name}.new")
            next.writeText(Json.encodeToString(fresh))
            next.renameTo(file)
        }
    }

    /** The songs of an album from the server, or the ones on this phone when there is no server. */
    suspend fun songs(album: Album): List<Song> {
        songs[album.id]?.let { return it }
        val server = graph.server ?: return emptyList()
        return try {
            server.songs(album).also { songs[album.id] = it }
        } catch (e: ServerError.Unreachable) {
            graph.downloads.songsOnPhone(album.id).ifEmpty { throw e }
        }
    }

    fun forget() {
        songs.clear()
        _albums.value = null
        folder.deleteRecursively()
    }
}
