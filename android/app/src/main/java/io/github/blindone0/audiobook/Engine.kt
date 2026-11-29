package io.github.blindone0.audiobook

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorsFactory
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.math.abs

/** Snapshot of everything the player screen shows. */
data class Ui(
    val bookId: String = "",
    val title: String = "",
    val author: String = "",
    val playing: Boolean = false,
    val buffering: Boolean = false,
    val pos: Pos = Pos(0, 0),
    val chapter: Int = 0,
    val chapterPosMs: Long = 0,
    val chapterLenMs: Long = -1,
    val bookPosMs: Long = 0,
    val bookTotalMs: Long = 0,
    val speed: Float = 1f,
    val sleepMode: Int = 0,
    val sleepLeftMs: Long = -1,
    val note: String = "",
    val savedAt: Long = 0,
    val lists: Int = 0,
)

/**
 * The player's brain, shared by the screen and the background service.
 *
 * Never miss text: when a book is opened, and when you press play after a pause of more than a minute, playback goes
 * back to the start of the sentence you stopped in. Every rewind, jump and listening stretch is kept in the history,
 * and each jump can be undone. The position is saved every 15 s while playing and at once on pause, on any jump and
 * when the app goes to the background.
 */
object Engine {
    val SPEEDS = floatArrayOf(0.5f, 0.6f, 0.7f, 0.75f, 0.8f, 0.85f, 0.9f, 0.95f, 1f, 1.05f, 1.1f, 1.15f, 1.2f, 1.25f, 1.3f, 1.4f, 1.5f, 1.6f, 1.75f, 2f, 2.25f, 2.5f, 3f)
    /** Minutes; -1 = until the end of the chapter. */
    val SLEEPS = intArrayOf(0, 5, 10, 15, 30, 45, 60, 90, -1)
    private const val SAVE_EVERY_MS = 15_000L
    private const val LONG_PAUSE_MS = 60_000L

    private lateinit var app: Context
    private var ready = false
    private val main = Handler(Looper.getMainLooper())

    lateinit var player: ExoPlayer; private set
    /** What the lock screen, headset buttons and notification talk to: next/previous mean chapters, and play/pause go through our logic. */
    lateinit var sessionPlayer: Player; private set

    var book: Book? = null; private set
    var st: BookState? = null; private set
    private var phrases: PhraseMap? = null

    val ui = MutableStateFlow(Ui())
    private var lists = 0
    private var note = ""
    private var noteUntil = 0L
    private var savedAt = 0L

    private var playStarted: Pair<Pos, Long>? = null
    private var pausedSince = System.currentTimeMillis()
    private var pausing = false
    private var fadeInPending = false
    private var refreshing = false

    private var sleepMode = 0
    private var sleepDeadline = 0L          // elapsedRealtime, 0 = not running
    private var sleepLeft = 0L              // remembered while paused
    private var sleepFading = false
    private var sleepTarget: Pos? = null    // "end of chapter": where that chapter ends, fixed when the timer is set

