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
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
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
import androidx.camera.core.TorchState
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ScannerActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    companion object {
        const val ACTION_STOP_SCANNER = "com.qin.rubscanner.STOP_SCANNER"
        const val ACTION_TRIGGER_SCAN = "com.qin.rubscanner.TRIGGER_SCAN"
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
    private val mainHandler = Handler(Looper.getMainLooper())

    private var ttsReady = false
    private var isClosing = false
    private var initialAnnouncementDone = false

    @Volatile
    private var isScanningCycleActive = false

    private var lastCandidateLabel: String? = null
    private var stableFrameCount = 0
    private var cycleStartTime = 0L
    private var cycleNumber = 0
    private var lastDiagLogTime = 0L
    private var lastLoggedTop1: String? = null
    private var diagCsvFile: File? = null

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
        title = "Сканер купюр"

        val root = FrameLayout(this).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES }
        previewView = PreviewView(this).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
        statusText = TextView(this).apply {
            setTextColor(Color.YELLOW)
            setBackgroundColor(0x99000000.toInt())
            textSize = 18f
            setPadding(24, 20, 24, 20)
            isFocusable = true
            isFocusableInTouchMode = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            ViewCompat.setAccessibilityLiveRegion(this, ViewCompat.ACCESSIBILITY_LIVE_REGION_POLITE)
            text = "Загрузка модели"
        }

        val params = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT).apply {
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

        isScanningCycleActive = false
        val readyMsg = if (classifier.isReady()) "Сканер готов. Нажмите ОК для сканирования" else "Ошибка модели: ${classifier.initError}"
        updateStatusForTalkBack(readyMsg, forceAnnounce = true)
        statusText.requestFocus()
        startCamera()
    }

    private fun isTalkBackEnabled(): Boolean {
        val am = getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
        return am?.isEnabled == true && am.isTouchExplorationEnabled
    }

    private fun updateStatusForTalkBack(visibleText: String, spokenText: String = visibleText, forceAnnounce: Boolean = false) {
        statusText.text = visibleText
        statusText.contentDescription = spokenText
        if (isTalkBackEnabled()) {
            if (forceAnnounce) announceViaTalkBack(spokenText)
        } else if (forceAnnounce) {
            speak(spokenText)
        }
    }

    @Suppress("DEPRECATION")
    private fun announceViaTalkBack(message: String) {
        if (message.isBlank()) return
        try {
            statusText.announceForAccessibility(message)
        } catch (_: Exception) {
            try {
                val am = getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
                if (am != null && am.isEnabled) {
                    val event = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_ANNOUNCEMENT).apply {
                        packageName = packageName
                        className = javaClass.name
                        text.add(message)
                    }
                    am.sendAccessibilityEvent(event)
                }
            } catch (_: Exception) {}
        }
    }

    private fun initDiagCsv() {
        if (!MainActivity.isDiagLoggingEnabled(this)) return
        try {
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (!dir.exists()) dir.mkdirs()
            val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val file = File(dir, "banknote_diag_$ts.csv")
            if (!file.exists()) {
                file.createNewFile()
                file.appendText("ts,cycle,top1,top1_conf,top2,top2_conf,top3,top3_conf,stable,decision,inference_ms\n")
            }
            diagCsvFile = file
        } catch (_: Exception) {}
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.language = Locale("ru", "RU")
            ttsReady = true
            if (!isTalkBackEnabled() && !initialAnnouncementDone && !isScanningCycleActive && !isClosing) {
                initialAnnouncementDone = true
                speak("Сканер готов. Нажмите ОК для сканирования")
            }
        }
    }

    private fun playBeep() {
        try {
            ToneGenerator(AudioManager.STREAM_ACCESSIBILITY, 100).startTone(ToneGenerator.TONE_PROP_BEEP2, 200)
        } catch (_: Exception) {}
    }

    private fun ensureTorchEnabled() {
        val cam = camera ?: return
        if (isClosing) return
        try {
            if (cam.cameraInfo.hasFlashUnit() && cam.cameraInfo.torchState.value != TorchState.ON) {
                cam.cameraControl.enableTorch(true)
            }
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

        ensureTorchEnabled()
        triggerCenterMetering()
        if (withBeep) playBeep()
        if (classifier.isReady()) {
            updateStatusForTalkBack("Сканирую...", "Сканирую", forceAnnounce = true)
        } else {
            val err = "Ошибка модели: ${classifier.initError}"
            updateStatusForTalkBack(err, err, forceAnnounce = true)
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN) {
            return super.dispatchKeyEvent(event)
        }
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 && !isClosing) {
            val isCenter = code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_NUMPAD_ENTER
            if (isCenter) {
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
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()
                val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
                val analyzer = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                    .also { it.setAnalyzer(cameraExecutor) { proxy -> processFrame(proxy) } }
                provider.unbindAll()
                camera = provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analyzer)
                configureAntiGlareExposure()

                // Повторное включение фонаря после прогрева сессии Camera2 на Qin F22 Pro
                mainHandler.postDelayed({ ensureTorchEnabled() }, 350L)
                mainHandler.postDelayed({ ensureTorchEnabled() }, 900L)
            } catch (e: Exception) {
                updateStatusForTalkBack("Ошибка камеры: ${e.message}", "Ошибка камеры", forceAnnounce = true)
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun configureAntiGlareExposure() {
        val cam = camera ?: return
        try {
            cam.cameraControl.enableTorch(true)
            val expState = cam.cameraInfo.exposureState
            if (expState.isExposureCompensationSupported) {
                val range = expState.exposureCompensationRange
                val idx = (range.lower * 0.3f).toInt().coerceIn(range.lower, 0)
                cam.cameraControl.setExposureCompensationIndex(idx)
            }
            triggerCenterMetering()
        } catch (_: Exception) {}
    }

    private fun triggerCenterMetering() {
        val control = camera?.cameraControl ?: return
        try {
            val point = SurfaceOrientedMeteringPointFactory(1.0f, 1.0f).createPoint(0.5f, 0.5f)
            val action = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
                .setAutoCancelDuration(3, TimeUnit.SECONDS)
                .build()
            control.startFocusAndMetering(action)
        } catch (_: Exception) {}
    }

    private fun processFrame(imageProxy: ImageProxy) {
        try {
            if (isClosing || !isScanningCycleActive) return
            val now = System.currentTimeMillis()
            val rot = imageProxy.imageInfo.rotationDegrees
            val raw = imageProxy.toBitmap()
            val bitmap = if (rot != 0) rotateBitmap(raw, rot) else raw
            val pred = classifier.classify(bitmap) ?: return

            val cleanLabel = pred.label.trim().lowercase()
            val confPct = (pred.confidence * 100).toInt()
            val phrase = formatRussianNominal(cleanLabel)
            var decision = "WAIT"

            if (phrase != null && pred.confidence >= CONFIDENCE_THRESHOLD) {
                stableFrameCount = if (cleanLabel == lastCandidateLabel) stableFrameCount + 1 else 1
                lastCandidateLabel = cleanLabel
                if (stableFrameCount >= REQUIRED_STABLE_FRAMES) decision = "SPEAK"
            } else {
                stableFrameCount = 0
                if (cleanLabel == "background" && pred.confidence >= 0.55f) decision = "BG"
            }
            if (decision != "SPEAK" && (now - cycleStartTime > CYCLE_TIMEOUT_MS)) decision = "TIMEOUT"

            if (diagCsvFile != null && (decision == "SPEAK" || decision == "TIMEOUT" || (now - lastDiagLogTime >= DIAG_THROTTLE_MS) || (cleanLabel != lastLoggedTop1))) {
                lastDiagLogTime = now
                lastLoggedTop1 = cleanLabel
                val t1 = pred.top3.getOrNull(0)
                val t2 = pred.top3.getOrNull(1)
                val t3 = pred.top3.getOrNull(2)
                val ts = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date(now))
                val line = "$ts,$cycleNumber,${t1?.label ?: cleanLabel},${"%.4f".format(Locale.US, t1?.confidence ?: pred.confidence)},${t2?.label ?: "-"},${"%.4f".format(Locale.US, t2?.confidence ?: 0f)},${t3?.label ?: "-"},${"%.4f".format(Locale.US, t3?.confidence ?: 0f)},$stableFrameCount/$REQUIRED_STABLE_FRAMES,$decision,${pred.inferenceMs}\n"
                try { diagCsvFile?.appendText(line) } catch (_: Exception) {}
            }

            if (decision == "SPEAK" && phrase != null) {
                isScanningCycleActive = false
                runOnUiThread {
                    if (!isClosing) {
                        updateStatusForTalkBack(
                            "$phrase ($confPct%). ОК — следующая, другая кнопка — выход",
                            "$phrase. Нажмите ОК для следующей купюры или другую кнопку для выхода",
                            forceAnnounce = true
                        )
                    }
                }
            } else if (decision == "TIMEOUT") {
                isScanningCycleActive = false
                runOnUiThread {
                    if (!isClosing) {
                        updateStatusForTalkBack(
                            "Номинал не распознан ($cleanLabel $confPct%). ОК — повтор, другая кнопка — выход",
                            "Номинал не распознан. Нажмите ОК для повтора или другую кнопку для выхода",
                            forceAnnounce = true
                        )
                    }
                }
            }
        } catch (e: Throwable) {
            runOnUiThread { if (!isClosing) statusText.text = "Сбой кадра: ${e.message}" }
        } finally {
            imageProxy.close()
        }
    }

    private fun rotateBitmap(source: Bitmap, angle: Int): Bitmap {
        val m = Matrix().apply { postRotate(angle.toFloat()) }
        return Bitmap.createBitmap(source, 0, 0, source.width, source.height, m, true)
    }

    private fun formatRussianNominal(rawLabel: String): String? {
        val clean = rawLabel.trim().lowercase()
        if (clean.contains("background") || clean.contains("none") || clean.contains("empty")) return null
        val nominal = Regex("^(\\d+)").find(clean.removePrefix("banknote_").removePrefix("bancnote_").trim())?.groupValues?.get(1)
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
        if (ttsReady && !isClosing) tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "NOMINAL_UTTERANCE")
    }

    private fun closeScannerWithAnnouncement() {
        if (isClosing) return
        isClosing = true
        isScanningCycleActive = false
        mainHandler.removeCallbacksAndMessages(null)
        try { camera?.cameraControl?.enableTorch(false) } catch (_: Exception) {}
        val exitPhrase = "Сканер купюр закрыт"
        statusText.text = exitPhrase
        statusText.contentDescription = exitPhrase

        var finished = false
        val finishAction = { if (!finished) { finished = true; runOnUiThread { finish() } } }

        if (isTalkBackEnabled()) {
            announceViaTalkBack(exitPhrase)
            mainHandler.postDelayed({ finishAction() }, 1600L)
        } else if (ttsReady && tts != null) {
            val exitId = "EXIT_UTTERANCE"
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) {}
                override fun onDone(id: String?) { if (id == exitId) finishAction() }
                @Deprecated("Deprecated in Java")
                override fun onError(id: String?) { if (id == exitId) finishAction() }
            })
            tts?.speak(exitPhrase, TextToSpeech.QUEUE_FLUSH, null, exitId)
            mainHandler.postDelayed({ finishAction() }, 2200L)
        } else {
            mainHandler.postDelayed({ finishAction() }, 300L)
        }
    }

    override fun onDestroy() {
        KeyAccessibilityService.instance?.notifyScannerClosed()
        mainHandler.removeCallbacksAndMessages(null)
        try { unregisterReceiver(commandReceiver) } catch (_: Exception) {}
        try { camera?.cameraControl?.enableTorch(false) } catch (_: Exception) {}
        cameraExecutor.shutdown()
        classifier.close()
        tts?.stop()
        tts?.shutdown()
        super.onDestroy()
    }
}
