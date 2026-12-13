package org.read.mobile

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.speech.tts.TextToSpeech
import android.util.Log
import android.speech.tts.UtteranceProgressListener
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import androidx.media3.common.AudioAttributes as Media3AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.SilenceMediaSource
import androidx.media3.session.MediaNotification
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun isActivePlaybackUtteranceForHeuristics(
    callbackUtteranceId: String?,
    activeUtteranceId: String?
): Boolean {
    return callbackUtteranceId != null && callbackUtteranceId == activeUtteranceId
}

internal fun shouldRetrySpeechStartupForHeuristics(hasRetriedSpeechStart: Boolean): Boolean {
    return !hasRetriedSpeechStart
}

// The store's isSpeaking flag is deliberately NOT an input here: between queued
// utterances (and across seeks and segment advances) it stays true from the
// PREVIOUS utterance for highlight continuity, and onStart for the expected
// utterance cancels the watchdog before it can fire. A firing watchdog whose id
// still matches therefore always means the expected utterance never began, no
// matter what the stale flag says.
internal fun shouldRecoverSilentSpeechStartForHeuristics(
    expectedUtteranceId: String?,
    currentUtteranceId: String?,
    queuedHeadUtteranceId: String?,
    playerIsPlaying: Boolean
): Boolean {
    if (expectedUtteranceId == null || !playerIsPlaying) {
        return false
    }
    if (isActivePlaybackUtteranceForHeuristics(expectedUtteranceId, currentUtteranceId)) {
        return true
    }
    return currentUtteranceId == null && queuedHeadUtteranceId == expectedUtteranceId
}

