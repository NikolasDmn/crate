package crate.app.play

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Process
import android.util.Log
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import crate.app.Graph
import crate.app.data.digest
import crate.app.has
import crate.core.LoudnessMeter
import crate.core.Song
import crate.core.Waveform
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import kotlin.coroutines.coroutineContext

/**
 * The shapes shown on the seek bar, and how loud songs are that don't say so themselves. A song is only measured once all of it is on the phone,
 * downloaded or kept from streaming, so this never uses the connection. Each is measured once.
 */
class Waveforms(private val folder: File, private val graph: Graph) {
    // One at a time, behind everything else the phone is doing.
    private val worker = Executors.newSingleThreadExecutor { work ->
        Thread({ Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND); work.run() }, "waveforms")
    }.asCoroutineDispatcher()

    private val hopeless = mutableSetOf<String>() // only touched by the worker

    /** Null while the song is not all here, and for one the phone can't measure. */
    suspend fun of(song: Song): Waveform? = look(song) { Waveform.of(it.readBytes()) }

    /** Decibels that bring the song to the level of songs with a loudness tag. Null as for [of]. */
    suspend fun gainOf(song: Song): Float? =
        look(song) { File(it.path + LOUDNESS).takeIf(File::exists)?.readText()?.toFloatOrNull() }?.let { LoudnessMeter.TARGET - it }

    private suspend fun <T : Any> look(song: Song, read: (File) -> T?): T? {
        val account = graph.accountKey
        val key = graph.downloads.key(song.id)
        return withContext(worker) {
            val file = File(folder, "$account/${digest(key)}")
            if (file.exists()) read(file)?.let { return@withContext it }
            if (key in hopeless || !(graph.downloads.copies.value.has(song) || graph.holds(key))) return@withContext null
            try {
                val (wave, lufs) = measure(song, key) ?: return@withContext null.also { hopeless += key }
                file.parentFile?.mkdirs()
                File(file.path + LOUDNESS).writeText((lufs ?: LoudnessMeter.TARGET).toString()) // silence is left alone
                file.writeBytes(wave.toBytes())
                read(file)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) { // Decoders fail in many ways. The plain bar stays.
                Log.w("crate", "No waveform for a ${song.format} file", e)
                hopeless += key
                null
            }
        }
    }

    private suspend fun measure(song: Song, key: String): Pair<Waveform, Float?>? {
        val extractor = MediaExtractor()
        val file = Kept(graph.playbackSource::createDataSource, DataSpec.Builder().setUri(songUri(song.id)).setKey(key).build())
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(file)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty().startsWith("audio/")
            } ?: return null
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            val durationMs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) / 1000 else song.durationMs
            if (durationMs !in 1..LONGEST_MS) return null
            format.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            codec.configure(format, null, null, 0)
            codec.start()
            return decode(extractor, codec, Waveform.Builder(durationMs))
        } finally {
            codec?.release()
            extractor.release()
            file.close()
        }
    }

    private suspend fun decode(extractor: MediaExtractor, codec: MediaCodec, wave: Waveform.Builder): Pair<Waveform, Float?>? {
        val info = MediaCodec.BufferInfo()
        var fed = false
        var encoding = AudioFormat.ENCODING_PCM_16BIT
        var idle = 0
        var meter: LoudnessMeter? = null
        while (true) {
            coroutineContext.ensureActive()
            if (!fed) codec.dequeueInputBuffer(WAIT_US).takeIf { it >= 0 }?.let { index ->
                val size = extractor.readSampleData(codec.getInputBuffer(index)!!, 0)
                fed = size < 0
                if (fed) codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                else codec.queueInputBuffer(index, 0, size, extractor.sampleTime, 0)
                if (!fed) extractor.advance()
            }
            val index = codec.dequeueOutputBuffer(info, WAIT_US)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val format = codec.outputFormat
                if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) encoding = format.getInteger(MediaFormat.KEY_PCM_ENCODING)
                if (meter == null) meter = LoudnessMeter(format.getInteger(MediaFormat.KEY_SAMPLE_RATE), format.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
            }
            if (index < 0) {
                if (++idle > MAX_IDLE) return null
                continue
            }
            idle = 0
            if (info.size > 0) {
                val sound = codec.getOutputBuffer(index)!!.apply { position(info.offset); limit(info.offset + info.size) }
                if (!add(wave, meter, sound.slice().order(ByteOrder.nativeOrder()), encoding, info.presentationTimeUs / 1000)) return null
            }
            codec.releaseOutputBuffer(index, false)
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return wave.build() to meter?.lufs()
        }
    }

    // Every seventh sample is plenty for a picture, and falls on both channels in turn. The loudness needs them all.
    private fun add(wave: Waveform.Builder, meter: LoudnessMeter?, sound: ByteBuffer, encoding: Int, atMs: Long): Boolean {
        var square = 0.0
        var count = 0
        when (encoding) {
            AudioFormat.ENCODING_PCM_16BIT -> sound.asShortBuffer().let { samples ->
                for (i in 0 until samples.limit()) {
                    val value = samples.get(i) / 32768.0
                    meter?.add(value)
                    if (i % STEP != 0) continue
                    square += value * value
                    count++
                }
            }
            AudioFormat.ENCODING_PCM_FLOAT -> sound.asFloatBuffer().let { samples ->
                for (i in 0 until samples.limit()) {
                    val value = samples.get(i).toDouble()
                    meter?.add(value)
                    if (i % STEP != 0) continue
                    square += value * value
                    count++
                }
            }
            else -> return false
        }
        wave.add(atMs, square, count)
        return true
    }

    /** Lets Android's decoder read a song from the app's own storage. */
    private class Kept(private val create: () -> DataSource, private val what: DataSpec) : MediaDataSource() {
        private var open: DataSource? = null
        private var at = 0L
        private val length: Long by lazy {
            val source = create()
            try {
                source.open(what)
            } finally {
                source.close()
            }
        }

        override fun getSize(): Long = if (length == C.LENGTH_UNSET.toLong()) -1 else length

        @Synchronized
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (size == 0) return 0
            if (length >= 0 && position >= length) return -1
            if (open == null || at != position) {
                close()
                open = create().also { it.open(what.buildUpon().setPosition(position).build()) }
                at = position
            }
            val read = open!!.read(buffer, offset, size)
            if (read == C.RESULT_END_OF_INPUT) return -1
            at += read
            return read
        }

        @Synchronized
        override fun close() {
            try {
                open?.close()
            } catch (_: IOException) {
            }
            open = null
        }
    }

    private companion object {
        const val WAIT_US = 5_000L
        const val MAX_IDLE = 1_000
        const val STEP = 7
        const val LOUDNESS = ".lufs"
        const val LONGEST_MS = 90 * 60_000L
    }
}
