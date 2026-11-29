package io.github.blindone0.audiobook

import android.content.Context
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.text.Html
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONTokener
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Where books come from. Each importer turns an address into a Book (list of audio files + what is known about them):
 *  - a web page with an embedded player playlist (e.g. a book page on knigavuhe), or any page that links audio files
 *  - a direct audio link, an .m3u / .pls playlist, or a podcast RSS feed
 *  - a folder on the phone
 */
object Sources {
    const val UA = "Mozilla/5.0 (Linux; Android 16; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36"
    private val AUDIO_EXT = Regex("""\.(mp3|m4a|m4b|ogg|oga|opus|aac|flac|wav)$""", RegexOption.IGNORE_CASE)
    private val AUDIO_LINK = Regex("""https?:\\?/\\?/[^"'\s<>\\]+(?:\\?/[^"'\s<>\\]+)*\.(?:mp3|m4a|m4b|ogg|opus|aac|flac)(?:\?[^"'\s<>\\]*)?""", RegexOption.IGNORE_CASE)

    class Fetched(val url: String, val contentType: String, val text: String)

    fun idFor(source: String): String =
        "b" + MessageDigest.getInstance("SHA-1").digest(source.toByteArray()).joinToString("") { "%02x".format(it) }.take(12)

    // ------------------------------------------------------------------ import from an address
    suspend fun importFromUrl(ctx: Context, raw: String, progress: (String) -> Unit = {}): Book = withContext(Dispatchers.IO) {
        val url = cleanUrl(raw)
        progress("Opening $url")
        val book = load(url) ?: throw IOException("No audio found at this address")
        book.addedAt = System.currentTimeMillis()
        Profiles.apply(ctx, book)
        book.recompute()
        book
    }

    /** Real audio, as opposed to playlists, which many servers also label audio/… */
    private fun isAudioType(contentType: String): Boolean {
        val ct = contentType.lowercase()
        return ct.startsWith("audio/") && !ct.contains("mpegurl") && !ct.contains("scpls")
    }

    /** First http(s) link in a piece of shared text. */
    fun cleanUrl(raw: String): String {
        val t = raw.trim()
        val m = Regex("""https?://\S+""").find(t)?.value ?: t
        return if (m.startsWith("http")) m else "https://$m"
    }

    /** Fetch the address and work out what it is. Returns null if nothing playable was found. */
    private fun load(url: String): Book? {
        if (AUDIO_EXT.containsMatchIn(url.substringBefore('?'))) return singleFile(url)
        val f = fetch(url)
        if (isAudioType(f.contentType)) return singleFile(url)
        val head = f.text.take(2000).trimStart()
        return when {
            head.startsWith("#EXTM3U") || url.substringBefore('?').endsWith(".m3u", true) || url.substringBefore('?').endsWith(".m3u8", true) -> fromM3u(f)
            head.startsWith("[playlist]", true) -> fromPls(f)
            head.contains("<rss", true) || head.contains("<feed", true) -> fromRss(f)
            else -> fromEmbeddedPlaylist(f) ?: fromAudioLinks(f)
        }
    }

    /** Re-read the track links of a web book (they expire after a few days). Blocking. Returns true if updated. */
    fun refresh(book: Book): Boolean {
        if (book.sourceType != "web") return false
        return try {
            val fresh = fromEmbeddedPlaylist(fetch(book.sourceUrl)) ?: return false
            if (fresh.tracks.size != book.tracks.size) return false
            for (i in book.tracks.indices) book.tracks[i].url = fresh.tracks[i].url
            book.refreshedAt = fresh.refreshedAt
            book.expiresAt = fresh.expiresAt
            Store.saveBooks()
            true
        } catch (e: Exception) { false }
    }

