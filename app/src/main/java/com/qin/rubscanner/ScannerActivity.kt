package com.qin.rubscanner

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class ScannerActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    companion object {
        const val ACTION_STOP_SCANNER = "com.qin.rubscanner.STOP_SCANNER"
        private const val CONFIDENCE_THRESHOLD = 0.62f
        private const val REQUIRED_STABLE_FRAMES = 3
        private const val CYCLE_TIMEOUT_MS = 5000L
        private const val COOLDOWN_AFTER_SPEAK_MS = 2300L
    }

    private lateinit var previewView: PreviewView
    private lateinit var statusText: TextView
    private lateinit var cameraExecutor: ExecutorService
    private lateinit var classifier: MoneyClassifier
    private var tts: TextToSpeech? = null
    private var camera: Camera? = null

    private var ttsReady = false
    private var isClosing = false
    private var pauseAnalysisUntil = 0L

    private var lastCandidateLabel: String? = null
    private var stableFrameCount = 0
    private var lastSpokenLabel: String? = null
    private var cycleStartTime = 0L

    private val stopReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ACTION_STOP_SCANNER) {
                isClosing = true
                finishWithDelay()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = FrameLayout(this)
        previewView = PreviewView(this)
        statusText = TextView(this).apply {
            setTextColor(Color.YELLOW)
            setBackgroundColor(0x99000000.toInt())
            textSize = 16f
            setPadding(24, 16, 24, 16)
            text = "Загрузка модели..."
        }

        val params = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.BOTTOM
        }

        root.addView(previewView)
        root.addView(statusText, params)
        setContentView(root)

        val filter = IntentFilter(ACTION_STOP_SCANNER)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(stopReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(stopReceiver, filter)
        }

        cameraExecutor = Executors.newSingleThreadExecutor()
        classifier = MoneyClassifier(this)
        statusText.text = if (classifier.isReady()) {
            "Наведите на купюру..."
        } else {
            "Ошибка модели: ${classifier.initError ?: "не загружена"}"
        }
        tts = TextToSpeech(this, this)

        startCamera()
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.language = Locale("ru", "RU")
            ttsReady = true
            speak("Наведите на купюру")
        }
    }

    private fun playReadyBeep() {
        try {
            val toneGen = ToneGenerator(AudioManager.STREAM_ACCESSIBILITY, 100)
            toneGen.startTone(ToneGenerator.TONE_PROP_BEEP, 180)
        } catch (_: Exception) {}
    }

    private fun startCamera() {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
        cameraProviderFuture.addListener({
            try {
                val cameraProvider = cameraProviderFuture.get()
                val preview = Preview.Builder().build().also {
                    it.setSurfaceProvider(previewView.surfaceProvider)
                }

                val imageAnalyzer = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                    .also {
                        it.setAnalyzer(cameraExecutor) { imageProxy ->
                            processFrame(imageProxy)
                        }
                    }

                cameraProvider.unbindAll()
                camera = cameraProvider.bindToLifecycle(
                    this,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    imageAnalyzer
                )
                camera?.cameraControl?.enableTorch(true)

                cycleStartTime = System.currentTimeMillis()
                playReadyBeep()
            } catch (e: Exception) {
                statusText.text = "Ошибка камеры: ${e.message}"
                speak("Ошибка камеры")
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun processFrame(imageProxy: ImageProxy) {
        try {
            if (isClosing) return

            val now = System.currentTimeMillis()
            if (now < pauseAnalysisUntil) return

            val rotation = imageProxy.imageInfo.rotationDegrees
            val rawBitmap = imageProxy.toBitmap()

            val bitmap = if (rotation != 0) rotateBitmap(rawBitmap, rotation) else rawBitmap
            val prediction = classifier.classify(bitmap)

            if (prediction == null) {
                runOnUiThread {
                    statusText.text = classifier.initError ?: "Ошибка инференса модели"
                }
                return
            }

            val confPercent = (prediction.confidence * 100).toInt()
            runOnUiThread {
                statusText.text = "${prediction.label}: $confPercent%"
            }

            if (prediction.label == "background" && prediction.confidence >= 0.55f) {
                lastSpokenLabel = null
                stableFrameCount = 0
            }

            if (prediction.label != "background" && prediction.confidence >= CONFIDENCE_THRESHOLD) {
                if (prediction.label == lastCandidateLabel) {
                    stableFrameCount++
                } else {
                    lastCandidateLabel = prediction.label
                    stableFrameCount = 1
                }

                if (stableFrameCount >= REQUIRED_STABLE_FRAMES && prediction.label != lastSpokenLabel) {
                    val phrase = formatRussianNominal(prediction.label)
                    lastSpokenLabel = prediction.label
                    stableFrameCount = 0
                    cycleStartTime = now
                    pauseAnalysisUntil = now + COOLDOWN_AFTER_SPEAK_MS

                    runOnUiThread {
                        statusText.text = "Озвучено: $phrase"
                        speak(phrase)
                    }
                    return
                }
            } else {
                stableFrameCount = 0
            }

            if (now - cycleStartTime > CYCLE_TIMEOUT_MS) {
                cycleStartTime = now
                pauseAnalysisUntil = now + COOLDOWN_AFTER_SPEAK_MS
                lastCandidateLabel = null
                stableFrameCount = 0

                runOnUiThread {
                    statusText.text = "Номинал не распознан (жду следующую...)"
                    speak("Номинал не распознан")
                }
            }
        } catch (e: Throwable) {
            runOnUiThread {
                statusText.text = "Сбой кадра: ${e.javaClass.simpleName}: ${e.message}"
            }
        } finally {
            imageProxy.close()
        }
    }

    private fun rotateBitmap(source: Bitmap, angle: Int): Bitmap {
        val matrix = Matrix().apply { postRotate(angle.toFloat()) }
        return Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
    }

    private fun formatRussianNominal(label: String): String {
        return when (label) {
            "banknote_5" -> "Купюра пять рублей"
            "banknote_10" -> "Купюра десять рублей"
            "banknote_50" -> "Купюра пятьдесят рублей"
            "banknote_100" -> "Купюра сто рублей"
            "banknote_200" -> "Купюра двести рублей"
            "banknote_500" -> "Купюра пятьсот рублей"
            "banknote_1000" -> "Купюра одна тысяча рублей"
            "banknote_2000" -> "Купюра две тысячи рублей"
            "banknote_5000" -> "Купюра пять тысяч рублей"
            else -> "Номинал не распознан"
        }
    }

    private fun speak(text: String) {
        if (ttsReady) {
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "NOMINAL_UTTERANCE")
        }
    }

    private fun finishWithDelay() {
        camera?.cameraControl?.enableTorch(false)
        previewView.postDelayed({ finish() }, 300)
    }

    override fun onDestroy() {
        try { unregisterReceiver(stopReceiver) } catch (_: Exception) {}
        camera?.cameraControl?.enableTorch(false)
        cameraExecutor.shutdown()
        classifier.close()
        tts?.stop()
        tts?.shutdown()
        super.onDestroy()
    }
}
