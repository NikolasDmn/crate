package crate.app.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import crate.app.Graph
import crate.core.LibraryStore
import crate.core.ServerError
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class SyncState(val running: Boolean = false, val problem: ServerError? = null) {
    val noServer get() = problem is ServerError.Unreachable
}

/** Decides when the libraries on the phone and their servers talk to each other. What it shows is about the account on screen. */
class Syncer(context: Context, private val graph: Graph) {
    private val _state = MutableStateFlow(SyncState())
    val state: StateFlow<SyncState> = _state.asStateFlow()

    private var running: Job? = null
    private var sending: Job? = null
    private var checking: Job? = null
    private var retrying: Job? = null
    private var failures = 0

    init {
        context.getSystemService(ConnectivityManager::class.java)
            .registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    graph.scope.launch {
                        if (_state.value.problem != null || graph.store.value?.waiting?.value?.isEmpty == false) sync()
                        others().filter { !it.store.waiting.value.isEmpty }.forEach(::send)
                    }
                }
            })
    }

    /** Main thread only. A call while a sync runs joins it. */
    fun sync(everything: Boolean = false): Job {
        running?.takeIf { it.isActive }?.let { return it }
        return graph.scope.launch { run(everything) }.also { running = it }
    }

    /** After a change on the phone. Waits a moment, so a few quick changes travel together. */
    fun soon() {
        sending?.cancel()
        sending = graph.scope.launch {
            delay(1_500)
            // On its own from here: a later change must not stop a request halfway.
            graph.scope.launch {
                val server = graph.server ?: return@launch
                val store = graph.store.value ?: return@launch
                attempt(store) { withContext(Dispatchers.Default) { store.sendWaiting(server) } }
                if (isShown(store)) checkWrites()
            }
        }
    }

    // --- The accounts that are not on screen ---

    private fun others() = graph.accounts.value.filter { it.key != graph.accountKey }

    private fun send(account: Graph.Account) = graph.scope.launch {
        try {
            withContext(Dispatchers.Default) { account.store.sendWaiting(account.server) }
        } catch (e: ServerError) {
            Unit // Sent the next time everything syncs.
        }
    }

    /** Sends and fetches for every other account, one after the other. */
    suspend fun syncOthers() = others().forEach { account ->
        try {
            withContext(Dispatchers.Default) { account.store.sync(account.server) }
            graph.downloads.keepUp(account.key)
        } catch (e: ServerError) {
            Unit
        }
    }

    /** Before another account comes on screen: what this one still has to send goes out now, and a running sync may finish. */
    fun leave() {
        listOf(sending, checking, retrying).forEach { it?.cancel() }
        running = null
        failures = 0
        _state.value = SyncState()
        graph.account(graph.accountKey)?.takeIf { !it.store.waiting.value.isEmpty }?.let(::send)
    }

    private fun isShown(store: LibraryStore) = graph.store.value === store

    private suspend fun run(everything: Boolean) {
        val server = graph.server ?: return
        val store = graph.store.value ?: return
        _state.value = _state.value.copy(running = true)
        try {
            val done = attempt(store) { withContext(Dispatchers.Default) { store.sync(server, everything) } }
            if (!isShown(store)) return
            // With only one change refused, the rest of the library is up to date.
            if (done || _state.value.problem is ServerError.Failed) graph.downloads.keepUp()
            if (done) checkWrites()
        } finally {
            if (isShown(store)) _state.value = _state.value.copy(running = false)
        }
    }

    private suspend fun attempt(store: LibraryStore, block: suspend () -> Unit): Boolean = try {
        block()
        if (isShown(store)) {
            _state.value = _state.value.copy(problem = null)
            failures = 0
        }
        true
    } catch (e: ServerError) {
        if (isShown(store)) {
            _state.value = _state.value.copy(problem = e)
            failures++
            retry()
        }
        false
    }

    // One lost request must not leave a change on the phone until the app is opened again, or the
    // app saying it is offline when the server is back.
    private fun retry() {
        val problem = _state.value.problem
        if (problem is ServerError.WrongLogin) return
        // With nothing to send, a server that stays away is asked only a few more times.
        if (graph.store.value?.waiting?.value?.isEmpty != false && (problem !is ServerError.Unreachable || failures > LOOKS)) return
        retrying?.cancel()
        retrying = graph.scope.launch {
            delay(minOf(5_000L shl minOf(failures, 8), 15 * 60_000L))
            graph.scope.launch { sync() }
        }
    }

    // Looks once more shortly after a playlist was written, in case the server lost it.
    private fun checkWrites() {
        val last = graph.store.value?.waiting?.value?.written?.values?.maxOfOrNull { it.at } ?: return
        if (System.currentTimeMillis() - last > 15_000) return
        checking?.cancel()
        checking = graph.scope.launch {
            delay(20_000)
            sync()
        }
    }

    private companion object {
        const val LOOKS = 4
    }

    fun forget() {
        listOf(running, sending, checking, retrying).forEach { it?.cancel() }
        _state.value = SyncState()
    }
}
