package com.blindassist.app

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener
import org.vosk.android.SpeechService
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

/**
 * Always-on, on-device wake-word detection using Vosk.
 *
 * Completely free — no account, no API key, no internet after first run.
 *
 * First launch: downloads the small Portuguese model (~31 MB) from alphacephei.com
 * and caches it in the app's private storage. All subsequent launches work offline.
 *
 * Recognition is grammar-restricted to ["lily", "[unk]"] so it only listens for
 * the wake word, keeping CPU usage minimal.
 */
class VoskWakeWord(
    private val context: Context,
    private val onWakeWordDetected: () -> Unit
) {
    private var model: Model? = null
    private var speechService: SpeechService? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    companion object {
        private const val TAG         = "VoskWakeWord"
        private const val MODEL_DIR   = "vosk-model-small-pt-0.3"
        private const val MODEL_URL   = "https://alphacephei.com/vosk/models/vosk-model-small-pt-0.3.zip"
        private const val SAMPLE_RATE = 16000.0f
        private const val GRAMMAR     = "[\"lily\", \"lili\", \"ele\", \"ela\", \"ali\", \"aqui\", \"sim\", \"não\", \"olá\", \"assistente\", \"[unk]\"]"
    }

    /** True if the model has already been downloaded and extracted. */
    val isModelReady: Boolean
        get() = File(context.filesDir, MODEL_DIR).let { it.exists() && it.isDirectory }

    /**
     * Load the model (downloading it first if needed), then invoke [onReady].
     * [onProgress] receives human-readable progress strings suitable for TTS.
     * [onError] is called if preparation fails; the caller should fall back to Android STT.
     */
    fun prepare(
        onProgress: (String) -> Unit,
        onReady: () -> Unit,
        onError: (String) -> Unit
    ) {
        scope.launch {
            val modelDir = File(context.filesDir, MODEL_DIR)
            try {
                if (!modelDir.exists()) {
                    onProgress("A preparar o sistema de voz offline. Por favor, aguarde um minuto...")
                    downloadAndExtract(modelDir)
                    onProgress("Sistema de voz offline ativado com sucesso.")
                }
                model = Model(modelDir.absolutePath)
                onReady()
            } catch (e: Exception) {
                Log.e(TAG, "Prepare failed: ${e.message}")
                modelDir.deleteRecursively()
                onError("Falha ao preparar reconhecimento: ${e.message}")
            }
        }
    }

    private fun downloadAndExtract(targetParent: File) {
        val http = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .build()

        val request = Request.Builder().url(MODEL_URL).build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw Exception("HTTP ${response.code}")
            val body = response.body ?: throw Exception("Resposta vazia do servidor.")

            ZipInputStream(body.byteStream()).use { zip ->
                var entry = zip.nextEntry
                while (entry != null) {
                    val outFile = File(targetParent.parentFile, entry.name)
                    if (entry.isDirectory) {
                        outFile.mkdirs()
                    } else {
                        outFile.parentFile?.mkdirs()
                        FileOutputStream(outFile).use { out ->
                            val buf = ByteArray(8192)
                            var n: Int
                            while (zip.read(buf).also { n = it } != -1) {
                                out.write(buf, 0, n)
                            }
                        }
                    }
                    zip.closeEntry()
                    entry = zip.nextEntry
                }
            }
        }
    }

    /**
     * Start listening for the wake word. Requires [prepare] to have completed.
     * Returns true if the speech service started successfully.
     */
    fun start(): Boolean {
        val m = model ?: return false
        stop() // release any previous service before acquiring the mic again
        return try {
            val recognizer = Recognizer(m, SAMPLE_RATE, GRAMMAR)
            val service = SpeechService(recognizer, SAMPLE_RATE)
            service.startListening(object : RecognitionListener {
                override fun onPartialResult(hypothesis: String?) {
                    // Ignore partial results to reduce false positives
                }
                override fun onResult(hypothesis: String?) {
                    if (hypothesis?.contains("lily") == true || hypothesis?.contains("lili") == true) {
                        onWakeWordDetected()
                    }
                }
                override fun onFinalResult(hypothesis: String?) {}
                override fun onError(exception: Exception?) {
                    Log.e(TAG, "Recognition error: ${exception?.message}")
                }
                override fun onTimeout() {}
            })
            speechService = service
            Log.i(TAG, "Vosk wake-word listening started")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start SpeechService: ${e.message}")
            false
        }
    }

    /** Pause recognition and release the microphone so Android STT can use it. */
    fun stop() {
        try { speechService?.stop() } catch (_: Exception) {}
        speechService = null
    }

    fun release() {
        stop()
        try { model?.close() } catch (_: Exception) {}
        model = null
    }
}