    @Synchronized
    fun init(ctx: Context) {
        if (ready) return
        app = ctx.applicationContext
        Store.init(app); Media.init(app)
        player = ExoPlayer.Builder(app)
            // constant-bitrate seeking: MP3s without a seek table (common on the web) can still be rewound
            .setMediaSourceFactory(DefaultMediaSourceFactory(Media.playerDataSource, DefaultExtractorsFactory().setConstantBitrateSeekingEnabled(true)))
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build(), true)
            .setHandleAudioBecomingNoisy(true)          // pause when headphones are unplugged
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .setSeekBackIncrementMs(15_000).setSeekForwardIncrementMs(30_000)
            .build()
        player.addListener(listener)
        sessionPlayer = object : ForwardingPlayer(player) {
            override fun getAvailableCommands(): Player.Commands =
                super.getAvailableCommands().buildUpon().add(Player.COMMAND_SEEK_TO_NEXT).add(Player.COMMAND_SEEK_TO_PREVIOUS)
                    .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM).add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM).build()
            override fun isCommandAvailable(command: Int): Boolean = availableCommands.contains(command)
            override fun play() = Engine.play()
            override fun pause() = Engine.pause()
            override fun setPlayWhenReady(playWhenReady: Boolean) { if (playWhenReady) Engine.play() else Engine.pause() }
            override fun seekToNext() = chapterJump(1, "media button")
            override fun seekToNextMediaItem() = chapterJump(1, "media button")
            override fun seekToPrevious() = chapterJump(-1, "media button")
            override fun seekToPreviousMediaItem() = chapterJump(-1, "media button")
            override fun seekBack() = skip(-15_000, "media button")
            override fun seekForward() = skip(30_000, "media button")
        }
        ready = true
    }

    // ------------------------------------------------------------------ opening a book
    fun open(bookId: String, autoplay: Boolean = false) {
        val b = Store.book(bookId) ?: return
        if (book?.id == bookId) { if (autoplay) play(); publish(); return }
        saveNow(true)
        player.pause()
        player.stop()
        book = b
        val s = Store.loadState(bookId)
        st = s
        phrases = PhraseMap.load(app, b)
        Store.lastBookId = bookId
        val cover = b.coverUrl.takeIf { it.startsWith("http") }?.let { Uri.parse(it) }
        val items = b.tracks.indices.map { i ->
            val k = b.chapterAt(Pos(i, 0))
            MediaItem.Builder().setMediaId(Media.key(b.id, i))
                .setUri(if (b.isRemote) Media.uri(b.id, i) else Uri.parse(b.tracks[i].url))
                .apply { if (b.isRemote) setCustomCacheKey(Media.key(b.id, i)) }
                .setMediaMetadata(MediaMetadata.Builder().setTitle(b.chapters[k].title.ifBlank { b.tracks[i].title })
                    .setArtist(b.author.ifBlank { b.title }).setAlbumTitle(b.title).setArtworkUri(cover).build())
                .build()
        }
        var start = b.clamp(s.pos)
        if (!s.fresh && (start.track > 0 || start.ms > 2000)) {
            val at = sentenceStart(start)
            addEvent("resume", start, at)
            say("Resumed at the start of the sentence, ${fmt(b.distance(at, start).coerceAtLeast(0))} before where you stopped.", 15_000)
            start = at
        }
        s.track = start.track; s.ms = start.ms
        s.fresh = true
        player.setMediaItems(items, start.track, start.ms)
        player.setPlaybackSpeed(s.speed)
        player.volume = 1f
        player.prepare()
        pausedSince = System.currentTimeMillis()
        Media.preloadAhead(b, start.track)
        publish()
        if (autoplay) play()
    }

    /** Stop and forget the open book (used when it is removed from the library). */
    fun close() {
        if (!ready) return
        player.stop(); player.clearMediaItems()
        book = null; st = null; phrases = null
        publish()
    }

    // ------------------------------------------------------------------ position
    fun pos(): Pos = if (player.mediaItemCount == 0) (st?.pos ?: Pos(0, 0)) else Pos(player.currentMediaItemIndex, player.currentPosition.coerceAtLeast(0))

    private fun sentenceStart(p: Pos): Pos {
        val b = book ?: return p
        val ms = phrases?.sentenceStart(p.track, p.ms) ?: -1
        // no sentence data for this file: step back a few seconds instead
        return if (ms >= 0) Pos(p.track, ms) else b.advance(p, -4000)
    }

    // ------------------------------------------------------------------ transport
    fun toggle() { if (player.playWhenReady && player.playbackState != Player.STATE_ENDED) pause() else play() }

    fun play() {
        val b = book ?: return
        if (player.isPlaying || pausing) return
        try { app.startService(Intent(app, PlaybackService::class.java)) } catch (e: Exception) { }
        if (player.playbackState == Player.STATE_IDLE) player.prepare()
        if (System.currentTimeMillis() - pausedSince > LONG_PAUSE_MS) {      // back after a while: restart the sentence
            val p = pos(); val s = sentenceStart(p)
            if (b.distance(s, p) > 300) { addEvent("resume", p, s); player.seekTo(s.track, s.ms) }
        }
        player.volume = 0f                    // fade in, so the sound never starts mid-wave at full level
        fadeInPending = true
        player.play()
    }

    fun pause(reason: String = "pause") {
        if (book == null || pausing || !player.playWhenReady) return
        if (reason != "pause") { finishListening(); pos().let { addEvent(reason, it, it) } }
        if (player.isPlaying && reason == "pause") {
            pausing = true
            ramp(player.volume, 0f, 5) { pausing = false; player.pause() }
        } else player.pause()
    }

    private var rampToken = 0
    private fun ramp(from: Float, to: Float, steps: Int, done: (() -> Unit)? = null) {
        val token = ++rampToken
        var i = 0
        val r = object : Runnable {
            override fun run() {
                if (token != rampToken) return
                i++
                player.volume = (from + (to - from) * i / steps).coerceIn(0f, 1f)
                if (i >= steps) done?.invoke() else main.postDelayed(this, 12)
            }
        }
        main.postDelayed(r, 12)
    }

    fun seek(target: Pos, kind: String, reason: String = "", record: Boolean = true) {
        val b = book ?: return
        val s = st ?: return
        val t = b.clamp(target)
        val from = pos()
        val wasPlaying = player.isPlaying
        if (wasPlaying) finishListening()                 // close the listening stretch before logging the jump
        if (record && (from.track != t.track || abs(from.ms - t.ms) > 500)) addEvent(kind, from, t, reason)
        if (wasPlaying) playStarted = t to System.currentTimeMillis()
        player.seekTo(t.track, t.ms)
        s.track = t.track; s.ms = t.ms
        s.fresh = !wasPlaying
        if (sleepMode == -1) sleepTarget = chapterEnd(t)
        armSleep()
        saveSoon()
        Media.preloadAhead(b, t.track)
        publish()
    }

    fun skip(deltaMs: Long, reason: String = "") {
        val b = book ?: return
        seek(b.advance(pos(), deltaMs), "seek", reason.ifBlank { (if (deltaMs < 0) "−" else "+") + abs(deltaMs / 1000) + " s" })
    }

    fun chapterJump(dir: Int, reason: String = "") {
        val b = book ?: return
        val p = pos()
        var k = b.chapterAt(p)
        if (dir < 0) {
            val into = b.distance(b.chapterStart(k), p)
            if (!(into > 4000 || k == 0)) k--
        } else {
            k++
            if (k >= b.chapters.size) return
        }
        seek(b.chapterStart(k), "chapter", reason)
    }

    /** Hear the last sentence again; press again to go one more back. */
    fun repeatSentence() {
        val b = book ?: return
        val p = pos()
        val ph = phrases
        var s = ph?.sentenceStart(p.track, p.ms, leadMs = 400) ?: -1
        if (s < 0) { seek(b.advance(p, -7000), "seek", "sentence back"); return }
        if (p.ms - s < 1600) s = ph!!.sentenceStart(p.track, s, leadMs = 400).let { if (it < 0) s else it }
        seek(Pos(p.track, s), "seek", "sentence back")
    }

    /** Return to where you were before the last jump. */
    fun undo() {
        val e = st?.events?.lastOrNull { it.isJump } ?: return
        seek(e.from, "history", "undo")
    }

    fun seekInChapter(fraction: Float) {
        val b = book ?: return
        val k = b.chapterAt(pos())
        val len = b.chapterLength(k)
        if (len > 0) seek(b.advance(b.chapterStart(k), (len * fraction.coerceIn(0f, 1f)).toLong()), "seek", "slider")
    }

    fun seekInBook(fraction: Float) {
        val b = book ?: return
        if (b.allDurationsKnown) seek(b.advance(Pos(0, 0), (b.totalMs * fraction.coerceIn(0f, 1f)).toLong()), "book")
    }

    fun setSpeed(v: Float) {
        val s = st ?: return
        s.speed = v
        player.setPlaybackSpeed(v)
        armSleep(); saveSoon(); publish()
    }

    // ------------------------------------------------------------------ bookmarks
    fun addBookmark(noteText: String) {
        val b = book ?: return
        val s = st ?: return
        val p = pos()
        s.bookmarks.add(Bookmark(System.currentTimeMillis(), p.track, p.ms, noteText.trim(), System.currentTimeMillis()))
        s.bookmarks.sortWith(compareBy({ it.track }, { it.ms }))
        lists++
        say("Bookmark added at ${b.label(p)}")
        saveSoon(); publish()
    }

    fun deleteBookmark(id: Long) {
        st?.bookmarks?.removeAll { it.id == id }
        lists++; saveSoon(); publish()
    }

    // ------------------------------------------------------------------ history
    private fun addEvent(kind: String, from: Pos, to: Pos, reason: String = "", start: Long = 0) {
        val s = st ?: return
        val now = System.currentTimeMillis()
        val last = s.events.lastOrNull()
        if (kind == "seek" && last != null && last.kind == "seek" && last.reason == reason && now - (if (last.last > 0) last.last else last.at) < 4000) {
            last.to = to; last.last = now; last.count++          // repeated presses of the same button -> one entry
        } else s.events.add(Event(kind, now, from, to, reason, start = start))
        lists++
    }

    private fun finishListening() {
        val (from, t0) = playStarted ?: return
        playStarted = null
        val b = book ?: return
        val s = st ?: return
        val to = pos()
        val dt = System.currentTimeMillis() - t0
        s.listenedMs += dt
        val heard = b.distance(from, to)
        if (dt >= 3000 && (heard > 0 || heard == -1L && (to.track > from.track || to.ms > from.ms))) addEvent("listen", from, to, start = t0)
    }

    // ------------------------------------------------------------------ saving
    fun saveNow(durable: Boolean) {
        val b = book ?: return
        val s = st ?: return
        if (player.mediaItemCount > 0) pos().let { s.track = it.track; s.ms = it.ms }
        try { Store.saveState(b.id, s, durable); savedAt = System.currentTimeMillis() } catch (e: Exception) { say("Could not save the position: ${e.message}") }
    }

    private val saveOnce = Runnable { saveNow(!player.isPlaying); publish() }
    private fun saveSoon() { main.removeCallbacks(saveOnce); main.postDelayed(saveOnce, 800) }

    private val saveLoop = object : Runnable {
        override fun run() { saveNow(false); if (player.isPlaying) main.postDelayed(this, SAVE_EVERY_MS) }
    }

    // ------------------------------------------------------------------ sleep timer
    /** Where the chapter containing `p` ends: the start of the next chapter, or the end of the book. */
    private fun chapterEnd(p: Pos): Pos? {
        val b = book ?: return null
        val k = b.chapterAt(p)
        if (k + 1 < b.chapters.size) return b.chapterStart(k + 1)
        val last = b.tracks.size - 1
        return if (last >= 0 && b.tracks[last].durationMs > 0) Pos(last, b.tracks[last].durationMs) else null
    }

    fun setSleep(mode: Int) {
        sleepMode = mode; sleepLeft = 0; sleepDeadline = 0; sleepFading = false
        sleepTarget = if (mode == -1) chapterEnd(pos()) else null
        main.removeCallbacks(sleepTick)
        if (player.volume < 1f && !fadeInPending) player.volume = 1f
        if (mode != 0 && player.isPlaying) armSleep()
        publish()
    }

    private fun sleepRemaining(): Long {
        val b = book ?: return -1
        return if (sleepMode == -1) {
            val p = pos(); val t = sleepTarget ?: return -1
            if (p.track > t.track || (p.track == t.track && p.ms >= t.ms)) 0     // reached (or passed) the chapter end
            else b.distance(p, t).let { if (it < 0) -1 else (it / player.playbackParameters.speed).toLong() }
        } else if (sleepDeadline > 0) (sleepDeadline - SystemClock.elapsedRealtime()).coerceAtLeast(0) else if (sleepLeft > 0) sleepLeft else sleepMode * 60_000L
    }

    private fun armSleep() {
        main.removeCallbacks(sleepTick)
        if (sleepMode == 0 || !player.isPlaying) return
        if (sleepMode > 0 && sleepDeadline == 0L) sleepDeadline = SystemClock.elapsedRealtime() + (if (sleepLeft > 0) sleepLeft else sleepMode * 60_000L)
        val left = sleepRemaining()
        if (left < 0) return
        main.postDelayed(sleepTick, (left - 10_000).coerceAtLeast(0))
    }

    private val sleepTick = object : Runnable {
        override fun run() {
            if (sleepMode == 0 || !player.isPlaying) return
            val left = sleepRemaining()
            if (left < 0) return                              // unknown chapter length: cannot time it
            if (left > 10_500) {
                if (sleepFading) { sleepFading = false; player.volume = 1f }
                main.postDelayed(this, left - 10_000); return
            }
            if (left > 0) {                                   // last 10 seconds: fade out
                sleepFading = true
                player.volume = (left / 10_000f).coerceIn(0f, 1f)
                main.postDelayed(this, minOf(400L, left))     // land on the end itself, not up to 0.4 s after it
                return
            }
            val b = book
            val target = sleepTarget
            sleepMode = 0; sleepDeadline = 0; sleepLeft = 0; sleepFading = false; sleepTarget = null
            pause("sleep")
            // "end of chapter": park exactly on the start of the next chapter, so nothing of it has been heard
            if (target != null && b != null) { val t = b.clamp(target); player.seekTo(t.track, t.ms); st?.let { it.track = t.track; it.ms = t.ms; it.fresh = true } }
            val p = if (target != null && b != null) b.clamp(target) else pos()
            player.volume = 1f
            if (b != null) say("Sleep timer: paused at ${b.label(p)}. It is in History.", 60_000)
            publish()
        }
    }

    // ------------------------------------------------------------------ player events
    private val listener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            val b = book
            if (isPlaying) {
                pausedSince = Long.MAX_VALUE / 2
                playStarted = pos() to System.currentTimeMillis()
                st?.fresh = false
                if (fadeInPending) { fadeInPending = false; ramp(0f, 1f, 6) } else if (!sleepFading) player.volume = 1f
                main.removeCallbacks(saveLoop); main.postDelayed(saveLoop, SAVE_EVERY_MS)
                armSleep()
                if (b != null) Media.preloadAhead(b, player.currentMediaItemIndex)
            } else {
                if (player.playbackState != Player.STATE_BUFFERING || !player.playWhenReady) {
                    pausedSince = System.currentTimeMillis()
                    finishListening()
                    main.removeCallbacks(saveLoop)
                    main.removeCallbacks(sleepTick)
                    if (sleepMode > 0 && sleepDeadline > 0) { sleepLeft = (sleepDeadline - SystemClock.elapsedRealtime()).coerceAtLeast(1000); sleepDeadline = 0 }
                    if (!pausing) { rampToken++; player.volume = 1f; sleepFading = false }
                    saveNow(true)
                }
            }
            publish()
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            val b = book ?: return
            Media.preloadAhead(b, player.currentMediaItemIndex)
            lastScanCheck = 0
            saveSoon()
            publish()
        }

        override fun onPlaybackStateChanged(state: Int) {
            val b = book ?: return
            if (state == Player.STATE_READY) {
                // learn file lengths the source did not tell us
                val d = player.duration
                val i = player.currentMediaItemIndex
                if (d > 0 && d != C.TIME_UNSET && i in b.tracks.indices) {
                    val t = b.tracks[i]
                    if (t.durationMs <= 0) {
                        t.durationMs = d; b.recompute()
                        Thread { Store.saveBooks() }.start()
                    }
                }
            } else if (state == Player.STATE_ENDED) {
                finishListening()
                pos().let { addEvent("end", it, it) }
                say("The end of the book.", 60_000)
                saveNow(true)
            }
            publish()
        }

        override fun onPlayerError(error: PlaybackException) {
            val b = book ?: return
            val wanted = player.playWhenReady
            say("Playback problem: ${error.errorCodeName.lowercase().replace('_', ' ')}", 20_000)
            if (b.sourceType == "web" && !refreshing) {
                // the site's links expire: read the page again and carry on from the same place
                refreshing = true
                Thread {
                    val ok = Sources.refresh(b)
                    main.post {
                        refreshing = false
                        if (ok && book === b) { say("Links refreshed from the book page."); player.prepare(); if (wanted) player.play() }
                        publish()
                    }
                }.start()
            }
            publish()
        }
    }

    // ------------------------------------------------------------------ screen state
    fun say(text: String, forMs: Long = 6000) { note = text; noteUntil = SystemClock.elapsedRealtime() + forMs }

    private var lastScanCheck = 0L
    private fun maybeScan(b: Book, track: Int) {
        val ph = phrases ?: return
        if (b.profile.isNotEmpty()) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastScanCheck < 5000) return
        lastScanCheck = now
        PauseScanner.request(app, b, track, ph)
        PauseScanner.request(app, b, track + 1, ph)
    }

    fun publish() {
        if (!ready) return
        val b = book
        if (b == null) { ui.value = Ui(); return }
        val p = pos()
        maybeScan(b, p.track)
        val k = b.chapterAt(p)
        if (note.isNotEmpty() && SystemClock.elapsedRealtime() > noteUntil) note = ""
        ui.value = Ui(
            bookId = b.id, title = b.title, author = b.author,
            playing = player.playWhenReady && player.playbackState != Player.STATE_ENDED && player.playbackState != Player.STATE_IDLE && !pausing,
            buffering = player.playbackState == Player.STATE_BUFFERING && player.playWhenReady,
            pos = p, chapter = k,
            chapterPosMs = b.distance(b.chapterStart(k), p).coerceAtLeast(0),
            chapterLenMs = b.chapterLength(k),
            bookPosMs = b.global(p), bookTotalMs = if (b.allDurationsKnown) b.totalMs else -1,
            speed = player.playbackParameters.speed,
            sleepMode = sleepMode, sleepLeftMs = if (sleepMode != 0) sleepRemaining() else -1,
            note = note, savedAt = savedAt, lists = lists,
        )
    }
}
