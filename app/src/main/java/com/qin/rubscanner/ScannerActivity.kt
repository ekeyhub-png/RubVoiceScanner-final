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
        startNewScanCycle(withBeep = true)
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

        // Обновляем замер экспозиции и фокус по центру под новую купюру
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

            // 1. Включаем вспышку (от пересвета страхуют замер по центру и минус по EV)
            control.enableTorch(true)

            // 2. Мягкий сдвиг экспозиции в минус (~30% от нижнего предела), чтобы убрать пересвет бумаги
            val expState = info.exposureState
            if (expState.isExposureCompensationSupported) {
                val range = expState.exposureCompensationRange
                val targetIndex = (range.lower * 0.3f).toInt().coerceIn(range.lower, 0)
                control.setExposureCompensationIndex(targetIndex)
            }

            // 3. Замер экспозиции и автофокус по центру кадра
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
                    statusText.text = "Цикл #$cycleNumber | $cleanLabel: $confPercent%"
                }
            }

            val phrase = formatRussianNominal(cleanLabel)
            var decision = "WAIT"

            if (phrase != null && prediction.confidence >= CONFIDENCE_THRESHOLD) {
                if (cleanLabel == lastCandidateLabel) {
                    stableFrameCount++
                } else {
                    lastCandidateLabel = cleanLabel
                    stableFrameCount = 1
                }

                if (stableFrameCount >= REQUIRED_STABLE_FRAMES) {
                    decision = "SPEAK"
                }
            } else {
                stableFrameCount = 0
                if (cleanLabel == "background" && prediction.confidence >= 0.55f) {
                    decision = "BG"
                }
            }

            if (decision != "SPEAK" && (now - cycleStartTime > CYCLE_TIMEOUT_MS)) {
                decision = "TIMEOUT"
            }

            // Логируем при финальном решении (SPEAK/TIMEOUT), при смене топ-1 или раз в 500 мс
            val isFinalDecision = (decision == "SPEAK" || decision == "TIMEOUT")
            val shouldLogDiag = isFinalDecision ||
                (now - lastDiagLogTime >= DIAG_THROTTLE_MS) ||
                (cleanLabel != lastLoggedTop1)

            if (shouldLogDiag) {
                lastDiagLogTime = now
                lastLoggedTop1 = cleanLabel

                val top1 = prediction.top3.getOrNull(0)
                val top2 = prediction.top3.getOrNull(1)
                val top3 = prediction.top3.getOrNull(2)

                val top1Label = top1?.label?.trim() ?: cleanLabel
                val top1Conf = top1?.confidence ?: prediction.confidence
                val top2Label = top2?.label?.trim() ?: "-"
                val top2Conf = top2?.confidence ?: 0f
                val top3Label = top3?.label?.trim() ?: "-"
                val top3Conf = top3?.confidence ?: 0f

                val stableStr = "$stableFrameCount/$REQUIRED_STABLE_FRAMES"
                val ts = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date(now))

                Log.d(
                    TAG_DIAG,
                    "$ts | cycle=#$cycleNumber | top1=$top1Label:${"%.1f".format(Locale.US, top1Conf * 100)}% | " +
                        "top2=$top2Label:${"%.1f".format(Locale.US, top2Conf * 100)}% | " +
                        "top3=$top3Label:${"%.1f".format(Locale.US, top3Conf * 100)}% | " +
                        "stable=$stableStr | decision=$decision | ms=$inferMs"
                )

                appendDiagCsv(
                    ts = ts,
                    cycle = cycleNumber,
                    top1 = top1Label,
                    top1Conf = top1Conf,
                    top2 = top2Label,
                    top2Conf = top2Conf,
                    top3 = top3Label,
                    top3Conf = top3Conf,
                    stable = stableStr,
                    decision = decision,
                    inferenceMs = inferMs
                )
            }

            if (decision == "SPEAK" && phrase != null) {
                isScanningCycleActive = false
                Log.d(TAG_DIAG, "=== CYCLE #$cycleNumber RESULT: $phrase ($cleanLabel: $confPercent%) ===")

                runOnUiThread {
                    if (!isClosing) {
                        statusText.text = "Готово: $phrase ($confPercent%). ОК — след., др. кнопка — выход"
                        speak(phrase)
                    }
                }
                return
            }

            if (decision == "TIMEOUT") {
                isScanningCycleActive = false
                Log.d(TAG_DIAG, "=== CYCLE #$cycleNumber TIMEOUT (last=$cleanLabel:$confPercent%) ===")

                runOnUiThread {
                    if (!isClosing) {
                        statusText.text = "Не распознано (последнее: $cleanLabel $confPercent%). ОК — повтор, др. кнопка — выход"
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

    private fun appendDiagCsv(
        ts: String,
        cycle: Int,
        top1: String,
        top1Conf: Float,
        top2: String,
        top2Conf: Float,
        top3: String,
        top3Conf: Float,
        stable: String,
        decision: String,
        inferenceMs: Long
    ) {
        val file = diagCsvFile ?: return
        try {
            val line = "$ts,$cycle,$top1,${"%.4f".format(Locale.US, top1Conf)}," +
                "$top2,${"%.4f".format(Locale.US, top2Conf)}," +
                "$top3,${"%.4f".format(Locale.US, top3Conf)}," +
                "$stable,$decision,$inferenceMs\n"
            file.appendText(line)
        } catch (e: Exception) {
            Log.w(TAG_DIAG, "Не удалось записать в CSV: ${e.message}")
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
        isScanningCycleActive = false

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
        try { unregisterReceiver(commandReceiver) } catch (_: Exception) {}
        try { camera?.cameraControl?.enableTorch(false) } catch (_: Exception) {}
        cameraExecutor.shutdown()
        classifier.close()
        tts?.stop()
        tts?.shutdown()
        super.onDestroy()
    }
}
