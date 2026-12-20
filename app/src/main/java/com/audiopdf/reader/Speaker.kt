package com.audiopdf.reader

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.widget.Toast
import com.k2fsa.sherpa.onnx.GeneratedAudio
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import java.io.File
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipInputStream
import kotlin.concurrent.thread
import kotlin.math.abs

/** Voice ids match the speaker order in kokoro-en-v0_19. -1 means the phone's own voice. */
val VOICES: List<Pair<String, Int>> = listOf(
    "Phone voice" to -1,
    "Adam (US male)" to 5
)

const val DEFAULT_VOICE = 5

/** One piece of finished sound. `last` marks the end of the document. */
private class Clip(val index: Int, val pcm: ShortArray?, val last: Boolean = false)

/** Saved audio is always made at this rate. */
private const val SAVED_RATE = 24000

private const val MAX_CHUNK = 160

/** Breaks a paragraph into short pieces so the voice can start each one quickly. */
private fun chunks(text: String): List<String> {
    val clean = text
        .replace(Regex("[()\\[\\]{}]"), ", ")
        .replace(Regex("\\.{2,}"), ".")
        .replace(Regex("\\s*,(\\s*,)+"), ",")
        .replace(Regex("\\s+([,.;:!?])"), "$1")
        .replace(Regex("\\s+"), " ")
        .trim(' ', ',')

    val result = mutableListOf<String>()
    var current = ""
    for (sentence in clean.split(Regex("(?<=[.!?;:])\\s+"))) {
        var rest = sentence
        val parts = mutableListOf<String>()
        while (rest.length > MAX_CHUNK) {
            var cut = rest.lastIndexOf(", ", MAX_CHUNK - 1) + 1
            if (cut < MAX_CHUNK / 3) cut = rest.lastIndexOf(' ', MAX_CHUNK)
            if (cut <= 0) cut = MAX_CHUNK
            parts.add(rest.substring(0, cut).trim())
            rest = rest.substring(cut).trim()
        }
        parts.add(rest)
        for (part in parts) {
            if (current.isNotEmpty() && current.length + part.length + 1 > MAX_CHUNK) {
                result.add(current)
                current = ""
            }
            current = if (current.isEmpty()) part else "$current $part"
        }
    }
    if (current.isNotEmpty()) result.add(current)
    // Skip pieces that are only punctuation.
    return result.filter { piece -> piece.any { it.isLetterOrDigit() } }
}

