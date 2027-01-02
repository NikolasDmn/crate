package crate.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.booleanOrNull
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.time.OffsetDateTime
import javax.net.ssl.SSLException

/** The one seam between the player and whichever server holds the music. */
interface MusicServer {
    val session: Session

    suspend fun albums(): List<Album>

    /** Songs in album order: disc, then track. */
    suspend fun songs(album: Album): List<Song>

    /** Every song in the library. */
    suspend fun allSongs(): List<Song>

    /**
     * Every playlist this account can see, with its songs.
     *
     * [known] holds the copies already on the phone. A server that marks changes
     * is only asked for the ones that are different.
     */
    suspend fun playlists(known: List<Playlist> = emptyList()): List<Playlist>

    /** Null when the playlist is gone. */
    suspend fun playlist(id: String): Playlist?

    suspend fun createPlaylist(name: String, songIds: List<String>): String

    suspend fun renamePlaylist(id: String, name: String)

    /** The songs stay. */
    suspend fun deletePlaylist(id: String)

    /**
     * Makes the playlist, which holds [before] now, hold exactly these songs. A server that can't do
     * that in one step is asked for small ones, so that failing halfway loses nothing.
     */
    suspend fun writePlaylist(id: String, songIds: List<String>, before: List<String>)

    suspend fun favouriteSongs(): Set<String>

    suspend fun setFavourite(songId: String, favourite: Boolean)

    suspend fun setAlbumFavourite(albumId: String, favourite: Boolean)

    /** The names of the artists that have a heart. */
    suspend fun favouriteArtists(): Set<String> = emptySet()

    /** Servers know artists by an ID of their own, which [albumId], one of this artist's albums, leads to. */
    suspend fun setArtistFavourite(name: String, albumId: String, favourite: Boolean) = Unit

    /** Counts a play that happened at [atMs], which can be long ago. */
    suspend fun reportPlay(songId: String, atMs: Long)

    /** Ids of songs the server thinks go well with this one, best first. Empty when it has no idea. */
    suspend fun similar(songId: String, count: Int): List<String>

    suspend fun lyrics(songId: String): List<LyricLine>

    /** The original file, never transcoded. */
    fun streamUrl(songId: String): HttpUrl

    /**
     * For a speaker, which can't send [authHeader]: the address holds the sign-in, so it goes to nothing else.
     * The original file, or an MP3 made by the server when [convert] is true.
     */
    fun castUrl(songId: String, convert: Boolean): HttpUrl

    /** The song as an MP3 of 192 kbit/s, for connections where every megabyte counts. */
    fun smallUrl(songId: String): HttpUrl

    fun coverUrl(coverId: String, size: Int = 600): HttpUrl

    /** Sent with every request to this server, and to no other host. */
    val authHeader: String?
}

fun musicServer(session: Session, http: OkHttpClient, clientVersion: String): MusicServer = when (session.kind) {
    ServerKind.JELLYFIN -> JellyfinServer(session, http, clientVersion)
    ServerKind.SUBSONIC -> SubsonicServer(session, http)
}

internal const val PAGE = 500
internal val json = Json { ignoreUnknownKeys = true }

internal fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }
internal fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
internal fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull
internal fun JsonObject.float(key: String): Float? = (this[key] as? JsonPrimitive)?.floatOrNull
internal fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
internal fun JsonObject.time(key: String): Long =
    str(key)?.let { runCatching { OffsetDateTime.parse(it).toInstant().toEpochMilli() }.getOrNull() } ?: 0
internal fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

/**
 * Another network can have some other device at the music server's address, and it may answer with nothing or anything.
 * That must count as a failure: read as an empty library, it would take the music off this phone.
 */
internal fun JsonElement?.body(): JsonObject = this as? JsonObject ?: throw ServerError.NotAMusicServer()
internal fun JsonObject.needed(key: String): String = str(key) ?: throw ServerError.NotAMusicServer()
internal fun Iterable<JsonElement>?.objects(): List<JsonObject> = this?.filterIsInstance<JsonObject>().orEmpty()

// What a proxy, or Cloudflare from 520 on, answers when it can't get through. Not when it took too long: one heavy request can do that.
private val AWAY = setOf(502, 503, 520, 521, 522, 523, 530)

internal fun isObject(body: String) = runCatching { json.parseToJsonElement(body) }.getOrNull() is JsonObject

/** Runs a request off the main thread and turns network failures into [ServerError]s. */
internal suspend fun <T> OkHttpClient.ask(request: Request, read: (Response, String) -> T): T = withContext(Dispatchers.IO) {
    suspendCancellableCoroutine { waiting ->
        val call = newCall(request)
        // A request that nobody needs any more would hold up what comes next. Changes are left to finish.
        if (request.method == "GET") waiting.invokeOnCancellation { call.cancel() }
        waiting.resumeWith(runCatching {
            try {
                call.execute().use {
                    val body = it.body.string()
                    // The server behind this is starting again. That says nothing about the song or playlist that was asked for.
                    if (it.code in AWAY && !isObject(body)) throw IOException("HTTP ${it.code}")
                    read(it, body)
                }
            } catch (e: ServerError) {
                throw e
            } catch (e: SSLException) {
                throw ServerError.NotSecure()
            } catch (e: IOException) {
                throw ServerError.Unreachable(e)
            }
        })
    }
}

internal fun parse(response: Response, body: String): JsonElement {
    if (response.header("Content-Type").orEmpty().startsWith("text/html")) throw ServerError.LoginPageInFront()
    return try {
        json.parseToJsonElement(body)
    } catch (e: SerializationException) {
        throw ServerError.Failed("The server's answer could not be read (HTTP ${response.code})")
    }
}
