package com.qin.rubscanner

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.speech.tts.TextToSpeech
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
        private const val CONFIDENCE_THRESHOLD = 0.82f
        private const val REQUIRED_STABLE_FRAMES = 3
        private const val RECOGNITION_TIMEOUT_MS = 4500L
    }

    private lateinit var previewView: PreviewView
    private lateinit var cameraExecutor: ExecutorService
    private lateinit var classifier: MoneyClassifier
    private var tts: TextToSpeech? = null
    private var camera: Camera? = null

    private var ttsReady = false
    private var resultSpoken = false
    private var lastCandidateLabel: String? = null
    private var stableFrameCount = 0
    private var scanStartTime = 0L

    private val stopReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ACTION_STOP_SCANNER) {
                if (!resultSpoken) {
                    resultSpoken = true
                    speak("Номинал не распознан")
                }
                finishWithDelay()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        previewView = PreviewView(this)
        setContentView(previewView)

        val filter = IntentFilter(ACTION_STOP_SCANNER)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(stopReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(stopReceiver, filter)
        }

        cameraExecutor = Executors.newSingleThreadExecutor()
        classifier = MoneyClassifier(this)
        tts = TextToSpeech(this, this)

        startCamera()
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.language = Locale("ru", "RU")
            ttsReady = true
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
            val cameraProvider = cameraProviderFuture.get()
            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(previewView.surfaceProvider)
            }

            val imageAnalyzer = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .build()
                .also {
                    it.setAnalyzer(cameraExecutor) { imageProxy ->
                        processFrame(imageProxy)
                    }
                }

            try {
                cameraProvider.unbindAll()
                camera = cameraProvider.bindToLifecycle(
                    this,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    imageAnalyzer
                )
                camera?.cameraControl?.enableTorch(true)

                scanStartTime = System.currentTimeMillis()
                playReadyBeep()
            } catch (_: Exception) {
                speak("Ошибка камеры")
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun processFrame(imageProxy: ImageProxy) {
        if (resultSpoken) {
            imageProxy.close()
            return
        }

        val elapsed = System.currentTimeMillis() - scanStartTime
        if (elapsed > RECOGNITION_TIMEOUT_MS) {
            resultSpoken = true
            runOnUiThread { speak("Номинал не распознан") }
            imageProxy.close()
            return
        }

        val bitmap = imageProxy.toBitmap()
        val prediction = classifier.classify(bitmap)
        imageProxy.close()

        if (prediction != null && prediction.label != "background" && prediction.confidence >= CONFIDENCE_THRESHOLD) {
            if (prediction.label == lastCandidateLabel) {
                stableFrameCount++
            } else {
                lastCandidateLabel = prediction.label
                stableFrameCount = 1
            }

            if (stableFrameCount >= REQUIRED_STABLE_FRAMES) {
                resultSpoken = true
                val spokenPhrase = formatRussianNominal(prediction.label)
                runOnUiThread { speak(spokenPhrase) }
            }
        } else {
            stableFrameCount = 0
        }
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
        previewView.postDelayed({ finish() }, 1200)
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