class Speaker(
    context: Context,
    private val onStateChanged: (index: Int, playing: Boolean) -> Unit = { _, _ -> }
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private var sentences: List<Sentence> = emptyList()
    private var ready = false
    private var pendingPlay = false
    @Volatile private var speechRate = 1.0f
    @Volatile private var voice = DEFAULT_VOICE
    private var neuralFailed = false
    private val cache = AudioCache(appContext)
    private var documentKey = ""
    @Volatile private var sampleRate = SAVED_RATE
    @Volatile private var liveTrack: AudioTrack? = null
    private val prepareToken = AtomicInteger(0)
    @Volatile var preparing: Boolean = false
        private set

    /**
     * Called once "Smooth play" has the first page ready. Return false to stay paused
     * (for example when the user has left the app and should be told with a notification).
     */
    var onGateReady: (() -> Boolean)? = null

    /** True when playback first prepares a page ("Smooth play" on, neural voice). */
    fun usesSmoothGate(): Boolean = prefs.getBoolean("smooth_play", false) && usingNeural

    /** Progress of "Smooth play" getting the first page ready: (active, percent). */
    var onPageProgress: ((active: Boolean, percent: Int) -> Unit)? = null

    // Every start or stop bumps the token, which tells older worker threads to quit.
    private val token = AtomicInteger(0)
    private val engineLock = Any()
    private var engine: OfflineTts? = null
    private var released = false

    var index: Int = 0
        private set
    @Volatile var playing: Boolean = false
        private set

    private var tts: TextToSpeech? = null

    private val usingNeural: Boolean
        get() = voice >= 0 && !neuralFailed

    init {
        tts = TextToSpeech(appContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale.getDefault()
                tts?.setSpeechRate(speechRate)
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}

                    override fun onDone(utteranceId: String?) {
                        mainHandler.post {
                            if (!playing || usingNeural) return@post
                            val next = (utteranceId?.toIntOrNull() ?: index) + 1
                            if (next < sentences.size) {
                                index = next
                                onStateChanged(index, true)
                                speakWithPhone()
                            } else {
                                playing = false
                                onStateChanged(index, false)
                            }
                        }
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        mainHandler.post {
                            if (usingNeural) return@post
                            playing = false
                            onStateChanged(index, false)
                        }
                    }
                })
                ready = true
                if (pendingPlay) {
                    pendingPlay = false
                    if (!usingNeural) speakWithPhone()
                }
            }
        }
    }

    fun load(list: List<Sentence>, initialIndex: Int = 0, document: String = "") {
        stop()
        documentKey = document
        sentences = list
        index = if (list.isEmpty()) 0 else initialIndex.coerceIn(list.indices)
        onStateChanged(index, false)
    }

    fun playFrom(startIndex: Int) {
        if (sentences.isEmpty()) return
        index = startIndex.coerceIn(sentences.indices)
        playing = true
        onStateChanged(index, true)
        speakCurrent()
    }

    fun seekTo(targetIndex: Int) {
        if (sentences.isEmpty()) return
        val clamped = targetIndex.coerceIn(sentences.indices)
        if (playing) {
            playFrom(clamped)
        } else {
            index = clamped
            onStateChanged(index, false)
        }
    }

    fun setSpeechRate(rate: Float) {
        speechRate = rate.coerceIn(0.5f, 2.0f)
        tts?.setSpeechRate(speechRate)
        // Saved and live audio are both made at normal speed, so the player does the speeding up.
        liveTrack?.let { track ->
            try { track.playbackParams = track.playbackParams.setSpeed(speechRate) } catch (_: Exception) {}
        }
    }

    fun setVoice(id: Int) {
        if (id == voice && !neuralFailed) return
        voice = id
        neuralFailed = false
        cancelPrepare()
        if (playing) speakCurrent()
    }

    fun stop() {
        token.incrementAndGet()
        onPageProgress?.invoke(false, 0)
        pendingPlay = false
        playing = false
        tts?.stop()
        onStateChanged(index, false)
    }

    fun release() {
        stop()
        cancelPrepare()
        tts?.shutdown()
        tts = null
        // Wait off the main thread for any sentence still being generated.
        thread {
            synchronized(engineLock) {
                released = true
                engine?.release()
                engine = null
            }
        }
    }

    private fun speakCurrent() {
        val run = token.incrementAndGet()
        onPageProgress?.invoke(false, 0)
        tts?.stop()
        if (usingNeural) speakWithKokoro(run) else speakWithPhone()
    }

    private val prefs = appContext.getSharedPreferences("audiopdf_prefs", Context.MODE_PRIVATE)

    /** Applies the two "skip" switches to what is spoken. The screen text is unchanged. */
    private fun currentVariant() =
        AudioVariant(voice, prefs.getBoolean("skip_captions", false), prefs.getBoolean("skip_numbers", false))

    private fun spoken(text: String, variant: AudioVariant = currentVariant()): String {
        if (variant.skipCaptions &&
            Regex("^\\s*(figure|fig\\.|table)\\s*\\d+", RegexOption.IGNORE_CASE).containsMatchIn(text)
        ) return ""
        if (!variant.skipNumbers) return text
        return text.replace(Regex("^\\s*(\\[\\d+\\]|\\(\\d+\\)|\\d+(\\.\\d+)*[.)])\\s+"), "")
    }

    private fun speakWithPhone() {
        if (!ready) {
            pendingPlay = true
            return
        }
        val text = sentences.getOrNull(index)?.text ?: return
        tts?.setPitch(prefs.getFloat("pitch", 1f))
        val words = spoken(text)
        if (words.isBlank()) tts?.playSilentUtterance(1L, TextToSpeech.QUEUE_FLUSH, index.toString())
        else tts?.speak(words, TextToSpeech.QUEUE_FLUSH, null, index.toString())
    }

    private fun speakWithKokoro(run: Int) {
        val list = sentences
        val start = index
        val variant = currentVariant()
        val folder = if (documentKey.isNotEmpty()) cache.folder(documentKey, variant) else null
        val smooth = prefs.getBoolean("smooth_play", false)
        val queue = ArrayBlockingQueue<Clip>(48)
        val madeUpTo = AtomicInteger(-1) // last paragraph whose sound is ready
        fun stale() = token.get() != run

        // Producer: uses saved sound when there is some, otherwise makes it and saves it.
        thread {
            try {
                fun send(clip: Clip) {
                    while (!stale() && !queue.offer(clip, 100, TimeUnit.MILLISECONDS)) Unit
                }
                for (i in start until list.size) {
                    if (stale()) return@thread
                    val saved = folder?.let { cache.read(it, i) }
                    if (saved != null) {
                        if (saved.isNotEmpty()) send(Clip(i, saved))
                    } else {
                        val finished = makeParagraph(i, list[i].text, variant, folder, false, { stale() }) { send(Clip(i, it)) }
                        if (!finished) return@thread
                    }
                    madeUpTo.set(i)
                }
                madeUpTo.set(Int.MAX_VALUE)
                send(Clip(-1, null, true)) // end of document
            } catch (e: Throwable) {
                fallBack(run, e)
            }
        }

        // Consumer: feeds one continuous audio stream and moves the highlight as each piece is heard.
        thread {
            var track: AudioTrack? = null
            try {
                if (smooth && list.isNotEmpty()) {
                    // "Smooth play": get the first page ready before starting.
                    val gate = pageEnd(list, start)
                    val totalChars = (start..gate).sumOf { list[it].text.length }.coerceAtLeast(1)
                    var shown = -1
                    while (!stale() && madeUpTo.get() < gate && queue.remainingCapacity() > 0) {
                        val upTo = madeUpTo.get().coerceAtMost(gate)
                        val madeChars = if (upTo < start) 0 else (start..upTo).sumOf { list[it].text.length }
                        val percent = (madeChars * 100 / totalChars).coerceIn(0, 99)
                        if (percent != shown) {
                            shown = percent
                            mainHandler.post { if (!stale()) onPageProgress?.invoke(true, percent) }
                        }
                        Thread.sleep(100)
                    }
                    mainHandler.post { if (!stale()) onPageProgress?.invoke(false, 0) }
                    if (!stale() && onGateReady?.invoke() == false) {
                        // Page is ready but the user is elsewhere: stay paused, the sound is saved.
                        token.incrementAndGet()
                        mainHandler.post {
                            playing = false
                            onStateChanged(index, false)
                        }
                        return@thread
                    }
                }

                val marks = ArrayDeque<Pair<Long, Int>>() // first frame of a piece, sentence index
                var written = 0L
                var rate = sampleRate
                var lastPitch = Float.NaN
                var lastSpeed = Float.NaN

                fun heard(): Long = (track?.playbackHeadPosition ?: 0).toLong() and 0xFFFFFFFFL
                fun moveHighlight() {
                    if (track == null) return
                    val head = heard()
                    while (marks.isNotEmpty() && marks.first().first <= head) {
                        val idx = marks.removeFirst().second
                        mainHandler.post {
                            if (!stale() && index != idx) {
                                index = idx
                                onStateChanged(index, true)
                            }
                        }
                    }
                }

                while (!stale()) {
                    val clip = queue.poll(100, TimeUnit.MILLISECONDS)
                    if (clip == null) {
                        moveHighlight()
                        continue
                    }
                    if (clip.last) break
                    marks.addLast(written to clip.index)
                    val pcm = clip.pcm ?: continue
                    val t = track ?: createTrack(sampleRate).also {
                        track = it
                        liveTrack = it
                        rate = sampleRate
                        it.play()
                    }
                    val pitch = prefs.getFloat("pitch", 1f)
                    val speed = speechRate
                    if (pitch != lastPitch || speed != lastSpeed) {
                        t.playbackParams = t.playbackParams.setPitch(pitch).setSpeed(speed)
                        lastPitch = pitch
                        lastSpeed = speed
                    }
                    var offset = 0
                    while (offset < pcm.size && !stale()) {
                        val result = t.write(pcm, offset, minOf(2400, pcm.size - offset))
                        if (result < 0) throw IllegalStateException("Audio write failed ($result)")
                        if (result == 0) Thread.sleep(5)
                        offset += result
                        moveHighlight()
                    }
                    written += pcm.size
                }
                // Let the last piece finish playing.
                val deadline = System.currentTimeMillis() + (written - heard()).coerceAtLeast(0) * 1000L / rate * 2 + 1500L
                while (!stale() && heard() < written && System.currentTimeMillis() < deadline) {
                    moveHighlight()
                    Thread.sleep(20)
                }
                mainHandler.post {
                    if (!stale()) {
                        playing = false
                        onStateChanged(index, false)
                    }
                }
            } catch (e: Throwable) {
                fallBack(run, e)
            } finally {
                if (liveTrack === track) liveTrack = null // a newer run may already own it
                // stop() would let a streaming track play out its buffer; pause + flush cuts it at once.
                try { track?.pause(); track?.flush() } catch (_: Throwable) {}
                track?.release()
            }
        }
    }

    /** The last paragraph on the same page, or about a page of text for documents without pages. */
    private fun pageEnd(list: List<Sentence>, from: Int): Int {
        val page = list[from].page
        var end = from
        if (page > 0) {
            while (end + 1 < list.size && list[end + 1].page == page) end++
        } else {
            var chars = list[from].text.length
            while (chars < 3000 && end + 1 < list.size) {
                end++
                chars += list[end].text.length
            }
        }
        return end
    }

    /**
     * Makes the sound for one paragraph at normal speed, hands each piece to [onPiece] and saves
     * the whole paragraph. Returns false if it was stopped before finishing.
     */
    private fun makeParagraph(
        index: Int,
        text: String,
        variant: AudioVariant,
        folder: File?,
        yieldToPlayback: Boolean,
        stale: () -> Boolean,
        charsDone: (Int) -> Unit = {},
        onPiece: (ShortArray) -> Unit
    ): Boolean {
        val collected = ArrayList<ShortArray>()
        var saveable = folder != null
        var chars = 0
        for (piece in chunks(spoken(text, variant))) {
            // Listening comes first: preparing waits while something is playing.
            while (yieldToPlayback && playing && !stale()) Thread.sleep(300)
            val audio = synchronized(engineLock) {
                if (stale() || released) null
                else loadEngine().generate(piece, variant.voice, 1.0f)
            } ?: return false
            sampleRate = audio.sampleRate
            if (audio.sampleRate != SAVED_RATE) saveable = false
            chars += piece.length
            charsDone(chars)
            val pcm = toPcm(audio) ?: continue
            collected.add(pcm)
            onPiece(pcm)
        }
        if (saveable && folder != null) {
            val all = ShortArray(collected.sumOf { it.size })
            var at = 0
            for (part in collected) {
                part.copyInto(all, at)
                at += part.size
            }
            cache.write(folder, index, all)
        }
        return true
    }

    /** Makes and saves the sound for the whole document in the background. */
    fun startPreparing(
        list: List<Sentence>,
        document: String,
        onProgress: (done: Int, total: Int) -> Unit,
        onFinished: (completed: Boolean) -> Unit
    ): Boolean {
        if (list.isEmpty() || document.isEmpty() || !usingNeural) return false
        val variant = currentVariant()
        val folder = cache.folder(document, variant)
        val run = prepareToken.incrementAndGet()
        preparing = true
        thread {
            var completed = false
            try {
                fun cancelled() = prepareToken.get() != run || released
                fun report(done: Int, total: Int) {
                    mainHandler.post { if (prepareToken.get() == run) onProgress(done, total) }
                }
                // Progress counts letters, not paragraphs, so it moves even inside a long paragraph.
                val lengths = IntArray(list.size) { spoken(list[it].text, variant).length }
                val total = lengths.sum().coerceAtLeast(1)
                val counted = BooleanArray(list.size) { cache.has(folder, it) }
                var base = (0 until list.size).sumOf { if (counted[it]) lengths[it] else 0 }
                report(base, total)
                for (i in list.indices) {
                    if (cancelled()) return@thread
                    if (cache.has(folder, i)) {
                        if (!counted[i]) {
                            counted[i] = true
                            base += lengths[i]
                        }
                        continue
                    }
                    val finished = makeParagraph(
                        i, list[i].text, variant, folder, true, { cancelled() },
                        charsDone = { c -> report(base + c.coerceAtMost(lengths[i]), total) }
                    ) { }
                    if (!finished) return@thread
                    counted[i] = true
                    base += lengths[i]
                    report(base, total)
                }
                completed = true
            } catch (e: Throwable) {
                mainHandler.post {
                    Toast.makeText(appContext, "Preparing stopped (${e.javaClass.simpleName}).", Toast.LENGTH_LONG).show()
                }
            } finally {
                mainHandler.post {
                    if (prepareToken.get() == run) {
                        preparing = false
                        onFinished(completed)
                    }
                }
            }
        }
        return true
    }

    fun preparedParagraphs(): Int =
        if (documentKey.isEmpty()) 0 else cache.count(cache.folder(documentKey, currentVariant()))

    fun preparedBytes(): Long = if (documentKey.isEmpty()) 0L else cache.sizeOf(documentKey)

    fun deletePrepared() {
        if (documentKey.isNotEmpty()) cache.delete(documentKey)
    }

    fun cancelPrepare() {
        prepareToken.incrementAndGet()
        preparing = false
    }

    private fun createTrack(sampleRate: Int): AudioTrack {
        val oneSecond = sampleRate * 2
        val minimum = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        return AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(maxOf(minimum, oneSecond))
            .build()
    }

    /** Cuts the silence at both ends, keeping a short natural pause. Null if the piece is silent. */
    private fun toPcm(audio: GeneratedAudio): ShortArray? {
        val all = audio.samples
        val first = all.indexOfFirst { abs(it) > 0.01f }
        if (first < 0) return null
        val last = all.indexOfLast { abs(it) > 0.01f }
        val pad = audio.sampleRate / 12
        val samples = all.copyOfRange(maxOf(0, first - pad / 2), minOf(all.size, last + pad))
        return ShortArray(samples.size) { (samples[it].coerceIn(-1f, 1f) * 32767).toInt().toShort() }
    }

    private fun fallBack(run: Int, error: Throwable) {
        mainHandler.post {
            if (token.get() != run) return@post
            neuralFailed = true
            token.incrementAndGet()
            Toast.makeText(
                appContext,
                "Voice failed (${error.javaClass.simpleName}). Using phone voice.",
                Toast.LENGTH_LONG
            ).show()
            if (playing) speakWithPhone()
        }
    }

    /** Call only while holding engineLock. The first call unpacks the model, which takes a while. */
    private fun loadEngine(): OfflineTts {
        engine?.let { return it }
        mainHandler.post { Toast.makeText(appContext, "Loading voice…", Toast.LENGTH_LONG).show() }
        val dir = unpackModel()
        val config = OfflineTtsConfig(
            model = OfflineTtsModelConfig(
                kokoro = OfflineTtsKokoroModelConfig(
                    model = File(dir, "model.int8.onnx").absolutePath,
                    voices = File(dir, "voices.bin").absolutePath,
                    tokens = File(dir, "tokens.txt").absolutePath,
                    dataDir = File(dir, "espeak-ng-data").absolutePath
                ),
                numThreads = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4)
            )
        )
        return OfflineTts(config = config).also { engine = it }
    }

    private fun unpackModel(): File {
        val dir = File(appContext.filesDir, "kokoro-v0_19")
        if (dir.isDirectory) return dir
        val temp = File(appContext.filesDir, "kokoro-unpacking")
        temp.deleteRecursively()
        temp.mkdirs()
        ZipInputStream(appContext.assets.open("kokoro.zip").buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val out = File(temp, entry.name)
                require(out.canonicalPath.startsWith(temp.canonicalPath + File.separator))
                if (entry.isDirectory) {
                    out.mkdirs()
                } else {
                    out.parentFile?.mkdirs()
                    out.outputStream().use { zip.copyTo(it) }
                }
            }
        }
        check(temp.renameTo(dir)) { "Could not save the voice model" }
        return dir
    }
}
