package crate.app.data

import android.content.Context
import androidx.core.content.edit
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

@Serializable
data class Choices(
    val wifiOnly: Boolean = true,
    val chargingOnly: Boolean = false,
    /** For downloads. Null means no limit. */
    val limitGb: Int? = 32,
    /** Plays songs at an even loudness, when the server knows how loud they are. */
    val evenVolume: Boolean = true,
    /** Playlists whose new songs are downloaded by themselves. */
    val kept: Set<String> = emptySet(),
    val recent: List<Recent> = emptyList(),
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

    fun played(recent: Recent) = change { it.copy(recent = (listOf(recent) + (it.recent - recent)).take(12)) }

    /** What belongs to one account goes when it signs out; preferences stay. */
    fun forgetAccount() = change { it.copy(kept = emptySet(), recent = emptyList()) }
}
