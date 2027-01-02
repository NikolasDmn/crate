package crate.app.data

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.core.content.edit
import crate.app.BuildConfig
import crate.app.Graph
import crate.core.AppRelease
import crate.core.ServerError
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File
import java.io.IOException

/** Newer builds of this app. It asks GitHub once a day while it is open, and installs nothing by itself. */
class Updates(private val app: Context, private val graph: Graph) {
    sealed interface State {
        data object Newest : State
        data object Looking : State
        data class Ready(val release: AppRelease) : State
        data class Fetching(val release: AppRelease, val fraction: Float) : State

        /** Signed with another key, so Android won't put it over this one. */
        data class Foreign(val release: AppRelease) : State
        data class Failed(val why: String) : State
    }

    private val prefs = app.getSharedPreferences("updates", Context.MODE_PRIVATE)
    private val _state = MutableStateFlow<State>(State.Newest)
    val state: StateFlow<State> = _state.asStateFlow()
    private val folder = File(app.cacheDir, "update")

    /** Once a day, and quiet when it fails. */
    fun lookNowAndThen() {
        // A build made by hand has no number to compare.
        if (BuildConfig.DEBUG || !graph.settings.choices.value.updates || _state.value !is State.Newest) return
        val now = System.currentTimeMillis()
        if (now - prefs.getLong("asked", 0) in 0 until DAY && prefs.getInt("newest", 0) <= BuildConfig.VERSION_CODE) return
        graph.scope.launch { look(quiet = true) }
    }

    fun look() {
        if (_state.value is State.Looking || _state.value is State.Fetching) return
        graph.scope.launch { look(quiet = false) }
    }

    private suspend fun look(quiet: Boolean) {
        _state.value = State.Looking
        _state.value = try {
            val newest = AppRelease.newest(graph.http)
            prefs.edit { putLong("asked", System.currentTimeMillis()); putInt("newest", newest.build) }
            if (newest.build > BuildConfig.VERSION_CODE) State.Ready(newest) else State.Newest
        } catch (e: ServerError) {
            if (quiet) State.Newest
            else State.Failed(if (e is ServerError.Unreachable) "Can’t reach GitHub" else e.message ?: "GitHub gave no answer")
        }
    }

    /** Fetches the build and hands it to Android, which asks before it installs anything. */
    fun install(release: AppRelease) {
        if (_state.value is State.Fetching) return
        _state.value = State.Fetching(release, 0f)
        graph.scope.launch {
            _state.value = try {
                val file = withContext(Dispatchers.IO) { fetch(release) }
                when (withContext(Dispatchers.IO) { sameKey(file) }) {
                    true -> {
                        open(file)
                        State.Ready(release)
                    }
                    false -> State.Foreign(release)
                    // Kept, a damaged file would be taken for the update every time.
                    null -> State.Failed("Download stopped").also { file.delete() }
                }
            } catch (e: IOException) {
                State.Failed("Download stopped")
            } catch (e: ActivityNotFoundException) {
                State.Failed("Couldn’t open the update")
            }
        }
    }

    private fun fetch(release: AppRelease): File {
        val file = File(folder, "crate-${release.build}.apk")
        if (file.exists()) return file
        folder.deleteRecursively()
        folder.mkdirs()
        val part = File(file.path + ".part")
        graph.http.newCall(Request.Builder().url(release.apkUrl).build()).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val size = response.body.contentLength()
            part.outputStream().use { out ->
                val bytes = response.body.byteStream()
                val buffer = ByteArray(1 shl 16)
                var done = 0L
                while (true) {
                    val read = bytes.read(buffer)
                    if (read < 0) break
                    out.write(buffer, 0, read)
                    done += read
                    if (size > 0) _state.value = State.Fetching(release, done.toFloat() / size)
                }
            }
        }
        if (!part.renameTo(file)) throw IOException("No room")
        return file
    }

    @Suppress("DEPRECATION") // The newer way to read signatures needs Android 9.
    private fun sameKey(file: File): Boolean? {
        val packages = app.packageManager
        val new = packages.getPackageArchiveInfo(file.path, PackageManager.GET_SIGNATURES) ?: return null
        val mine = packages.getPackageInfo(app.packageName, PackageManager.GET_SIGNATURES)
        return new.packageName == app.packageName && new.signatures.orEmpty().toSet() == mine.signatures.orEmpty().toSet()
    }

    private fun open(file: File) {
        val address = FileProvider.getUriForFile(app, "${app.packageName}.update", file)
        app.startActivity(
            Intent(Intent.ACTION_VIEW).setDataAndType(address, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    /** Where a build can be fetched by hand. */
    fun openPage() {
        try {
            app.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(AppRelease.PAGE)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: ActivityNotFoundException) {
            _state.value = State.Failed("No browser found")
        }
    }

    private companion object {
        const val DAY = 24 * 60 * 60 * 1000L
    }
}
