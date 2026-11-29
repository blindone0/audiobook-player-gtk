package io.github.blindone0.audiobook

import android.app.Notification
import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadManager
import androidx.media3.exoplayer.offline.DownloadNotificationHelper
import androidx.media3.exoplayer.offline.DownloadRequest
import androidx.media3.exoplayer.offline.DownloadService
import androidx.media3.exoplayer.scheduler.Requirements
import androidx.media3.exoplayer.scheduler.Scheduler
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors

/**
 * Local cache and downloads.
 *
 * Every remote file is addressed as book://<bookId>/<trackIndex>. That address is also its cache key, so the cache
 * survives the site changing its links. Just before a file is opened, the address is turned into the current real
 * link (re-reading the book page first if the links have expired).
 *
 * Whatever is played is written to the cache as it streams. On top of that, the next few files are downloaded ahead
 * while listening (preload), and a whole book can be downloaded for offline use.
 */
object Media {
    private lateinit var app: Context
    const val SCHEME = "book"

    /** Bumped whenever cached content changes, so lists showing download state redraw. */
    val version = MutableStateFlow(0)

    fun init(ctx: Context) { if (!::app.isInitialized) app = ctx.applicationContext }

    fun key(bookId: String, track: Int) = "$bookId/$track"
    fun uri(bookId: String, track: Int): Uri = Uri.parse("$SCHEME://$bookId/$track")

    private val db by lazy { StandaloneDatabaseProvider(app) }

    val cache: SimpleCache by lazy {
        // kept until the user removes a book: never evicted behind their back
        SimpleCache(File(app.getExternalFilesDir(null) ?: app.filesDir, "audio"), NoOpCacheEvictor(), db)
    }

    /** Turns book://id/n into the real link, with the headers the audio host expects. */
    private val resolver = ResolvingDataSource.Resolver { spec ->
        if (spec.uri.scheme != SCHEME) return@Resolver spec
        val bookId = spec.uri.host ?: throw IOException("Bad address ${spec.uri}")
        val idx = spec.uri.lastPathSegment?.toIntOrNull() ?: throw IOException("Bad address ${spec.uri}")
        val book = Store.book(bookId) ?: throw IOException("This book was removed")
        if (book.sourceType == "web" && book.expiresAt in 1 until System.currentTimeMillis() + 60_000) Sources.refresh(book)
        val t = book.tracks.getOrNull(idx) ?: throw IOException("No such file")
        spec.buildUpon().setUri(Uri.parse(t.url)).setHttpRequestHeaders(mapOf("Referer" to book.sourceUrl)).build()
    }

