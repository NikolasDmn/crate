package crate.core

/** What was listened to most over some stretch of time, from the songs heard on this phone. */
data class Stats(
    val plays: Int,
    val durationMs: Long,
    val songs: List<Pair<Song, Int>>,
    val albums: List<Pair<Album, Int>>,
    val artists: List<Pair<Artist, Int>>,
    val genres: List<Pair<Genre, Int>>,
) {
    companion object {
        /** [heard] holds a song's ID once for each time it was played. */
        fun of(heard: List<String>, catalog: Catalog, most: Int = 10): Stats {
            val songs = heard.mapNotNull(catalog::song)
            fun <K> count(by: (Song) -> K) = songs.groupingBy(by).eachCount().entries.sortedByDescending { it.value }
            val albums = catalog.albums.associateBy { it.id }
            val artists = catalog.artists.associateBy { it.name.lowercase() }
            val genres = catalog.genres.associateBy { it.name.lowercase() }
            return Stats(
                songs.size, songs.sumOf { it.durationMs },
                count { it }.take(most).map { it.key to it.value },
                count { it.albumId }.mapNotNull { one -> albums[one.key]?.let { it to one.value } }.take(most),
                count { it.albumArtist.lowercase() }.mapNotNull { one -> artists[one.key]?.let { it to one.value } }.take(most),
                // A genre belongs to an album here, as it does everywhere else in the library.
                count { albums[it.albumId]?.genre?.lowercase() }
                    .mapNotNull { one -> one.key?.let(genres::get)?.let { it to one.value } }.take(most),
            )
        }
    }
}
