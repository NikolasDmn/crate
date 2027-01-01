package crate.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * What guests may do, however they reach the phone: look for songs and add them to the queue, not too
 * many at a time. [known] finds a song of the library; others can be added once a search has shown them.
 */
class GuestDesk(
    private val find: (String) -> List<Song>,
    private val known: (String) -> Song?,
    private val add: (Song) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val shown = LinkedHashMap<String, Song>()
    private val recent = mutableMapOf<String, MutableList<Long>>() // when each guest added
    private val _added = MutableStateFlow(0)

    /** How many songs guests have added. */
    val added: StateFlow<Int> = _added.asStateFlow()

    fun search(typed: String): List<Song> {
        val found = find(typed.take(80))
        synchronized(this) {
            found.forEach { shown[it.id] = it }
            while (shown.size > MOST_KEPT) shown.remove(shown.keys.first())
        }
        return found
    }

    /** "added", or why not: "wait", "full" or "gone". */
    @Synchronized
    fun take(guest: String, songId: String): String {
        val wanted = known(songId) ?: shown[songId] ?: return "gone"
        if (_added.value >= MOST_IN_ALL) return "full"
        val theirs = recent.getOrPut(guest) { mutableListOf() }
        theirs.removeAll { now() - it > 60_000 }
        if (theirs.size >= MOST_A_MINUTE) return "wait"
        theirs += now()
        _added.update { it + 1 }
        add(wanted)
        return "added"
    }

    private companion object {
        const val MOST_A_MINUTE = 10
        const val MOST_IN_ALL = 200
        const val MOST_KEPT = 500
    }
}

/**
 * A small web page, served by the phone to its own Wi-Fi, where guests search the library and add
 * songs to the queue. It can do nothing else. Only someone given [address] gets an answer: the path
 * holds a secret made for this session. Everything ends with [close].
 */