    // ------------------------------------------------------------------ page with a player playlist
    /**
     * Pages whose player is created from a JSON list in the page source, like
     *   BookPlayer(123, [{"title": "...", "url": "https://.../01.mp3", "duration": 1187, ...}, ...], ...)
     * Finds the first JSON array of objects that have a "url" pointing at audio.
     */
    private fun fromEmbeddedPlaylist(f: Fetched): Book? {
        val html = f.text
        var from = 0
        while (true) {
            val i = html.indexOf("[{", from)
            if (i < 0) return null
            from = i + 2
            val near = html.substring(i, minOf(html.length, i + 600))
            if (!near.contains("\"url\"") && !near.contains("\"file\"") && !near.contains("\"src\"")) continue
            val arr = try { JSONTokener(html.substring(i)).nextValue() as? JSONArray } catch (e: Exception) { null } ?: continue
            val tracks = mutableListOf<Track>()
            var refreshIn = 0L
            var author = ""; var reader = ""; var title = ""; var cover = ""
            for (k in 0 until arr.length()) {
                val o = arr.optJSONObject(k) ?: continue
                val u = listOf("url", "file", "src").map { o.optString(it) }.firstOrNull { it.startsWith("http") } ?: continue
                if (!AUDIO_EXT.containsMatchIn(u.substringBefore('?'))) continue
                val durMs = when {
                    o.has("duration_float") -> (o.optDouble("duration_float", 0.0) * 1000).toLong()
                    o.has("duration") -> (o.optDouble("duration", 0.0) * 1000).toLong()
                    else -> 0L
                }
                tracks.add(Track(u, o.optString("title").ifBlank { fileTitle(u) }, durMs))
                o.optJSONObject("player_data")?.let { p ->
                    if (title.isEmpty()) title = p.optString("title")
                    if (author.isEmpty()) author = p.optString("authors").replace(",", ", ")
                    if (reader.isEmpty()) reader = p.optString("readers").replace(",", ", ")
                    if (cover.isEmpty()) cover = p.optString("cover")
                    if (refreshIn == 0L && p.optBoolean("url_refresh")) refreshIn = p.optLong("url_refresh_in")
                }
            }
            if (tracks.isEmpty()) continue
            if (title.isEmpty()) title = pageTitle(html)
            if (cover.isEmpty()) cover = meta(html, "og:image")
            val now = System.currentTimeMillis()
            return Book(idFor(f.url), title, author, reader, cover, "web", f.url, tracks, emptyList(),
                refreshedAt = now, expiresAt = if (refreshIn > 0) now + refreshIn * 1000 else 0)
        }
    }

    // ------------------------------------------------------------------ any page that links audio files
    private fun fromAudioLinks(f: Fetched): Book? {
        val found = ArrayList<Pair<Int, String>>()        // (where on the page, link)
        AUDIO_LINK.findAll(f.text).forEach { found.add(it.range.first to it.value.replace("\\/", "/")) }
        Regex("""(?:href|src)\s*=\s*["']([^"']+\.(?:mp3|m4a|m4b|ogg|opus|aac|flac)(?:\?[^"']*)?)["']""", RegexOption.IGNORE_CASE)
            .findAll(f.text).forEach { found.add(it.groups[1]!!.range.first to resolve(f.url, unescape(it.groupValues[1]))) }
        val seen = LinkedHashSet<String>()
        found.sortedBy { it.first }.forEach { seen.add(it.second) }
        if (seen.isEmpty()) return null
        val tracks = seen.map { Track(it, fileTitle(it), 0) }.toMutableList()
        return Book(idFor(f.url), pageTitle(f.text), "", "", meta(f.text, "og:image"), "list", f.url, tracks, emptyList(), refreshedAt = System.currentTimeMillis())
    }

    // ------------------------------------------------------------------ playlists, feeds, single files
    private fun singleFile(url: String) =
        Book(idFor(url), fileTitle(url), "", "", "", "list", url, mutableListOf(Track(url, fileTitle(url), 0)), emptyList(), refreshedAt = System.currentTimeMillis())

    private fun fromM3u(f: Fetched): Book? {
        val tracks = mutableListOf<Track>()
        var title = ""; var dur = 0L
        for (line in f.text.lines().map { it.trim() }) {
            when {
                line.startsWith("#EXTINF:") -> {
                    dur = (line.substringAfter(':').substringBefore(',').toDoubleOrNull() ?: 0.0).let { if (it > 0) (it * 1000).toLong() else 0 }
                    title = line.substringAfter(',', "")
                }
                line.isEmpty() || line.startsWith("#") -> {}
                else -> { val u = resolve(f.url, line); tracks.add(Track(u, title.ifBlank { fileTitle(u) }, dur)); title = ""; dur = 0 }
            }
        }
        if (tracks.isEmpty()) return null
        return Book(idFor(f.url), fileTitle(f.url), "", "", "", "list", f.url, tracks, emptyList(), refreshedAt = System.currentTimeMillis())
    }

