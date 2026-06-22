package com.blindassist.app

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log

class SpeechManager(private val context: Context) {

    private var recognizer: SpeechRecognizer? = null
    private var onCommandResult: ((String) -> Unit)? = null
    private var onStateChange: ((State) -> Unit)? = null
    private var onWakeWordDetected: (() -> Unit)? = null

    var onMessage: ((String) -> Unit)? = null
    var isAudioPlaying: (() -> Boolean)? = null

    private var active = false
    private var inWakeWordMode = false
    private val mainHandler = Handler(Looper.getMainLooper())

    private var voskWakeWord: VoskWakeWord? = null
    private var usingVosk = false

    @Volatile private var wakeWordTriggered = false

    // While true, all recognizer callbacks (onError, onResults) are silently ignored.
    // Set during handleWakeWordDetected() to prevent the cancel() call from triggering
    // a spurious ERROR state.
    @Volatile private var suppressCallbacks = false

    enum class State { IDLE, WAKE_WORD_LISTENING, LISTENING, PROCESSING, ERROR }

    companion object {
        private const val TAG = "SpeechManager"
        private const val WAKE_WORD = "lily"
        private const val RESTART_DELAY_MS = 300L
    }

    fun init(onStateChange: (State) -> Unit, onResult: (String) -> Unit) {
        this.onCommandResult = onResult
        this.onStateChange = onStateChange
        buildRecognizer()
    }

    fun startWakeWordListening(onWakeWord: () -> Unit) {
        this.onWakeWordDetected = onWakeWord
        inWakeWordMode = true

        val vosk = VoskWakeWord(context) {
            if (wakeWordTriggered) return@VoskWakeWord
            if (isAudioPlaying?.invoke() == true) return@VoskWakeWord
            wakeWordTriggered = true
            mainHandler.post { handleWakeWordDetected() }
        }

        if (vosk.isModelReady) {
            vosk.prepare(
                onProgress = {},
                onReady = {
                    if (vosk.start()) {
                        usingVosk = true
                        voskWakeWord = vosk
                        mainHandler.post { onStateChange?.invoke(State.WAKE_WORD_LISTENING) }
                        Log.i(TAG, "Wake-word: Vosk (offline)")
                    } else {
                        vosk.release()
                        mainHandler.post { startWakeWordInternal() }
                    }
                },
                onError = {
                    vosk.release()
                    mainHandler.post { startWakeWordInternal() }
                }
            )
        } else {
            Log.i(TAG, "Wake-word: Android STT (Vosk downloading in background)")
            mainHandler.post { startWakeWordInternal() }
            vosk.prepare(
                onProgress = { msg -> mainHandler.post { onMessage?.invoke(msg) } },
                onReady = {
                    mainHandler.post {
                        onMessage?.invoke("Sistema de voz offline ativado. Já não precisa de internet para a ativação.")
                        usingVosk = true
                        voskWakeWord = vosk
                        if (inWakeWordMode && !active) {
                            vosk.start()
                        } else if (inWakeWordMode && active) {
                            try { recognizer?.cancel() } catch (_: Exception) {}
                            active = false
                            vosk.start()
                        }
                    }
                },
                onError = { vosk.release() }
            )
        }
    }

    fun returnToWakeWordMode() {
        active = false
        inWakeWordMode = true
        wakeWordTriggered = false
        suppressCallbacks = false
        if (usingVosk) {
            voskWakeWord?.start()
            onStateChange?.invoke(State.WAKE_WORD_LISTENING)
        } else {
            mainHandler.postDelayed({ startWakeWordInternal() }, RESTART_DELAY_MS)
        }
    }

    // ── Android STT wake-word fallback ────────────────────────────────────

