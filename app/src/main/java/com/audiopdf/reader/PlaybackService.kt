package com.audiopdf.reader

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.media.AudioManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.widget.Toast
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.media.AudioAttributesCompat
import androidx.media.AudioFocusRequestCompat
import androidx.media.AudioManagerCompat
import androidx.media.app.NotificationCompat.MediaStyle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToLong

data class PlaybackUiState(
    val title: String = "",
    val index: Int = 0,
    val total: Int = 0,
    val playing: Boolean = false,
    val sleepTimerMinutes: Int? = null,
    val sleepTimerRemainingSeconds: Long? = null,
    val estimatedRemainingSeconds: Long = 0L
)

/** Progress of "Prepare audio" for one document. */
data class PrepareUiState(
    val file: String = "",
    val running: Boolean = false,
    val done: Int = 0,
    val total: Int = 0,
    val completed: Boolean = false,
    val waiting: Boolean = false
)

class PlaybackService : Service() {

    inner class LocalBinder : Binder() {
        fun getService(): PlaybackService = this@PlaybackService
    }

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var speaker: Speaker
    private lateinit var mediaSession: MediaSessionCompat
    private var wakeLock: PowerManager.WakeLock? = null
    private var sleepTimerJob: Job? = null

    private var documentTitle: String = ""
    private var documentFile: String = ""
    private var resumeOnFocusGain = false
    private var startedVisible = true

    private var preparing = false
    private var preparingTitle = ""
    private var prepareDone = 0
    private var prepareTotal = 0

    private val audioManager by lazy { getSystemService(AudioManager::class.java) }

