package com.example.narration

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.Process
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.media.app.NotificationCompat.MediaStyle
import androidx.media.session.MediaButtonReceiver
import com.example.CadenceApplication
import com.example.MainActivity
import com.example.R
import com.example.ai.AiFailureInfo
import com.example.ai.AiFailureKind
import com.example.ai.FallbackPolicy
import com.example.ai.GeminiAiSupport
import com.example.ai.GeminiProsodyEngine
import com.example.ai.HeuristicProsodyAnalyzer
import com.example.ai.KittenModelManager
import com.example.ai.KokoroCacheKey
import com.example.ai.KokoroModelManager
import com.example.ai.KokoroPcmChunk
import com.example.ai.KokoroPrefetchCache
import com.example.ai.KokoroSentenceSplitter
import com.example.ai.KokoroTtsEngine
import com.example.ai.OfflineFallbackChoice
import com.example.ai.OfflineModelRegistry
import com.example.ai.OfflineTtsPlayer
import com.example.ai.StitchedChapterTrack
import com.example.ai.StreamingPcmJitterBuffer
import com.example.ai.TonePolicy
import com.example.data.BookEntity
import com.example.data.ChapterAudioTrackEntity
import com.example.data.ChapterEntity
import com.example.data.LibraryRepository
import com.example.data.OfflineNeuralEngine
import com.example.data.PreferencesRepository
import com.example.data.ProsodySegmentEntity
import com.example.data.ReaderPreferences
import com.example.data.VoiceMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import kotlin.coroutines.resume

private const val TAG = "NarrationService"
private const val CHANNEL_ID = "cadence_narration_channel"
private const val NOTIFICATION_ID = 4201

