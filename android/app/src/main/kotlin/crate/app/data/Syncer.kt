package crate.app.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import crate.app.Graph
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

/** Decides when the library on the phone and the server talk to each other. */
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
                attempt { withContext(Dispatchers.Default) { store.sendWaiting(server) } }
                checkWrites()
            }
        }
    }

    private suspend fun run(everything: Boolean) {
        val server = graph.server ?: return
        val store = graph.store.value ?: return
        _state.value = _state.value.copy(running = true)
        try {
            val done = attempt { withContext(Dispatchers.Default) { store.sync(server, everything) } }
            if (done && graph.store.value === store) {
                graph.downloads.keepUp()
                checkWrites()
            }
        } finally {
            _state.value = _state.value.copy(running = false)
        }
    }

    private suspend fun attempt(block: suspend () -> Unit): Boolean = try {
        block()
        _state.value = _state.value.copy(problem = null)
        failures = 0
        true
    } catch (e: ServerError) {
        _state.value = _state.value.copy(problem = e)
        failures++
        retry()
        false
    }

    // One lost request must not leave a change on the phone until the app is opened again.
    private fun retry() {
        if (_state.value.problem is ServerError.WrongLogin || graph.store.value?.waiting?.value?.isEmpty != false) return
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

    fun forget() {
        listOf(running, sending, checking, retrying).forEach { it?.cancel() }
        _state.value = SyncState()
    }
}
