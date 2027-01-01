package crate.app.play

import android.content.Context
import android.net.ConnectivityManager
import androidx.media3.common.MediaItem
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionError
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import crate.app.graph
import crate.app.has
import crate.core.Catalog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Answers Android Auto, and whatever else browses or searches the library from outside the app, from [CarLibrary]. */
abstract class CarDesk(private val context: Context, private val scope: CoroutineScope, private val queue: PlayQueue) : MediaLibrarySession.Callback {
    override fun onGetLibraryRoot(
        session: MediaLibrarySession, browser: MediaSession.ControllerInfo, params: LibraryParams?,
    ): ListenableFuture<LibraryResult<MediaItem>> =
        Futures.immediateFuture(LibraryResult.ofItem(CarLibrary(context, Catalog(), emptyList()).root(), params))

    override fun onGetItem(
        session: MediaLibrarySession, browser: MediaSession.ControllerInfo, mediaId: String,
    ): ListenableFuture<LibraryResult<MediaItem>> = later { library ->
        library?.item(mediaId)?.let { LibraryResult.ofItem(it, null) } ?: LibraryResult.ofError(SessionError.ERROR_BAD_VALUE)
    }

    override fun onGetChildren(
        session: MediaLibrarySession, browser: MediaSession.ControllerInfo, parentId: String, page: Int, pageSize: Int, params: LibraryParams?,
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = later { library ->
        withContext(Dispatchers.Default) { library?.children(parentId) }?.let { page(it, page, pageSize, params) }
            ?: LibraryResult.ofError(SessionError.ERROR_SESSION_AUTHENTICATION_EXPIRED)
    }

    override fun onSearch(
        session: MediaLibrarySession, browser: MediaSession.ControllerInfo, query: String, params: LibraryParams?,
    ): ListenableFuture<LibraryResult<Void>> = later { library ->
        session.notifySearchResultChanged(browser, query, withContext(Dispatchers.Default) { library?.search(query)?.size } ?: 0, params)
        LibraryResult.ofVoid()
    }

    override fun onGetSearchResult(
        session: MediaLibrarySession, browser: MediaSession.ControllerInfo, query: String, page: Int, pageSize: Int, params: LibraryParams?,
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = later { library ->
        page(withContext(Dispatchers.Default) { library?.search(query) }.orEmpty(), page, pageSize, params)
    }

    private fun page(all: List<MediaItem>, page: Int, size: Int, params: LibraryParams?) =
        LibraryResult.ofItemList(ImmutableList.copyOf(all.drop((page.toLong() * size).coerceAtMost(all.size.toLong()).toInt()).take(size)), params)

    protected fun CarLibrary.pickFor(item: MediaItem) = item.requestMetadata.searchQuery?.let(::asked) ?: pick(item.mediaId)

    protected fun CarLibrary.Pick.items(): List<MediaItem> =
        songs.mapIndexed { i, song -> queue.ready(song.toMediaItem(i.toDouble(), from)) }.let { if (shuffle) queue.mixed(it) else it }

    // Without a connection only what is on the phone can play, so only that is offered.
    private fun playableNow(all: Catalog): Catalog {
        if (context.getSystemService(ConnectivityManager::class.java).activeNetwork != null) return all
        val copies = context.graph.downloads.copies.value
        val songs = all.songs.filter { copies.has(it) }
        if (songs.isEmpty()) return all
        val ids = songs.mapTo(HashSet()) { it.id }
        val albums = songs.mapTo(HashSet()) { it.albumId }
        return all.copy(
            songs = songs,
            albums = all.albums.filter { it.id in albums },
            playlists = all.playlists.map { list -> list.copy(songIds = list.songIds.filter { it in ids }) },
        )
    }

    /** Answers once the library was read from the phone. Null when nobody is signed in. */
    protected fun <T : Any> later(answer: suspend (CarLibrary?) -> T): ListenableFuture<T> {
        val future = SettableFuture.create<T>()
        scope.launch {
            try {
                val catalog = withTimeoutOrNull(8_000) { context.graph.store.value?.catalog?.filterNotNull()?.first() }
                future.set(answer(catalog?.let {
                    val offered = withContext(Dispatchers.Default) { playableNow(it) }
                    CarLibrary(context, offered, context.graph.settings.choices.value.recent)
                }))
            } catch (e: Exception) {
                future.setException(e)
                if (e is CancellationException) throw e
            }
        }
        return future
    }
}