class ReaderPlaybackService : MediaSessionService() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioManager by lazy {
        getSystemService(Context.AUDIO_SERVICE) as AudioManager
    }
    private val notificationManager by lazy {
        getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    }
    private val speechSettingsRepository by lazy {
        SpeechSettingsRepository(applicationContext)
    }
    private val powerManager by lazy {
        getSystemService(Context.POWER_SERVICE) as PowerManager
    }
    private val notificationArtwork by lazy {
        BitmapFactory.decodeResource(resources, R.drawable.playback_artwork)
    }
    private val notificationArtworkData by lazy {
        notificationArtwork?.let { bitmap ->
            ByteArrayOutputStream().use { stream ->
                bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, stream)
                stream.toByteArray()
            }
        }
    }
    private val wakeLock by lazy {
        powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "org.read.mobile:tts").apply {
            setReferenceCounted(false)
        }
    }
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val audioFocusRequest by lazy {
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setOnAudioFocusChangeListener { focusChange ->
                mainHandler.post {
                    when (focusChange) {
                        AudioManager.AUDIOFOCUS_LOSS -> {
                            val wasWaitingForTransientLoss = pausedForTransientFocusLoss
                            pausedForTransientFocusLoss = false
                            if (player?.isPlaying == true) {
                                player?.pause()
                            } else if (wasWaitingForTransientLoss) {
                                // Already paused but still foreground and holding
                                // focus while waiting to resume: release both.
                                stopForeground(Service.STOP_FOREGROUND_DETACH)
                                abandonAudioFocus()
                            }
                        }
                        // A call, assistant prompt or navigation instruction:
                        // pause (speech cannot be ducked meaningfully) but keep
                        // focus and the foreground so reading can resume.
                        AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                        AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                            if (player?.isPlaying == true) {
                                pausedForTransientFocusLoss = true
                                keepForegroundOnNextPause = true
                                player?.pause()
                            }
                        }
                        AudioManager.AUDIOFOCUS_GAIN -> {
                            if (pausedForTransientFocusLoss) {
                                pausedForTransientFocusLoss = false
                                player?.play()
                            }
                        }
                    }
                }
            }
            .build()
    }

    private var player: ExoPlayer? = null
    private var sessionPlayer: Player? = null
    private var mediaSession: MediaSession? = null
    private var tts: TextToSpeech? = null
    private var currentUtteranceId: String? = null
    private var currentUtteranceBaseOffset: Int = 0
    private var currentUtterancePlaybackPlan: SpeechPlaybackPlan? = null
    private var engineGeneration = 0L
    private var pendingPlayAfterInit: Boolean
        get() = ReaderPlaybackStore.uiState.value.waitingForSpeechEngine
        set(value) { ReaderPlaybackStore.setWaitingForSpeechEngine(value) }
    private val completionWatchdog = SpeechCompletionWatchdog(
        schedule = { task, delay -> mainHandler.postDelayed(task, delay) },
        remove = { mainHandler.removeCallbacks(it) },
        onStalled = { id -> pauseInterruptedSpeech(id, "no completion or progress") }
    )
    private var hasRetriedSpeechStart = false
    private var hasSoftRetriedSpeechStart = false
    private var engineFreshlyInitialized = false
    private var ttsInitFailed = false
    private var usingExplicitEngine = false
    private var pausedForTransientFocusLoss = false
    private var queueContinuationJob: Job? = null
    private var ttsInitTimeoutRunnable: Runnable = Runnable { }
    // Internal pauses (focus loss, engine rebind, startup recovery) resume
    // automatically, possibly while the app is in the background. Leaving the
    // foreground there would make the later startForeground() call illegal on
    // Android 12+, so those pauses keep the service in the foreground.
    private var keepForegroundOnNextPause = false
    private var utteranceSerial = 0L
    private val speechQueue = ArrayDeque<QueuedUtterance>()
    private var loadedSession = -1L
    private var speechSession = -1L
    private fun isCurrentSpeech() = speechSession == ReaderPlaybackStore.uiState.value.playbackSession
    private var speechStartWatchdogUtteranceId: String? = null
    private var speechDocumentId: String? = null
    private val delayedNotReadyStatusRunnable = Runnable {
        val state = ReaderPlaybackStore.uiState.value
        if (!state.isReady && !state.isSpeaking && pendingPlayAfterInit) {
            ReaderPlaybackStore.setStatus("Read aloud is not ready on this device.")
        }
    }
    private val wakeLockRefreshRunnable = object : Runnable {
        override fun run() {
            if (player?.isPlaying != true) {
                return
            }
            if (wakeLock.isHeld) {
                wakeLock.release()
            }
            wakeLock.acquire(WAKE_LOCK_TIMEOUT_MS)
            scheduleWakeLockRefresh()
        }
    }
    private val speechStartWatchdogRunnable = Runnable {
        if (!isCurrentSpeech()) return@Runnable
        val expectedUtteranceId = speechStartWatchdogUtteranceId ?: return@Runnable
        val queuedHead = speechQueue.firstOrNull()
        if (!shouldRecoverSilentSpeechStartForHeuristics(
                expectedUtteranceId = expectedUtteranceId,
                currentUtteranceId = currentUtteranceId,
                queuedHeadUtteranceId = queuedHead?.utteranceId,
                playerIsPlaying = player?.isPlaying == true
            )
        ) {
            return@Runnable
        }

        if (currentUtteranceId == null && queuedHead != null) {
            // Resume from the queued segment that never started, not the one
            // that already finished before it.
            while (ReaderPlaybackStore.uiState.value.currentSegmentIndex < queuedHead.segmentIndex) {
                if (!ReaderPlaybackStore.advanceToNextSegment()) {
                    break
                }
            }
        }
        Log.w(
            TAG,
            "Speech start watchdog fired for $expectedUtteranceId " +
                "(queuedHead=${queuedHead?.utteranceId})"
        )
        recoverFromSpeechStartupFailure("Read aloud could not start.")
    }

    override fun onCreate() {
        super.onCreate()
        ReaderPlaybackStore.setSpeed(speechSettingsRepository.selectedSpeed())
        UserPronunciationRules.set(speechSettingsRepository.pronunciationRules())

        player = ExoPlayer.Builder(this)
            // Headphones unplugged / Bluetooth dropped: pause instead of
            // continuing to read aloud on the phone speaker.
            .setHandleAudioBecomingNoisy(true)
            .build().apply {
            setAudioAttributes(
                Media3AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
                    .build(),
                false
            )
            repeatMode = Player.REPEAT_MODE_ONE
            addListener(object : Player.Listener {
                override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                    ReaderPlaybackStore.setPlaying(playWhenReady)
                }

                override fun onPlayerError(error: PlaybackException) {
                    Log.w(TAG, "Playback transport failed: " + error.errorCodeName, error)
                    pause()
                    ReaderPlaybackStore.setStatus(getString(R.string.message_playback_retry))
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    if (isPlaying) {
                        keepForegroundOnNextPause = false
                        pausedForTransientFocusLoss = false
                        if (!ensureForegroundNotification()) {
                            pause()
                            ReaderPlaybackStore.setStatus("Tap play in Read! to resume reading.")
                            return
                        }
                        if (requestAudioFocus() != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                            pause()
                            ReaderPlaybackStore.setStatus("Audio focus was not granted.")
                            return
                        }
                        acquireWakeLock()
                        ReaderPlaybackStore.resumeAfterPause(speechSettingsRepository.smartRewind())
                        if (currentUtteranceId == null) {
                            playCurrentSegment()
                        }
                    } else {
                        queueContinuationJob?.cancel()
                        queueContinuationJob = null
                        cancelSpeechStartWatchdog()
                        tts?.stop()
                        speechQueue.clear()
                        completionWatchdog.clear()
                        currentUtteranceId = null
                        currentUtterancePlaybackPlan = null
                        if ((!keepForegroundOnNextPause || pausedForTransientFocusLoss) &&
                            isCurrentSpeech() && ReaderPlaybackStore.uiState.value.isSpeaking) {
                            ReaderPlaybackStore.markPaused()
                        }
                        ReaderPlaybackStore.setSpeaking(false)
                        updateNotification()
                        releaseWakeLock()
                        if (keepForegroundOnNextPause) {
                            // Internal pause: stay foreground; keep audio focus
                            // only when waiting for a transient loss to end.
                            keepForegroundOnNextPause = false
                            if (!pausedForTransientFocusLoss) {
                                abandonAudioFocus()
                            }
                        } else {
                            pausedForTransientFocusLoss = false
                            stopForeground(Service.STOP_FOREGROUND_DETACH)
                            abandonAudioFocus()
                        }
                    }
                }

                override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
                    updateSpeed(playbackParameters.speed)
                }
            })
        }

        sessionPlayer = object : ForwardingPlayer(player!!) {
            override fun play() = handlePlayRequest()

            // Pause from the lock screen, notification or a headset button is
            // the user's choice and cancels a pending resume after a call.
            override fun pause() {
                cancelPendingUserPlay()
                super.pause()
            }

            override fun setPlayWhenReady(playWhenReady: Boolean) {
                if (playWhenReady) play() else pause()
            }

            override fun getAvailableCommands(): Player.Commands {
                return super.getAvailableCommands()
                    .buildUpon()
                    .remove(Player.COMMAND_SEEK_TO_PREVIOUS)
                    .remove(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                    .remove(Player.COMMAND_SEEK_TO_NEXT)
                    .remove(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                    .add(Player.COMMAND_SEEK_BACK)
                    .add(Player.COMMAND_SEEK_FORWARD)
                    .build()
            }

            override fun getDuration(): Long {
                return if (ReaderPlaybackStore.hasSegments()) {
                    LOGICAL_TIMELINE_DURATION_MS
                } else {
                    C.TIME_UNSET
                }
            }

            override fun getCurrentPosition(): Long {
                return if (ReaderPlaybackStore.hasSegments()) {
                    (ReaderPlaybackStore.progressFraction() * LOGICAL_TIMELINE_DURATION_MS.toDouble())
                        .toLong()
                        .coerceIn(0L, LOGICAL_TIMELINE_DURATION_MS)
                } else {
                    0L
                }
            }

            override fun getBufferedPosition(): Long = duration.coerceAtLeast(0L)

            override fun isCurrentMediaItemSeekable(): Boolean = ReaderPlaybackStore.hasSegments()

            override fun getSeekBackIncrement(): Long = 1_000L

            override fun getSeekForwardIncrement(): Long = 1_000L

            override fun seekBack() {
                updateSpeed(ReaderPlaybackStore.uiState.value.speed - 0.1f)
            }

            override fun seekForward() {
                updateSpeed(ReaderPlaybackStore.uiState.value.speed + 0.1f)
            }

            override fun seekTo(positionMs: Long) {
                seekStoreTo(positionMs)
            }

            override fun seekTo(mediaItemIndex: Int, positionMs: Long) {
                seekStoreTo(positionMs)
            }

            private fun seekStoreTo(positionMs: Long) {
                if (!ReaderPlaybackStore.hasSegments()) {
                    return
                }

                val fraction = if (LOGICAL_TIMELINE_DURATION_MS <= 0L) {
                    0f
                } else {
                    (positionMs.toDouble() / LOGICAL_TIMELINE_DURATION_MS.toDouble()).toFloat()
                }.coerceIn(0f, 1f)

                ReaderPlaybackStore.seekToProgressFraction(fraction)
                updateNotification()

                if (player?.isPlaying == true) {
                    tts?.stop()
                    playCurrentSegment()
                }
            }
        }

        mediaSession = MediaSession.Builder(this, sessionPlayer!!)
            .setSessionActivity(
                android.app.PendingIntent.getActivity(
                    this,
                    100,
                    buildOpenMainActivityIntent(),
                    android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT
                )
            )
            .setCallback(
                object : MediaSession.Callback {
                    override fun onConnect(
                        session: MediaSession,
                        controller: MediaSession.ControllerInfo
                    ): MediaSession.ConnectionResult =
                        MediaSession.ConnectionResult.AcceptedResultBuilder(session).build()

                    override fun onMediaButtonEvent(
                        session: MediaSession,
                        controllerInfo: MediaSession.ControllerInfo,
                        intent: Intent
                    ): Boolean {
                        @Suppress("DEPRECATION")
                        val keyEvent = intent.getParcelableExtra<android.os.Parcelable>(Intent.EXTRA_KEY_EVENT) as? KeyEvent
                            ?: return false

                        if (keyEvent.action != KeyEvent.ACTION_DOWN) {
                            return true
                        }

                        when (keyEvent.keyCode) {
                            KeyEvent.KEYCODE_MEDIA_NEXT -> {
                                mainHandler.post { skipNext() }
                                return true
                            }
                            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                                mainHandler.post { skipPrevious() }
                                return true
                            }
                        }

                        return false
                    }
                }
            )
            .build()

        createNotificationChannel()
        setMediaNotificationProvider(
            object : MediaNotification.Provider {
                override fun createNotification(
                    mediaSession: MediaSession,
                    mediaButtonPreferences: com.google.common.collect.ImmutableList<androidx.media3.session.CommandButton>,
                    actionFactory: MediaNotification.ActionFactory,
                    onNotificationChangedCallback: MediaNotification.Provider.Callback
                ): MediaNotification {
                    return MediaNotification(NOTIFICATION_ID, buildMediaNotification(mediaSession))
                }

                override fun handleCustomCommand(
                    mediaSession: MediaSession,
                    action: String,
                    extras: android.os.Bundle
                ): Boolean = false
            }
        )

        serviceScope.launch {
            ReaderPlaybackStore.uiState.collect { state ->
                // A revised article invalidates the old utterance callbacks. Flush
                // that queue in place, without a pause/play pair or a smart rewind.
                if (state.playbackSession != speechSession && state.currentDocumentId == speechDocumentId &&
                    state.isPlaying && state.isReady && (currentUtteranceId != null || speechQueue.isNotEmpty()) &&
                    queueContinuationJob?.isActive != true && state === ReaderPlaybackStore.uiState.value) {
                    playCurrentSegment()
                    updateNotification()
                }
            }
        }

        initializeTts()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val result = super.onStartCommand(intent, flags, startId)

        // The service must stay exported for media controllers, so any app can
        // send it intents. Commands that change settings or position are only
        // honoured with this process's token; another app could otherwise
        // redirect every sentence to a TTS engine of its choosing.
        val action = intent?.action
        if (
            action in TOKEN_GUARDED_ACTIONS &&
            intent?.getStringExtra(EXTRA_COMMAND_TOKEN) != COMMAND_TOKEN
        ) {
            Log.w(TAG, "Ignoring $action without a valid in-app token")
            return result
        }

        when (intent?.action) {
            ACTION_PLAY -> handlePlayRequest()
            ACTION_PAUSE -> {
                cancelPendingUserPlay()
                player?.pause()
            }
            ACTION_SKIP_NEXT -> skipNext()
            ACTION_SKIP_PREVIOUS -> skipPrevious()
            ACTION_SPEED_DOWN -> updateSpeed(ReaderPlaybackStore.uiState.value.speed - 0.1f)
            ACTION_SPEED_UP -> updateSpeed(ReaderPlaybackStore.uiState.value.speed + 0.1f)
            ACTION_SET_SPEED -> {
                val speed = normalizeReaderSpeed(
                    intent.getFloatExtra(EXTRA_SPEED, ReaderPlaybackStore.uiState.value.speed)
                )
                player?.setPlaybackParameters(PlaybackParameters(speed))
            }
            ACTION_SET_VOICE -> {
                val voiceName = intent.getStringExtra(EXTRA_VOICE_NAME)?.takeIf { it.isNotBlank() }
                speechSettingsRepository.saveSelectedVoiceName(voiceName)
                applyPreferredVoice(tts, preferredVoiceName = voiceName)
                if (player?.isPlaying == true) {
                    tts?.stop()
                    playCurrentSegment()
                }
            }
            ACTION_SET_ENGINE -> {
                val enginePackage = intent.getStringExtra(EXTRA_ENGINE_PACKAGE)?.takeIf { it.isNotBlank() }
                speechSettingsRepository.saveSelectedEnginePackage(enginePackage)
                // A voice belongs to its engine; switching engines re-enters
                // automatic best-quality selection on the new engine.
                speechSettingsRepository.saveSelectedVoiceName(null)
                Log.i(TAG, "Switching TTS engine to ${enginePackage ?: "system default"}")
                if (player?.isPlaying == true) {
                    // Pause (which clears utterance/queue state via the player
                    // listener) and resume automatically once the new engine
                    // finishes binding.
                    pendingPlayAfterInit = true
                    keepForegroundOnNextPause = true
                    player?.pause()
                }
                ReaderPlaybackStore.markReady(false)
                resetTtsEngine()
                initializeTts()
            }
            ACTION_WARM_UP -> Unit
            ACTION_SEEK_TO_FRACTION -> {
                val fraction = intent.getFloatExtra(EXTRA_PROGRESS_FRACTION, ReaderPlaybackStore.progressFraction())
                ReaderPlaybackStore.seekToProgressFraction(fraction)
                updateNotification()
                if (player?.isPlaying == true) {
                    tts?.stop()
                    playCurrentSegment()
                }
            }
            ACTION_SEEK_TO_INDEX -> {
                val index = intent.getIntExtra(EXTRA_SEGMENT_INDEX, 0)
                ReaderPlaybackStore.setCurrentSegmentIndex(index)
                updateNotification()
                if (player?.isPlaying == true) {
                    playCurrentSegment()
                }
            }
        }

        return result
    }

    override fun onDestroy() {
        super.onDestroy()
        mainHandler.removeCallbacks(wakeLockRefreshRunnable)
        mainHandler.removeCallbacks(ttsInitTimeoutRunnable)
        engineGeneration++
        pendingPlayAfterInit = false
        cancelDelayedNotReadyStatus()
        cancelSpeechStartWatchdog()
        serviceScope.cancel()
        speechQueue.clear()
        tts?.stop()
        completionWatchdog.clear()
        tts?.shutdown()
        tts = null
        player?.release()
        player = null
        sessionPlayer = null
        mediaSession?.release()
        mediaSession = null
        releaseWakeLock()
        abandonAudioFocus()
        ReaderPlaybackStore.setSpeaking(false)
        ReaderPlaybackStore.setPlaying(false)
        ReaderPlaybackStore.markReady(false)
    }

    // A package can remain installed after it stops exposing a TTS service.
    // Validate against the service catalog, not merely application presence.
    private fun validatedSelectedEnginePackage(): String? {
        val saved = speechSettingsRepository.selectedEnginePackage() ?: return null
        val resolved = resolveSelectedSpeechEnginePackage(
            selectedPackage = saved,
            installedEngines = queryInstalledSpeechEngines(applicationContext)
        )
        if (resolved == null) {
            Log.w(TAG, "Selected TTS engine $saved is unavailable; using system default")
            speechSettingsRepository.saveSelectedEnginePackage(null)
            speechSettingsRepository.saveSelectedVoiceName(null)
            return null
        }
        return resolved
    }

    private fun initializeTts() {
        val generation = ++engineGeneration
        val enginePackage = validatedSelectedEnginePackage()
        usingExplicitEngine = enginePackage != null
        if (enginePackage != null) {
            Log.i(TAG, "Binding TTS engine $enginePackage")
        }
        val initListener = TextToSpeech.OnInitListener { status ->
            mainHandler.post {
                if (generation != engineGeneration) return@post
                mainHandler.removeCallbacks(ttsInitTimeoutRunnable)
                val engine = tts
                if (status != TextToSpeech.SUCCESS || engine == null) {
                    Log.e(TAG, "TTS engine bind failed (status=$status)")
                    ttsInitFailed = true
                    cancelPendingUserPlay()
                    ReaderPlaybackStore.markReady(false)
                    ReaderPlaybackStore.setStatus("Text-to-speech initialization failed.")
                    return@post
                }

                val languageStatus = engine.setLanguage(java.util.Locale.getDefault())
                if (
                    languageStatus == TextToSpeech.LANG_MISSING_DATA ||
                    languageStatus == TextToSpeech.LANG_NOT_SUPPORTED
                ) {
                    Log.e(TAG, "TTS language unavailable (status=$languageStatus)")
                    // Voice data can appear later (user installs it, engine
                    // finishes updating); flag the failure so a play tap
                    // retries the bind instead of staying dead until restart.
                    ttsInitFailed = true
                    cancelPendingUserPlay()
                    ReaderPlaybackStore.markReady(false)
                    ReaderPlaybackStore.setStatus("This device needs a text-to-speech voice installed.")
                    return@post
                }

                engine.setSpeechRate(ReaderPlaybackStore.uiState.value.speed)
                applyPreferredVoice(engine)
                engine.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        if (utteranceId == null) return
                        mainHandler.post {
                            if (!isCurrentSpeech()) return@post
                            if (
                                utteranceId != currentUtteranceId &&
                                speechQueue.firstOrNull()?.utteranceId == utteranceId
                            ) {
                                promoteQueuedUtterance()
                            }
                            if (!isActivePlaybackUtteranceForHeuristics(utteranceId, currentUtteranceId)) {
                                return@post
                            }
                            cancelSpeechStartWatchdog()
                            completionWatchdog.started(utteranceId,
                                currentUtterancePlaybackPlan?.spokenText?.length ?: 0, ReaderPlaybackStore.uiState.value.speed)
                            engineFreshlyInitialized = false
                            ReaderPlaybackStore.setSpeaking(true)
                        }
                    }

                    override fun onRangeStart(
                        utteranceId: String?,
                        start: Int,
                        end: Int,
                        frame: Int
                    ) {
                        mainHandler.post {
                            if (!isCurrentSpeech()) return@post
                            if (utteranceId == null || utteranceId != currentUtteranceId) return@post
                            completionWatchdog.progress(utteranceId, end)
                            val plan = currentUtterancePlaybackPlan ?: return@post
                            ReaderPlaybackStore.markRange(
                                currentUtteranceBaseOffset + plan.mapSpokenOffsetToOriginal(start),
                                currentUtteranceBaseOffset + plan.mapSpokenOffsetToOriginal(end, preferEnd = true)
                            )
                        }
                    }

                    override fun onDone(utteranceId: String?) {
                        mainHandler.post {
                            if (!isCurrentSpeech()) return@post
                            if (!isActivePlaybackUtteranceForHeuristics(utteranceId, currentUtteranceId)) {
                                return@post
                            }

                            completionWatchdog.clear()
                            hasRetriedSpeechStart = false
                            hasSoftRetriedSpeechStart = false
                            cancelSpeechStartWatchdog()
                            currentUtteranceId = null
                            currentUtteranceBaseOffset = 0
                            currentUtterancePlaybackPlan = null
                            if (player?.isPlaying != true) {
                                ReaderPlaybackStore.setSpeaking(false)
                                return@post
                            }

                            val queuedNext = speechQueue.firstOrNull()
                            if (queuedNext != null) {
                                // The next segment is already synthesizing in the engine
                                // queue; its onStart promotes it. Arming the watchdog here
                                // covers a queued utterance that never begins.
                                scheduleSpeechStartWatchdog(queuedNext.utteranceId)
                                return@post
                            }

                            if (ReaderPlaybackStore.advanceToNextSegment()) {
                                updateNotification()
                                playCurrentSegment()
                            } else {
                                handleDocumentFinished()
                            }
                        }
                    }

                    override fun onStop(utteranceId: String?, interrupted: Boolean) {
                        if (utteranceId != null) mainHandler.post { pauseInterruptedSpeech(utteranceId, "engine stopped") }
                    }

                    override fun onError(utteranceId: String?) {
                        mainHandler.post {
                            if (!isCurrentSpeech()) return@post
                            if (!isActivePlaybackUtteranceForHeuristics(utteranceId, currentUtteranceId)) {
                                return@post
                            }

                            recoverFromSpeechStartupFailure("Read aloud failed during playback.")
                        }
                    }
                })

                Log.i(TAG, "TTS engine ready")
                ttsInitFailed = false
                ReaderPlaybackStore.markReady(true)
                cancelDelayedNotReadyStatus()
                // The first utterance after an engine bind is the slowest (voice data
                // loads lazily); the watchdog uses a longer grace period for it.
                engineFreshlyInitialized = true
                if (pendingPlayAfterInit) {
                    pendingPlayAfterInit = false
                    handlePlayRequest(resetSpeechStartupRetry = false)
                }
            }
        }
        val boundEngine = if (enginePackage != null) {
            TextToSpeech(applicationContext, initListener, enginePackage)
        } else {
            TextToSpeech(applicationContext, initListener)
        }
        tts = boundEngine
        // Some engines never deliver the init callback (crashed or hung engine
        // process). Without this, isReady stays false forever and every play
        // tap just waits again; marking the bind failed lets the next tap rebind.
        mainHandler.removeCallbacks(ttsInitTimeoutRunnable)
        ttsInitTimeoutRunnable = Runnable {
            if (tts === boundEngine && !ReaderPlaybackStore.uiState.value.isReady) {
                Log.e(TAG, "TTS engine did not finish binding within ${TTS_INIT_TIMEOUT_MS}ms")
                ttsInitFailed = true
                cancelPendingUserPlay()
                ReaderPlaybackStore.setStatus(getString(R.string.message_tts_engine_not_responding))
            }
        }
        mainHandler.postDelayed(ttsInitTimeoutRunnable, TTS_INIT_TIMEOUT_MS)
    }

    private fun handlePlayRequest(resetSpeechStartupRetry: Boolean = true) {
        // The play request arrives via startForegroundService(), so startForeground()
        // must run before any early return or the system kills the app on API 31+.
        if (!ensureForegroundNotification()) {
            cancelPendingUserPlay()
            ReaderPlaybackStore.setStatus(getString(R.string.message_open_reader_to_play))
            return
        }
        if (resetSpeechStartupRetry) {
            Log.i(TAG, "Play requested: ready=" + ReaderPlaybackStore.uiState.value.isReady +
                ", transport=" + player?.playbackState + ", pending=" + pendingPlayAfterInit)
            hasRetriedSpeechStart = false
            hasSoftRetriedSpeechStart = false
        }
        ensurePreparedPlayer()
        if (!ReaderPlaybackStore.uiState.value.isReady) {
            pendingPlayAfterInit = true
            updateNotification()
            if (ttsInitFailed) {
                // A failed engine bind never retries on its own (its init callback
                // has already run); each explicit play tap gets one fresh attempt.
                Log.i(TAG, "Play requested after failed TTS init; retrying engine bind")
                ttsInitFailed = false
                resetTtsEngine()
                initializeTts()
            }
            scheduleDelayedNotReadyStatus()
            return
        }

        cancelDelayedNotReadyStatus()
        if (!ReaderPlaybackStore.hasSegments()) {
            ReaderPlaybackStore.setStatus(getString(R.string.message_nothing_readable_to_play))
            return
        }

        if (player?.isPlaying == true && currentUtteranceId == null && queueContinuationJob?.isActive != true) {
            // Transport running but nothing queued in the engine (a lost
            // callback, an engine that died mid-sentence): treat the tap as
            // "start speaking again" instead of ignoring it.
            Log.w(TAG, "Play tapped while playing silently; restarting the current sentence")
            playCurrentSegment()
            return
        }

        player?.play()
    }

    private fun ensurePreparedPlayer() {
        val exoPlayer = player ?: return
        val state = ReaderPlaybackStore.uiState.value
        val documentId = state.currentDocumentId ?: return
        if (loadedSession == state.playbackSession) {
            if (exoPlayer.playbackState == Player.STATE_IDLE) exoPlayer.prepare()
            return
        }

        val mediaItem = MediaItem.Builder()
            .setMediaId(documentId)
            .setMediaMetadata(
                MediaMetadata.Builder().apply {
                    setTitle(state.currentTitle)
                    setDisplayTitle(state.currentTitle)
                    setIsPlayable(true)
                    notificationArtworkData?.let {
                        setArtworkData(it, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                    }
                }.build()
            )
            .build()

        val silenceSource = SilenceMediaSource(SILENCE_DURATION_US).apply {
            updateMediaItem(mediaItem)
        }

        exoPlayer.setMediaSource(silenceSource)
        exoPlayer.prepare()
        loadedSession = state.playbackSession
    }

    private fun playCurrentSegment() {
        val exoPlayer = player
        val engine = tts
        if (exoPlayer == null || engine == null || !ReaderPlaybackStore.uiState.value.isReady) {
            if (pendingPlayAfterInit) {
                scheduleDelayedNotReadyStatus()
            } else {
                ReaderPlaybackStore.setStatus("Read aloud is not ready on this device.")
            }
            return
        }

        val state = ReaderPlaybackStore.uiState.value
        speechDocumentId = state.currentDocumentId
        speechSession = state.playbackSession
        cancelDelayedNotReadyStatus()
        ReaderPlaybackStore.refreshSpeechPlan(speechSettingsRepository.smartSkipping())
        val segment = ReaderPlaybackStore.currentSegment()
        if (segment == null) {
            ReaderPlaybackStore.setStatus(getString(R.string.message_nothing_readable_to_play))
            exoPlayer.pause()
            return
        }

        val playbackText = ReaderPlaybackStore.currentPlaybackText()
        if (playbackText == null) {
            if (ReaderPlaybackStore.advanceToNextSegment()) {
                playCurrentSegment()
            } else {
                handleDocumentFinished()
            }
            return
        }

        val segmentIndex = ReaderPlaybackStore.uiState.value.currentSegmentIndex
        val utteranceId = nextUtteranceId(segmentIndex)
        val baseOffset = ReaderPlaybackStore.uiState.value.currentCharOffset
        val playbackPlan = buildSpeechPlaybackPlan(segment.text, baseOffset)
        completionWatchdog.clear()
        speechQueue.clear()
        currentUtteranceId = utteranceId
        currentUtteranceBaseOffset = baseOffset
        currentUtterancePlaybackPlan = playbackPlan
        scheduleSpeechStartWatchdog(utteranceId)
        val result = speakSegment(engine, segment, segmentIndex, playbackPlan, TextToSpeech.QUEUE_FLUSH,
            utteranceId, baseOffset)
        if (result == TextToSpeech.ERROR) {
            recoverFromSpeechStartupFailure("Read aloud could not start.")
            return
        }
        topUpSpeechQueue(engine)
    }

    private fun speakSegment(
        engine: TextToSpeech,
        segment: SpeechSegment,
        index: Int,
        plan: SpeechPlaybackPlan,
        mode: Int,
        utteranceId: String,
        startOffset: Int = 0
    ): Int {
        val enabled = speechSettingsRepository.quoteNarration()
        var speechMode = mode
        if (enabled && segment.isQuote && startOffset == 0 && ReaderPlaybackStore.segmentAt(index - 1)?.isQuote != true) {
            // Cue callbacks must never advance the reader or highlight words.
            // Only the first request may flush, or the passage would cancel its own cue.
            engine.setPitch(1f)
            val cue = engine.speak(getString(R.string.speech_quote), mode, null, "cue_$utteranceId")
            if (cue == TextToSpeech.SUCCESS) {
                speechMode = TextToSpeech.QUEUE_ADD
                engine.playSilentUtterance(QUOTE_PAUSE_MS, speechMode, "pause_$utteranceId")
            }
        }
        engine.setPitch(segment.narrationPitch(enabled))
        return engine.speak(plan.spokenText, speechMode, null, utteranceId)
    }

    // Serial suffix keeps every utterance id unique: after a seek within the same
    // segment, a stale onDone from the flushed utterance can no longer be mistaken
    // for the replacement and trigger a premature advance.
    private fun nextUtteranceId(segmentIndex: Int): String {
        return "pdf_segment_${segmentIndex}_${utteranceSerial++}"
    }

    // Keeps the next segments queued inside the engine (QUEUE_ADD) so playback flows
    // through segment boundaries without the onDone -> main thread -> speak() gap.
    private fun topUpSpeechQueue(engine: TextToSpeech) {
        val segmentCount = ReaderPlaybackStore.segmentCount()
        var nextIndex = (speechQueue.lastOrNull()?.segmentIndex
            ?: ReaderPlaybackStore.uiState.value.currentSegmentIndex) + 1
        while (speechQueue.size < SPEECH_QUEUE_LOOKAHEAD && nextIndex < segmentCount) {
            val segment = ReaderPlaybackStore.segmentAt(nextIndex) ?: return
            val plan = buildSpeechPlaybackPlan(segment.text)
            val utteranceId = nextUtteranceId(nextIndex)
            if (speakSegment(engine, segment, nextIndex, plan, TextToSpeech.QUEUE_ADD, utteranceId) == TextToSpeech.ERROR) {
                return
            }
            speechQueue.addLast(QueuedUtterance(utteranceId, nextIndex, plan))
            nextIndex++
        }
    }

    private fun promoteQueuedUtterance() {
        val queued = speechQueue.removeFirstOrNull() ?: return
        while (ReaderPlaybackStore.uiState.value.currentSegmentIndex < queued.segmentIndex) {
            if (!ReaderPlaybackStore.advanceToNextSegment()) {
                break
            }
        }
        completionWatchdog.clear()
        currentUtteranceId = queued.utteranceId
        currentUtteranceBaseOffset = 0
        currentUtterancePlaybackPlan = queued.plan
        updateNotification()
        tts?.let { topUpSpeechQueue(it) }
    }

    // End of a document. With "continue with To read" on and the app alive, the
    // next unfinished item is opened and read without stopping: the silent
    // transport keeps playing meanwhile, so the service stays in the
    // foreground (screen off works) and a user pause cancels the hand-off.
    private fun handleDocumentFinished() {
        val finishedId = ReaderPlaybackStore.uiState.value.currentDocumentId
        val provider = ReaderListeningQueue.nextDocumentProvider
        if (finishedId == null || provider == null || !speechSettingsRepository.continueWithReadingList()) {
            ReaderPlaybackStore.setStatus("Finished reading.")
            player?.pause()
            return
        }

        ReaderPlaybackStore.setStatus(getString(R.string.message_queue_opening_next))
        queueContinuationJob?.cancel()
        queueContinuationJob = serviceScope.launch {
            val next = try {
                provider(finishedId) { document ->
                    withContext(Dispatchers.Default) {
                        ReaderPlaybackStore.loadDocument(document, ReaderStorageRepository(application),
                            speechSettingsRepository.smartSkipping())
                    }
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "Opening the next To read item failed", error)
                null
            }
            if (player?.isPlaying != true) {
                return@launch
            }
            if (next == null || next.sourceLabel == finishedId || next.displayBlocks.isEmpty()) {
                ReaderPlaybackStore.setStatus("Finished reading.")
                player?.pause()
                return@launch
            }
            Log.i(TAG, "Continuing with next To read item ${next.sourceLabel}")
            ReaderPlaybackStore.resumeAfterPause(speechSettingsRepository.smartRewind())
            ReaderPlaybackStore.setStatus(getString(R.string.message_queue_now_reading, next.title))
            updateNotification()
            playCurrentSegment()
        }
    }

    private fun scheduleDelayedNotReadyStatus() {
        mainHandler.removeCallbacks(delayedNotReadyStatusRunnable)
        mainHandler.postDelayed(delayedNotReadyStatusRunnable, NOT_READY_STATUS_GRACE_MS)
    }

    private fun cancelDelayedNotReadyStatus() {
        mainHandler.removeCallbacks(delayedNotReadyStatusRunnable)
    }

    private fun scheduleSpeechStartWatchdog(utteranceId: String) {
        speechStartWatchdogUtteranceId = utteranceId
        mainHandler.removeCallbacks(speechStartWatchdogRunnable)
        // Explicitly selected engines may be neural engines (Kokoro/Piper) that
        // legitimately take seconds to synthesize a fresh utterance.
        val baseTimeoutMs = if (usingExplicitEngine) {
            EXPLICIT_ENGINE_SPEECH_START_TIMEOUT_MS
        } else {
            SPEECH_START_TIMEOUT_MS
        }
        val timeoutMs = if (engineFreshlyInitialized) {
            maxOf(baseTimeoutMs, FIRST_SPEECH_START_TIMEOUT_MS)
        } else {
            baseTimeoutMs
        }
        mainHandler.postDelayed(speechStartWatchdogRunnable, timeoutMs)
    }

    private fun cancelSpeechStartWatchdog() {
        speechStartWatchdogUtteranceId = null
        mainHandler.removeCallbacks(speechStartWatchdogRunnable)
    }

    private fun resetTtsEngine() {
        tts?.stop()
        tts?.shutdown()
        tts = null
    }

    private fun recoverFromSpeechStartupFailure(statusMessage: String) {
        Log.w(
            TAG,
            "Speech startup recovery (softRetried=$hasSoftRetriedSpeechStart, " +
                "engineRetried=$hasRetriedSpeechStart): $statusMessage"
        )
        cancelDelayedNotReadyStatus()
        cancelSpeechStartWatchdog()
        completionWatchdog.clear()
        speechQueue.clear()
        currentUtteranceId = null
        currentUtteranceBaseOffset = 0
        currentUtterancePlaybackPlan = null
        ReaderPlaybackStore.setSpeaking(false)

        // First failure: re-speak on the existing engine. A slow first utterance
        // (voice data still loading) must not pay a full engine teardown + rebind.
        if (!hasSoftRetriedSpeechStart) {
            hasSoftRetriedSpeechStart = true
            tts?.stop()
            if (player?.isPlaying == true) {
                playCurrentSegment()
                return
            }
        }

        if (!shouldRetrySpeechStartupForHeuristics(hasRetriedSpeechStart)) {
            ReaderPlaybackStore.setStatus(statusMessage)
            player?.pause()
            return
        }

        hasRetriedSpeechStart = true
        pendingPlayAfterInit = true
        ReaderPlaybackStore.markReady(false)
        ReaderPlaybackStore.setStatus("Retrying read aloud...")
        keepForegroundOnNextPause = true
        player?.pause()
        resetTtsEngine()
        initializeTts()
    }

    private fun skipNext() {
        if (!ReaderPlaybackStore.hasSegments()) {
            ReaderPlaybackStore.setStatus("Nothing loaded to skip.")
            return
        }

        ReaderPlaybackStore.setCurrentSegmentIndex(
            (ReaderPlaybackStore.uiState.value.currentSegmentIndex + 1)
                .coerceAtMost(ReaderPlaybackStore.segmentCount() - 1)
        )
        updateNotification()

        if (player?.isPlaying == true) {
            tts?.stop()
            playCurrentSegment()
        }
    }

    private fun skipPrevious() {
        if (!ReaderPlaybackStore.hasSegments()) {
            ReaderPlaybackStore.setStatus("Nothing loaded to skip.")
            return
        }

        ReaderPlaybackStore.setCurrentSegmentIndex(
            (ReaderPlaybackStore.uiState.value.currentSegmentIndex - 1).coerceAtLeast(0)
        )
        updateNotification()

        if (player?.isPlaying == true) {
            tts?.stop()
            playCurrentSegment()
        }
    }

    private fun updateSpeed(speed: Float) {
        val clamped = normalizeReaderSpeed(speed)
        ReaderPlaybackStore.setSpeed(clamped)
        speechSettingsRepository.saveSelectedSpeed(clamped)
        tts?.setSpeechRate(clamped)
        updateNotification()
        // The rate only applies to utterances submitted after this call; restart the
        // current segment so the change is audible immediately instead of two
        // queued segments later.
        if (player?.isPlaying == true) {
            tts?.stop()
            playCurrentSegment()
        }
    }

    private fun pauseInterruptedSpeech(id: String, reason: String) {
        if (!isCurrentSpeech() || id != currentUtteranceId || player?.isPlaying != true) return
        Log.w(TAG, "Speech interrupted ($reason): $id")
        player?.pause()
        ReaderPlaybackStore.setStatus(getString(R.string.message_tts_engine_not_responding))
    }

    private fun cancelPendingUserPlay() {
        val waiting = pendingPlayAfterInit
        pendingPlayAfterInit = false
        pausedForTransientFocusLoss = false
        cancelDelayedNotReadyStatus()
        if (waiting && player?.playWhenReady != true) {
            updateNotification()
            stopForeground(Service.STOP_FOREGROUND_DETACH)
        }
    }

    private fun applyPreferredVoice(
        engine: TextToSpeech?,
        preferredVoiceName: String? = speechSettingsRepository.selectedVoiceName()
    ) {
        val ttsEngine = engine ?: return
        val targetName = preferredVoiceName?.takeIf { it.isNotBlank() }
        if (targetName == null) {
            ttsEngine.setLanguage(java.util.Locale.getDefault())
            applyBestQualityDefaultVoice(ttsEngine)
            return
        }

        val voice = ttsEngine.voices
            ?.firstOrNull { it.name == targetName && !it.isNetworkConnectionRequired }
        if (voice == null) {
            ReaderPlaybackStore.setStatus(getString(R.string.message_voice_not_available))
            return
        }

        val result = ttsEngine.setVoice(voice)
        if (result == TextToSpeech.ERROR) {
            ReaderPlaybackStore.setStatus(getString(R.string.message_voice_not_available))
        }
    }

    // With no pinned voice, upgrade from the engine's default to its best local
    // voice for the device language: engine defaults are frequently the oldest,
    // most robotic variant even when far better voices are installed.
    private fun applyBestQualityDefaultVoice(ttsEngine: TextToSpeech) {
        val voices = runCatching { ttsEngine.voices }.getOrNull().orEmpty()
        if (voices.isEmpty()) {
            return
        }
        val defaultLocale = java.util.Locale.getDefault()
        val bestVoiceName = pickBestQualityVoiceNameForHeuristics(
            voices = voices.map { it.toSpeechVoiceRankingInput() },
            defaultLanguage = defaultLocale.language,
            defaultCountry = defaultLocale.country
        ) ?: return
        val bestVoice = voices.firstOrNull { it.name == bestVoiceName } ?: return
        // setLanguage above already applied the engine default; capture it so the
        // log shows what automatic mode upgraded from.
        val engineDefaultVoice = runCatching { ttsEngine.voice }.getOrNull()
        if (ttsEngine.setVoice(bestVoice) == TextToSpeech.SUCCESS) {
            Log.i(
                TAG,
                "Auto-selected best quality voice: ${bestVoice.name} (quality=${bestVoice.quality}) " +
                    "replacing engine default ${engineDefaultVoice?.name} " +
                    "(quality=${engineDefaultVoice?.quality ?: -1})"
            )
        }
    }

    private fun requestAudioFocus(): Int = audioManager.requestAudioFocus(audioFocusRequest)

    private fun abandonAudioFocus() {
        audioManager.abandonAudioFocusRequest(audioFocusRequest)
    }

    private fun acquireWakeLock() {
        if (!wakeLock.isHeld) {
            wakeLock.acquire(WAKE_LOCK_TIMEOUT_MS)
        }
        scheduleWakeLockRefresh()
    }

    private fun releaseWakeLock() {
        mainHandler.removeCallbacks(wakeLockRefreshRunnable)
        if (wakeLock.isHeld) {
            wakeLock.release()
        }
    }

    private fun scheduleWakeLockRefresh() {
        mainHandler.removeCallbacks(wakeLockRefreshRunnable)
        mainHandler.postDelayed(wakeLockRefreshRunnable, WAKE_LOCK_REFRESH_MS)
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            getString(R.string.notification_channel_playback),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_playback_description)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildMediaNotification(session: MediaSession): Notification {
        val uiState = ReaderPlaybackStore.uiState.value
        val isPlaying = session.player.isPlaying || session.player.playWhenReady || uiState.waitingForSpeechEngine
        val contentIntent = PendingIntent.getActivity(
            this,
            100,
            buildOpenMainActivityIntent(),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val slowerIntent = PendingIntent.getService(
            this,
            104,
            Intent(this, ReaderPlaybackService::class.java).setAction(ACTION_SPEED_DOWN),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val playPauseIntent = PendingIntent.getService(
            this,
            102,
            Intent(this, ReaderPlaybackService::class.java)
                .setAction(if (isPlaying) ACTION_PAUSE else ACTION_PLAY),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val fasterIntent = PendingIntent.getService(
            this,
            105,
            Intent(this, ReaderPlaybackService::class.java).setAction(ACTION_SPEED_UP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val slowerAction = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_menu_revert),
            getString(R.string.action_slower),
            slowerIntent
        ).build()
        val playPauseAction = Notification.Action.Builder(
            Icon.createWithResource(
                this,
                if (isPlaying) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play
            ),
            getString(if (isPlaying) R.string.action_pause else R.string.action_play),
            playPauseIntent
        ).build()
        val fasterAction = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_input_add),
            getString(R.string.action_faster),
            fasterIntent
        ).build()

        return Notification.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setLargeIcon(notificationArtwork)
            .setContentTitle(uiState.currentTitle.ifBlank { getString(R.string.app_name) })
            .setContentIntent(contentIntent)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setOngoing(isPlaying)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .addAction(slowerAction)
            .addAction(playPauseAction)
            .addAction(fasterAction)
            .setStyle(
                Notification.MediaStyle()
                    .setMediaSession(session.platformToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )
            .build()
    }

    // Returns false when the system refuses the foreground start (Android 12+
    // forbids it from the background without an exemption); callers then stay
    // paused instead of crashing the process.
    private fun ensureForegroundNotification(): Boolean {
        val session = mediaSession ?: return false
        return try {
            startForeground(NOTIFICATION_ID, buildMediaNotification(session))
            true
        } catch (error: Exception) {
            Log.w(TAG, "startForeground was refused; staying paused", error)
            false
        }
    }

    private fun updateNotification() {
        val session = mediaSession ?: return
        notificationManager.notify(NOTIFICATION_ID, buildMediaNotification(session))
    }

    private fun buildOpenMainActivityIntent(): Intent {
        return Intent(this, MainActivity::class.java).addFlags(
            Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        )
    }

    private data class QueuedUtterance(
        val utteranceId: String,
        val segmentIndex: Int,
        val plan: SpeechPlaybackPlan
    )

    companion object {
        private const val TAG = "ReadPlayback"
        private const val NOTIFICATION_CHANNEL_ID = "turing_pdf_playback"
        private const val NOTIFICATION_ID = 4101
        private const val ACTION_PLAY = "org.read.mobile.action.PLAY"
        private const val ACTION_PAUSE = "org.read.mobile.action.PAUSE"
        private const val ACTION_SKIP_NEXT = "org.read.mobile.action.SKIP_NEXT"
        private const val ACTION_SKIP_PREVIOUS = "org.read.mobile.action.SKIP_PREVIOUS"
        private const val ACTION_SPEED_DOWN = "org.read.mobile.action.SPEED_DOWN"
        private const val ACTION_SPEED_UP = "org.read.mobile.action.SPEED_UP"
        private const val ACTION_SET_SPEED = "org.read.mobile.action.SET_SPEED"
        private const val ACTION_SET_VOICE = "org.read.mobile.action.SET_VOICE"
        private const val ACTION_SET_ENGINE = "org.read.mobile.action.SET_ENGINE"
        private const val ACTION_SEEK_TO_FRACTION = "org.read.mobile.action.SEEK_TO_FRACTION"
        private const val ACTION_SEEK_TO_INDEX = "org.read.mobile.action.SEEK_TO_INDEX"
        private const val EXTRA_SPEED = "speed"
        private const val EXTRA_VOICE_NAME = "voice_name"
        private const val EXTRA_ENGINE_PACKAGE = "engine_package"
        private const val EXTRA_PROGRESS_FRACTION = "progress_fraction"
        private const val EXTRA_SEGMENT_INDEX = "segment_index"
        private const val EXTRA_COMMAND_TOKEN = "org.read.mobile.extra.COMMAND_TOKEN"
        // Random per process; only code running inside Read! can know it.
        // Play/pause/speed stay unguarded: the media notification sends them
        // and may outlive the process that created it.
        private val COMMAND_TOKEN: String = java.util.UUID.randomUUID().toString()
        private val TOKEN_GUARDED_ACTIONS = setOf(
            ACTION_SET_ENGINE,
            ACTION_SET_VOICE,
            ACTION_SET_SPEED,
            ACTION_SEEK_TO_FRACTION,
            ACTION_SEEK_TO_INDEX,
            ACTION_SKIP_NEXT,
            ACTION_SKIP_PREVIOUS
        )
        private const val ACTION_WARM_UP = "org.read.mobile.action.WARM_UP"
        private const val SILENCE_DURATION_US = 86_400_000_000L
        private const val LOGICAL_TIMELINE_DURATION_MS = 1_000_000L
        private const val NOT_READY_STATUS_GRACE_MS = 1_500L
        private const val SPEECH_START_TIMEOUT_MS = 2_500L
        private const val FIRST_SPEECH_START_TIMEOUT_MS = 6_500L
        private const val TTS_INIT_TIMEOUT_MS = 15_000L
        private const val EXPLICIT_ENGINE_SPEECH_START_TIMEOUT_MS = 8_000L
        private const val QUOTE_PAUSE_MS = 150L
        private const val SPEECH_QUEUE_LOOKAHEAD = 2
        private const val WAKE_LOCK_TIMEOUT_MS = 15 * 60 * 1000L
        private const val WAKE_LOCK_REFRESH_MS = 10 * 60 * 1000L

        fun play(context: Context) {
            startForeground(context, Intent(context, ReaderPlaybackService::class.java).setAction(ACTION_PLAY))
        }

        // Starts the service (and with it the TTS engine bind) without playing, so
        // the first play tap does not pay the 1-3s cold engine initialization.
        fun warmUp(context: Context) {
            runCatching {
                context.startService(
                    Intent(context, ReaderPlaybackService::class.java).setAction(ACTION_WARM_UP)
                )
            }
        }

        fun pause(context: Context) {
            start(context, Intent(context, ReaderPlaybackService::class.java).setAction(ACTION_PAUSE))
        }

        fun skipNext(context: Context) {
            start(context, Intent(context, ReaderPlaybackService::class.java).setAction(ACTION_SKIP_NEXT))
        }

        fun skipPrevious(context: Context) {
            start(context, Intent(context, ReaderPlaybackService::class.java).setAction(ACTION_SKIP_PREVIOUS))
        }

        fun setSpeed(context: Context, speed: Float) {
            start(
                context,
                Intent(context, ReaderPlaybackService::class.java)
                    .setAction(ACTION_SET_SPEED)
                    .putExtra(EXTRA_SPEED, speed)
            )
        }

        fun setVoice(context: Context, voiceName: String?) {
            start(
                context,
                Intent(context, ReaderPlaybackService::class.java)
                    .setAction(ACTION_SET_VOICE)
                    .putExtra(EXTRA_VOICE_NAME, voiceName)
            )
        }

        fun setEngine(context: Context, enginePackage: String?) {
            start(
                context,
                Intent(context, ReaderPlaybackService::class.java)
                    .setAction(ACTION_SET_ENGINE)
                    .putExtra(EXTRA_ENGINE_PACKAGE, enginePackage)
            )
        }

        fun seekToFraction(context: Context, fraction: Float) {
            start(
                context,
                Intent(context, ReaderPlaybackService::class.java)
                    .setAction(ACTION_SEEK_TO_FRACTION)
                    .putExtra(EXTRA_PROGRESS_FRACTION, fraction.coerceIn(0f, 1f))
            )
        }

        fun seekToSegment(context: Context, index: Int) {
            start(
                context,
                Intent(context, ReaderPlaybackService::class.java)
                    .setAction(ACTION_SEEK_TO_INDEX)
                    .putExtra(EXTRA_SEGMENT_INDEX, index)
            )
        }

        private fun start(context: Context, intent: Intent) {
            context.startService(intent.putExtra(EXTRA_COMMAND_TOKEN, COMMAND_TOKEN))
        }

        private fun startForeground(context: Context, intent: Intent) {
            ContextCompat.startForegroundService(context, intent.putExtra(EXTRA_COMMAND_TOKEN, COMMAND_TOKEN))
        }
    }
}
