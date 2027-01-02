package crate.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.time.Instant

class JellyfinServer(
    override val session: Session,
    private val http: OkHttpClient,
    clientVersion: String,
) : MusicServer {
    private val base = session.baseUrl.toHttpUrl()

    override val authHeader = header(session.deviceId, clientVersion, session.token)

    override suspend fun albums(): List<Album> =
        pages("includeItemTypes" to "MusicAlbum", "sortBy" to "SortName", "fields" to "ChildCount,DateCreated,Genres")
            .map { it.toAlbum() }.distinctBy { it.id }

    override suspend fun allSongs(): List<Song> =
        pages("includeItemTypes" to "Audio", "sortBy" to "SortName", "fields" to SONG_FIELDS)
            .map { it.toSong(null) }.distinctBy { it.id }

    // Jellyfin has no usable mark of a changed playlist, so each one is read again.
    override suspend fun playlists(known: List<Playlist>): List<Playlist> =
        items("includeItemTypes" to "Playlist", "sortBy" to "SortName", "fields" to "CanDelete")
            .filter { it.str("MediaType").let { type -> type == null || type == "Audio" || type == "Unknown" } }
            .mapNotNull { playlist(it.needed("Id"), it.str("Name") ?: "Playlist", it.bool("CanDelete") ?: true) }

    override suspend fun playlist(id: String): Playlist? {
        val item = try {
            send("GET", url("Items/$id", "userId" to session.userId)).body()
        } catch (e: ServerError.Gone) {
            return null
        }
        return playlist(id, item.str("Name") ?: "Playlist", item.bool("CanDelete") ?: true)
    }

    private suspend fun playlist(id: String, name: String, editable: Boolean): Playlist? = try {
        val answer = send("GET", url("Playlists/$id/Items", "userId" to session.userId)).body()
        val songs = listed(answer).filter { it.str("Type") == "Audio" }
        Playlist(id, name, songs.map { it.needed("Id") }, editable)
    } catch (e: ServerError.Gone) {
        null
    }

    override suspend fun createPlaylist(name: String, songIds: List<String>): String {
        val body = mapOf(
            "Name" to JsonPrimitive(name), "Ids" to JsonArray(songIds.map { JsonPrimitive(it) }),
            "UserId" to JsonPrimitive(session.userId), "MediaType" to JsonPrimitive("Audio"), "IsPublic" to JsonPrimitive(false),
        )
        return send("POST", url("Playlists"), JsonObject(body)).body().needed("Id")
    }

    override suspend fun renamePlaylist(id: String, name: String) {
        send("POST", url("Playlists/$id"), JsonObject(mapOf("Name" to JsonPrimitive(name))))
    }

    override suspend fun deletePlaylist(id: String) {
        // The same address deletes songs and albums, files included, so only what is a playlist gets there.
        val item = send("GET", url("Items/$id", "userId" to session.userId)).body()
        if (item.str("Type") != "Playlist") throw ServerError.Gone()
        send("DELETE", url("Items/$id"))
    }

    /**
     * Jellyfin replaces a list by emptying it and filling it again, and can be stopped in between. So it
     * gets single additions, moves and removals wherever those will do.
     */
    override suspend fun writePlaylist(id: String, songIds: List<String>, before: List<String>) {
        val steps = playlistSteps(before, songIds)
        if (steps != null) {
            steps.forEach { step(id, it) }
            if (playlist(id)?.songIds == songIds) return
        }
        send("POST", url("Playlists/$id"), JsonObject(mapOf("Ids" to JsonArray(songIds.map { JsonPrimitive(it) }))))
    }

    private suspend fun step(id: String, step: PlaylistStep) {
        when (step) {
            is PlaylistStep.Add -> step.songIds.chunked(IDS_PER_CALL).forEach {
                send("POST", url("Playlists/$id/Items", "ids" to it.joinToString(","), "userId" to session.userId))
            }
            // Jellyfin names the rows of a playlist by their song.
            is PlaylistStep.Move -> send("POST", url("Playlists/$id/Items/${step.songId}/Move/${step.to}"))
            is PlaylistStep.Remove -> step.songIds.chunked(IDS_PER_CALL).forEach {
                send("DELETE", url("Playlists/$id/Items", "entryIds" to it.joinToString(",")))
            }
        }
    }

    override suspend fun favouriteSongs(): Set<String> =
        pages("includeItemTypes" to "Audio", "filters" to "IsFavorite").mapTo(mutableSetOf()) { it.needed("Id") }

    override suspend fun setFavourite(songId: String, favourite: Boolean) {
        send(if (favourite) "POST" else "DELETE", url("UserFavoriteItems/$songId", "userId" to session.userId))
    }

    // Jellyfin hearts an album the same way as a song.
    override suspend fun setAlbumFavourite(albumId: String, favourite: Boolean) = setFavourite(albumId, favourite)

    override suspend fun favouriteArtists(): Set<String> {
        val answer = send("GET", url("Artists/AlbumArtists", "userId" to session.userId, "filters" to "IsFavorite", "recursive" to "true"))
        return listed(answer.body()).mapNotNullTo(mutableSetOf()) { it.str("Name") }
    }

    override suspend fun setArtistFavourite(name: String, albumId: String, favourite: Boolean) {
        val album = send("GET", url("Items/$albumId", "userId" to session.userId)) as? JsonObject
        val artists = (album?.get("AlbumArtists") as? JsonArray).objects()
        val artist = artists.firstOrNull { it.str("Name").equals(name, ignoreCase = true) } ?: artists.firstOrNull() ?: return
        setFavourite(artist.str("Id") ?: return, favourite)
    }

    override suspend fun reportPlay(songId: String, atMs: Long) {
        send("POST", url("UserPlayedItems/$songId", "userId" to session.userId, "datePlayed" to Instant.ofEpochMilli(atMs).toString()))
    }

    override suspend fun similar(songId: String, count: Int): List<String> = try {
        val answer = send("GET", url("Items/$songId/InstantMix", "userId" to session.userId, "limit" to "$count"))
        (answer as? JsonObject)?.get("Items").let { it as? JsonArray }.objects().mapNotNull { it.str("Id") }
    } catch (e: ServerError.Gone) {
        emptyList()
    }

    override suspend fun lyrics(songId: String): List<LyricLine> = try {
        val lines = send("GET", url("Audio/$songId/Lyrics")).body()["Lyrics"] as? JsonArray
        lines.objects().map { LyricLine(it.str("Text").orEmpty(), it.long("Start")?.div(10_000)) }
    } catch (e: ServerError.Gone) {
        emptyList()
    }

    override suspend fun songs(album: Album): List<Song> = items(
        "parentId" to album.id,
        "includeItemTypes" to "Audio",
        "sortBy" to "ParentIndexNumber,IndexNumber,SortName",
        "fields" to SONG_FIELDS,
    ).map { it.toSong(album) }.sortedWith(compareBy({ it.disc }, { it.track }))

    override fun streamUrl(songId: String): HttpUrl =
        base.newBuilder().addPathSegments("Audio").addPathSegment(songId).addPathSegment("stream")
            .addQueryParameter("static", "true").build()

    override fun smallUrl(songId: String): HttpUrl =
        base.newBuilder().addPathSegments("Audio").addPathSegment(songId).addPathSegment("stream.mp3")
            .addQueryParameter("audioCodec", "mp3").addQueryParameter("audioBitRate", "192000")
            // Jellyfin hands out one conversion of a song for another, whatever was asked for, unless they are named apart.
            .addQueryParameter("playSessionId", "crate-small-$songId").build()

    override fun castUrl(songId: String, convert: Boolean): HttpUrl {
        val url = if (!convert) streamUrl(songId).newBuilder() else
            base.newBuilder().addPathSegments("Audio").addPathSegment(songId).addPathSegment("stream.mp3")
                .addQueryParameter("audioCodec", "mp3").addQueryParameter("audioBitRate", "320000")
                .addQueryParameter("playSessionId", "crate-cast-$songId")
        return url.addQueryParameter("ApiKey", session.token).build()
    }

    override fun coverUrl(coverId: String, size: Int): HttpUrl =
        base.newBuilder().addPathSegments("Items").addPathSegment(coverId).addPathSegments("Images/Primary")
            .addQueryParameter("maxWidth", "$size").addQueryParameter("quality", "90").build()

    private fun url(path: String, vararg query: Pair<String, String>): HttpUrl {
        val url = base.newBuilder().addPathSegments(path)
        query.forEach { (key, value) -> url.addQueryParameter(key, value) }
        return url.build()
    }

    /** The answer, or null when it is empty. */
    private suspend fun send(method: String, url: HttpUrl, body: JsonObject? = null): JsonElement? {
        val content = (body?.toString() ?: "").toRequestBody("application/json".toMediaType()).takeIf { method == "POST" }
        val request = Request.Builder().url(url).header("Authorization", authHeader).method(method, content).build()
        return try {
            http.ask(request) { response, text ->
                when {
                    response.code == 401 -> throw ServerError.WrongLogin()
                    response.code == 404 -> throw ServerError.Gone()
                    !response.isSuccessful -> throw ServerError.Failed("Jellyfin answered HTTP ${response.code}")
                    text.isEmpty() -> null
                    else -> parse(response, text)
                }
            }
        } catch (e: ServerError.Gone) {
            // Any web server answers 404. Only Jellyfin's own says that a song or playlist is gone.
            if (find(session.baseUrl.toHttpUrl(), http) == null) throw ServerError.NotAMusicServer()
            throw e
        }
    }

    private suspend fun items(vararg query: Pair<String, String>): List<JsonObject> {
        val answer = send("GET", url("Items", "userId" to session.userId, "recursive" to "true", *query)).body()
        return listed(answer)
    }

    private fun listed(answer: JsonObject) = (answer["Items"] as? JsonArray ?: throw ServerError.NotAMusicServer()).objects()

    private suspend fun pages(vararg query: Pair<String, String>): List<JsonObject> {
        val found = mutableListOf<JsonObject>()
        while (true) {
            val page = items(*query, "startIndex" to "${found.size}", "limit" to "$PAGE")
            found += page
            if (page.size < PAGE) return found
        }
    }

    private fun JsonObject.toAlbum() = Album(
        id = needed("Id"),
        name = str("Name") ?: "Unknown album",
        artist = str("AlbumArtist") ?: "Unknown artist",
        year = int("ProductionYear"),
        coverId = str("Id").takeIf { obj("ImageTags")?.str("Primary") != null },
        songCount = int("ChildCount") ?: 0,
        genre = genre(),
        added = time("DateCreated"),
        favourite = obj("UserData")?.bool("IsFavorite") ?: false,
    )

    private fun JsonObject.genre() = ((this["Genres"] as? JsonArray)?.firstOrNull() as? JsonPrimitive)?.content

    private fun JsonObject.toSong(album: Album?): Song {
        val albumArtist = album?.artist ?: str("AlbumArtist")
        val source = (this["MediaSources"] as? JsonArray)?.firstOrNull() as? JsonObject
        val artists = (this["Artists"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content }
        return Song(
            id = needed("Id"),
            title = str("Name") ?: "Unknown song",
            artist = artists.joinToString(", ").ifEmpty { albumArtist ?: "Unknown artist" },
            albumId = album?.id ?: str("AlbumId").orEmpty(),
            album = album?.name ?: str("Album") ?: "Unknown album",
            albumArtist = albumArtist ?: artists.firstOrNull() ?: "Unknown artist",
            disc = int("ParentIndexNumber") ?: 1,
            track = int("IndexNumber") ?: 0,
            durationMs = (long("RunTimeTicks") ?: 0) / 10_000,
            // The song's own picture first. Jellyfin makes one album of a folder of loose songs,
            // and that album has one song's picture.
            coverId = str("Id").takeIf { obj("ImageTags")?.str("Primary") != null }
                ?: album?.coverId ?: str("AlbumId").takeIf { str("AlbumPrimaryImageTag") != null },
            format = source?.str("Container"),
            sizeBytes = source?.long("Size") ?: 0,
            genre = genre(),
            trackGain = float("NormalizationGain"),
            albumGain = float("AlbumNormalizationGain"),
            favourite = obj("UserData")?.bool("IsFavorite") ?: false,
            added = time("DateCreated"),
            plays = obj("UserData")?.int("PlayCount") ?: 0,
            playedAt = obj("UserData")?.time("LastPlayedDate") ?: 0,
        )
    }

    companion object {
        /** What Jellyfin calls itself in a container when nobody gave it a name. */
        private val CONTAINER_ID = Regex("[0-9a-f]{12}")
        private const val IDS_PER_CALL = 100 // they travel in the address
        private const val SONG_FIELDS = "MediaSources,DateCreated,Genres"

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
                    info.str("ServerName")?.takeUnless(CONTAINER_ID::matches) ?: "Jellyfin"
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
                val answer = parse(response, body).body()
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
