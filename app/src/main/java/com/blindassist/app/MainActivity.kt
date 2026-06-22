package com.blindassist.app

import android.Manifest
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.view.PreviewView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.content.Context

class MainActivity : AppCompatActivity(), SensorEventListener {

    private lateinit var rootLayout: View
    private lateinit var previewView: PreviewView
    private lateinit var statusText: TextView
    private lateinit var holdHint: TextView
    private lateinit var statusDot: View
    private lateinit var rippleOverlay: FrameLayout
    private lateinit var ring1: View
    private lateinit var ring2: View
    private lateinit var ring3: View
    private lateinit var navBanner: TextView
    private lateinit var setupPanel: LinearLayout
    private lateinit var apiKeyInput: EditText
    private lateinit var saveKeyButton: Button
    private lateinit var audioGuide: AudioGuide
    private lateinit var speechManager: SpeechManager
    private lateinit var gemmaController: GemmaController
    private var visionPipeline: VisionPipeline? = null
    private var vibrator: Vibrator? = null

    private var sensorManager: SensorManager? = null
    private var lightSensor: Sensor? = null
    private var isTorchEnabledAuto = false

    private var rippleAnimator: AnimatorSet? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    // ── Adaptive navigation tick ──────────────────────────────────────────
    private val navHandler = Handler(Looper.getMainLooper())
    private val navRunnable = object : Runnable {
        override fun run() {
            val objects = visionPipeline?.latestObjects ?: emptyList()
            gemmaController.navigationTick(objects) { guidance ->
                runOnUiThread { showResponse(guidance) }
                audioGuide.speak(guidance)
            }
            val target = gemmaController.navigationTarget ?: return
            val closeMatch = objects
                .filter { it.name.lowercase().contains(target.lowercase()) }
                .maxByOrNull { it.area }
            val nextDelayMs = if (closeMatch != null && closeMatch.area > 0.15f) 1000L else 3000L
            navHandler.postDelayed(this, nextDelayMs)
        }
    }

    companion object {
        private const val CAMERA_PERMISSION_CODE  = 100
        private const val STORAGE_PERMISSION_CODE = 101
        private const val HINT_WAKE  = "DIGA \"LILY\" PARA ATIVAR"
        private const val HINT_SPEAK = "FALE AGORA"
        // Delay between TTS finishing "Sim?" and STT starting — lets audio clear
        private const val STT_START_DELAY_MS = 500L
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)

        rootLayout    = findViewById(R.id.rootLayout)
        previewView   = findViewById(R.id.previewView)
        statusText    = findViewById(R.id.statusText)
        holdHint      = findViewById(R.id.holdHint)
        statusDot     = findViewById(R.id.statusDot)
        rippleOverlay = findViewById(R.id.rippleOverlay)
        ring1         = findViewById(R.id.ring1)
        ring2         = findViewById(R.id.ring2)
        ring3         = findViewById(R.id.ring3)
        navBanner     = findViewById(R.id.navBanner)
        setupPanel    = findViewById(R.id.setupPanel)
        apiKeyInput   = findViewById(R.id.apiKeyInput)
        saveKeyButton = findViewById(R.id.saveKeyButton)

        vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (getSystemService(VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(VIBRATOR_SERVICE) as Vibrator
        }

        audioGuide      = AudioGuide(this)
        speechManager   = SpeechManager(this)
        gemmaController = GemmaController(this)

        speechManager.isAudioPlaying = { audioGuide.isSpeaking() }

        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        lightSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_LIGHT)

        // Single tap anywhere stops TTS immediately and starts listening
        rootLayout.setOnClickListener {
            if (audioGuide.isSpeaking()) audioGuide.stop()
            runOnUiThread {
                showRipple()
                setStatus("A ouvir…")
                holdHint.text = HINT_SPEAK
            }
            audioGuide.stop()
            audioGuide.playEarcon()
            speechManager.startListening()
        }

        saveKeyButton.setOnClickListener {
            val key = apiKeyInput.text.toString().trim()
            if (key.isNotBlank()) gemmaController.saveApiKey(key)
            setupPanel.visibility = View.GONE
            startApp()
        }

        gemmaController.onSpeechRateChange = { rate -> audioGuide.setSpeechRate(rate) }

        gemmaController.onSosTriggered = {
            vibrateHazard()
            runOnUiThread { launchSos() }
        }

        speechManager.onMessage = { msg ->
            runOnUiThread { setStatus(msg) }
            audioGuide.speak(msg, flush = false)
        }

