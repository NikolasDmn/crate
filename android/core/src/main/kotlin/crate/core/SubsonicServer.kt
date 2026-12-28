package crate.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.security.MessageDigest
import java.security.SecureRandom

/** Navidrome and every other server that speaks the Subsonic API. */
class SubsonicServer(override val session: Session, private val http: OkHttpClient) : MusicServer {
    private val base = session.baseUrl.toHttpUrl()

    // Subsonic signs each address instead.
    override val authHeader: String? = null

    override suspend fun albums(): List<Album> {
        val found = mutableListOf<Album>()
        while (true) {
            val answer = call("getAlbumList2", "type" to "alphabeticalByName", "size" to "$PAGE", "offset" to "${found.size}")
            val page = answer.obj("albumList2").list("album")
            page.mapTo(found) { it.toAlbum() }
            if (page.size < PAGE) return found.distinctBy { it.id }
        }
    }

    override suspend fun songs(album: Album): List<Song> =
        call("getAlbum", "id" to album.id).obj("album").list("song")
            .map { it.toSong(album) }.sortedWith(compareBy({ it.disc }, { it.track }))

    override fun streamUrl(songId: String) = url(base, session, "stream", "id" to songId, "format" to "raw")

    override fun coverUrl(coverId: String, size: Int) = url(base, session, "getCoverArt", "id" to coverId, "size" to "$size")

    private suspend fun call(method: String, vararg query: Pair<String, String>) =
        call(http, url(base, session, method, *query)) ?: throw ServerError.NotAMusicServer()

    private fun JsonObject?.list(key: String) = (this?.get(key) as? JsonArray).orEmpty().map { it.jsonObject }

    private fun JsonObject.toAlbum() = Album(
        id = str("id")!!,
        name = str("name") ?: str("title") ?: "Unknown album",
        artist = str("displayArtist") ?: str("artist") ?: "Unknown artist",
        year = int("year")?.takeIf { it > 0 },
        coverId = str("coverArt"),
        songCount = int("songCount") ?: 0,
    )

    private fun JsonObject.toSong(album: Album) = Song(
        id = str("id")!!,
        title = str("title") ?: "Unknown song",
        artist = str("displayArtist") ?: str("artist") ?: album.artist,
        albumId = album.id,
        album = album.name,
        albumArtist = album.artist,
        disc = int("discNumber") ?: 1,
        track = int("track") ?: 0,
        durationMs = (long("duration") ?: 0) * 1000,
        coverId = album.coverId ?: str("coverArt"),
        format = str("suffix"),
        sizeBytes = long("size") ?: 0,
    )

    companion object {
        private fun url(base: HttpUrl, session: Session, method: String, vararg query: Pair<String, String>): HttpUrl {
            val url = base.newBuilder().addPathSegment("rest").addPathSegment("$method.view")
                .addQueryParameter("u", session.userName)
                .addQueryParameter("t", session.token)
                .addQueryParameter("s", session.salt)
                .addQueryParameter("v", "1.16.1")
                .addQueryParameter("c", "crate")
                .addQueryParameter("f", "json")
            query.forEach { (key, value) -> url.addQueryParameter(key, value) }
            return url.build()
        }

        /** Null when the answer is not Subsonic at all. */
        private suspend fun call(http: OkHttpClient, url: HttpUrl): JsonObject? =
            http.ask(Request.Builder().url(url).build()) { response, body ->
                val html = response.header("Content-Type").orEmpty().startsWith("text/html")
                val answer = runCatching { json.parseToJsonElement(body).jsonObject.obj("subsonic-response") }.getOrNull()
                when {
                    answer == null && html && response.isSuccessful -> throw ServerError.LoginPageInFront()
                    answer == null && response.code >= 500 -> throw ServerError.Failed("The server answered HTTP ${response.code}")
                    answer == null -> null
                    answer.str("status") == "ok" -> answer
                    else -> {
                        val error = answer.obj("error")
                        when (error?.int("code")) {
                            40, 44 -> throw ServerError.WrongLogin()
                            else -> throw ServerError.Failed(error?.str("message") ?: "The server refused the request")
                        }
                    }
                }
            }

        /** Null when [base] does not speak Subsonic. */
        internal suspend fun signIn(
            base: HttpUrl, user: String, password: String, deviceId: String, http: OkHttpClient,
        ): Session? {
            val salt = ByteArray(12).also { SecureRandom().nextBytes(it) }.hex()
            val token = MessageDigest.getInstance("MD5").digest((password + salt).toByteArray()).hex()
            val session = Session(
                kind = ServerKind.SUBSONIC, baseUrl = base.toString(), serverName = "Subsonic",
                userName = user, token = token, salt = salt, deviceId = deviceId,
            )
            val answer = call(http, url(base, session, "ping")) ?: return null
            return session.copy(serverName = answer.str("type")?.replaceFirstChar { it.uppercase() } ?: "Subsonic")
        }

        private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
    }
}
