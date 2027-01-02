package crate.core

import kotlin.random.Random

/** A shuffle that keeps one artist, and then one album, from coming twice in a row. */
object Shuffle {
    /** [songs] without those left out of shuffle. When that would leave nothing, all of them were asked for. */
    fun without(songs: List<Song>, skipped: Set<String>): List<Song> = songs.filterNot { it.id in skipped }.ifEmpty { songs }

    /**
     * [spread], with songs heard after [since] behind all the others. Shuffling a playlist every day
     * then brings up the rest of it first, in place of some of yesterday's songs again. Of more than [most], that
     * many are drawn before they are spread, as spreading a whole library takes seconds on a phone.
     */
    fun <T> fresh(items: List<T>, song: (T) -> Song, since: Long, chance: Random = Random, most: Int = Int.MAX_VALUE): List<T> {
        fun some(of: List<T>, count: Int) = if (of.size <= count) of else of.shuffled(chance).take(count)
        val (heard, rest) = items.partition { song(it).playedAt > since }
        val first = spread(some(rest, most), song, chance = chance)
        return first + spread(some(heard, most - first.size), song, after = first.lastOrNull()?.let(song), chance = chance)
    }

    /** Whole albums in a random order, each from its first track, without the songs left out of shuffle. */
    fun albums(library: Catalog, skipped: Set<String>, chance: Random = Random, here: (Song) -> Boolean = { true }): List<Song> {
        val albums = library.albums.mapNotNull { album -> library.songsOf(album).filter { it.id !in skipped && here(it) }.ifEmpty { null } }
        return spread(albums, { it.first() }, chance = chance).flatten()
    }

    /**
     * Every order is possible that never repeats an artist back to back, as long as the songs allow one.
     * [after] is the song playing now, if the result follows it.
     */
    fun <T> spread(items: List<T>, song: (T) -> Song, after: Song? = null, chance: Random = Random): List<T> =
        apart(items, { song(it).artist.lowercase() }, after?.artist?.lowercase(), chance) { ofArtist ->
            apart(ofArtist, { song(it).albumId }, after?.albumId, chance) { it.shuffled(chance) }
        }

    private fun <T> apart(items: List<T>, key: (T) -> String, after: String?, chance: Random, inside: (List<T>) -> List<T>): List<T> {
        class Group(val key: String, songs: List<T>) {
            val songs = ArrayDeque(songs)
        }
        val groups = items.groupBy(key).map { (key, songs) -> Group(key, inside(songs)) }.toMutableList()
        val result = ArrayList<T>(items.size)
        var last = after
        var left = items.size
        while (left > 0) {
            // A group with more than half of what is left has to go now, or it ends up next to itself.
            var next = groups.firstOrNull { it.songs.size * 2 > left && it.key != last }
            if (next == null) {
                val open = left - (groups.firstOrNull { it.key == last }?.songs?.size ?: 0)
                if (open == 0) next = groups.first() // only one group is left
                else {
                    var at = chance.nextInt(open)
                    next = groups.first { group -> group.key != last && run { at -= group.songs.size; at < 0 } }
                }
            }
            result += next.songs.removeFirst()
            last = next.key
            left--
            if (next.songs.isEmpty()) groups.remove(next)
        }
        return result
    }
}
