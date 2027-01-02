package crate.app.data

import android.content.Context
import androidx.core.content.edit
import crate.core.History
import crate.core.KeptFile
import crate.core.Tone
import crate.core.Smart
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/** Something played lately, to jump back into. */
@Serializable
data class Recent(val kind: Kind, val id: String) {
    enum class Kind { ALBUM, PLAYLIST }
}

/** What one account keeps on this phone, and what was played from it. */
@Serializable
data class Mine(
    val kept: Set<String> = emptySet(),
    val recent: List<Recent> = emptyList(),
    val loved: Set<String> = emptySet(),
    val smart: List<Smart> = emptyList(),
    val searches: List<String> = emptyList(),
    val skipped: Set<String> = emptySet(),
)

/** What to do when an output connects. [volume] is a share of the loudest, or null to leave it as it is. */
@Serializable
data class Habit(val play: Boolean = false, val volume: Float? = null)

@Serializable
data class Choices(
    val wifiOnly: Boolean = true,
    val chargingOnly: Boolean = false,
    /** For downloads. Null means no limit. */
    val limitGb: Int? = 32,
    /** Plays songs at an even loudness, when the server knows how loud they are. */
    val evenVolume: Boolean = true,
    /** Decibels added to the level that even volume aims for. */
    val level: Int = 0,
    /** Asks the server for a smaller file on mobile data. Off, as it costs quality and the joins of gapless albums. */
    val smallOnMobile: Boolean = false,
    /** Goes on with similar songs when the queue runs out. Off until asked for: an album is allowed to end. */
    val goOn: Boolean = false,
    /** How each output sounds, by its key. */
    val tones: Map<String, Tone> = emptyMap(),
    /** What to do when headphones or a speaker connect, by the key of the output. */
    val habits: Map<String, Habit> = emptyMap(),
    /** How the library lists albums and songs, by name. Kept as text, so that an unknown one costs only itself. */
    val albumOrder: String = "NAME",
    val songOrder: String = "TITLE",
    val listOrder: String = "NAME",
    val artistOrder: String = "NAME",
    /** Albums one under another, in place of a wall of covers. */
    val albumsAsList: Boolean = false,
    /** Shuffle and repeat sit beside the heart on the notification and the lock screen. */
    val notificationModes: Boolean = false,
    /** The screen doesn't sleep while the player is open. */
    val screenOn: Boolean = false,
    /** The app opens on the library, in place of the home page. */
    val startOnLibrary: Boolean = false,
    /** The player counts down to the end of a song, in place of showing how long it is. */
    val timeLeft: Boolean = false,
    /** Which of the lyrics' text sizes is on. */
    val lyricsSize: Int = 1,
    /** Asks lrclib.net for lyrics the music server does not have. Off until asked for. */
    val findLyrics: Boolean = false,
    /** Black in place of the dark grey behind everything. */
    val black: Boolean = false,
    /** The highlight colour, by name. */
    val accent: String = "CORAL",
    /** Where long recordings were left, by account and song. */
    val places: Map<String, Long> = emptyMap(),
    val speed: Float = 1f,
    /** Seconds by which a song runs into the next. Zero, as installed, leaves the joins alone. */
    val crossfade: Int = 0,
    val skipSilence: Boolean = false,
    /** The same sound in both ears. */
    val mono: Boolean = false,
    /** Rows of the first page that were turned off, by name, until [rows] took over. */
    val hiddenRows: Set<String> = emptySet(),
    /** The rows that the first page shows, by name. Null until someone picks them. */
    val rows: Set<String>? = null,
    /** Looks for Chromecast devices. Off until asked for. */
    val cast: Boolean = false,
    /** Asks GitHub once a day whether there is a newer build of this app. */
    val updates: Boolean = true,
    /** Playlists whose new songs are downloaded by themselves. */
    val kept: Set<String> = emptySet(),
    val recent: List<Recent> = emptyList(),
    /** Favourite playlists. Servers have no common way to keep these, so they stay on the phone. */
    val loved: Set<String> = emptySet(),
    /** Playlists made of rules. No server has a common way to keep them either. */
    val smart: List<Smart> = emptyList(),
    /** What was searched for and led somewhere, the latest first. */
    val searches: List<String> = emptyList(),
    /** Songs left out of shuffle, mixes that play by themselves and similar songs. */
    val skipped: Set<String> = emptySet(),
    /** Writes a backup to the phone's Downloads folder every week. */
    val weekly: Boolean = true,
    /** The account that [kept], [recent], [loved], [smart], [searches] and [skipped] belong to. */
    val account: String? = null,
    /** The same for the accounts that are not on screen. Only filled in for a backup. */
    val others: Map<String, Mine> = emptyMap(),
) {
    fun mine() = Mine(kept, recent, loved, smart, searches, skipped)

    fun with(mine: Mine) = copy(
        kept = mine.kept, recent = mine.recent, loved = mine.loved, smart = mine.smart, searches = mine.searches, skipped = mine.skipped,
    )
}

