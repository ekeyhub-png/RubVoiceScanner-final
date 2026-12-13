package com.qin.rubscanner

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Size
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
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
        private const val REQUIRED_STABLE_FRAMES = 1
        private const val CYCLE_TIMEOUT_MS = 7000L
        private const val COOLDOWN_AFTER_SPEAK_MS = 2300L
        private const val START_GRACE_MS = 800L
        private const val UTTERANCE_CLOSE = "CLOSE_UTTERANCE"

        @Volatile
        var isScannerOpen: Boolean = false
            private set
    }

    private lateinit var previewView: PreviewView
    private lateinit var boxesOverlay: DetectedBoxesOverlayView
    private lateinit var statusText: TextView
    private lateinit var cameraExecutor: ExecutorService
    private lateinit var classifier: MoneyClassifier
    private var tts: TextToSpeech? = null
    private var camera: Camera? = null

    private var ttsReady = false
    private var isClosing = false
    private var openedAtMs = 0L
    private var pauseAnalysisUntil = 0L

    private var lastCandidateLabel: String? = null
    private var stableFrameCount = 0
    private var lastSpokenLabel: String? = null
    private var cycleStartTime = 0L

    private val stopReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ACTION_STOP_SCANNER) {
                closeScannerWithVoice()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        isScannerOpen = true
        openedAtMs = System.currentTimeMillis()

        val root = FrameLayout(this)
        previewView = PreviewView(this).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
        boxesOverlay = DetectedBoxesOverlayView(this)

        statusText = TextView(this).apply {
            setTextColor(Color.YELLOW)
            setBackgroundColor(0x99000000.toInt())
            textSize = 15f
            setPadding(24, 16, 24, 16)
            text = "Загрузка словаря..."
        }

        val params = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.BOTTOM
        }

        root.addView(previewView)
        root.addView(boxesOverlay)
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
            "Поместите купюру в кадр..."
        } else {
            "Ошибка: ${classifier.initError ?: "словарь не загружен"}"
        }
        tts = TextToSpeech(this, this)

        startCamera()
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.language = Locale("ru", "RU")
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) {
                    if (utteranceId == UTTERANCE_CLOSE) {
                        runOnUiThread { finish() }
                    }
                }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    if (utteranceId == UTTERANCE_CLOSE) {
                        runOnUiThread { finish() }
                    }
                }
            })
            ttsReady = true
            if (!isClosing) {
                speak("Наведите на купюру")
            }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            if (System.currentTimeMillis() - openedAtMs > START_GRACE_MS) {
                closeScannerWithVoice()
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun closeScannerWithVoice() {
        if (isClosing) return
        isClosing = true
        isScannerOpen = false
        camera?.cameraControl?.enableTorch(false)

        runOnUiThread {
            statusText.text = "Приложение закрыто"
            if (ttsReady && tts != null) {
                tts?.speak("Приложение закрыто", TextToSpeech.QUEUE_FLUSH, null, UTTERANCE_CLOSE)
                // Страховочный таймер на случай, если движок речи не вызовет onDone
                previewView.postDelayed({ if (!isFinishing) finish() }, 1600)
            } else {
                finish()
            }
        }
    }

    private fun playReadyBeep() {
        try {
            val toneGen = ToneGenerator(AudioManager.STREAM_ACCESSIBILITY, 100)
            toneGen.startTone(ToneGenerator.TONE_PROP_BEEP, 180)
        } catch (_: Exception) {}
    }

    @Suppress("DEPRECATION")
    private fun startCamera() {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
        cameraProviderFuture.addListener({
            try {
                val cameraProvider = cameraProviderFuture.get()
                val preview = Preview.Builder().build().also {
                    it.setSurfaceProvider(previewView.surfaceProvider)
                }

                val imageAnalyzer = ImageAnalysis.Builder()
                    .setTargetResolution(Size(1600, 1200))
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

                camera?.let { cam ->
                    cam.cameraControl.enableTorch(true)

                    val exposureState = cam.cameraInfo.exposureState
                    if (exposureState.isExposureCompensationSupported) {
                        val range = exposureState.exposureCompensationRange
                        val targetExposure = (-2).coerceIn(range.lower, range.upper)
                        cam.cameraControl.setExposureCompensationIndex(targetExposure)
                    }
                }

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
            val rotated = if (rotation != 0) rotateBitmap(rawBitmap, rotation) else rawBitmap

            val prediction = classifier.classify(rotated)

            if (rotated !== rawBitmap) rotated.recycle()

            if (prediction == null || isClosing) return

            val previewText = if (prediction.rawText.isNotEmpty()) {
                prediction.rawText.take(65)
            } else {
                "(крупные цифры не видны)"
            }

            runOnUiThread {
                if (!isClosing) {
                    boxesOverlay.updateBoxes(
                        prediction.banknoteRect,
                        prediction.boxes,
                        prediction.imageWidth,
                        prediction.imageHeight
                    )
                    statusText.text = "Крупно: $previewText"
                }
            }

            if (prediction.label == "background") {
                if (prediction.rawText.isEmpty()) {
                    lastSpokenLabel = null
                }
                stableFrameCount = 0
            } else {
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
                        if (!isClosing) {
                            statusText.text = "Озвучено: $phrase\n($previewText)"
                            speak(phrase)
                        }
                    }
                    return
                }
            }

            if (now - cycleStartTime > CYCLE_TIMEOUT_MS) {
                cycleStartTime = now
                pauseAnalysisUntil = now + COOLDOWN_AFTER_SPEAK_MS
                lastCandidateLabel = null
                stableFrameCount = 0

                runOnUiThread {
                    if (!isClosing) {
                        statusText.text = "Номинал не распознан\nКрупно: $previewText"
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
        if (ttsReady && !isClosing) {
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "NOMINAL_UTTERANCE")
        }
    }

    override fun onDestroy() {
        isScannerOpen = false
        try { unregisterReceiver(stopReceiver) } catch (_: Exception) {}
        camera?.cameraControl?.enableTorch(false)
        cameraExecutor.shutdown()
        classifier.close()
        tts?.stop()
        tts?.shutdown()
        super.onDestroy()
    }

    private class DetectedBoxesOverlayView(context: Context) : View(context) {
        private var mainRect: RectF? = null
        private var boxes: List<DetectedTextBox> = emptyList()
        private var imgW = 1
        private var imgH = 1

        // Главная рамка купюры (голубой контур)
        private val banknotePaint = Paint().apply {
            color = Color.CYAN
            style = Paint.Style.STROKE
            strokeWidth = 6f
            isAntiAlias = true
        }
        private val keywordBoxPaint = Paint().apply {
            color = Color.GREEN
            style = Paint.Style.STROKE
            strokeWidth = 5f
            isAntiAlias = true
        }
        private val regularBoxPaint = Paint().apply {
            color = Color.YELLOW
            style = Paint.Style.STROKE
            strokeWidth = 3f
            isAntiAlias = true
        }
        private val textBgPaint = Paint().apply {
            color = 0xAA000000.toInt()
            style = Paint.Style.FILL
        }
        private val labelPaint = Paint().apply {
            color = Color.WHITE
            textSize = 26f
            isAntiAlias = true
        }
        private val drawRect = RectF()

        fun updateBoxes(
            banknoteRect: RectF?,
            newBoxes: List<DetectedTextBox>,
            imageWidth: Int,
            imageHeight: Int
        ) {
            mainRect = banknoteRect
            boxes = newBoxes
            imgW = imageWidth.coerceAtLeast(1)
            imgH = imageHeight.coerceAtLeast(1)
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val viewW = width.toFloat()
            val viewH = height.toFloat()

            val scale = maxOf(viewW / imgW, viewH / imgH)
            val offsetX = (viewW - imgW * scale) / 2f
            val offsetY = (viewH - imgH * scale) / 2f

            // 1. Рисуем главную рамку купюры
            mainRect?.let { r ->
                drawRect.set(
                    r.left * scale + offsetX,
                    r.top * scale + offsetY,
                    r.right * scale + offsetX,
                    r.bottom * scale + offsetY
                )
                canvas.drawRoundRect(drawRect, 16f, 16f, banknotePaint)
            }

            // 2. Рисуем рамки вокруг крупных цифр и крупных заголовков внутри купюры
            for (box in boxes) {
                drawRect.set(
                    box.rect.left * scale + offsetX,
                    box.rect.top * scale + offsetY,
                    box.rect.right * scale + offsetX,
                    box.rect.bottom * scale + offsetY
                )
                val paint = if (box.isMatchedKeyword) keywordBoxPaint else regularBoxPaint
                canvas.drawRect(drawRect, paint)

                val textW = labelPaint.measureText(box.text)
                val tagTop = (drawRect.top - 30f).coerceAtLeast(0f)
                canvas.drawRect(drawRect.left, tagTop, drawRect.left + textW + 10f, tagTop + 30f, textBgPaint)
                canvas.drawText(box.text, drawRect.left + 5f, tagTop + 23f, labelPaint)
            }
        }
    }
}
