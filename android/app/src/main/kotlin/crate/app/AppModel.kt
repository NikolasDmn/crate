package crate.app

import android.app.Application
import android.provider.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import crate.app.play.PlayerLink
import crate.core.Album
import crate.core.ServerError
import crate.core.Song
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.security.MessageDigest

/** What the album page shows. */
data class AlbumPage(val album: Album, val songs: List<Song> = emptyList(), val loading: Boolean = true, val problem: String? = null)

class AppModel(private val app: Application) : AndroidViewModel(app) {
    val graph = app.graph
    val player = PlayerLink(app)

    /** Pages opened on top of the library, newest last. */
    val pages = mutableStateListOf<AlbumPage>()
    var playerOpen by mutableStateOf(false)

    var filter by mutableStateOf("")
    var onlyOnPhone by mutableStateOf(false)
    var refreshing by mutableStateOf(false)
        private set
    var libraryProblem by mutableStateOf<String?>(null)
        private set
    var noServer by mutableStateOf(false)
        private set

    var signingIn by mutableStateOf(false)
        private set
    var signInProblem by mutableStateOf<String?>(null)
        private set

    fun signIn(address: String, name: String, password: String) {
        if (signingIn) return
        signingIn = true
        signInProblem = null
        viewModelScope.launch {
            try {
                graph.signedIn(graph.connector.signIn(address, name, password, deviceId()))
                refresh()
            } catch (e: ServerError) {
                signInProblem = explain(e)
            } finally {
                signingIn = false
            }
        }
    }

    fun signOut() {
        player.stop()
        playerOpen = false
        pages.clear()
        filter = ""
        onlyOnPhone = false
        graph.signOut()
    }

    fun refresh() {
        if (refreshing || graph.session.value == null) return
        refreshing = true
        viewModelScope.launch {
            try {
                graph.library.open()
                graph.library.refresh()
                libraryProblem = null
                noServer = false
            } catch (e: ServerError) {
                noServer = e is ServerError.Unreachable
                libraryProblem = explain(e)
            } finally {
                refreshing = false
            }
        }
    }

    fun open(album: Album) {
        playerOpen = false
        if (pages.lastOrNull()?.album?.id != album.id) pages += AlbumPage(album)
        load(album)
    }

    fun load(album: Album) {
        change(album) { it.copy(loading = it.songs.isEmpty(), problem = null) }
        viewModelScope.launch {
            val result = try {
                Result.success(graph.library.songs(album))
            } catch (e: CancellationException) {
                throw e
            } catch (e: ServerError) {
                Result.failure(e)
            }
            change(album) { page ->
                result.fold(
                    { page.copy(songs = it, loading = false) },
                    { page.copy(loading = false, problem = explain(it)) },
                )
            }
        }
    }

    private fun change(album: Album, how: (AlbumPage) -> AlbumPage) {
        val at = pages.indexOfLast { it.album.id == album.id }
        if (at >= 0) pages[at] = how(pages[at])
    }

    private fun explain(problem: Throwable): String = when (problem) {
        is ServerError.BadAddress -> "That address doesn’t look right. Try something like music.example.com."
        is ServerError.Unreachable -> "Can’t reach your server. Check the address and your connection."
        is ServerError.NotSecure ->
            "That server has no working https. If you trust the network, type http:// in front of the address."
        is ServerError.NotAMusicServer -> "There’s no Jellyfin or Subsonic server at that address."
        is ServerError.LoginPageInFront ->
            "A web page answered instead of your music server. If a login page sits in front of it, use an address that skips it."
        is ServerError.WrongLogin -> "The server didn’t accept that name and password."
        else -> problem.message ?: "Something went wrong."
    }

    // Different for every app and reset with the phone, so it says nothing about the person.
    private fun deviceId(): String {
        val id = Settings.Secure.getString(app.contentResolver, Settings.Secure.ANDROID_ID).orEmpty()
        return MessageDigest.getInstance("SHA-256").digest("crate$id".toByteArray()).take(16).joinToString("") { "%02x".format(it) }
    }

    override fun onCleared() = player.release()
}
