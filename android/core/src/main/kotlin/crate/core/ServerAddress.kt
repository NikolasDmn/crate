package crate.core

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

object ServerAddress {
    /**
     * The addresses to try for what someone typed, best first.
     *
     * Without a scheme, https comes first. Plain http is only tried by itself on a
     * home network, so a password is never sent unencrypted over the internet
     * unless the person typed http:// themselves.
     */
    fun candidates(typed: String): List<HttpUrl> {
        val text = typed.trim().trimEnd('/')
        if (text.isEmpty() || text.any { it.isWhitespace() }) return emptyList()
        if ("://" in text) return listOfNotNull(clean("$text/"))
        val https = clean("https://$text/") ?: return emptyList()
        val http = clean("http://$text/")
        return if (http != null && isHomeNetwork(https.host)) listOf(https, http) else listOf(https)
    }

    // A pasted link often ends in the web page's own path or query.
    private fun clean(url: String): HttpUrl? {
        val parsed = url.toHttpUrlOrNull() ?: return null
        val path = parsed.encodedPath.trimEnd('/')
            .removeSuffix("/index.html").removeSuffix("/web").removeSuffix("/app")
        return parsed.newBuilder().username("").password("").encodedPath("$path/").query(null).fragment(null).build()
    }

    fun isHomeNetwork(host: String): Boolean {
        if (host == "localhost" || host == "::1") return true
        if (':' in host) return host.startsWith("fe80:") || host.startsWith("fc") || host.startsWith("fd")
        val parts = host.split('.').map { it.toIntOrNull() }
        if (parts.size == 4 && parts.all { it != null && it in 0..255 }) {
            val (a, b) = parts.map { it!! }
            return a == 10 || a == 127 || (a == 192 && b == 168) || (a == 172 && b in 16..31) ||
                (a == 169 && b == 254) || (a == 100 && b in 64..127)
        }
        return '.' !in host || listOf(".local", ".lan", ".home.arpa", ".internal").any { host.endsWith(it) }
    }
}
