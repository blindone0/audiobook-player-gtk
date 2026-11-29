# Audiobook Player for Android

The Android port of the desktop player in this repository. Native Kotlin app (Jetpack Compose + Media3), built for Android 16 (API 36), runs on Android 8.0 and newer.

> This app contains no audio, text or artwork from any book. It bundles only a chapter map and pause timestamps for one recording of «Град обреченный», applied when you add that recording yourself.

## What it does

**Never miss text**
- The position (file + millisecond) is saved every 15 s while playing, and at once on pause, on any jump and when the app leaves the screen.
- When you open a book, and when you press play after a pause of more than a minute, playback goes back to the **start of the sentence** you stopped in.
- **↶ Sentence** replays the last sentence; press again to go one more back.
- **History** lists every rewind, jump and listening stretch, each with **Back** or **Go to end**. Repeated presses merge into one entry. **Undo jump** returns to where you were before the last jump.

**Sources**: tap **+** and paste a link, or use *Share* in a browser and pick this app.
- A book page with a built-in player whose playlist is in the page source (the knigavuhe kind). Title, author, reader, file lengths and link expiry are read from the page; expired links are refreshed from the page automatically.
- Any page that links audio files.
- A direct audio link, an `.m3u` / `.pls` playlist, or a podcast RSS feed.
- A folder on the phone.

**Local cache and preloading**
- Everything you play is kept on the phone as it streams.
- While you listen, the next files are downloaded ahead (2 by default, adjustable in the Files tab).
- **Download all** saves a whole book for offline use; **Remove downloads** frees the space. Optional Wi-Fi-only downloads.
- The cache is keyed by book and file number, so it survives the site changing its links.

**Player**: chapters grouped by parts, bookmarks with notes, speed 0.5–3× without pitch change, sleep timer (minutes or end of chapter, with a fade-out, stopping exactly on the chapter boundary), fade-in/out on play/pause, lock-screen and notification controls, headset buttons (next/previous = chapter, rewind = −15 s, fast-forward = +30 s), background playback.

**Sentence starts for any book**: once a file is fully on the phone, the app scans it in the background for the narrator's pauses (same rule as `tools/scan_pauses.py`). Until a file has been scanned, resume falls back to going 4 seconds back.

## Build

Needs JDK 17+ and the Android SDK (platform 36). With the toolchain in `~/android-build` (JDK in `jdk/`, SDK in `sdk/`, Gradle in `gradle/`):

```bash
./build.sh
```

The APK lands in `app/build/outputs/apk/debug/app-debug.apk`. Install it with `adb install -r <apk>` or copy it to the phone and open it.

## Code map

| File | What |
|---|---|
| `Model.kt` | books, files, chapters, positions, history events, bookmarks |
| `Store.kt` | library and per-book state on disk (atomic writes), settings, sentence-start data, bundled profiles |
| `Sources.kt` | importers: web page playlist, page links, direct link, m3u/pls, RSS, phone folder |
| `Media.kt` | cache, link resolution and refresh, downloads, preloading |
| `PauseScanner.kt` | finds sentence starts in files that are on the phone |
| `Engine.kt` | playback logic: resume, jumps, history, undo, speed, sleep timer, saving |
| `PlaybackService.kt` | background playback and the system media session |
| `MainActivity.kt`, `PlayerScreen.kt` | the library, "add a book" and player screens |

## Tested / not tested

Tested in the Android 16 emulator (API 36): adding a book from a web page, an m3u playlist, an RSS feed, a plain page and a direct link; playback; background playback; headset buttons; rewinds, chapter jumps, undo, repeat sentence; history; streaming cache, preloading and explicit downloads; resume after the app is killed; speed; the end-of-chapter sleep timer; the pause scanner on a file with known pauses.

Not tested: a real phone, real audio output (the emulator ran without sound), adding a folder from the phone (needs the system file picker), Bluetooth and car controls, long listening sessions, battery use.
