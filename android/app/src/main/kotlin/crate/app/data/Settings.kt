package crate.app.data

import android.content.Context
import androidx.core.content.edit
import crate.core.Tone
import crate.core.Smart
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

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

/** [volume] is a share of the loudest, or null to leave it as it is. */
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
    /** What to do when a pair of headphones or a speaker connects, by [crate.app.play.Output.key]. */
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
    /** Black in place of the dark grey behind everything. */
    /** Asks lrclib.net for lyrics the music server does not have. Off until asked for. */
    val findLyrics: Boolean = false,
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
    /** Rows of the first page that were turned off, by name. */
    val hiddenRows: Set<String> = emptySet(),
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
    /** The account that [kept], [recent], [loved], [smart], [searches] and [skipped] belong to. */
    val account: String? = null,
    /** The same for the accounts that are not on screen. */
    val others: Map<String, Mine> = emptyMap(),
)

class Settings(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    private val _choices = MutableStateFlow(
        prefs.getString("choices", null)?.let { runCatching { json.decodeFromString<Choices>(it) }.getOrNull() } ?: Choices(),
    )
    val choices: StateFlow<Choices> = _choices.asStateFlow()

    fun change(how: (Choices) -> Choices) = synchronized(this) {
        _choices.value = how(_choices.value)
        prefs.edit { putString("choices", json.encodeToString(_choices.value)) }
    }

    /** The text of a backup file. */
    fun backup(): String = json.encodeToString(Backup(Backup.APP, choices.value))

    /** False, with nothing changed, when the text is not a backup of this app. */
    fun restore(text: String): Boolean {
        val file = runCatching { json.decodeFromString<Backup>(text) }.getOrNull()?.takeIf { it.app == Backup.APP } ?: return false
        change { it.restored(file.choices) }
        return true
    }

    fun played(recent: Recent) = change { it.copy(recent = (listOf(recent) + (it.recent - recent)).take(12)) }

    fun keptBy(account: String): Set<String> =
        choices.value.let { if (it.account == account) it.kept else it.others[account]?.kept.orEmpty() }

    /** Brings back what belongs to this account and puts the last one's away. Preferences are shared. */
    fun use(account: String?) = change {
        if (it.account == account) return@change it
        val before = Mine(it.kept, it.recent, it.loved, it.smart, it.searches, it.skipped)
        val all = if (it.account == null) it.others else it.others + (it.account to before)
        val mine = all[account] ?: if (it.account == null) before else Mine()
        it.copy(kept = mine.kept, recent = mine.recent, loved = mine.loved, smart = mine.smart, searches = mine.searches, skipped = mine.skipped, account = account, others = all.filterKeys { key -> key != account })
    }

    /** What belongs to one account goes when it signs out. */
    fun forget(account: String) = change {
        val left = it.copy(others = it.others - account)
        if (it.account == account) left.copy(kept = emptySet(), recent = emptyList(), loved = emptySet(), smart = emptyList(), searches = emptyList(), skipped = emptySet(), account = null) else left
    }
}