    // Pause for phone calls and other apps' audio; resume after a short interruption.
    private val focusRequest: AudioFocusRequestCompat by lazy {
        AudioFocusRequestCompat.Builder(AudioManagerCompat.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributesCompat.Builder()
                    .setUsage(AudioAttributesCompat.USAGE_MEDIA)
                    .setContentType(AudioAttributesCompat.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setOnAudioFocusChangeListener { change ->
                when (change) {
                    AudioManager.AUDIOFOCUS_LOSS -> pause()
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> if (isPlaying) {
                        // Stay in the foreground so that playback can restart.
                        resumeOnFocusGain = true
                        speaker.stop()
                    }
                    AudioManager.AUDIOFOCUS_GAIN -> if (resumeOnFocusGain) playFrom(currentIndex)
                }
            }
            .build()
    }

    // Headphones unplugged or Bluetooth disconnected.
    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (isPlaying || resumeOnFocusGain) pause()
        }
    }
    private var sentences: List<Sentence> = emptyList()
    private var sentenceDurations: DoubleArray = DoubleArray(0)
    private var suffixRemainingSeconds: LongArray = LongArray(0)
    private var currentIndex: Int = 0
    private var speechRate: Float = 1f
    private var isPlaying: Boolean = false
    private var selectedTimerMinutes: Int? = null
    private var remainingTimerSeconds: Long? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        ContextCompat.registerReceiver(
            this, noisyReceiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AudioPDF::PlaybackWakeLock")

        speaker = Speaker(this) { idx, playing ->
            currentIndex = idx
            isPlaying = playing
            if (documentFile.isNotEmpty() && sentences.isNotEmpty()) {
                getSharedPreferences("audiopdf_prefs", Context.MODE_PRIVATE).edit()
                    .putInt("resume_index_$documentFile", idx).apply()
            }
            if (!playing && !preparing) {
                releaseWakeLock()
            }
            emitState()
            updateMediaSession()
            if (sentences.isNotEmpty()) {
                if (playing) {
                    promoteToForeground()
                } else {
                    updateNotification()
                }
            }
        }
        speaker.onGateReady = {
            if (startedVisible && !appVisible) {
                // Started inside the app, but the user has gone to another app: do not interrupt it.
                notifyReady("Ready to listen", documentTitle.ifBlank { "AudioPDF" }, withPlay = true)
                false
            } else {
                AudioManagerCompat.requestAudioFocus(audioManager, focusRequest) ==
                    AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            }
        }
        speaker.onPageProgress = { active, percent -> _pageProgress.value = if (active) percent else -1 }
        speechRate = getSharedPreferences("audiopdf_prefs", Context.MODE_PRIVATE).getFloat("speech_rate", 1f).coerceIn(0.5f, 2f)
        speaker.setSpeechRate(speechRate)
        speaker.setVoice(getSharedPreferences("audiopdf_prefs", Context.MODE_PRIVATE).getInt("voice_id", DEFAULT_VOICE).takeIf { id -> VOICES.any { it.second == id } } ?: DEFAULT_VOICE)

        mediaSession = MediaSessionCompat(this, "AudioPDFMediaSession").apply {
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() { playFrom(currentIndex) }
                override fun onPause() { pause() }
                override fun onStop() { stopPlaybackAndService() }
                override fun onSkipToNext() { next() }
                override fun onSkipToPrevious() { previous() }
                override fun onCustomAction(action: String?, extras: android.os.Bundle?) {
                    when (action) { ACTION_REWIND_30 -> skipSeconds(-30); ACTION_FORWARD_30 -> skipSeconds(30) }
                }
            })
            isActive = true
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == null) {
            // Started with startForegroundService(): Android kills the app if no notification
            // is shown within a few seconds, even when there is nothing to play.
            promoteToForeground()
            if (!isPlaying && !preparing) {
                val nothingLoaded = sentences.isEmpty()
                ServiceCompat.stopForeground(
                    this, if (nothingLoaded) ServiceCompat.STOP_FOREGROUND_REMOVE else ServiceCompat.STOP_FOREGROUND_DETACH
                )
                if (nothingLoaded) stopSelf()
            }
        }
        when (intent?.action) {
            ACTION_PLAY -> playFrom(currentIndex)
            ACTION_PAUSE -> pause()
            ACTION_TOGGLE -> if (isPlaying) pause() else playFrom(currentIndex)
            ACTION_NEXT -> next()
            ACTION_PREV -> previous()
            ACTION_REWIND_30 -> skipSeconds(-30)
            ACTION_FORWARD_30 -> skipSeconds(30)
            ACTION_STOP -> stopPlaybackAndService()
            ACTION_STOP_PREPARE -> cancelPreparing()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        unregisterReceiver(noisyReceiver)
        abandonFocus()
        sleepTimerJob?.cancel()
        serviceScope.cancel()
        releaseWakeLock()
        speaker.release()
        mediaSession.isActive = false
        mediaSession.release()
        super.onDestroy()
    }

    fun loadDocument(fileName: String, title: String, list: List<Sentence>, initialIndex: Int = 0) {
        documentFile = ""
        documentTitle = title
        sentences = list
        sentenceDurations = DoubleArray(list.size) { i -> estimateSentenceSeconds(list[i].text) }
        suffixRemainingSeconds = LongArray(list.size)
        var running = 0.0
        for (i in list.lastIndex downTo 0) {
            running += sentenceDurations[i]
            suffixRemainingSeconds[i] = running.roundToLong()
        }

        currentIndex = if (list.isEmpty()) 0 else initialIndex.coerceIn(list.indices)
        speaker.load(list, currentIndex, fileName)
        documentFile = fileName
        emitState()
        updateMediaSession()
    }

    fun playFrom(index: Int) {
        if (sentences.isEmpty()) return
        currentIndex = index.coerceIn(sentences.indices)
        resumeOnFocusGain = false
        // Go to the foreground first: Android 15 only grants audio focus to foreground apps and services.
        promoteToForeground()
        startedVisible = appVisible
        getSystemService(NotificationManager::class.java).cancel(READY_NOTIFICATION_ID)
        // With Smooth play the first page is made before any sound, so focus is taken only when
        // it is ready. Other apps (a video, for example) keep playing while it is prepared.
        if (!speaker.usesSmoothGate() &&
            AudioManagerCompat.requestAudioFocus(audioManager, focusRequest) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        ) {
            // Refused, for example during a phone call.
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_DETACH)
            return
        }
        acquireWakeLock()
        speaker.playFrom(currentIndex)
    }

    fun seekTo(index: Int) {
        if (sentences.isEmpty()) return
        val target = index.coerceIn(sentences.indices)
        currentIndex = target
        speaker.seekTo(target)
        emitState()
        updateMediaSession()
        if (isPlaying) {
            promoteToForeground()
        } else {
            updateNotification()
        }
    }

    fun setSpeechRate(rate: Float) {
        val safeRate = rate.coerceIn(0.5f, 2f)
        speechRate = safeRate
        speaker.setSpeechRate(safeRate)
        getSharedPreferences("audiopdf_prefs", Context.MODE_PRIVATE).edit().putFloat("speech_rate", safeRate).apply()
        emitState()
    }

    fun setVoice(id: Int) {
        val saved = getSharedPreferences("audiopdf_prefs", Context.MODE_PRIVATE)
        // Audio is saved per voice, so preparing with the old voice has to stop.
        if (preparing && saved.getInt("voice_id", DEFAULT_VOICE) != id) cancelPreparing()
        saved.edit().putInt("voice_id", id).apply()
        speaker.setVoice(id)
    }

    fun skipSeconds(deltaSeconds: Int) {
        if (sentences.isEmpty() || deltaSeconds == 0) return
        val targetSeconds = abs(deltaSeconds).toDouble() * speechRate
        var targetIndex = currentIndex

        if (deltaSeconds > 0) {
            if (currentIndex < sentences.lastIndex) {
                var accumulated = 0.0
                var i = currentIndex
                while (i < sentences.lastIndex && accumulated < targetSeconds) {
                    accumulated += sentenceDurations.getOrElse(i) { 2.0 }
                    i++
                }
                targetIndex = i.coerceIn(sentences.indices)
            }
        } else {
            if (currentIndex > 0) {
                var accumulated = 0.0
                var i = currentIndex - 1
                while (i > 0 && accumulated < targetSeconds) {
                    accumulated += sentenceDurations.getOrElse(i) { 2.0 }
                    i--
                }
                targetIndex = i.coerceIn(sentences.indices)
            }
        }

        seekTo(targetIndex)
    }

    fun pause() {
        abandonFocus()
        speaker.stop()
        if (!preparing) {
            releaseWakeLock()
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_DETACH)
        }
        updateNotification()
    }

    private fun abandonFocus() {
        resumeOnFocusGain = false
        AudioManagerCompat.abandonAudioFocusRequest(audioManager, focusRequest)
    }

    fun next() {
        if (sentences.isEmpty()) return
        val nextIndex = (currentIndex + 1).coerceAtMost(sentences.lastIndex)
        playFrom(nextIndex)
    }

    fun previous() {
        if (sentences.isEmpty()) return
        val prevIndex = (currentIndex - 1).coerceAtLeast(0)
        playFrom(prevIndex)
    }

    fun stopPlaybackAndService() {
        setSleepTimer(null)
        abandonFocus()
        speaker.stop()
        documentFile = ""
        if (preparing) {
            // Leaving the document does not stop "Prepare audio". It keeps going in the background.
            updatePrepareNotification()
            return
        }
        releaseWakeLock()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private class PrepareJob(val file: String, val title: String, val list: List<Sentence>)

    private val prepareQueue = ArrayDeque<PrepareJob>()
    private var currentJob: PrepareJob? = null

    private fun publish(file: String, state: PrepareUiState?) {
        val map = LinkedHashMap(_prepare.value)
        if (state == null) map.remove(file) else map[file] = state
        _prepare.value = map
    }

    /** Adds a document to the "Prepare audio" line. Documents are prepared one after another. */
    fun queuePreparing(file: String, title: String, list: List<Sentence>) {
        // The app asked for a foreground service, so it has to show a notification straight away.
        preparing = true
        promoteToForeground()
        if (list.isEmpty() || currentJob?.file == file || prepareQueue.any { it.file == file }) {
            if (currentJob == null) endPreparing()
            return
        }
        prepareQueue.addLast(PrepareJob(file, title, list))
        publish(file, PrepareUiState(file, running = false, waiting = true))
        if (currentJob == null) startNextPreparing()
        updatePrepareNotification()
    }

    private fun startNextPreparing() {
        while (currentJob == null) {
            val job = prepareQueue.removeFirstOrNull() ?: break
            val started = speaker.startPreparing(
                job.list, job.file,
                onProgress = { done, total ->
                    prepareDone = done
                    prepareTotal = total
                    publish(job.file, PrepareUiState(job.file, true, done, total))
                    updatePrepareNotification()
                },
                onFinished = { completed -> finishJob(job, completed) }
            )
            if (!started) {
                Toast.makeText(this, "Choose the Adam voice in Settings first.", Toast.LENGTH_LONG).show()
                publish(job.file, null)
                prepareQueue.forEach { publish(it.file, null) }
                prepareQueue.clear()
                break
            }
            currentJob = job
            preparing = true
            preparingTitle = job.title
            prepareDone = 0
            prepareTotal = job.list.size
            publish(job.file, PrepareUiState(job.file, true, 0, job.list.size))
            acquireWakeLock()
            promoteToForeground()
        }
        if (currentJob == null) endPreparing()
    }

    /** Stops one document (or everything, with no name). Documents still in line carry on. */
    fun cancelPreparing(file: String? = null) {
        if (file != null) {
            val waiting = prepareQueue.firstOrNull { it.file == file }
            if (waiting != null) {
                prepareQueue.remove(waiting)
                publish(file, null)
                return
            }
            if (currentJob?.file != file) return
        } else {
            prepareQueue.forEach { publish(it.file, null) }
            prepareQueue.clear()
        }
        val job = currentJob
        if (job == null) {
            endPreparing()
            return
        }
        speaker.cancelPrepare()
        val last = _prepare.value[job.file]
        publish(job.file, if (last == null) null else last.copy(running = false, completed = false))
        currentJob = null
        startNextPreparing()
    }

    private fun finishJob(job: PrepareJob, completed: Boolean) {
        val last = _prepare.value[job.file]
        val total = last?.total ?: 0
        publish(job.file, PrepareUiState(job.file, false, if (completed) total else (last?.done ?: 0), total, completed))
        if (completed) {
            Toast.makeText(this, "Audio is ready: ${job.title}", Toast.LENGTH_LONG).show()
            notifyReady("Audio is ready", job.title, withPlay = false, id = READY_NOTIFICATION_ID + 1 + (job.file.hashCode() and 0xFFFF))
        }
        currentJob = null
        startNextPreparing()
    }

    private fun endPreparing() {
        preparing = false
        if (isPlaying) return
        releaseWakeLock()
        if (documentFile.isEmpty()) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        } else {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_DETACH)
            updateNotification()
        }
    }

    fun preparedParagraphs(): Int = speaker.preparedParagraphs()

    fun preparedBytes(): Long = speaker.preparedBytes()

    fun deletePreparedAudio() {
        cancelPreparing()
        speaker.deletePrepared()
    }

    private fun updatePrepareNotification() {
        if (!preparing || isPlaying) return
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildPrepareNotification())
    }

    private fun buildPrepareNotification(): Notification {
        val openApp = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Preparing audio")
            .setContentText(preparingTitle.ifBlank { "AudioPDF" })
            .setSubText(
                String.format(java.util.Locale.US, "%.1f%%", prepareDone * 100.0 / prepareTotal.coerceAtLeast(1)) +
                    if (prepareQueue.isNotEmpty()) " · ${prepareQueue.size} waiting" else ""
            )
            .setProgress(prepareTotal.coerceAtLeast(1), prepareDone, false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openApp)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", servicePendingIntent(ACTION_STOP_PREPARE, 7))
            .build()
    }

    fun setSleepTimer(minutes: Int?) {
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        if (minutes == null || minutes <= 0) {
            selectedTimerMinutes = null
            remainingTimerSeconds = null
            emitState()
            return
        }

        selectedTimerMinutes = minutes
        remainingTimerSeconds = minutes * 60L
        emitState()

        sleepTimerJob = serviceScope.launch {
            while ((remainingTimerSeconds ?: 0L) > 0L) {
                delay(1000L)
                remainingTimerSeconds = (remainingTimerSeconds ?: 1L) - 1L
                emitState()
            }
            selectedTimerMinutes = null
            remainingTimerSeconds = null
            if (isPlaying) {
                pause()
            } else {
                emitState()
            }
        }
    }

    private fun estimateSentenceSeconds(text: String): Double {
        val words = text.trim().split(Regex("\\s+")).count { it.isNotEmpty() }
        // ~150 words per minute (2.5 words/sec) for standard Android TTS speed.
        return max(1.5, words / 2.5)
    }

    private fun promoteToForeground() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification() {
        if (sentences.isEmpty() && !preparing) return
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        if (preparing && !isPlaying) return buildPrepareNotification()
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val sentenceText = sentences.getOrNull(currentIndex)?.text?.take(120)
            ?: "Ready to read"
        val titleText = documentTitle.ifBlank { "AudioPDF" }

        val prevAction = NotificationCompat.Action(
            android.R.drawable.ic_media_previous,
            "Previous",
            servicePendingIntent(ACTION_PREV, 1)
        )
        val playPauseAction = if (isPlaying) {
            NotificationCompat.Action(
                android.R.drawable.ic_media_pause,
                "Pause",
                servicePendingIntent(ACTION_PAUSE, 2)
            )
        } else {
            NotificationCompat.Action(
                android.R.drawable.ic_media_play,
                "Play",
                servicePendingIntent(ACTION_PLAY, 2)
            )
        }
        val nextAction = NotificationCompat.Action(
            android.R.drawable.ic_media_next,
            "Next",
            servicePendingIntent(ACTION_NEXT, 3)
        )
        val rewindAction = NotificationCompat.Action(
            android.R.drawable.ic_media_rew, "−30 seconds", servicePendingIntent(ACTION_REWIND_30, 5)
        )
        val forwardAction = NotificationCompat.Action(
            android.R.drawable.ic_media_ff, "+30 seconds", servicePendingIntent(ACTION_FORWARD_30, 6)
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(titleText)
            .setContentText(sentenceText)
            .setSubText(
                if (sentences.isNotEmpty()) "${currentIndex + 1} / ${sentences.size}" else null
            )
            .setContentIntent(openAppIntent)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(isPlaying)
            .setOnlyAlertOnce(true)
            .addAction(prevAction)
            .addAction(rewindAction)
            .addAction(playPauseAction)
            .addAction(forwardAction)
            .addAction(nextAction)
            .setStyle(
                MediaStyle()
                    .setMediaSession(mediaSession.sessionToken)
                    .setShowActionsInCompactView(1, 2, 3)
            )
            .build()
    }

    private fun servicePendingIntent(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(this, PlaybackService::class.java).apply { this.action = action }
        return PendingIntent.getService(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun updateMediaSession() {
        val state = if (isPlaying) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED
        val actions = PlaybackStateCompat.ACTION_PLAY or
            PlaybackStateCompat.ACTION_PAUSE or
            PlaybackStateCompat.ACTION_PLAY_PAUSE or
            PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
            PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
            PlaybackStateCompat.ACTION_STOP

        mediaSession.setPlaybackState(
            PlaybackStateCompat.Builder()
                .setActions(actions)
                .setState(state, currentIndex.toLong(), 1.0f)
                .addCustomAction(ACTION_REWIND_30, "−30s", android.R.drawable.ic_media_rew)
                .addCustomAction(ACTION_FORWARD_30, "+30s", android.R.drawable.ic_media_ff)
                .build()
        )

        val subtitle = if (sentences.isNotEmpty()) {
            "Part ${currentIndex + 1} of ${sentences.size}"
        } else {
            ""
        }
        mediaSession.setMetadata(
            MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, documentTitle.ifBlank { "AudioPDF" })
                .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, subtitle)
                .build()
        )
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "AudioPDF Playback",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Controls for reading documents aloud in the background"
            setShowBadge(false)
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(channel)
        // A normal-priority channel so that "ready" is seen and heard while another app is open.
        nm.createNotificationChannel(
            NotificationChannel(READY_CHANNEL_ID, "AudioPDF Ready", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Tells you when audio has finished preparing"
            }
        )
    }

    private fun notifyReady(title: String, text: String, withPlay: Boolean, id: Int = READY_NOTIFICATION_ID) {
        val openApp = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = NotificationCompat.Builder(this, READY_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openApp)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
        if (withPlay) builder.addAction(android.R.drawable.ic_media_play, "Play", servicePendingIntent(ACTION_PLAY, 2))
        try {
            getSystemService(NotificationManager::class.java).notify(id, builder.build())
        } catch (_: SecurityException) {
            // Notification permission was refused.
        }
    }

    private fun acquireWakeLock() {
        val wl = wakeLock ?: return
        if (!wl.isHeld) {
            wl.acquire(4 * 60 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        val wl = wakeLock ?: return
        if (wl.isHeld) {
            wl.release()
        }
    }

    private fun emitState() {
        val remaining = suffixRemainingSeconds.getOrElse(currentIndex) { 0L }
        _state.value = PlaybackUiState(
            title = documentTitle,
            index = currentIndex,
            total = sentences.size,
            playing = isPlaying,
            sleepTimerMinutes = selectedTimerMinutes,
            sleepTimerRemainingSeconds = remainingTimerSeconds,
            estimatedRemainingSeconds = (remaining / speechRate).roundToLong()
        )
    }

    companion object {
        private const val CHANNEL_ID = "audiopdf_playback"
        private const val NOTIFICATION_ID = 1001
        private const val READY_CHANNEL_ID = "audiopdf_ready"
        private const val READY_NOTIFICATION_ID = 1002

        /** True while the app screen is showing; set by MainActivity. */
        @Volatile var appVisible = false

        const val ACTION_PLAY = "com.audiopdf.reader.action.PLAY"
        const val ACTION_PAUSE = "com.audiopdf.reader.action.PAUSE"
        const val ACTION_TOGGLE = "com.audiopdf.reader.action.TOGGLE"
        const val ACTION_NEXT = "com.audiopdf.reader.action.NEXT"
        const val ACTION_PREV = "com.audiopdf.reader.action.PREV"
        const val ACTION_REWIND_30 = "com.audiopdf.reader.action.REWIND_30"
        const val ACTION_FORWARD_30 = "com.audiopdf.reader.action.FORWARD_30"
        const val ACTION_STOP = "com.audiopdf.reader.action.STOP"
        const val ACTION_STOP_PREPARE = "com.audiopdf.reader.action.STOP_PREPARE"

        private val _state = MutableStateFlow(PlaybackUiState())
        val state: StateFlow<PlaybackUiState> = _state.asStateFlow()

        /** -1 when nothing is being prepared for Smooth play, otherwise a percentage. */
        private val _pageProgress = MutableStateFlow(-1)
        val pageProgress: StateFlow<Int> = _pageProgress.asStateFlow()

        private val _prepare = MutableStateFlow<Map<String, PrepareUiState>>(emptyMap())
        val prepare: StateFlow<Map<String, PrepareUiState>> = _prepare.asStateFlow()

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, PlaybackService::class.java)
            )
        }
    }
}
