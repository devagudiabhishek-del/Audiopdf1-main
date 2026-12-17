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
    "Adam (US male)" to 5,
    "Michael (US male)" to 6,
    "Default (US female)" to 0,
    "Bella (US female)" to 1,
    "Nicole (US female)" to 2,
    "Sarah (US female)" to 3,
    "Sky (US female)" to 4,
    "Emma (UK female)" to 7,
    "Isabella (UK female)" to 8,
    "George (UK male)" to 9,
    "Lewis (UK male)" to 10
)

const val DEFAULT_VOICE = 5

private class Clip(val index: Int, val audio: GeneratedAudio?)

private const val MAX_CHUNK = 90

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

    // Every start or stop bumps the token, which tells older worker threads to quit.
    private val token = AtomicInteger(0)
    private val engineLock = Any()
    private var engine: OfflineTts? = null
    private var released = false

    var index: Int = 0
        private set
    var playing: Boolean = false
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

    fun load(list: List<Sentence>, initialIndex: Int = 0) {
        stop()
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
    }

    fun setVoice(id: Int) {
        if (id == voice && !neuralFailed) return
        voice = id
        neuralFailed = false
        if (playing) speakCurrent()
    }

    fun stop() {
        token.incrementAndGet()
        pendingPlay = false
        playing = false
        tts?.stop()
        onStateChanged(index, false)
    }

    fun release() {
        stop()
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
        tts?.stop()
        if (usingNeural) speakWithKokoro(run) else speakWithPhone()
    }

    private val prefs = appContext.getSharedPreferences("audiopdf_prefs", Context.MODE_PRIVATE)

    /** Applies the two "skip" switches to what is spoken. The screen text is unchanged. */
    private fun spoken(text: String): String {
        if (prefs.getBoolean("skip_captions", false) &&
            Regex("^\\s*(figure|fig\\.|table)\\s*\\d+", RegexOption.IGNORE_CASE).containsMatchIn(text)
        ) return ""
        if (!prefs.getBoolean("skip_numbers", false)) return text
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
        val queue = ArrayBlockingQueue<Clip>(4)
        fun stale() = token.get() != run

        // Producer: generates a few pieces ahead to shorten pauses.
        thread {
            try {
                fun send(clip: Clip) {
                    while (!stale() && !queue.offer(clip, 100, TimeUnit.MILLISECONDS)) Unit
                }
                for (i in start until list.size) {
                    for (piece in chunks(spoken(list[i].text))) {
                        val audio = synchronized(engineLock) {
                            if (stale() || released) null
                            else loadEngine().generate(piece, voice, speechRate)
                        } ?: return@thread
                        send(Clip(i, audio))
                    }
                }
                send(Clip(-1, null)) // end of document
            } catch (e: Throwable) {
                fallBack(run, e)
            }
        }

        // Consumer: plays the sentences and moves the highlight.
        thread {
            try {
                while (!stale()) {
                    val clip = queue.poll(100, TimeUnit.MILLISECONDS) ?: continue
                    val audio = clip.audio ?: break
                    mainHandler.post {
                        if (!stale() && index != clip.index) {
                            index = clip.index
                            onStateChanged(index, true)
                        }
                    }
                    play(audio, run)
                }
                mainHandler.post {
                    if (!stale()) {
                        playing = false
                        onStateChanged(index, false)
                    }
                }
            } catch (e: Throwable) {
                fallBack(run, e)
            }
        }
    }

    private fun play(audio: GeneratedAudio, run: Int) {
        val all = audio.samples
        // Cut the silence at both ends, keeping a short natural pause.
        val first = all.indexOfFirst { abs(it) > 0.01f }
        if (first < 0 || token.get() != run) return
        val last = all.indexOfLast { abs(it) > 0.01f }
        val pad = audio.sampleRate / 12
        val samples = all.copyOfRange(maxOf(0, first - pad / 2), minOf(all.size, last + pad))
        val pcm = ShortArray(samples.size) { (samples[it].coerceIn(-1f, 1f) * 32767).toInt().toShort() }
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(audio.sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(pcm.size * 2)
            .build()
        try {
            track.write(pcm, 0, pcm.size)
            track.playbackParams = track.playbackParams.setPitch(prefs.getFloat("pitch", 1f))
            track.play()
            val deadline = System.currentTimeMillis() + pcm.size * 1000L / audio.sampleRate + 1000L
            while (token.get() == run && track.playbackHeadPosition < pcm.size &&
                System.currentTimeMillis() < deadline
            ) {
                Thread.sleep(20)
            }
        } finally {
            track.release()
        }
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
