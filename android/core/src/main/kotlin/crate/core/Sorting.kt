package crate.core

/** The orders the albums of a library can be listed in. */
enum class AlbumOrder(val label: String) {
    NAME("By name"), ARTIST("By artist"), NEWEST("Newest first"), YEAR("By release year"),
    MOST_PLAYED("Most played"), LAST_PLAYED("Last played"),
}

/** The same for its songs. */
enum class SongOrder(val label: String) {
    TITLE("By title"), ARTIST("By artist"), NEWEST("Newest first"), MOST_PLAYED("Most played"), LAST_PLAYED("Last played"),
}

/** Albums with the same place in an order, such as the ones never played, follow each other by name. */
fun Catalog.albums(order: AlbumOrder): List<Album> {
    val named = albums.sortedBy { Catalog.sortName(it.name) }
    // Sorting keeps the order of equals, so the list by name is the starting point for every other one.
    return when (order) {
        AlbumOrder.NAME -> named
        AlbumOrder.ARTIST -> albums.sortedWith(compareBy({ Catalog.sortName(it.artist) }, { it.year ?: 0 }))
        AlbumOrder.NEWEST -> named.sortedByDescending { it.added }
        AlbumOrder.YEAR -> named.sortedByDescending { it.year ?: 0 }
        AlbumOrder.MOST_PLAYED -> {
            val plays = albums.associate { album -> album.id to songsOf(album).sumOf { it.plays } }
            named.sortedByDescending { plays.getValue(it.id) }
        }
        AlbumOrder.LAST_PLAYED -> {
            val at = albums.associate { album -> album.id to (songsOf(album).maxOfOrNull { it.playedAt } ?: 0L) }
            named.sortedByDescending { at.getValue(it.id) }
        }
    }
}

fun Catalog.songs(order: SongOrder): List<Song> {
    val titled = songs.map { Catalog.sortName(it.title) to it }.sortedBy { it.first }.map { it.second }
    return when (order) {
        SongOrder.TITLE -> titled
        // An artist's songs come album by album, as they were meant to run.
        SongOrder.ARTIST -> songs.map { Triple(Catalog.sortName(it.artist), Catalog.sortName(it.album), it) }
            .sortedWith(compareBy({ it.first }, { it.second }, { it.third.disc }, { it.third.track })).map { it.third }
        SongOrder.NEWEST -> titled.sortedByDescending { it.added }
        SongOrder.MOST_PLAYED -> titled.sortedByDescending { it.plays }
        SongOrder.LAST_PLAYED -> titled.sortedByDescending { it.playedAt }
    }
}
