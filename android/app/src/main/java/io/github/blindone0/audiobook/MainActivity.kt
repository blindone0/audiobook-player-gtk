package io.github.blindone0.audiobook

import android.content.ComponentName
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private var controller: ListenableFuture<MediaController>? = null
    /** A link shared to the app from a browser ("Share" → Audiobook Player). */
    private val shared = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        Engine.init(applicationContext)
        takeShared(intent)
        setContent { AppTheme { Root(shared.value) { shared.value = null } } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        takeShared(intent)
    }

    private fun takeShared(i: Intent?) {
        if (i?.action == Intent.ACTION_SEND) i.getStringExtra(Intent.EXTRA_TEXT)?.let { shared.value = it }
    }

    override fun onStart() {
        super.onStart()
        // connecting a controller is what brings the playback service to life
        controller = MediaController.Builder(this, SessionToken(this, ComponentName(this, PlaybackService::class.java))).buildAsync()
    }

    override fun onStop() {
        controller?.let { MediaController.releaseFuture(it) }
        controller = null
        Engine.saveNow(true)
        super.onStop()
    }
}

@Composable
fun AppTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val ctx = LocalContext.current
    val scheme = when {
        Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    MaterialTheme(colorScheme = scheme, content = content)
}

@Composable
fun Root(shared: String?, consumeShared: () -> Unit) {
    val ui by Engine.ui.collectAsStateWithLifecycle()
    var showPlayer by rememberSaveable { mutableStateOf(false) }
    // Refresh the on-screen numbers twice a second, and only while the app is actually visible.
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) { Engine.publish(); delay(500) }
        }
    }
    // a link shared from another app: go to the library, where the "add a book" dialog opens
    LaunchedEffect(shared) { if (shared != null) showPlayer = false }
    if (showPlayer && ui.bookId.isNotEmpty()) {
        BackHandler { showPlayer = false }
        PlayerScreen(ui, onBack = { showPlayer = false })
    } else {
        LibraryScreen(ui, shared, consumeShared, onOpen = { Engine.open(it); showPlayer = true })
    }
}

