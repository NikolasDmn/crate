package crate.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.security.MessageDigest

/** A song that was played, and when it started. */
@Serializable
data class Heard(val title: String, val artist: String, val album: String, val durationMs: Long, val startedAt: Long)

/** A service that keeps a diary of what someone listens to. All of them are optional. */
interface PlayDiary {
    val userName: String

    /** The most plays it takes at once. */
    val batch: Int

    /** False when the service understood the request and will never take these plays. Anything worth a second try throws. */
    suspend fun send(plays: List<Heard>): Boolean
}

@Serializable
data class ListenBrainzLink(val baseUrl: String, val token: String, val userName: String) {
    override fun toString() = "ListenBrainzLink($baseUrl)"
}

/** ListenBrainz, or a server that speaks its language, such as Maloja. */
class ListenBrainz(val link: ListenBrainzLink, private val http: OkHttpClient) : PlayDiary {
    override val userName get() = link.userName
    override val batch = 100

    override suspend fun send(plays: List<Heard>): Boolean {
        val body = buildJsonObject {
            put("listen_type", if (plays.size == 1) "single" else "import")
            putJsonArray("payload") {
                plays.forEach { play ->
                    addJsonObject {
                        put("listened_at", play.startedAt / 1000)
                        putJsonObject("track_metadata") {
                            put("artist_name", play.artist)
                            put("track_name", play.title)
                            if (play.album.isNotEmpty()) put("release_name", play.album)
                            putJsonObject("additional_info") {
                                put("media_player", "crate")
                                put("submission_client", "crate")
                                if (play.durationMs > 0) put("duration_ms", play.durationMs)
                            }
                        }
                    }
                }
            }
        }
        val request = Request.Builder().url(address(link.baseUrl.toHttpUrl(), "submit-listens"))
            .header("Authorization", "Token ${link.token}")
            .post(body.toString().toRequestBody("application/json".toMediaType())).build()
        return http.ask(request) { response, _ ->
            when (response.code) {
                in 200..299 -> true
                401, 403 -> throw ServerError.WrongLogin()
                400, 413, 422 -> false
                else -> throw ServerError.Failed("ListenBrainz answered ${response.code}")
            }
        }
    }

    companion object {
        const val HOME = "https://api.listenbrainz.org"

        private fun address(base: HttpUrl, path: String) = base.newBuilder().addPathSegments("1/$path").build()

        /** Checks the token and learns whose it is. */
        suspend fun connect(typedAddress: String, token: String, http: OkHttpClient): ListenBrainzLink {
            val candidates = ServerAddress.candidates(typedAddress.ifBlank { HOME })
            if (candidates.isEmpty()) throw ServerError.BadAddress()
            var failure: ServerError? = null
            for (base in candidates) {
                val request = Request.Builder().url(address(base, "validate-token")).header("Authorization", "Token ${token.trim()}").build()
                try {
                    return http.ask(request) { response, body ->
                        if (response.code == 401 || response.code == 403) throw ServerError.WrongLogin()
                        val answer = if (response.isSuccessful) parse(response, body) as? JsonObject else null
                        when (answer?.bool("valid")) {
                            true -> ListenBrainzLink(base.toString(), token.trim(), answer.str("user_name").orEmpty())
                            false -> throw ServerError.WrongLogin()
                            null -> throw ServerError.Failed("There’s no ListenBrainz at that address.")
                        }
                    }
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

/**
 * An account at Last.fm, with the person's own API key: this app is open source, so it
 * can't carry a secret one. [session] is empty until they allowed it on Last.fm's page.
 */
@Serializable
data class LastFmLink(
    val apiKey: String, val secret: String, val token: String = "", val session: String = "", val userName: String = "",
    val baseUrl: String = LastFm.HOME,
) {
    /** Last.fm's own page, where the person allows this. The password is typed there and never here. */
    val allowPage get() = "https://www.last.fm/api/auth/".toHttpUrl().newBuilder()
        .addQueryParameter("api_key", apiKey).addQueryParameter("token", token).build().toString()

    override fun toString() = "LastFmLink($userName)"
}

class LastFm(val link: LastFmLink, private val http: OkHttpClient) : PlayDiary {
    override val userName get() = link.userName
    override val batch = 50

    override suspend fun send(plays: List<Heard>): Boolean {
        val fields = buildMap {
            plays.forEachIndexed { n, play ->
                put("artist[$n]", play.artist)
                put("track[$n]", play.title)
                put("timestamp[$n]", "${play.startedAt / 1000}")
                if (play.album.isNotEmpty()) put("album[$n]", play.album)
                if (play.durationMs > 0) put("duration[$n]", "${play.durationMs / 1000}")
            }
            put("sk", link.session)
        }
        return try {
            call(link, http, "track.scrobble", fields)
            true // Single plays it doesn't want, such as very old ones, are counted as ignored in its answer.
        } catch (e: Refused) {
            false
        }
    }

    private class Refused : Exception()

    companion object {
        const val HOME = "https://ws.audioscrobbler.com"

        /** The first half of signing in. What comes back has the page to open. */
        suspend fun begin(apiKey: String, secret: String, http: OkHttpClient, baseUrl: String = HOME): LastFmLink {
            val link = LastFmLink(apiKey.trim(), secret.trim(), baseUrl = baseUrl)
            val token = ask(link, http, "auth.getToken").str("token") ?: throw ServerError.Failed("Last.fm gave no answer that makes sense")
            return link.copy(token = token)
        }

        /** The second half, once the person allowed it. Null when they have not yet. */
        suspend fun finish(link: LastFmLink, http: OkHttpClient): LastFmLink? {
            val session = try {
                call(link, http, "auth.getSession", mapOf("token" to link.token)).obj("session")
            } catch (e: Refused) {
                return null
            }
            return link.copy(token = "", session = session?.str("key") ?: return null, userName = session.str("name").orEmpty())
        }

        private suspend fun ask(link: LastFmLink, http: OkHttpClient, method: String): JsonObject = try {
            call(link, http, method, emptyMap())
        } catch (e: Refused) {
            throw ServerError.WrongLogin()
        }

        private suspend fun call(link: LastFmLink, http: OkHttpClient, method: String, fields: Map<String, String>): JsonObject {
            val all = fields + mapOf("method" to method, "api_key" to link.apiKey)
            val form = FormBody.Builder().apply {
                all.forEach { (name, value) -> add(name, value) }
                add("api_sig", signature(all, link.secret))
                add("format", "json")
            }.build()
            val request = Request.Builder().url("${link.baseUrl}/2.0/").post(form).build()
            val (answer, code) = http.ask(request) { response, body -> (parse(response, body) as? JsonObject) to response.code }
            return when (val error = answer?.int("error")) {
                null -> answer?.takeIf { code in 200..299 } ?: throw ServerError.Failed("Last.fm answered $code")
                4, 9, 10, 13, 26 -> throw ServerError.WrongLogin() // Key, secret or permission no longer good.
                6, 7, 14, 15 -> throw Refused()
                else -> throw ServerError.Failed("Last.fm is having trouble ($error)")
            }
        }

        /** Every field in the order of its name, then the secret. */
        internal fun signature(fields: Map<String, String>, secret: String): String =
            MessageDigest.getInstance("MD5")
                .digest((fields.toSortedMap().entries.joinToString("") { it.key + it.value } + secret).toByteArray())
                .joinToString("") { "%02x".format(it) }
    }
}
