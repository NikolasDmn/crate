package crate.core

import java.io.IOException
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** This phone's own key to a crate server. */
@Serializable
data class CrateLink(val baseUrl: String, val key: String) {
    override fun toString() = "CrateLink($baseUrl)"
}

/** What the crate server has switched on. */
@Serializable
data class Extras(val youtube: Boolean = false, val upgrades: Boolean = false, val cast: Boolean = false, val guests: Boolean = false, val queue: Boolean = false) {
    /** A speaker can be given a link to a YouTube song. Older servers can't. */
    val speakersPlayVideos get() = youtube && cast
}

/** A song played a lot that the library has only from YouTube. */
data class Upgrade(
    val id: String, val title: String, val artist: String, val plays: Int, val quality: String?, val state: State, val note: String?,
) {
    enum class State {
        /** Nobody asked for it yet. */
        OPEN,
        LOOKING,

        /** The match is not certain, so a person has to say whether it is the right song. */
        UNSURE,
        STUCK, DONE,
    }
}

/** [canAsk] is false when the crate server has nowhere to get a FLAC from. */
data class Upgrades(val canAsk: Boolean = false, val asked: List<Upgrade> = emptyList(), val open: List<Upgrade> = emptyList())

enum class UpgradeStep(internal val path: String) { GET("get"), NOT_NOW("snooze"), BRING_BACK("restore"), TO_LIST("retry") }

/** Songs from YouTube are ordinary [Song]s with an id of their own kind. No music server knows them. */
private const val VIDEO = "yt:"
private const val CAST_SECONDS = 6 * 3600L
val Song.isVideo get() = isVideo(id)
fun isVideo(songId: String) = songId.startsWith(VIDEO)

/** How far a song is on its way into the library. */
sealed interface Keeping {
    data object Working : Keeping

    /** The id of the song on the music server. */
    data class Ready(val songId: String) : Keeping
    data class Failed(val why: String) : Keeping
}

/**
 * What a guest asked on the page crate shows them: to [search] for something, or to add the [song].
 * From crate's own web page comes a song only, and a [video] from YouTube with all that is known of it.
 */
data class GuestAsk(val id: String, val guest: String, val search: String?, val song: String?, val video: Song? = null)

/** The optional crate server. The player works the same without one. */
class CrateServer(val link: CrateLink, private val http: OkHttpClient) {
    private val base = link.baseUrl.toHttpUrl()
    val authHeader = "Bearer ${link.key}"

    /** True for addresses that may be sent this phone's key. */
    fun owns(url: HttpUrl) = url.scheme == base.scheme && url.host == base.host && url.port == base.port &&
        url.encodedPath.startsWith(base.encodedPath + API)

    suspend fun extras(): Extras = get("about").let { Extras(youtube = it.bool("youtube") == true, upgrades = it.bool("upgrades") == true, cast = it.bool("cast") == true, guests = it.bool("guests") == true, queue = it.bool("queue") == true) }

    // --- Guests ---

    /**
     * Opens a guest page on crate and returns the secret in its address: [token], when that page existed before.
     * With [own] there is no page. Then songs come from crate's web page, from whoever is signed in there as this phone's person.
     */
    suspend fun openGuests(token: String = "", own: Boolean = false): String =
        post("guests") { put("token", token); put("own", own) }.str("token") ?: throw ServerError.Failed("Unexpected reply")

    fun guestPage(token: String): String = base.newBuilder().addPathSegments("guest/$token").build().toString()

    /** Waits a while for guests to ask something. Empty when none did. */
    suspend fun guestAsks(token: String): List<GuestAsk> {
        val patient = http.newBuilder().readTimeout(GUEST_WAIT_SECONDS, TimeUnit.SECONDS).build()
        val answer = send(request("guests/$token/next").build(), patient)
        return (answer["asks"] as? JsonArray).objects().mapNotNull { ask ->
            GuestAsk(
                id = ask.str("id") ?: return@mapNotNull null, guest = ask.str("guest").orEmpty(),
                search = ask.str("q").takeIf { ask.str("kind") == "search" },
                song = ask.str("song").takeIf { ask.str("kind") == "add" },
                video = ask.str("video")?.let { video(it, ask) },
            )
        }
    }

    /** What the guest is shown: the [songs] found, or what became of the one they [said] to add. */
    suspend fun answerGuest(token: String, id: String, songs: List<Song> = emptyList(), said: String = "") {
        post("guests/$token/answer") {
            put("id", id)
            put("said", said)
            put(
                "songs",
                JsonArray(
                    songs.map { song ->
                        buildJsonObject {
                            put("id", song.id)
                            put("title", song.title.take(300))
                            put("artist", song.artist.take(300))
                            put("youtube", song.isVideo)
                        }
                    },
                ),
            )
        }
    }

