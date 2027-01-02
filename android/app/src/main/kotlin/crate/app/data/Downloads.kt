package crate.app.data

import crate.core.AutoKeep
import java.io.IOException
import android.app.Notification
import android.content.Context
import androidx.media3.database.DatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.cache.Cache
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadManager
import androidx.media3.exoplayer.offline.DownloadNotificationHelper
import androidx.media3.exoplayer.offline.DownloadRequest
import androidx.media3.exoplayer.offline.DownloadService
import androidx.media3.exoplayer.scheduler.PlatformScheduler
import androidx.media3.exoplayer.scheduler.Requirements
import crate.app.Graph
import crate.app.R
import crate.app.graph
import crate.app.play.songUri
import crate.core.MusicServer
import crate.core.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.Request
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/** Where one song's copy on this phone stands. */
data class PhoneCopy(val song: Song, val state: State, val fraction: Float) {
    enum class State { WAITING, DOWNLOADING, DONE, FAILED }
}

class Downloads(
    private val app: Context,
    private val graph: Graph,
    database: DatabaseProvider,
    cache: Cache,
    source: DataSource.Factory,
) {
    private val _copies = MutableStateFlow<Map<String, PhoneCopy>>(emptyMap())

    /** By song id, for the account on screen. */
    val copies: StateFlow<Map<String, PhoneCopy>> = _copies.asStateFlow()

    // The same for every account. The storage limit counts them all.
    private var everyone = emptyMap<String, Map<String, PhoneCopy>>()

    private val _used = MutableStateFlow(0L)

    /** Bytes of finished downloads, from every account. */
    val used: StateFlow<Long> = _used.asStateFlow()

    private val _waiting = MutableStateFlow<String?>(null)

    /** What downloads are waiting for, in words, or null when they can run. */
    val waiting: StateFlow<String?> = _waiting.asStateFlow()

    private var watching: Job? = null

    val manager = DownloadManager(app, database, cache, source, Executors.newFixedThreadPool(4)).apply {
        maxParallelDownloads = 3
        requirements = wanted()
        addListener(object : DownloadManager.Listener {
            override fun onInitialized(manager: DownloadManager) = watch()
            override fun onDownloadChanged(manager: DownloadManager, download: Download, error: Exception?) = watch()
            override fun onDownloadRemoved(manager: DownloadManager, download: Download) = watch()
            override fun onRequirementsStateChanged(manager: DownloadManager, requirements: Requirements, notMet: Int) = watch()
        })
    }

    val isBusy: Boolean get() = !manager.isIdle && manager.notMetRequirements == 0

    private val _full = MutableStateFlow(false)

    /** True when songs were left out because the limit was reached. */
    val full: StateFlow<Boolean> = _full.asStateFlow()

    private fun wanted(): Requirements {
        val choices = graph.settings.choices.value
        val network = if (choices.wifiOnly) Requirements.NETWORK_UNMETERED else Requirements.NETWORK
        return Requirements(if (choices.chargingOnly) network or Requirements.DEVICE_CHARGING else network)
    }

    fun applySettings() {
        manager.requirements = wanted()
        KeepUpJob.schedule(app, graph.settings.choices.value.wifiOnly)
        keepUp()
    }

    /** Shows the copies of the account that is on screen now. */
    fun use(account: String) {
        _full.value = false
        _copies.value = everyone[account].orEmpty()
    }

    /** Fetches what is missing from the playlists that an account keeps on this phone. */
    fun keepUp(account: String = graph.accountKey) {
        val catalog = graph.account(account)?.store?.catalog?.value ?: return
        val kept = graph.settings.keptBy(account)
        val copies = everyone[account].orEmpty()
        val songs = (catalog.playlists.filter { it.id in kept }.flatMap { catalog.songsOf(it) } + AutoKeep.songs(catalog, kept)).distinctBy { it.id }
        // One that failed is tried again as well, also outside those playlists: the server was likely away for a moment.
        val failed = copies.values.filter { it.state == PhoneCopy.State.FAILED }.mapNotNull { catalog.song(it.song.id) }
        val missing = (songs.filter { it.id !in copies } + failed).distinctBy { it.id }
        if (missing.isNotEmpty() && ready) download(missing, account)
        // A song already here can be given another cover by the server.
        keepCovers(catalog.songs.filter { it.id in copies }, account)
    }

    // False until the index has been read once, so nothing already here is asked for again.
    private var ready = false

    /** Picks up downloads that were cut off. Call while the app is on screen. */
    fun resume() {
        DownloadService.start(app, MusicDownloadService::class.java)
        watch()
    }

    fun download(songs: List<Song>, account: String = graph.accountKey) {
        val copies = everyone[account].orEmpty()
        val limit = graph.settings.choices.value.limitGb?.let { it * GB } ?: Long.MAX_VALUE
        var used = everyone.values.sumOf { all -> all.values.sumOf { it.song.sizeBytes } }
        val missing = songs.filter { copies[it.id]?.state != PhoneCopy.State.DONE }.distinctBy { it.id }
        val fitting = missing.filter { song ->
            val more = if (song.id in copies) 0 else song.sizeBytes
            (used + more <= limit).also { fits -> if (fits) used += more }
        }
        if (account == graph.accountKey) _full.value = fitting.size < missing.size
        fitting.forEach { song ->
            val request = DownloadRequest.Builder(key(song.id, account), songUri(song.id))
                .setCustomCacheKey(key(song.id, account))
                .setData(Json.encodeToString(song).toByteArray())
                .build()
            if (graph.onScreen) {
                DownloadService.sendAddDownload(app, MusicDownloadService::class.java, request, true)
            } else {
                manager.addDownload(request)
            }
        }
        if (!graph.onScreen) manager.resumeDownloads()
        keepCovers(fitting, account)
        keepLyrics(fitting, account)
    }

    /** Frees the space on this phone. The music on the server is not touched. */
    fun remove(songs: List<Song>) {
        _full.value = false
        songs.forEach { DownloadService.sendRemoveDownload(app, MusicDownloadService::class.java, key(it.id), true) }
    }

    /** Removes every copy that belongs to one account. */
    fun removeAll(account: String) {
        everyone = everyone - account
        graph.scope.launch {
            val ids = withContext(Dispatchers.IO) {
                manager.downloadIndex.getDownloads().use { cursor ->
                    buildList { while (cursor.moveToNext()) add(cursor.download.request.id) }
                }
            }
            ids.filter { it.startsWith("$account/") }.forEach(manager::removeDownload)
        }
    }

    /** The cache key of a song. The player finds the copy by it, and [Graph] the server the song is on. */
    fun key(songId: String, account: String = graph.accountKey) = "$account/$songId"

    /** So the words are there without a connection too. One song at a time, to go easy on the server. */
    private fun keepLyrics(songs: List<Song>, account: String) {
        graph.scope.launch(Dispatchers.IO) {
            for (song in songs) {
                try {
                    graph.lyricsOf(song.id, account)
                } catch (e: IOException) {
                    return@launch // no server: they are fetched when first looked at
                }
            }
        }
    }

    // A few at a time, to go easy on the server and the connection.
    private val covers = Dispatchers.IO.limitedParallelism(4)

    // Two writing the same file at once would leave a broken cover, which is never fetched again.
    private val fetching: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private fun keepCovers(songs: List<Song>, account: String) {
        val server = graph.account(account)?.server ?: return
        songs.mapNotNull { it.coverId }.distinct().forEach { coverId ->
            graph.scope.launch(covers) {
                val file = graph.coverFile(coverId, account)
                if (file.exists() || !fetching.add(file.path)) return@launch
                try {
                    keepCover(server, coverId, file)
                } catch (e: IOException) {
                    // Tried again the next time the downloads are looked over.
                } finally {
                    fetching.remove(file.path)
                }
            }
        }
    }

    private fun keepCover(server: MusicServer, coverId: String, file: File) {
        val request = Request.Builder().url(server.coverUrl(coverId)).apply { server.authHeader?.let { header("Authorization", it) } }
        graph.http.newCall(request.build()).execute().use { response ->
            if (!response.isSuccessful || graph.isMessage(response.header("Content-Type"))) return
            file.parentFile?.mkdirs()
            val part = File(file.path + ".part")
            part.outputStream().use { response.body.byteStream().copyTo(it) }
            part.renameTo(file)
        }
    }

    // Reads the index again after a change, then follows the running downloads every half second.
    private fun watch() {
        watching?.cancel()
        watching = graph.scope.launch {
            delay(50)
            everyone = read()
            while (true) {
                _copies.value = everyone[graph.accountKey].orEmpty()
                _used.value = everyone.values.sumOf { all -> all.values.filter { it.state == PhoneCopy.State.DONE }.sumOf { it.song.sizeBytes } }
                if (!ready) {
                    ready = manager.isInitialized
                    if (ready) graph.accounts.value.forEach { keepUp(it.key) }
                }
                val busy = manager.currentDownloads.isNotEmpty()
                val unmet = manager.notMetRequirements
                _waiting.value = when {
                    !busy || unmet == 0 -> null
                    unmet and Requirements.DEVICE_CHARGING != 0 -> "Waiting for a charger"
                    graph.settings.choices.value.wifiOnly -> "Waiting for Wi-Fi"
                    else -> "Waiting for a connection"
                }
                if (!busy || unmet != 0) break
                delay(500)
                everyone = moved(everyone)
            }
        }
    }

    private companion object {
        const val GB = 1_000_000_000L
    }

    /** The same copies, with the running ones as far as they are now. */
    private fun moved(all: Map<String, Map<String, PhoneCopy>>): Map<String, Map<String, PhoneCopy>> {
        val live = manager.currentDownloads.filter { it.state == Download.STATE_DOWNLOADING }.groupBy { it.request.id.substringBefore('/') }
        return all.mapValues { (account, copies) ->
            val running = live[account] ?: return@mapValues copies
            copies + running.mapNotNull { download ->
                val copy = copies[download.request.id.substringAfter('/')] ?: return@mapNotNull null
                copy.song.id to copy.copy(state = PhoneCopy.State.DOWNLOADING, fraction = (download.percentDownloaded / 100f).coerceIn(0f, 1f))
            }
        }
    }

    // What the index says about a song doesn't change, and reading thousands of them takes a while.
    private val songsRead = ConcurrentHashMap<String, Pair<ByteArray, Song>>()

    private fun songOf(download: Download): Song? {
        val data = download.request.data
        songsRead[download.request.id]?.let { (then, song) -> if (then.contentEquals(data)) return song }
        return runCatching { Json.decodeFromString<Song>(String(data)) }.getOrNull()?.also { songsRead[download.request.id] = data to it }
    }

    // By account, then by song id.
    private suspend fun read(): Map<String, Map<String, PhoneCopy>> {
        val live = manager.currentDownloads.associate { it.request.id to it.percentDownloaded }
        return withContext(Dispatchers.IO) {
            buildMap<String, MutableMap<String, PhoneCopy>> {
                manager.downloadIndex.getDownloads().use { cursor ->
                    while (cursor.moveToNext()) {
                        val download = cursor.download
                        val song = songOf(download) ?: continue
                        val state = when (download.state) {
                            Download.STATE_COMPLETED -> PhoneCopy.State.DONE
                            Download.STATE_DOWNLOADING -> PhoneCopy.State.DOWNLOADING
                            Download.STATE_FAILED -> PhoneCopy.State.FAILED
                            Download.STATE_REMOVING -> continue
                            else -> PhoneCopy.State.WAITING
                        }
                        val percent = live[download.request.id] ?: download.percentDownloaded
                        val account = download.request.id.substringBefore('/')
                        getOrPut(account) { mutableMapOf() }.put(song.id, PhoneCopy(song, state, if (state == PhoneCopy.State.DONE) 1f else (percent / 100f).coerceIn(0f, 1f)))
                    }
                }
            }
        }
    }
}

class MusicDownloadService : DownloadService(NOTIFICATION, 1000L, CHANNEL, R.string.downloads_channel, 0) {
    override fun getDownloadManager() = graph.downloads.manager

    override fun getScheduler() = PlatformScheduler(this, 1)

    // Newer phones give this kind of service six hours a day. What is left continues next time.
    override fun onTimeout(startId: Int, fgsType: Int) = stopSelf()

    override fun getForegroundNotification(downloads: MutableList<Download>, notMet: Int): Notification {
        val open = packageManager.getLaunchIntentForPackage(packageName)?.let {
            android.app.PendingIntent.getActivity(this, 0, it, android.app.PendingIntent.FLAG_IMMUTABLE)
        }
        return DownloadNotificationHelper(this, CHANNEL)
            .buildProgressNotification(this, R.drawable.ic_download, open, null, downloads, notMet)
    }

    private companion object {
        const val NOTIFICATION = 2
        const val CHANNEL = "downloads"
    }
}