class NarrationService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var libraryRepo: LibraryRepository
    private lateinit var prefsRepo: PreferencesRepository
    private lateinit var audioManager: AudioManager
    private lateinit var notificationManager: NotificationManager
    private lateinit var mediaSession: MediaSessionCompat
    private lateinit var offlineTts: OfflineTtsPlayer
    private val aiEngine = GeminiProsodyEngine.shared
    private val kokoroEngine = KokoroTtsEngine.shared
    private val kokoroCache = KokoroPrefetchCache()
    private val pcmPlayer = GaplessPcmPlayer()

    private var wakeLock: PowerManager.WakeLock? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private var mediaPlayer: MediaPlayer? = null
    private var playbackJob: Job? = null
    private var prefetchJob: Job? = null
    private var kokoroPrefetchJob: Job? = null
    private var rollingRenderJob: Job? = null
    private var sleepTimerJob: Job? = null

    private var activeBook: BookEntity? = null
    private var activeChapters: List<ChapterEntity> = emptyList()
    private var currentChapterIndex = 0
    private var currentParagraphIndex = 0
    private var activeLiveKokoroChapter = -1
    private var currentPrefs = ReaderPreferences()
    private var isPaused = true
    private var resumeAfterTransientFocusLoss = false
    private var aiCooldownUntilMs = 0L
    private var consecutiveAiFailures = 0

    private val becomingNoisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY && !isPaused) {
                pausePlayback()
            }
        }
    }

    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                resumeAfterTransientFocusLoss = false
                pausePlayback()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                if (!isPaused) {
                    resumeAfterTransientFocusLoss = true
                    pausePlayback()
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                runCatching { mediaPlayer?.setVolume(0.28f, 0.28f) }
                pcmPlayer.setVolume(0.28f)
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                runCatching { mediaPlayer?.setVolume(1.0f, 1.0f) }
                pcmPlayer.setVolume(1.0f)
                if (resumeAfterTransientFocusLoss) {
                    resumeAfterTransientFocusLoss = false
                    resumePlayback()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        val app = application as CadenceApplication
        libraryRepo = app.libraryRepository
        prefsRepo = app.preferencesRepository
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        offlineTts = OfflineTtsPlayer(this)
        OfflineModelRegistry.refreshAll(this)

        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Cadence::NarrationWakeLock")

        createNotificationChannel()
        initMediaSession()
        ContextCompat.registerReceiver(
            this,
            becomingNoisyReceiver,
            IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        val deviceProfile = kokoroEngine.deviceProfileFor(this)
        kokoroCache.setMaxBytes(deviceProfile.prefetchCacheMaxBytes)
        pcmPlayer.configureForProfile(
            multiplier = deviceProfile.audioTrackBufferMultiplier,
            minBytes = deviceProfile.audioTrackMinBufferBytes
        )

        serviceScope.launch {
            prefsRepo.preferences.collect { prefs ->
                val speedChanged = prefs.speedMultiplier != currentPrefs.speedMultiplier
                val engineChanged = prefs.offlineNeuralEngine != currentPrefs.offlineNeuralEngine
                val pocketSpeedChanged = prefs.pocketSpeedProfile != currentPrefs.pocketSpeedProfile
                val voiceChanged = engineChanged ||
                    prefs.kokoroVoice != currentPrefs.kokoroVoice ||
                    prefs.pocketVoice != currentPrefs.pocketVoice ||
                    prefs.kittenVoice != currentPrefs.kittenVoice
                val tonesChanged = prefs.enabledTones != currentPrefs.enabledTones
                val kokoroSettingsChanged = voiceChanged ||
                    pocketSpeedChanged ||
                    prefs.expressiveness != currentPrefs.expressiveness ||
                    speedChanged ||
                    tonesChanged
                val switchedToKokoro = prefs.voiceMode == VoiceMode.LOCAL_NEURAL &&
                    currentPrefs.voiceMode != VoiceMode.LOCAL_NEURAL
                currentPrefs = prefs
                if (speedChanged) applySpeedToActivePlayer(prefs.speedMultiplier)
                if (prefs.voiceMode == VoiceMode.LOCAL_NEURAL &&
                    (switchedToKokoro || engineChanged) &&
                    deviceProfile.allowEagerModelWarmup
                ) {
                    val warmEngine = prefs.offlineNeuralEngine
                    val warmVoice = prefs.kokoroVoice
                    serviceScope.launch(Dispatchers.Default) {
                        kokoroEngine.warmUpIfReady(this@NarrationService, warmEngine, warmVoice)
                    }
                }
                if (tonesChanged) {
                    // Restart rolling look-ahead immediately so upcoming audio matches the new tone filter.
                    prefetchJob?.cancel()
                    prefetchJob = null
                    val book = activeBook
                    if (!isPaused && book != null && currentPrefs.voiceMode == VoiceMode.HYBRID_AI) {
                        ensurePrefetchQueue(book.id, currentChapterIndex, currentParagraphIndex + 1, forceRestart = true)
                    }
                }
                if (kokoroSettingsChanged) {
                    kokoroPrefetchJob?.cancel()
                    kokoroPrefetchJob = null
                    if (voiceChanged || speedChanged) {
                        kokoroCache.clear()
                    }
                    val book = activeBook
                    if (!isPaused && book != null && isUsingKokoroNow()) {
                        ensureKokoroPrefetchQueue(book.id, currentChapterIndex, currentParagraphIndex + 1, forceRestart = true)
                    }
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        val deviceProfile = kokoroEngine.deviceProfileFor(this)
        when {
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
                level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
                level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> {
                if (isPaused) {
                    kokoroCache.clear()
                } else {
                    kokoroCache.trimTo(deviceProfile.prefetchCacheMaxBytes / 2)
                }
            }
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE -> {
                kokoroCache.trimTo(deviceProfile.prefetchCacheMaxBytes / 2)
            }
        }
        kokoroEngine.onTrimMemory(level, isPlaybackPaused = isPaused)
    }

    private fun isUsingKokoroNow(): Boolean {
        if (!OfflineModelRegistry.isEngineReady(this, currentPrefs.offlineNeuralEngine)) return false
        return currentPrefs.voiceMode == VoiceMode.LOCAL_NEURAL ||
            (currentPrefs.voiceMode == VoiceMode.HYBRID_AI && System.currentTimeMillis() < aiCooldownUntilMs)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        MediaButtonReceiver.handleIntent(mediaSession, intent)
        val action = intent?.action ?: return START_NOT_STICKY

        when (action) {
            NarrationController.ACTION_PLAY -> {
                val bookId = intent.getLongExtra(NarrationController.EXTRA_BOOK_ID, -1L)
                val chapterIdx = intent.getIntExtra(NarrationController.EXTRA_CHAPTER_INDEX, 0)
                val paraIdx = intent.getIntExtra(NarrationController.EXTRA_PARAGRAPH_INDEX, 0)
                if (bookId > 0L) {
                    startForegroundSafely(buildNotification(isPlayingNow = true))
                    serviceScope.launch {
                        startBookPlayback(bookId, chapterIdx, paraIdx)
                    }
                } else {
                    resumePlayback()
                }
            }
            NarrationController.ACTION_PAUSE -> pausePlayback()
            NarrationController.ACTION_TOGGLE -> if (isPaused) resumePlayback() else pausePlayback()
            NarrationController.ACTION_NEXT -> skipParagraph(delta = 1)
            NarrationController.ACTION_PREV -> skipParagraph(delta = -1)
            NarrationController.ACTION_NEXT_CHAPTER -> serviceScope.launch { skipSection(direction = 1) }
            NarrationController.ACTION_PREV_CHAPTER -> serviceScope.launch { skipSection(direction = -1) }
            NarrationController.ACTION_RETRY_AI -> {
                aiCooldownUntilMs = 0L
                consecutiveAiFailures = 0
                NarrationController.dismissFallbackNotice()
                if (!isPaused && activeBook != null) launchPlaybackLoop()
            }
            NarrationController.ACTION_SET_SLEEP_TIMER -> {
                val name = intent.getStringExtra(NarrationController.EXTRA_SLEEP_OPTION)
                val option = name?.let { runCatching { SleepTimerOption.valueOf(it) }.getOrNull() }
                    ?: SleepTimerOption.OFF
                configureSleepTimer(option)
            }
            NarrationController.ACTION_STOP -> stopNarrationAndSelf()
        }
        return START_NOT_STICKY
    }

    private suspend fun startBookPlayback(bookId: Long, chapterIdx: Int, paraIdx: Int) {
        currentPrefs = prefsRepo.preferences.first()
        val book = libraryRepo.getBook(bookId)
        val chapters = libraryRepo.getChapters(bookId)
        if (book == null || chapters.isEmpty()) {
            Log.e(TAG, "Book $bookId not found or has no chapters")
            stopNarrationAndSelf()
            return
        }

        activeBook = book
        activeChapters = chapters
        val requestedChapter = chapterIdx.coerceIn(0, chapters.lastIndex)

        // If starting right at the beginning of a skipped section (e.g. ToC/Cover), auto-advance to story
        val resolvedChapter = if (paraIdx == 0 && chapters[requestedChapter].isSkipped) {
            findNextPlayableChapter(requestedChapter, direction = 1, includeCurrent = false)
                ?: requestedChapter
        } else {
            requestedChapter
        }

        currentChapterIndex = resolvedChapter
        val paragraphs = chapters[currentChapterIndex].paragraphs()
        currentParagraphIndex = if (resolvedChapter != requestedChapter) {
            0
        } else {
            paraIdx.coerceIn(0, (paragraphs.size - 1).coerceAtLeast(0))
        }

        isPaused = false
        requestAudioFocus()
        acquireWakeLock()
        updateUiAndNotification()
        ensureKokoroRollingWindow(book.id, currentChapterIndex)
        launchPlaybackLoop()
    }

    private fun findNextPlayableChapter(
        fromIndex: Int,
        direction: Int,
        includeCurrent: Boolean
    ): Int? {
        if (activeChapters.isEmpty()) return null
        var idx = if (includeCurrent) fromIndex else fromIndex + direction
        while (idx in activeChapters.indices) {
            if (!activeChapters[idx].isSkipped && activeChapters[idx].paragraphs().isNotEmpty()) {
                return idx
            }
            idx += direction
        }
        return null
    }

    private suspend fun skipSection(direction: Int) {
        val book = activeBook ?: return
        activeChapters = libraryRepo.getChapters(book.id)
        if (activeChapters.isEmpty()) return

        val target = findNextPlayableChapter(currentChapterIndex, direction, includeCurrent = false)
            ?: (currentChapterIndex + direction).coerceIn(0, activeChapters.lastIndex)

        if (target == currentChapterIndex && direction < 0) {
            currentParagraphIndex = 0
        } else if (target == currentChapterIndex && direction > 0) {
            pausePlayback()
            return
        } else {
            currentChapterIndex = target
            currentParagraphIndex = 0
        }

        prefetchJob?.cancel()
        prefetchJob = null
        kokoroPrefetchJob?.cancel()
        kokoroPrefetchJob = null
        activeLiveKokoroChapter = -1
        stopActiveAudio()
        libraryRepo.updateProgress(book.id, currentChapterIndex, currentParagraphIndex)
        updateUiAndNotification()
        if (!isPaused) launchPlaybackLoop()
    }

    private fun resumePlayback() {
        val book = activeBook
        if (book == null || activeChapters.isEmpty()) {
            val snapshot = NarrationController.state.value
            if (snapshot.bookId != null) {
                startForegroundSafely(buildNotification(isPlayingNow = true))
                serviceScope.launch {
                    startBookPlayback(snapshot.bookId, snapshot.chapterIndex, snapshot.paragraphIndex)
                }
            }
            return
        }
        isPaused = false
        requestAudioFocus()
        acquireWakeLock()
        startForegroundSafely(buildNotification(isPlayingNow = true))
        launchPlaybackLoop()
    }

    private fun pausePlayback() {
        isPaused = true
        playbackJob?.cancel()
        playbackJob = null
        prefetchJob?.cancel()
        prefetchJob = null
        kokoroPrefetchJob?.cancel()
        kokoroPrefetchJob = null
        rollingRenderJob?.cancel()
        rollingRenderJob = null
        activeLiveKokoroChapter = -1
        stopActiveAudio()
        releaseWakeLock()
        abandonAudioFocus()

        NarrationController.updateState {
            it.copy(isPlaying = false, isBuffering = false)
        }
        updateMediaSessionState(isPlayingNow = false, isBuffering = false)
        notificationManager.notify(NOTIFICATION_ID, buildNotification(isPlayingNow = false))
    }

    private fun skipParagraph(delta: Int) {
        if (activeBook == null || activeChapters.isEmpty()) return
        val chapter = activeChapters.getOrNull(currentChapterIndex) ?: return
        val paragraphs = chapter.paragraphs()

        var nextChapter = currentChapterIndex
        var nextPara = currentParagraphIndex + delta

        if (nextPara < 0) {
            val prevChapter = findNextPlayableChapter(currentChapterIndex, direction = -1, includeCurrent = false)
            if (prevChapter != null) {
                nextChapter = prevChapter
                nextPara = (activeChapters[nextChapter].paragraphs().size - 1).coerceAtLeast(0)
            } else {
                nextPara = 0
            }
        } else if (nextPara >= paragraphs.size) {
            val followingChapter = findNextPlayableChapter(currentChapterIndex, direction = 1, includeCurrent = false)
            if (followingChapter != null) {
                nextChapter = followingChapter
                nextPara = 0
            } else {
                pausePlayback()
                return
            }
        }

        currentChapterIndex = nextChapter
        currentParagraphIndex = nextPara
        activeLiveKokoroChapter = -1
        stopActiveAudio()
        updateUiAndNotification()
        if (!isPaused) launchPlaybackLoop()
    }

    private fun launchPlaybackLoop() {
        playbackJob?.cancel()
        playbackJob = serviceScope.launch {
            while (isActive && !isPaused) {
                val book = activeBook ?: break
                if (activeChapters.isEmpty()) {
                    activeChapters = libraryRepo.getChapters(book.id)
                }
                val chapter = activeChapters.getOrNull(currentChapterIndex) ?: break
                val paragraphs = chapter.paragraphs()
                if (paragraphs.isEmpty()) {
                    if (!advanceToNextChapter()) break
                    continue
                }

                // 1. Play stored stitched M4A/WAV track unless already streaming this chapter gaplessly via AudioTrack.
                if (activeLiveKokoroChapter != currentChapterIndex) {
                    val storedTrack = libraryRepo.getChapterTrack(book.id, currentChapterIndex)
                    if (storedTrack != null && File(storedTrack.audioFilePath).let { it.exists() && it.length() > 100L }) {
                        val completed = playStoredChapterTrack(book, chapter, paragraphs, storedTrack)
                        if (isPaused || !isActive) break
                        if (completed) {
                            if (!advanceToNextChapter()) break
                            continue
                        }
                    }
                }

                // 2. Otherwise play paragraph-by-paragraph (using cached chunks -> live AI -> offline TTS)
                val text = paragraphs.getOrNull(currentParagraphIndex)
                if (text == null) {
                    if (!advanceToNextChapter()) break
                    continue
                }

                libraryRepo.updateProgress(book.id, currentChapterIndex, currentParagraphIndex)
                NarrationController.updateState {
                    it.copy(
                        bookId = book.id,
                        bookTitle = book.title,
                        chapterIndex = currentChapterIndex,
                        chapterTitle = chapter.title,
                        paragraphIndex = currentParagraphIndex,
                        totalParagraphsInChapter = paragraphs.size,
                        totalChapters = activeChapters.size,
                        isPlaying = true,
                        isBuffering = true,
                        isVisible = true,
                        isCurrentChapterStored = false
                    )
                }
                updateMediaSessionState(isPlayingNow = true, isBuffering = true)
                notificationManager.notify(NOTIFICATION_ID, buildNotification(isPlayingNow = true))

                val nowMs = System.currentTimeMillis()
                val existingProsody = libraryRepo.getProsodySegment(book.id, currentChapterIndex, currentParagraphIndex)
                val cachedToneStillAllowed = existingProsody == null ||
                    TonePolicy.isToneEnabled(existingProsody.emotion, currentPrefs.enabledTones)
                val cachedAudioFile = if (cachedToneStillAllowed) {
                    libraryRepo.cacheFileFor(
                        book.id,
                        currentChapterIndex,
                        currentParagraphIndex,
                        currentPrefs.geminiVoice.voiceId
                    ).takeIf { it.exists() && it.length() > 100L }
                } else {
                    null
                }

                val aiAllowedByMode = currentPrefs.voiceMode == VoiceMode.HYBRID_AI
                val canCallAiNow = aiAllowedByMode && nowMs >= aiCooldownUntilMs

                val allowAiProsodyCall = canCallAiNow &&
                    cachedAudioFile == null &&
                    !currentPrefs.singlePassLiveProsody

                val (prosody, prosodyFailure) = resolveProsody(
                    bookId = book.id,
                    chapterIndex = currentChapterIndex,
                    paragraphIndex = currentParagraphIndex,
                    text = text,
                    previousEmotion = NarrationController.state.value.activeEmotion,
                    allowAi = allowAiProsodyCall,
                    enabledTones = currentPrefs.enabledTones
                )

                NarrationController.updateState {
                    it.copy(
                        activeEmotion = prosody.emotion,
                        activeDeliveryNote = prosody.deliveryNote,
                        activeProsody = prosody
                    )
                }

                var playedSuccessfully = false
                if (cachedAudioFile != null && !isPaused) {
                    // Always play already-cached AI audio even during an API failure cooldown.
                    NarrationController.updateState {
                        it.copy(
                            isBuffering = false,
                            voiceSource = VoiceSource.AI_EXPRESSIVE,
                            fallbackMessage = null
                        )
                    }
                    updateMediaSessionState(isPlayingNow = true, isBuffering = false)
                    notificationManager.notify(NOTIFICATION_ID, buildNotification(isPlayingNow = true))
                    if (canCallAiNow && consecutiveAiFailures == 0) {
                        ensurePrefetchQueue(book.id, currentChapterIndex, currentParagraphIndex + 1, forceRestart = false)
                    }
                    playedSuccessfully = playWavFile(cachedAudioFile, currentPrefs.speedMultiplier)
                } else if (canCallAiNow) {
                    // Short-circuit TTS if prosody already hit a non-transient auth/App Check rejection (401/403).
                    val authRejected = prosodyFailure?.kind == AiFailureKind.APP_CHECK_OR_AUTH
                    val audioResult = if (authRejected) {
                        null to prosodyFailure
                    } else {
                        resolveAiAudioFile(
                            bookId = book.id,
                            chapterIndex = currentChapterIndex,
                            paragraphIndex = currentParagraphIndex,
                            text = text,
                            prosody = prosody,
                            forceRegenerate = !cachedToneStillAllowed
                        )
                    }
                    val (audioFile, audioFailure) = audioResult
                    if (audioFile != null && !isPaused) {
                        consecutiveAiFailures = 0
                        aiCooldownUntilMs = 0L
                        NarrationController.updateState {
                            it.copy(
                                isBuffering = false,
                                voiceSource = VoiceSource.AI_EXPRESSIVE,
                                fallbackMessage = null
                            )
                        }
                        updateMediaSessionState(isPlayingNow = true, isBuffering = false)
                        notificationManager.notify(NOTIFICATION_ID, buildNotification(isPlayingNow = true))
                        // Start/keep the continuous rolling look-ahead buffer running while this passage plays.
                        ensurePrefetchQueue(book.id, currentChapterIndex, currentParagraphIndex + 1, forceRestart = false)
                        playedSuccessfully = playWavFile(audioFile, currentPrefs.speedMultiplier)
                    } else if (!isPaused) {
                        val failure = audioFailure ?: prosodyFailure ?: GeminiAiSupport.classifyFailure(null)
                        consecutiveAiFailures++
                        val cooldownMs = GeminiAiSupport.computeCooldownMs(
                            baseCooldownMs = failure.suggestedCooldownMs,
                            consecutiveFailures = consecutiveAiFailures
                        )
                        aiCooldownUntilMs = System.currentTimeMillis() + cooldownMs
                        NarrationController.updateState {
                            it.copy(
                                isBuffering = false,
                                voiceSource = VoiceSource.OFFLINE_FALLBACK,
                                fallbackMessage = failure.userMessage
                            )
                        }
                    }
                } else {
                    NarrationController.updateState {
                        it.copy(
                            isBuffering = false,
                            voiceSource = when (currentPrefs.voiceMode) {
                                VoiceMode.OFFLINE_TTS -> VoiceSource.OFFLINE_DEVICE
                                VoiceMode.LOCAL_NEURAL -> VoiceSource.KOKORO_NEURAL
                                VoiceMode.HYBRID_AI -> VoiceSource.OFFLINE_FALLBACK
                            }
                        )
                    }
                }

                if (!playedSuccessfully && !isPaused) {
                    val activeEngine = currentPrefs.offlineNeuralEngine
                    val kokoroReady = OfflineModelRegistry.isEngineReady(this@NarrationService, activeEngine) ||
                        (activeEngine == OfflineNeuralEngine.KITTEN && KittenModelManager.hasBaseFilesReady(this@NarrationService))
                    val shouldPauseInsteadOfAndroid: Boolean
                    val pauseReason: String?

                    when (currentPrefs.voiceMode) {
                        VoiceMode.OFFLINE_TTS -> {
                            shouldPauseInsteadOfAndroid = false
                            pauseReason = null
                        }
                        VoiceMode.LOCAL_NEURAL -> {
                            when (FallbackPolicy.chooseForOfflineMode(kokoroReady, currentPrefs.allowAndroidTtsFallback)) {
                                OfflineFallbackChoice.KOKORO_NEURAL -> {
                                    playedSuccessfully = playWithKokoro(
                                        bookId = book.id,
                                        chapterIndex = currentChapterIndex,
                                        paragraphIndex = currentParagraphIndex,
                                        text = text,
                                        prosody = prosody
                                    )
                                    shouldPauseInsteadOfAndroid = !playedSuccessfully
                                    val detail = kokoroEngine.lastErrorMessage?.takeIf { it.isNotBlank() }
                                    pauseReason = if (detail != null) {
                                        "${activeEngine.displayName}: $detail"
                                    } else {
                                        "${activeEngine.displayName} offline synthesis failed for this passage."
                                    }
                                }
                                OfflineFallbackChoice.ANDROID_TTS -> {
                                    shouldPauseInsteadOfAndroid = false
                                    pauseReason = null
                                }
                                OfflineFallbackChoice.PAUSE_NO_FALLBACK -> {
                                    shouldPauseInsteadOfAndroid = true
                                    pauseReason = "${activeEngine.displayName} voice pack not downloaded — open Settings to download (${activeEngine.sizeLabel})."
                                }
                            }
                        }
                        VoiceMode.HYBRID_AI -> {
                            when (FallbackPolicy.chooseWhenAiUnavailable(kokoroReady, currentPrefs.allowAndroidTtsFallback)) {
                                OfflineFallbackChoice.KOKORO_NEURAL -> {
                                    playedSuccessfully = playWithKokoro(
                                        bookId = book.id,
                                        chapterIndex = currentChapterIndex,
                                        paragraphIndex = currentParagraphIndex,
                                        text = text,
                                        prosody = prosody
                                    )
                                    shouldPauseInsteadOfAndroid = !playedSuccessfully
                                    pauseReason = NarrationController.state.value.fallbackMessage
                                        ?: "AI narration unavailable and ${activeEngine.displayName} failed to play."
                                }
                                OfflineFallbackChoice.ANDROID_TTS -> {
                                    shouldPauseInsteadOfAndroid = false
                                    pauseReason = null
                                }
                                OfflineFallbackChoice.PAUSE_NO_FALLBACK -> {
                                    shouldPauseInsteadOfAndroid = true
                                    pauseReason = NarrationController.state.value.fallbackMessage
                                        ?: "AI narration unavailable — Android TTS fallback is turned off."
                                }
                            }
                        }
                    }

                    if (!playedSuccessfully && !isPaused) {
                        if (shouldPauseInsteadOfAndroid) {
                            NarrationController.updateState {
                                it.copy(
                                    isBuffering = false,
                                    voiceSource = if (currentPrefs.voiceMode == VoiceMode.LOCAL_NEURAL) {
                                        VoiceSource.KOKORO_NEURAL
                                    } else {
                                        VoiceSource.OFFLINE_FALLBACK
                                    },
                                    fallbackMessage = pauseReason
                                )
                            }
                            pausePlayback()
                            break
                        } else {
                            NarrationController.updateState {
                                it.copy(
                                    isBuffering = false,
                                    voiceSource = if (currentPrefs.voiceMode == VoiceMode.OFFLINE_TTS) {
                                        VoiceSource.OFFLINE_DEVICE
                                    } else {
                                        VoiceSource.OFFLINE_FALLBACK
                                    }
                                )
                            }
                            updateMediaSessionState(isPlayingNow = true, isBuffering = false)
                            notificationManager.notify(NOTIFICATION_ID, buildNotification(isPlayingNow = true))
                            val ttsOk = offlineTts.speakWithProsody(
                                text = text,
                                prosody = prosody,
                                baseSpeed = currentPrefs.speedMultiplier,
                                expressiveness = currentPrefs.expressiveness
                            )
                            if (!ttsOk && !isPaused) {
                                delay(600L)
                                pausePlayback()
                                break
                            }
                        }
                    }
                }

                if (isPaused) break

                if (currentParagraphIndex < paragraphs.lastIndex) {
                    currentParagraphIndex++
                } else {
                    if (!advanceToNextChapter()) break
                }
            }
        }
    }

    private suspend fun playStoredChapterTrack(
        book: BookEntity,
        chapter: ChapterEntity,
        paragraphs: List<String>,
        track: ChapterAudioTrackEntity
    ): Boolean {
        val timings = StitchedChapterTrack.parseTimings(track.paragraphTimingsJson)
        val startOffsetMs = timings.firstOrNull { it.paragraphIndex >= currentParagraphIndex }?.startMs ?: 0L
        val trackFile = File(track.audioFilePath)

        NarrationController.updateState {
            it.copy(
                bookId = book.id,
                bookTitle = book.title,
                chapterIndex = currentChapterIndex,
                chapterTitle = chapter.title,
                paragraphIndex = currentParagraphIndex,
                totalParagraphsInChapter = paragraphs.size,
                totalChapters = activeChapters.size,
                isPlaying = true,
                isBuffering = false,
                isVisible = true,
                voiceSource = VoiceSource.STORED_TRACK,
                isCurrentChapterStored = true,
                fallbackMessage = null
            )
        }
        updateMediaSessionState(isPlayingNow = true, isBuffering = false)
        notificationManager.notify(NOTIFICATION_ID, buildNotification(isPlayingNow = true))

        // Sync active paragraph & prosody highlight continuously while playing the single stored track
        val trackerJob = serviceScope.launch {
            var lastTrackedPara = -1
            while (isActive && !isPaused) {
                val posMs = runCatching { mediaPlayer?.currentPosition?.toLong() }.getOrNull() ?: -1L
                if (posMs >= 0L && timings.isNotEmpty()) {
                    val activeTiming = timings.lastOrNull { posMs >= it.startMs } ?: timings.first()
                    if (activeTiming.paragraphIndex != lastTrackedPara) {
                        lastTrackedPara = activeTiming.paragraphIndex
                        currentParagraphIndex = activeTiming.paragraphIndex.coerceIn(0, (paragraphs.size - 1).coerceAtLeast(0))
                        libraryRepo.updateProgress(book.id, currentChapterIndex, currentParagraphIndex)
                        val prosody = libraryRepo.getProsodySegment(book.id, currentChapterIndex, currentParagraphIndex)
                        NarrationController.updateState {
                            it.copy(
                                paragraphIndex = currentParagraphIndex,
                                activeEmotion = prosody?.emotion ?: it.activeEmotion,
                                activeDeliveryNote = prosody?.deliveryNote ?: "",
                                activeProsody = prosody
                            )
                        }
                        updateMediaSessionState(isPlayingNow = true, isBuffering = false)
                        notificationManager.notify(NOTIFICATION_ID, buildNotification(isPlayingNow = true))
                    }
                }
                delay(250L)
            }
        }

        // Keep the rolling 3-chapters-ahead offline build running inside this foreground media service
        // (avoids WorkManager background throttling AND eliminates RAM-only duplicate synthesis).
        val nextChapterIdx = findNextPlayableChapter(currentChapterIndex, direction = 1, includeCurrent = false)
        if (nextChapterIdx != null) {
            if (currentPrefs.voiceMode == VoiceMode.HYBRID_AI && System.currentTimeMillis() >= aiCooldownUntilMs) {
                ensurePrefetchQueue(book.id, nextChapterIdx, 0, forceRestart = false)
            } else if (isUsingKokoroNow()) {
                ensureKokoroRollingWindow(book.id, nextChapterIdx, isPlayingStoredTrack = true)
            }
        }

        return try {
            playWavFile(trackFile, currentPrefs.speedMultiplier, seekToMs = startOffsetMs.toInt())
        } finally {
            trackerJob.cancel()
        }
    }

    private fun buildKokoroCacheKey(
        bookId: Long,
        chapterIndex: Int,
        paragraphIndex: Int,
        text: String,
        prosody: ProsodySegmentEntity?
    ): KokoroCacheKey = KokoroCacheKey.of(
        bookId = bookId,
        chapterIndex = chapterIndex,
        paragraphIndex = paragraphIndex,
        voiceId = currentPrefs.activeOfflineVoiceId(),
        baseSpeed = currentPrefs.speedMultiplier,
        prosodyRate = prosody?.rateMultiplier ?: 1.0f,
        expressivenessName = currentPrefs.expressiveness.name,
        text = text
    )

    private suspend fun playWithKokoro(
        bookId: Long,
        chapterIndex: Int,
        paragraphIndex: Int,
        text: String,
        prosody: ProsodySegmentEntity
    ): Boolean {
        // Keep the AudioTrack open between consecutive offline neural paragraphs for zero-gap transitions.
        activeLiveKokoroChapter = chapterIndex
        stopNonKokoroAudio()

        val engineSnapshot = currentPrefs.offlineNeuralEngine
        val kokoroVoiceSnapshot = currentPrefs.kokoroVoice
        val pocketVoiceSnapshot = currentPrefs.pocketVoice
        val kittenVoiceSnapshot = currentPrefs.kittenVoice
        val voiceIdSnapshot = currentPrefs.activeOfflineVoiceId()

        val cacheKey = buildKokoroCacheKey(bookId, chapterIndex, paragraphIndex, text, prosody)
        val cachedChunk = kokoroCache.get(cacheKey)
            ?: withContext(Dispatchers.IO) {
                KokoroBookProcessor.loadCachedParagraphChunkForVoiceId(
                    context = this@NarrationService,
                    bookId = bookId,
                    voiceId = voiceIdSnapshot,
                    chapterIndex = chapterIndex,
                    paragraphIndex = paragraphIndex
                )
            }?.also { kokoroCache.put(cacheKey, it) }

        if (cachedChunk != null) {
            NarrationController.updateState {
                it.copy(
                    isBuffering = false,
                    voiceSource = VoiceSource.KOKORO_NEURAL
                )
            }
            updateMediaSessionState(isPlayingNow = true, isBuffering = false)
            notificationManager.notify(NOTIFICATION_ID, buildNotification(isPlayingNow = true))
            ensureKokoroPrefetchQueue(bookId, chapterIndex, paragraphIndex + 1, forceRestart = false)
            return pcmPlayer.playChunk(cachedChunk)
        }

        // Cold paragraph: hold live-paragraph priority across the entire multi-sentence passage
        // so background chapter rendering never steals the inference mutex mid-section.
        NarrationController.updateState {
            it.copy(
                isBuffering = true,
                voiceSource = VoiceSource.KOKORO_NEURAL
            )
        }
        updateMediaSessionState(isPlayingNow = true, isBuffering = true)

        val deviceProfile = kokoroEngine.deviceProfileFor(this@NarrationService)
        val sentences = KokoroSentenceSplitter.splitForFastStart(
            text = text,
            maxChunkChars = if (engineSnapshot == OfflineNeuralEngine.POCKET) deviceProfile.sentenceMaxChunkChars else 180
        )
        if (sentences.isEmpty()) return false

        val liveGuard = java.util.concurrent.atomic.AtomicBoolean(true)
        kokoroEngine.markLiveParagraphActive(true)
        fun releaseLiveGuardOnce() {
            if (liveGuard.compareAndSet(true, false)) {
                kokoroEngine.markLiveParagraphActive(false)
            }
        }
        try {
            // Kyutai Pocket TTS supports low-latency frame-by-frame streaming via
            // generateWithConfigAndCallback, so play audio as soon as the first frame arrives.
            if (engineSnapshot == OfflineNeuralEngine.POCKET) {
                return playColdPocketParagraphStreaming(
                    bookId = bookId,
                    chapterIndex = chapterIndex,
                    paragraphIndex = paragraphIndex,
                    sentences = sentences,
                    prosody = prosody,
                    cacheKey = cacheKey,
                    voiceIdSnapshot = voiceIdSnapshot,
                    kokoroVoiceSnapshot = kokoroVoiceSnapshot,
                    pocketVoiceSnapshot = pocketVoiceSnapshot,
                    kittenVoiceSnapshot = kittenVoiceSnapshot,
                    onSynthesisFinished = ::releaseLiveGuardOnce
                )
            }

            if (sentences.size == 1) {
                val result = kokoroEngine.synthesizeToPcmChunk(
                    context = this@NarrationService,
                    text = sentences[0],
                    engine = engineSnapshot,
                    kokoroVoice = kokoroVoiceSnapshot,
                    pocketVoice = pocketVoiceSnapshot,
                    kittenVoice = kittenVoiceSnapshot,
                    prosody = prosody,
                    baseSpeed = currentPrefs.speedMultiplier,
                    expressiveness = currentPrefs.expressiveness,
                    isForeground = true,
                    pocketSpeedProfile = currentPrefs.pocketSpeedProfile
                )
                releaseLiveGuardOnce()
                if (result.isFailure || isPaused) return false
                val chunk = result.getOrThrow()
                kokoroCache.put(cacheKey, chunk)
                serviceScope.launch(Dispatchers.IO) {
                    KokoroBookProcessor.saveParagraphChunkForVoiceId(
                        context = this@NarrationService,
                        bookId = bookId,
                        voiceId = voiceIdSnapshot,
                        chapterIndex = chapterIndex,
                        paragraphIndex = paragraphIndex,
                        chunk = chunk
                    )
                }

                NarrationController.updateState {
                    it.copy(
                        isBuffering = false,
                        voiceSource = VoiceSource.KOKORO_NEURAL
                    )
                }
                updateMediaSessionState(isPlayingNow = true, isBuffering = false)
                notificationManager.notify(NOTIFICATION_ID, buildNotification(isPlayingNow = true))
                ensureKokoroPrefetchQueue(bookId, chapterIndex, paragraphIndex + 1, forceRestart = false)
                return pcmPlayer.playChunk(chunk)
            }

            return coroutineScope {
                val firstResult = kokoroEngine.synthesizeToPcmChunk(
                    context = this@NarrationService,
                    text = sentences[0],
                    engine = engineSnapshot,
                    kokoroVoice = kokoroVoiceSnapshot,
                    pocketVoice = pocketVoiceSnapshot,
                    kittenVoice = kittenVoiceSnapshot,
                    prosody = prosody,
                    baseSpeed = currentPrefs.speedMultiplier,
                    expressiveness = currentPrefs.expressiveness,
                    isForeground = true,
                    leadPadMs = 35,
                    tailPadMs = 55,
                    pocketSpeedProfile = currentPrefs.pocketSpeedProfile
                )
                if (firstResult.isFailure || isPaused) return@coroutineScope false
                val firstChunk = firstResult.getOrThrow()

                val stitchedPcm = ByteArrayOutputStream()
                stitchedPcm.write(firstChunk.pcm16)
                var sampleRate = firstChunk.sampleRate

                val upcomingChannel = Channel<Result<KokoroPcmChunk>>(capacity = 3)
                val producerJob = launch(Dispatchers.Default) {
                    try {
                        for (idx in 1 until sentences.size) {
                            if (!isActive || isPaused) break
                            val isLast = idx == sentences.lastIndex
                            val nextRes = kokoroEngine.synthesizeToPcmChunk(
                                context = this@NarrationService,
                                text = sentences[idx],
                                engine = engineSnapshot,
                                kokoroVoice = kokoroVoiceSnapshot,
                                pocketVoice = pocketVoiceSnapshot,
                                kittenVoice = kittenVoiceSnapshot,
                                prosody = prosody,
                                baseSpeed = currentPrefs.speedMultiplier,
                                expressiveness = currentPrefs.expressiveness,
                                isForeground = true,
                                leadPadMs = 20,
                                tailPadMs = if (isLast) 90 else 55,
                                pocketSpeedProfile = currentPrefs.pocketSpeedProfile
                            )
                            upcomingChannel.send(nextRes)
                        }
                    } finally {
                        upcomingChannel.close()
                        releaseLiveGuardOnce()
                    }
                    if (isActive && !isPaused) {
                        ensureKokoroPrefetchQueue(bookId, chapterIndex, paragraphIndex + 1, forceRestart = false)
                    }
                }

                NarrationController.updateState {
                    it.copy(
                        isBuffering = false,
                        voiceSource = VoiceSource.KOKORO_NEURAL
                    )
                }
                updateMediaSessionState(isPlayingNow = true, isBuffering = false)
                notificationManager.notify(NOTIFICATION_ID, buildNotification(isPlayingNow = true))

                var allPlayed = pcmPlayer.playChunk(firstChunk)
                if (allPlayed && !isPaused) {
                    for (res in upcomingChannel) {
                        if (isPaused || !isActive) {
                            allPlayed = false
                            break
                        }
                        if (res.isFailure) {
                            allPlayed = false
                            break
                        }
                        val nextChunk = res.getOrThrow()
                        sampleRate = nextChunk.sampleRate
                        stitchedPcm.write(nextChunk.pcm16)
                        if (!pcmPlayer.playChunk(nextChunk)) {
                            allPlayed = false
                            break
                        }
                    }
                }
                producerJob.cancel()

                if (allPlayed && !isPaused) {
                    val fullChunk = KokoroPcmChunk(stitchedPcm.toByteArray(), sampleRate)
                    kokoroCache.put(cacheKey, fullChunk)
                    serviceScope.launch(Dispatchers.IO) {
                        KokoroBookProcessor.saveParagraphChunkForVoiceId(
                            context = this@NarrationService,
                            bookId = bookId,
                            voiceId = voiceIdSnapshot,
                            chapterIndex = chapterIndex,
                            paragraphIndex = paragraphIndex,
                            chunk = fullChunk
                        )
                    }
                    ensureKokoroPrefetchQueue(bookId, chapterIndex, paragraphIndex + 1, forceRestart = false)
                }
                allPlayed
            }
        } finally {
            releaseLiveGuardOnce()
        }
    }

    private suspend fun playColdPocketParagraphStreaming(
        bookId: Long,
        chapterIndex: Int,
        paragraphIndex: Int,
        sentences: List<String>,
        prosody: ProsodySegmentEntity,
        cacheKey: KokoroCacheKey,
        voiceIdSnapshot: String,
        kokoroVoiceSnapshot: com.example.data.KokoroVoicePersona,
        pocketVoiceSnapshot: com.example.data.PocketVoicePersona,
        kittenVoiceSnapshot: com.example.data.KittenVoicePersona,
        onSynthesisFinished: () -> Unit
    ): Boolean = coroutineScope {
        val streamChannel = Channel<KokoroPcmChunk>(capacity = Channel.UNLIMITED)
        val stitchedPcm = ByteArrayOutputStream(64 * 1024)
        var cachedSampleRate = 24000
        var synthSucceeded = true

        val deviceProfile = kokoroEngine.deviceProfileFor(this@NarrationService)
        val speedSnapshot = currentPrefs.speedMultiplier
        val exprSnapshot = currentPrefs.expressiveness
        val speedProfileSnapshot = currentPrefs.pocketSpeedProfile

        val synthJob = launch(Dispatchers.Default) {
            var jitterBuffer: StreamingPcmJitterBuffer? = null
            try {
                for (sentence in sentences) {
                    if (!isActive || isPaused) {
                        synthSucceeded = false
                        break
                    }
                    val res = kokoroEngine.synthesizeStreamingToPcmChunk(
                        context = this@NarrationService,
                        text = sentence,
                        engine = OfflineNeuralEngine.POCKET,
                        kokoroVoice = kokoroVoiceSnapshot,
                        pocketVoice = pocketVoiceSnapshot,
                        kittenVoice = kittenVoiceSnapshot,
                        prosody = prosody,
                        baseSpeed = speedSnapshot,
                        expressiveness = exprSnapshot,
                        pocketSpeedProfile = speedProfileSnapshot,
                        shouldContinue = { isActive && !isPaused },
                        onPcm16Chunk = { pcmBytes, sr ->
                            if (pcmBytes.isNotEmpty() && isActive && !isPaused) {
                                cachedSampleRate = sr
                                val jb = jitterBuffer ?: StreamingPcmJitterBuffer(
                                    sampleRate = sr,
                                    prebufferMs = deviceProfile.jitterPrebufferMs
                                ).also { jitterBuffer = it }
                                for (readyBytes in jb.offer(pcmBytes)) {
                                    if (readyBytes.isNotEmpty()) {
                                        streamChannel.trySend(KokoroPcmChunk(readyBytes, sr))
                                    }
                                }
                            }
                        }
                    )
                    if (res.isFailure) {
                        synthSucceeded = false
                        break
                    }
                    val chunk = res.getOrThrow()
                    cachedSampleRate = chunk.sampleRate
                    stitchedPcm.write(chunk.pcm16)
                }
            } finally {
                if (synthSucceeded && isActive && !isPaused) {
                    val flushed = jitterBuffer?.drainFinal().orEmpty()
                    for (readyBytes in flushed) {
                        if (readyBytes.isNotEmpty()) {
                            streamChannel.trySend(KokoroPcmChunk(readyBytes, cachedSampleRate))
                        }
                    }
                }
                streamChannel.close()
                onSynthesisFinished()
            }
            // Start warming paragraph N+1 while the tail of paragraph N is still draining in AudioTrack.
            if (synthSucceeded && isActive && !isPaused && stitchedPcm.size() > 0) {
                val fullChunk = KokoroPcmChunk(stitchedPcm.toByteArray(), cachedSampleRate)
                kokoroCache.put(cacheKey, fullChunk)
                serviceScope.launch(Dispatchers.IO) {
                    KokoroBookProcessor.saveParagraphChunkForVoiceId(
                        context = this@NarrationService,
                        bookId = bookId,
                        voiceId = voiceIdSnapshot,
                        chapterIndex = chapterIndex,
                        paragraphIndex = paragraphIndex,
                        chunk = fullChunk
                    )
                }
                ensureKokoroPrefetchQueue(bookId, chapterIndex, paragraphIndex + 1, forceRestart = false)
            }
        }

        var startedPlaying = false
        var playedOk = true
        try {
            for (frame in streamChannel) {
                if (isPaused || !isActive) {
                    playedOk = false
                    break
                }
                if (!startedPlaying) {
                    startedPlaying = true
                    NarrationController.updateState {
                        it.copy(
                            isBuffering = false,
                            voiceSource = VoiceSource.KOKORO_NEURAL
                        )
                    }
                    updateMediaSessionState(isPlayingNow = true, isBuffering = false)
                    notificationManager.notify(NOTIFICATION_ID, buildNotification(isPlayingNow = true))
                }
                if (!pcmPlayer.playChunk(frame)) {
                    playedOk = false
                    break
                }
            }
        } finally {
            if (!playedOk || isPaused) {
                synthJob.cancel()
            }
            if (isActive) {
                synthJob.join()
            }
        }

        startedPlaying && playedOk && synthSucceeded && !isPaused
    }

    /**
     * Continuously pre-synthesizes upcoming Kokoro paragraphs into memory across chapter
     * boundaries while the active passage plays, eliminating pauses between sections.
     */
    private fun ensureKokoroPrefetchQueue(
        bookId: Long,
        startChapterIndex: Int,
        startParagraphIndex: Int,
        forceRestart: Boolean
    ) {
        if (!forceRestart && kokoroPrefetchJob?.isActive == true) return
        kokoroPrefetchJob?.cancel()
        kokoroPrefetchJob = serviceScope.launch(Dispatchers.IO) {
            kokoroEngine.markLivePrefetchActive(true)
            try {
                while (isActive && !isPaused &&
                    activeBook?.id == bookId &&
                    isUsingKokoroNow()
                ) {
                    val deviceProfile = kokoroEngine.deviceProfileFor(this@NarrationService)
                    val snapshotChapters = activeChapters
                    val planChapter = if (startChapterIndex > currentChapterIndex) startChapterIndex else currentChapterIndex
                    val planParagraph = if (startChapterIndex > currentChapterIndex) startParagraphIndex else currentParagraphIndex + 1
                    val targets = UpcomingParagraphPlanner.collectTargets(
                        chapters = snapshotChapters,
                        startChapterIndex = planChapter,
                        startParagraphIndex = planParagraph,
                        minParagraphs = deviceProfile.prefetchMinParagraphs,
                        maxParagraphs = deviceProfile.prefetchMaxParagraphs,
                        minChars = deviceProfile.prefetchMinChars
                    )
                    if (targets.isEmpty()) break

                    var synthesizedAny = false
                    for (target in targets) {
                        if (!isActive || isPaused || activeBook?.id != bookId || !isUsingKokoroNow()) {
                            return@launch
                        }
                        // Yield immediately whenever foreground playback needs the CPU.
                        while (kokoroEngine.hasForegroundWaiter && isActive && !isPaused) {
                            delay(100L)
                        }
                        if (!isActive || isPaused) return@launch

                        // Skip already-stored stitched chapters when crossing boundaries.
                        if (target.chapterIndex != currentChapterIndex) {
                            val storedTrack = libraryRepo.getChapterTrack(bookId, target.chapterIndex)
                            if (storedTrack != null && File(storedTrack.audioFilePath).let { it.exists() && it.length() > 100L }) {
                                continue
                            }
                        }

                        val (prosody, _) = resolveProsody(
                            bookId = bookId,
                            chapterIndex = target.chapterIndex,
                            paragraphIndex = target.paragraphIndex,
                            text = target.text,
                            previousEmotion = NarrationController.state.value.activeEmotion,
                            allowAi = false,
                            enabledTones = currentPrefs.enabledTones
                        )
                        val key = buildKokoroCacheKey(
                            bookId = bookId,
                            chapterIndex = target.chapterIndex,
                            paragraphIndex = target.paragraphIndex,
                            text = target.text,
                            prosody = prosody
                        )
                        if (kokoroCache.contains(key)) continue

                        val voiceIdNow = currentPrefs.activeOfflineVoiceId()
                        val diskChunk = KokoroBookProcessor.loadCachedParagraphChunkForVoiceId(
                            context = this@NarrationService,
                            bookId = bookId,
                            voiceId = voiceIdNow,
                            chapterIndex = target.chapterIndex,
                            paragraphIndex = target.paragraphIndex
                        )
                        if (diskChunk != null) {
                            kokoroCache.put(key, diskChunk)
                            synthesizedAny = true
                            continue
                        }

                        val res = kokoroEngine.synthesizeToPcmChunk(
                            context = this@NarrationService,
                            text = target.text,
                            engine = currentPrefs.offlineNeuralEngine,
                            kokoroVoice = currentPrefs.kokoroVoice,
                            pocketVoice = currentPrefs.pocketVoice,
                            kittenVoice = currentPrefs.kittenVoice,
                            prosody = prosody,
                            baseSpeed = currentPrefs.speedMultiplier,
                            expressiveness = currentPrefs.expressiveness,
                            isForeground = false,
                            pocketSpeedProfile = currentPrefs.pocketSpeedProfile
                        )
                        if (res.isSuccess) {
                            val chunk = res.getOrThrow()
                            kokoroCache.put(key, chunk)
                            KokoroBookProcessor.saveParagraphChunkForVoiceId(
                                context = this@NarrationService,
                                bookId = bookId,
                                voiceId = voiceIdNow,
                                chapterIndex = target.chapterIndex,
                                paragraphIndex = target.paragraphIndex,
                                chunk = chunk
                            )
                            synthesizedAny = true
                            if (deviceProfile.backgroundParagraphCooldownMs > 0L) {
                                delay(deviceProfile.backgroundParagraphCooldownMs)
                            }
                        }
                    }

                    if (!synthesizedAny) break
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.d(TAG, "Kokoro prefetch stopped: ${e.message}")
            } finally {
                kokoroEngine.markLivePrefetchActive(false)
            }
        }
    }

    private fun advanceToNextChapter(): Boolean {
        if (NarrationController.state.value.sleepTimerOption == SleepTimerOption.END_OF_CHAPTER) {
            configureSleepTimer(SleepTimerOption.OFF)
            pausePlayback()
            return false
        }
        val nextPlayable = findNextPlayableChapter(currentChapterIndex, direction = 1, includeCurrent = false)
        return if (nextPlayable != null) {
            currentChapterIndex = nextPlayable
            currentParagraphIndex = 0
            activeLiveKokoroChapter = -1
            activeBook?.id?.let { ensureKokoroRollingWindow(it, nextPlayable) }
            true
        } else {
            pausePlayback()
            false
        }
    }

    private fun ensureKokoroRollingWindow(
        bookId: Long,
        anchorChapterIndex: Int,
        isPlayingStoredTrack: Boolean = false
    ) {
        if (!currentPrefs.autoProcessWithKokoroOnImport) return
        val engineSnapshot = currentPrefs.offlineNeuralEngine
        if (!OfflineModelRegistry.isEngineReady(this, engineSnapshot)) return
        if (rollingRenderJob?.isActive == true || KokoroBookProcessor.isBookActivelyRendering(bookId)) return

        val deviceProfile = kokoroEngine.deviceProfileFor(this)
        // On <=4 GB / budget CPUs, avoid running the 3-chapter background M4A build concurrently
        // while streaming a cold paragraph so live Pocket TTS gets full CPU & RAM headroom.
        if (!isPaused && !isPlayingStoredTrack && !deviceProfile.allowLiveRollingChapterRender) {
            return
        }

        // While actively playing inside this foreground mediaPlayback service + wake lock, run the
        // rolling 3-chapters-ahead build directly here to escape Android background WorkManager throttling.
        if (!isPaused) {
            BookAudioProcessor.cancelWorkQuietly(this, bookId)
            val voiceSnapshot = currentPrefs.kokoroVoice
            val pocketSnapshot = currentPrefs.pocketVoice
            val kittenSnapshot = currentPrefs.kittenVoice
            val speedProfileSnapshot = currentPrefs.pocketSpeedProfile
            val exprSnapshot = currentPrefs.expressiveness
            val speedSnapshot = currentPrefs.speedMultiplier
            val tonesSnapshot = currentPrefs.enabledTones
            rollingRenderJob = serviceScope.launch(Dispatchers.Default) {
                val prevPriority = runCatching { Process.getThreadPriority(Process.myTid()) }.getOrNull()
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
                try {
                    BookAudioProcessor.processBookWithKokoroSuspending(
                        context = this@NarrationService,
                        libraryRepo = libraryRepo,
                        bookId = bookId,
                        kokoroVoice = voiceSnapshot,
                        expressiveness = exprSnapshot,
                        baseSpeed = speedSnapshot,
                        onlyChapterIndex = null,
                        enabledTones = tonesSnapshot,
                        startChapterIndex = anchorChapterIndex,
                        maxChaptersAhead = KokoroChapterWindowPlanner.DEFAULT_NEXT_CHAPTERS_AHEAD,
                        offlineEngine = engineSnapshot,
                        pocketVoice = pocketSnapshot,
                        kittenVoice = kittenSnapshot,
                        pocketSpeedProfile = speedProfileSnapshot,
                        isStoppedCheck = { isPaused || activeBook?.id != bookId }
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    Log.w(TAG, "Foreground rolling ${engineSnapshot.displayName} render paused: ${t.message}")
                } finally {
                    if (prevPriority != null) runCatching { Process.setThreadPriority(prevPriority) }
                }
            }
            return
        }

        if (BookAudioProcessor.isProcessing(bookId)) return
        BookAudioProcessor.startKokoroBookProcessing(
            context = this,
            bookId = bookId,
            kokoroVoice = currentPrefs.kokoroVoice,
            expressiveness = currentPrefs.expressiveness,
            baseSpeed = currentPrefs.speedMultiplier,
            enabledTones = currentPrefs.enabledTones,
            startChapterIndex = anchorChapterIndex,
            maxChaptersAhead = KokoroChapterWindowPlanner.DEFAULT_NEXT_CHAPTERS_AHEAD,
            offlineEngine = engineSnapshot,
            pocketVoice = currentPrefs.pocketVoice,
            kittenVoice = currentPrefs.kittenVoice
        )
    }

    private suspend fun resolveProsody(
        bookId: Long,
        chapterIndex: Int,
        paragraphIndex: Int,
        text: String,
        previousEmotion: String?,
        allowAi: Boolean,
        enabledTones: Set<String>
    ): Pair<ProsodySegmentEntity, AiFailureInfo?> {
        val cached = libraryRepo.getProsodySegment(bookId, chapterIndex, paragraphIndex)
        if (cached != null && (cached.source == "AI" || !allowAi)) {
            return TonePolicy.sanitizeProsody(cached, enabledTones) to null
        }

        var failureInfo: AiFailureInfo? = null
        if (allowAi) {
            val chapter = activeChapters.getOrNull(chapterIndex)
            val chapterParagraphs = chapter?.paragraphs().orEmpty()
            if (chapter != null && chapterParagraphs.isNotEmpty()) {
                val existingChapterProsody = libraryRepo.getChapterProsody(bookId, chapterIndex)
                    .associateBy { it.paragraphIndex }
                val batchRes = aiEngine.analyzeChapterProsody(
                    bookId = bookId,
                    chapterIndex = chapterIndex,
                    chapterTitle = chapter.title,
                    paragraphs = chapterParagraphs,
                    enabledTones = enabledTones,
                    existingByIndex = existingChapterProsody
                )
                if (batchRes.isSuccess) {
                    val savedList = batchRes.getOrThrow()
                    libraryRepo.upsertProsodySegments(savedList)
                    val matching = savedList.firstOrNull { it.paragraphIndex == paragraphIndex }
                    if (matching != null) {
                        return TonePolicy.sanitizeProsody(matching, enabledTones) to null
                    }
                } else {
                    val err = batchRes.exceptionOrNull()
                    failureInfo = GeminiAiSupport.classifyFailure(err)
                    Log.w(TAG, "Chapter prosody batch unavailable [${failureInfo.kind}]; falling back to heuristic analysis", err)
                }
            } else {
                val aiResult = aiEngine.analyzeProsody(
                    bookId = bookId,
                    chapterIndex = chapterIndex,
                    paragraphIndex = paragraphIndex,
                    text = text,
                    previousEmotion = previousEmotion,
                    enabledTones = enabledTones
                )
                if (aiResult.isSuccess) {
                    val analyzed = TonePolicy.sanitizeProsody(
                        aiResult.getOrThrow().copy(
                            cachedAudioPath = cached?.cachedAudioPath,
                            cachedVoiceId = cached?.cachedVoiceId
                        ),
                        enabledTones
                    )
                    libraryRepo.upsertProsodySegment(analyzed)
                    return analyzed to null
                } else {
                    val err = aiResult.exceptionOrNull()
                    failureInfo = GeminiAiSupport.classifyFailure(err)
                    Log.w(TAG, "AI prosody unavailable [${failureInfo.kind}]; falling back to heuristic analysis", err)
                }
            }
        }

        if (cached != null) return TonePolicy.sanitizeProsody(cached, enabledTones) to failureInfo
        val heuristic = HeuristicProsodyAnalyzer.analyze(
            bookId = bookId,
            chapterIndex = chapterIndex,
            paragraphIndex = paragraphIndex,
            text = text,
            enabledTones = enabledTones
        )
        libraryRepo.upsertProsodySegment(heuristic)
        return heuristic to failureInfo
    }

    private suspend fun resolveAiAudioFile(
        bookId: Long,
        chapterIndex: Int,
        paragraphIndex: Int,
        text: String,
        prosody: ProsodySegmentEntity,
        forceRegenerate: Boolean = false
    ): Pair<File?, AiFailureInfo?> {
        val voice = currentPrefs.geminiVoice
        val targetFile = libraryRepo.cacheFileFor(bookId, chapterIndex, paragraphIndex, voice.voiceId)
        if (!forceRegenerate && targetFile.exists() && targetFile.length() > 100L) return targetFile to null

        val safeProsody = TonePolicy.sanitizeProsody(prosody, currentPrefs.enabledTones)
        val audioResult = aiEngine.synthesizeSpeech(
            prosody = safeProsody,
            rawText = text,
            voicePersona = voice,
            expressiveness = currentPrefs.expressiveness,
            enabledTones = currentPrefs.enabledTones
        )
        if (audioResult.isFailure) {
            val err = audioResult.exceptionOrNull()
            val info = GeminiAiSupport.classifyFailure(err)
            Log.w(TAG, "AI audio synthesis failed [${info.kind}]", err)
            return null to info
        }

        val audio = audioResult.getOrThrow()
        withContext(Dispatchers.IO) {
            FileOutputStream(targetFile).use { it.write(audio.wavBytes) }
        }
        libraryRepo.updateCachedAudio(bookId, chapterIndex, paragraphIndex, targetFile.absolutePath, voice.voiceId)
        return targetFile to null
    }

    /**
     * Continuously pre-processes upcoming sections one after another (up to 12 paragraphs and at
     * least ~1,800 characters / ~2 minutes of speech ahead, spanning chapter boundaries) so very
     * short lines like 2-word headings never stall playback.
     */
    private fun ensurePrefetchQueue(
        bookId: Long,
        startChapterIndex: Int,
        startParagraphIndex: Int,
        forceRestart: Boolean
    ) {
        if (!forceRestart && prefetchJob?.isActive == true) return
        prefetchJob?.cancel()
        prefetchJob = serviceScope.launch(Dispatchers.IO) {
            try {
                // Brief initial breather lets the active paragraph start speaking cleanly.
                delay(300L)
                while (isActive && !isPaused &&
                    activeBook?.id == bookId &&
                    currentPrefs.voiceMode == VoiceMode.HYBRID_AI &&
                    System.currentTimeMillis() >= aiCooldownUntilMs
                ) {
                    val snapshotChapters = activeChapters
                    val planChapter = if (startChapterIndex > currentChapterIndex) startChapterIndex else currentChapterIndex
                    val planParagraph = if (startChapterIndex > currentChapterIndex) startParagraphIndex else currentParagraphIndex + 1
                    val targets = UpcomingParagraphPlanner.collectTargets(
                        chapters = snapshotChapters,
                        startChapterIndex = planChapter,
                        startParagraphIndex = planParagraph
                    )
                    if (targets.isEmpty()) break

                    var synthesizedAny = false
                    var lastEmotion = NarrationController.state.value.activeEmotion

                    for (target in targets) {
                        if (!isActive || isPaused ||
                            activeBook?.id != bookId ||
                            System.currentTimeMillis() < aiCooldownUntilMs
                        ) {
                            return@launch
                        }

                        // Skip already-stored stitched chapters when crossing boundaries.
                        if (target.chapterIndex != currentChapterIndex) {
                            val storedTrack = libraryRepo.getChapterTrack(bookId, target.chapterIndex)
                            if (storedTrack != null && File(storedTrack.audioFilePath).let { it.exists() && it.length() > 100L }) {
                                continue
                            }
                        }

                        val nextFile = libraryRepo.cacheFileFor(
                            bookId,
                            target.chapterIndex,
                            target.paragraphIndex,
                            currentPrefs.geminiVoice.voiceId
                        )
                        val existingProsody = libraryRepo.getProsodySegment(
                            bookId,
                            target.chapterIndex,
                            target.paragraphIndex
                        )
                        val toneStillAllowed = existingProsody == null ||
                            TonePolicy.isToneEnabled(existingProsody.emotion, currentPrefs.enabledTones)

                        if (toneStillAllowed && nextFile.exists() && nextFile.length() > 100L) {
                            lastEmotion = existingProsody?.emotion ?: lastEmotion
                            continue
                        }

                        val (prosody, prosodyFailure) = resolveProsody(
                            bookId = bookId,
                            chapterIndex = target.chapterIndex,
                            paragraphIndex = target.paragraphIndex,
                            text = target.text,
                            previousEmotion = lastEmotion,
                            allowAi = !currentPrefs.singlePassLiveProsody,
                            enabledTones = currentPrefs.enabledTones
                        )
                        if (prosodyFailure?.kind == AiFailureKind.APP_CHECK_OR_AUTH) {
                            return@launch
                        }
                        lastEmotion = prosody.emotion

                        val (generatedFile, audioFailure) = resolveAiAudioFile(
                            bookId = bookId,
                            chapterIndex = target.chapterIndex,
                            paragraphIndex = target.paragraphIndex,
                            text = target.text,
                            prosody = prosody,
                            forceRegenerate = !toneStillAllowed
                        )
                        if (generatedFile == null) {
                            // Pause rolling prefetch briefly on failure so active playback keeps priority.
                            val info = audioFailure ?: GeminiAiSupport.classifyFailure(null)
                            if (!info.isTransient) return@launch
                            delay(info.suggestedCooldownMs.coerceIn(3_000L, 12_000L))
                            return@launch
                        }

                        synthesizedAny = true
                        // Gentle pacing between queued paragraphs helps stay below RPM quotas.
                        delay(900L)
                    }

                    // Whole look-ahead buffer is warm — stop until playback advances further.
                    if (!synthesizedAny) break
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.d(TAG, "Prefetch queue stopped: ${e.message}")
            }
        }
    }

    private suspend fun playWavFile(file: File, speed: Float, seekToMs: Int = 0): Boolean {
        return suspendCancellableCoroutine { cont ->
            try {
                stopActiveAudio()
                val player = MediaPlayer().apply {
                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    setDataSource(file.absolutePath)
                    setOnCompletionListener { mp ->
                        mp.release()
                        if (mediaPlayer === mp) mediaPlayer = null
                        if (cont.isActive) cont.resume(true)
                    }
                    setOnErrorListener { mp, what, extra ->
                        Log.e(TAG, "MediaPlayer error what=$what extra=$extra")
                        mp.release()
                        if (mediaPlayer === mp) mediaPlayer = null
                        if (cont.isActive) cont.resume(false)
                        true
                    }
                    prepare()
                    if (seekToMs > 0) {
                        seekTo(seekToMs.coerceAtMost((duration - 100).coerceAtLeast(0)))
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        runCatching {
                            playbackParams = PlaybackParams().setSpeed(speed.coerceIn(0.6f, 2.2f))
                        }
                    }
                    start()
                }
                mediaPlayer = player

                cont.invokeOnCancellation {
                    runCatching {
                        if (player.isPlaying) player.stop()
                        player.release()
                    }
                    if (mediaPlayer === player) mediaPlayer = null
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed playing audio file ${file.name}", e)
                if (cont.isActive) cont.resume(false)
            }
        }
    }

    private fun applySpeedToActivePlayer(speed: Float) {
        val player = mediaPlayer ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            runCatching {
                player.playbackParams = PlaybackParams().setSpeed(speed.coerceIn(0.6f, 2.2f))
            }
        }
    }

    private fun stopNonKokoroAudio() {
        offlineTts.stop()
        runCatching {
            mediaPlayer?.let {
                if (it.isPlaying) it.stop()
                it.release()
            }
        }
        mediaPlayer = null
    }

    private fun stopActiveAudio() {
        stopNonKokoroAudio()
        pcmPlayer.pauseAndFlush()
    }

    private fun configureSleepTimer(option: SleepTimerOption) {
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        val duration = option.durationMs

        NarrationController.updateState {
            it.copy(
                sleepTimerOption = option,
                sleepTimerRemainingMs = if (duration != null && duration > 0L) duration else null
            )
        }

        if (duration != null && duration > 0L) {
            sleepTimerJob = serviceScope.launch {
                var remaining = duration
                while (remaining > 0L && isActive) {
                    delay(1_000L)
                    remaining -= 1_000L
                    NarrationController.updateState {
                        it.copy(sleepTimerRemainingMs = remaining.coerceAtLeast(0L))
                    }
                }
                if (isActive) {
                    NarrationController.updateState {
                        it.copy(sleepTimerOption = SleepTimerOption.OFF, sleepTimerRemainingMs = null)
                    }
                    pausePlayback()
                }
            }
        }
    }

    private fun updateUiAndNotification() {
        val book = activeBook ?: return
        val chapter = activeChapters.getOrNull(currentChapterIndex) ?: return
        NarrationController.updateState {
            it.copy(
                bookId = book.id,
                bookTitle = book.title,
                chapterIndex = currentChapterIndex,
                chapterTitle = chapter.title,
                paragraphIndex = currentParagraphIndex,
                totalParagraphsInChapter = chapter.paragraphs().size,
                totalChapters = activeChapters.size,
                isPlaying = !isPaused,
                isVisible = true
            )
        }
        updateMediaSessionState(isPlayingNow = !isPaused, isBuffering = false)
        notificationManager.notify(NOTIFICATION_ID, buildNotification(isPlayingNow = !isPaused))
    }

    private fun initMediaSession() {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        mediaSession = MediaSessionCompat(this, "CadenceNarrationSession").apply {
            setSessionActivity(openAppIntent)
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() = resumePlayback()
                override fun onPause() = pausePlayback()
                override fun onSkipToNext() = skipParagraph(delta = 1)
                override fun onSkipToPrevious() = skipParagraph(delta = -1)
                override fun onSeekTo(pos: Long) {
                    val chapter = activeChapters.getOrNull(currentChapterIndex) ?: return
                    val paragraphs = chapter.paragraphs()
                    if (paragraphs.isEmpty()) return
                    val targetIdx = (pos / 1000L).toInt().coerceIn(0, paragraphs.lastIndex)
                    currentParagraphIndex = targetIdx
                    stopActiveAudio()
                    updateUiAndNotification()
                    if (!isPaused) launchPlaybackLoop()
                }
                override fun onStop() = stopNarrationAndSelf()
            })
            isActive = true
        }
    }

    private fun updateMediaSessionState(isPlayingNow: Boolean, isBuffering: Boolean) {
        val bookTitle = activeBook?.title ?: getString(R.string.app_name)
        val chapter = activeChapters.getOrNull(currentChapterIndex)
        val chapterTitle = chapter?.title ?: ""
        val totalParas = chapter?.paragraphs()?.size ?: 0
        val emotion = NarrationController.state.value.activeEmotion

        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                activeBook?.id?.let { putExtra(NarrationController.EXTRA_BOOK_ID, it) }
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        mediaSession.setSessionActivity(openAppIntent)

        mediaSession.setMetadata(
            MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, bookTitle)
                .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, "$chapterTitle · $emotion")
                .putString(
                    MediaMetadataCompat.METADATA_KEY_ALBUM,
                    activeBook?.author ?: getString(R.string.app_name)
                )
                .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, (totalParas.coerceAtLeast(1) * 1000L))
                .build()
        )

        val stateCode = when {
            isBuffering -> PlaybackStateCompat.STATE_BUFFERING
            isPlayingNow -> PlaybackStateCompat.STATE_PLAYING
            else -> PlaybackStateCompat.STATE_PAUSED
        }

        val actions = PlaybackStateCompat.ACTION_PLAY or
            PlaybackStateCompat.ACTION_PAUSE or
            PlaybackStateCompat.ACTION_PLAY_PAUSE or
            PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
            PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
            PlaybackStateCompat.ACTION_SEEK_TO or
            PlaybackStateCompat.ACTION_STOP

        mediaSession.setPlaybackState(
            PlaybackStateCompat.Builder()
                .setActions(actions)
                .setState(stateCode, currentParagraphIndex * 1000L, currentPrefs.speedMultiplier)
                .build()
        )
    }

    private fun buildNotification(isPlayingNow: Boolean): Notification {
        val snap = NarrationController.state.value
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                snap.bookId?.let { putExtra(NarrationController.EXTRA_BOOK_ID, it) }
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val prevPending = servicePendingIntent(NarrationController.ACTION_PREV, 1)
        val togglePending = servicePendingIntent(NarrationController.ACTION_TOGGLE, 2)
        val nextSecPending = servicePendingIntent(NarrationController.ACTION_NEXT_CHAPTER, 3)
        val stopPending = servicePendingIntent(NarrationController.ACTION_STOP, 4)

        val subtext = buildString {
            if (snap.chapterTitle.isNotBlank()) append(snap.chapterTitle)
            if (snap.activeEmotion.isNotBlank()) {
                if (isNotEmpty()) append(" · ")
                append(snap.activeEmotion)
            }
            append(" · ")
            append(snap.voiceSource.label)
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_cadence_notif)
            .setContentTitle(snap.bookTitle.ifBlank { getString(R.string.app_name) })
            .setContentText(subtext)
            .setContentIntent(openAppIntent)
            .setDeleteIntent(stopPending)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)
            .setOngoing(isPlayingNow)
            .addAction(android.R.drawable.ic_media_previous, getString(R.string.action_previous), prevPending)
            .addAction(
                if (isPlayingNow) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
                getString(if (isPlayingNow) R.string.action_pause else R.string.action_play),
                togglePending
            )
            .addAction(android.R.drawable.ic_media_next, "Next section", nextSecPending)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, getString(R.string.action_stop), stopPending)
            .setStyle(
                MediaStyle()
                    .setMediaSession(mediaSession.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )
            .build()
    }

    private fun servicePendingIntent(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(this, NarrationService::class.java).apply { this.action = action }
        return PendingIntent.getService(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun startForegroundSafely(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notification_channel_description)
                setShowBadge(false)
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun requestAudioFocus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setOnAudioFocusChangeListener(audioFocusListener)
                .build()
            audioFocusRequest = req
            audioManager.requestAudioFocus(req)
        } else {
            @Suppress("DEPRECATION")
            audioManager.requestAudioFocus(
                audioFocusListener,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN
            )
        }
    }

    private fun abandonAudioFocus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            audioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
            audioFocusRequest = null
        } else {
            @Suppress("DEPRECATION")
            audioManager.abandonAudioFocus(audioFocusListener)
        }
    }

    private fun acquireWakeLock() {
        wakeLock?.let { wl ->
            if (!wl.isHeld) wl.acquire(2 * 60 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { wl ->
            if (wl.isHeld) runCatching { wl.release() }
        }
    }

    private fun stopNarrationAndSelf() {
        isPaused = true
        playbackJob?.cancel()
        prefetchJob?.cancel()
        kokoroPrefetchJob?.cancel()
        rollingRenderJob?.cancel()
        sleepTimerJob?.cancel()
        activeLiveKokoroChapter = -1
        stopActiveAudio()
        releaseWakeLock()
        abandonAudioFocus()
        NarrationController.resetState()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        super.onDestroy()
        runCatching { unregisterReceiver(becomingNoisyReceiver) }
        stopActiveAudio()
        pcmPlayer.release()
        kokoroCache.clear()
        offlineTts.release()
        kokoroEngine.release()
        mediaSession.isActive = false
        mediaSession.release()
        releaseWakeLock()
        abandonAudioFocus()
        serviceScope.cancel()
    }
}