    suspend fun closeGuests(token: String) {
        http.ask(request("guests/$token").delete().build()) { _, _ -> }
    }

    suspend fun upgrades(): Upgrades = read(get("upgrades"))

    /** Every step answers with the whole list as it is now. */
    suspend fun upgrade(id: String, step: UpgradeStep): Upgrades = read(post("upgrades/$id/${step.path}"))

    /** Answers the question of an [Upgrade.State.UNSURE] one. */
    suspend fun confirm(id: String, right: Boolean): Upgrades = read(post("upgrades/$id/confirm") { put("accept", right) })

    private fun read(answer: JsonObject): Upgrades {
        fun songs(name: String) = (answer[name] as? JsonArray).objects().mapNotNull { song ->
            Upgrade(
                id = song.str("video_id") ?: return@mapNotNull null,
                title = song.str("title") ?: "Unknown title", artist = song.str("artist").orEmpty(),
                plays = song.int("plays") ?: 0, quality = song.str("quality"), note = song.str("note"),
                state = when (song.str("status")) {
                    "candidate", "snoozed", "ignored" -> Upgrade.State.OPEN
                    "confirm" -> Upgrade.State.UNSURE
                    "needs_manual" -> Upgrade.State.STUCK
                    "done" -> Upgrade.State.DONE
                    else -> Upgrade.State.LOOKING
                },
            )
        }
        return Upgrades(answer.bool("can_request") == true, songs("requests"), songs("songs"))
    }

    /** Songs on YouTube Music that the library does not have. */
    suspend fun searchVideos(typed: String): List<Song> =
        (get("youtube/search", "q" to typed)["songs"] as? JsonArray).objects().mapNotNull { found ->
            video(found.str("video_id") ?: return@mapNotNull null, found)
        }.distinctBy { it.id } // YouTube may name a song twice, and a list on screen takes each only once

    private fun video(id: String, about: JsonObject): Song {
        val artist = about.str("artist") ?: "Unknown artist"
        return Song(
            id = VIDEO + id,
            title = about.str("title") ?: "Unknown title",
            artist = artist, albumArtist = artist,
            albumId = "", album = about.str("album") ?: "YouTube",
            durationMs = about.long("duration_ms") ?: 0,
            coverId = about.str("art")?.takeIf { it.startsWith("https://") },
        )
    }

    /** Waits until crate has fetched the song, and returns where its audio is. */
    suspend fun audioOf(songId: String): HttpUrl {
        val video = songId.removePrefix(VIDEO)
        repeat(FETCH_TRIES) {
            val state = post("youtube/$video/fetch")
            when (state.str("status")) {
                "ready" -> return url("youtube/$video/audio")
                "error" -> throw ServerError.Failed(state.str("error") ?: "YouTube gave no audio for that song")
            }
            delay(FETCH_PAUSE_MS)
        }
        throw ServerError.Failed("YouTube is taking too long")
    }

