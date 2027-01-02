package crate.app

import crate.core.ServerError
import crate.core.LrcLib
import crate.core.History
import android.content.Context
import android.net.ConnectivityManager
import android.net.Uri
import android.os.SystemClock
import android.util.LruCache
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import crate.app.data.CrateHub
import crate.app.data.Diaries
import crate.app.data.Downloads
import crate.app.data.KeepUpJob
import crate.app.data.Accounts
import crate.app.data.SecretStore
import crate.app.data.Settings
import crate.app.data.Syncer
import crate.app.data.Updates
import crate.app.data.WeeklyBackup
import crate.app.data.digest
import crate.app.data.key
import crate.app.play.Guests
import crate.app.play.Outputs
import crate.app.play.SavedQueue
import crate.app.play.Waveforms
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
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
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
import java.util.concurrent.TimeUnit

/** The few long-lived objects the app shares, wired by hand. */
class Graph(context: Context) {
    private val app = context.applicationContext
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val secrets = SecretStore(app)
    val history = History(File(app.filesDir, "history"))
    val settings = Settings(app, history)

    /** A signed-in account: its server, and its library on this phone. */
    class Account(val session: Session, val server: MusicServer, val store: LibraryStore) {
        val key = session.key
    }

    private val _accounts = MutableStateFlow(emptyList<Account>())

    /** Every signed-in account, oldest first. */
    val accounts: StateFlow<List<Account>> = _accounts.asStateFlow()

    fun account(key: String): Account? = _accounts.value.firstOrNull { it.key == key }

    @Volatile
    private var shown: Account? = null

    private val _session = MutableStateFlow<Session?>(null)

    /** The account on screen. Everything below is about this one, unless it says otherwise. */
    val session: StateFlow<Session?> = _session.asStateFlow()

    val server: MusicServer? get() = shown?.server

    val accountKey: String get() = shown?.key.orEmpty()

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

    /** ListenBrainz and Last.fm. Off until connected. */
    val diaries: Diaries = Diaries(app, this, secrets)

    private fun extrasAt(url: HttpUrl) = crate.server.value?.takeIf { it.owns(url) }

    /**
     * Words instead of a song or a picture. Subsonic servers answer so, with a code that says all is well, when they
     * don't have it, and so does a login page. It must not be kept as if it were music.
     */
    fun isMessage(contentType: String?): Boolean {
        val type = contentType.orEmpty().lowercase().substringBefore(';').trim()
        return type.startsWith("text/") || type.endsWith("json") || type.endsWith("xml") && !type.startsWith("image/")
    }

    val connector = Connector(http, BuildConfig.VERSION_NAME)

    private val database = StandaloneDatabaseProvider(app)

    // Only downloads live here, so nothing is ever evicted to make room.
    private val music = SimpleCache(File(app.filesDir, "music"), NoOpCacheEvictor(), database)
    private val covers = File(app.filesDir, "covers")
    private val lyrics = File(app.filesDir, "lyrics")

    /** Songs that were streamed, or fetched ahead. The ones not heard for longest make room for new ones. */
    private val streamFolder = File(app.cacheDir, "streams").apply { mkdirs() }

    /** How many bytes of them are kept. */
    val streamRoom = (streamFolder.usableSpace / 10).coerceIn(100_000_000, 1_000_000_000)
    private val streams = SimpleCache(streamFolder, LeastRecentlyUsedCacheEvictor(streamRoom), database)

    // What a real address stands for. It holds a sign-in, and the caches write down the address they are told.
    private val standsFor = LruCache<String, Uri>(50)

    /** Turns crate:// addresses into real ones at the last moment, so no link with a sign-in in it is stored or shown to other apps. */
    val source = ResolvingDataSource.Factory(
        DefaultDataSource.Factory(app, OkHttpDataSource.Factory(http).setContentTypePredicate { !isMessage(it) }),
        object : ResolvingDataSource.Resolver {
            override fun resolveDataSpec(dataSpec: DataSpec) = resolve(dataSpec).also { standsFor.put(it.uri.toString(), dataSpec.uri) }
            override fun resolveReportedUri(uri: Uri): Uri = standsFor[uri.toString()] ?: uri.buildUpon().clearQuery().build()
        },
    )

    private val network = app.getSystemService(ConnectivityManager::class.java)

    // Which kind each song was opened as. One song must not change kind halfway, when Wi-Fi comes or goes.
    private val opened = LruCache<String, Pair<Boolean, Long>>(50)

