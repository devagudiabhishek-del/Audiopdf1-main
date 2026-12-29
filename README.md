# AudioPDF Read PDF Aloud

Kotlin + Jetpack Compose, package `com.audiopdf.reader`. Works offline after installation; no ads or login. Supports Android 8 to 15 (API 26–35).

## Features
- Paste text, searchable library folders, reading progress percentages, remove, read aloud, highlight, tap to start, and a persistent dark/light switch.
- Quick link to Android text-to-speech settings for installed engines and voice packs.
- Adjustable speech rate from 0.5× to 2×, with saved reader text size and appearance controls.
- Import PDF, DOCX, and EPUB from phone storage or cloud providers using Android's system document picker.
- Imported documents are copied into app-private storage so reading does not require a network connection or continued access to the original cloud URI.
- PDF text extraction preserves page numbers, uses layout heuristics for headings and paragraphs, reads detected table rows left-to-right, and ignores images.
- DOCX and EPUB parsing preserve chapters/headings and skip embedded images offline.
- Opening a document from the library automatically starts reading from its saved position; playback can still be paused, resumed, or stopped manually.
- Background playback via a `mediaPlayback` foreground service with notification and lock screen media controls (Play/Pause, Previous, Next, and ±30 seconds).
- Night sleep timer with 10, 15, 30, and 60 minute options and live countdown.

## Voice engine
The default neural narrator is Kokoro Adam (speaker ID 5) through Sherpa-ONNX. The GitHub Actions workflow downloads the INT8 English Kokoro model and Sherpa-ONNX Android AAR during each build; these large binary assets are intentionally not stored in this source ZIP. The model is unpacked into app-private storage on first use, so the first neural playback can take longer than subsequent playback. If neural playback fails, the app falls back to the Android system voice.

## PDF support and limitations
PDF parsing uses the free Apache-licensed PdfBox-Android library. The parser extracts selectable text and the app includes ML Kit text recognition for scanned pages. OCR availability and accuracy depend on the scanned page quality. Password-protected or damaged PDFs may fail to open. Heading and table recognition are heuristic because PDFs do not reliably encode semantic document structure.

## Dependencies
- `com.tom-roush:pdfbox-android:2.0.27.0`
- `org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0`
- `androidx.core:core-ktx:1.15.0`
- `androidx.media:media:1.7.0`

## Build APK with GitHub
1. Create a new empty GitHub repository.
2. Upload the contents of this project folder (including the hidden `.github` folder) to the repository root.
3. Open the repository's **Actions** tab and run **Build APK** (or push to `main`/`master` to trigger it automatically).
4. Open the completed workflow run and download the `AudioPDF-apk` artifact.
5. Extract the artifact ZIP and install `app-debug.apk` on your Android device.

The workflow downloads the required Sherpa-ONNX AAR and Kokoro INT8 model before building. No API keys or GitHub secrets are required for the debug build. This project ZIP does not include a Gradle wrapper; the workflow provisions Gradle 8.10.2 in GitHub Actions. A local Android Studio build may require adding a compatible Gradle wrapper or using Android Studio's Gradle installation.

## Changes in 0.3 (code review fixes)
- Paragraphs in PDFs are now split by line spacing and indentation, and words broken by a hyphen at a line end are joined. Highlighting, tap-to-start and ±30 s are much finer than "one block per page".
- Long paragraphs are cut at a sentence end or space, never in the middle of a word.
- DOCX: text deleted with tracked changes is no longer read aloud; content controls are read; heading styles are found reliably.
- EPUB: chapter files with spaces or accents in their names are no longer skipped; table cells are separated; images and fonts are not loaded into memory.
- PDF: a blank page that only had a page number is no longer sent to OCR; large PDFs use temp files instead of memory.
- Fixed a possible crash when starting the playback service with no document loaded, and a crash risk in the original-page viewer (recycled bitmap).
- Library no longer reads every PDF on the main thread; theme switch highlight updates; "Prepare audio" reports when the service is not ready.
- Pause now cuts the sound at once; Gradle memory raised to 4 GB; backups turned off (the voice model and saved audio are far too large to back up).

## Background preparing (0.3)
- **Smooth play** keeps preparing the first page while you use another app (for example a video). Audio focus is only taken when the page is ready, so the other app is not paused. If you have left the app by then, playback does not start; you get a "Ready to listen" notification with a Play button instead.
- **Prepare audio** sends an "Audio is ready" notification for each finished document.

## Audio and video files (0.3)
Import MP3, M4A, WAV, OGG, AAC, FLAC, MP4, WEBM, 3GP or MKV files like documents. Tapping one opens a built-in player with the system play/seek controls. It remembers where you stopped, and pauses when you leave the app.
