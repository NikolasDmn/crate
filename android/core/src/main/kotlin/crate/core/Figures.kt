package crate.core

/** What a library holds, counted. */
data class Figures(
    val songs: Int,
    val albums: Int,
    val artists: Int,
    val hours: Long,
    val bytes: Long,
    val lossless: Int,
    val neverPlayed: Int,
    /** Songs by format, the most common first. */
    val formats: List<Pair<String, Int>>,
) {
    companion object {
        fun of(library: Catalog) = Figures(
            songs = library.songs.size,
            albums = library.albums.size,
            artists = library.artists.size,
            hours = library.songs.sumOf { it.durationMs } / 3_600_000,
            bytes = library.songs.sumOf { it.sizeBytes },
            lossless = library.songs.count { Smart.isLossless(it.format) },
            neverPlayed = library.songs.count { it.plays == 0 },
            formats = library.songs.mapNotNull { it.format?.uppercase() }.groupingBy { it }.eachCount()
                .toList().sortedWith(compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first }),
        )
    }
}