    /**
     * The song for a speaker, which can't send this phone's key. The link is signed instead: it opens that
     * one song, for [CAST_SECONDS], and stops working when the phone is disconnected.
     */
    fun speakerUrl(songId: String, now: Long = System.currentTimeMillis() / 1000): HttpUrl {
        val video = songId.removePrefix(VIDEO)
        val secret = sha256(link.key)
        val until = now + CAST_SECONDS
        val sig = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(secret.toByteArray(), "HmacSHA256")) }
            .doFinal("cast|$video|$until".toByteArray()).hex()
        return url("youtube/$video/audio", "phone" to sha256(secret).take(16), "until" to "$until", "sig" to sig)
    }

    private fun sha256(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).hex()

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

    /** Starts putting a song in the library, or looks how far it is. */
    suspend fun keep(song: Song): Keeping {
        val state = post("youtube/${song.id.removePrefix(VIDEO)}/keep") { put("title", song.title); put("artist", song.artist) }
        return when (state.str("status")) {
            "ready" -> Keeping.Ready(state.str("item_id") ?: throw ServerError.Failed("Couldn’t add the song"))
            "error" -> Keeping.Failed(state.str("error") ?: "Failed")
            else -> Keeping.Working
        }
    }

    /** Makes the server forget this phone's key. */
    suspend fun leave() {
        http.ask(request("device").delete().build()) { _, _ -> }
    }

    private suspend fun get(path: String, vararg query: Pair<String, String>) = send(request(path, *query).build())

    private suspend fun post(path: String, body: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {}) =
        send(request(path).post(buildJsonObject(body).toString().toRequestBody(JSON)).build())

    private fun url(path: String, vararg query: Pair<String, String>) = address(base, path).newBuilder()
        .apply { query.forEach { (name, value) -> addQueryParameter(name, value) } }.build()

    private fun request(path: String, vararg query: Pair<String, String>) =
        Request.Builder().url(url(path, *query)).header("Authorization", authHeader)

    private suspend fun send(request: Request, with: OkHttpClient = http) = with.ask(request) { response, body ->
        // A proxy answers so as well while crate is away. Only crate's own word takes this phone's key or a song away.
        if (response.code in listOf(401, 404) && !isObject(body)) throw ServerError.Unreachable(IOException("HTTP ${response.code}"))
        when (response.code) {
            401 -> throw ServerError.WrongLogin()
            404 -> throw ServerError.Gone()
        }
        read(response, body)
    }

    companion object {
        private const val API = "app/api/"
        private const val GUEST_WAIT_SECONDS = 40L
        private const val FETCH_PAUSE_MS = 700L
        private const val FETCH_TRIES = 200
        private const val NOT_HERE = "No crate server there, or it needs an update"
        private val JSON = "application/json".toMediaType()

        private fun address(base: HttpUrl, path: String) = base.newBuilder().addPathSegments(API + path).build()

        private fun read(response: okhttp3.Response, body: String): JsonObject {
            val answer = parse(response, body) as? JsonObject ?: throw ServerError.Failed("Unexpected reply")
            if (!response.isSuccessful) {
                throw ServerError.Failed((answer["detail"] as? JsonPrimitive)?.content ?: "Server error ${response.code}")
            }
            return answer
        }

        /**
         * Gets this phone its own key with the sign-in it already has on the music server. No password is
         * involved: [session] never holds one. The address is asked what it is first, so a mistyped one is
         * sent nothing.
         */
        suspend fun connect(typedAddress: String, session: Session, phone: String, http: OkHttpClient): CrateLink =
            at(typedAddress) { base ->
                val hello = http.ask(Request.Builder().url(address(base, "hello")).build()) { response, text ->
                    // Both an older crate and something else entirely answer like this.
                    if (response.code == 404 || response.code == 405) throw ServerError.Failed(NOT_HERE)
                    read(response, text)
                }
                if (hello.bool("crate") != true) throw ServerError.Failed(NOT_HERE)
                val same = when (session.kind) {
                    ServerKind.JELLYFIN -> hello.str("server") == "jellyfin"
                    ServerKind.SUBSONIC -> hello.str("server") == "navidrome"
                }
                if (!same) throw ServerError.Failed("That server uses another music library. Use a code instead.")
                keyFrom(base, "sign-in", http) {
                    put("user", session.userName); put("token", session.token); put("salt", session.salt); put("name", phone)
                }
            }

        /** Swaps a one-time [code] for this phone's own key. */
        suspend fun connect(typedAddress: String, code: String, phone: String, http: OkHttpClient): CrateLink =
            at(typedAddress) { base -> keyFrom(base, "pair", http) { put("code", code.trim()); put("name", phone) } }

        private suspend fun keyFrom(
            base: HttpUrl, path: String, http: OkHttpClient, body: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit,
        ): CrateLink {
            val request = Request.Builder().url(address(base, path)).post(buildJsonObject(body).toString().toRequestBody(JSON)).build()
            val key = http.ask(request) { response, text ->
                if (response.code == 404 || response.code == 405) throw ServerError.Failed(NOT_HERE)
                read(response, text).str("key")
            } ?: throw ServerError.Failed("Couldn’t connect")
            return CrateLink(base.toString(), key)
        }

        /** Tries what [typedAddress] can mean, best first. */
        private suspend fun at(typedAddress: String, connect: suspend (HttpUrl) -> CrateLink): CrateLink {
            val candidates = ServerAddress.candidates(typedAddress)
            if (candidates.isEmpty()) throw ServerError.BadAddress()
            var failure: ServerError? = null
            for (base in candidates) {
                try {
                    return connect(base)
                } catch (e: ServerError.Unreachable) {
                    failure = failure ?: e
                } catch (e: ServerError.NotSecure) {
                    failure = failure ?: e
                }
            }
            throw failure!!
        }
    }
}
