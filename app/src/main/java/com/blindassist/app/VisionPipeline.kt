package com.blindassist.app

import android.content.Context
import android.util.Log
import android.util.Size
import android.view.Surface
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetectorResult
import java.util.concurrent.Executors

class VisionPipeline(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val previewView: PreviewView,
    private val onObjectsDetected: (List<DetectedObject>) -> Unit
) {
    private var objectDetector: ObjectDetector? = null
    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private var lastCallMs = 0L
    private val CALL_INTERVAL_MS = 800L  // fast updates for navigation

    companion object {
        private const val TAG = "VisionPipeline"
    }

    // Snapshot of latest detections, always fresh
    var latestObjects: List<DetectedObject> = emptyList()
        private set

    // Latest camera frame for vision API calls
    @Volatile
    var latestBitmap: android.graphics.Bitmap? = null
        private set

    var cameraControl: androidx.camera.core.CameraControl? = null
        private set

    fun start() {
        setupDetector()
        setupCamera()
    }

    private fun setupDetector() {
        try {
            val baseOptions = BaseOptions.builder()
                .setModelAssetPath("efficientdet_lite0.tflite")
                .build()

            val options = ObjectDetector.ObjectDetectorOptions.builder()
                .setBaseOptions(baseOptions)
                .setScoreThreshold(0.45f)
                .setMaxResults(8)
                .setRunningMode(RunningMode.LIVE_STREAM)
                .setResultListener { result: ObjectDetectorResult, image ->
                    handleDetectionResult(result, image.width.toFloat(), image.height.toFloat())
                }
                .setErrorListener { error ->
                    Log.e(TAG, "Detection error: ${error.message}")
                }
                .build()

            objectDetector = ObjectDetector.createFromOptions(context, options)
        } catch (e: Exception) {
            Log.e(TAG, "Detector setup failed: ${e.message}")
        }
    }

    private fun handleDetectionResult(result: ObjectDetectorResult, frameW: Float, frameH: Float) {
        val objects = result.detections().mapNotNull { detection ->
            val cat = detection.categories().firstOrNull() ?: return@mapNotNull null
            val box = detection.boundingBox()
            DetectedObject(
                name       = cat.categoryName(),
                confidence = cat.score(),
                centerX    = (box.left + box.right) / 2f / frameW,
                centerY    = (box.top  + box.bottom) / 2f / frameH,
                width      = box.width()  / frameW,
                height     = box.height() / frameH
            )
        }.filter { it.name.isNotBlank() }

        latestObjects = objects

        val now = System.currentTimeMillis()
        if (objects.isNotEmpty() && now - lastCallMs >= CALL_INTERVAL_MS) {
            lastCallMs = now
            onObjectsDetected(objects)
        }
    }

    private fun setupCamera() {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(context)
        cameraProviderFuture.addListener({
            try {
                val cameraProvider = cameraProviderFuture.get()

                // Use display rotation so preview and analysis frames are both portrait-aligned
                val rotation = previewView.display?.rotation ?: Surface.ROTATION_0

                val preview = Preview.Builder()
                    .setTargetRotation(rotation)
                    .setTargetResolution(Size(1080, 1920))
                    .build()
                    .also { it.setSurfaceProvider(previewView.surfaceProvider) }

                val imageAnalysis = ImageAnalysis.Builder()
                    .setTargetRotation(rotation)
                    .setTargetResolution(Size(1080, 1920))
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .build()
                    .also { it.setAnalyzer(analysisExecutor) { proxy -> processFrame(proxy) } }

                cameraProvider.unbindAll()
                val camera = cameraProvider.bindToLifecycle(
                    lifecycleOwner,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    imageAnalysis
                )
                this.cameraControl = camera.cameraControl
                // Zoom out to the widest field of view available
                camera.cameraControl.setLinearZoom(0f)
            } catch (e: Exception) {
                Log.e(TAG, "Camera bind failed: ${e.message}")
            }
        }, ContextCompat.getMainExecutor(context))
    }

    private fun processFrame(imageProxy: ImageProxy) {
        try {
            val bitmap = imageProxy.toBitmap()
            latestBitmap = bitmap
            val mpImage = BitmapImageBuilder(bitmap).build()
            objectDetector?.detectAsync(mpImage, imageProxy.imageInfo.timestamp)
        } catch (e: Exception) {
            Log.e(TAG, "Frame error: ${e.message}")
        } finally {
            imageProxy.close()
        }
    }

    fun stop() {
        analysisExecutor.shutdown()
        objectDetector?.close()
    }
}
