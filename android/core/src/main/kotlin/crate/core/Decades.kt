package crate.core

/** Albums by the ten years they came out in, latest first. Albums without a year are left out. */
data class Decade(val start: Int, val albums: List<Album>) {
    val label: String get() = "${start}s"

    companion object {
        fun of(albums: List<Album>): List<Decade> = albums.filter { (it.year ?: 0) >= 1000 }
            .groupBy { it.year!! / 10 * 10 }
            .map { (start, mine) -> Decade(start, mine.sortedWith(compareBy<Album> { it.year }.thenBy { Catalog.sortName(it.name) })) }
            .sortedByDescending { it.start }
    }
}
