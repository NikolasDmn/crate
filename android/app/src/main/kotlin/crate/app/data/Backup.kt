package crate.app.data

import crate.core.Listen
import kotlinx.serialization.Serializable

/**
 * What lives only on the phone, as a file to keep: preferences, and each account's favourite and
 * self-filling playlists and what it listened to. Passwords and tokens are never part of it.
 */
@Serializable
data class Backup(val app: String, val choices: Choices, val version: Int = 1, val plays: Map<String, List<Listen>> = emptyMap()) {
    companion object {
        const val APP = "crate"
    }
}

/**
 * [from] laid over what is here. Preferences come from the file. Lists are only added to, so
 * restoring never takes a favourite or a playlist away.
 */
fun Choices.restored(from: Choices): Choices {
    fun Choices.everyone() = if (account == null) others else others + (account to mine())
    val here = everyone()
    val there = from.everyone()
    val all = (here.keys + there.keys).associateWith { (here[it] ?: Mine()).with(there[it] ?: Mine()) }
    val shown = account?.let { all[it] } ?: mine()
    return from.copy(
        places = from.places + places,
        kept = shown.kept, recent = shown.recent, loved = shown.loved, smart = shown.smart, searches = shown.searches, skipped = shown.skipped,
        account = account, others = all.filterKeys { it != account },
    )
}

private fun Mine.with(file: Mine) = Mine(
    kept = kept + file.kept,
    recent = (recent + file.recent).distinct().take(12),
    loved = loved + file.loved,
    // A playlist on both sides takes its rules from the file.
    smart = smart.map { mine -> file.smart.find { it.id == mine.id } ?: mine } + file.smart.filter { theirs -> smart.none { it.id == theirs.id } },
    searches = (searches + file.searches).distinct().take(8),
    skipped = skipped + file.skipped,
)
