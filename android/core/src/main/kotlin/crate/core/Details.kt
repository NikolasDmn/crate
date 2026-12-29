package crate.core

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs

/** What is known about one song and its file, as names and values. What the server didn't say is left out. */
fun Catalog.details(song: Song, zone: ZoneId = ZoneId.systemDefault()): List<Pair<String, String>> {
    val dates = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.UK).withZone(zone)
    fun day(at: Long) = if (at > 0) dates.format(Instant.ofEpochMilli(at)) else null
    val seconds = song.durationMs / 1000.0
    // The file over its length, so the cover and tags inside it count too.
    val rate = if (song.sizeBytes > 0 && seconds >= 1) "${Math.round(song.sizeBytes * 8 / seconds / 1000)} kbps on average" else null
    fun gain(db: Float) = (if (db < 0) "−" else "+") + String.format(Locale.UK, "%.1f dB", abs(db))
    return listOfNotNull(
        song.format?.takeIf { it.isNotBlank() }?.let { "Format" to it.uppercase(Locale.UK) },
        rate?.let { "Bit rate" to it },
        if (song.sizeBytes > 0) "Size" to String.format(Locale.UK, "%.1f MB", song.sizeBytes / 1e6) else null,
        song.album.takeIf { it.isNotBlank() }?.let { "Album" to it },
        album(song.albumId)?.year?.takeIf { it > 0 }?.let { "Released" to "$it" },
        if (song.track > 0) "Track" to (if (song.disc > 1) "${song.track}, disc ${song.disc}" else "${song.track}") else null,
        song.genre?.takeIf { it.isNotBlank() }?.let { "Genre" to it },
        day(song.added)?.let { "Added" to it },
        "Played" to when (song.plays) { 0 -> "Never"; 1 -> "Once"; else -> "${song.plays} times" },
        day(song.playedAt)?.let { "Last played" to it },
        song.trackGain?.let { "Volume correction" to gain(it) },
        song.albumGain?.let { "Album correction" to gain(it) },
    )
}
