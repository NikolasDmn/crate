package crate.app.play

import android.content.Context
import android.net.ConnectivityManager
import crate.app.Graph
import crate.core.CrateServer
import crate.core.GuestAsk
import crate.core.ServerError
import crate.core.serveAsks
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * Puts songs on the queue that were picked on crate's web page. The phone has to keep asking for them, so it does
 * that only while the app is on screen, or while music plays and there is Wi-Fi.
 */
class PageSongs(context: Context, private val graph: Graph, private val queue: PlayQueue, private val plays: () -> Boolean) {
    private val network = context.getSystemService(ConnectivityManager::class.java)

    suspend fun serve() {
        combine(graph.crate.server, graph.crate.extras) { crate, extras -> crate?.takeIf { extras.queue } }
            .distinctUntilChanged { a, b -> a === b }.collectLatest { crate -> if (crate != null) serve(crate) }
    }

    private suspend fun serve(crate: CrateServer) {
        val token = open(crate)
        serveAsks(crate, token, own = true, ready = ::ready) { ask ->
            try {
                crate.answerGuest(token, ask.id, said = take(ask))
            } catch (e: ServerError) {
                // The page says that the phone didn't answer.
            }
        }
    }

    private suspend fun open(crate: CrateServer): String {
        while (true) {
            ready()
            try {
                return crate.openGuests(own = true)
            } catch (e: ServerError) {
                delay(AGAIN_MS)
            }
        }
    }

    private suspend fun ready() {
        while (!(graph.onScreen || plays() && !network.isActiveNetworkMetered)) delay(LOOK_MS)
    }

    private fun take(ask: GuestAsk): String {
        val song = ask.video?.takeIf { graph.crate.extras.value.youtube }
            ?: ask.song?.let { graph.store.value?.catalog?.value?.song(it) }
            ?: return "gone"
        return if (queue.addFromPage(song)) "added" else "gone"
    }

    private companion object {
        const val LOOK_MS = 2_000L
        const val AGAIN_MS = 30_000L
    }
}
