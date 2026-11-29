package io.github.blindone0.audiobook

import org.json.JSONArray
import org.json.JSONObject

/** A position in a book: which file and how far into it. */
data class Pos(val track: Int, val ms: Long)

/** One audio file. `url` is http(s):// for web sources or content:// for files on the phone. */
class Track(var url: String, val title: String, var durationMs: Long)

/** A chapter starts at `offsetMs` inside file `track` (0-based). */
data class Chapter(val part: String, val title: String, val track: Int, val offsetMs: Long)

class Book(
    val id: String,
    var title: String,
    var author: String,
    var reader: String,
    var coverUrl: String,
    /** "web" (a page with an embedded playlist), "list" (direct links / m3u / RSS) or "folder" (on the phone). */
    val sourceType: String,
    val sourceUrl: String,
    val tracks: MutableList<Track>,
    var chapters: List<Chapter>,
    /** When the track links were last read from the source, and when they stop working (0 = never). */
    var refreshedAt: Long = 0,
    var expiresAt: Long = 0,
    /** Name of a bundled profile (chapter map + sentence starts) that matched this book, or "". */
    var profile: String = "",
    var addedAt: Long = 0,
) {
    val isRemote get() = sourceType != "folder"

    /** Start of every track on the book's timeline; tracks with unknown length count as 0. */
    var starts: LongArray = LongArray(0); private set
    var totalMs: Long = 0; private set
    var allDurationsKnown = false; private set

    init { recompute() }

    fun recompute() {
        val s = LongArray(tracks.size)
        var acc = 0L
        for (i in tracks.indices) { s[i] = acc; acc += tracks[i].durationMs.coerceAtLeast(0) }
        starts = s
        totalMs = acc
        allDurationsKnown = tracks.isNotEmpty() && tracks.all { it.durationMs > 0 }
        if (chapters.isEmpty()) chapters = tracks.mapIndexed { i, t -> Chapter("", t.title, i, 0) }
    }

    fun global(p: Pos): Long = starts.getOrElse(p.track) { totalMs } + p.ms

    fun clamp(p: Pos): Pos {
        if (tracks.isEmpty()) return Pos(0, 0)
        val t = p.track.coerceIn(0, tracks.size - 1)
        val d = tracks[t].durationMs
        return Pos(t, if (d > 0) p.ms.coerceIn(0, (d - 300).coerceAtLeast(0)) else p.ms.coerceAtLeast(0))
    }

    /** Move by `deltaMs` along the book, crossing file boundaries where the lengths are known. */
    fun advance(p: Pos, deltaMs: Long): Pos {
        var t = p.track
        var ms = p.ms + deltaMs
        while (ms < 0 && t > 0 && tracks[t - 1].durationMs > 0) { t--; ms += tracks[t].durationMs }
        while (t < tracks.size - 1 && tracks[t].durationMs > 0 && ms >= tracks[t].durationMs) { ms -= tracks[t].durationMs; t++ }
        return clamp(Pos(t, ms))
    }

    fun chapterAt(p: Pos): Int {
        var k = 0
        for (i in chapters.indices) {
            val c = chapters[i]
            if (c.track < p.track || (c.track == p.track && c.offsetMs <= p.ms + 50)) k = i
        }
        return k
    }

    fun chapterStart(i: Int): Pos = chapters[i].let { Pos(it.track, it.offsetMs) }

    /** Milliseconds from `a` to `b` (b after a), or -1 if a file length in between is unknown. */
    fun distance(a: Pos, b: Pos): Long {
        if (b.track < a.track) return -1
        var d = b.ms - a.ms
        for (t in a.track until b.track) {
            val len = tracks[t].durationMs
            if (len <= 0) return -1
            d += len
        }
        return d
    }

    /** Length of chapter `i`, or -1 if unknown. */
    fun chapterLength(i: Int): Long {
        val start = chapterStart(i)
        return if (i + 1 < chapters.size) distance(start, chapterStart(i + 1))
        else {
            val last = tracks.size - 1
            if (last < 0 || tracks[last].durationMs <= 0) -1 else distance(start, Pos(last, tracks[last].durationMs))
        }
    }

    /** Short code for a chapter, e.g. "IV.3" (part IV, chapter 3) or "12" when the book has no parts. */
    fun chapterCode(i: Int): String {
        val c = chapters[i]
        val parts = chapters.map { it.part }.filter { it.isNotEmpty() }.distinct()
        // a chapter outside any part (an introduction) in a book that has parts
        if (c.part.isEmpty()) return if (parts.isEmpty()) (i + 1).toString() else if (i == 0) "Intro" else c.title.take(12)
        val pn = parts.indexOf(c.part)
        val roman = listOf("I", "II", "III", "IV", "V", "VI", "VII", "VIII", "IX", "X", "XI", "XII").getOrElse(pn) { (pn + 1).toString() }
        val inPart = chapters.filter { it.part == c.part }
        return if (inPart.size <= 1) roman else "$roman.${inPart.indexOf(c) + 1}"
    }

    fun label(p: Pos, long: Boolean = false): String {
        val k = chapterAt(p)
        val within = distance(chapterStart(k), p).coerceAtLeast(0)
        return if (long) {
            val c = chapters[k]
            (if (c.part.isNotEmpty()) c.part + " — " else "") + c.title + ", " + fmt(within)
        } else chapterCode(k) + " · " + fmt(within)
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id); put("title", title); put("author", author); put("reader", reader); put("cover", coverUrl)
        put("sourceType", sourceType); put("sourceUrl", sourceUrl)
        put("refreshedAt", refreshedAt); put("expiresAt", expiresAt); put("profile", profile); put("addedAt", addedAt)
        put("tracks", JSONArray().apply { tracks.forEach { put(JSONObject().put("url", it.url).put("title", it.title).put("dur", it.durationMs)) } })
        put("chapters", JSONArray().apply {
            chapters.forEach { put(JSONObject().put("part", it.part).put("title", it.title).put("track", it.track).put("off", it.offsetMs)) }
        })
    }

    companion object {
        fun fromJson(o: JSONObject): Book {
            val ta = o.getJSONArray("tracks")
            val tracks = MutableList(ta.length()) { i -> ta.getJSONObject(i).let { Track(it.getString("url"), it.optString("title"), it.optLong("dur")) } }
            val ca = o.optJSONArray("chapters") ?: JSONArray()
            val chapters = List(ca.length()) { i -> ca.getJSONObject(i).let { Chapter(it.optString("part"), it.optString("title"), it.optInt("track"), it.optLong("off")) } }
            return Book(
                o.getString("id"), o.optString("title"), o.optString("author"), o.optString("reader"), o.optString("cover"),
                o.optString("sourceType", "list"), o.optString("sourceUrl"), tracks, chapters,
                o.optLong("refreshedAt"), o.optLong("expiresAt"), o.optString("profile"), o.optLong("addedAt"),
            )
        }
    }
}

