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

        title = "Сканер купюр"

        val root = FrameLayout(this).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        }

        previewView = PreviewView(this).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        statusText = TextView(this).apply {
            setTextColor(Color.YELLOW)
            setBackgroundColor(0x99000000.toInt())
            textSize = 18f
            setPadding(24, 20, 24, 20)
            isFocusable = true
            isFocusableInTouchMode = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            ViewCompat.setAccessibilityLiveRegion(
                this,
                ViewCompat.ACCESSIBILITY_LIVE_REGION_POLITE
            )
            text = "Загрузка модели"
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

        isScanningCycleActive = false
        val readyMessage = if (classifier.isReady()) {
            "Сканер готов. Нажмите ОК для сканирования"
        } else {
            "Ошибка модели: ${classifier.initError ?: "не загружена"}"
        }

        updateStatusForTalkBack(readyMessage, forceAnnounce = true)
        statusText.requestFocus()

        startCamera()
    }

    private fun isTalkBackEnabled(): Boolean {
        val am = getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
        return am?.isEnabled == true && am.isTouchExplorationEnabled
    }

    private fun updateStatusForTalkBack(
        visibleText: String,
        spokenText: String = visibleText,
        forceAnnounce: Boolean = false
    ) {
        statusText.text = visibleText
        statusText.contentDescription = spokenText

        if (isTalkBackEnabled()) {
            if (forceAnnounce) {
                announceViaTalkBack(spokenText)
            }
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
            if (!isTalkBackEnabled() && !initialAnnouncementDone && !isScanningCycleActive && !isClosing) {
                initialAnnouncementDone = true
                speak("Сканер готов. Нажмите ОК для сканирования")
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

        Log.d
