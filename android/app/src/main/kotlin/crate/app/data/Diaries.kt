package crate.app.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import androidx.core.content.edit
import crate.app.Graph
import crate.core.Heard
import crate.core.LastFm
import crate.core.LastFmLink
import crate.core.ListenBrainz
import crate.core.ListenBrainzLink
import crate.core.PlayDiary
import crate.core.ServerError
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

/**
 * Sends plays to ListenBrainz and Last.fm, for those who connected them. Without
 * either nothing is written down and nothing is sent. Shared by all accounts.
 */
class Diaries(context: Context, private val graph: Graph, private val secrets: SecretStore) {
    enum class Kind(val label: String) { LISTENBRAINZ("ListenBrainz"), LASTFM("Last.fm") }

    /** A connected service, the plays it still has to get, and whether it stopped accepting this phone. */
    data class Connected(val diary: PlayDiary, val waiting: List<Heard> = emptyList(), val refused: Boolean = false)

    private val prefs = context.getSharedPreferences("diaries", Context.MODE_PRIVATE)
    private val _connected = MutableStateFlow(Kind.entries.mapNotNull { kind -> load(kind)?.let { kind to it } }.toMap())
    val connected: StateFlow<Map<Kind, Connected>> = _connected.asStateFlow()

    /** A Last.fm sign-in that waits for the person to allow it in the browser. */
    private val _asking = MutableStateFlow(lastFm()?.takeIf { it.session.isEmpty() })
    val asking: StateFlow<LastFmLink?> = _asking.asStateFlow()

    private val turn = Mutex()

    init {
        context.getSystemService(ConnectivityManager::class.java)
            .registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = sendSoon()
            })
    }

    private fun lastFm() = secrets.read(Kind.LASTFM.name)?.let { runCatching { Json.decodeFromString<LastFmLink>(it) }.getOrNull() }

    private fun load(kind: Kind): Connected? {
        val diary = when (kind) {
            Kind.LISTENBRAINZ -> secrets.read(kind.name)
                ?.let { runCatching { Json.decodeFromString<ListenBrainzLink>(it) }.getOrNull() }?.let { ListenBrainz(it, graph.http) }
            Kind.LASTFM -> lastFm()?.takeIf { it.session.isNotEmpty() }?.let { LastFm(it, graph.http) }
        } ?: return null
        val waiting = prefs.getString(kind.name, null)?.let { runCatching { Json.decodeFromString<List<Heard>>(it) }.getOrNull() }
        return Connected(diary, waiting.orEmpty())
    }

    suspend fun connectListenBrainz(address: String, token: String) {
        val link = ListenBrainz.connect(address, token, graph.http)
        secrets.write(Kind.LISTENBRAINZ.name, Json.encodeToString(link))
        add(Kind.LISTENBRAINZ, ListenBrainz(link, graph.http))
    }

    /** Returns the page where the person allows it. */
    suspend fun askLastFm(apiKey: String, secret: String): String {
        val link = LastFm.begin(apiKey, secret, graph.http)
        secrets.write(Kind.LASTFM.name, Json.encodeToString(link))
        _asking.value = link
        return link.allowPage
    }

    /** False when it was not allowed yet. */
    suspend fun finishLastFm(): Boolean {
        val link = LastFm.finish(_asking.value ?: return false, graph.http) ?: return false
        secrets.write(Kind.LASTFM.name, Json.encodeToString(link))
        _asking.value = null
        add(Kind.LASTFM, LastFm(link, graph.http))
        return true
    }

    fun stopAsking() {
        if (_asking.value != null) secrets.clear(Kind.LASTFM.name)
        _asking.value = null
    }

    private fun add(kind: Kind, diary: PlayDiary) = change { all ->
        // Signing in again keeps what was waiting, unless it is someone else.
        val before = all[kind]?.takeIf { it.diary.userName == diary.userName }
        all + (kind to Connected(diary, before?.waiting.orEmpty()))
    }.also { sendSoon() }

    fun disconnect(kind: Kind) {
        secrets.clear(kind.name)
        change { it - kind }
    }

    fun heard(play: Heard) {
        if (_connected.value.isEmpty()) return
        change { all -> all.mapValues { (_, one) -> one.copy(waiting = (one.waiting + play).takeLast(MOST)) } }
        sendSoon()
    }

    private fun change(how: (Map<Kind, Connected>) -> Map<Kind, Connected>) = synchronized(this) {
        val before = _connected.value
        val after = how(before)
        _connected.value = after
        prefs.edit {
            Kind.entries.filter { before[it]?.waiting != after[it]?.waiting }.forEach { kind ->
                val waiting = after[kind]?.waiting.orEmpty()
                if (waiting.isEmpty()) remove(kind.name) else putString(kind.name, Json.encodeToString(waiting))
            }
        }
    }

    private fun sendSoon() {
        if (_connected.value.values.any { it.waiting.isNotEmpty() }) graph.scope.launch { send() }
    }

    /** Sends all that waits. What can't be sent now goes with the next play, or when the network is back. */
    suspend fun send() = turn.withLock {
        withContext(Dispatchers.Default) { Kind.entries.forEach { send(it) } }
    }

    private suspend fun send(kind: Kind) {
        var size = Int.MAX_VALUE
        while (true) {
            val one = _connected.value[kind] ?: return
            if (one.refused || one.waiting.isEmpty()) return
            val plays = one.waiting.take(minOf(size, one.diary.batch))
            val taken = try {
                one.diary.send(plays)
            } catch (e: ServerError.WrongLogin) {
                changeIfSame(kind, one) { it.copy(refused = true) }
                return
            } catch (e: ServerError) {
                return
            }
            // One play the service can't read must not hold back the others.
            if (!taken && plays.size > 1) size = 1
            else changeIfSame(kind, one) { it.copy(waiting = it.waiting - plays.toSet()) }
        }
    }

    // It may have been disconnected, or connected anew, while a request was on its way.
    private fun changeIfSame(kind: Kind, one: Connected, how: (Connected) -> Connected) = change { all ->
        val now = all[kind]
        if (now?.diary === one.diary) all + (kind to how(now)) else all
    }

    private companion object {
        const val MOST = 5_000
    }
}
