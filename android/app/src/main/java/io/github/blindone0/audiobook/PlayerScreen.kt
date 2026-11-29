package io.github.blindone0.audiobook

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private fun speedLabel(v: Float): String = (if (v == v.toInt().toFloat()) v.toInt().toString() else v.toString().trimEnd('0').trimEnd('.')) + "×"

private fun sleepLabel(mode: Int): String = when (mode) { 0 -> "Off"; -1 -> "End of chapter"; else -> "$mode min" }

private fun clock(ms: Long): String {
    val day = SimpleDateFormat("yyyyMMdd", Locale.US)
    val today = day.format(Date()) == day.format(Date(ms))
    return SimpleDateFormat(if (today) "HH:mm" else "dd.MM HH:mm", Locale.getDefault()).format(Date(ms))
}

@Composable
fun PlayerScreen(ui: Ui, onBack: () -> Unit) {
    val b = Engine.book ?: return
    val st = Engine.st ?: return
    val ctx = LocalContext.current
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var bookmarkDialog by remember { mutableStateOf(false) }
    var askedNotifications by rememberSaveable { mutableStateOf(false) }
    val askNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }

    fun playPause() {
        // Android 13+ shows the playback notification only with this permission; ask once, play either way
        if (!ui.playing && !askedNotifications && Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) { askedNotifications = true; askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS) }
        Engine.toggle()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(b.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                        val by = listOf(b.author, b.reader.takeIf { it.isNotBlank() }?.let { "read by $it" }).filter { !it.isNullOrBlank() }.joinToString(" · ")
                        if (by.isNotEmpty()) Text(by, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                },
                navigationIcon = { IconButton(onClick = onBack) { Icon(painterResource(R.drawable.ic_arrow_back), "Back to the library") } },
            )
        },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            val ch = b.chapters[ui.chapter.coerceIn(0, b.chapters.size - 1)]
            Column(Modifier.padding(horizontal = 16.dp)) {
                if (ch.part.isNotEmpty()) Text(ch.part.uppercase(), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(ch.title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)

                // position inside the chapter
                var drag by remember { mutableStateOf<Float?>(null) }
                val frac = if (ui.chapterLenMs > 0) (ui.chapterPosMs.toFloat() / ui.chapterLenMs).coerceIn(0f, 1f) else 0f
                Slider(
                    value = drag ?: frac, onValueChange = { drag = it }, enabled = ui.chapterLenMs > 0,
                    onValueChangeFinished = { drag?.let { Engine.seekInChapter(it) }; drag = null },
                )
                Row(Modifier.fillMaxWidth()) {
                    val shown = drag?.let { (it * ui.chapterLenMs).toLong() } ?: ui.chapterPosMs
                    Text(fmt(shown), style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.weight(1f))
                    Text(if (ui.chapterLenMs > 0) "−" + fmt(((ui.chapterLenMs - shown) / ui.speed).toLong()) else "", style = MaterialTheme.typography.bodySmall)
                }

                // transport
                Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { Engine.chapterJump(-1) }, modifier = Modifier.size(52.dp)) { Icon(painterResource(R.drawable.ic_prev), "Previous chapter") }
                    IconButton(onClick = { Engine.skip(-15_000) }, modifier = Modifier.size(52.dp)) { Icon(painterResource(R.drawable.ic_back15), "Back 15 seconds") }
                    Spacer(Modifier.width(8.dp))
                    FilledIconButton(onClick = { playPause() }, modifier = Modifier.size(72.dp)) {
                        Icon(painterResource(if (ui.playing) R.drawable.ic_pause else R.drawable.ic_play), if (ui.playing) "Pause" else "Play", Modifier.size(36.dp))
                    }
                    Spacer(Modifier.width(8.dp))
                    IconButton(onClick = { Engine.skip(30_000) }, modifier = Modifier.size(52.dp)) { Icon(painterResource(R.drawable.ic_fwd30), "Forward 30 seconds") }
                    IconButton(onClick = { Engine.chapterJump(1) }, modifier = Modifier.size(52.dp)) { Icon(painterResource(R.drawable.ic_next), "Next chapter") }
                }

                // sentence / undo / speed / sleep / bookmark
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { Engine.repeatSentence() }) { Text("↶ Sentence") }
                    TextButton(onClick = { Engine.undo() }) { Text("Undo jump") }
                    Menu(speedLabel(ui.speed), Engine.SPEEDS.map { speedLabel(it) }) { Engine.setSpeed(Engine.SPEEDS[it]) }
                    Menu(if (ui.sleepMode != 0) "☾ " + (if (ui.sleepLeftMs >= 0) fmt(ui.sleepLeftMs) else "on") else "Sleep", Engine.SLEEPS.map { sleepLabel(it) }) { Engine.setSleep(Engine.SLEEPS[it]) }
                    IconButton(onClick = { bookmarkDialog = true }) { Icon(painterResource(R.drawable.ic_bookmark), "Add a bookmark") }
                }

                // whole book
                if (ui.bookTotalMs > 0) {
                    LinearProgressIndicator(
                        progress = { (ui.bookPosMs.toFloat() / ui.bookTotalMs).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth().padding(top = 2.dp).height(6.dp)
                            .pointerInput(Unit) { detectTapGestures { Engine.seekInBook(it.x / size.width) } },
                        gapSize = 0.dp, drawStopIndicator = {},
                    )
                    Row(Modifier.fillMaxWidth().padding(top = 2.dp)) {
                        val small = MaterialTheme.typography.bodySmall
                        val dim = MaterialTheme.colorScheme.onSurfaceVariant
                        Text("${fmt(ui.bookPosMs)} / ${fmt(ui.bookTotalMs)}", style = small, color = dim)
                        Spacer(Modifier.weight(1f))
                        Text("%.1f%%".format(ui.bookPosMs * 100.0 / ui.bookTotalMs), style = small, color = dim)
                        Spacer(Modifier.weight(1f))
                        Text(fmtLong(((ui.bookTotalMs - ui.bookPosMs) / ui.speed).toLong()) + " left", style = small, color = dim)
                    }
                }
                val status = buildList {
                    if (ui.note.isNotEmpty()) add(ui.note)
                    add(listOfNotNull(
                        if (ui.buffering) "Loading…" else null,
                        if (ui.savedAt > 0) "Position saved " + SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(ui.savedAt)) else null,
                        "file ${ui.pos.track + 1}/${b.tracks.size} · ${fmt(ui.pos.ms)}",
                    ).joinToString(" · "))
                }.joinToString("\n")
                Text(status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp, bottom = 4.dp))
            }

            PrimaryTabRow(selectedTabIndex = tab) {
                listOf("Chapters", "History", "Bookmarks", "Files").forEachIndexed { i, t ->
                    Tab(selected = tab == i, onClick = { tab = i }, text = { Text(t, maxLines = 1) })
                }
            }
            val listMod = Modifier.weight(1f).fillMaxWidth()
            when (tab) {
                0 -> ChapterList(b, ui, listMod)
                1 -> HistoryList(b, st, ui, listMod)
                2 -> BookmarkList(b, st, ui, listMod)
                else -> FileList(b, ui, listMod)
            }
        }
    }

    if (bookmarkDialog) {
        var noteText by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { bookmarkDialog = false },
            title = { Text("Add a bookmark") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(b.label(ui.pos, long = true), style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(value = noteText, onValueChange = { noteText = it }, label = { Text("Note (optional)") }, modifier = Modifier.fillMaxWidth())
                }
            },
            confirmButton = { TextButton(onClick = { Engine.addBookmark(noteText); bookmarkDialog = false }) { Text("Add") } },
            dismissButton = { TextButton(onClick = { bookmarkDialog = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun Menu(label: String, options: List<String>, onPick: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { open = true }) { Text(label, maxLines = 1) }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEachIndexed { i, o -> DropdownMenuItem(text = { Text(o) }, onClick = { open = false; onPick(i) }) }
        }
    }
}

// ---------------------------------------------------------------------- chapters
@Composable
private fun ChapterList(b: Book, ui: Ui, modifier: Modifier) {
    // rows: a part header (index -1 - n) or a chapter (its index)
    val rows = remember(b.id, b.chapters.size) {
        buildList {
            var part = ""
            b.chapters.forEachIndexed { i, c ->
                if (c.part != part) { part = c.part; if (part.isNotEmpty()) add(-1 - i) }
                add(i)
            }
        }
    }
    val state = rememberLazyListState()
    LaunchedEffect(b.id) {
        val at = rows.indexOf(ui.chapter)
        if (at > 1) state.scrollToItem(at - 1)
    }
    LazyColumn(state = state, modifier = modifier) {
        items(rows) { r ->
            if (r < 0) {
                Text(b.chapters[-1 - r].part.uppercase(), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 16.dp, top = 14.dp, bottom = 2.dp))
            } else {
                val c = b.chapters[r]
                val current = r == ui.chapter
                val len = b.chapterLength(r)
                Column(Modifier.fillMaxWidth().clickable { Engine.seek(b.chapterStart(r), "chapter"); Engine.play() }.padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Row {
                        Text(c.title.ifBlank { "Chapter ${r + 1}" }, modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis,
                            fontWeight = if (current) FontWeight.Bold else FontWeight.Normal,
                            color = when { current -> MaterialTheme.colorScheme.primary; r < ui.chapter -> MaterialTheme.colorScheme.onSurfaceVariant; else -> MaterialTheme.colorScheme.onSurface })
                        Text(fmt(len), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Text("file ${c.track + 1}" + (if (c.offsetMs > 0) " at ${fmt(c.offsetMs)}" else ""), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    val f = when { r < ui.chapter -> 1f; current && ui.chapterLenMs > 0 -> (ui.chapterPosMs.toFloat() / ui.chapterLenMs).coerceIn(0f, 1f); else -> 0f }
                    LinearProgressIndicator(progress = { f }, modifier = Modifier.fillMaxWidth().padding(top = 4.dp).height(2.dp), gapSize = 0.dp, drawStopIndicator = {})
                }
            }
        }
    }
}

// ---------------------------------------------------------------------- history
@Composable
private fun HistoryList(b: Book, st: BookState, ui: Ui, modifier: Modifier) {
    val events = remember(ui.bookId, ui.lists) { st.events.toList().asReversed().take(250) }
    if (events.isEmpty()) { Hint("Nothing yet. Every rewind, jump and listening stretch will be listed here, each with a way back.", modifier); return }
    LazyColumn(modifier = modifier) {
        items(events) { e ->
            val back = e.to.track < e.from.track || (e.to.track == e.from.track && e.to.ms < e.from.ms)
            val title: String; val sub: String; var action: Pair<String, Pos>? = null
            when (e.kind) {
                "listen" -> {
                    title = "▶ Listened ${b.label(e.from)} → ${b.label(e.to)}"
                    val heard = b.distance(e.from, e.to)
                    sub = "${clock(if (e.start > 0) e.start else e.at)}–${clock(e.at)}" + (if (heard >= 0) " · ${fmt(heard)} of the book" else "")
                    action = "Go to end" to e.to
                }
                "resume" -> {
                    title = "⟲ Resumed at sentence start ${b.label(e.to)}"
                    sub = "${clock(e.at)} · you had stopped at ${b.label(e.from)}"
                }
                "sleep", "end" -> {
                    title = (if (e.kind == "sleep") "☾ Sleep timer paused at " else "■ End of the book, ") + b.label(e.to)
                    sub = clock(e.at); action = "Go there" to e.to
                }
                else -> {
                    val arrow = if (back) "⏪" else "⏩"
                    val d = if (back) b.distance(e.to, e.from) else b.distance(e.from, e.to)
                    val n = if (e.count > 1) " ×${e.count}" else ""
                    title = when {
                        e.reason == "undo" -> "↶ Undo: ${b.label(e.from)} → ${b.label(e.to)}"
                        e.kind == "chapter" -> "$arrow Chapter jump ${b.label(e.from)} → ${b.label(e.to)}"
                        e.kind == "seek" -> "$arrow ${if (back) "−" else "+"}${fmt(d)} (${e.reason}$n) ${b.label(e.from)} → ${b.label(e.to)}"
                        else -> "$arrow ${e.kind.replaceFirstChar { it.uppercase() }} jump ${b.label(e.from)} → ${b.label(e.to)}"
                    }
                    sub = clock(e.at); action = "Back" to e.from
                }
            }
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.bodyMedium)
                    Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                action?.let { (label, target) -> OutlinedButton(onClick = { Engine.seek(target, "history") }) { Text(label) } }
            }
            HorizontalDivider()
        }
    }
}

// ---------------------------------------------------------------------- bookmarks
@Composable
private fun BookmarkList(b: Book, st: BookState, ui: Ui, modifier: Modifier) {
    val marks = remember(ui.bookId, ui.lists) { st.bookmarks.toList() }
    if (marks.isEmpty()) { Hint("No bookmarks yet. Tap the bookmark button to remember this place, with a note if you like.", modifier); return }
    LazyColumn(modifier = modifier) {
        items(marks, key = { it.id }) { m ->
            Row(Modifier.fillMaxWidth().clickable { Engine.seek(m.pos, "bookmark"); Engine.play() }.padding(start = 16.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(m.note.ifBlank { b.label(m.pos, long = true) }, style = MaterialTheme.typography.bodyMedium)
                    Text((if (m.note.isNotBlank()) b.label(m.pos, long = true) + " · " else "") + "added " + clock(m.at),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                IconButton(onClick = { Engine.deleteBookmark(m.id) }) { Icon(painterResource(R.drawable.ic_delete), "Delete bookmark") }
            }
            HorizontalDivider()
        }
    }
}

// ---------------------------------------------------------------------- files, cache and preloading
@Composable
private fun FileList(b: Book, ui: Ui, modifier: Modifier) {
    val cacheV by Media.version.collectAsStateWithLifecycle()
    var preload by remember { mutableIntStateOf(Store.preloadTracks) }
    var wifi by remember { mutableStateOf(Store.wifiOnly) }
    LazyColumn(modifier = modifier) {
        if (b.isRemote) item {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                val onPhone = remember(cacheV, ui.pos.track) { Media.cachedTracks(b) }
                val bytes = remember(cacheV, ui.pos.track) { Media.bookCachedBytes(b) }
                Text("$onPhone of ${b.tracks.size} files on the phone · ${bytes / 1_000_000} MB", style = MaterialTheme.typography.bodyMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { Media.download(b, b.tracks.indices, viaService = true) }) { Text("Download all") }
                    OutlinedButton(onClick = { Media.removeDownloads(b) }) { Text("Remove downloads") }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Preload ahead while listening:", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    TextButton(onClick = { preload = (preload - 1).coerceAtLeast(0); Store.preloadTracks = preload }) { Text("−") }
                    Text(if (preload == 0) "off" else "$preload files", style = MaterialTheme.typography.bodyMedium)
                    TextButton(onClick = { preload = (preload + 1).coerceAtMost(20); Store.preloadTracks = preload; Media.preloadAhead(b, ui.pos.track) }) { Text("+") }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Download on Wi‑Fi only", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    Switch(checked = wifi, onCheckedChange = { wifi = it; Store.wifiOnly = it; Media.applyNetworkSetting() })
                }
            }
            HorizontalDivider()
        }
        items(b.tracks.size) { i ->
            val t = b.tracks[i]
            val current = i == ui.pos.track
            val info = remember(i, cacheV, ui.pos.track, b.id) { Media.trackCache(b, i) }
            Row(Modifier.fillMaxWidth().clickable { Engine.seek(Pos(i, 0), "file"); Engine.play() }.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("${i + 1}. ${t.title}", maxLines = 1, overflow = TextOverflow.Ellipsis,
                        fontWeight = if (current) FontWeight.Bold else FontWeight.Normal,
                        color = if (current) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
                    val kept = when {
                        !b.isRemote -> "on this phone"
                        info.complete -> "downloaded"
                        info.downloading -> "downloading… ${(info.fraction * 100).toInt()}%"
                        info.bytes > 0 && info.length > 0 -> "${(info.fraction * 100).toInt()}% cached"
                        info.bytes > 0 -> "${info.bytes / 1_000_000} MB cached"
                        else -> "not downloaded"
                    }
                    Text("${fmt(if (t.durationMs > 0) t.durationMs else -1)} · $kept · ${b.label(Pos(i, 0))}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (b.isRemote && !info.complete && !info.downloading) {
                    IconButton(onClick = { Media.download(b, listOf(i), viaService = true) }) { Icon(painterResource(R.drawable.ic_download), "Download this file") }
                } else if (b.isRemote && info.complete) {
                    Icon(painterResource(R.drawable.ic_check), "Downloaded", Modifier.padding(12.dp).size(20.dp), tint = MaterialTheme.colorScheme.primary)
                }
            }
        }
    }
}

@Composable
private fun Hint(text: String, modifier: Modifier) {
    Box(modifier.padding(24.dp)) { Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant) }
}