    /** Whether data costs money right now. A test can say it does: the emulator's networks can't be relied on for it. */
    internal var metered: () -> Boolean = { network.isActiveNetworkMetered }

    /** Where the stream of a song is kept: the file as it is, or the small one made for mobile data. */
    private fun streamKey(key: String, start: Boolean): String {
        val now = SystemClock.elapsedRealtime()
        val before = opened[key]
        val small = if (before != null && (!start || now - before.second < SAME_LISTEN_MS)) before.first else isSmall(key).also { opened.put(key, it to now) }
        return if (small) key + SMALL else key
    }

    private fun isSmall(key: String): Boolean {
        if (!settings.choices.value.smallOnMobile || !metered() || cached(key)) return false
        val song = account(key.substringBefore('/'))?.store?.catalog?.value?.song(key.substringAfter('/')) ?: return false
        // Not worth it for a file that is small already.
        return song.durationMs > 0 && song.sizeBytes * 8 / song.durationMs > 256
    }

    /** Reads a song from the server and keeps it for a while. */
    val streamSource: CacheDataSource.Factory = CacheDataSource.Factory()
        .setCache(streams)
        .setUpstreamDataSourceFactory(source)
        .setCacheKeyFactory { spec -> spec.key?.let { streamKey(it, spec.position == 0L) } ?: spec.uri.toString() }
        .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)

    /** True when a streamed song is here from start to end. */
    fun holds(key: String): Boolean = cached(streamKey(key, start = true))

    private fun cached(key: String): Boolean {
        val length = ContentMetadata.getContentLength(streams.getContentMetadata(key))
        return length > 0 && streams.isCached(key, 0, length)
    }

    /** Drops what was kept of a streamed song. */
    internal fun forgetStream(key: String) {
        opened.remove(key)
        streams.removeResource(key)
        streams.removeResource(key + SMALL)
    }

    /** Plays the copy on the phone when there is one, the server otherwise. */
    val playbackSource: CacheDataSource.Factory = CacheDataSource.Factory()
        .setCache(music)
        .setUpstreamDataSourceFactory(streamSource)
        .setCacheWriteDataSinkFactory(null)

    val downloads = Downloads(app, this, database, music, source)

    private val waves = File(app.filesDir, "waves")
    val outputs = Outputs(app)
    val guests = Guests(this, app)
    val waveforms = Waveforms(waves, this)

    private val _news = MutableSharedFlow<String>(extraBufferCapacity = 4)

    /** What the player has to say, for when the app is on screen. */
    val news: SharedFlow<String> = _news.asSharedFlow()

    fun tell(text: String) { _news.tryEmit(text) }

    private val _store = MutableStateFlow<LibraryStore?>(null)

    val store: StateFlow<LibraryStore?> = _store.asStateFlow()

    val sync = Syncer(app, this)
    val updates = Updates(app, this)
    val weekly = WeeklyBackup(app, this)

    /** True while the app is on screen, when Android allows starting a download service. */
    var onScreen = false

    init {
        val saved = secrets.accounts()
        _accounts.value = saved.sessions.map { account(it) }
        show(account(saved.active.orEmpty()) ?: _accounts.value.firstOrNull())
        scope.launch {
            store.collectLatest { store ->
                store?.waiting?.map { it.arrived }?.distinctUntilChanged()?.collect { if (settings.follow(it)) downloads.keepUp() }
            }
        }
    }

    private fun account(session: Session) = Account(
        session, musicServer(session, http, BuildConfig.VERSION_NAME),
        // One library object for each folder, so two can never write the same files.
        account(session.key)?.store ?: LibraryStore(File(app.filesDir, "library/${session.key}")),
    )

    private fun show(next: Account?) {
        shown = next
        settings.use(next?.key)
        crate.use(next?.key)
        downloads.use(accountKey)
        _store.value = next?.store
        _session.value = next?.session
        if (next != null) scope.launch { next.store.open() }
    }

    private fun save() = secrets.save(Accounts(_accounts.value.map { it.session }, shown?.key))

    /** Adds an account, or renews its sign-in, and shows it. */
    fun signedIn(session: Session) {
        val next = account(session)
        _accounts.value = if (account(next.key) == null) _accounts.value + next else _accounts.value.map { if (it.key == next.key) next else it }
        sync.leave()
        show(next)
        save()
    }

    fun switchTo(key: String) {
        val next = account(key) ?: return
        if (key == accountKey) return
        sync.leave()
        show(next)
        save()
    }

    /**
     * Signs out of the account on screen. Another one takes its place, if there is one. What was made or
     * heard here, and changes that were not sent yet, wait for the account to come back, unless [erase] is true.
     */
    fun signOut(erase: Boolean = false) {
        val gone = shown ?: return
        crate.disconnect()
        sync.forget()
        downloads.removeAll(gone.key)
        _accounts.value = _accounts.value.filter { it.key != gone.key }
        show(_accounts.value.firstOrNull())
        save()
        SavedQueue.save(app, gone.key, null)
        listOf(lyrics, covers, waves).forEach { File(it, gone.key).deleteRecursively() }
        if (erase) {
            settings.forget(gone.key)
            history.clear(gone.key)
            File(app.filesDir, "library/${gone.key}").deleteRecursively()
        } else {
            scope.launch(Dispatchers.IO) { gone.store.forgetLibrary() }
        }
        File(app.cacheDir, "car-covers").deleteRecursively()
        scope.launch(Dispatchers.IO) { streams.keys.filter { it.startsWith("${gone.key}/") }.forEach(streams::removeResource) }
        if (shown == null) {
            KeepUpJob.cancel(app)
            // The next person to sign in on this phone is not writing in this one's diary.
            Diaries.Kind.entries.forEach(diaries::disconnect)
            diaries.stopAsking()
        }
    }

    /** From the phone when they were read before, so they are there offline too. */
    private fun lyricsFile(songId: String, account: String) = File(lyrics, "$account/${digest("$account/$songId")}")

    /** What is already on the phone, or null. */
    fun savedLyrics(songId: String, account: String = accountKey): List<LyricLine>? =
        runCatching { Json.decodeFromString<List<LyricLine>>(lyricsFile(songId, account).readText()) }.getOrNull()?.ifEmpty { null }

    suspend fun lyricsOf(songId: String, account: String = accountKey): List<LyricLine> = withContext(Dispatchers.IO) {
        if (isVideo(songId)) return@withContext emptyList()
        savedLyrics(songId, account)?.let { return@withContext it }
        val file = lyricsFile(songId, account)
        var found = account(account)?.server?.lyrics(songId).orEmpty()
        if (found.isEmpty() && settings.choices.value.findLyrics) {
            account(account)?.store?.catalog?.value?.song(songId)?.let { song ->
                // A stranger's server being away is no fault of the person's.
                found = try {
                    LrcLib(http).lyrics(song)
                } catch (e: ServerError) {
                    emptyList()
                }
            }
        }
        if (found.isNotEmpty()) {
            file.parentFile?.mkdirs()
            // On a full phone the words are still shown, and fetched again next time.
            runCatching { file.writeText(Json.encodeToString(found)) }.onFailure { file.delete() }
        }
        found
    }

    fun coverFile(coverId: String, account: String = accountKey) = File(covers, "$account/${digest("$account/$coverId")}")

    fun coverAddress(coverId: String): String {
        if (coverId.startsWith("https://")) return coverId // a song from YouTube
        val saved = coverFile(coverId)
        return if (saved.exists()) Uri.fromFile(saved).toString() else server?.coverUrl(coverId)?.toString().orEmpty()
    }

    private fun resolve(spec: DataSpec): DataSpec {
        val id = spec.uri.lastPathSegment
        if (spec.uri.scheme != "crate" || id == null) throw IOException("Not a crate address")
        return when (spec.uri.host) {
            "song" -> if (isVideo(id)) spec.withUri(videoAudio(id)) else {
                // The key names the account, so a download goes on from the right server when another one is on screen.
                val server = account(spec.key.orEmpty().substringBefore('/'))?.server ?: throw IOException("Signed out")
                val found = spec.withUri(Uri.parse((if (spec.key.orEmpty().endsWith(SMALL)) server.smallUrl(id) else server.streamUrl(id)).toString()))
                server.authHeader?.let { found.withAdditionalHeaders(mapOf("Authorization" to it)) } ?: found
            }
            "cover" -> spec.withUri(Uri.parse(coverAddress(id)))
            else -> throw IOException("Not a crate address")
        }
    }

    // Called on a loading thread, which may wait. Being interrupted means the song was skipped.
    private fun videoAudio(songId: String): Uri {
        val extras = crate.server.value ?: throw ServerError.Failed("No crate server")
        return try {
            Uri.parse(runBlocking { extras.audioOf(songId) }.toString())
        } catch (e: InterruptedException) {
            throw InterruptedIOException()
        }
    }

    private companion object {
        const val SMALL = "~small"
        const val SAME_LISTEN_MS = 10 * 60_000L
    }
}
