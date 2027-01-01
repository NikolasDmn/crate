package crate.core

import kotlinx.serialization.Serializable

@Serializable
data class Album(
    val id: String,
    val name: String,
    val artist: String,
    val year: Int? = null,
    val coverId: String? = null,
    val songCount: Int = 0,
    val genre: String? = null,
    /** When the server first saw it, in milliseconds. */
    val added: Long = 0,
    val favourite: Boolean = false,
)

@Serializable
data class Song(
    val id: String,
    val title: String,
    val artist: String,
    val albumId: String,
    val album: String,
    val albumArtist: String,
    val disc: Int = 1,
    val track: Int = 0,
    val durationMs: Long = 0,
    val coverId: String? = null,
    val format: String? = null,
    val sizeBytes: Long = 0,
    val genre: String? = null,
    /** Loudness corrections in decibels, when the server knows them. */
    val trackGain: Float? = null,
    val albumGain: Float? = null,
    val favourite: Boolean = false,
    val added: Long = 0,
    /** By this person, on any device the server counts. */
    val plays: Int = 0,
    val playedAt: Long = 0,
) {
    /**
     * One of the songs crate added, by the album artist it tags them with. They lie in one folder, which
     * the server can show as one album, but they were not made to follow each other.
     */
    val loose get() = albumArtist == "crate"
}

@Serializable
data class Playlist(
    val id: String,
    val name: String,
    /** In playlist order. A song can be here more than once. */
    val songIds: List<String> = emptyList(),
    /** False for lists the server fills in by itself, or that belong to someone else. */
    val editable: Boolean = true,
    /** The server's own mark of the last change. Null when it has none. */
    val version: String? = null,
)

@Serializable
data class LyricLine(val text: String, /** Null when the lyrics are not timed. */ val atMs: Long? = null)

enum class ServerKind { JELLYFIN, SUBSONIC }

/**
 * A signed-in account. It never holds the password: Jellyfin issues a token, and
 * Subsonic accepts a salted hash of the password instead.
 */
@Serializable
data class Session(
    val kind: ServerKind,
    val baseUrl: String,
    val serverName: String,
    val userName: String,
    val userId: String = "",
    val token: String,
    val salt: String = "",
    val deviceId: String,
) {
    override fun toString() = "Session($kind, $serverName)"
}
