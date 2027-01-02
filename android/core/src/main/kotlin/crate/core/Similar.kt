package crate.core

import kotlin.random.Random

/** Finds songs that go on from the ones just heard. */
object Similar {
    /**
     * [suggested] are ids the server thinks fit, best first. They come first; the library's own tags fill the rest.
     * Never repeats what is in [heard], and at most two songs of one album or [PER_ARTIST] of one artist, so it stays a mix.
     * Songs in [skipped] were left out by hand and never come up.
     */
    fun pick(library: Catalog, heard: List<Song>, suggested: List<String>, count: Int, skipped: Set<String>, chance: Random = Random, here: (Song) -> Boolean = { true }): List<Song> {
        if (heard.isEmpty()) return emptyList()
        val recent = heard.takeLast(20)
        val not = heard.mapTo(mutableSetOf()) { it.id }
        val same = heard.mapTo(mutableSetOf()) { name(it) }
        val genres = recent.mapNotNull { it.genre?.lowercase() }.groupingBy { it }.eachCount()
        val artists = recent.groupingBy { it.albumArtist.lowercase() }.eachCount()

        fun fits(song: Song): Double {
            val genre = (genres[song.genre?.lowercase()] ?: 0).toDouble() / recent.size
            val artist = (artists[song.albumArtist.lowercase()] ?: 0).toDouble() / recent.size
            return genre * 3 + artist * 2
        }
        val fromServer = suggested.mapNotNull(library::song)
        // Liked and often played songs come up more, but never always. Chance is drawn once for each song, before
        // sorting: drawn anew for each comparison, it makes the sort contradict itself and fail.
        val own = library.songs.map { it to fits(it) }.filter { it.second > 0 }
            .map { (song, fit) -> song to fit + (if (song.favourite) 0.5 else 0.0) + minOf(song.plays, 10) * 0.03 + chance.nextDouble() * 1.5 }
            .sortedByDescending { it.second }
            .map { it.first }

        val picked = mutableListOf<Song>()
        val perAlbum = mutableMapOf<String, Int>()
        val perArtist = mutableMapOf<String, Int>()
        for (song in fromServer + own) {
            if (picked.size == count) break
            val artist = song.albumArtist.lowercase()
            if (song.id in not || song.id in skipped || !here(song) || (perAlbum[song.albumId] ?: 0) >= PER_ALBUM || (perArtist[artist] ?: 0) >= PER_ARTIST) continue
            // The same song from another album counts as heard.
            if (!same.add(name(song))) continue
            not += song.id
            perAlbum.merge(song.albumId, 1, Int::plus)
            perArtist.merge(artist, 1, Int::plus)
            picked += song
        }
        return picked
    }

    /** Artists tagged with the same genres as [name], closest first. */
    fun artists(library: Catalog, name: String, count: Int = 8): List<Artist> {
        val genres = library.songs.filter { it.genre != null }.groupBy { it.albumArtist.lowercase() }.mapValues { (_, songs) ->
            songs.groupingBy { it.genre!!.lowercase() }.eachCount().mapValues { it.value.toDouble() / songs.size }
        }
        val mine = genres[name.lowercase()] ?: return emptyList()
        return library.artists.filterNot { it.name.equals(name, ignoreCase = true) }
            .map { artist -> artist to genres[artist.name.lowercase()].orEmpty().entries.sumOf { minOf(it.value, mine[it.key] ?: 0.0) } }
            .filter { it.second > 0 }.sortedByDescending { it.second }.take(count).map { it.first }
    }

    private fun name(song: Song) = Catalog.plain(song.title) + "\n" + song.artist.lowercase()

    private const val PER_ALBUM = 2
    private const val PER_ARTIST = 4
}