// ---------------------------------------------------------------------- library
@Composable
fun LibraryScreen(ui: Ui, shared: String?, consumeShared: () -> Unit, onOpen: (String) -> Unit) {
    val books by Store.books.collectAsStateWithLifecycle()
    val cacheV by Media.version.collectAsStateWithLifecycle()
    var adding by remember { mutableStateOf(false) }
    var prefill by remember { mutableStateOf("") }
    LaunchedEffect(shared) {
        if (shared != null) { prefill = Sources.cleanUrl(shared); adding = true; consumeShared() }
    }
    Scaffold(
        topBar = { TopAppBar(title = { Text("Audiobooks") }) },
        floatingActionButton = {
            FloatingActionButton(onClick = { prefill = ""; adding = true }) { Icon(painterResource(R.drawable.ic_add), "Add a book") }
        },
        bottomBar = { if (ui.bookId.isNotEmpty()) MiniPlayer(ui) { onOpen(ui.bookId) } },
    ) { pad ->
        if (books.isEmpty()) {
            Box(Modifier.padding(pad).fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
                Text(
                    "No books yet.\n\nTap + and paste a link to a book page, an audio file, a playlist or a podcast feed — or pick a folder on the phone.\n\n" +
                        "You can also use Share in the browser and choose this app.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            LazyColumn(contentPadding = pad, modifier = Modifier.fillMaxSize()) {
                items(books.sortedByDescending { it.addedAt }, key = { it.id }) { b ->
                    BookRow(b, cacheV, ui, onOpen)
                    HorizontalDivider()
                }
            }
        }
    }
    if (adding) AddDialog(prefill) { id -> adding = false; if (id != null) onOpen(id) }
}

@Composable
private fun BookRow(b: Book, cacheV: Int, ui: Ui, onOpen: (String) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    var confirmRemove by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    // reading progress: live for the open book, from its saved file for the others
    val st = remember(b.id, ui.savedAt, ui.bookId) { if (ui.bookId == b.id) null else Store.peekState(b.id) }
    val pos = if (ui.bookId == b.id) ui.pos else st?.pos ?: Pos(0, 0)
    val onPhone = remember(b.id, cacheV) { if (b.isRemote) Media.cachedTracks(b) else b.tracks.size }
    Row(Modifier.fillMaxWidth().clickable { onOpen(b.id) }.padding(start = 16.dp, top = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(painterResource(R.drawable.ic_book), null, Modifier.size(36.dp), tint = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(b.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            val by = listOf(b.author, b.reader.takeIf { it.isNotBlank() }?.let { "read by $it" }).filter { !it.isNullOrBlank() }.joinToString(" · ")
            if (by.isNotEmpty()) Text(by, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val total = if (b.allDurationsKnown) fmtLong(b.totalMs) else "${b.tracks.size} files"
            val where = if (b.allDurationsKnown && b.totalMs > 0) "%.0f%%".format(b.global(pos) * 100.0 / b.totalMs) else "file ${pos.track + 1}/${b.tracks.size}"
            val kept = when { !b.isRemote -> "on this phone"; onPhone == b.tracks.size -> "downloaded"; onPhone > 0 -> "$onPhone/${b.tracks.size} files downloaded"; else -> "streaming" }
            Text("$total · $where · $kept", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (b.allDurationsKnown && b.totalMs > 0) {
                LinearProgressIndicator(progress = { (b.global(pos).toFloat() / b.totalMs).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth().padding(top = 6.dp, end = 8.dp).height(3.dp), gapSize = 0.dp, drawStopIndicator = {})
            }
        }
        Box {
            IconButton(onClick = { menu = true }) { Icon(painterResource(R.drawable.ic_more), "More") }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                if (b.isRemote) {
                    DropdownMenuItem(text = { Text("Download whole book") }, onClick = { menu = false; Media.download(b, b.tracks.indices, viaService = true) })
                    DropdownMenuItem(text = { Text("Remove downloaded files") }, onClick = { menu = false; Media.removeDownloads(b) })
                }
                if (b.sourceType == "web") {
                    DropdownMenuItem(text = { Text("Refresh links from the page") }, onClick = {
                        menu = false
                        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                            val ok = Sources.refresh(b)
                            Engine.say(if (ok) "Links refreshed." else "Could not refresh the links.")
                        }
                    })
                }
                DropdownMenuItem(text = { Text("Remove from library") }, onClick = { menu = false; confirmRemove = true })
            }
        }
    }
    if (confirmRemove) {
        AlertDialog(
            onDismissRequest = { confirmRemove = false },
            title = { Text("Remove this book?") },
            text = { Text("“${b.title}” will be removed together with its position, bookmarks, history and downloaded files. This cannot be undone.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmRemove = false
                    if (Engine.book?.id == b.id) Engine.close()
                    Media.removeDownloads(b)
                    Store.removeBook(b.id)
                }) { Text("Remove") }
            },
            dismissButton = { TextButton(onClick = { confirmRemove = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun MiniPlayer(ui: Ui, onOpen: () -> Unit) {
    val b = Engine.book ?: return
    Surface(tonalElevation = 3.dp) {
        Row(Modifier.fillMaxWidth().clickable(onClick = onOpen).navigationBarsPadding().padding(start = 16.dp, end = 4.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(b.chapters[ui.chapter].title.ifBlank { b.title }, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold)
                Text("${b.title} · ${fmt(ui.chapterPosMs)}", style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            IconButton(onClick = { Engine.toggle() }) {
                Icon(painterResource(if (ui.playing) R.drawable.ic_pause else R.drawable.ic_play), if (ui.playing) "Pause" else "Play")
            }
        }
    }
}

// ---------------------------------------------------------------------- adding a book
@Composable
private fun AddDialog(prefill: String, onDone: (String?) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var url by remember { mutableStateOf(prefill) }
    var busy by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }

    fun finish(load: suspend () -> Book) {
        busy = true; error = ""
        scope.launch {
            try {
                val book = load()
                Store.putBook(book)
                onDone(book.id)
            } catch (e: Exception) {
                error = e.message ?: "Could not add this book"
                busy = false
            }
        }
    }

    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree != null) finish { Sources.importFromFolder(ctx, tree) { progress = it } }
    }
    // a link shared from the browser starts loading straight away
    LaunchedEffect(Unit) { if (prefill.isNotBlank()) finish { Sources.importFromUrl(ctx, prefill) { progress = it } } }

    AlertDialog(
        onDismissRequest = { if (!busy) onDone(null) },
        title = { Text("Add a book") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = url, onValueChange = { url = it }, enabled = !busy, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    label = { Text("Link") }, placeholder = { Text("https://…") },
                )
                Text(
                    "A book page with a player, a direct audio link, an .m3u playlist or a podcast feed.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (busy) Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(10.dp))
                    Text(progress.ifBlank { "Working…" }, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { pickFolder.launch(null) }, enabled = !busy, contentPadding = PaddingValues(0.dp)) { Text("Or pick a folder on the phone") }
            }
        },
        confirmButton = {
            TextButton(enabled = !busy && url.isNotBlank(), onClick = { finish { Sources.importFromUrl(ctx, url) { progress = it } } }) { Text("Add") }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = { onDone(null) }) { Text("Cancel") } },
    )
}
