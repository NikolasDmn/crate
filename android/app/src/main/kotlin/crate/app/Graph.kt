package crate.app

import android.content.Context
import android.net.Uri
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import crate.app.data.CrateHub
import crate.app.data.Downloads
import crate.app.data.KeepUpJob
import crate.app.data.SecretStore
import crate.app.data.Settings
import crate.app.data.Syncer
import crate.core.Connector
import crate.core.LibraryStore
import crate.core.LyricLine
import crate.core.MusicServer
import crate.core.Session
import crate.core.isVideo
import crate.core.musicServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** The few long-lived objects the app shares, wired by hand. */
class Graph(context: Context) {
    private val app = context.applicationContext
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val secrets = SecretStore(app)

    private val _session = MutableStateFlow(secrets.load())
    val session: StateFlow<Session?> = _session.asStateFlow()

    @Volatile
    var server: MusicServer? = null
        private set

    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .addInterceptor { chain ->
            // The account goes to its own server and nowhere else.
            val request = chain.request()
            val current = server
            val header = current?.authHeader
            val base = current?.session?.baseUrl?.toHttpUrl()
            val ours = base != null && request.url.scheme == base.scheme &&
                request.url.host == base.host && request.url.port == base.port
            val extras = extrasAt(request.url)
            if (extras != null && request.header("Authorization") == null) {
                chain.proceed(request.newBuilder().header("Authorization", extras.authHeader).build())
            } else if (header != null && ours && request.header("Authorization") == null) {
                chain.proceed(request.newBuilder().header("Authorization", header).build())
            } else {
                chain.proceed(request)
            }
        }
        .build()

    /** The optional crate server. */
    val crate: CrateHub = CrateHub(app, this, secrets)

    private fun extrasAt(url: HttpUrl) = crate.server.value?.takeIf { it.owns(url) }

    val connector = Connector(http, BuildConfig.VERSION_NAME)

    private val database = StandaloneDatabaseProvider(app)

    // Only downloads live here, so nothing is ever evicted to make room.
    private val music = SimpleCache(File(app.filesDir, "music"), NoOpCacheEvictor(), database)
    private val covers = File(app.filesDir, "covers")
    private val lyrics = File(app.filesDir, "lyrics")

    /** Turns crate:// addresses into real ones at the last moment, so no link with a sign-in in it is stored or shown to other apps. */
    val source = ResolvingDataSource.Factory(
        DefaultDataSource.Factory(app, OkHttpDataSource.Factory(http)),
        ResolvingDataSource.Resolver { spec: DataSpec -> spec.withUri(resolve(spec.uri)) },
    )

    /** Plays the copy on the phone when there is one, the server otherwise. */
    val playbackSource: CacheDataSource.Factory = CacheDataSource.Factory()
        .setCache(music)
        .setUpstreamDataSourceFactory(source)
        .setCacheWriteDataSinkFactory(null)

    val settings = Settings(app)
    val downloads = Downloads(app, this, database, music, source)

    private val _store = MutableStateFlow<LibraryStore?>(null)

    /** The library of the signed-in account. */
    val store: StateFlow<LibraryStore?> = _store.asStateFlow()

    val sync = Syncer(app, this)

    /** True while the app is on screen, when Android allows starting a download service. */
    var onScreen = false

    init {
        _session.value?.let {
            server = musicServer(it, http, BuildConfig.VERSION_NAME)
            openStore()
        }
    }

    private fun openStore() {
        val store = LibraryStore(File(app.filesDir, "library/$accountKey"))
        _store.value = store
        scope.launch { store.open() }
    }

    /** Tells accounts on different servers apart, on this phone only. */
    val accountKey: String
        get() = _session.value?.let { digest(it.baseUrl + "\n" + it.userName) }.orEmpty()

    fun signedIn(session: Session) {
        secrets.save(session)
        server = musicServer(session, http, BuildConfig.VERSION_NAME)
        _session.value = session
        openStore()
    }

    fun signOut() {
        crate.disconnect()
        downloads.removeAll()
        sync.forget()
        settings.forgetAccount()
        KeepUpJob.cancel(app)
        _store.value = null
        File(app.filesDir, "library").deleteRecursively()
        lyrics.deleteRecursively()
        covers.deleteRecursively()
        File(app.cacheDir, "car-covers").deleteRecursively()
        secrets.clear()
        server = null
        _session.value = null
    }

    /** From the phone when they were read before, so they are there offline too. */
    suspend fun lyricsOf(songId: String): List<LyricLine> = withContext(Dispatchers.IO) {
        if (isVideo(songId)) return@withContext emptyList()
        val file = File(lyrics, digest("$accountKey/$songId"))
        val saved = runCatching { Json.decodeFromString<List<LyricLine>>(file.readText()) }.getOrNull()
        if (!saved.isNullOrEmpty()) return@withContext saved
        val found = server?.lyrics(songId).orEmpty()
        if (found.isNotEmpty()) {
            lyrics.mkdirs()
            file.writeText(Json.encodeToString(found))
        }
        found
    }

    fun coverFile(coverId: String) = File(covers, digest("$accountKey/$coverId"))

    fun coverAddress(coverId: String): String {
        if (coverId.startsWith("https://")) return coverId // a song from YouTube
        val saved = coverFile(coverId)
        return if (saved.exists()) Uri.fromFile(saved).toString() else server?.coverUrl(coverId)?.toString().orEmpty()
    }

    private fun resolve(uri: Uri): Uri {
        val id = uri.lastPathSegment
        if (uri.scheme != "crate" || id == null) throw IOException("Not a crate address")
        if (uri.host == "song" && isVideo(id)) return videoAudio(id)
        val current = server ?: throw IOException("Signed out")
        return when (uri.host) {
            "song" -> Uri.parse(current.streamUrl(id).toString())
            "cover" -> Uri.parse(coverAddress(id))
            else -> throw IOException("Not a crate address")
        }
    }

    // Called on a loading thread, which may wait. Being interrupted means the song was skipped.
    private fun videoAudio(songId: String): Uri {
        val extras = crate.server.value ?: throw IOException("No crate server")
        return try {
            Uri.parse(runBlocking { extras.audioOf(songId) }.toString())
        } catch (e: InterruptedException) {
            throw InterruptedIOException()
        }
    }

    private fun digest(text: String) =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).take(12).joinToString("") { "%02x".format(it) }
}
