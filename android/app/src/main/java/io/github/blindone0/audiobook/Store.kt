package io.github.blindone0.audiobook

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/** The library (books.json), per-book listening state (state-<id>.json) and settings. All on internal storage. */
object Store {
    private lateinit var dir: File
    private lateinit var prefs: android.content.SharedPreferences
    lateinit var app: Context; private set

    /** The library; a new list instance is published on every change so the UI redraws. */
    val books = MutableStateFlow<List<Book>>(emptyList())

    @Synchronized
    fun init(ctx: Context) {
        if (::dir.isInitialized) return
        app = ctx.applicationContext
        dir = app.filesDir
        prefs = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
        books.value = readBooks()
    }

    // ---- settings
    /** How many files after the current one are downloaded ahead while listening. */
    var preloadTracks: Int
        get() = prefs.getInt("preloadTracks", 2)
        set(v) = prefs.edit().putInt("preloadTracks", v.coerceIn(0, 20)).apply()
    var wifiOnly: Boolean
        get() = prefs.getBoolean("wifiOnly", false)
        set(v) = prefs.edit().putBoolean("wifiOnly", v).apply()
    var lastBookId: String
        get() = prefs.getString("lastBook", "") ?: ""
        set(v) = prefs.edit().putString("lastBook", v).apply()

    // ---- library
    fun book(id: String): Book? = books.value.firstOrNull { it.id == id }

    private fun readBooks(): List<Book> {
        val text = readText(File(dir, "books.json")) ?: readText(File(dir, "books.json.bak")) ?: return emptyList()
        return try {
            val a = JSONArray(text)
            List(a.length()) { Book.fromJson(a.getJSONObject(it)) }
        } catch (e: Exception) { emptyList() }
    }

    @Synchronized
    fun saveBooks() {
        val a = JSONArray()
        books.value.forEach { a.put(it.toJson()) }
        writeAtomic(File(dir, "books.json"), a.toString(), durable = true)
        books.value = books.value.toList()
    }

    @Synchronized
    fun putBook(b: Book) {
        books.value = books.value.filter { it.id != b.id } + b
        saveBooks()
    }

    @Synchronized
    fun removeBook(id: String) {
        books.value = books.value.filter { it.id != id }
        saveBooks()
        File(dir, "state-$id.json").delete()
        File(dir, "state-$id.json.bak").delete()
        File(dir, "phrases-$id.json").delete()
    }

    // ---- listening state
    fun loadState(id: String): BookState {
        val f = File(dir, "state-$id.json")
        val text = readText(f) ?: readText(File(dir, "state-$id.json.bak"))
        val st = try { if (text != null) BookState.fromJson(JSONObject(text)) else BookState() } catch (e: Exception) { BookState() }
        // one-generation backup of the previous session
        try { if (f.exists()) f.copyTo(File(dir, "state-$id.json.bak"), overwrite = true) } catch (e: Exception) { }
        return st
    }

    fun saveState(id: String, st: BookState, durable: Boolean) {
        st.updated = System.currentTimeMillis()
        if (st.events.size > 400) st.events.subList(0, st.events.size - 400).clear()
        writeAtomic(File(dir, "state-$id.json"), st.toJson().toString(), durable)
    }

    /** Small summary for the library list without loading the player. */
    fun peekState(id: String): BookState? =
        try { readText(File(dir, "state-$id.json"))?.let { BookState.fromJson(JSONObject(it)) } } catch (e: Exception) { null }

    // ---- sentence starts computed on this phone
    fun phrasesFile(id: String) = File(dir, "phrases-$id.json")

    // ---- helpers
    private fun readText(f: File): String? = try { if (f.exists() && f.length() > 0) f.readText() else null } catch (e: Exception) { null }

    /** Write to a temp file, flush to disk, then rename: a crash never leaves a half-written file. */
    @Synchronized
    fun writeAtomic(f: File, text: String, durable: Boolean) {
        val tmp = File(f.parentFile, f.name + ".tmp")
        FileOutputStream(tmp).use { out ->
            out.write(text.toByteArray())
            out.flush()
            if (durable) out.fd.sync()
        }
        if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
    }
}

/**
 * Sentence starts: for each file, the moments where the narrator resumes speaking after a pause.
 * Used to resume at the start of the sentence and for "repeat sentence".
 * Stored per track as a flat array [onsetMs, pauseLenMs, onsetMs, pauseLenMs, ...].
 */
