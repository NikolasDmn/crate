package crate.app.data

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

    /** By song id, for the signed-in account. */
    val copies: StateFlow<Map<String, PhoneCopy>> = _copies.asStateFlow()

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

    /** Fetches what is missing from the playlists that are kept on this phone. */
    fun keepUp() {
        val catalog = graph.store.value?.catalog?.value ?: return
        val kept = graph.settings.choices.value.kept
        val songs = catalog.playlists.filter { it.id in kept }.flatMap { catalog.songsOf(it) }.distinctBy { it.id }
        val missing = songs.filter { it.id !in _copies.value }
        if (missing.isNotEmpty() && ready) download(missing)
    }

    // False until the index has been read once, so nothing already here is asked for again.
    private var ready = false

    /** Picks up downloads that were cut off. Call while the app is on screen. */
    fun resume() {
        DownloadService.start(app, MusicDownloadService::class.java)
        watch()
    }

    fun download(songs: List<Song>) {
        val limit = graph.settings.choices.value.limitGb?.let { it * GB } ?: Long.MAX_VALUE
        var used = _copies.value.values.sumOf { it.song.sizeBytes }
        val missing = songs.filter { _copies.value[it.id]?.state != PhoneCopy.State.DONE }.distinctBy { it.id }
        val fitting = missing.filter { song ->
            val more = if (song.id in _copies.value) 0 else song.sizeBytes
            (used + more <= limit).also { fits -> if (fits) used += more }
        }
        _full.value = fitting.size < missing.size
        fitting.forEach { song ->
            val request = DownloadRequest.Builder(key(song.id), songUri(song.id))
                .setCustomCacheKey(key(song.id))
                .setData(Json.encodeToString(song).toByteArray())
                .build()
            if (graph.onScreen) {
                DownloadService.sendAddDownload(app, MusicDownloadService::class.java, request, true)
            } else {
                manager.addDownload(request)
            }
        }
        if (!graph.onScreen) manager.resumeDownloads()
        fitting.mapNotNull { it.coverId }.distinct().forEach { keepCover(it) }
    }

    /** Frees the space on this phone. The music on the server is not touched. */
    fun remove(songs: List<Song>) {
        _full.value = false
        songs.forEach { DownloadService.sendRemoveDownload(app, MusicDownloadService::class.java, key(it.id), true) }
    }

    fun removeAll() = DownloadService.sendRemoveAllDownloads(app, MusicDownloadService::class.java, true)

    /** The cache key of a song, also used by the player to find the copy. */
    fun key(songId: String) = "${graph.accountKey}/$songId"

    private fun keepCover(coverId: String) {
        val file = graph.coverFile(coverId)
        val url = graph.server?.coverUrl(coverId) ?: return
        if (file.exists()) return
        graph.scope.launch(Dispatchers.IO) {
            runCatching {
                graph.http.newCall(Request.Builder().url(url).build()).execute().use { response ->
                    if (!response.isSuccessful) return@launch
                    file.parentFile?.mkdirs()
                    val part = File(file.path + ".part")
                    part.outputStream().use { response.body.byteStream().copyTo(it) }
                    part.renameTo(file)
                }
            }
        }
    }

    // Reads the index again after a change, then every half second while something is moving.
    private fun watch() {
        watching?.cancel()
        watching = graph.scope.launch {
            delay(50)
            while (true) {
                _copies.value = read()
                if (!ready) {
                    ready = manager.isInitialized
                    if (ready) keepUp()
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
            }
        }
    }

    private companion object {
        const val GB = 1_000_000_000L
    }

    private suspend fun read(): Map<String, PhoneCopy> {
        val account = graph.accountKey + "/"
        val live = manager.currentDownloads.associate { it.request.id to it.percentDownloaded }
        return withContext(Dispatchers.IO) {
            buildMap {
                manager.downloadIndex.getDownloads().use { cursor ->
                    while (cursor.moveToNext()) {
                        val download = cursor.download
                        if (!download.request.id.startsWith(account)) continue
                        val song = runCatching { Json.decodeFromString<Song>(String(download.request.data)) }.getOrNull() ?: continue
                        val state = when (download.state) {
                            Download.STATE_COMPLETED -> PhoneCopy.State.DONE
                            Download.STATE_DOWNLOADING -> PhoneCopy.State.DOWNLOADING
                            Download.STATE_FAILED -> PhoneCopy.State.FAILED
                            Download.STATE_REMOVING -> continue
                            else -> PhoneCopy.State.WAITING
                        }
                        val percent = live[download.request.id] ?: download.percentDownloaded
                        put(song.id, PhoneCopy(song, state, if (state == PhoneCopy.State.DONE) 1f else (percent / 100f).coerceIn(0f, 1f)))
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
