package com.blindassist.app

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import android.Manifest
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.LocationManager
import androidx.core.content.ContextCompat
import java.util.Locale
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.tasks.await
class GemmaController(private val context: Context) {

    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val history = mutableListOf<JSONObject>()
    private val prefs: SharedPreferences =
        context.getSharedPreferences("blindassist_prefs", Context.MODE_PRIVATE)

    var navigationTarget: String? = null
    private var busy = false

    /** Called when the user says a speech-rate command; Float is the new rate. */
    var onSpeechRateChange: ((Float) -> Unit)? = null

    /** Called when the user triggers an SOS command. */
    var onSosTriggered: (() -> Unit)? = null

    private var currentSpeechRate = 1.05f

    companion object {
        private const val TAG = "GemmaController"
        private const val PREFS_API_KEY = "openrouter_api_key"

        private const val OR_URL          = "https://openrouter.ai/api/v1/chat/completions"
        private const val OR_MODEL        = "google/gemini-2.5-flash"
        private const val OR_VISION_MODEL = "google/gemini-2.5-flash"

        private val OR_FALLBACK_MODELS = listOf(
            "google/gemma-3-27b-it:free",
            "google/gemma-3n-e4b-it:free",
            "meta-llama/llama-3.2-11b-vision-instruct:free"
        )

        private val NAV_KEYWORDS = listOf(
            "guia-me até", "leva-me até", "encontra", "navega até",
            "vai para", "dirige-me", "onde está", "guide me to", "take me to"
        )
        private val STOP_KEYWORDS = listOf("para", "cancela", "deixa", "cheguei", "stop", "cancel")

        private val SPEED_UP_KEYWORDS   = listOf("fala mais depressa", "fala mais rápido", "mais depressa", "fala rápido")
        private val SLOW_DOWN_KEYWORDS  = listOf("fala mais devagar", "fala mais lento", "mais devagar", "fala devagar")
        private val NORMAL_SPEED_KEYWORDS = listOf("fala normal", "velocidade normal", "velocidade padrão")

        // OCR is handled via Regex directly below
        private val COLOR_KEYWORDS = listOf(
            "que cor", "de que cor", "qual a cor", "que cores", "qual é a cor"
        )
        private val CURRENCY_KEYWORDS = listOf(
            "que nota", "quanto dinheiro", "que moeda", "valor da nota", "dinheiro é este"
        )

        private val SOS_KEYWORDS = listOf(
            "sos", "emergência", "chama o 112", "chama a polícia",
            "chama ajuda", "preciso de ajuda urgente", "liga o 112", "liga 112"
        )
    }

    private var orModelIndex = 0

    private fun resolveApiKey(): String {
        val buildKey = BuildConfig.OPENROUTER_API_KEY
        if (buildKey.isNotBlank()) return buildKey
        return prefs.getString(PREFS_API_KEY, "") ?: ""
    }

    val hasApiKey get() = resolveApiKey().isNotBlank()

    fun saveApiKey(key: String) {
        prefs.edit().putString(PREFS_API_KEY, key.trim()).apply()
    }

