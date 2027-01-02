package crate.core

import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * What guests may do: look for songs and add them to the queue, not too many at a time. Nothing else, and
 * nothing of it is saved. [known] finds a song of the library; others can be added once a search has shown them.
 */
class GuestDesk(
    private val find: suspend (String) -> List<Song>,
    private val known: (String) -> Song?,
    /** The songs that need no adding, as they play now or soon. */
    private val coming: () -> Set<String>,
    /** False when the song can't be played where the music is now. */
    private val add: (Song) -> Boolean,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val shown = LinkedHashMap<String, Song>()
    private val recent = mutableMapOf<String, MutableList<Long>>() // when each guest added
    private val _added = MutableStateFlow(0)

    /** How many songs guests have added. */
    val added: StateFlow<Int> = _added.asStateFlow()

    suspend fun search(typed: String): List<Song> {
        val found = find(typed.take(80)).distinctBy { it.id }.take(MOST_FOUND)
        synchronized(this) {
            found.forEach { shown[it.id] = it }
            while (shown.size > MOST_KEPT) shown.remove(shown.keys.first())
        }
        return found
    }

    /** "added", or why not: "already", "wait", "full" or "gone". */
    @Synchronized
    fun take(guest: String, songId: String): String {
        val wanted = known(songId) ?: shown[songId] ?: return "gone"
        if (wanted.id in coming()) return "already"
        if (_added.value >= MOST_IN_ALL) return "full"
        val theirs = recent.getOrPut(guest) { mutableListOf() }
        theirs.removeAll { now() - it > WHILE }
        if (theirs.size >= MOST_EACH) return "wait"
        if (!add(wanted)) return "gone"
        theirs += now()
        _added.update { it + 1 }
        return "added"
    }

    /** Answers what guests ask on crate's page, until it is cancelled. */
    suspend fun serve(crate: CrateServer, token: String, onLost: (Boolean) -> Unit = {}): Unit =
        serveAsks(crate, token, onLost = onLost) { answer(crate, token, it) }

    private suspend fun answer(crate: CrateServer, token: String, ask: GuestAsk) = try {
        if (ask.song != null) crate.answerGuest(token, ask.id, said = take(ask.guest, ask.song))
        else crate.answerGuest(token, ask.id, search(ask.search.orEmpty()))
    } catch (e: ServerError) {
        Unit // The page tells the guest to try again.
    }

    private companion object {
        const val WHILE = 10 * 60_000L
        const val MOST_EACH = 10
        const val MOST_IN_ALL = 300
        const val MOST_KEPT = 1_000
        const val MOST_FOUND = 40
    }
}

/**
 * Fetches what is asked on crate and hands it to [answer], until it is cancelled. The phone loses its connection now
 * and then, and crate forgets its pages when it restarts: the same page is opened again, as its code is on a wall.
 * [ready] is waited for before each look.
 */
suspend fun serveAsks(
    crate: CrateServer, token: String, own: Boolean = false, ready: suspend () -> Unit = {},
    onLost: (Boolean) -> Unit = {}, answer: suspend (GuestAsk) -> Unit,
): Unit = coroutineScope {
    var tries = 0
    while (true) {
        ready()
        try {
            val asks = crate.guestAsks(token)
            tries = 0
            onLost(false)
            asks.forEach { ask -> launch { answer(ask) } }
        } catch (e: ServerError.Gone) {
            if (tries++ > 0) delay(WAIT)
            try {
                crate.openGuests(token, own)
            } catch (e: ServerError) {
                onLost(true)
            }
        } catch (e: ServerError) {
            if (tries++ > 0) onLost(true)
            delay(minOf(WAIT * tries, LONGEST_WAIT))
        }
    }
}

private const val WAIT = 2_000L
private const val LONGEST_WAIT = 20_000L
