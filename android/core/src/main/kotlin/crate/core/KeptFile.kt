package crate.core

import kotlinx.serialization.KSerializer
import java.io.File
import java.io.IOException

/** A small file with something that exists nowhere else, so it is never lost to a crash or written over when it can't be read. */
class KeptFile<T>(private val file: File, private val serializer: KSerializer<T>) {
    /** Null when there is none. One that can't be read is put aside under another name. */
    @Synchronized
    fun read(): T? {
        if (!file.exists()) return null
        return try {
            json.decodeFromString(serializer, file.readText())
        } catch (e: Exception) {
            file.renameTo(File("${file.path}.unreadable-${System.currentTimeMillis()}"))
            null
        }
    }

    /** False, with the old file as it was, when there is no room. */
    @Synchronized
    fun write(value: T): Boolean {
        val next = File(file.path + ".new")
        val done = try {
            file.parentFile?.mkdirs()
            next.writeText(json.encodeToString(serializer, value))
            next.renameTo(file)
        } catch (e: IOException) {
            false
        }
        if (!done) next.delete()
        return done
    }

    @Synchronized
    fun delete() {
        file.delete()
    }
}
