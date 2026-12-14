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
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class ScannerActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    companion object {
        const val ACTION_STOP_SCANNER = "com.qin.rubscanner.STOP_SCANNER"
        const val ACTION_TRIGGER_SCAN = "com.qin.rubscanner.TRIGGER_SCAN"
        const val TAG_DIAG = "BANKNOTE_DIAG"
        private const val CONFIDENCE_THRESHOLD = 0.62f
        private const val REQUIRED_STABLE_FRAMES = 3
        private const val CYCLE_TIMEOUT_MS = 5000L
        private const val DIAG_THROTTLE_MS = 500L
    }

    private lateinit var previewView: PreviewView
    private lateinit var statusText: TextView
    private lateinit var cameraExecutor: ExecutorService
    private lateinit var classifier: MoneyClassifier
    private var tts: TextToSpeech? = null
    private var camera: Camera? = null

    private var ttsReady = false
    private var isClosing = false
    private var initialAnnouncementDone = false

    @Volatile
    private var isScanningCycleActive = false

    private var lastCandidateLabel: String? = null
    private var stableFrameCount = 0
    private var cycleStartTime = 0L
    private var cycleNumber = 0

    // Диагностика
    private var lastDiagLogTime = 0L
    private var lastLoggedTop1: String? = null
    private var diagCsvFile: File? = null
    private val diagCsvHeaderWritten = AtomicBoolean(false)

    private val commandReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_STOP_SCANNER -> closeScannerWithAnnouncement()
                ACTION_TRIGGER_SCAN -> startNewScanCycle(withBeep = true)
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

        val filter = IntentFilter().apply {
            addAction(ACTION_STOP_SCANNER)
            addAction(ACTION_TRIGGER_SCAN)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(commandReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(commandReceiver, filter)
        }

        cameraExecutor = Executors.newSingleThreadExecutor()
        classifier = MoneyClassifier(this)
        tts = TextToSpeech(this, this)

        initDiagCsv()

        // Запускаем камеру в режиме ожидания без старта цикла распознавания
        isScanningCycleActive = false
        statusText.text = if (classifier.isReady()) {
            "Ожидание: нажмите ОК для сканирования"
        } else {
            "Ошибка модели: ${classifier.initError ?: "не загружена"}"
        }

        startCamera()
    }

    private fun initDiagCsv() {
        try {
            val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (!downloadsDir.exists()) downloadsDir.mkdirs()
            val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val file = File(downloadsDir, "banknote_diag_$timestamp.csv")
            if (!file.exists()) {
                file.createNewFile()
                file.appendText("ts,cycle,top1,top1_conf,top2,top2_conf,top3,top3_conf,stable,decision,inference_ms\n")
            }
            diagCsvFile = file
            diagCsvHeaderWritten.set(true)
        } catch (e: Exception) {
            Log.w(TAG_DIAG, "Не удалось создать CSV для диагностики: ${e.message}")
        }
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.language = Locale("ru", "RU")
            ttsReady = true
            if (!initialAnnouncementDone && !isScanningCycleActive && !isClosing) {
                initialAnnouncementDone = true
                speak("Сканер готов")
            }
        }
    }

    private fun playBeep(toneType: Int = ToneGenerator.TONE_PROP_BEEP2, durationMs: Int = 200) {
        try {
            val toneGen = ToneGenerator(AudioManager.STREAM_ACCESSIBILITY, 100)
            toneGen.startTone(toneType, durationMs)
        } catch (_: Exception) {}
    }

    private fun startNewScanCycle(withBeep: Boolean) {
        if (isClosing) return

        cycleNumber++
        lastCandidateLabel = null
        stableFrameCount = 0
        lastLoggedTop1 = null
        cycleStartTime = System.currentTimeMillis()
        isScanningCycleActive = true

        triggerCenterMetering()

        Log.d(TAG_DIAG, "=== CYCLE #$cycleNumber STARTED ===")

        if (withBeep) {
            playBeep(ToneGenerator.TONE_PROP_BEEP2, 200)
        }

        statusText.text = if (classifier.isReady()) {
            "Цикл #$cycleNumber: сканирую..."
        } else {
            "Ошибка модели: ${classifier.initError ?: "не загружена"}"
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN) {
            return super.dispatchKeyEvent(event)
        }

        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 && !isClosing) {
            val isCenterKey = code == KeyEvent.KEYCODE_DPAD_CENTER ||
                    code == KeyEvent.KEYCODE_ENTER ||
                    code == KeyEvent.KEYCODE_NUMPAD_ENTER

            if (isCenterKey) {
                startNewScanCycle(withBeep = true)
            } else {
                KeyAccessibilityService.instance?.notifyScannerClosed()
                closeScannerWithAnnouncement()
            }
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
                configureAntiGlareExposure()
            } catch (e: Exception) {
                statusText.text = "Ошибка камеры: ${e.message}"
                speak("Ошибка камеры")
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun configureAntiGlareExposure() {
        val cam = camera ?: return
        try {
            val control = cam.cameraControl
            val info = cam.cameraInfo

            // Включаем вспышку (от пересвета страхуют замер по центру и минус по EV)
            control.enableTorch(true)

            val expState = info.exposureState
            if (expState.isExposureCompensationSupported) {
                val range = expState.exposureCompensationRange
                val targetIndex = (range.lower * 0.3f).toInt().coerceIn(range.lower, 0)
                control.setExposureCompensationIndex(targetIndex)
            }

            triggerCenterMetering()
        } catch (e: Exception) {
            Log.w(TAG_DIAG, "Не удалось настроить экспозицию: ${e.message}")
        }
    }

    private fun triggerCenterMetering() {
        val control = camera?.cameraControl ?: return
        try {
            val factory = SurfaceOrientedMeteringPointFactory(1.0f, 1.0f)
            val centerPoint = factory.createPoint(0.5f, 0.5f)
            val action = FocusMeteringAction.Builder(
                centerPoint,
                FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
            )
                .setAutoCancelDuration(3, TimeUnit.SECONDS)
                .build()

            control.startFocusAndMetering(action)
        } catch (_: Exception) {}
    }

    private fun processFrame(imageProxy: ImageProxy) {
        try {
            if (isClosing || !isScanningCycleActive) return

            val now = System.currentTimeMillis()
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

            val inferMs = prediction.inferenceMs
            val cleanLabel = prediction.label.trim().lowercase()
            val confPercent = (prediction.confidence * 100).toInt()

            runOnUiThread {
                if (!isClosing && isScanningCycleActive) {
                    statusText.text = "Ци
