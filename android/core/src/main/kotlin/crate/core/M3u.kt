package crate.core

/** Playlists as M3U files, to take them out of crate or bring in ones made elsewhere. */
object M3u {
    /** One line of a file: what it says about the song, and where it said the file was. */
    data class Entry(val artist: String, val title: String, val path: String)

    data class Matched(val songs: List<Song>, val missing: Int)

    /** The paths are made up from the tags: the music server doesn't tell where its files are. */
    fun write(songs: List<Song>): String = buildString {
        appendLine("#EXTM3U")
        songs.forEach { song ->
            fun part(text: String) = text.replace(Regex("[/\\\\\r\n]"), "_")
            appendLine("#EXTINF:${song.durationMs / 1000},${part(song.artist)} - ${part(song.title)}")
            val number = if (song.track > 0) "%02d ".format(song.track) else ""
            val ending = song.format?.lowercase() ?: "mp3"
            appendLine("${part(song.albumArtist)}/${part(song.album)}/$number${part(song.title)}.$ending")
        }
    }

    /** Old players write these files in the alphabet of Windows, not in UTF-8. */
    fun text(bytes: ByteArray): String {
        val text = String(bytes, Charsets.UTF_8)
        // The last letter can be cut in half when only the start of a file was read.
        return if ('\uFFFD' in text.dropLast(1)) String(bytes, charset("windows-1252")) else text
    }

    fun read(text: String): List<Entry> {
        var named: Pair<String, String>? = null
        return text.removePrefix("\uFEFF").lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.mapNotNull { line ->
            if (line.startsWith("#")) {
                if (line.startsWith("#EXTINF:")) {
                    val label = line.substringAfter(',', "")
                    named = if (" - " in label) label.substringBefore(" - ") to label.substringAfter(" - ") else "" to label
                }
                null
            } else {
                val (artist, title) = named ?: ("" to "")
                named = null
                Entry(artist.trim(), title.trim(), line)
            }
        }.toList()
    }

    /** The library's songs for these lines, in the same order. A line that fits no song for sure is counted as missing. */
    fun match(entries: List<Entry>, library: List<Song>): Matched {
        val byTitle = library.groupBy { Catalog.plain(it.title) }
        val songs = entries.mapNotNull { find(it, byTitle) }
        return Matched(songs, entries.size - songs.size)
    }

    private fun find(entry: Entry, byTitle: Map<String, List<Song>>): Song? {
        val parts = entry.path.split('/', '\\')
        val file = parts.last().substringBeforeLast('.')
        // "03 Name", "3. Name" and "1-03 - Name" all carry a track number in front.
        val bare = file.replace(Regex("^(\\d+-)?\\d+[ ._-]+"), "")
        val names = listOf(entry.title, bare, file, bare.substringAfter(" - ")).map(Catalog::plain).filter { it.isNotEmpty() }
        val found = names.firstNotNullOfOrNull { byTitle[it] } ?: return null
        val folders = parts.dropLast(1).map(Catalog::plain).toSet()
        val artist = Catalog.plain(entry.artist)
        val byArtist = found.filter { song ->
            val theirs = listOf(Catalog.plain(song.artist), Catalog.plain(song.albumArtist))
            if (artist.isNotEmpty()) artist in theirs else theirs.any { it in folders } || " - " in bare && Catalog.plain(bare.substringBefore(" - ")) in theirs
        }
        // With no artist to go by, only a title the library has once.
        val fitting = byArtist.ifEmpty { if (artist.isEmpty() && found.size == 1) found else emptyList() }
        return fitting.firstOrNull { Catalog.plain(it.album) in folders } ?: fitting.firstOrNull()
    }
}
