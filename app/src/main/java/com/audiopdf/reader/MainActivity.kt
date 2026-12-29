package com.audiopdf.reader

import android.Manifest
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.widget.MediaController
import android.widget.VideoView
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.clickable
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.material.icons.filled.Bookmarks
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.MenuBook
import androidx.compose.material.icons.filled.Alarm
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.Replay30
import androidx.compose.material.icons.filled.Forward30
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.FileUpload
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import kotlin.math.max
import kotlin.math.roundToInt

private data class Bookmark(
    val index: Int,
    val page: Int,
    val label: String
)

private data class ChapterRange(
    val title: String,
    val startIndex: Int,
    val endIndex: Int
)

@Composable
private fun BookLogo(modifier: Modifier = Modifier) {
    Canvas(modifier) {
        drawRoundRect(
            brush = Brush.linearGradient(listOf(ComposeColor(0xFF0879C9), ComposeColor(0xFF008F80))),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(size.minDimension * 0.22f)
        )
        val sx = size.width / 48f
        val sy = size.height / 48f
        val left = Path().apply {
            moveTo(11*sx, 15*sy); cubicTo(17*sx, 12*sy, 22*sx, 14*sy, 25*sx, 18*sy)
            lineTo(25*sx, 36*sy); cubicTo(21*sx, 32*sy, 16*sx, 31*sy, 11*sx, 33*sy); close()
        }
        val right = Path().apply {
            moveTo(26*sx, 18*sy); cubicTo(31*sx, 14*sy, 35*sx, 12*sy, 40*sx, 15*sy)
            lineTo(40*sx, 32*sy); cubicTo(35*sx, 30*sy, 30*sx, 31*sy, 26*sx, 36*sy); close()
        }
        drawPath(left, ComposeColor.White)
        drawPath(right, ComposeColor(0xFFD8F1FF))
        drawLine(ComposeColor(0xFF176FC1), androidx.compose.ui.geometry.Offset(25*sx, 18*sy), androidx.compose.ui.geometry.Offset(25*sx, 36*sy), strokeWidth = 1.5f*sx)
    }
}

@Composable
private fun TrashIcon(modifier: Modifier = Modifier, tint: ComposeColor = MaterialTheme.colorScheme.onSurfaceVariant) {
    Canvas(modifier) {
        val u = size.minDimension / 24f
        val w = 2f * u
        fun line(x1: Float, y1: Float, x2: Float, y2: Float) = drawLine(
            tint, androidx.compose.ui.geometry.Offset(x1 * u, y1 * u), androidx.compose.ui.geometry.Offset(x2 * u, y2 * u),
            w, androidx.compose.ui.graphics.StrokeCap.Round
        )
        line(3f, 6f, 21f, 6f)
        line(9f, 6f, 9f, 3f); line(9f, 3f, 15f, 3f); line(15f, 3f, 15f, 6f)
        line(5f, 6f, 6f, 21f); line(6f, 21f, 18f, 21f); line(18f, 21f, 19f, 6f)
        line(10f, 10f, 10f, 17f); line(14f, 10f, 14f, 17f)
    }
}

class MainActivity : ComponentActivity() {
    private val videoExtensions = setOf("mp4", "webm", "3gp", "mkv")
    private val mediaExtensions = setOf("mp3", "m4a", "wav", "ogg", "aac", "flac") + videoExtensions
    private val supportedExtensions = setOf("txt", "pdf", "docx", "epub") + mediaExtensions
    private var playbackService: PlaybackService? = null
    private var serviceBound = false

    private val prefs by lazy {
        getSharedPreferences("audiopdf_prefs", Context.MODE_PRIVATE)
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            playbackService = (service as? PlaybackService.LocalBinder)?.getService()
            serviceBound = playbackService != null
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            playbackService = null
            serviceBound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        bindService(Intent(this, PlaybackService::class.java), connection, Context.BIND_AUTO_CREATE)
        setContent {
            var themeChoice by remember { mutableIntStateOf(prefs.getInt("theme_choice", -1)) }
            val dark = if (themeChoice < 0) isSystemInDarkTheme() else themeChoice == 1
            val scheme = if (dark) darkColorScheme(
                primary = ComposeColor(0xFF55A9ED), onPrimary = ComposeColor(0xFF142B46),
                primaryContainer = ComposeColor(0xFF2B4A66), secondaryContainer = ComposeColor(0xFF243044), onSecondaryContainer = ComposeColor(0xFFB7C0CE),
                surfaceContainer = ComposeColor(0xFF172536), surfaceContainerHigh = ComposeColor(0xFF1D2B3B), surfaceVariant = ComposeColor(0xFF151D2B), secondary = ComposeColor(0xFF00A391),
                background = ComposeColor(0xFF0D0F12), surface = ComposeColor(0xFF1B2432),
                onSurface = ComposeColor(0xFFE7ECF3)
            ) else lightColorScheme(
                primary = ComposeColor(0xFF267FCC), primaryContainer = ComposeColor(0xFFCBE3F8),
                secondaryContainer = ComposeColor(0xFFDCE6F2), secondary = ComposeColor(0xFF008577),
                background = ComposeColor(0xFFF3F6FA), surface = ComposeColor(0xFFFFFFFF),
                surfaceVariant = ComposeColor(0xFFE9EFF6)
            )
            SideEffect {
                val barColor = if (dark) android.graphics.Color.rgb(14, 16, 21) else android.graphics.Color.rgb(243, 246, 250)
                window.statusBarColor = barColor
                window.navigationBarColor = barColor
                window.decorView.systemUiVisibility = if (dark) 0 else
                    android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            }
            MaterialTheme(colorScheme = scheme) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { App(onTheme = { value -> themeChoice = value; prefs.edit().putInt("theme_choice", value).apply() }) }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        PlaybackService.appVisible = true
    }

    override fun onStop() {
        PlaybackService.appVisible = false
        super.onStop()
    }

    override fun onDestroy() {
        if (serviceBound) {
            unbindService(connection)
            serviceBound = false
        }
        super.onDestroy()
    }

    private fun saved() = filesDir.listFiles { f ->
        f.isFile && f.extension.lowercase() in supportedExtensions
    }?.sortedByDescending { it.lastModified() }.orEmpty()

    private fun folders(): List<String> = try {
        val a = JSONArray(prefs.getString("library_folders", "[]"))
        (0 until a.length()).map { a.getString(it) }
    } catch (_: Exception) { emptyList() }
    private fun saveFolders(value: List<String>) = prefs.edit().putString("library_folders", JSONArray(value.distinct().sorted()).toString()).apply()
    private fun fileFolder(file: File): String = prefs.getString("folder_${file.name}", "") ?: ""

    private fun paste(folder: String): String {
        return try {
            val clip = getSystemService(ClipboardManager::class.java)?.primaryClip
                ?: return "Clipboard is empty. Copy some text, then try again."
            if (clip.itemCount == 0) return "Clipboard is empty. Copy some text, then try again."
            val item = clip.getItemAt(0)
            val text = (item.coerceToText(this)?.toString().orEmpty().ifBlank { item.htmlText.orEmpty() }).trim()
            if (text.isBlank()) return "The clipboard does not contain readable text."
            val file = File(filesDir, "Pasted-${System.currentTimeMillis()}.txt")
            file.writeText(text)
            if (folder.isNotBlank()) prefs.edit().putString("folder_${file.name}", folder).apply()
            "Pasted ${text.length} characters into your library."
        } catch (e: Exception) { "Could not paste clipboard text: ${e.message ?: "try copying the text again"}" }
    }

    private fun title(file: File): String =
        if (file.extension.equals("txt", true))
            file.useLines { it.firstOrNull()?.take(40) ?: file.nameWithoutExtension }
        else file.nameWithoutExtension.replaceFirst(Regex("^\\d{13}-"), "")

    private fun saveResumeIndex(fileName: String, index: Int) {
        prefs.edit()
            .putInt("resume_index_$fileName", index)
            .putString("last_file_name", fileName)
            .apply()
    }

    private fun loadResumeIndex(fileName: String): Int =
        prefs.getInt("resume_index_$fileName", 0).coerceAtLeast(0)

    private fun getLastOpenedFileName(): String? =
        prefs.getString("last_file_name", null)

    private fun loadBookmarks(fileName: String): List<Bookmark> {
        val raw = prefs.getString("bookmarks_$fileName", null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    add(
                        Bookmark(
                            index = obj.getInt("index"),
                            page = obj.optInt("page", 0),
                            label = obj.optString("label", "")
                        )
                    )
                }
            }.sortedBy { it.index }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun saveBookmarks(fileName: String, bookmarks: List<Bookmark>) {
        val arr = JSONArray()
        bookmarks.sortedBy { it.index }.forEach { bm ->
            arr.put(
                JSONObject()
                    .put("index", bm.index)
                    .put("page", bm.page)
                    .put("label", bm.label)
            )
        }
        prefs.edit().putString("bookmarks_$fileName", arr.toString()).apply()
    }

    private fun clearFileMetadata(fileName: String) {
        playbackService?.cancelPreparing(fileName)
        AudioCache(this).delete(fileName)
        File(filesDir, "ocr/$fileName.json").delete()
        val editor = prefs.edit()
            .remove("resume_index_$fileName")
            .remove("bookmarks_$fileName")
            .remove("folder_$fileName")
            .remove("total_parts_$fileName")
        if (getLastOpenedFileName() == fileName) {
            editor.remove("last_file_name")
        }
        editor.apply()
    }

    private fun importDocument(uri: Uri): File {
        val displayName = contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
            null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }?.takeIf { it.isNotBlank() }

        val mimeType = contentResolver.getType(uri).orEmpty()
        val inferredExt = when {
            displayName?.endsWith(".pdf", true) == true || mimeType == "application/pdf" -> "pdf"
            displayName?.endsWith(".docx", true) == true ||
                mimeType == "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> "docx"
            displayName?.endsWith(".epub", true) == true || mimeType == "application/epub+zip" -> "epub"
            else -> {
                val nameExt = displayName?.substringAfterLast('.', "")?.lowercase().orEmpty()
                when {
                    nameExt in mediaExtensions -> nameExt
                    mimeType == "audio/mpeg" -> "mp3"
                    mimeType == "video/mp4" -> "mp4"
                    mimeType.startsWith("audio/") -> "m4a"
                    mimeType.startsWith("video/") -> "mp4"
                    else -> throw IOException("Unsupported file type. Please select a PDF, DOCX, EPUB, MP3 or MP4 file.")
                }
            }
        }

        val rawName = displayName ?: "Imported-${System.currentTimeMillis()}.$inferredExt"
        val safeName = rawName.substringAfterLast('/').replace(Regex("[^A-Za-z0-9._ -]"), "_")
            .let { if (it.endsWith(".$inferredExt", true)) it else "$it.$inferredExt" }
        val destination = File(filesDir, "${System.currentTimeMillis()}-$safeName")
        contentResolver.openInputStream(uri)?.use { input ->
            destination.outputStream().use { output -> input.copyTo(output) }
        } ?: throw IOException("The selected file could not be opened.")
        return destination
    }

