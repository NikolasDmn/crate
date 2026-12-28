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
)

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
