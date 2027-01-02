package crate.app.data

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import crate.app.graph
import okhttp3.Request
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

/** Hands covers from the signed-in library to Android Auto, which can't load them itself. Read only. */
class CoverProvider : ContentProvider() {
    override fun onCreate() = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val id = uri.lastPathSegment
        val graph = context?.applicationContext?.graph
        val catalog = graph?.store?.value?.catalog?.value
        // Only covers of this library: other apps can't have the server asked for anything else.
        if (mode != "r" || id == null || catalog == null || (catalog.albums.none { it.coverId == id } && catalog.songs.none { it.coverId == id })) {
            throw FileNotFoundException()
        }
        val saved = graph.coverFile(id)
        val file = if (saved.exists()) saved else File(context!!.cacheDir, "car-covers/${saved.name}")
        if (!file.exists()) try {
            fetch(graph.coverAddress(id), file)
        } catch (e: IOException) {
            throw FileNotFoundException("No cover")
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    private fun fetch(address: String, to: File) {
        if (address.isEmpty()) throw IOException("Signed out")
        to.parentFile?.mkdirs()
        val part = File.createTempFile("cover", null, to.parentFile)
        try {
            context!!.graph.http.newCall(Request.Builder().url(address).build()).execute().use { answer ->
                if (!answer.isSuccessful || context!!.graph.isMessage(answer.header("Content-Type"))) throw IOException("No cover")
                part.outputStream().use { answer.body.byteStream().copyTo(it) }
            }
            part.renameTo(to)
        } finally {
            part.delete()
        }
    }

    override fun getType(uri: Uri) = "image/*"
    override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?) = null
    override fun insert(uri: Uri, values: ContentValues?) = null
    override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0

    companion object {
        fun address(context: Context, coverId: String?): Uri? =
            coverId?.let { Uri.Builder().scheme("content").authority("${context.packageName}.covers").appendPath(it).build() }
    }
}