/**
 * Preferences, and the lists each account has only on this phone. Preferences are easily set again,
 * the lists are not: they have a file for each account, which stays when the account signs out.
 */
class Settings(context: Context, private val history: History) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }
    private val folder = File(context.filesDir, "lists")
    private val files = mutableMapOf<String, KeptFile<Mine>>()

    // False while the file of the account on screen is behind, on a full phone. The preferences hold the lists until it isn't.
    private var filed = false

    private val _choices = MutableStateFlow(open())
    val choices: StateFlow<Choices> = _choices.asStateFlow()

    private fun file(account: String) = synchronized(files) {
        files.getOrPut(account) { KeptFile(File(folder, "$account.json"), Mine.serializer()) }
    }

    private fun open(): Choices {
        val text = prefs.getString("choices", null)
        val read = text?.let { runCatching { json.decodeFromString<Choices>(it) }.getOrNull() }
        if (text != null && read == null) prefs.edit { putString("unreadable", text) }
        val saved = read ?: Choices()
        // Until 2027 the lists of every account were part of the preferences. They move out, and only then leave there.
        val left = saved.others.filter { (key, mine) -> !file(key).write(mine) }
        val account = saved.account ?: return saved.copy(others = left).also(::store)
        val now = if (saved.mine() != Mine()) saved else saved.with(file(account).read() ?: Mine())
        filed = saved.mine() == Mine() || file(account).write(saved.mine())
        return now.copy(others = left).also(::store)
    }

    private fun store(choices: Choices) {
        val kept = if (filed && choices.account != null) choices.with(Mine()) else choices
        prefs.edit { putString("choices", json.encodeToString(kept)) }
    }

    fun change(how: (Choices) -> Choices) = synchronized(this) {
        val before = _choices.value
        val next = how(before)
        _choices.value = next
        val account = next.account
        if (account != null && (!filed || before.account != account || before.mine() != next.mine())) {
            filed = file(account).write(next.mine())
        }
        store(next)
    }

    private fun listsOf(account: String): Mine =
        choices.value.let { if (it.account == account) it.mine() else it.others[account] ?: file(account).read() ?: Mine() }

    // With the accounts that signed out.
    private fun everyone(): Map<String, Mine> =
        (folder.list().orEmpty().filter { it.endsWith(".json") }.map { it.removeSuffix(".json") } + choices.value.others.keys)
            .distinct().associateWith(::listsOf)

    /** The text of a backup file. */
    fun backup(): String {
        val now = choices.value
        val all = everyone()
        val plays = all.keys.associateWith(history::read).filterValues { it.isNotEmpty() }
        return json.encodeToString(Backup(Backup.APP, now.copy(others = all.filterKeys { it != now.account }), plays = plays))
    }

    /** False, with nothing changed, when the text is not a backup of this app. */
    fun restore(text: String): Boolean {
        val from = runCatching { json.decodeFromString<Backup>(text) }.getOrNull()?.takeIf { it.app == Backup.APP } ?: return false
        change { now ->
            val all = now.copy(others = everyone().filterKeys { it != now.account }).restored(from.choices)
            all.copy(others = all.others.filter { (key, mine) -> !file(key).write(mine) })
        }
        from.plays.forEach(history::addAll)
        return true
    }

    fun played(recent: Recent) = change { it.copy(recent = (listOf(recent) + (it.recent - recent)).take(12)) }

    /**
     * A playlist made on the phone gets another id once its server has it. The lists here go along, or its downloads
     * and its heart would be switched off. True when something changed.
     */
    fun follow(arrived: Map<String, String>): Boolean {
        fun Set<String>.moved() = mapTo(mutableSetOf()) { arrived[it] ?: it }
        fun Choices.moved() = copy(
            kept = kept.moved(), loved = loved.moved(),
            recent = recent.map { if (it.kind == Recent.Kind.PLAYLIST) it.copy(id = arrived[it.id] ?: it.id) else it }.distinct(),
        )
        if (choices.value.let { it.moved() == it }) return false
        change { it.moved() }
        return true
    }

    fun keptBy(account: String): Set<String> = listsOf(account).kept

    /** Brings back what belongs to this account and puts the last one's away. Preferences are shared. */
    fun use(account: String?) = change {
        if (it.account == account) return@change it
        // Not written yet, as the phone was full: it waits in memory and in the preferences.
        val left = if (it.account == null || filed) it.others else it.others + (it.account to it.mine())
        val next = when {
            account == null -> Mine()
            it.account == null && it.mine() != Mine() -> it.mine()
            else -> left[account] ?: file(account).read() ?: Mine()
        }
        it.with(next).copy(account = account, others = left.filterKeys { key -> key != account })
    }

    /** Erases the lists of an account that is not on screen any more. */
    fun forget(account: String) {
        change { it.copy(others = it.others - account, places = it.places.filterKeys { key -> !key.startsWith("$account/") }) }
        file(account).delete()
    }
}
