package crate.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import okhttp3.Request

/** A build of this app that can be downloaded. */
data class AppRelease(val build: Int, val apkUrl: String) {
    companion object {
        const val PAGE = "https://github.com/NikolasDmn/crate/releases/tag/android-test"
        private const val NEWEST = "https://api.github.com/repos/NikolasDmn/crate/releases/tags/android-test"

        /** Asks GitHub. Nothing about the person or their server is sent. */
        suspend fun newest(http: OkHttpClient): AppRelease =
            http.ask(Request.Builder().url(NEWEST).build()) { response, body ->
                if (!response.isSuccessful) throw ServerError.Failed("GitHub answered ${response.code}")
                read(parse(response, body) as? JsonObject) ?: throw ServerError.Failed("There’s no build to download right now")
            }

        /** The release is named "Android test build 36". */
        internal fun read(release: JsonObject?): AppRelease? {
            val build = release?.str("name")?.substringAfterLast(' ')?.toIntOrNull() ?: return null
            val apk = (release["assets"] as? JsonArray).orEmpty().firstNotNullOfOrNull { asset ->
                (asset as? JsonObject)?.str("browser_download_url")?.takeIf { it.startsWith("https://github.com/") && it.endsWith(".apk") }
            } ?: return null
            return AppRelease(build, apk)
        }
    }
}
