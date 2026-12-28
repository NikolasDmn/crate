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
import crate.app.data.Downloads
import crate.app.data.Library
import crate.app.data.SecretStore
import crate.core.Connector
import crate.core.MusicServer
import crate.core.Session
import crate.core.musicServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import java.io.File
import java.io.IOException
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
            if (header != null && ours && request.header("Authorization") == null) {
                chain.proceed(request.newBuilder().header("Authorization", header).build())
            } else {
                chain.proceed(request)
            }
        }
        .build()

    val connector = Connector(http, BuildConfig.VERSION_NAME)

    private val database = StandaloneDatabaseProvider(app)

    // Only downloads live here, so nothing is ever evicted to make room.
    private val music = SimpleCache(File(app.filesDir, "music"), NoOpCacheEvictor(), database)
    private val covers = File(app.filesDir, "covers")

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

    val downloads = Downloads(app, this, database, music, source)
    val library = Library(app, this)

    init {
        server = _session.value?.let { musicServer(it, http, BuildConfig.VERSION_NAME) }
    }

    /** Tells accounts on different servers apart, on this phone only. */
    val accountKey: String
        get() = _session.value?.let { digest(it.baseUrl + "\n" + it.userName) }.orEmpty()

    fun signedIn(session: Session) {
        secrets.save(session)
        server = musicServer(session, http, BuildConfig.VERSION_NAME)
        _session.value = session
    }

    fun signOut() {
        downloads.removeAll()
        library.forget()
        covers.deleteRecursively()
        secrets.clear()
        server = null
        _session.value = null
    }

    fun coverFile(coverId: String) = File(covers, digest("$accountKey/$coverId"))

    fun coverAddress(coverId: String): String {
        val saved = coverFile(coverId)
        return if (saved.exists()) Uri.fromFile(saved).toString() else server?.coverUrl(coverId)?.toString().orEmpty()
    }

    private fun resolve(uri: Uri): Uri {
        val id = uri.lastPathSegment
        if (uri.scheme != "crate" || id == null) throw IOException("Not a crate address")
        val current = server ?: throw IOException("Signed out")
        return when (uri.host) {
            "song" -> Uri.parse(current.streamUrl(id).toString())
            "cover" -> Uri.parse(coverAddress(id))
            else -> throw IOException("Not a crate address")
        }
    }

    private fun digest(text: String) =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).take(12).joinToString("") { "%02x".format(it) }
}