    fun processUserCommand(
        userText: String,
        visibleObjects: List<DetectedObject>,
        bitmap: Bitmap? = null,
        onResponse: (String) -> Unit
    ) {
        if (busy) return

        val lowerText = userText.lowercase().trim()

        // SOS — highest priority, bypass the busy lock
        if (SOS_KEYWORDS.any { lowerText.contains(it) }) {
            onSosTriggered?.invoke()
            onResponse("A ligar para o 112. Mantenha a calma, ajuda está a caminho.")
            return
        }

        // Speech-rate controls
        when {
            SPEED_UP_KEYWORDS.any { lowerText.contains(it) } -> {
                currentSpeechRate = (currentSpeechRate + 0.25f).coerceAtMost(3.0f)
                onSpeechRateChange?.invoke(currentSpeechRate)
                onResponse("A falar mais depressa.")
                return
            }
            SLOW_DOWN_KEYWORDS.any { lowerText.contains(it) } -> {
                currentSpeechRate = (currentSpeechRate - 0.25f).coerceAtLeast(0.5f)
                onSpeechRateChange?.invoke(currentSpeechRate)
                onResponse("A falar mais devagar.")
                return
            }
            NORMAL_SPEED_KEYWORDS.any { lowerText.contains(it) } -> {
                currentSpeechRate = 1.05f
                onSpeechRateChange?.invoke(currentSpeechRate)
                onResponse("Velocidade normal.")
                return
            }
        }

        // Navigation stop
        if (STOP_KEYWORDS.any { lowerText.contains(it) } && navigationTarget != null) {
            navigationTarget = null
            onResponse("Navegação parada.")
            return
        }

        // Navigation target extraction
        NAV_KEYWORDS.firstOrNull { lowerText.contains(it) }
            ?.let { kw -> lowerText.substringAfter(kw).trim().takeIf { it.isNotBlank() } }
            ?.let { navigationTarget = it }

        busy = true

        val isOcr      = Regex("\\b(lê|ler|leia|leitura|decifra|escrito|texto)\\b").containsMatchIn(lowerText)
        val isColor    = COLOR_KEYWORDS.any { lowerText.contains(it) }
        val isCurrency = CURRENCY_KEYWORDS.any { lowerText.contains(it) }
        val sceneDescription = buildSceneDescription(visibleObjects)

        scope.launch {
            try {
                val online = isOnline()
                val apiKey = resolveApiKey()
                var response: String? = null

                // Tier 0 — Offline ML Kit OCR for exact text reading
                if (isOcr && bitmap != null) {
                    try {
                        val image = InputImage.fromBitmap(bitmap, 0)
                        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
                        val result = recognizer.process(image).await()
                        val text = result.text.trim()
                        if (text.isNotEmpty()) {
                            response = "O texto lido é: $text"
                        } else {
                            response = "Não consegui identificar nenhum texto de forma clara. Tente focar melhor ou acender a luz."
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "OCR ML Kit Error: ${e.message}")
                    }
                }

                // Tier 1 — cloud vision with real camera frame
                if (response == null && online && bitmap != null && apiKey.isNotBlank()) {
                    val systemPrompt = when {
                        isOcr      -> buildOcrPrompt()
                        isColor    -> buildColorPrompt()
                        isCurrency -> buildCurrencyPrompt()
                        else       -> buildSystemPrompt(hasRealVision = true)
                    }
                    response = callWithVision(systemPrompt, userText, bitmap, apiKey)
                    if (response != null) {
                        history.add(JSONObject().put("role", "user").put("content", userText))
                        while (history.size > 6) history.removeAt(0)
                    }
                }

                // Tier 2 — text-only with object-detection labels
                if (response == null && online && apiKey.isNotBlank()) {
                    val systemPrompt = buildSystemPrompt(hasRealVision = false)
                    history.add(
                        JSONObject().put("role", "user")
                            .put("content", "Cena (deteção automática): $sceneDescription\n\nUtilizador: $userText")
                    )
                    while (history.size > 6) history.removeAt(0)
                    response = callOpenAICompat(OR_URL, apiKey, OR_MODEL, systemPrompt, history)
                        ?: fallbackOpenRouter(systemPrompt, history, apiKey)
                }

                if (response != null) {
                    history.add(JSONObject().put("role", "assistant").put("content", response))
                    onResponse(response)
                } else {
                    onResponse("Sem resposta da IA. Verifique a sua ligação à internet.")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error: ${e.message}")
                onResponse("Erro de ligação: ${e.message}")
            } finally {
                busy = false
            }
        }
    }

    private fun fallbackOpenRouter(system: String, messages: List<JSONObject>, apiKey: String): String? {
        repeat(OR_FALLBACK_MODELS.size) {
            val model = OR_FALLBACK_MODELS[orModelIndex % OR_FALLBACK_MODELS.size]
            orModelIndex++
            Log.d(TAG, "Trying OR fallback: $model")
            val result = callOpenAICompat(OR_URL, apiKey, model, system, messages)
            if (result != null) return result
        }
        return null
    }

    private fun callOpenAICompat(
        url: String, key: String, model: String,
        system: String, messages: List<JSONObject>
    ): String? {
        val msgs = JSONArray()
        msgs.put(JSONObject().put("role", "system").put("content", system))
        messages.forEach { msgs.put(it) }

        val body = JSONObject().apply {
            put("model", model)
            put("max_tokens", 150)
            put("temperature", 0.3)
            put("messages", msgs)
        }

        val request = Request.Builder()
            .url(url)
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .header("Authorization", "Bearer $key")
            .build()

        return try {
            http.newCall(request).execute().use { response ->
                val bodyStr = response.body?.string() ?: ""
                if (!response.isSuccessful) {
                    Log.w(TAG, "$model failed ${response.code}: ${bodyStr.take(120)}")
                    return null
                }
                JSONObject(bodyStr)
                    .getJSONArray("choices")
                    .getJSONObject(0)
                    .getJSONObject("message")
                    .getString("content")
                    .trim()
            }
        } catch (e: Exception) {
            Log.w(TAG, "$model exception: ${e.message}")
            null
        }
    }

    private fun isOnline(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = cm.activeNetwork ?: return false
        val cap = cm.getNetworkCapabilities(network) ?: return false
        return cap.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
               cap.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    private fun callWithVision(system: String, userText: String, bitmap: Bitmap, apiKey: String): String? {
        val base64 = encodeToBase64(bitmap)

        val msgs = JSONArray()
        msgs.put(JSONObject().put("role", "system").put("content", system))
        history.forEach { msgs.put(it) }

        val contentArr = JSONArray().apply {
            put(JSONObject().apply {
                put("type", "image_url")
                put("image_url", JSONObject().put("url", "data:image/jpeg;base64,$base64"))
            })
            put(JSONObject().apply {
                put("type", "text")
                put("text", userText)
            })
        }
        msgs.put(JSONObject().put("role", "user").put("content", contentArr))

        Log.d(TAG, "Trying vision: $OR_VISION_MODEL")
        callRawMessages(OR_URL, apiKey, OR_VISION_MODEL, msgs)?.let { return it }

        val freeVision = listOf(
            "meta-llama/llama-3.2-11b-vision-instruct:free",
            "qwen/qwen2.5-vl-7b-instruct:free"
        )
        for (model in freeVision) {
            Log.d(TAG, "Trying free vision fallback: $model")
            val result = callRawMessages(OR_URL, apiKey, model, msgs)
            if (result != null) return result
        }
        return null
    }

    private fun callRawMessages(url: String, key: String, model: String, msgs: JSONArray): String? {
        val body = JSONObject().apply {
            put("model", model)
            put("max_tokens", 200)
            put("messages", msgs)
        }
        val request = Request.Builder()
            .url(url)
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .header("Authorization", "Bearer $key")
            .build()
        return try {
            http.newCall(request).execute().use { resp ->
                val bodyStr = resp.body?.string() ?: ""
                if (!resp.isSuccessful) {
                    Log.w(TAG, "$model vision ${resp.code}: ${bodyStr.take(200)}")
                    null
                } else {
                    JSONObject(bodyStr)
                        .getJSONArray("choices").getJSONObject(0)
                        .getJSONObject("message").getString("content").trim()
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "$model vision error: ${e.message}")
            null
        }
    }

    private fun encodeToBase64(bitmap: Bitmap): String {
        val maxW = 1080
        val scaled = if (bitmap.width > maxW) {
            val ratio = maxW.toFloat() / bitmap.width
            Bitmap.createScaledBitmap(bitmap, maxW, (bitmap.height * ratio).toInt(), true)
        } else bitmap
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 75, out)
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    fun navigationTick(visibleObjects: List<DetectedObject>, onGuidance: (String) -> Unit) {
        val target = navigationTarget ?: return
        if (busy) return

        val match = visibleObjects
            .filter { it.name.lowercase().contains(target.lowercase()) }
            .maxByOrNull { it.area }

        if (match == null) {
            onGuidance("$target não visível — vire-se devagar para procurar.")
            return
        }

        val dir      = match.horizontalPosition()
        val vertical = match.verticalPosition()
        val guidance = when {
            match.area > 0.30f -> "$target mesmo à sua frente — estenda a mão com cuidado."
            match.area > 0.12f -> "$target $dir, $vertical e perto — continue a andar."
            else               -> "$target $dir, $vertical — caminhe na sua direção."
        }
        onGuidance(guidance)
    }

    private fun buildSceneDescription(objects: List<DetectedObject>): String {
        if (objects.isEmpty()) return "Nada detetado."
        return objects.joinToString("; ") {
            "${it.name} ${it.horizontalPosition()}, ${it.verticalPosition()}, ${it.distance()}"
        }
    }

    private fun getCurrentLocationStr(): String? {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            return null
        }
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val location = try {
            lm.getLastKnownLocation(LocationManager.GPS_PROVIDER) ?: lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
        } catch (e: Exception) { null }
        
        if (location != null) {
            return try {
                val geocoder = Geocoder(context, Locale("pt", "PT"))
                val addresses = geocoder.getFromLocation(location.latitude, location.longitude, 1)
                if (!addresses.isNullOrEmpty()) {
                    val addr = addresses[0]
                    val lines = (0..addr.maxAddressLineIndex).mapNotNull { addr.getAddressLine(it) }
                    lines.joinToString(", ")
                } else {
                    "Lat: ${location.latitude}, Lng: ${location.longitude}"
                }
            } catch (e: Exception) {
                "Lat: ${location.latitude}, Lng: ${location.longitude}"
            }
        }
        return null
    }

    private fun buildSystemPrompt(hasRealVision: Boolean): String {
        val now = Date()
        val dateFmt = SimpleDateFormat("EEEE, d 'de' MMMM 'de' yyyy", java.util.Locale("pt", "PT"))
        val timeFmt = SimpleDateFormat("HH:mm", java.util.Locale("pt", "PT"))
        val dateStr = dateFmt.format(now)
        val timeStr = timeFmt.format(now)

        val locationStr = getCurrentLocationStr()
        val locationPart = if (locationStr != null) "\nLocalização atual (GPS): $locationStr." else ""

        val navPart = navigationTarget?.let {
            "\nMODO NAVEGAÇÃO ATIVO — destino: \"$it\". Dê orientações direcionais curtas e claras. SEMPRE alerte sobre obstáculos no caminho."
        } ?: ""

        val visionPart = if (hasRealVision) {
            "Tens acesso à imagem real da câmera do telemóvel. Descreve APENAS o que vês realmente na imagem. NUNCA inventes detalhes."
        } else {
            "Tens apenas uma lista de objetos detetados automaticamente. Baseia-te SOMENTE nesses dados."
        }

        return """Você é Lily, um assistente pessoal de IA para uma pessoa com deficiência visual.
Data e hora atual: $dateStr, $timeStr.$locationPart
$visionPart

REGRAS DE RESPOSTA (MUITO IMPORTANTE):
1. Responda SEMPRE de forma muito BÁSICA, DIRETA e CURTA (1 a 2 frases no máximo). Não descreva em detalhe a menos que o utilizador peça especificamente "mais detalhes" ou "descreve em detalhe".
2. Se o utilizador perguntar "o que está em frente", "posso andar" ou "está limpo", deve verificar prioritariamente a presença de obstáculos. Diga CLARAMENTE se o caminho parece livre para andar em segurança ou se deve ter cuidado devido a obstáculos detectados (como carros, buracos, paredes, etc).
3. Se o utilizador pedir para ser guiado ou perguntar onde está, use a Localização atual (GPS) fornecida acima para ajudá-lo e orientá-lo na rua.
4. Se detetar uma PESSOA em frente ou próxima, AVISE SEMPRE o utilizador. Sugira que ele se dirija à pessoa caso precise de ajuda para ser guiado, mas não insista se o utilizador não quiser.
5. NUNCA diga o seu próprio nome ("Lily") nas respostas. Refira-se a si própria apenas na primeira pessoa ou como assistente.
6. Nunca invente informações visuais. Se não tiver certeza, avise.
7. Responda sempre em português. Seja caloroso, mas extremamente conciso.$navPart"""
    }

    private fun buildOcrPrompt(): String =
        """Você é Lily, assistente para pessoa com deficiência visual.
O utilizador quer saber o que está escrito na imagem da câmera.
Leia TODO o texto visível de forma clara e completa, incluindo rótulos, sinais, ecrãs e etiquetas.
Se não houver texto legível, diga "Não vejo texto legível aqui."
Responda em português. Seja direto — liste o texto lido, não descreva a imagem."""

    private fun buildColorPrompt(): String =
        """Você é Lily, assistente para pessoa com deficiência visual.
O utilizador quer saber as cores visíveis na imagem da câmera.
Descreva as cores principais dos objetos mais próximos e relevantes com precisão.
Use termos específicos: "vermelho escuro", "azul claro", "bege", "verde-oliva", etc.
Responda em português. Máximo 2-3 frases."""

    private fun buildCurrencyPrompt(): String =
        """Você é Lily, assistente para pessoa com deficiência visual.
O utilizador quer identificar dinheiro (notas ou moedas).
Esta tarefa exige precisão absoluta. Procure os números impressos e as palavras de moeda.
Identifique APENAS o valor e a moeda visíveis na imagem da forma mais direta possível (ex: "Nota de 10 euros", "Moeda de 50 cêntimos").
Não descreva a imagem.
Se não conseguir ver claramente, diga "Não consigo identificar o dinheiro com precisão. Tente focar melhor ou acender a luz."."""

    fun clearHistory() { history.clear() }
    fun release() { busy = false }
}