class PhraseMap(private val perTrack: Array<LongArray?>) {
    fun has(track: Int) = perTrack.getOrNull(track)?.isNotEmpty() == true

    /** True once this file has been looked at, even if no pauses were found in it. */
    fun scanned(track: Int) = perTrack.getOrNull(track) != null

    /** Start of the sentence around `ms - leadMs`, never more than `windowMs` back; -1 if this file has no data. */
    fun sentenceStart(track: Int, ms: Long, leadMs: Long = 1500, windowMs: Long = 20000): Long {
        val a = perTrack.getOrNull(track) ?: return -1
        if (a.isEmpty()) return -1
        val target = ms - leadMs
        if (target <= 300) return 0L.coerceAtLeast(target)
        var any = -1L; var good = -1L
        var i = 0
        while (i + 1 < a.size) {
            val onset = a[i]
            if (onset > target) break
            if (onset >= target - windowMs) { any = onset; if (a[i + 1] >= 600) good = onset }
            i += 2
        }
        val pick = if (good >= 0) good else any
        return if (pick < 0) target else (pick - 120).coerceAtLeast(0)
    }

    /** Next sentence start after `ms`, or -1. */
    fun nextSentence(track: Int, ms: Long): Long {
        val a = perTrack.getOrNull(track) ?: return -1
        var i = 0
        while (i + 1 < a.size) { if (a[i] > ms + 500) return (a[i] - 120).coerceAtLeast(0); i += 2 }
        return -1
    }

    fun set(track: Int, data: LongArray) { if (track in perTrack.indices) perTrack[track] = data }

    fun toJson(): String = JSONArray().apply {
        perTrack.forEach { t -> put(if (t == null) JSONObject.NULL else JSONArray().apply { t.forEach { put(it) } }) }
    }.toString()

    companion object {
        fun empty(tracks: Int) = PhraseMap(arrayOfNulls(tracks))

        fun parse(text: String, tracks: Int): PhraseMap {
            val a = JSONArray(text)
            return PhraseMap(Array(tracks) { i ->
                if (i < a.length() && !a.isNull(i)) a.getJSONArray(i).let { t -> LongArray(t.length()) { t.getLong(it) } } else null
            })
        }

        /** Bundled data for a known book (assets), else what was computed on this phone, else empty. */
        fun load(ctx: Context, book: Book): PhraseMap = try {
            val own = Store.phrasesFile(book.id)
            when {
                book.profile.isNotEmpty() -> parse(ctx.assets.open("phrases_${book.profile}.json").bufferedReader().use { it.readText() }, book.tracks.size)
                own.exists() -> parse(own.readText(), book.tracks.size)
                else -> empty(book.tracks.size)
            }
        } catch (e: Exception) { empty(book.tracks.size) }
    }
}

/** Bundled knowledge about specific recordings: real chapter boundaries and exact file lengths. */
object Profiles {
    private val names = listOf("grad")

    /** If `book` is a known recording, give it the proper chapter map. Returns true if a profile matched. */
    fun apply(ctx: Context, book: Book): Boolean {
        for (n in names) try {
            val p = JSONObject(ctx.assets.open("profile_$n.json").bufferedReader().use { it.readText() })
            if (book.tracks.size != p.getInt("trackCount")) continue
            if (!book.title.lowercase().replace('ё', 'е').contains(p.getString("matchTitle"))) continue
            val d = p.getJSONArray("durationsMs")
            // same recording only if the file lengths agree (where the source told us the lengths)
            var known = 0; var close = 0
            for (i in book.tracks.indices) {
                val have = book.tracks[i].durationMs
                if (have > 0) { known++; if (kotlin.math.abs(have - d.getLong(i)) < 3000) close++ }
            }
            if (known > 0 && close < known * 9 / 10) continue
            for (i in book.tracks.indices) book.tracks[i].durationMs = d.getLong(i)
            val ca = p.getJSONArray("chapters")
            book.chapters = List(ca.length()) { i ->
                ca.getJSONObject(i).let { Chapter(it.optString("part"), it.getString("title"), it.getInt("track"), it.getLong("offsetMs")) }
            }
            book.profile = n
            book.recompute()
            return true
        } catch (e: Exception) { }
        return false
    }
}
