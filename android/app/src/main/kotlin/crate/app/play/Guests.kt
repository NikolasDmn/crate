package crate.app.play

import crate.app.Graph
import crate.core.CrateServer
import crate.core.GuestDesk
import crate.core.ServerError
import crate.core.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Lets guests add songs to the queue, on a page that the crate server shows to whoever scans its code.
 * The server only passes on what they ask. This phone searches and decides, so it works while it has a connection.
 */
class Guests(private val graph: Graph) {
    data class Open(val crate: CrateServer, val token: String, val added: Int = 0, val lost: Boolean = false) {
        val page = crate.guestPage(token)
    }

    private val _open = MutableStateFlow<Open?>(null)

    /** The page that is open to guests now. */
    val open: StateFlow<Open?> = _open.asStateFlow()

    /** Throws a [ServerError] when crate can't open one. */
    suspend fun start() {
        val crate = graph.crate.server.value ?: return
        if (_open.value != null) return
        _open.value = Open(crate, crate.openGuests())
    }

    fun stop() {
        val was = _open.value ?: return
        _open.value = null
        // crate closes a page by itself as well, when no phone has answered there for a while.
        graph.scope.launch { runCatching { was.crate.closeGuests(was.token) } }
    }

    /** Answers guests for as long as a page is open. [PlaybackService] runs this, as the queue is there. */
    suspend fun serve(queue: PlayQueue): Unit = coroutineScope {
        // The page belongs to the account it was opened with.
        launch { graph.crate.server.collectLatest { if (_open.value != null && _open.value?.crate !== it) stop() } }
        open.distinctUntilChangedBy { it?.token }.collectLatest { page ->
            if (page == null) return@collectLatest
            val desk = GuestDesk(
                find = ::find,
                known = { id -> graph.store.value?.catalog?.value?.song(id) },
                coming = queue::coming,
                add = queue::addFromGuest,
            )
            coroutineScope {
                launch { desk.added.collect { count -> update(page.token) { it.copy(added = count) } } }
                desk.serve(page.crate, page.token) { lost -> update(page.token) { it.copy(lost = lost) } }
            }
        }
    }

    private fun update(token: String, how: (Open) -> Open) = _open.update { if (it?.token == token) how(it) else it }

    private suspend fun find(typed: String): List<Song> = coroutineScope {
        val catalog = graph.store.value?.catalog?.value
        val own = withContext(Dispatchers.Default) { catalog?.search(typed, 20)?.songs.orEmpty() }
        val crate = graph.crate.server.value
        if (crate == null || !graph.crate.extras.value.youtube) return@coroutineScope own
        // crate waits 15 seconds for an answer. A slow YouTube must not cost the guest the songs that are here.
        own + try {
            withTimeoutOrNull(YOUTUBE_MS) { crate.searchVideos(typed).take(20) }.orEmpty()
        } catch (e: ServerError) {
            emptyList()
        }
    }

    private companion object {
        const val YOUTUBE_MS = 9_000L
    }
}
