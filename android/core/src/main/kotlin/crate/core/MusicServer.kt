package crate.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import javax.net.ssl.SSLException

/** The one seam between the player and whichever server holds the music. */
interface MusicServer {
    val session: Session

    suspend fun albums(): List<Album>

    /** Songs in album order: disc, then track. */
    suspend fun songs(album: Album): List<Song>

    /** The original file, never transcoded. */
    fun streamUrl(songId: String): HttpUrl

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
internal fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

/** Runs a request off the main thread and turns network failures into [ServerError]s. */
internal suspend fun <T> OkHttpClient.ask(request: Request, read: (Response, String) -> T): T =
    runInterruptible(Dispatchers.IO) {
        try {
            newCall(request).execute().use { read(it, it.body.string()) }
        } catch (e: ServerError) {
            throw e
        } catch (e: SSLException) {
            throw ServerError.NotSecure()
        } catch (e: IOException) {
            throw ServerError.Unreachable(e)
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