class GuestServer(
    private val host: InetAddress,
    val desk: GuestDesk,
    private val now: () -> Long = System::currentTimeMillis,
) : Closeable {
    private val token = ByteArray(12).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
    private val socket = ServerSocket(0, 20, host)
    private val workers = ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS, ArrayBlockingQueue(16))
    private val began = now()
    val address = "http://${host.hostAddress}:${socket.localPort}/$token"

    init {
        thread(isDaemon = true, name = "guests") {
            while (!socket.isClosed) {
                val guest = try {
                    socket.accept()
                } catch (e: IOException) {
                    break
                }
                try {
                    workers.execute { guest.use { runCatching { answer(it) } } }
                } catch (e: RejectedExecutionException) {
                    runCatching { guest.close() }
                }
            }
        }
    }

    override fun close() {
        runCatching { socket.close() }
        workers.shutdownNow()
    }

    private fun answer(guest: Socket) {
        guest.soTimeout = 5_000
        val input = guest.getInputStream().buffered()
        // A guest that sends a byte now and then must not hold a worker for ever.
        val until = System.currentTimeMillis() + 10_000
        val head = input.head(until) ?: return
        val first = head.first().split(' ')
        if (first.size < 2) return
        val (method, target) = first
        val path = target.substringBefore('?')
        if (path != "/$token" || now() - began > LASTS) return guest.reply("404 Not Found", page("This link has ended."))
        when (method) {
            "GET" -> {
                val asked = form(target.substringAfter('?', ""))
                guest.reply("200 OK", results(asked["q"].orEmpty(), asked["said"]))
            }
            "POST" -> {
                val length = head.firstNotNullOfOrNull { line ->
                    line.substringAfter(':').trim().takeIf { line.startsWith("Content-Length:", ignoreCase = true) }?.toIntOrNull()
                } ?: 0
                if (length !in 0..MOST_SENT) return guest.reply("413 Payload Too Large", page("Too much was sent."))
                val body = ByteArray(length)
                var read = 0
                while (read < length && System.currentTimeMillis() < until) {
                    val more = input.read(body, read, length - read)
                    if (more < 0) return
                    read += more
                }
                val sent = form(String(body, Charsets.UTF_8))
                val said = desk.take(guest.inetAddress.hostAddress.orEmpty(), sent["id"].orEmpty())
                // Sent back to the results, so that reloading the page adds nothing.
                guest.reply("303 See Other", "", "Location: /$token?q=${encode(sent["q"].orEmpty())}&said=$said\r\n")
            }
            else -> guest.reply("405 Method Not Allowed", page("Not possible."))
        }
    }

    private fun results(typed: String, said: String?): String {
        val message = when (said) {
            "added" -> "Added to the queue."
            "wait" -> "That is a lot of songs. Try again in a minute."
            "full" -> "Guests have added all they can for now."
            "gone" -> "That song is not there any more."
            else -> null
        }
        val found = if (typed.isBlank()) emptyList() else desk.search(typed)
        val rows = found.joinToString("") { song ->
            """<li><form method="post" action="/$token"><input type="hidden" name="id" value="${escape(song.id)}">""" +
                """<input type="hidden" name="q" value="${escape(typed)}">""" +
                """<div><b>${escape(song.title)}</b><br><span>${escape(song.artist)}${if (song.isVideo) " (YouTube)" else ""}</span></div><button>Add</button></form></li>"""
        }
        return page(
            (message?.let { "<p>$it</p>" } ?: "") +
                """<form class="find" action="/$token"><input name="q" value="${escape(typed)}" placeholder="Song, artist or album" aria-label="Search" maxlength="80"><button>Search</button></form>""" +
                if (typed.isNotBlank() && found.isEmpty()) "<p>Nothing found.</p>" else "<ul>$rows</ul>",
        )
    }

    private fun page(body: String) = """<!doctype html><html lang="en"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1"><title>Add a song</title><style>
body{font:16px system-ui,sans-serif;background:#161412;color:#f4f1ea;margin:0 auto;max-width:32rem;padding:16px}
input,button{font:inherit;border:0;border-radius:20px;padding:10px 16px}
button{background:#f4f1ea;color:#161412;font-weight:600}
.find{display:flex;gap:8px}.find input{flex:1;min-width:0;background:#2a2623;color:inherit}
ul{list-style:none;padding:0}li form{display:flex;align-items:center;gap:12px;padding:8px 0}li div{flex:1;min-width:0}span{opacity:.7}
</style></head><body><h1>Add a song</h1>$body</body></html>"""

    private fun Socket.reply(status: String, body: String, more: String = "") {
        val bytes = body.toByteArray()
        val head = "HTTP/1.1 $status\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${bytes.size}\r\n" +
            "Cache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nX-Content-Type-Options: nosniff\r\n" +
            "Content-Security-Policy: default-src 'none'; style-src 'unsafe-inline'; form-action 'self'\r\n" +
            "Connection: close\r\n$more\r\n"
        getOutputStream().apply {
            write(head.toByteArray())
            write(bytes)
            flush()
        }
    }

    /** The request line and headers, or null when they are too long, too slow or cut off. */
    private fun InputStream.head(until: Long): List<String>? {
        val lines = mutableListOf<String>()
        val line = StringBuilder()
        var size = 0
        while (size++ < MOST_HEAD && System.currentTimeMillis() < until) {
            val next = read()
            if (next < 0) return null
            when (next.toChar()) {
                '\r' -> {}
                '\n' -> {
                    if (line.isEmpty()) return lines.ifEmpty { null }
                    lines += line.toString()
                    line.clear()
                }
                else -> line.append(next.toChar())
            }
        }
        return null
    }

    private fun form(text: String): Map<String, String> = text.split('&').mapNotNull { pair ->
        runCatching { URLDecoder.decode(pair.substringBefore('='), "UTF-8") to URLDecoder.decode(pair.substringAfter('=', ""), "UTF-8") }.getOrNull()
    }.toMap()

    private fun encode(text: String) = URLEncoder.encode(text, "UTF-8")

    private fun escape(text: String) =
        text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;")

    companion object {
        private const val LASTS = 6 * 3600_000L
        private const val MOST_HEAD = 8_192
        private const val MOST_SENT = 2_048

        /** The phone's address on its Wi-Fi or hotspot, where guests can reach it. Never the mobile network. */
        fun localAddress(): InetAddress? = runCatching {
            NetworkInterface.getNetworkInterfaces().asSequence()
                .filter { net -> net.isUp && !net.isLoopback && LOCAL.any { net.name.startsWith(it) } }
                .flatMap { it.inetAddresses.asSequence() }
                .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
        }.getOrNull()

        private val LOCAL = listOf("wlan", "swlan", "ap", "eth")
    }
}