    private fun startWakeWordInternal() {
        if (!inWakeWordMode || active) return
        active = true
        onStateChange?.invoke(State.WAKE_WORD_LISTENING)
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "pt-PT")
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 3500L)
        }
        try {
            recognizer?.startListening(intent)
        } catch (e: Exception) {
            active = false
            Log.e(TAG, "Wake startListening: ${e.message}")
            scheduleWakeRestart()
        }
    }

    private fun scheduleWakeRestart() {
        mainHandler.postDelayed({
            if (inWakeWordMode && !active) startWakeWordInternal()
        }, RESTART_DELAY_MS)
    }

    // ── SpeechRecognizer lifecycle ────────────────────────────────────────

    private fun buildRecognizer() {
        recognizer?.destroy()
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            Log.e(TAG, "Recognition not available")
            return
        }
        recognizer = SpeechRecognizer.createSpeechRecognizer(context).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(p: Bundle?) {
                    if (!inWakeWordMode) onStateChange?.invoke(State.LISTENING)
                }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(v: Float) {}
                override fun onBufferReceived(b: ByteArray?) {}
                override fun onEndOfSpeech() {
                    if (!inWakeWordMode) onStateChange?.invoke(State.PROCESSING)
                }
                override fun onEvent(t: Int, p: Bundle?) {}

                override fun onPartialResults(r: Bundle?) {
                    if (suppressCallbacks || !inWakeWordMode || isAudioPlaying?.invoke() == true) return
                    val partial = r?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()?.lowercase() ?: return
                    if (Regex(".*\\b$WAKE_WORD\\b.*").matches(partial)) handleWakeWordDetected()
                }

                override fun onResults(results: Bundle?) {
                    if (suppressCallbacks) return
                    active = false
                    val allTexts = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?: emptyList<String>()
                    val combined = allTexts.joinToString(" ").lowercase()

                    if (inWakeWordMode) {
                        buildRecognizer()
                        if (isAudioPlaying?.invoke() != true && Regex(".*\\b$WAKE_WORD\\b.*").matches(combined)) {
                            handleWakeWordDetected()
                        } else {
                            scheduleWakeRestart()
                        }
                        return
                    }

                    buildRecognizer()
                    val original = allTexts.firstOrNull() ?: ""
                    if (original.isNotBlank()) {
                        onStateChange?.invoke(State.IDLE)
                        onCommandResult?.invoke(original)
                    } else {
                        onStateChange?.invoke(State.ERROR)
                    }
                }

                override fun onError(error: Int) {
                    if (suppressCallbacks) return
                    active = false
                    Log.e(TAG, "SpeechError $error")
                    buildRecognizer()
                    if (inWakeWordMode) scheduleWakeRestart()
                    else onStateChange?.invoke(State.ERROR)
                }
            })
        }
    }

    private fun handleWakeWordDetected() {
        suppressCallbacks = true   // block onError/onResults triggered by the cancel below
        inWakeWordMode = false
        active = false
        if (usingVosk) voskWakeWord?.stop()
        try { recognizer?.cancel() } catch (_: Exception) {}
        buildRecognizer()
        suppressCallbacks = false
        onWakeWordDetected?.invoke()
    }

    // ── Command capture ───────────────────────────────────────────────────

    fun startListening() {
        if (active) return
        inWakeWordMode = false
        active = true
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "pt-PT")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "pt-PT")
            putExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE, false)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 5000L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 4000L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 800L)
        }
        try {
            recognizer?.startListening(intent)
        } catch (e: Exception) {
            active = false
            Log.e(TAG, "startListening: ${e.message}")
            onStateChange?.invoke(State.ERROR)
        }
    }

    fun cancel() {
        active = false
        inWakeWordMode = false
        try { recognizer?.cancel() } catch (_: Exception) {}
        onStateChange?.invoke(State.IDLE)
    }

    fun release() {
        active = false
        inWakeWordMode = false
        mainHandler.removeCallbacksAndMessages(null)
        recognizer?.destroy()
        recognizer = null
        voskWakeWord?.release()
        voskWakeWord = null
    }
}
