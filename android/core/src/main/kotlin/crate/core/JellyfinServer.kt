package crate.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

class JellyfinServer(
    override val session: Session,
    private val http: OkHttpClient,
    clientVersion: String,
) : MusicServer {
    private val base = session.baseUrl.toHttpUrl()

    override val authHeader = header(session.deviceId, clientVersion, session.token)

    override suspend fun albums(): List<Album> {
        val found = mutableListOf<Album>()
        while (true) {
            val page = items(
                "includeItemTypes" to "MusicAlbum",
                "sortBy" to "SortName",
                "fields" to "ChildCount",
                "startIndex" to "${found.size}",
                "limit" to "$PAGE",
            )
            page.mapTo(found) { it.toAlbum() }
            if (page.size < PAGE) return found.distinctBy { it.id }
        }
    }

    override suspend fun songs(album: Album): List<Song> = items(
        "parentId" to album.id,
        "includeItemTypes" to "Audio",
        "sortBy" to "ParentIndexNumber,IndexNumber,SortName",
        "fields" to "MediaSources",
    ).map { it.toSong(album) }.sortedWith(compareBy({ it.disc }, { it.track }))

    override fun streamUrl(songId: String): HttpUrl =
        base.newBuilder().addPathSegments("Audio").addPathSegment(songId).addPathSegment("stream")
            .addQueryParameter("static", "true").build()

    override fun coverUrl(coverId: String, size: Int): HttpUrl =
        base.newBuilder().addPathSegments("Items").addPathSegment(coverId).addPathSegments("Images/Primary")
            .addQueryParameter("maxWidth", "$size").addQueryParameter("quality", "90").build()

    private suspend fun items(vararg query: Pair<String, String>): List<JsonObject> {
        val url = base.newBuilder().addPathSegment("Items")
            .addQueryParameter("userId", session.userId).addQueryParameter("recursive", "true")
        query.forEach { (key, value) -> url.addQueryParameter(key, value) }
        val request = Request.Builder().url(url.build()).header("Authorization", authHeader).build()
        return http.ask(request) { response, body ->
            if (response.code == 401) throw ServerError.WrongLogin()
            if (!response.isSuccessful) throw ServerError.Failed("Jellyfin answered HTTP ${response.code}")
            (parse(response, body).jsonObject["Items"] as? JsonArray).orEmpty().map { it.jsonObject }
        }
    }

    private fun JsonObject.toAlbum() = Album(
        id = str("Id")!!,
        name = str("Name") ?: "Unknown album",
        artist = str("AlbumArtist") ?: "Unknown artist",
        year = int("ProductionYear"),
        coverId = str("Id").takeIf { obj("ImageTags")?.str("Primary") != null },
        songCount = int("ChildCount") ?: 0,
    )

    private fun JsonObject.toSong(album: Album): Song {
        val source = (this["MediaSources"] as? JsonArray)?.firstOrNull() as? JsonObject
        val artists = (this["Artists"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content }
        return Song(
            id = str("Id")!!,
            title = str("Name") ?: "Unknown song",
            artist = artists.joinToString(", ").ifEmpty { album.artist },
            albumId = album.id,
            album = album.name,
            albumArtist = album.artist,
            disc = int("ParentIndexNumber") ?: 1,
            track = int("IndexNumber") ?: 0,
            durationMs = (long("RunTimeTicks") ?: 0) / 10_000,
            coverId = album.coverId ?: str("Id").takeIf { obj("ImageTags")?.str("Primary") != null },
            format = source?.str("Container"),
            sizeBytes = source?.long("Size") ?: 0,
        )
    }

    companion object {
        fun header(deviceId: String, clientVersion: String, token: String? = null) = buildString {
            append("MediaBrowser Client=\"crate\", Device=\"Android\", DeviceId=\"$deviceId\", Version=\"$clientVersion\"")
            if (token != null) append(", Token=\"$token\"")
        }

        /** The server's name if [base] is a Jellyfin server, null if it is something else. */
        internal suspend fun find(base: HttpUrl, http: OkHttpClient): String? {
            val request = Request.Builder().url(base.newBuilder().addPathSegments("System/Info/Public").build()).build()
            return http.ask(request) { response, body ->
                val info = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
                if (response.isSuccessful && info?.str("ProductName")?.contains("Jellyfin", true) == true) {
                    info.str("ServerName") ?: "Jellyfin"
                } else {
                    null
                }
            }
        }

        internal suspend fun signIn(
            base: HttpUrl, serverName: String, user: String, password: String,
            deviceId: String, clientVersion: String, http: OkHttpClient,
        ): Session {
            val login = JsonObject(mapOf("Username" to JsonPrimitive(user), "Pw" to JsonPrimitive(password)))
            val request = Request.Builder()
                .url(base.newBuilder().addPathSegments("Users/AuthenticateByName").build())
                .header("Authorization", header(deviceId, clientVersion))
                .post(login.toString().toRequestBody("application/json".toMediaType()))
                .build()
            return http.ask(request) { response, body ->
                if (response.code == 401) throw ServerError.WrongLogin()
                if (!response.isSuccessful) throw ServerError.Failed("Jellyfin answered HTTP ${response.code}")
                val answer = parse(response, body).jsonObject
                Session(
                    kind = ServerKind.JELLYFIN,
                    baseUrl = base.toString(),
                    serverName = serverName,
                    userName = answer.obj("User")?.str("Name") ?: user,
                    userId = answer.obj("User")?.str("Id") ?: throw ServerError.Failed("Jellyfin sent no user"),
                    token = answer.str("AccessToken") ?: throw ServerError.Failed("Jellyfin sent no token"),
                    deviceId = deviceId,
                )
            }
        }
    }
}
