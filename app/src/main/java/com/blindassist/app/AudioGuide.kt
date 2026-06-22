package com.blindassist.app

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

class AudioGuide(context: Context) : TextToSpeech.OnInitListener {

    private val tts = TextToSpeech(context, this)
    private var isReady = false
    @Volatile private var pendingDone: (() -> Unit)? = null
    @Volatile private var currentlySpeaking = false
    private var currentRate = 1.05f

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val ptPT = Locale("pt", "PT")
            val ptBR = Locale("pt", "BR")
            val lang = when {
                tts.isLanguageAvailable(ptPT) >= TextToSpeech.LANG_AVAILABLE -> ptPT
                tts.isLanguageAvailable(ptBR) >= TextToSpeech.LANG_AVAILABLE -> ptBR
                else -> ptBR
            }
            tts.language = lang
            tts.setSpeechRate(currentRate)
            tts.setPitch(1.0f)
            isReady = true

            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    currentlySpeaking = true
                }
                override fun onDone(utteranceId: String?) {
                    currentlySpeaking = false
                    pendingDone?.invoke()
                    pendingDone = null
                }
                override fun onStop(utteranceId: String?, interrupted: Boolean) {
                    currentlySpeaking = false
                    pendingDone?.invoke()
                    pendingDone = null
                }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    currentlySpeaking = false
                    pendingDone?.invoke()
                    pendingDone = null
                }
            })
        }
    }

    fun speak(text: String, flush: Boolean = true, onDone: (() -> Unit)? = null) {
        if (!isReady || text.isBlank()) {
            onDone?.invoke()
            return
        }
        pendingDone = onDone
        val queueMode = if (flush) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        currentlySpeaking = true
        val params = Bundle()
        params.putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
        tts.speak(text, queueMode, params, System.currentTimeMillis().toString())
    }

    fun setSpeechRate(rate: Float) {
        currentRate = rate.coerceIn(0.5f, 3.0f)
        if (isReady) tts.setSpeechRate(currentRate)
    }

    fun getSpeechRate(): Float = currentRate

    /** Short confirmation beep played when the wake word is detected. */
    fun playEarcon() {
        try {
            val toneGen = ToneGenerator(AudioManager.STREAM_MUSIC, 80)
            toneGen.startTone(ToneGenerator.TONE_PROP_BEEP, 120)
            Handler(Looper.getMainLooper()).postDelayed({ toneGen.release() }, 250)
        } catch (_: Exception) {}
    }

    fun stop() { 
        currentlySpeaking = false
        if (isReady) tts.stop() 
    }

    fun isSpeaking(): Boolean = currentlySpeaking

    fun release() {
        tts.stop()
        tts.shutdown()
    }
}