    @Composable
    private fun MediaPlayerScreen(file: File, onClose: () -> Unit) {
        BackHandler { onClose() }
        val isVideo = file.extension.lowercase() in videoExtensions
        val posKey = "media_pos_${file.name}"
        val holder = remember { arrayOfNulls<VideoView>(1) }
        fun savePosition() {
            val v = holder[0] ?: return
            if (v.currentPosition > 0) prefs.edit().putInt(posKey, v.currentPosition).apply()
        }
        DisposableEffect(Unit) {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_STOP) {
                    holder[0]?.pause()
                    savePosition()
                }
            }
            lifecycle.addObserver(observer)
            onDispose {
                savePosition()
                holder[0]?.stopPlayback()
                lifecycle.removeObserver(observer)
            }
        }
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    title(file),
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 2,
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = onClose) { Text("Close") }
            }
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                if (!isVideo) Text("♪", fontSize = 96.sp, color = MaterialTheme.colorScheme.primary)
                AndroidView(
                    factory = { ctx ->
                        VideoView(ctx).apply {
                            val controller = MediaController(ctx)
                            controller.setAnchorView(this)
                            setMediaController(controller)
                            setVideoPath(file.absolutePath)
                            setOnPreparedListener { mp ->
                                val saved = prefs.getInt(posKey, 0)
                                if (saved > 0 && saved < mp.duration - 2000) seekTo(saved)
                                start()
                                if (!isVideo) post { controller.show(0) }
                            }
                            setOnCompletionListener { prefs.edit().remove(posKey).apply() }
                            setOnErrorListener { _, _, _ ->
                                android.widget.Toast.makeText(ctx, "This file could not be played.", android.widget.Toast.LENGTH_LONG).show()
                                true
                            }
                            holder[0] = this
                        }
                    },
                    modifier = if (isVideo) Modifier.fillMaxSize() else Modifier.fillMaxWidth().height(120.dp).align(Alignment.BottomCenter)
                )
            }
        }
    }

    private fun formatCountdown(totalSeconds: Long): String {
        val mins = totalSeconds / 60
        val secs = totalSeconds % 60
        return "%02d:%02d".format(mins, secs)
    }

    private fun formatTimeRemaining(totalSeconds: Long): String {
        if (totalSeconds <= 0L) return "0m left"
        val hours = totalSeconds / 3600
        val mins = (totalSeconds % 3600) / 60
        val secs = totalSeconds % 60
        return when {
            hours > 0 -> "~${hours}h ${mins}m left"
            mins > 0 -> "~${mins}m ${secs}s left"
            else -> "~${secs}s left"
        }
    }

    private fun buildChapterRanges(chapters: List<Chapter>): List<ChapterRange> {
        val ranges = mutableListOf<ChapterRange>()
        var cursor = 0
        for (chapter in chapters) {
            if (chapter.sentences.isNotEmpty()) {
                val start = cursor
                val end = cursor + chapter.sentences.lastIndex
                ranges += ChapterRange(chapter.title, start, end)
                cursor = end + 1
            }
        }
        return ranges
    }

    @Composable
    private fun App(onTheme: (Int) -> Unit) {
        var files by remember { mutableStateOf(saved()) }
        var open by remember { mutableStateOf<Document?>(null) }
        var openFile by remember { mutableStateOf<File?>(null) }
        var mediaFile by remember { mutableStateOf<File?>(null) }
        var importing by remember { mutableStateOf(false) }
        var openingTitle by remember { mutableStateOf<String?>(null) }
        var ocrProgress by remember { mutableStateOf<OcrProgress?>(null) }
        var openJob by remember { mutableStateOf<Job?>(null) }
        var message by remember { mutableStateOf<String?>(null) }
        var lastOpenedFileName by remember { mutableStateOf(getLastOpenedFileName()) }
        var folderList by remember { mutableStateOf(folders()) }
        var selectedFolder by remember { mutableStateOf("") }
        var searchQuery by remember { mutableStateOf("") }
        var folderDialog by remember { mutableStateOf(false) }
        var newFolderName by remember { mutableStateOf("") }
        var moveFile by remember { mutableStateOf<File?>(null) }
        var smoothPlay by remember { mutableStateOf(prefs.getBoolean("smooth_play", false)) }
        var deleteFile by remember { mutableStateOf<File?>(null) }
        var voiceId by remember { mutableIntStateOf(prefs.getInt("voice_id", DEFAULT_VOICE).takeIf { id -> VOICES.any { it.second == id } } ?: DEFAULT_VOICE) }
        var speechRate by remember { mutableFloatStateOf(prefs.getFloat("speech_rate", 1f).coerceIn(0.5f, 2f)) }
        var readerFontSize by remember { mutableIntStateOf(prefs.getInt("reader_font_size", 20).coerceIn(16, 28)) }
        var showReaderSettings by remember { mutableStateOf(false) }
        val playbackState by PlaybackService.state.collectAsState()
        val prepareStates by PlaybackService.prepare.collectAsState()
        val pageProgress by PlaybackService.pageProgress.collectAsState()
        val scope = rememberCoroutineScope()

        val notificationPermissionLauncher = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.RequestPermission()
        ) { /* Playback works even if notification permission is denied; system just hides the notification. */ }

        LaunchedEffect(Unit) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val granted = ContextCompat.checkSelfPermission(
                    this@MainActivity,
                    Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
                if (!granted) {
                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
        }

        val documentPicker = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.OpenDocument()
        ) { uri ->
            if (uri != null) {
                scope.launch {
                    importing = true
                    message = null
                    try {
                        // Copy into app-private storage immediately: later reading is offline
                        // and does not depend on the cloud provider retaining the URI.
                        val file = withContext(Dispatchers.IO) { importDocument(uri) }
                        if (selectedFolder.isNotBlank() && selectedFolder != "__unfiled__") {
                            prefs.edit().putString("folder_${file.name}", selectedFolder).apply()
                        }
                        files = saved()
                        message = "Imported ${file.nameWithoutExtension}"
                    } catch (e: Exception) {
                        message = e.message ?: "Document import failed."
                    } finally {
                        importing = false
                    }
                }
            }
        }

        fun openSavedFile(file: File, prepareOnly: Boolean = false) {
            if (openingTitle != null || importing) return
            if (file.extension.lowercase() in mediaExtensions) {
                mediaFile = file
                return
            }
            val docTitle = title(file)
            openingTitle = docTitle
            ocrProgress = null
            message = null
            openJob = scope.launch {
                try {
                    val document = withContext(Dispatchers.IO) {
                        when (file.extension.lowercase()) {
                            "pdf" -> PdfParser(this@MainActivity).parse(docTitle, file) { progress ->
                                withContext(Dispatchers.Main.immediate) {
                                    ocrProgress = progress
                                }
                            }
                            "docx" -> DocxParser().parse(docTitle, file.readBytes())
                            "epub" -> EpubParser().parse(docTitle, file.readBytes())
                            else -> TextParser.parse(docTitle, file.readBytes())
                        }
                    }
                    val allSentences = document.chapters.flatMap { it.sentences }
                    prefs.edit().putInt("total_parts_${file.name}", allSentences.size).apply()
                    val resumeIndex = if (allSentences.isNotEmpty()) {
                        loadResumeIndex(file.name).coerceIn(allSentences.indices)
                    } else 0
                    if (!prepareOnly) {
                        saveResumeIndex(file.name, resumeIndex)
                        lastOpenedFileName = file.name
                    }
                    if (prepareOnly) {
                        // Stay in the library: the audio is made in the background, one document after another.
                        val service = playbackService
                        if (service == null) {
                            message = "The audio service is not ready yet. Try again in a moment."
                        } else {
                            PlaybackService.start(this@MainActivity)
                            service.queuePreparing(file.name, document.title, allSentences)
                            message = "Added $docTitle to preparing audio."
                        }
                    } else {
                        playbackService?.loadDocument(file.name, document.title, allSentences, resumeIndex)
                        openFile = file
                        open = document
                    }
                } catch (_: CancellationException) {
                    message = "Cancelled opening $docTitle."
                } catch (e: Exception) {
                    message = e.message ?: "Unable to read this document."
                } finally {
                    openingTitle = null
                    ocrProgress = null
                    openJob = null
                }
            }
        }

        Column(Modifier.safeDrawingPadding().padding(16.dp)) {
            if (mediaFile != null) {
                MediaPlayerScreen(mediaFile!!) { mediaFile = null }
            } else if (open == null) {
                BackHandler(enabled = openingTitle != null) {
                    openJob?.cancel()
                }
                var infoDialog by remember { mutableStateOf(false) }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    BookLogo(Modifier.size(40.dp))
                    Text("Audio Documents", fontSize = 23.sp, fontFamily = FontFamily.Serif, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold, maxLines = 1)
                    Spacer(Modifier.weight(1f))
                    Box(Modifier.size(40.dp).background(ComposeColor(0xFF55A9ED), CircleShape).clickable { infoDialog = true }, contentAlignment = Alignment.Center) {
                        Text("i", color = ComposeColor(0xFF102C46), fontSize = 23.sp, fontFamily = FontFamily.Serif, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
                    }
                }
                if (infoDialog) AlertDialog(
                    onDismissRequest = { infoDialog = false },
                    title = { Text("Audio Documents") },
                    text = { Text("Listen to PDF, Word, EPUB and pasted text. Tap Import Document or Paste from Clipboard to add one.") },
                    confirmButton = { TextButton(onClick = { infoDialog = false }) { Text("Close") } }
                )
                Spacer(Modifier.height(12.dp))
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val teal = FilterChipDefaults.filterChipColors(selectedContainerColor = ComposeColor(0xFF008F80), selectedLabelColor = ComposeColor.White)
                    FilterChip(colors = teal, shape = RoundedCornerShape(10.dp), modifier = Modifier.height(49.dp).widthIn(min = 50.dp), selected = selectedFolder.isBlank(), onClick = { selectedFolder = "" }, label = { Text("All") })
                    FilterChip(colors = teal, shape = RoundedCornerShape(10.dp), modifier = Modifier.height(49.dp).widthIn(min = 50.dp), selected = selectedFolder == "__unfiled__", onClick = { selectedFolder = "__unfiled__" }, label = { Text("Unfiled") })
                    folderList.forEach { folder -> FilterChip(colors = teal, shape = RoundedCornerShape(10.dp), modifier = Modifier.height(49.dp).widthIn(min = 50.dp), selected = selectedFolder == folder, onClick = { selectedFolder = folder }, label = { Text(folder) }) }
                    TextButton(onClick = { folderDialog = true }) { Text("＋ Folders") }
                }
                Spacer(Modifier.height(14.dp))
                OutlinedTextField(
                    value = searchQuery, onValueChange = { searchQuery = it }, modifier = Modifier.fillMaxWidth(), singleLine = true,
                    placeholder = { Text("Search documents", fontFamily = FontFamily.Serif, fontSize = 18.sp) }, leadingIcon = { Text("⌕", modifier = Modifier.graphicsLayer(rotationZ = -35f), fontSize = 24.sp, color = MaterialTheme.colorScheme.primary) },
                    shape = RoundedCornerShape(18.dp)
                )
                val visibleFiles = files.filter {
                    (selectedFolder.isBlank() || if (selectedFolder == "__unfiled__") fileFolder(it).isBlank() else fileFolder(it) == selectedFolder) &&
                        (searchQuery.isBlank() || title(it).contains(searchQuery, true) || it.name.contains(searchQuery, true))
                }

                val resumeCandidate = remember(files, lastOpenedFileName) {
                    val targetName = lastOpenedFileName ?: return@remember null
                    files.firstOrNull { it.name == targetName && loadResumeIndex(it.name) > 0 }
                }
                resumeCandidate?.let { resumeFile ->
                    Spacer(Modifier.height(8.dp))
                    ElevatedCard(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = openingTitle == null && !importing) {
                                openSavedFile(resumeFile)
                            }
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text("Resume reading", style = MaterialTheme.typography.labelMedium)
                                Text(
                                    title(resumeFile),
                                    style = MaterialTheme.typography.titleSmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            TextButton(
                                onClick = { openSavedFile(resumeFile) },
                                enabled = openingTitle == null && !importing
                            ) {
                                Text("Resume")
                            }
                        }
                    }
                }

                Spacer(Modifier.height(14.dp))
                LazyColumn(Modifier.weight(1f)) {
                    itemsIndexed(visibleFiles) { _, file ->
                        val savedPos = loadResumeIndex(file.name)
                        val prep = prepareStates[file.name] ?: PrepareUiState()
                        // Counted off the main thread so a long library does not freeze scrolling.
                        val pages by produceState(0, file.name) {
                            value = if (!file.extension.equals("pdf", true)) 0 else withContext(Dispatchers.IO) {
                                try {
                                    ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { fd -> PdfRenderer(fd).use { it.pageCount } }
                                } catch (_: Exception) { 0 }
                            }
                        }
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(22.dp))
                                .clickable(enabled = openingTitle == null && !importing) {
                                    openSavedFile(file)
                                }
                                .heightIn(min = 94.dp)
                                .padding(start = 16.dp, end = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            BookLogo(Modifier.size(52.dp))
                            Column(Modifier.weight(1f)) {
                                Text(title(file), fontSize = 16.sp, lineHeight = 19.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                if (pages > 0) Text("$pages pages", fontSize = 14.sp, fontFamily = FontFamily.Serif, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                if (prep.running) {
                                    Text(
                                        if (prep.done == 0) "Preparing audio: starting (loading the voice)…" else "Preparing audio: ${percentText(prep.done, prep.total)}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                    LinearProgressIndicator(
                                        progress = { prep.done.toFloat() / prep.total.coerceAtLeast(1) },
                                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp, end = 8.dp)
                                    )
                                } else if (prep.waiting) {
                                    Text("Waiting in line to prepare…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                                } else if (prep.completed) {
                                    Text("Audio ready", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                                }
                                if (savedPos > 0) {
                                    Text(
                                        "${((savedPos * 100f) / prefs.getInt("total_parts_${file.name}", 0).coerceAtLeast(1)).roundToInt()}% read · part ${savedPos + 1}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                var menuOpen by remember(file.name) { mutableStateOf(false) }
                                Box {
                                    IconButton(onClick = { menuOpen = true }, enabled = openingTitle == null) { Text("⋮", fontSize = 22.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                                    DropdownMenu(
                                        expanded = menuOpen,
                                        onDismissRequest = { menuOpen = false },
                                        shape = RoundedCornerShape(8.dp),
                                        containerColor = ComposeColor(0xFF1B2838)
                                    ) {
                                        val preparingThis = prep.running || prep.waiting
                                        val isMedia = file.extension.lowercase() in mediaExtensions
                                        val hasAudio = remember(menuOpen, prep.completed) { AudioCache(this@MainActivity).sizeOf(file.name) > 0 }
                                        DropdownMenuItem(text = { Text("Move to folder", fontSize = 18.sp, color = ComposeColor(0xFFE7ECF3)) }, onClick = { menuOpen = false; moveFile = file })
                                        if (!isMedia) {
                                        DropdownMenuItem(
                                            text = {
                                                Column {
                                                    Text(if (prep.waiting) "Cancel (waiting in line)" else if (preparingThis) "Stop preparing (${percentText(prep.done, prep.total)})" else "Prepare audio", fontSize = 18.sp, color = ComposeColor(0xFFE7ECF3))
                                                    if (prep.running) {
                                                        LinearProgressIndicator(
                                                            progress = { prep.done.toFloat() / prep.total.coerceAtLeast(1) },
                                                            modifier = Modifier.padding(top = 6.dp).width(200.dp)
                                                        )
                                                    }
                                                }
                                            },
                                            onClick = {
                                                menuOpen = false
                                                if (preparingThis) {
                                                    playbackService?.cancelPreparing(file.name)
                                                } else if (voiceId < 0) {
                                                    android.widget.Toast.makeText(this@MainActivity, "Open a document and choose the Adam voice in Settings first.", android.widget.Toast.LENGTH_LONG).show()
                                                } else {
                                                    openSavedFile(file, prepareOnly = true)
                                                }
                                            }
                                        )
                                        DropdownMenuItem(
                                            text = { Text(if (smoothPlay) "Smooth play: on (tap to turn off)" else "Smooth play: off (tap to prepare audio)", fontSize = 18.sp, color = ComposeColor(0xFFE7ECF3)) },
                                            onClick = {
                                                menuOpen = false
                                                smoothPlay = !smoothPlay
                                                prefs.edit().putBoolean("smooth_play", smoothPlay).apply()
                                                if (smoothPlay && voiceId >= 0 && !preparingThis && !hasAudio) {
                                                    // Turning it on makes the audio now, like "Prepare audio".
                                                    // You can leave the app; a notification says when it is ready.
                                                    openSavedFile(file, prepareOnly = true)
                                                } else {
                                                    android.widget.Toast.makeText(
                                                        this@MainActivity,
                                                        when {
                                                            !smoothPlay -> "Smooth play off: starts at once"
                                                            voiceId < 0 -> "Smooth play on. Choose the Adam voice in Settings to prepare audio."
                                                            else -> "Smooth play on: this document's audio is already prepared or preparing"
                                                        },
                                                        android.widget.Toast.LENGTH_SHORT
                                                    ).show()
                                                }
                                            }
                                        )
                                        }
                                        if (hasAudio) {
                                            DropdownMenuItem(text = { Text("Delete prepared audio", fontSize = 18.sp, color = ComposeColor(0xFFE7ECF3)) }, onClick = {
                                                menuOpen = false
                                                if (preparingThis) playbackService?.cancelPreparing(file.name)
                                                AudioCache(this@MainActivity).delete(file.name)
                                            })
                                        }
                                        DropdownMenuItem(text = { Text("Delete", fontSize = 18.sp, color = ComposeColor(0xFFE7ECF3)) }, onClick = { menuOpen = false; deleteFile = file })
                                    }
                                }
                                IconButton(onClick = { deleteFile = file }, enabled = openingTitle == null) { TrashIcon(Modifier.size(22.dp)) }
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                    }
                }
                openingTitle?.let { currentTitle ->
                    ElevatedCard(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 8.dp)
                    ) {
                        Column(Modifier.padding(12.dp)) {
                            val progress = ocrProgress
                            if (progress != null) {
                                Text(
                                    "Scanning text (OCR): $currentTitle",
                                    style = MaterialTheme.typography.titleSmall
                                )
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    "Page ${progress.currentPdfPage} of ${progress.totalPdfPages} (${progress.processedOcrPages}/${progress.totalOcrPages} scanned)",
                                    style = MaterialTheme.typography.bodySmall
                                )
                                Spacer(Modifier.height(8.dp))
                                LinearProgressIndicator(
                                    progress = {
                                        progress.processedOcrPages.toFloat() / progress.totalOcrPages.coerceAtLeast(1)
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                )
                            } else {
                                Text(
                                    "Opening $currentTitle…",
                                    style = MaterialTheme.typography.titleSmall
                                )
                                Spacer(Modifier.height(8.dp))
                                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            }
                            Spacer(Modifier.height(4.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End
                            ) {
                                TextButton(onClick = { openJob?.cancel() }) {
                                    Text("Cancel")
                                }
                            }
                        }
                    }
                }
                if (visibleFiles.isEmpty()) Text(if (searchQuery.isBlank()) "No documents here yet. Import a file or paste text." else "No matches.")
                Button(
                    onClick = {
                        documentPicker.launch(
                            arrayOf(
                                "application/pdf",
                                "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                                "application/epub+zip",
                                "audio/*",
                                "video/*"
                            )
                        )
                    },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp).height(46.dp),
                    enabled = !importing && openingTitle == null,
                    shape = RoundedCornerShape(18.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = ComposeColor(0xFF55A9ED), contentColor = ComposeColor(0xFF142B46)),
                    contentPadding = PaddingValues(0.dp)
                    ) { Icon(Icons.Filled.FileUpload, null); Spacer(Modifier.width(10.dp)); Text(if (importing) "Importing…" else "Import Document") }
                Spacer(Modifier.height(8.dp))
                Button(
                    onClick = { message = paste(selectedFolder.takeUnless { it == "__unfiled__" }.orEmpty()); files = saved() },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp).height(44.dp),
                    enabled = openingTitle == null,
                    shape = RoundedCornerShape(18.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = ComposeColor(0xFF008F80), contentColor = ComposeColor(0xFFC9F0E9))
                ) {
                    Text("⎘  Paste from Clipboard")
                }
                deleteFile?.let { file -> AlertDialog(
                    onDismissRequest = { deleteFile = null },
                    title = { Text("Delete document?") }, text = { Text(title(file)) },
                    confirmButton = { TextButton(onClick = {
                        file.delete()
                        clearFileMetadata(file.name)
                        lastOpenedFileName = getLastOpenedFileName()
                        files = saved()
                        deleteFile = null
                    }) { Text("Delete") } },
                    dismissButton = { TextButton(onClick = { deleteFile = null }) { Text("Cancel") } }
                ) }
                if (folderDialog) AlertDialog(
                    onDismissRequest = { folderDialog = false }, title = { Text("New folder") },
                    text = { OutlinedTextField(value = newFolderName, onValueChange = { newFolderName = it }, label = { Text("Folder name") }, singleLine = true) },
                    confirmButton = { TextButton(onClick = { val name = newFolderName.trim(); if (name.isNotEmpty()) { folderList = (folderList + name).distinct().sorted(); saveFolders(folderList); selectedFolder = name }; newFolderName = ""; folderDialog = false }) { Text("Create") } },
                    dismissButton = { TextButton(onClick = { folderDialog = false }) { Text("Cancel") } }
                )
                moveFile?.let { file -> AlertDialog(
                    onDismissRequest = { moveFile = null }, title = { Text("Move document") },
                    text = { Column {
                        TextButton(onClick = { prefs.edit().remove("folder_${file.name}").apply(); files = saved(); moveFile = null }) { Text("All folders") }
                        TextButton(onClick = { prefs.edit().putString("folder_${file.name}", "").apply(); files = saved(); moveFile = null }) { Text("Unfiled") }
                        folderList.forEach { folder -> TextButton(onClick = { prefs.edit().putString("folder_${file.name}", folder).apply(); files = saved(); moveFile = null }) { Text(folder) } }
                    } }, confirmButton = {}, dismissButton = { TextButton(onClick = { moveFile = null }) { Text("Cancel") } }
                ) }
                message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                // Progress of audio being prepared, always visible at the bottom of the library.
                val active = prepareStates.values.filter { it.running || it.waiting }
                if (active.isNotEmpty()) {
                    Card(modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            active.forEach { st ->
                                val name = files.firstOrNull { it.name == st.file }?.let { title(it) } ?: st.file
                                if (st.running) {
                                    Text("Preparing audio: $name", style = MaterialTheme.typography.bodyMedium, maxLines = 1)
                                    LinearProgressIndicator(
                                        progress = { st.done.toFloat() / st.total.coerceAtLeast(1) },
                                        modifier = Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 4.dp)
                                    )
                                    Text(percentText(st.done, st.total), style = MaterialTheme.typography.bodySmall)
                                } else {
                                    Text("Waiting in line: $name", style = MaterialTheme.typography.bodySmall, maxLines = 1)
                                }
                            }
                        }
                    }
                }
            } else {
                val doc = open!!
                val currentFile = openFile
                val isPdf = currentFile?.extension.equals("pdf", true)
                val lines = remember(doc) { doc.chapters.flatMap { it.sentences } }
                val chapterRanges = remember(doc) { buildChapterRanges(doc.chapters) }
                val maxPage = remember(lines) { lines.maxOfOrNull { it.page } ?: 0 }

                var bookmarks by remember(currentFile?.name) {
                    mutableStateOf(currentFile?.let { loadBookmarks(it.name) } ?: emptyList())
                }
                var showBookmarksDialog by remember { mutableStateOf(false) }
                var showChaptersDialog by remember { mutableStateOf(false) }
                var showGoToPageDialog by remember { mutableStateOf(false) }
                var showPdfViewer by remember { mutableStateOf(false) }
                var pdfViewerPage by remember { mutableStateOf(1) }

                // Persist reading position whenever index advances.
                LaunchedEffect(playbackState.index, currentFile?.name) {
                    val fileName = currentFile?.name ?: return@LaunchedEffect
                    if (lines.isNotEmpty()) {
                        saveResumeIndex(fileName, playbackState.index.coerceIn(lines.indices))
                    }
                }

                val currentSentence = lines.getOrNull(playbackState.index)
                val currentPage = currentSentence?.page?.takeIf { it > 0 } ?: 1
                val currentChapter = chapterRanges.firstOrNull {
                    playbackState.index in it.startIndex..it.endIndex
                }

                val close = {
                    currentFile?.name?.let { saveResumeIndex(it, playbackState.index) }
                    playbackService?.stopPlaybackAndService()
                    open = null
                    openFile = null
                }

                if (showPdfViewer && isPdf && currentFile != null) {
                    BackHandler { showPdfViewer = false }
                    ZoomablePdfPageScreen(
                        file = currentFile,
                        initialPage = pdfViewerPage,
                        onPageChanged = { pdfViewerPage = it },
                        onReadFromPage = { page ->
                            val targetIdx = lines.indexOfFirst { it.page >= page }
                                .let { if (it >= 0) it else lines.lastIndex }
                            if (targetIdx >= 0) {
                                playbackService?.seekTo(targetIdx)
                            }
                            showPdfViewer = false
                        },
                        onClose = { showPdfViewer = false }
                    )
                } else {
                    BackHandler { close() }
                    val darkReader = MaterialTheme.colorScheme.background.luminance() < 0.5f
                    Row(Modifier.fillMaxWidth().height(44.dp).background(MaterialTheme.colorScheme.primaryContainer), verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = close) { Icon(Icons.Filled.ArrowBack, "Back") }
                        Text(doc.title, Modifier.weight(1f), textAlign = TextAlign.Center, maxLines = 2,
                            overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                        FilledTonalIconButton(onClick = { showReaderSettings = true }, modifier = Modifier.size(36.dp), shape = CircleShape,
                            colors = IconButtonDefaults.filledTonalIconButtonColors(containerColor = ComposeColor(0xFF24364B), contentColor = ComposeColor(0xFF7CC4FA))) { Icon(Icons.Filled.Tune, "Settings", Modifier.size(18.dp)) }
                    }
                    Row(Modifier.fillMaxWidth().height(36.dp), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                        val isBookmarked = bookmarks.any { it.index == playbackState.index }
                        IconButton(enabled = lines.isNotEmpty(), onClick = {
                            val fileName = currentFile?.name ?: return@IconButton
                            val idx = playbackState.index
                            val updated = if (isBookmarked) bookmarks.filterNot { it.index == idx }
                            else bookmarks + Bookmark(idx, currentPage, currentSentence?.text?.take(60).orEmpty())
                            bookmarks = updated.sortedBy { it.index }
                            saveBookmarks(fileName, bookmarks)
                        }) { Icon(if (isBookmarked) Icons.Filled.Bookmark else Icons.Filled.BookmarkBorder, if (isBookmarked) "Remove bookmark" else "Bookmark", tint = MaterialTheme.colorScheme.onBackground) }
                        IconButton(onClick = { showBookmarksDialog = true }) { Icon(Icons.Filled.Bookmarks, "Bookmarks (${bookmarks.size})", tint = MaterialTheme.colorScheme.onBackground) }
                        IconButton(onClick = { showChaptersDialog = true }) { Icon(Icons.Filled.MenuBook, "Chapters", tint = MaterialTheme.colorScheme.onBackground) }
                    }

                    val state = rememberLazyListState()
                    LaunchedEffect(playbackState.index) {
                        if (lines.isNotEmpty()) {
                            state.animateScrollToItem(playbackState.index.coerceIn(lines.indices))
                        }
                    }
                    LazyColumn(Modifier.weight(1f).background(if (darkReader) ComposeColor(0xFF101010) else ComposeColor.White), state) {
                        itemsIndexed(lines) { i, sentence ->
                            val isCurrent = i == playbackState.index
                            val hasMark = bookmarks.any { it.index == i }
                            val color = when {
                                isCurrent -> if (darkReader) ComposeColor(0xFF242424) else MaterialTheme.colorScheme.primaryContainer
                                darkReader -> ComposeColor(0xFF101010)
                                else -> ComposeColor.White
                            }
                            val prefix = buildString {
                                if (hasMark) append("[★] ")
                            }
                            Text(
                                prefix + sentence.text,
                                Modifier.fillMaxWidth().background(color)
                                    .clickable {
                                        PlaybackService.start(this@MainActivity)
                                        playbackService?.playFrom(i)
                                    }.padding(horizontal = 6.dp, vertical = 3.dp),
                                fontSize = readerFontSize.sp,
                                fontFamily = FontFamily.Serif,
                                lineHeight = (readerFontSize * 1.48f).sp
                            )
                        }
                    }

                    CompositionLocalProvider(LocalContentColor provides ComposeColor(0xFFE7ECF3)) {
                    Column(Modifier.fillMaxWidth().background(ComposeColor.Black, RectangleShape).padding(top = 6.dp)) {
                    LinearProgressIndicator(
                        progress = { (playbackState.index + 1f) / lines.size.coerceAtLeast(1) },
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp), color = ComposeColor(0xFF55A9ED), trackColor = ComposeColor(0xFF303B4A)
                    )
                    Text(formatTimeRemaining(playbackState.estimatedRemainingSeconds), Modifier.padding(horizontal = 12.dp), style = MaterialTheme.typography.labelSmall)
                    if (pageProgress >= 0) {
                        // Smooth play: getting the first page ready before it starts.
                        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
                            Text(if (pageProgress > 0) "Preparing the page… $pageProgress%" else "Preparing the page…", style = MaterialTheme.typography.labelSmall)
                            if (pageProgress > 0) {
                                LinearProgressIndicator(progress = { pageProgress / 100f }, modifier = Modifier.fillMaxWidth(), color = ComposeColor(0xFF55A9ED), trackColor = ComposeColor(0xFF303B4A))
                            } else {
                                LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = ComposeColor(0xFF55A9ED), trackColor = ComposeColor(0xFF303B4A))
                            }
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                    val boxShape = RoundedCornerShape(16.dp)
                    if (maxPage > 1) {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            OutlinedButton(onClick = { showGoToPageDialog = true }, shape = boxShape, modifier = Modifier.weight(0.4f).height(44.dp), contentPadding = PaddingValues(0.dp), colors = ButtonDefaults.outlinedButtonColors(containerColor = ComposeColor(0xFF111111), contentColor = ComposeColor(0xFFCAD0DA))) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    Text("Page", style = MaterialTheme.typography.labelSmall)
                                    Text("$currentPage/$maxPage")
                                }
                            }
                            Button(onClick = { showGoToPageDialog = true }, shape = boxShape, modifier = Modifier.weight(1f).height(44.dp), colors = ButtonDefaults.buttonColors(containerColor = ComposeColor(0xFF55A9ED), contentColor = ComposeColor(0xFF102C46))) {
                                Icon(Icons.Filled.ChevronRight, null); Text("Go to page")
                            }
                        }
                        Spacer(Modifier.height(4.dp))
                    }
                    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(
                            onClick = { pdfViewerPage = currentPage; showPdfViewer = true },
                            enabled = isPdf, shape = boxShape, modifier = Modifier.weight(1f).height(42.dp),
                            colors = ButtonDefaults.filledTonalButtonColors(containerColor = ComposeColor(0xFF202B3B), contentColor = ComposeColor(0xFFC5CCD5))
                        ) { Icon(Icons.Filled.Description, null); Spacer(Modifier.width(8.dp)); Text("View original page") }
                        val small = IconButtonDefaults.filledTonalIconButtonColors(containerColor = ComposeColor(0xFF151821), contentColor = ComposeColor(0xFFC5CCD5))
                        Box {
                            var sleepMenu by remember { mutableStateOf(false) }
                            FilledTonalIconButton(onClick = { sleepMenu = true }, shape = boxShape, modifier = Modifier.size(48.dp, 42.dp), colors = small) { Icon(Icons.Filled.Alarm, "Sleep timer", Modifier.size(22.dp)) }
                            DropdownMenu(expanded = sleepMenu, onDismissRequest = { sleepMenu = false }) {
                                listOf(10, 15, 30, 60, 0).forEach { mins ->
                                    DropdownMenuItem(
                                        text = { Text(if (mins == 0) "Timer off" else "$mins minutes") },
                                        onClick = { playbackService?.setSleepTimer(mins.takeIf { it > 0 }); sleepMenu = false }
                                    )
                                }
                            }
                        }
                        FilledTonalIconButton(onClick = {
                            val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                                .putExtra(Intent.EXTRA_TEXT, "${doc.title}\n\n${currentSentence?.text.orEmpty()}")
                            startActivity(Intent.createChooser(send, "Share"))
                        }, shape = boxShape, modifier = Modifier.size(42.dp), colors = small) { Icon(Icons.Filled.Share, "Share") }
                    }
                    playbackState.sleepTimerRemainingSeconds?.let { Text("Sleep in ${formatCountdown(it)}", Modifier.padding(horizontal = 12.dp), style = MaterialTheme.typography.labelSmall) }
                    Spacer(Modifier.height(0.dp))
                    HorizontalDivider(thickness = 1.dp, color = ComposeColor(0xFF2B4A66))
                    Row(
                        Modifier.fillMaxWidth()
                            .background(ComposeColor(0xFF1A2938), RectangleShape)
                            .navigationBarsPadding()
                            .padding(vertical = 14.dp, horizontal = 12.dp),
                        horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically
                    ) {
                        val on = lines.isNotEmpty()
                        val playerButtonColors = IconButtonDefaults.filledTonalIconButtonColors(
                            containerColor = ComposeColor(0xFF263849), contentColor = ComposeColor(0xFFD6E0EB)
                        )
                        FilledTonalIconButton(onClick = { PlaybackService.start(this@MainActivity); playbackService?.previous() }, enabled = on, modifier = Modifier.size(44.dp), shape = CircleShape, colors = playerButtonColors) { Icon(Icons.Filled.SkipPrevious, "Previous") }
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            FilledTonalIconButton(onClick = { playbackService?.skipSeconds(-30) }, enabled = on, modifier = Modifier.size(48.dp), shape = CircleShape, colors = playerButtonColors) { Icon(Icons.Filled.Replay30, "Back 30 seconds") }
                            Spacer(Modifier.height(4.dp))
                            Text("-30 s", style = MaterialTheme.typography.labelSmall, color = ComposeColor(0xFFB7C0CE))
                        }
                        FilledIconButton(onClick = {
                            if (playbackState.playing) playbackService?.pause()
                            else { PlaybackService.start(this@MainActivity); playbackService?.playFrom(playbackState.index) }
                        }, enabled = on, modifier = Modifier.size(72.dp), shape = CircleShape,
                            colors = IconButtonDefaults.filledIconButtonColors(containerColor = ComposeColor(0xFF55A9ED), contentColor = ComposeColor(0xFF102C46))) {
                            Icon(if (playbackState.playing) Icons.Filled.Pause else Icons.Filled.PlayArrow, "Play or pause", Modifier.size(36.dp))
                        }
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            FilledTonalIconButton(onClick = { playbackService?.skipSeconds(30) }, enabled = on, modifier = Modifier.size(48.dp), shape = CircleShape, colors = playerButtonColors) { Icon(Icons.Filled.Forward30, "Forward 30 seconds") }
                            Spacer(Modifier.height(4.dp))
                            Text("+30 s", style = MaterialTheme.typography.labelSmall, color = ComposeColor(0xFFB7C0CE))
                        }
                        FilledTonalIconButton(onClick = { PlaybackService.start(this@MainActivity); playbackService?.next() }, enabled = on, modifier = Modifier.size(44.dp), shape = CircleShape, colors = playerButtonColors) { Icon(Icons.Filled.SkipNext, "Next") }
                    }
                    }
                    }

                    var version by remember { mutableIntStateOf(0) }
                    var before by remember { mutableStateOf(emptyMap<String, Any?>()) }
                    LaunchedEffect(showReaderSettings) { if (showReaderSettings) before = prefs.all.toMap() }
                    // Writes a set of setting values and applies them to the screen and the voice.
                    fun apply(values: Map<String, Any?>) {
                        voiceId = values["voice_id"] as? Int ?: DEFAULT_VOICE
                        speechRate = values["speech_rate"] as? Float ?: 1f
                        readerFontSize = values["reader_font_size"] as? Int ?: 20
                        prefs.edit().putFloat("speech_rate", speechRate).putInt("reader_font_size", readerFontSize)
                            .putFloat("pitch", values["pitch"] as? Float ?: 1f)
                            .putBoolean("skip_numbers", values["skip_numbers"] as? Boolean ?: false)
                            .putBoolean("skip_captions", values["skip_captions"] as? Boolean ?: false).apply()
                        prefs.edit().putInt("voice_id", voiceId).apply()
                        playbackService?.setSpeechRate(speechRate)
                        playbackService?.setVoice(voiceId)
                        onTheme(values["theme_choice"] as? Int ?: -1)
                        version++
                    }
                    if (showReaderSettings) AlertDialog(
                        onDismissRequest = { showReaderSettings = false },
                        shape = RoundedCornerShape(28.dp),
                        title = { Text("Settings", fontFamily = FontFamily.Serif, fontSize = 29.sp) },
                        text = {
                            key(version) {
                            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("Voice")
                                Box {
                                    var voiceMenu by remember { mutableStateOf(false) }
                                    OutlinedButton(onClick = { voiceMenu = true }, shape = RoundedCornerShape(10.dp), modifier = Modifier.fillMaxWidth().height(64.dp),
                                        border = androidx.compose.foundation.BorderStroke(1.dp, ComposeColor(0xFF566579))) {
                                        Text(VOICES.firstOrNull { it.second == voiceId }?.first ?: "Phone voice", Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurface)
                                        Icon(Icons.Filled.ArrowDropDown, null)
                                    }
                                    DropdownMenu(expanded = voiceMenu, onDismissRequest = { voiceMenu = false }) {
                                        VOICES.forEach { (label, id) ->
                                            DropdownMenuItem(text = { Text(label) }, onClick = {
                                                voiceId = id; prefs.edit().putInt("voice_id", id).apply(); playbackService?.setVoice(id); voiceMenu = false
                                            })
                                        }
                                    }
                                }
                                Text("Reading speed   ${"%.1f".format(speechRate)}×")
                                Slider(
                                    value = speechRate,
                                    onValueChange = { value -> speechRate = value; prefs.edit().putFloat("speech_rate", value).apply(); playbackService?.setSpeechRate(value) },
                                    valueRange = 0.5f..2f,
                                    steps = 14,
                                    colors = SliderDefaults.colors(inactiveTrackColor = MaterialTheme.colorScheme.surfaceVariant)
                                )
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text("0.5×", style = MaterialTheme.typography.labelSmall)
                                    Text("1.0×", style = MaterialTheme.typography.labelSmall)
                                    Text("2.0×", style = MaterialTheme.typography.labelSmall)
                                }
                                var pitch by remember { mutableFloatStateOf(prefs.getFloat("pitch", 1f)) }
                                Text("Pitch")
                                Slider(value = pitch, onValueChange = { pitch = it; prefs.edit().putFloat("pitch", it).apply() }, valueRange = 0.5f..1.5f, steps = 9,
                                    colors = SliderDefaults.colors(inactiveTrackColor = MaterialTheme.colorScheme.surfaceVariant))
                                Text("Text size")
                                val sizes = listOf(16, 20, 24, 28)
                                Segmented(listOf("Small", "Medium", "Large", "Extra Large"), sizes.indexOf(readerFontSize), preview = true) {
                                    readerFontSize = sizes[it]; prefs.edit().putInt("reader_font_size", sizes[it]).apply()
                                }
                                Text("Appearance")
                                var themePick by remember { mutableIntStateOf(prefs.getInt("theme_choice", -1) + 1) }
                                Segmented(listOf("System", "Light", "Dark"), themePick) { themePick = it; onTheme(it - 1) }
                                listOf("skip_numbers" to "Skip paragraph numbers", "skip_captions" to "Skip figure and table captions").forEach { (key, label) ->
                                    var on by remember { mutableStateOf(prefs.getBoolean(key, false)) }
                                    SwitchRow(label, on) { on = it; prefs.edit().putBoolean(key, it).apply() }
                                }
                                OutlinedButton(
                                    onClick = { try { startActivity(Intent("com.android.settings.TTS_SETTINGS")) } catch (_: Exception) { startActivity(Intent(Settings.ACTION_SETTINGS)) } },
                                    modifier = Modifier.fillMaxWidth()
                                ) { Text("Language and voice settings  ›") }
                            }
                            }
                        },
                        confirmButton = {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                                TextButton(onClick = { apply(emptyMap()) }) { Text("Default") }
                                TextButton(onClick = { apply(before); showReaderSettings = false }) { Text("Cancel") }
                                TextButton(onClick = { showReaderSettings = false }) { Text("Save") }
                            }
                        }
                    )

                    if (showGoToPageDialog && maxPage > 1) {
                        GoToPageDialog(
                            currentPage = currentPage,
                            maxPage = maxPage,
                            onDismiss = { showGoToPageDialog = false },
                            onConfirm = { targetPage ->
                                val targetIdx = lines.indexOfFirst { it.page >= targetPage }
                                    .let { if (it >= 0) it else lines.lastIndex }
                                if (targetIdx >= 0) {
                                    playbackService?.seekTo(targetIdx)
                                }
                                showGoToPageDialog = false
                            }
                        )
                    }

                    if (showChaptersDialog) {
                        AlertDialog(
                            onDismissRequest = { showChaptersDialog = false },
                            title = { Text("Chapters (${chapterRanges.size})") },
                            text = {
                                LazyColumn(Modifier.heightIn(max = 360.dp)) {
                                    itemsIndexed(chapterRanges) { _, ch ->
                                        val chCount = (ch.endIndex - ch.startIndex + 1).coerceAtLeast(1)
                                        val progress = when {
                                            playbackState.index > ch.endIndex -> 1f
                                            playbackState.index < ch.startIndex -> 0f
                                            else -> (playbackState.index - ch.startIndex + 1).toFloat() / chCount
                                        }
                                        Column(
                                            Modifier
                                                .fillMaxWidth()
                                                .clickable {
                                                    playbackService?.seekTo(ch.startIndex)
                                                    showChaptersDialog = false
                                                }
                                                .padding(vertical = 8.dp)
                                        ) {
                                            Row(
                                                Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.SpaceBetween
                                            ) {
                                                Text(
                                                    ch.title,
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                    modifier = Modifier.weight(1f)
                                                )
                                                Spacer(Modifier.width(8.dp))
                                                Text(
                                                    "${(progress * 100).roundToInt()}%",
                                                    style = MaterialTheme.typography.labelSmall
                                                )
                                            }
                                            Spacer(Modifier.height(4.dp))
                                            LinearProgressIndicator(
                                                progress = { progress },
                                                modifier = Modifier.fillMaxWidth()
                                            )
                                        }
                                    }
                                }
                            },
                            confirmButton = {
                                TextButton(onClick = { showChaptersDialog = false }) { Text("Close") }
                            }
                        )
                    }

                    if (showBookmarksDialog) {
                        AlertDialog(
                            onDismissRequest = { showBookmarksDialog = false },
                            title = { Text("Bookmarks (${bookmarks.size})") },
                            text = {
                                if (bookmarks.isEmpty()) {
                                    Text("No bookmarks yet. Tap Bookmark while reading to save your place.")
                                } else {
                                    LazyColumn(Modifier.heightIn(max = 360.dp)) {
                                        itemsIndexed(bookmarks) { _, bm ->
                                            Row(
                                                Modifier
                                                    .fillMaxWidth()
                                                    .clickable {
                                                        playbackService?.seekTo(bm.index)
                                                        showBookmarksDialog = false
                                                    }
                                                    .padding(vertical = 6.dp),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Column(Modifier.weight(1f)) {
                                                    val meta = if (bm.page > 0) "Page ${bm.page} • Part ${bm.index + 1}"
                                                    else "Part ${bm.index + 1}"
                                                    Text(meta, style = MaterialTheme.typography.labelMedium)
                                                    if (bm.label.isNotBlank()) {
                                                        Text(
                                                            bm.label,
                                                            style = MaterialTheme.typography.bodySmall,
                                                            maxLines = 2,
                                                            overflow = TextOverflow.Ellipsis
                                                        )
                                                    }
                                                }
                                                TextButton(
                                                    onClick = {
                                                        val fileName = currentFile?.name ?: return@TextButton
                                                        val updated = bookmarks.filterNot { it.index == bm.index }
                                                        bookmarks = updated
                                                        saveBookmarks(fileName, updated)
                                                    }
                                                ) { Text("Remove") }
                                            }
                                        }
                                    }
                                }
                            },
                            confirmButton = {
                                TextButton(onClick = { showBookmarksDialog = false }) { Text("Close") }
                            }
                        )
                    }
                }
            }
        }
    }

    @Composable
    private fun GoToPageDialog(
        currentPage: Int,
        maxPage: Int,
        onDismiss: () -> Unit,
        onConfirm: (Int) -> Unit
    ) {
        var input by remember { mutableStateOf(currentPage.toString()) }
        val parsed = input.trim().toIntOrNull()
        val valid = parsed != null && parsed in 1..maxPage

        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("Go to page (1–$maxPage)") },
            text = {
                OutlinedTextField(
                    value = input,
                    onValueChange = { value ->
                        if (value.all { it.isDigit() }) input = value
                    },
                    singleLine = true,
                    label = { Text("Page number") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    isError = input.isNotEmpty() && !valid
                )
            },
            confirmButton = {
                TextButton(
                    onClick = { if (valid) onConfirm(parsed!!) },
                    enabled = valid
                ) { Text("Go") }
            },
            dismissButton = {
                TextButton(onClick = onDismiss) { Text("Cancel") }
            }
        )
    }

    @Composable
    private fun ZoomablePdfPageScreen(
        file: File,
        initialPage: Int,
        onPageChanged: (Int) -> Unit,
        onReadFromPage: (Int) -> Unit,
        onClose: () -> Unit
    ) {
        var totalPages by remember { mutableIntStateOf(1) }
        var pageNumber by remember { mutableIntStateOf(initialPage.coerceAtLeast(1)) }
        var sliderPage by remember { mutableFloatStateOf(initialPage.coerceAtLeast(1).toFloat()) }
        var renderedBitmap by remember { mutableStateOf<Bitmap?>(null) }
        var rendering by remember { mutableStateOf(true) }
        var renderError by remember { mutableStateOf<String?>(null) }
        var showGoToDialog by remember { mutableStateOf(false) }

        var scale by remember { mutableFloatStateOf(1f) }
        var offset by remember { mutableStateOf(Offset.Zero) }
        var containerSize by remember { mutableStateOf(IntSize.Zero) }

        LaunchedEffect(file, pageNumber) {
            rendering = true
            renderError = null
            scale = 1f
            offset = Offset.Zero
            try {
                val (count, bmp) = withContext(Dispatchers.IO) {
                    ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                        PdfRenderer(pfd).use { renderer ->
                            val count = renderer.pageCount.coerceAtLeast(1)
                            val targetIdx = (pageNumber - 1).coerceIn(0, count - 1)
                            val bitmap = renderer.openPage(targetIdx).use { page ->
                                val maxDim = 2048
                                val rawW = (page.width * 2.2f).toInt().coerceAtLeast(1)
                                val rawH = (page.height * 2.2f).toInt().coerceAtLeast(1)
                                val longest = max(rawW, rawH)
                                val factor = if (longest > maxDim) maxDim.toFloat() / longest else 1f
                                val w = (rawW * factor).toInt().coerceAtLeast(1)
                                val h = (rawH * factor).toInt().coerceAtLeast(1)
                                Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also {
                                    it.eraseColor(Color.WHITE)
                                    page.render(it, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                }
                            }
                            count to bitmap
                        }
                    }
                }
                totalPages = count
                val clampedPage = pageNumber.coerceIn(1, count)
                if (clampedPage != pageNumber) pageNumber = clampedPage
                sliderPage = pageNumber.toFloat()
                onPageChanged(pageNumber)
                // Not recycled by hand: the old page may still be on screen for one more frame.
                renderedBitmap = bmp
            } catch (e: Exception) {
                renderError = e.message ?: "Unable to render this PDF page."
            } finally {
                rendering = false
            }
        }

        Column(Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                TextButton(onClick = onClose) { Text("Text View") }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (scale > 1.01f) {
                        TextButton(onClick = { scale = 1f; offset = Offset.Zero }) {
                            Text("Reset (${String.format("%.1f", scale)}x)")
                        }
                    }
                    TextButton(onClick = { onReadFromPage(pageNumber) }) {
                        Text("Read Page")
                    }
                }
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clipToBounds()
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .onSizeChanged { containerSize = it }
                    .pointerInput(Unit) {
                        detectTapGestures(
                            onDoubleTap = {
                                if (scale > 1.1f) {
                                    scale = 1f
                                    offset = Offset.Zero
                                } else {
                                    scale = 2.5f
                                }
                            }
                        )
                    }
                    .pointerInput(containerSize) {
                        detectTransformGestures { _, pan, zoom, _ ->
                            val newScale = (scale * zoom).coerceIn(1f, 5f)
                            val maxX = ((containerSize.width * (newScale - 1f)) / 2f).coerceAtLeast(0f)
                            val maxY = ((containerSize.height * (newScale - 1f)) / 2f).coerceAtLeast(0f)
                            scale = newScale
                            offset = if (newScale <= 1f) {
                                Offset.Zero
                            } else {
                                Offset(
                                    x = (offset.x + pan.x).coerceIn(-maxX, maxX),
                                    y = (offset.y + pan.y).coerceIn(-maxY, maxY)
                                )
                            }
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                val bmp = renderedBitmap
                when {
                    renderError != null -> Text(renderError!!, style = MaterialTheme.typography.bodyMedium)
                    bmp != null -> {
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = "PDF page $pageNumber",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .fillMaxSize()
                                .graphicsLayer(
                                    scaleX = scale,
                                    scaleY = scale,
                                    translationX = offset.x,
                                    translationY = offset.y
                                )
                        )
                    }
                }
                if (rendering) {
                    CircularProgressIndicator()
                }
            }

            if (totalPages > 1) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(onClick = { showGoToDialog = true }) {
                        Text("Page ${sliderPage.roundToInt()} / $totalPages")
                    }
                    Slider(
                        value = sliderPage,
                        onValueChange = { sliderPage = it },
                        onValueChangeFinished = {
                            pageNumber = sliderPage.roundToInt().coerceIn(1, totalPages)
                        },
                        valueRange = 1f..totalPages.toFloat(),
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedButton(
                    onClick = { if (pageNumber > 1) pageNumber -= 1 },
                    enabled = pageNumber > 1
                ) { Text("Prev Page") }
                TextButton(onClick = { showGoToDialog = true }) {
                    Text("Go to Page ($pageNumber/$totalPages)")
                }
                OutlinedButton(
                    onClick = { if (pageNumber < totalPages) pageNumber += 1 },
                    enabled = pageNumber < totalPages
                ) { Text("Next Page") }
            }
        }

        if (showGoToDialog) {
            GoToPageDialog(
                currentPage = pageNumber,
                maxPage = totalPages,
                onDismiss = { showGoToDialog = false },
                onConfirm = { target ->
                    pageNumber = target
                    sliderPage = target.toFloat()
                    showGoToDialog = false
                }
            )
        }
    }
}

private fun percentText(done: Int, total: Int): String =
    String.format(java.util.Locale.US, "%.1f%%", done * 100.0 / total.coerceAtLeast(1))