class Bookmark(val id: Long, val track: Int, val ms: Long, val note: String, val at: Long) {
    val pos get() = Pos(track, ms)
}

/**
 * One line of the History tab.
 * kind: "listen" (a stretch you heard), "seek", "chapter", "bookmark", "file", "book", "history" (jumps),
 * "resume" (went back to the sentence start), "sleep", "end".
 */
class Event(
    val kind: String,
    val at: Long,
    var from: Pos,
    var to: Pos,
    var reason: String = "",
    var count: Int = 1,
    var start: Long = 0,
    var last: Long = 0,
) {
    val isJump get() = kind in JUMPS
    companion object { val JUMPS = setOf("seek", "chapter", "bookmark", "file", "book", "history") }
}

/** Everything remembered about listening to one book. */
class BookState(
    var track: Int = 0,
    var ms: Long = 0,
    var speed: Float = 1f,
    var listenedMs: Long = 0,
    val bookmarks: MutableList<Bookmark> = mutableListOf(),
    val events: MutableList<Event> = mutableListOf(),
    var updated: Long = 0,
    /** True while the saved position is one the player or you chose (a sentence start, a chapter, a bookmark) and nothing has been heard since. */
    var fresh: Boolean = false,
) {
    val pos get() = Pos(track, ms)

    fun toJson(): JSONObject = JSONObject().apply {
        put("track", track); put("ms", ms); put("speed", speed.toDouble()); put("listenedMs", listenedMs); put("updated", updated); put("fresh", fresh)
        put("bookmarks", JSONArray().apply {
            bookmarks.forEach { put(JSONObject().put("id", it.id).put("t", it.track).put("p", it.ms).put("note", it.note).put("at", it.at)) }
        })
        put("events", JSONArray().apply {
            events.forEach {
                put(JSONObject().put("k", it.kind).put("at", it.at).put("ft", it.from.track).put("fp", it.from.ms)
                    .put("tt", it.to.track).put("tp", it.to.ms).put("r", it.reason).put("n", it.count).put("s", it.start).put("l", it.last))
            }
        })
    }

    companion object {
        fun fromJson(o: JSONObject): BookState {
            val s = BookState(o.optInt("track"), o.optLong("ms"), o.optDouble("speed", 1.0).toFloat(), o.optLong("listenedMs"), updated = o.optLong("updated"), fresh = o.optBoolean("fresh"))
            o.optJSONArray("bookmarks")?.let { a ->
                for (i in 0 until a.length()) a.getJSONObject(i).let { s.bookmarks.add(Bookmark(it.optLong("id"), it.optInt("t"), it.optLong("p"), it.optString("note"), it.optLong("at"))) }
            }
            o.optJSONArray("events")?.let { a ->
                for (i in 0 until a.length()) a.getJSONObject(i).let {
                    s.events.add(Event(it.optString("k"), it.optLong("at"), Pos(it.optInt("ft"), it.optLong("fp")), Pos(it.optInt("tt"), it.optLong("tp")),
                        it.optString("r"), it.optInt("n", 1), it.optLong("s"), it.optLong("l")))
                }
            }
            return s
        }
    }
}

fun fmt(ms: Long): String {
    if (ms < 0) return "--:--"
    val s = ms / 1000
    val h = s / 3600; val m = s % 3600 / 60; val x = s % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, x) else "%d:%02d".format(m, x)
}

fun fmtLong(ms: Long): String {
    if (ms < 0) return "?"
    val s = ms / 1000
    val h = s / 3600; val m = s % 3600 / 60
    return if (h > 0) "$h h $m min" else "$m min"
}
