package com.bolkar.copilot.voice

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import com.bolkar.copilot.service.BolKarAccessibilityService
import com.bolkar.copilot.data.AppPreferences
import java.util.Locale

class VoiceDialogueManager(
    private val context: Context,
    private val listener: Listener
) {

    companion object {
        private const val TAG = "BolKarVoice"
    }

    enum class ListeningMode {
        HOTWORD_STANDBY, // Always-on passive listening for wake name
        ACTIVE_COMMAND   // Actively listening for the user's command
    }

    interface Listener {
        fun onListeningStarted(mode: ListeningMode)
        fun onPartialHypotheses(hypotheses: List<String>, mode: ListeningMode)
        /**
         * Return true if the listener consumed this final transcript (e.g., matched wake word or executed command).
         * Return false in HOTWORD_STANDBY to immediately continue standby wake-word listening.
         */
        fun onFinalHypotheses(hypotheses: List<String>, mode: ListeningMode): Boolean
        fun onListeningError(errorCode: Int, errorMessage: String, mode: ListeningMode)
        fun onSpeakingStarted(text: String)
        fun onSpeakingFinished(expectFollowUp: Boolean)
        fun onInCallMicStatusChanged(micLockedByCarrier: Boolean)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val timings = AppPreferences(context)
    private var recognitionStarted = 0L
    @Volatile private var ttsRequested = 0L
    private var speechRecognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var isTtsReady = false

    private var currentMode = ListeningMode.HOTWORD_STANDBY
    private var isListening = false
    private var isPendingRestart = false
    private var isCommandExecuting = false
    private var pendingFollowUpAfterTts = false
    private var isContinuousWakeWordActive = false
    private var isInCallMode = false
    private var consecutiveAudioErrors = 0
    private var standbyRecoveryFailures = 0
    private var activeSilentRetries = 0
    private var ignoreNextClientError = false
    private var lastMicLockedNotified = false
    private var lastRecognizerActivityMs = 0L
    private val prefs = AppPreferences(context)

    private val restartHotwordRunnable = Runnable {
        isPendingRestart = false
        if (isContinuousWakeWordActive && !isCommandExecuting && !isSpeaking()) {
            startListeningInternal(ListeningMode.HOTWORD_STANDBY)
        }
    }

    private val retryActiveCommandRunnable = Runnable {
        if (isCommandExecuting && !isSpeaking()) {
            startListeningInternal(ListeningMode.ACTIVE_COMMAND)
        }
    }

    private val watchdogRunnable = object : Runnable {
        override fun run() {
            if (isContinuousWakeWordActive && !isCommandExecuting && !isSpeaking()) {
                val idleMs = System.currentTimeMillis() - lastRecognizerActivityMs
                if ((!isListening && !isPendingRestart) || idleMs > 14_000L) {
                    Log.w(TAG, "Watchdog recovering standby listener (isListening=$isListening, idleMs=$idleMs)")
                    recoverAndRestartHotword(250L)
                }
            }
            if (isContinuousWakeWordActive) {
                mainHandler.postDelayed(this, 5000L)
            }
        }
    }

    init {
        initTts()
    }

    private fun initTts() {
        tts = TextToSpeech(context.applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                isTtsReady = true
                val preferredLocale = Locale.forLanguageTag(prefs.voiceLanguageCode)
                val res = tts?.setLanguage(preferredLocale)
                if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                    val usRes = tts?.setLanguage(Locale.US)
                    if (usRes == TextToSpeech.LANG_MISSING_DATA || usRes == TextToSpeech.LANG_NOT_SUPPORTED) {
                        tts?.setLanguage(Locale.ENGLISH)
                    }
                }
                tts?.let { engine ->
                    val current = engine.voice
                    val clearer = engine.voices.orEmpty()
                        .filter { voice -> current != null && voice.locale == current.locale &&
                            !voice.isNetworkConnectionRequired && voice.quality > current.quality &&
                            TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in voice.features.orEmpty() }
                        .maxByOrNull { it.quality }
                    if (clearer != null) engine.voice = clearer
                }
                tts?.setSpeechRate(prefs.speechRate)
                tts?.setPitch(1.02f)
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        if (ttsRequested > 0) timings.recordLatency("tts", android.os.SystemClock.elapsedRealtime() - ttsRequested)
                    }

                    override fun onDone(utteranceId: String?) {
                        val followUp = pendingFollowUpAfterTts
                        pendingFollowUpAfterTts = false
                        mainHandler.post {
                            listener.onSpeakingFinished(followUp)
                            if (isContinuousWakeWordActive && !followUp && !isCommandExecuting) {
                                scheduleHotwordRestart(300L)
                            }
                        }
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        val followUp = pendingFollowUpAfterTts
                        pendingFollowUpAfterTts = false
                        mainHandler.post {
                            listener.onSpeakingFinished(followUp)
                            if (isContinuousWakeWordActive && !followUp && !isCommandExecuting) {
                                scheduleHotwordRestart(300L)
                            }
                        }
                    }
                })
            }
        }
    }

    fun setInCallMode(inCall: Boolean) {
        mainHandler.post {
            val changed = isInCallMode != inCall
            isInCallMode = inCall
            if (!inCall) {
                consecutiveAudioErrors = 0
                if (lastMicLockedNotified) {
                    lastMicLockedNotified = false
                    listener.onInCallMicStatusChanged(false)
                }
            }
            if (changed && isContinuousWakeWordActive && !isCommandExecuting && !isSpeaking()) {
                Log.d(TAG, "Call state changed (inCall=$inCall) -> rebinding SpeechRecognizer")
                recoverAndRestartHotword(500L)
            }
        }
    }

    fun startContinuousHotwordStandby() {
        mainHandler.post {
            Log.d(TAG, "Starting continuous wake-word standby")
            isContinuousWakeWordActive = true
            isCommandExecuting = false
            mainHandler.removeCallbacks(watchdogRunnable)
            mainHandler.postDelayed(watchdogRunnable, 5000L)
            startListeningInternal(ListeningMode.HOTWORD_STANDBY)
        }
    }

    fun stopContinuousHotwordStandby() {
        mainHandler.post {
            Log.d(TAG, "Stopping continuous wake-word standby")
            isContinuousWakeWordActive = false
            isCommandExecuting = false
            isPendingRestart = false
            mainHandler.removeCallbacks(restartHotwordRunnable)
            mainHandler.removeCallbacks(retryActiveCommandRunnable)
            mainHandler.removeCallbacks(watchdogRunnable)
            cancelListeningInternal()
        }
    }

    fun pauseStandbyForCommandExecution() {
        mainHandler.post {
            isCommandExecuting = true
            isPendingRestart = false
            mainHandler.removeCallbacks(restartHotwordRunnable)
            mainHandler.removeCallbacks(retryActiveCommandRunnable)
            cancelListeningInternal()
        }
    }

    fun resumeStandbyAfterCommand(delayMs: Long = 350L) {
        mainHandler.post {
            isCommandExecuting = false
            mainHandler.removeCallbacks(retryActiveCommandRunnable)
            if (isContinuousWakeWordActive && !isSpeaking()) {
                scheduleHotwordRestart(delayMs)
            }
        }
    }

    fun startListening(mode: ListeningMode = ListeningMode.ACTIVE_COMMAND) {
        mainHandler.post {
            mainHandler.removeCallbacks(retryActiveCommandRunnable)
            if (mode == ListeningMode.ACTIVE_COMMAND) {
                isCommandExecuting = true
                activeSilentRetries = 0
            }
            startListeningInternal(mode)
        }
    }

    private fun scheduleHotwordRestart(delayMs: Long) {
        if (!isContinuousWakeWordActive || isCommandExecuting || isSpeaking()) return
        mainHandler.removeCallbacks(restartHotwordRunnable)
        isPendingRestart = true
        mainHandler.postDelayed(restartHotwordRunnable, delayMs)
    }

    private fun startListeningInternal(mode: ListeningMode) {
        recognitionStarted = android.os.SystemClock.elapsedRealtime()
        stopSpeaking()
        mainHandler.removeCallbacks(restartHotwordRunnable)
        mainHandler.removeCallbacks(retryActiveCommandRunnable)
        isPendingRestart = false

        // Cleanly cancel any ongoing session before starting a new one, and ignore the resulting stale ERROR_CLIENT
        if (isListening) {
            ignoreNextClientError = true
            try {
                speechRecognizer?.cancel()
            } catch (_: Exception) {
            }
            isListening = false
        } else {
            ignoreNextClientError = false
        }

        currentMode = mode
        lastRecognizerActivityMs = System.currentTimeMillis()

        try {
            val recognizerCtx = BolKarAccessibilityService.instance ?: context.applicationContext
            if (!SpeechRecognizer.isRecognitionAvailable(recognizerCtx)) {
                Log.e(TAG, "Speech recognition unavailable")
                listener.onListeningError(-1, "Speech recognition unavailable", mode)
                return
            }

            if (speechRecognizer == null) {
                speechRecognizer = SpeechRecognizer.createSpeechRecognizer(recognizerCtx)
                speechRecognizer?.setRecognitionListener(createRecognitionListener())
            }

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(
                    RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                )
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, prefs.voiceLanguageCode)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, prefs.voiceLanguageCode)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
                putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)

                if (mode == ListeningMode.HOTWORD_STANDBY) {
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 1000L)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 750L)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 450L)
                } else {
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 1200L)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1100L)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 650L)
                }
            }

            isListening = true
            speechRecognizer?.startListening(intent)
            Log.d(TAG, "startListening(mode=$mode, inCall=$isInCallMode)")
            listener.onListeningStarted(mode)
        } catch (e: Exception) {
            Log.e(TAG, "startListening exception: ${e.message}")
            isListening = false
            recoverAndRestartHotword(600L)
        }
    }

    fun cancelListening() {
        mainHandler.post {
            cancelListeningInternal()
        }
    }

    private fun cancelListeningInternal() {
        isListening = false
        try {
            speechRecognizer?.cancel()
        } catch (_: Exception) {
        }
    }

    fun isSpeaking(): Boolean {
        return tts?.isSpeaking == true
    }

    fun speak(text: String, expectFollowUp: Boolean = false) {
        ttsRequested = android.os.SystemClock.elapsedRealtime()
        mainHandler.post {
            cancelListeningInternal()
            mainHandler.removeCallbacks(restartHotwordRunnable)
            isPendingRestart = false
            pendingFollowUpAfterTts = expectFollowUp
            listener.onSpeakingStarted(text)

            if (!isTtsReady || tts == null) {
                mainHandler.postDelayed({
                    val followUp = pendingFollowUpAfterTts
                    pendingFollowUpAfterTts = false
                    listener.onSpeakingFinished(followUp)
                    if (isContinuousWakeWordActive && !followUp && !isCommandExecuting) {
                        scheduleHotwordRestart(300L)
                    }
                }, 900L)
                return@post
            }

            val params = Bundle()
            val utteranceId = "bolkar_tts_${System.currentTimeMillis()}"
            val requestedLocale = Locale.forLanguageTag(prefs.voiceLanguageCode)
            val localeResult = tts?.setLanguage(requestedLocale)
            if (localeResult == TextToSpeech.LANG_MISSING_DATA || localeResult == TextToSpeech.LANG_NOT_SUPPORTED) {
                tts?.setLanguage(Locale.ENGLISH)
            }
            tts?.setSpeechRate(prefs.speechRate)
            tts?.setPitch(1.02f)
            val result = tts?.speak(text, TextToSpeech.QUEUE_FLUSH, params, utteranceId)
            if (result == TextToSpeech.ERROR) {
                pendingFollowUpAfterTts = false
                listener.onSpeakingFinished(expectFollowUp)
                if (isContinuousWakeWordActive && !expectFollowUp && !isCommandExecuting) {
                    scheduleHotwordRestart(300L)
                }
            }
        }
    }

    fun stopSpeaking() {
        try {
            tts?.stop()
        } catch (_: Exception) {
        }
    }

    /**
     * Siri-like crisp chime + haptic pulse when wake word activates.
     */
    fun playActivationFeedback(playTone: Boolean = true) {
        mainHandler.post {
            try {
                val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                    vm?.defaultVibrator
                } else {
                    @Suppress("DEPRECATION")
                    context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vibrator?.vibrate(VibrationEffect.createOneShot(55, VibrationEffect.DEFAULT_AMPLITUDE))
                } else {
                    @Suppress("DEPRECATION")
                    vibrator?.vibrate(55)
                }
            } catch (_: Exception) {
            }

            if (playTone && !isInCallMode) {
                try {
                    val toneGen = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 80)
                    toneGen.startTone(ToneGenerator.TONE_PROP_BEEP2, 110)
                    mainHandler.postDelayed({
                        try {
                            toneGen.release()
                        } catch (_: Exception) {
                        }
                    }, 300L)
                } catch (_: Exception) {
                }
            }
        }
    }

    fun destroy() {
        isContinuousWakeWordActive = false
        isCommandExecuting = false
        isPendingRestart = false
        mainHandler.removeCallbacks(restartHotwordRunnable)
        mainHandler.removeCallbacks(retryActiveCommandRunnable)
        mainHandler.removeCallbacks(watchdogRunnable)
        mainHandler.post {
            destroyRecognizer()
            try {
                tts?.stop()
                tts?.shutdown()
                tts = null
            } catch (_: Exception) {
            }
        }
    }

    private fun destroyRecognizer() {
        isListening = false
        try {
            speechRecognizer?.destroy()
        } catch (_: Exception) {
        }
        speechRecognizer = null
    }

    private fun recoverAndRestartHotword(delayMs: Long) {
        destroyRecognizer()
        if (isContinuousWakeWordActive && !isCommandExecuting && !isSpeaking()) {
            scheduleHotwordRestart(delayMs)
        }
    }

    private fun createRecognitionListener(): RecognitionListener {
        return object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                timings.recordLatency("mic_startup", android.os.SystemClock.elapsedRealtime() - recognitionStarted)
                lastRecognizerActivityMs = System.currentTimeMillis()
                consecutiveAudioErrors = 0
                standbyRecoveryFailures = 0
                ignoreNextClientError = false
                if (lastMicLockedNotified) {
                    lastMicLockedNotified = false
                    listener.onInCallMicStatusChanged(false)
                }
                Log.d(TAG, "onReadyForSpeech(mode=$currentMode)")
            }

            override fun onBeginningOfSpeech() {
                lastRecognizerActivityMs = System.currentTimeMillis()
            }

            override fun onRmsChanged(rmsdB: Float) {
                // Keep watchdog fresh while audio frames are streaming
                if (rmsdB > -2f) {
                    lastRecognizerActivityMs = System.currentTimeMillis()
                }
            }

            override fun onBufferReceived(buffer: ByteArray?) {}

            override fun onEndOfSpeech() {
                lastRecognizerActivityMs = System.currentTimeMillis()
                isListening = false
            }

            override fun onError(error: Int) {
                lastRecognizerActivityMs = System.currentTimeMillis()
                val mode = currentMode

                // Ignore stale ERROR_CLIENT triggered right after cancelling previous session during mode switch
                if (error == SpeechRecognizer.ERROR_CLIENT && ignoreNextClientError) {
                    ignoreNextClientError = false
                    Log.d(TAG, "Ignoring stale ERROR_CLIENT from mode transition (mode=$mode)")
                    return
                }

                isListening = false
                Log.d(TAG, "onError(code=$error, mode=$mode, inCall=$isInCallMode)")

                if (mode == ListeningMode.HOTWORD_STANDBY) {
                    val isAudioOrClientError = error == SpeechRecognizer.ERROR_AUDIO ||
                        error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                        error == SpeechRecognizer.ERROR_CLIENT

                    if (isAudioOrClientError && isInCallMode) {
                        consecutiveAudioErrors++
                        if (consecutiveAudioErrors >= 2 && !lastMicLockedNotified) {
                            lastMicLockedNotified = true
                            listener.onInCallMicStatusChanged(true)
                        }
                    }

                    val delay = when {
                        error == SpeechRecognizer.ERROR_NO_MATCH ||
                            error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> 180L
                        isAudioOrClientError && isInCallMode -> 1800L
                        isAudioOrClientError -> {
                            val backoff = longArrayOf(700L, 1200L, 2200L, 4000L, 7000L)
                            backoff[(standbyRecoveryFailures++).coerceAtMost(backoff.lastIndex)]
                        }
                        else -> 400L
                    }

                    if (isAudioOrClientError) {
                        recoverAndRestartHotword(delay)
                    } else {
                        scheduleHotwordRestart(delay)
                    }
                } else {
                    // In ACTIVE_COMMAND mode, retry up to 2 times on brief silence so user has ~10s to speak
                    val isSilenceTimeout = error == SpeechRecognizer.ERROR_NO_MATCH ||
                        error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                    if (isSilenceTimeout && activeSilentRetries < 2) {
                        activeSilentRetries++
                        Log.d(TAG, "Active command brief silence -> auto-retrying ($activeSilentRetries/2)")
                        mainHandler.removeCallbacks(retryActiveCommandRunnable)
                        mainHandler.postDelayed(retryActiveCommandRunnable, 150L)
                        return
                    }

                    val msg = when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH -> "Didn't hear anything."
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "I didn’t hear anything. Try speaking again."
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission required."
                        SpeechRecognizer.ERROR_AUDIO -> if (isInCallMode) "Call audio holds microphone." else "Audio error."
                        else -> "Voice paused (code $error)."
                    }
                    listener.onListeningError(error, msg, mode)
                }
            }

            override fun onResults(results: Bundle?) {
                timings.recordLatency("speech", android.os.SystemClock.elapsedRealtime() - recognitionStarted)
                lastRecognizerActivityMs = System.currentTimeMillis()
                standbyRecoveryFailures = 0
                isListening = false
                val mode = currentMode
                val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.map { it.trim() }
                    ?.filter { it.isNotBlank() }
                    ?: emptyList()

                Log.d(TAG, "onResults(mode=$mode): $matches")

                if (matches.isNotEmpty()) {
                    val consumed = listener.onFinalHypotheses(matches, mode)
                    // CRITICAL FIX: If in HOTWORD_STANDBY and speech was NOT a wake word,
                    // immediately restart standby listening so the loop NEVER dies!
                    if (mode == ListeningMode.HOTWORD_STANDBY && !consumed && isContinuousWakeWordActive) {
                        scheduleHotwordRestart(150L)
                    }
                } else if (mode == ListeningMode.HOTWORD_STANDBY) {
                    scheduleHotwordRestart(150L)
                } else {
                    listener.onListeningError(SpeechRecognizer.ERROR_NO_MATCH, "Didn't catch that.", mode)
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {
                lastRecognizerActivityMs = System.currentTimeMillis()
                val mode = currentMode
                val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.map { it.trim() }
                    ?.filter { it.isNotBlank() }
                    ?: emptyList()
                if (matches.isNotEmpty()) {
                    listener.onPartialHypotheses(matches, mode)
                }
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}
        }
    }
}
