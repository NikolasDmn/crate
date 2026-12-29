package crate.core

import kotlinx.serialization.Serializable
import kotlin.random.Random

/** A playlist that is made of rules: what is in it is worked out from the library each time. */
@Serializable
data class Smart(
    val id: String,
    val name: String = "",
    /** Null takes every genre. */
    val genre: String? = null,
    /** Part of an artist's name. Blank takes everyone. */
    val artist: String = "",
    val favourites: Boolean = false,
    /** The first year of a decade, such as 1990. */
    val decade: Int? = null,
    /** Only songs that reached the library this many days ago or less. Zero takes all. */
    val addedDays: Int = 0,
    /** One of [Listened]. Text, so that one this version doesn't know costs only itself. */
    val heard: String = Listened.ANY.name,
    /** A [SongOrder], or [SHUFFLED]. */
    val order: String = SHUFFLED,
    val limit: Int = 50,
) {
    companion object {
        const val SHUFFLED = "SHUFFLED"
        /** Plays from which a song counts as a regular. */
        const val OFTEN = 3
        const val LATELY_DAYS = 90
    }
}

enum class Listened(val label: String) { ANY("Any"), NEVER("Never played"), OFTEN("Played often"), NOT_LATELY("Not in 3 months") }

private const val DAY = 86_400_000L

/** The songs the rules pick now. A shuffled list holds still for a day, so it doesn't move under a thumb. */
fun Catalog.filled(rules: Smart, now: Long): List<Song> {
    val wanted = Catalog.plain(rules.artist.trim())
    val heard = Listened.entries.find { it.name == rules.heard } ?: Listened.ANY
    // The year belongs to the album.
    val years = if (rules.decade == null) emptyMap() else albums.associate { it.id to it.year }
    val picked = songs.filter { song ->
        (rules.genre == null || song.genre.equals(rules.genre, ignoreCase = true)) &&
            (wanted.isEmpty() || wanted in Catalog.plain(song.artist) || wanted in Catalog.plain(song.albumArtist)) &&
            (!rules.favourites || song.favourite) &&
            (rules.decade == null || years[song.albumId]?.let { it >= rules.decade && it < rules.decade + 10 } == true) &&
            (rules.addedDays == 0 || song.added >= now - rules.addedDays * DAY) &&
            when (heard) {
                Listened.ANY -> true
                Listened.NEVER -> song.plays == 0 && song.playedAt == 0L
                Listened.OFTEN -> song.plays >= Smart.OFTEN
                // Played once upon a time, and left alone since.
                Listened.NOT_LATELY -> song.playedAt > 0 && song.playedAt < now - Smart.LATELY_DAYS * DAY
            }
    }
    val order = SongOrder.entries.find { it.name == rules.order }
    val sorted = if (order == null) picked.sortedBy { it.id }.shuffled(Random((now / DAY) xor rules.id.hashCode().toLong()))
    else Catalog(albums, picked, emptyList()).songs(order)
    return sorted.take(rules.limit)
}
