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
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.Gravity
import android.view.KeyEvent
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
                closeScannerWithAnnouncement()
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

        // Звуковой сигнал запуска приложения сразу при старте
        playStartBeep()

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
            if (!isClosing) {
                speak("Наведите на купюру")
            }
        }
    }

    private fun playStartBeep() {
        try {
            val toneGen = ToneGenerator(AudioManager.STREAM_ACCESSIBILITY, 100)
            toneGen.startTone(ToneGenerator.TONE_PROP_BEEP2, 220)
        } catch (_: Exception) {}
    }

    // Страховка на случай, если камера запущена из MainActivity без AccessibilityService
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN) {
            return super.dispatchKeyEvent(event)
        }
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 && !isClosing) {
            KeyAccessibilityService.instance?.notifyScannerClosed()
            closeScannerWithAnnouncement()
            return true
        }
        return super.dispatchKeyEvent(event)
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

            val cleanLabel = prediction.label.trim().lowercase()
            val confPercent = (prediction.confidence * 100).toInt()
            runOnUiThread {
                if (!isClosing) {
                    statusText.text = "$cleanLabel: $confPercent%"
                }
            }

            if (cleanLabel == "background" && prediction.confidence >= 0.55f) {
                lastSpokenLabel = null
                stableFrameCount = 0
            }

            val phrase = formatRussianNominal(cleanLabel)
            if (phrase != null && prediction.confidence >= CONFIDENCE_THRESHOLD) {
                if (cleanLabel == lastCandidateLabel) {
                    stableFrameCount++
                } else {
                    lastCandidateLabel = cleanLabel
                    stableFrameCount = 1
                }

                if (stableFrameCount >= REQUIRED_STABLE_FRAMES && cleanLabel != lastSpokenLabel) {
                    lastSpokenLabel = cleanLabel
                    stableFrameCount = 0
                    cycleStartTime = now
                    pauseAnalysisUntil = now + COOLDOWN_AFTER_SPEAK_MS

                    runOnUiThread {
                        if (!isClosing) {
                            statusText.text = "Озвучено: $phrase"
                            speak(phrase)
                        }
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
                    if (!isClosing) {
                        statusText.text = "Номинал не распознан (жду следующую...)"
                        speak("Номинал не распознан")
                    }
                }
            }
        } catch (e: Throwable) {
            runOnUiThread {
                if (!isClosing) {
                    statusText.text = "Сбой кадра: ${e.javaClass.simpleName}: ${e.message}"
                }
            }
        } finally {
            imageProxy.close()
        }
    }

    private fun rotateBitmap(source: Bitmap, angle: Int): Bitmap {
        val matrix = Matrix().apply { postRotate(angle.toFloat()) }
        return Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
    }

    private fun formatRussianNominal(rawLabel: String): String? {
        val clean = rawLabel.trim().lowercase()
        if (clean.contains("background") || clean.contains("none") || clean.contains("empty")) {
            return null
        }

        // Извлекаем номинал даже если в labels.txt есть пробелы, \r или опечатка bancnote_
        val withoutPrefix = clean
            .removePrefix("banknote_")
            .removePrefix("bancnote_")
            .trim()
        val nominal = Regex("^(\\d+)").find(withoutPrefix)?.groupValues?.get(1)

        return when (nominal) {
            "5" -> "Купюра пять рублей"
            "10" -> "Купюра десять рублей"
            "50" -> "Купюра пятьдесят рублей"
            "100" -> "Купюра сто рублей"
            "200" -> "Купюра двести рублей"
            "500" -> "Купюра пятьсот рублей"
            "1000" -> "Купюра одна тысяча рублей"
            "2000" -> "Купюра две тысячи рублей"
            "5000" -> "Купюра пять тысяч рублей"
            else -> null
        }
    }

    private fun speak(text: String) {
        if (ttsReady && !isClosing) {
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "NOMINAL_UTTERANCE")
        }
    }

    private fun closeScannerWithAnnouncement() {
        if (isClosing) return
        isClosing = true

        try {
            camera?.cameraControl?.enableTorch(false)
        } catch (_: Exception) {}

        statusText.text = "Приложение закрыто"

        var finished = false
        val finishAction = {
            if (!finished) {
                finished = true
                runOnUiThread { finish() }
            }
        }

        if (ttsReady && tts != null) {
            val exitId = "EXIT_UTTERANCE"
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) {
                    if (utteranceId == exitId) finishAction()
                }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    if (utteranceId == exitId) finishAction()
                }
            })
            tts?.speak("Приложение закрыто", TextToSpeech.QUEUE_FLUSH, null, exitId)
            Handler(Looper.getMainLooper()).postDelayed({ finishAction() }, 2200L)
        } else {
            Handler(Looper.getMainLooper()).postDelayed({ finishAction() }, 300L)
        }
    }

    override fun onDestroy() {
        KeyAccessibilityService.instance?.notifyScannerClosed()
        try { unregisterReceiver(stopReceiver) } catch (_: Exception) {}
        try { camera?.cameraControl?.enableTorch(false) } catch (_: Exception) {}
        cameraExecutor.shutdown()
        classifier.close()
        tts?.stop()
        tts?.shutdown()
        super.onDestroy()
    }
}