    private fun fromPls(f: Fetched): Book? {
        val files = sortedMapOf<Int, String>(); val titles = HashMap<Int, String>()
        for (line in f.text.lines()) {
            Regex("""^File(\d+)=(.+)$""", RegexOption.IGNORE_CASE).find(line.trim())?.let { files[it.groupValues[1].toInt()] = resolve(f.url, it.groupValues[2].trim()) }
            Regex("""^Title(\d+)=(.+)$""", RegexOption.IGNORE_CASE).find(line.trim())?.let { titles[it.groupValues[1].toInt()] = it.groupValues[2].trim() }
        }
        if (files.isEmpty()) return null
        val tracks = files.map { (n, u) -> Track(u, titles[n] ?: fileTitle(u), 0) }.toMutableList()
        return Book(idFor(f.url), fileTitle(f.url), "", "", "", "list", f.url, tracks, emptyList(), refreshedAt = System.currentTimeMillis())
    }

    private fun fromRss(f: Fetched): Book? {
        val x = f.text
        fun tag(block: String, name: String): String =
            Regex("<$name(?:\\s[^>]*)?>\\s*(?:<!\\[CDATA\\[)?([\\s\\S]*?)(?:\\]\\]>)?\\s*</$name>", RegexOption.IGNORE_CASE).find(block)?.groupValues?.get(1)?.let { unescape(it).trim() } ?: ""
        val channel = x.substringBefore("<item", x)
        val items = Regex("<item[\\s>][\\s\\S]*?</item>", RegexOption.IGNORE_CASE).findAll(x).map { it.value }.toList()
        val tracks = mutableListOf<Track>()
        for (it in items) {
            val u = Regex("""<enclosure[^>]*\surl\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE).find(it)?.groupValues?.get(1)?.let { unescape(it) } ?: continue
            tracks.add(Track(resolve(f.url, u), tag(it, "title").ifBlank { fileTitle(u) }, parseDuration(tag(it, "itunes:duration"))))
        }
        if (tracks.isEmpty()) return null
        // feeds list the newest episode first; a book should start with the oldest
        tracks.reverse()
        val cover = Regex("""<itunes:image[^>]*href\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE).find(channel)?.groupValues?.get(1) ?: ""
        return Book(idFor(f.url), tag(channel, "title").ifBlank { fileTitle(f.url) }, tag(channel, "itunes:author"), "", cover, "list", f.url, tracks, emptyList(),
            refreshedAt = System.currentTimeMillis())
    }

    private fun parseDuration(s: String): Long {
        if (s.isBlank()) return 0
        val p = s.trim().split(":").mapNotNull { it.toDoubleOrNull() }
        if (p.isEmpty()) return 0
        var sec = 0.0
        for (v in p) sec = sec * 60 + v
        return (sec * 1000).toLong()
    }

    // ------------------------------------------------------------------ a folder on the phone
    suspend fun importFromFolder(ctx: Context, tree: Uri, progress: (String) -> Unit = {}): Book = withContext(Dispatchers.IO) {
        try { ctx.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (e: Exception) { }
        val root = DocumentFile.fromTreeUri(ctx, tree) ?: throw IOException("Cannot open this folder")
        val files = mutableListOf<DocumentFile>()
        fun walk(d: DocumentFile, depth: Int) {
            for (c in d.listFiles()) {
                if (c.isDirectory && depth < 3) walk(c, depth + 1)
                else if (c.isFile && (c.type?.startsWith("audio/") == true || AUDIO_EXT.containsMatchIn(c.name ?: ""))) files.add(c)
            }
        }
        walk(root, 0)
        if (files.isEmpty()) throw IOException("No audio files in this folder")
        files.sortWith(compareBy(NaturalOrder) { it.uri.lastPathSegment ?: it.name ?: "" })
        val tracks = mutableListOf<Track>()
        var author = ""; var album = ""
        val mmr = MediaMetadataRetriever()
        for ((i, f) in files.withIndex()) {
            progress("Reading file ${i + 1} of ${files.size}")
            var dur = 0L; var title = ""
            try {
                mmr.setDataSource(ctx, f.uri)
                dur = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0
                title = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE) ?: ""
                if (album.isEmpty()) album = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM) ?: ""
                if (author.isEmpty()) author = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST) ?: ""
            } catch (e: Exception) { }
            // tags in old recordings are often in a broken encoding: prefer the file name unless the tag is plain text
            val name = (f.name ?: "").replace(AUDIO_EXT, "")
            tracks.add(Track(f.uri.toString(), if (title.isNotBlank() && title.none { it in '\u0080'..'ÿ' }) title else name, dur))
        }
        try { mmr.release() } catch (e: Exception) { }
        val name = root.name ?: "Audiobook"
        val book = Book(idFor(tree.toString()), if (album.isNotBlank() && album.none { it in '\u0080'..'ÿ' }) album else name,
            if (author.none { it in '\u0080'..'ÿ' }) author else "", "", "", "folder", tree.toString(), tracks, emptyList(),
            refreshedAt = System.currentTimeMillis(), addedAt = System.currentTimeMillis())
        Profiles.apply(ctx, book)
        book.recompute()
        book
    }

    /** "2.mp3" before "10.mp3". */
    private object NaturalOrder : Comparator<String> {
        private val chunk = Regex("""\d+|\D+""")
        override fun compare(a: String, b: String): Int {
            val x = chunk.findAll(a.lowercase()).map { it.value }.toList()
            val y = chunk.findAll(b.lowercase()).map { it.value }.toList()
            for (i in 0 until minOf(x.size, y.size)) {
                val p = x[i]; val q = y[i]
                val c = if (p[0].isDigit() && q[0].isDigit()) p.toBigInteger().compareTo(q.toBigInteger()) else p.compareTo(q)
                if (c != 0) return c
            }
            return x.size - y.size
        }
    }

    // ------------------------------------------------------------------ helpers
    fun fetch(address: String, maxBytes: Int = 6_000_000): Fetched {
        var url = address
        repeat(6) {
            val c = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15000; readTimeout = 20000; instanceFollowRedirects = true
                setRequestProperty("User-Agent", UA)
                setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                setRequestProperty("Accept-Language", "ru,en;q=0.8")
            }
            try {
                val code = c.responseCode
                if (code in 300..399) { url = resolve(url, c.getHeaderField("Location") ?: throw IOException("Bad redirect")); return@repeat }
                if (code !in 200..299) throw IOException("The site answered with error $code")
                val ct = c.contentType ?: ""
                if (isAudioType(ct)) return Fetched(url, ct, "")
                val charset = Regex("charset=([\\w-]+)", RegexOption.IGNORE_CASE).find(ct)?.groupValues?.get(1) ?: "UTF-8"
                val bytes = c.inputStream.use { ins ->
                    val out = java.io.ByteArrayOutputStream(); val buf = ByteArray(64 * 1024)
                    while (out.size() < maxBytes) { val n = ins.read(buf); if (n < 0) break; out.write(buf, 0, n) }
                    out.toByteArray()
                }
                return Fetched(url, ct, try { String(bytes, charset(charset)) } catch (e: Exception) { String(bytes) })
            } finally { c.disconnect() }
        }
        throw IOException("Too many redirects")
    }

    private fun resolve(base: String, link: String): String = try { URL(URL(base), link).toString() } catch (e: Exception) { link }

    private fun unescape(s: String): String = Html.fromHtml(s, Html.FROM_HTML_MODE_LEGACY).toString()

    private fun meta(html: String, prop: String): String =
        Regex("""<meta[^>]+(?:property|name)\s*=\s*["']${Regex.escape(prop)}["'][^>]*content\s*=\s*["']([^"']*)["']""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.get(1)?.let { unescape(it) } ?: ""

    private fun pageTitle(html: String): String {
        val t = meta(html, "og:title").ifBlank { Regex("<title[^>]*>([\\s\\S]*?)</title>", RegexOption.IGNORE_CASE).find(html)?.groupValues?.get(1)?.let { unescape(it) } ?: "" }
        return t.replace(Regex("\\s+"), " ").trim().ifBlank { "Audiobook" }
    }

    private fun fileTitle(url: String): String =
        try { java.net.URLDecoder.decode(url.substringBefore('?').trimEnd('/').substringAfterLast('/'), "UTF-8").replace(AUDIO_EXT, "").replace('_', ' ') } catch (e: Exception) { url }
}