        requestPermissionsAndStart()
    }

    // ── Volume-down stops TTS ─────────────────────────────────────────────

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            audioGuide.stop()
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE || keyCode == KeyEvent.KEYCODE_HEADSETHOOK) {
            if (event?.repeatCount == 0) {
                runOnUiThread {
                    showRipple()
                    setStatus("A ouvir…")
                    holdHint.text = HINT_SPEAK
                }
                audioGuide.stop()
                audioGuide.playEarcon()
                speechManager.startListening()
            }
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onResume() {
        super.onResume()
        lightSensor?.let { sensorManager?.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL) }
    }

    override fun onPause() {
        super.onPause()
        sensorManager?.unregisterListener(this)
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (event?.sensor?.type == Sensor.TYPE_LIGHT) {
            val lux = event.values[0]
            if (lux < 3.0f && !isTorchEnabledAuto) {
                isTorchEnabledAuto = true
                visionPipeline?.cameraControl?.enableTorch(true)
                if (visionPipeline != null) {
                    audioGuide.speak("Ambiente escuro detetado, a ligar a lanterna.", flush = false)
                }
            } else if (lux > 100.0f && isTorchEnabledAuto) {
                isTorchEnabledAuto = false
                visionPipeline?.cameraControl?.enableTorch(false)
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    // ── Haptic (only for SOS) ─────────────────────────────────────────────

    private fun vibrateHazard() {
        val v = vibrator ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            v.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 250, 100, 250, 100, 400), -1))
        } else {
            @Suppress("DEPRECATION")
            v.vibrate(longArrayOf(0, 250, 100, 250, 100, 400), -1)
        }
    }

    // ── SOS ───────────────────────────────────────────────────────────────

    private fun launchSos() {
        vibrateHazard()
        startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:112")))
    }

    // ── Ripple animation ──────────────────────────────────────────────────

    private fun showRipple() {
        rippleOverlay.alpha = 1f
        rippleOverlay.visibility = View.VISIBLE
        rippleAnimator?.cancel()

        fun ringAnim(ring: View, delay: Long): AnimatorSet {
            ring.scaleX = 1f; ring.scaleY = 1f; ring.alpha = 0f
            val scaleX = ObjectAnimator.ofFloat(ring, "scaleX", 1f, 3.2f)
            val scaleY = ObjectAnimator.ofFloat(ring, "scaleY", 1f, 3.2f)
            val alpha  = ObjectAnimator.ofFloat(ring, "alpha", 0.6f, 0f)
            return AnimatorSet().apply {
                playTogether(scaleX, scaleY, alpha)
                duration = 1400
                startDelay = delay
                interpolator = AccelerateDecelerateInterpolator()
            }
        }

        val set = AnimatorSet()
        set.playTogether(ringAnim(ring1, 0), ringAnim(ring2, 420), ringAnim(ring3, 840))
        set.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(a: Animator) {
                if (rippleOverlay.visibility == View.VISIBLE) {
                    ring1.scaleX = 1f; ring1.scaleY = 1f; ring1.alpha = 0f
                    ring2.scaleX = 1f; ring2.scaleY = 1f; ring2.alpha = 0f
                    ring3.scaleX = 1f; ring3.scaleY = 1f; ring3.alpha = 0f
                    set.start()
                }
            }
        })
        rippleAnimator = set
        set.start()
    }

    private fun hideRipple() {
        rippleAnimator?.cancel()
        rippleAnimator = null
        rippleOverlay.animate().alpha(0f).setDuration(250).withEndAction {
            rippleOverlay.visibility = View.INVISIBLE
            rippleOverlay.alpha = 1f
            ring1.alpha = 0f; ring2.alpha = 0f; ring3.alpha = 0f
        }.start()
    }

    // ── Permissions ───────────────────────────────────────────────────────

    private fun requestPermissionsAndStart() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()) {
            try {
                startActivityForResult(
                    Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:$packageName")), STORAGE_PERMISSION_CODE)
            } catch (e: Exception) { requestCameraOrStart() }
            return
        }
        requestCameraOrStart()
    }

    private fun requestCameraOrStart() {
        val needed = mutableListOf<String>()
        if (!hasPerm(Manifest.permission.CAMERA))       needed += Manifest.permission.CAMERA
        if (!hasPerm(Manifest.permission.RECORD_AUDIO)) needed += Manifest.permission.RECORD_AUDIO
        if (!hasPerm(Manifest.permission.ACCESS_FINE_LOCATION)) needed += Manifest.permission.ACCESS_FINE_LOCATION
        if (!hasPerm(Manifest.permission.ACCESS_COARSE_LOCATION)) needed += Manifest.permission.ACCESS_COARSE_LOCATION
        
        if (needed.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, needed.toTypedArray(), CAMERA_PERMISSION_CODE)
        } else {
            initializeApp()
        }
    }

    private fun hasPerm(p: String) =
        ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == STORAGE_PERMISSION_CODE) requestCameraOrStart()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        
        // Check core permissions (camera and audio are strictly required, location is optional but good)
        val camIdx = permissions.indexOf(Manifest.permission.CAMERA)
        val audIdx = permissions.indexOf(Manifest.permission.RECORD_AUDIO)
        
        val camGranted = camIdx == -1 || grantResults[camIdx] == PackageManager.PERMISSION_GRANTED
        val audGranted = audIdx == -1 || grantResults[audIdx] == PackageManager.PERMISSION_GRANTED

        if (camGranted && audGranted) {
            initializeApp()
        } else {
            setDot(false)
            setStatus("Permissões de câmera e microfone são obrigatórias.")
        }
    }

    // ── App start ─────────────────────────────────────────────────────────

    private fun initializeApp() {
        if (!gemmaController.hasApiKey) {
            setupPanel.visibility = View.VISIBLE
            setStatus("Configure a sua chave de API.")
        } else {
            startApp()
        }
    }

    private fun startApp() {
        setupPanel.visibility = View.GONE
        setDot(true)
        setStatus("Diga \"Lily\" para ativar.")
        holdHint.text = HINT_WAKE

        speechManager.init(
            onStateChange = { state ->
                runOnUiThread {
                    when (state) {
                        SpeechManager.State.WAKE_WORD_LISTENING -> holdHint.text = HINT_WAKE
                        SpeechManager.State.LISTENING           -> {}
                        SpeechManager.State.PROCESSING          -> setStatus("A processar…")
                        SpeechManager.State.IDLE                -> holdHint.text = HINT_WAKE
                        SpeechManager.State.ERROR -> {
                            setStatus("Não ouvi nada. Diga \"Lily\" para tentar novamente.")
                            holdHint.text = HINT_WAKE
                            hideRipple()
                            speechManager.returnToWakeWordMode()
                        }
                    }
                }
            },
            onResult = { text ->
                runOnUiThread { setStatus("Você: $text\nA pensar…") }
                val objects = visionPipeline?.latestObjects ?: emptyList()
                val frame   = visionPipeline?.latestBitmap
                gemmaController.processUserCommand(text, objects, frame) { response ->
                    runOnUiThread {
                        showResponse(response)
                        updateNavBanner()
                        hideRipple()
                        holdHint.text = HINT_WAKE
                    }
                    speechManager.returnToWakeWordMode()
                    val safeResponse = response.replace(Regex("(?i)\\blily\\b"), "assistente")
                    audioGuide.speak(safeResponse, onDone = {
                        runOnUiThread { setStatus("Diga \"Lily\" para ativar.") }
                    })
                    if (gemmaController.navigationTarget != null) {
                        navHandler.removeCallbacks(navRunnable)
                        navHandler.postDelayed(navRunnable, 2000)
                    } else {
                        navHandler.removeCallbacks(navRunnable)
                    }
                }
            }
        )

        speechManager.startWakeWordListening {
            runOnUiThread {
                showRipple()
                setStatus("A ouvir…")
                holdHint.text = HINT_SPEAK
            }
            audioGuide.stop()
            audioGuide.playEarcon()
            speechManager.startListening()
        }

        audioGuide.speak("Pronto. Diga Lily para ativar o assistente.")

        visionPipeline = VisionPipeline(
            context = this, lifecycleOwner = this, previewView = previewView,
            onObjectsDetected = {}
        )
        visionPipeline?.start()
    }

    // ── UI helpers ────────────────────────────────────────────────────────

    private fun showResponse(text: String) {
        statusText.alpha = 0f
        statusText.text = text
        statusText.animate().alpha(1f).setDuration(300)
            .setInterpolator(OvershootInterpolator(0.6f)).start()
    }

    private fun updateNavBanner() {
        val target = gemmaController.navigationTarget
        navBanner.text       = if (target != null) "A navegar para: $target  •  Diga \"para\" para parar" else ""
        navBanner.visibility = if (target != null) View.VISIBLE else View.GONE
    }

    private fun setStatus(msg: String) { statusText.text = msg }
    private fun setDot(active: Boolean) {
        statusDot.setBackgroundResource(if (active) R.drawable.dot_green else R.drawable.dot_red)
    }

    override fun onDestroy() {
        super.onDestroy()
        navHandler.removeCallbacks(navRunnable)
        mainHandler.removeCallbacksAndMessages(null)
        rippleAnimator?.cancel()
        visionPipeline?.stop()
        speechManager.release()
        gemmaController.release()
        audioGuide.release()
    }
}
