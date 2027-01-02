package crate.app.data

import android.content.Context
import android.os.Build
import androidx.core.content.edit
import crate.app.Graph
import crate.core.CrateLink
import crate.core.CrateServer
import crate.core.Extras
import crate.core.Keeping
import crate.core.ServerError
import crate.core.Song
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** A song from YouTube on its way into the library, and what to do once it is there. */
@Serializable
data class KeepTask(
    val song: Song,
    val playlists: List<String> = emptyList(),
    val download: Boolean = false,
    /** Why it stopped, or null while it is still going. */
    val problem: String? = null,
)

/** The optional crate server: whether this phone is connected, and songs being kept through it. Each account has its own. */
class CrateHub(private val context: Context, private val graph: Graph, private val secrets: SecretStore) {
    private var account: String? = null
    private var prefs = prefsOf(null)

    private val _server = MutableStateFlow<CrateServer?>(null)
    val server: StateFlow<CrateServer?> = _server.asStateFlow()

    private val _extras = MutableStateFlow(Extras())

    /** What to show in the app. Nothing at all without a crate server. */
    val extras: StateFlow<Extras> = _extras.asStateFlow()

    private val _tasks = MutableStateFlow(emptyList<KeepTask>())
    val tasks: StateFlow<List<KeepTask>> = _tasks.asStateFlow()

    private val _news = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val news: SharedFlow<String> = _news.asSharedFlow()

    private var working: Job? = null

    private fun prefsOf(account: String?) = context.getSharedPreferences("crate-server-$account", Context.MODE_PRIVATE)

    private val field get() = "crate-server-$account"

    /** Shows what this account is connected to. The songs on their way for the last one wait until it is back. */
    fun use(account: String?) {
        if (account == this.account) return
        working?.cancel()
        this.account = account
        prefs = prefsOf(account)
        _server.value = if (account == null) null else load()
        _extras.value = read<Extras>("extras") ?: Extras()
        _tasks.value = read<List<KeepTask>>("tasks").orEmpty()
    }

    private fun load(): CrateServer? = secrets.read(field)
        ?.let { runCatching { Json.decodeFromString<CrateLink>(it) }.getOrNull() }
        ?.let { CrateServer(it, graph.http) }

    private inline fun <reified T> read(name: String): T? =
        prefs.getString(name, null)?.let { runCatching { Json.decodeFromString<T>(it) }.getOrNull() }

    /** With the account this phone is signed in to, or with a [code] when there is one. */
    suspend fun connect(address: String, code: String) {
        val mine = account
        val phone = "${Build.MANUFACTURER} ${Build.MODEL}"
        val session = graph.session.value ?: return
        val link = if (code.isBlank()) CrateServer.connect(address, session, phone, graph.http)
            else CrateServer.connect(address, code, phone, graph.http)
        if (account != mine) return
        secrets.write(field, Json.encodeToString(link))
        _server.value = CrateServer(link, graph.http)
        refresh()
    }

    /** Asks again what is switched on. Quiet when crate can't be reached: nothing depends on it. */
    suspend fun refresh() {
        val crate = _server.value ?: return
        try {
            val extras = crate.extras()
            if (_server.value !== crate) return
            show(extras)
        } catch (e: ServerError.WrongLogin) {
            if (_server.value !== crate) return
            forget()
            _news.tryEmit("YouTube and FLAC upgrades were disconnected")
        } catch (e: ServerError) {
            return
        }
        work()
    }

    private fun show(extras: Extras) {
        _extras.value = extras
        prefs.edit { putString("extras", Json.encodeToString(extras)) }
    }

    fun disconnect() {
        val crate = _server.value ?: return
        forget()
        graph.scope.launch { runCatching { crate.leave() } }
    }

    private fun forget() {
        working?.cancel()
        secrets.clear(field)
        prefs.edit { clear() }
        _server.value = null
        _extras.value = Extras()
        _tasks.value = emptyList()
    }

    // --- Keeping songs ---

    fun keep(song: Song, playlist: String? = null, download: Boolean = false) {
        change { all ->
            val before = all.firstOrNull { it.song.id == song.id } ?: KeepTask(song)
            val task = before.copy(
                playlists = before.playlists + listOfNotNull(playlist), download = before.download || download, problem = null,
            )
            all.filter { it.song.id != song.id } + task
        }
        work()
    }

    fun drop(task: KeepTask) = change { all -> all.filter { it.song.id != task.song.id } }

    private fun change(how: (List<KeepTask>) -> List<KeepTask>) {
        _tasks.value = how(_tasks.value)
        prefs.edit { putString("tasks", Json.encodeToString(_tasks.value)) }
    }

    private fun work() {
        if (working?.isActive == true) return
        working = graph.scope.launch {
            var pause = 2_000L
            while (_tasks.value.any { it.problem == null }) {
                pause = if (step()) 3_000 else (pause * 2).coerceAtMost(60_000)
                delay(pause)
            }
        }
    }

    /** Looks once at every song on its way. False when crate can't be reached. */
    suspend fun step(): Boolean {
        val crate = _server.value ?: return true
        // A playlist made on this phone gets another id once the server has it.
        graph.store.value?.let { store ->
            if (_tasks.value.any { task -> task.playlists.any { store.settled(it) != it } }) {
                change { all -> all.map { it.copy(playlists = it.playlists.map(store::settled)) } }
            }
        }
        for (task in _tasks.value.filter { it.problem == null }) {
            val state = try {
                crate.keep(task.song)
            } catch (e: ServerError.Unreachable) {
                return false
            } catch (e: ServerError.Gone) {
                Keeping.Failed("YouTube is off")
            } catch (e: ServerError) {
                Keeping.Failed(e.message ?: "Failed")
            }
            if (_server.value !== crate) return true
            when (state) {
                Keeping.Working -> Unit
                is Keeping.Failed -> {
                    change { all -> all.map { if (it.song.id == task.song.id) it.copy(problem = state.why) else it } }
                    _news.tryEmit("Couldn’t add ${task.song.title}")
                }
                is Keeping.Ready -> if (!arrived(task.song.id, state.songId)) return false
            }
        }
        return true
    }

    /** False when the music server can't be reached now. The song stays a task until it can. */
    private suspend fun arrived(videoId: String, songId: String): Boolean {
        // Read again: it may have been put on another playlist while it was on its way.
        val task = _tasks.value.firstOrNull { it.song.id == videoId } ?: return true
        val mine = account
        graph.sync.sync(everything = true).join()
        if (account != mine) return true
        val store = graph.store.value ?: return true
        if (store.catalog.value?.song(songId) == null) {
            if (graph.sync.state.value.noServer) return false
            // That can have been a sync that was under way before the song was there.
            graph.sync.sync(everything = true).join()
            if (account != mine) return true
        }
        task.playlists.forEach { id -> store.editPlaylist(id) { if (songId in it) it else it + songId } }
        drop(task)
        if (task.playlists.isNotEmpty()) graph.sync.soon()
        if (task.download) store.catalog.value?.song(songId)?.let { graph.downloads.download(listOf(it)) }
        _news.tryEmit("${task.song.title} is in your library")
        return true
    }
}
