package crate.core

import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

/** Lyrics from lrclib.net, a free shared collection, for songs the music server has none for. Only when asked to. */
class LrcLib(private val http: OkHttpClient, private val base: HttpUrl = "https://lrclib.net/".toHttpUrl()) {
    /** Empty when it has none. Only the names and the length of the song are sent. */
    suspend fun lyrics(song: Song): List<LyricLine> {
        val url = base.newBuilder().addPathSegments("api/get")
            .addQueryParameter("artist_name", song.artist)
            .addQueryParameter("track_name", song.title)
            .addQueryParameter("album_name", song.album)
            .addQueryParameter("duration", (song.durationMs / 1000).toString())
            .build()
        return http.ask(Request.Builder().url(url).header("User-Agent", "crate").build()) { response, body ->
            if (response.code == 404) return@ask emptyList()
            if (!response.isSuccessful) throw ServerError.Failed("lrclib.net answered ${response.code}")
            val found = parse(response, body) as? JsonObject ?: return@ask emptyList()
            found.str("syncedLyrics")?.let(::timed)?.ifEmpty { null }
                ?: found.str("plainLyrics")?.trim()?.lines()?.map { LyricLine(it.trim()) }.orEmpty()
        }
    }

    companion object {
        private val STAMP = Regex("""\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?]""")

        /** Reads "[01:02.50] words". A line may carry several times; lines with none are left out. */
        fun timed(lrc: String): List<LyricLine> = lrc.lineSequence().flatMap { line ->
            var rest = line.trim()
            val times = mutableListOf<Long>()
            while (true) {
                val stamp = STAMP.matchAt(rest, 0) ?: break
                val (minutes, seconds, part) = stamp.destructured
                times += minutes.toLong() * 60_000 + seconds.toLong() * 1000 + part.padEnd(3, '0').toLong()
                rest = rest.substring(stamp.range.last + 1).trimStart()
            }
            times.map { LyricLine(rest, it) }.asSequence()
        }.sortedBy { it.atMs }.toList()
    }
}
