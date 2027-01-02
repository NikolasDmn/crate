package crate.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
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

    // An empty search lists everything, by the OpenSubsonic rules. Older servers may
    // answer with nothing, and are asked album by album instead.
    override suspend fun allSongs(): List<Song> {
        val found = mutableListOf<Song>()
        while (true) {
            val page = call(
                "search3", "query" to "", "songCount" to "$PAGE", "songOffset" to "${found.size}",
                "albumCount" to "0", "artistCount" to "0",
            ).obj("searchResult3").list("song")
            page.mapTo(found) { it.toSong(null) }
            if (page.size < PAGE) break
        }
        if (found.isEmpty()) albums().forEach { found += songs(it) }
        return found.distinctBy { it.id }
    }

    override suspend fun playlists(known: List<Playlist>): List<Playlist> {
        val before = known.associateBy { it.id }
        return call("getPlaylists").obj("playlists").list("playlist").mapNotNull { entry ->
            val copy = before[entry.str("id")]
            val same = copy?.version != null && copy.version == entry.str("changed") && copy.songIds.size == entry.int("songCount")
            if (same) copy.copy(name = entry.str("name") ?: copy.name) else playlist(entry.needed("id"))
        }
    }

    override suspend fun playlist(id: String): Playlist? {
        val found = try {
            call("getPlaylist", "id" to id).obj("playlist") ?: return null
        } catch (e: ServerError.Gone) {
            return null
        }
        val mine = found.str("owner").let { it == null || it.equals(session.userName, ignoreCase = true) }
        return Playlist(
            id, found.str("name") ?: "Playlist", found.list("entry").map { it.needed("id") },
            editable = mine && found.bool("readonly") != true, version = found.str("changed"),
        )
    }

    override suspend fun createPlaylist(name: String, songIds: List<String>): String {
        val answer = call("createPlaylist", "name" to name, *songIds.map { "songId" to it }.toTypedArray())
        // Servers older than API 1.14 answer without the new playlist.
        return answer.obj("playlist")?.str("id")
            ?: call("getPlaylists").obj("playlists").list("playlist").lastOrNull { it.str("name") == name }?.str("id")
            ?: throw ServerError.Failed("The server did not say which playlist it made")
    }

    override suspend fun renamePlaylist(id: String, name: String) {
        call("updatePlaylist", "playlistId" to id, "name" to name)
    }

    override suspend fun deletePlaylist(id: String) {
        call("deletePlaylist", "id" to id)
    }

    override suspend fun writePlaylist(id: String, songIds: List<String>, before: List<String>) {
        if (songIds.isNotEmpty()) {
            call("createPlaylist", "playlistId" to id, *songIds.map { "songId" to it }.toTypedArray())
        } else {
            // Without songs, some servers take the call above as "change nothing".
            val count = playlist(id)?.songIds?.size ?: throw ServerError.Gone()
            if (count > 0) {
                call("updatePlaylist", "playlistId" to id, *Array(count) { "songIndexToRemove" to "$it" })
            }
        }
    }

    override suspend fun favouriteSongs(): Set<String> =
        call("getStarred2").obj("starred2").list("song").mapTo(mutableSetOf()) { it.needed("id") }

    override suspend fun setFavourite(songId: String, favourite: Boolean) {
        call(if (favourite) "star" else "unstar", "id" to songId)
    }

    override suspend fun setAlbumFavourite(albumId: String, favourite: Boolean) {
        call(if (favourite) "star" else "unstar", "albumId" to albumId)
    }

    override suspend fun favouriteArtists(): Set<String> =
        call("getStarred2").obj("starred2").list("artist").mapNotNullTo(mutableSetOf()) { it.str("name") }

    override suspend fun setArtistFavourite(name: String, albumId: String, favourite: Boolean) {
        val artist = call("getAlbum", "id" to albumId).obj("album")?.str("artistId") ?: return
        call(if (favourite) "star" else "unstar", "artistId" to artist)
    }

    override suspend fun reportPlay(songId: String, atMs: Long) {
        call("scrobble", "id" to songId, "time" to "$atMs", "submission" to "true")
    }

    // Navidrome needs Last.fm or another source set up for this, and answers with nothing or an error without one.
    override suspend fun similar(songId: String, count: Int): List<String> = try {
        call("getSimilarSongs", "id" to songId, "count" to "$count").obj("similarSongs").list("song").mapNotNull { it.str("id") }
    } catch (e: ServerError.Gone) {
        emptyList()
    } catch (e: ServerError.Failed) {
        emptyList()
    }

    override suspend fun lyrics(songId: String): List<LyricLine> {
        val found = try {
            call("getLyricsBySongId", "id" to songId).obj("lyricsList").list("structuredLyrics")
        } catch (e: ServerError.Gone) {
            return emptyList()
        } catch (e: ServerError.Failed) {
            return emptyList() // Not every Subsonic server knows this call.
        }
        val best = found.firstOrNull { it.bool("synced") == true } ?: found.firstOrNull()
        return best.list("line").map { LyricLine(it.str("value").orEmpty(), it.long("start")) }
    }

    override fun streamUrl(songId: String) = url(base, session, "stream", "id" to songId, "format" to "raw")

    override fun smallUrl(songId: String) = url(base, session, "stream", "id" to songId, "format" to "mp3", "maxBitRate" to "192")

    override fun castUrl(songId: String, convert: Boolean) =
        if (!convert) streamUrl(songId) else url(base, session, "stream", "id" to songId, "format" to "mp3", "maxBitRate" to "320")

    override fun coverUrl(coverId: String, size: Int) = url(base, session, "getCoverArt", "id" to coverId, "size" to "$size")

    private suspend fun call(method: String, vararg query: Pair<String, String>) =
        call(http, url(base, session, method, *query)) ?: throw ServerError.NotAMusicServer()

    private fun JsonObject?.list(key: String) = (this?.get(key) as? JsonArray).objects()

    private fun JsonObject.toAlbum() = Album(
        id = needed("id"),
        name = str("name") ?: str("title") ?: "Unknown album",
        artist = str("displayArtist") ?: str("artist") ?: "Unknown artist",
        year = int("year")?.takeIf { it > 0 },
        coverId = str("coverArt"),
        songCount = int("songCount") ?: 0,
        genre = str("genre"),
        added = time("created"),
        favourite = str("starred") != null,
    )

    private fun JsonObject.toSong(album: Album?) = Song(
        id = needed("id"),
        title = str("title") ?: "Unknown song",
        artist = str("displayArtist") ?: str("artist") ?: album?.artist ?: "Unknown artist",
        albumId = album?.id ?: str("albumId").orEmpty(),
        album = album?.name ?: str("album") ?: "Unknown album",
        albumArtist = album?.artist ?: str("displayAlbumArtist") ?: str("artist") ?: "Unknown artist",
        disc = int("discNumber") ?: 1,
        track = int("track") ?: 0,
        durationMs = (long("duration") ?: 0) * 1000,
        coverId = album?.coverId ?: str("coverArt"),
        format = str("suffix"),
        sizeBytes = long("size") ?: 0,
        genre = str("genre"),
        trackGain = obj("replayGain")?.float("trackGain"),
        albumGain = obj("replayGain")?.float("albumGain"),
        favourite = str("starred") != null,
        added = time("created"),
        plays = int("playCount") ?: 0,
        playedAt = time("played"),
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

        // A long playlist does not fit in an address, so it travels in the body.
        private fun request(url: HttpUrl): Request {
            val query = url.encodedQuery.orEmpty()
            if (query.length < 3000) return Request.Builder().url(url).build()
            return Request.Builder().url(url.newBuilder().query(null).build())
                .post(query.toRequestBody("application/x-www-form-urlencoded".toMediaType())).build()
        }

        /** Null when the answer is not Subsonic at all. */
        private suspend fun call(http: OkHttpClient, url: HttpUrl): JsonObject? =
            http.ask(request(url)) { response, body ->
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
                            70 -> throw ServerError.Gone()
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