    private val upstream: DataSource.Factory by lazy {
        val http = DefaultHttpDataSource.Factory().setUserAgent(Sources.UA).setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15000).setReadTimeoutMs(20000)
        ResolvingDataSource.Factory(DefaultDataSource.Factory(app, http), resolver)
    }

    private val cached: CacheDataSource.Factory by lazy {
        CacheDataSource.Factory().setCache(cache).setUpstreamDataSourceFactory(upstream).setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    }

    /** What the player reads through: remote files go via the cache, files on the phone are read directly. */
    val playerDataSource: DataSource.Factory by lazy {
        DataSource.Factory { Router(cached.createDataSource(), DefaultDataSource.Factory(app).createDataSource()) }
    }

    private class Router(private val viaCache: DataSource, private val direct: DataSource) : DataSource {
        private var cur: DataSource? = null
        override fun addTransferListener(l: TransferListener) { viaCache.addTransferListener(l); direct.addTransferListener(l) }
        override fun open(spec: DataSpec): Long { val d = if (spec.uri.scheme == SCHEME) viaCache else direct; cur = d; return d.open(spec) }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int = (cur ?: throw IOException("not open")).read(buffer, offset, length)
        override fun getUri(): Uri? = cur?.uri
        override fun getResponseHeaders(): Map<String, List<String>> = cur?.responseHeaders ?: emptyMap()
        override fun close() { try { cur?.close() } finally { cur = null } }
    }

    val downloads: DownloadManager by lazy {
        DownloadManager(app, db, cache, upstream, Executors.newFixedThreadPool(2)).apply {
            maxParallelDownloads = 2
            requirements = Requirements(if (Store.wifiOnly) Requirements.NETWORK_UNMETERED else Requirements.NETWORK)
            addListener(object : DownloadManager.Listener {
                override fun onDownloadChanged(m: DownloadManager, download: Download, finalException: Exception?) { version.value++ }
                override fun onDownloadRemoved(m: DownloadManager, download: Download) { version.value++ }
            })
            resumeDownloads()
        }
    }

    fun applyNetworkSetting() {
        downloads.requirements = Requirements(if (Store.wifiOnly) Requirements.NETWORK_UNMETERED else Requirements.NETWORK)
    }

    // ------------------------------------------------------------------ what is on the phone
    class TrackCache(val bytes: Long, val length: Long, val downloading: Boolean) {
        val complete get() = length > 0 && bytes >= length
        val fraction get() = if (length > 0) (bytes.toFloat() / length).coerceIn(0f, 1f) else 0f
    }

    fun trackCache(book: Book, i: Int): TrackCache {
        if (!book.isRemote) return TrackCache(1, 1, false)
        val k = key(book.id, i)
        return try {
            val bytes = cache.getCachedBytes(k, 0, C.LENGTH_UNSET.toLong()).coerceAtLeast(0)
            val len = ContentMetadata.getContentLength(cache.getContentMetadata(k))
            val active = downloads.currentDownloads.any { it.request.id == k && (it.state == Download.STATE_DOWNLOADING || it.state == Download.STATE_QUEUED) }
            TrackCache(bytes, len, active)
        } catch (e: Exception) { TrackCache(0, -1, false) }
    }

    fun bookCachedBytes(book: Book): Long = if (!book.isRemote) 0 else book.tracks.indices.sumOf { trackCache(book, it).bytes }

    fun cachedTracks(book: Book): Int = book.tracks.indices.count { trackCache(book, it).complete }

    // ------------------------------------------------------------------ downloading
    /**
     * Queue files for download. `viaService` keeps the app alive with a notification until they finish (use it for
     * "download the whole book"); without it they download for as long as the app or playback is running (preload).
     */
    fun download(book: Book, tracks: Iterable<Int>, viaService: Boolean) {
        if (!book.isRemote) return
        var added = false
        for (i in tracks) {
            if (i !in book.tracks.indices) continue
            val tc = trackCache(book, i)
            if (tc.complete || tc.downloading) continue
            val k = key(book.id, i)
            val req = DownloadRequest.Builder(k, uri(book.id, i)).setCustomCacheKey(k).build()
            try {
                if (viaService) DownloadService.sendAddDownload(app, DownloadSvc::class.java, req, false) else downloads.addDownload(req)
                added = true
            } catch (e: Exception) {
                try { downloads.addDownload(req); added = true } catch (e2: Exception) { }
            }
        }
        if (added) { downloads.resumeDownloads(); version.value++ }
    }

    /** Preload: make sure the next files after `track` are on the phone before they are needed. */
    fun preloadAhead(book: Book, track: Int) {
        val n = Store.preloadTracks
        if (n > 0 && book.isRemote) download(book, (track + 1)..(track + n), viaService = false)
    }

    fun removeDownloads(book: Book, tracks: Iterable<Int> = book.tracks.indices) {
        if (!book.isRemote) return
        val keys = tracks.map { key(book.id, it) }
        keys.forEach { try { downloads.removeDownload(it) } catch (e: Exception) { } }
        Thread {
            keys.forEach { try { cache.removeResource(it) } catch (e: Exception) { } }
            version.value++
        }.start()
    }
}

/** Keeps whole-book downloads running in the background, with a progress notification. */
class DownloadSvc : DownloadService(7001, DEFAULT_FOREGROUND_NOTIFICATION_UPDATE_INTERVAL, "downloads", R.string.ch_downloads, R.string.ch_downloads_desc) {
    override fun getDownloadManager(): DownloadManager { Store.init(applicationContext); Media.init(applicationContext); return Media.downloads }
    override fun getScheduler(): Scheduler? = null
    override fun getForegroundNotification(downloads: MutableList<Download>, notMetRequirements: Int): Notification =
        DownloadNotificationHelper(this, "downloads").buildProgressNotification(this, R.drawable.ic_download, null, null, downloads, notMetRequirements)
}
