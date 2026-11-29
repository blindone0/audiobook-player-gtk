package io.github.blindone0.audiobook

import android.content.Context
import android.media.MediaCodec
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.util.Log
import androidx.media3.common.C
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.ContentMetadata
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.sqrt

/**
 * Finds the narrator's pauses in a file, so the player can resume at the start of a sentence in any book.
 *
 * Runs on a low-priority background thread, one file at a time, and only for files whose audio is fully on the phone
 * (downloaded, or local). It decodes the file, measures loudness in 20 ms frames, and records every pause of at least
 * 240 ms that is about 22 dB quieter than the file's typical speech level, as [time speech resumes, pause length].
 * Books with a bundled profile already have this data and are skipped.
 */
object PauseScanner {
    private const val TAG = "PauseScan"
    private val busy = ConcurrentHashMap.newKeySet<String>()
    private val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "pause-scan").apply { priority = Thread.MIN_PRIORITY } }

    fun request(ctx: Context, book: Book, track: Int, phrases: PhraseMap) {
        if (book.profile.isNotEmpty() || track !in book.tracks.indices || phrases.scanned(track)) return
        if (book.isRemote && !Media.trackCache(book, track).complete) return
        val key = Media.key(book.id, track)
        if (!busy.add(key)) return
        exec.execute {
            try {
                val t0 = System.currentTimeMillis()
                val data = scan(ctx.applicationContext, book, track)
                if (data != null) {
                    phrases.set(track, data)
                    Store.writeAtomic(Store.phrasesFile(book.id), phrases.toJson(), durable = false)
                    Log.i(TAG, "$key: ${data.size / 2} pauses in ${System.currentTimeMillis() - t0} ms; first onsets (ms): " +
                        (0 until minOf(data.size, 12) step 2).joinToString { data[it].toString() })
                }
            } catch (e: Throwable) {
                Log.w(TAG, "$key: scan failed: $e")
                phrases.set(track, LongArray(0))          // do not retry a file that cannot be decoded
            } finally { busy.remove(key) }
        }
    }

    private fun scan(ctx: Context, book: Book, track: Int): LongArray? {
        val ex = MediaExtractor()
        var src: CacheSource? = null
        var codec: MediaCodec? = null
        try {
            if (book.isRemote) { src = CacheSource(Media.key(book.id, track), Media.uri(book.id, track)); ex.setDataSource(src) }
            else ex.setDataSource(ctx, Uri.parse(book.tracks[track].url), null)
            val ti = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true } ?: return null
            ex.selectTrack(ti)
            val format = ex.getTrackFormat(ti)
            codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            codec.configure(format, null, null, 0)
            codec.start()
            var rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var frameLen = rate / 50                        // 20 ms
            val info = MediaCodec.BufferInfo()
            val rms = ArrayList<Int>(64_000)
            var pcm = ShortArray(0)
            var acc = 0.0; var n = 0
            var inDone = false; var outDone = false
            while (!outDone) {
                if (!inDone) {
                    val i = codec.dequeueInputBuffer(10_000)
                    if (i >= 0) {
                        val size = ex.readSampleData(codec.getInputBuffer(i)!!, 0)
                        if (size < 0) { codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true }
                        else { codec.queueInputBuffer(i, 0, size, ex.sampleTime, 0); ex.advance() }
                    }
                }
                val o = codec.dequeueOutputBuffer(info, 10_000)
                if (o >= 0) {
                    if (info.size > 0) {
                        val out = codec.getOutputBuffer(o)!!
                        out.position(info.offset); out.limit(info.offset + info.size)
                        val sb = out.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                        val count = sb.remaining()
                        if (pcm.size < count) pcm = ShortArray(count)
                        sb.get(pcm, 0, count)
                        var k = 0
                        while (k + channels <= count) {
                            var s = 0
                            for (c in 0 until channels) s += pcm[k + c]
                            val v = s / channels
                            acc += (v * v).toDouble(); n++; k += channels
                            if (n >= frameLen) { rms.add(sqrt(acc / n).toInt()); acc = 0.0; n = 0 }
                        }
                    }
                    codec.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outDone = true
                } else if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val f = codec.outputFormat
                    rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE); channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    frameLen = rate / 50
                }
            }
            return pauses(rms)
        } finally {
            try { codec?.stop() } catch (e: Exception) { }
            try { codec?.release() } catch (e: Exception) { }
            ex.release()
            src?.close()
        }
    }

    /** Same rule as the desktop tool (tools/scan_pauses.py). */
    private fun pauses(rms: List<Int>): LongArray {
        if (rms.isEmpty()) return LongArray(0)
        val speech = rms.sorted()[(rms.size * 0.70).toInt().coerceAtMost(rms.size - 1)].coerceAtLeast(1)
        val quiet = maxOf(speech * 0.08, 30.0)
        val out = ArrayList<Long>()
        var run = 0
        for ((i, v) in rms.withIndex()) {
            if (v < quiet) run++
            else {
                if (run >= 12) { out.add(i * 20L); out.add(run * 20L) }
                run = 0
            }
        }
        return out.toLongArray()
    }

    /** Lets Android's decoder read a downloaded file straight out of the app's cache. */
    private class CacheSource(private val key: String, private val uri: Uri) : MediaDataSource() {
        private val ds = CacheDataSource.Factory().setCache(Media.cache).setUpstreamDataSourceFactory(null).createDataSource()
        private val length = ContentMetadata.getContentLength(Media.cache.getContentMetadata(key))
        private var pos = -1L
        private var open = false

        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (size == 0) return 0
            if (length in 1..position) return -1
            if (!open || position != pos) {
                if (open) ds.close()
                ds.open(DataSpec.Builder().setUri(uri).setKey(key).setPosition(position).build())
                open = true; pos = position
            }
            val n = ds.read(buffer, offset, size)
            if (n == C.RESULT_END_OF_INPUT) return -1
            pos += n
            return n
        }

        override fun getSize(): Long = length
        override fun close() { if (open) try { ds.close() } catch (e: Exception) { }; open = false }
    }
}
