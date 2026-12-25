package com.qin.rubscanner

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Color
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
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
import org.opencv.android.Utils
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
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
        private const val CONFIDENT_THRESHOLD = 0.90f
        private const val CONFIDENT_MARGIN = 0.15f
        private const val POSSIBLE_THRESHOLD = 0.60f
        private const val POSSIBLE_MARGIN = 0.10f
        private const val EMA_ALPHA = 0.35f
        private const val REQUIRED_STABLE_FRAMES = 5
        private const val CYCLE_TIMEOUT_MS = 5000L
        private const val DIAG_THROTTLE_MS = 500L

        // Отладочный режим «Стоп-кадр ×5»: по ОК снимаются N кадров подряд после одного наведения AF.
        private const val FREEZE_BURST_COUNT = 5
        private const val FREEZE_WARMUP_MS = 700L
        private const val FREEZE_FRAME_INTERVAL_MS = 250L

        // Ступень верификации: при уверенности CNN ниже 97% подключаются форма, цвет и фрагменты.
        private const val VERIFY_THRESHOLD = 0.97f
        private const val VERIFY_THROTTLE_MS = 250L
        private const val STRONG_INLIERS = 20
        private const val STRONG_INLIERS_GAP = 8
        private const val MIN_SUPPORT_INLIERS = 16
        private const val MIN_SUPPORT_INLIERS_FALLBACK = 10
        private const val MIN_SUPPORT_COLOR = 0.85f
    }

    private lateinit var previewView: PreviewView
    private lateinit var statusText: TextView
    private lateinit var cameraExecutor: ExecutorService
    private lateinit var classifier: MoneyClassifier
    private lateinit var frameSampler: FrameSampler
    private lateinit var contourSegmenter: ContourSegmenter
    private lateinit var noteVerifier: NoteVerifier
    private lateinit var overlayView: ShapeOverlayView
    private var diagEnabled = false
    private var sysLogger: SystemLogger? = null
    private var rgbInput = FloatArray(0)
    private var tts: TextToSpeech? = null
    private var camera: Camera? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private var ttsReady = false
    private var isClosing = false
    private var initialAnnouncementDone = false

    @Volatile
    private var isScanningCycleActive = false

    @Volatile
    private var smoothedScores: FloatArray? = null
    private var bestCandidateLabel: String? = null
    private var bestCandidateConfidence = 0f
    private var lastCandidateLabel: String? = null
    private var stableFrameCount = 0
    private var cycleStartTime = 0L
    private var cycleNumber = 0
    private var lastDiagLogTime = 0L
    private var lastLoggedTop1: String? = null
    private var diagCsvFile: File? = null

    private var lastVerifyTime = 0L
    private var lastVerifyLabel: String? = null
    private var lastVerifyOutcome: VerifyOutcome? = null

    // Отладочный режим стоп-кадров (см. MainActivity.KEY_FREEZE_DEBUG)
    private var freezeEnabled = false
    @Volatile
    private var freezeRequested = false
    private var freezeWarmupUntil = 0L
    private var freezeLastCaptureAt = 0L
    private val freezeFrames = ArrayList<FrozenFrame>()

    private class FrozenFrame(
        val tsMillis: Long,
        val width: Int,
        val height: Int,
        val rowStride: Int,
        val pixelStride: Int,
        val rotation: Int,
        val bytes: ByteArray
    )

    private val commandReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_STOP_SCANNER -> closeScannerWithAnnouncement()
                ACTION_TRIGGER_SCAN -> if (freezeEnabled) startFreezeBurst() else startNewScanCycle(withBeep = true)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Сканер купюр"
        diagEnabled = MainActivity.isDiagLoggingEnabled(this)
        freezeEnabled = MainActivity.isFreezeDebugEnabled(this)

        val root = FrameLayout(this).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES }
        previewView = PreviewView(this).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
        overlayView = ShapeOverlayView(this).apply {
            visibility = if (diagEnabled || freezeEnabled) View.VISIBLE else View.GONE
        }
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
        root.addView(overlayView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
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
        frameSampler = FrameSampler(classifier.inputSize)
        contourSegmenter = ContourSegmenter(this)
        noteVerifier = NoteVerifier(this)
        if (classifier.isReady()) rgbInput = FloatArray(classifier.inputElements)
        tts = TextToSpeech(this, this)
        initDiagCsv()
        if (diagEnabled) {
            sysLogger = SystemLogger(this).also { it.init() }
        }

        // Эталоны ЦБ и ORB-дескрипторы грузятся в фоне, пока пользователь ещё не начал скан.
        // Инициализация OpenCV должна пройти до ORB.create() внутри load().
        if (contourSegmenter.isAvailable) {
            cameraExecutor.execute { noteVerifier.load() }
        }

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
        if (!diagEnabled && !freezeEnabled) return
        try {
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (!dir.exists()) dir.mkdirs()
            val file = File(dir, "banknote_diag.csv")
            if (!file.exists() || file.length() == 0L) {
                file.createNewFile()
                file.appendText("ts,cycle,top1,top1_conf,top2,top2_conf,top3,top3_conf,stable,decision,inference_ms,raw_top1,raw_conf,margin,reason,best_label,best_conf,prepare_ms,brightness,sharpness,shape,shape_ms,verify_label,verify_inliers,verify_color,verify_ms,final_label,final_conf,verify_reason\n")
            }
            val versionName = try {
                packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
            } catch (_: Exception) {
                "?"
            }
            val sessionTs = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
            val device = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
            file.appendText("# session ts=$sessionTs version=$versionName labels=${classifier.labelCount()} device=$device\n")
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
        smoothedScores = null
        bestCandidateLabel = null
        bestCandidateConfidence = 0f
        lastLoggedTop1 = null
        lastVerifyOutcome = null
        lastVerifyLabel = null
        lastVerifyTime = 0L
        sysLogger?.resetCycle()
        if (diagEnabled) runOnUiThread { overlayView.clear() }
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
                if (freezeEnabled) startFreezeBurst() else startNewScanCycle(withBeep = true)
            } else {
                KeyAccessibilityService.instance?.notifyScannerClosed()
                closeScannerWithAnnouncement()
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    // ------------------- Отладка: стоп-кадры ×5 -------------------

    private fun startFreezeBurst() {
        if (isClosing || freezeRequested) return
        cycleNumber++
        smoothedScores = null
        freezeFrames.clear()
        freezeRequested = true
        isScanningCycleActive = false
        freezeLastCaptureAt = 0L
        freezeWarmupUntil = SystemClock.elapsedRealtime() + FREEZE_WARMUP_MS
        runOnUiThread { overlayView.clear() }
        ensureTorchEnabled()
        triggerFocusLocked()
        playBeep()
        updateStatusForTalkBack(
            "Стоп-кадр: держите купюру, съёмка $FREEZE_BURST_COUNT кадров",
            "Стоп-кадр. Держите купюру",
            forceAnnounce = true
        )
    }

    /** Один триггер AF+AE без автозавершения: фокус держится до следующего нажатия ОК. */
    private fun triggerFocusLocked() {
        val control = camera?.cameraControl ?: return
        try {
            val point = SurfaceOrientedMeteringPointFactory(1.0f, 1.0f).createPoint(0.5f, 0.5f)
            val action = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
                .disableAutoCancel()
                .build()
            control.startFocusAndMetering(action)
        } catch (_: Exception) {}
    }

    private fun processFreezeFrame(imageProxy: ImageProxy) {
        if (!freezeRequested) return
        val now = SystemClock.elapsedRealtime()
        if (now < freezeWarmupUntil) return
        if (now - freezeLastCaptureAt < FREEZE_FRAME_INTERVAL_MS) return
        try {
            if (imageProxy.planes.isEmpty()) return
            val plane = imageProxy.planes[0]
            val w = imageProxy.width
            val h = imageProxy.height
            val rowStride = plane.rowStride
            val pixelStride = plane.pixelStride
            val required = (h - 1) * rowStride + w * pixelStride
            if (w <= 0 || h <= 0 || required <= 0 || plane.buffer.capacity() < required) return
            val dup = plane.buffer.duplicate()
            dup.rewind()
            val bytes = ByteArray(required)
            dup.get(bytes, 0, required)
            freezeLastCaptureAt = now
            freezeFrames.add(
                FrozenFrame(
                    tsMillis = System.currentTimeMillis(),
                    width = w,
                    height = h,
                    rowStride = rowStride,
                    pixelStride = pixelStride,
                    rotation = imageProxy.imageInfo.rotationDegrees,
                    bytes = bytes
                )
            )
            if (freezeFrames.size >= FREEZE_BURST_COUNT) {
                freezeRequested = false
                val frames = ArrayList(freezeFrames)
                freezeFrames.clear()
                analyzeFrozenFrames(frames)
            }
        } catch (_: Throwable) {
        }
    }

    private fun analyzeFrozenFrames(frames: List<FrozenFrame>) {
        if (diagCsvFile == null) initDiagCsv()
        val csv = diagCsvFile
        val framesDir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "banknote_frames"
        )
        try { if (!framesDir.exists()) framesDir.mkdirs() } catch (_: Exception) {}
        val tsFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
        val fileFmt = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US)
        val inputSize = classifier.inputSize
        val captionParts = ArrayList<String>()
        var savedCount = 0
        var fullCount = 0
        var validCount = 0
        var bestShape: ShapeResult? = null
        var bestRank = -1

        for ((idx, frame) in frames.withIndex()) {
            val i = idx + 1
            runOnUiThread {
                if (!isClosing) statusText.text = "Стоп-кадр: обработка $i/${frames.size}"
            }
            val buf = ByteBuffer.wrap(frame.bytes)
            // CNN
            var pred: ClassificationResult? = null
            val rgb = if (classifier.isReady()) FloatArray(classifier.inputElements) else null
            var prepareMs = 0L
            if (rgb != null) {
                val pStart = SystemClock.elapsedRealtime()
                frameSampler.sample(
                    buffer = buf,
                    width = frame.width,
                    height = frame.height,
                    rowStride = frame.rowStride,
                    pixelStride = frame.pixelStride,
                    rotationDegrees = frame.rotation,
                    out = rgb
                )
                prepareMs = SystemClock.elapsedRealtime() - pStart
                pred = classifier.classifyRgb(rgb)
            }
            val top3 = pred?.top3 ?: emptyList()
            val t1 = top3.getOrNull(0)
            val t2 = top3.getOrNull(1)
            val t3 = top3.getOrNull(2)
            val margin = if (t1 != null) t1.confidence - (t2?.confidence ?: 0f) else 0f
            val brightness = if (rgb != null) computeBrightness(rgb, inputSize) else 0f
            val sharpness = if (rgb != null) computeSharpness(rgb, inputSize) else 0f

            // Форма
            val shape = try {
                contourSegmenter.detect(buf, frame.width, frame.height, frame.rowStride, frame.pixelStride, frame.rotation)
            } catch (_: Throwable) {
                ShapeResult(ShapeStatus.NONE)
            }
            if (shape.valid) validCount++
            if (shape.status == ShapeStatus.FULL) fullCount++
            val rank = when (shape.status) {
                ShapeStatus.FULL -> 4
                ShapeStatus.PARTIAL -> 3
                ShapeStatus.NONE -> 2
                ShapeStatus.UNAVAILABLE -> 0
            }
            if (rank >= bestRank) { bestRank = rank; bestShape = shape }

            // Верификация
            var vo: VerifyOutcome? = null
            if (shape.valid && noteVerifier.ready) {
                try {
                    vo = noteVerifier.verifyFrame(buf, frame.width, frame.height, frame.rowStride, frame.pixelStride, frame.rotation, shape)
                } catch (_: Throwable) {
                    vo = null
                }
            }
            val verifyBest = vo?.bestLabel
            val verifyLabel = verifyBest ?: "-"
            val verifyInl = vo?.bestInliers ?: 0
            val verifyColor = if (vo != null && verifyBest != null) vo.color(verifyBest) else 0f
            val verifyMs = vo?.elapsedMs ?: 0L

            // JPEG для офлайн-разбора
            try {
                val mat = FrameMats.orientedRgba(buf, frame.width, frame.height, frame.rowStride, frame.pixelStride, frame.rotation)
                if (mat != null) {
                    try {
                        val bmp = Bitmap.createBitmap(mat.cols(), mat.rows(), Bitmap.Config.ARGB_8888)
                        Utils.matToBitmap(mat, bmp)
                        val name = "f_${fileFmt.format(Date(frame.tsMillis))}_$i.jpg"
                        val outFile = File(framesDir, name)
                        FileOutputStream(outFile).use { fos -> bmp.compress(Bitmap.CompressFormat.JPEG, 95, fos) }
                        bmp.recycle()
                        savedCount++
                    } finally {
                        mat.release()
                    }
                }
            } catch (t: Throwable) {
                android.util.Log.w("RubScanner", "FREEZE jpeg save failed: ${t.javaClass.simpleName}: ${t.message}")
            }

            // Строка в тот же diag CSV (decision=FREEZE, не участвует в живых решающих циклах)
            if (csv != null) {
                val line = buildString {
                    append(tsFmt.format(Date(frame.tsMillis))).append(',')
                    append(cycleNumber).append(',')
                    append(t1?.label ?: "-").append(',')
                    append("%.4f".format(Locale.US, t1?.confidence ?: 0f)).append(',')
                    append(t2?.label ?: "-").append(',')
                    append("%.4f".format(Locale.US, t2?.confidence ?: 0f)).append(',')
                    append(t3?.label ?: "-").append(',')
                    append("%.4f".format(Locale.US, t3?.confidence ?: 0f)).append(',')
                    append("f$i/${frames.size}").append(',')
                    append("FREEZE").append(',')
                    append(pred?.inferenceMs ?: 0).append(',')
                    append(t1?.label ?: "-").append(',')
                    append("%.4f".format(Locale.US, t1?.confidence ?: 0f)).append(',')
                    append("%.4f".format(Locale.US, margin)).append(',')
                    append("freeze").append(',')
                    append("-").append(',')
                    append("0.0000").append(',')
                    append(prepareMs).append(',')
                    append("%.1f".format(Locale.US, brightness)).append(',')
                    append("%.1f".format(Locale.US, sharpness)).append(',')
                    append(shape.status.name).append(',')
                    append(shape.elapsedMs).append(',')
                    append(verifyLabel).append(',')
                    append(verifyInl).append(',')
                    append("%.3f".format(Locale.US, verifyColor)).append(',')
                    append(verifyMs).append(',')
                    append("-").append(',')
                    append("0.0000").append(',')
                    append("freeze_$i")
                    append('\n')
                }
                try { csv.appendText(line) } catch (_: Exception) {}
            }
            captionParts.add("$i:${shape.status.name}")
        }

        val finalShape = bestShape ?: ShapeResult(ShapeStatus.NONE)
        android.util.Log.i("RubScanner", "FREEZE done shapeOk=$validCount full=$fullCount saved=$savedCount csv=${csv != null}")
        val caption = "СТОП-КАДР  $validCount/${frames.size} с формой  |  ${captionParts.joinToString(" ")}"
        val summary = "Стоп-кадр: форма на $validCount из ${frames.size} кадров, FULL $fullCount; сохранено файлов: $savedCount (Download/banknote_frames)"
        runOnUiThread {
            if (!isClosing) {
                overlayView.update(finalShape, caption)
                updateStatusForTalkBack(summary, summary, forceAnnounce = true)
            }
        }
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()
                val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
                val analyzer = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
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
            if (isClosing) return
            if (freezeEnabled) {
                processFreezeFrame(imageProxy)
                return
            }
            if (!isScanningCycleActive) return
            val now = System.currentTimeMillis()
            val frameStartElapsed = SystemClock.elapsedRealtime()
            val frameInfo = sysLogger?.beginFrame(frameStartElapsed)
            if (rgbInput.isEmpty() || imageProxy.planes.isEmpty()) return
            val plane = imageProxy.planes[0]
            val rotation = imageProxy.imageInfo.rotationDegrees
            val prepareStart = SystemClock.elapsedRealtime()
            frameSampler.sample(
                buffer = plane.buffer,
                width = imageProxy.width,
                height = imageProxy.height,
                rowStride = plane.rowStride,
                pixelStride = plane.pixelStride,
                rotationDegrees = rotation,
                out = rgbInput
            )
            val prepareMs = SystemClock.elapsedRealtime() - prepareStart
            val pred = classifier.classifyRgb(rgbInput) ?: return

            val smooth = updateSmoothedScores(pred)
            val rawRanked = if (smooth != null && pred.labels.isNotEmpty()) {
                smooth.indices.sortedByDescending { smooth[it] }.map { idx ->
                    TopPrediction(pred.labels.getOrElse(idx) { "unknown" }, smooth[idx])
                }
            } else {
                pred.top3
            }
            // Версии купюр намеренно не объединяем: раздельные классы различаются лучше.
            val ranked = rawRanked
            val top1 = ranked.firstOrNull() ?: return
            val top2 = ranked.getOrNull(1)

            val cleanLabel = top1.label.trim().lowercase()
            val confidence = top1.confidence
            val margin = confidence - (top2?.confidence ?: 0f)
            val isNominal = SpeechText.nominalWords(cleanLabel) != null
            val shapeBypass = !contourSegmenter.isAvailable

            // 1. Форма купюры: в обычном режиме — только когда нейросеть предложила номинал;
            // при включённом логе — на каждом кадре, чтобы оверлей показывал калибровку.
            var shape = ShapeResult(if (shapeBypass) ShapeStatus.UNAVAILABLE else ShapeStatus.NONE)
            var shapeMs = 0L
            if (!shapeBypass && (diagEnabled || (isNominal && confidence >= POSSIBLE_THRESHOLD))) {
                shape = contourSegmenter.detect(
                    plane.buffer, imageProxy.width, imageProxy.height,
                    plane.rowStride, plane.pixelStride, rotation
                )
                shapeMs = shape.elapsedMs
            }
            val shapeOk = shapeBypass || shape.valid

            // 2. Решение по кадру: CNN + форма + (цвет и фрагменты при уверенности ниже 97%).
            var finalLabel: String? = if (isNominal) cleanLabel else null
            var finalConf = confidence
            var verifiedByMatch = false
            var confidentMarginOk = margin >= CONFIDENT_MARGIN
            var candidateMarginOk = margin >= POSSIBLE_MARGIN
            var verifyReason = ""
            var verifyOutcome: VerifyOutcome? = null
            var verifyMs = 0L

            if (isNominal) {
                if (!shapeOk) {
                    finalLabel = null
                    finalConf = 0f
                    verifyReason = "shape_rejected"
                } else if (shapeBypass || confidence >= VERIFY_THRESHOLD) {
                    verifyReason = if (shapeBypass) "shape_bypass" else "high_conf"
                } else {
                    var vo: VerifyOutcome? = null
                    if (noteVerifier.ready) {
                        val needRun = lastVerifyOutcome == null || lastVerifyLabel != cleanLabel ||
                            (now - lastVerifyTime >= VERIFY_THROTTLE_MS)
                        if (needRun) {
                            val runStart = SystemClock.elapsedRealtime()
                            val fresh = noteVerifier.verifyFrame(
                                plane.buffer, imageProxy.width, imageProxy.height,
                                plane.rowStride, plane.pixelStride, rotation, shape
                            )
                            if (fresh != null) {
                                lastVerifyOutcome = fresh
                                lastVerifyLabel = cleanLabel
                                lastVerifyTime = now
                                verifyMs = SystemClock.elapsedRealtime() - runStart
                            }
                        }
                        vo = lastVerifyOutcome
                    }
                    verifyOutcome = vo
                    if (vo != null) {
                        val topInl = vo.inliers(cleanLabel)
                        val topColor = vo.color(cleanLabel)
                        val bestLabel = vo.bestLabel
                        val bestInl = vo.bestInliers
                        val secondInl = vo.secondInliers
                        val bestColor = if (bestLabel != null) vo.color(bestLabel) else 0f
                        val strongBest = bestLabel != null && bestInl >= STRONG_INLIERS &&
                            bestInl >= secondInl + STRONG_INLIERS_GAP
                        when {
                            strongBest && bestLabel == cleanLabel -> {
                                verifiedByMatch = true
                                finalLabel = cleanLabel
                                finalConf = confidence
                                confidentMarginOk = true
                                candidateMarginOk = true
                                verifyReason = "match_top1"
                            }
                            strongBest && bestLabel != null && SpeechText.nominalWords(bestLabel) != null -> {
                                val overConf = (0.50f + 0.012f * minOf(bestInl, 30) + 0.15f * bestColor)
                                    .coerceIn(0.60f, 0.89f)
                                finalLabel = bestLabel
                                finalConf = overConf
                                verifiedByMatch = true
                                candidateMarginOk = true
                                confidentMarginOk = false
                                verifyReason = "match_override"
                            }
                            topInl >= MIN_SUPPORT_INLIERS ||
                                (topInl >= MIN_SUPPORT_INLIERS_FALLBACK && topColor >= MIN_SUPPORT_COLOR) -> {
                                finalLabel = cleanLabel
                                finalConf = if (confidence >= CONFIDENT_THRESHOLD) minOf(confidence, 0.89f) else confidence
                                confidentMarginOk = false
                                verifyReason = "weak_support"
                            }
                            else -> {
                                finalLabel = null
                                finalConf = 0f
                                verifyReason = "verify_failed"
                            }
                        }
                    } else {
                        finalConf = if (confidence >= CONFIDENT_THRESHOLD) minOf(confidence, 0.89f) else confidence
                        confidentMarginOk = false
                        verifyReason = if (noteVerifier.ready) "verify_na" else "verifier_not_ready"
                    }
                }
            }

            val resolvedNominal = finalLabel != null && finalLabel.let { SpeechText.nominalWords(it) } != null
            val finalPct = (finalConf * 100).toInt()
            var decision = "WAIT"

            if (resolvedNominal && finalConf >= CONFIDENT_THRESHOLD && (confidentMarginOk || verifiedByMatch)) {
                stableFrameCount = if (finalLabel == lastCandidateLabel) stableFrameCount + 1 else 1
                lastCandidateLabel = finalLabel
                if (stableFrameCount >= REQUIRED_STABLE_FRAMES) decision = "SPEAK"
            } else {
                stableFrameCount = 0
                if (cleanLabel == "background" && confidence >= 0.55f) decision = "BG"
            }
            if (resolvedNominal && finalConf >= POSSIBLE_THRESHOLD && (candidateMarginOk || verifiedByMatch) &&
                finalConf > bestCandidateConfidence
            ) {
                bestCandidateLabel = finalLabel
                bestCandidateConfidence = finalConf
            }
            if (decision != "SPEAK" && (now - cycleStartTime > CYCLE_TIMEOUT_MS)) {
                decision = if (bestCandidateLabel != null) "UNSURE" else "TIMEOUT"
            }
            val tooClose = shape.status == ShapeStatus.NONE && isNominal && confidence >= POSSIBLE_THRESHOLD

            if (diagEnabled) {
                val caption = buildString {
                    append(shape.status.name).append("  ").append(shapeMs).append("ms")
                    append("  |  ").append(cleanLabel).append(' ').append((confidence * 100).toInt()).append('%')
                    if (verifyOutcome != null) {
                        append("  inl=").append(verifyOutcome.inliers(cleanLabel))
                        append(" col=").append("%.2f".format(Locale.US, verifyOutcome.color(cleanLabel)))
                    }
                    if (finalLabel != null && finalLabel != cleanLabel) {
                        append("  -> ").append(finalLabel).append(' ').append(finalPct).append('%')
                    }
                    if (verifyReason.isNotEmpty()) append("  ").append(verifyReason)
                }
                runOnUiThread {
                    if (!isClosing) overlayView.update(shape, caption)
                }
            }

            var diagMs = 0L
            if (diagCsvFile != null && (decision == "SPEAK" || decision == "UNSURE" || decision == "TIMEOUT" || (now - lastDiagLogTime >= DIAG_THROTTLE_MS) || (cleanLabel != lastLoggedTop1))) {
                val diagStart = SystemClock.elapsedRealtime()
                lastDiagLogTime = now
                lastLoggedTop1 = cleanLabel
                val t1 = ranked.getOrNull(0)
                val t2 = ranked.getOrNull(1)
                val t3 = ranked.getOrNull(2)
                val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date(now))
                val reason = computeReason(decision, isNominal, cleanLabel, confidence, margin, verifyReason, tooClose)
                val brightness = computeBrightness(rgbInput, classifier.inputSize)
                val sharpness = computeSharpness(rgbInput, classifier.inputSize)
                val verifyColorLog = verifyOutcome?.color(cleanLabel) ?: 0f
                val line = buildString {
                    append(ts).append(',')
                    append(cycleNumber).append(',')
                    append(t1?.label ?: cleanLabel).append(',')
                    append("%.4f".format(Locale.US, t1?.confidence ?: confidence)).append(',')
                    append(t2?.label ?: "-").append(',')
                    append("%.4f".format(Locale.US, t2?.confidence ?: 0f)).append(',')
                    append(t3?.label ?: "-").append(',')
                    append("%.4f".format(Locale.US, t3?.confidence ?: 0f)).append(',')
                    append("$stableFrameCount/$REQUIRED_STABLE_FRAMES").append(',')
                    append(decision).append(',')
                    append(pred.inferenceMs).append(',')
                    append(pred.label.trim().lowercase()).append(',')
                    append("%.4f".format(Locale.US, pred.confidence)).append(',')
                    append("%.4f".format(Locale.US, margin)).append(',')
                    append(reason).append(',')
                    append(bestCandidateLabel ?: "-").append(',')
                    append("%.4f".format(Locale.US, bestCandidateConfidence)).append(',')
                    append(prepareMs).append(',')
                    append("%.1f".format(Locale.US, brightness)).append(',')
                    append("%.1f".format(Locale.US, sharpness)).append(',')
                    append(shape.status.name).append(',')
                    append(shapeMs).append(',')
                    append(verifyOutcome?.bestLabel ?: "-").append(',')
                    append(verifyOutcome?.bestInliers ?: 0).append(',')
                    append("%.3f".format(Locale.US, verifyColorLog)).append(',')
                    append(verifyMs).append(',')
                    append(finalLabel ?: "-").append(',')
                    append("%.4f".format(Locale.US, finalConf)).append(',')
                    append(verifyReason)
                    append('\n')
                }
                try { diagCsvFile?.appendText(line) } catch (_: Exception) {}
                diagMs = SystemClock.elapsedRealtime() - diagStart
            }

            sysLogger?.let { logger ->
                val totalMs = SystemClock.elapsedRealtime() - frameStartElapsed
                val decisive = decision == "SPEAK" || decision == "UNSURE" || decision == "TIMEOUT"
                logger.maybeLog(
                    nowElapsed = frameStartElapsed,
                    cycle = cycleNumber,
                    frame = frameInfo ?: SystemLogger.FrameInfo(0L, 0L),
                    totalMs = totalMs,
                    prepareMs = prepareMs,
                    inferenceMs = pred.inferenceMs,
                    shapeMs = shapeMs,
                    verifyMs = verifyMs,
                    diagMs = diagMs,
                    force = decisive
                )
            }

            val speakLabel = finalLabel
            if (decision == "SPEAK" && speakLabel != null) {
                val spoken = SpeechText.confidentSpoken(speakLabel, finalPct)
                val visible = SpeechText.confidentVisible(speakLabel, finalPct)
                if (spoken != null && visible != null) {
                    isScanningCycleActive = false
                    runOnUiThread {
                        if (!isClosing) updateStatusForTalkBack(visible, spoken, forceAnnounce = true)
                    }
                }
            } else if (decision == "UNSURE") {
                val candidateLabel = bestCandidateLabel
                val candidatePct = (bestCandidateConfidence * 100).toInt()
                val spoken = candidateLabel?.let { SpeechText.unsureSpoken(it, candidatePct) }
                val visible = candidateLabel?.let { SpeechText.unsureVisible(it, candidatePct) }
                isScanningCycleActive = false
                if (spoken != null && visible != null) {
                    runOnUiThread {
                        if (!isClosing) updateStatusForTalkBack(visible, spoken, forceAnnounce = true)
                    }
                } else {
                    announceNotRecognized()
                }
            } else if (decision == "TIMEOUT") {
                isScanningCycleActive = false
                if (tooClose) announceTooClose() else announceNotRecognized()
            }
        } catch (e: Throwable) {
            runOnUiThread { if (!isClosing) statusText.text = "Сбой кадра: ${e.message}" }
        } finally {
            imageProxy.close()
        }
    }

    private fun computeReason(
        decision: String,
        isNominal: Boolean,
        cleanLabel: String,
        confidence: Float,
        margin: Float,
        verifyReason: String,
        tooClose: Boolean
    ): String {
        return when (decision) {
            "SPEAK" -> if (verifyReason.isNotEmpty()) verifyReason else "ok"
            "UNSURE" -> "timeout_unsure"
            "TIMEOUT" -> when {
                tooClose -> "too_close"
                verifyReason == "verify_failed" -> "verify_failed"
                verifyReason == "shape_rejected" -> "shape_rejected"
                !isNominal && cleanLabel == "background" -> "background"
                !isNominal -> "no_nominal"
                confidence < POSSIBLE_THRESHOLD -> "low_conf"
                margin < POSSIBLE_MARGIN -> "low_margin"
                else -> "timeout"
            }
            "BG" -> "background"
            else -> when {
                !isNominal && cleanLabel == "background" -> "background"
                !isNominal -> "no_nominal"
                verifyReason == "shape_rejected" -> "shape_rejected"
                verifyReason == "verify_failed" -> "verify_failed"
                verifyReason.isNotEmpty() -> verifyReason
                confidence < CONFIDENT_THRESHOLD -> "low_conf"
                margin < CONFIDENT_MARGIN -> "low_margin"
                else -> "stable_wait"
            }
        }
    }

    private fun computeBrightness(rgb: FloatArray, size: Int): Float {
        val count = size * size
        if (rgb.size < count * 3 || count == 0) return 0f
        var sum = 0.0
        var i = 0
        while (i < count * 3) {
            sum += rgb[i] + rgb[i + 1] + rgb[i + 2]
            i += 3
        }
        return (sum / (count * 3.0)).toFloat()
    }

    private fun computeSharpness(rgb: FloatArray, size: Int): Float {
        if (size < 2 || rgb.size < size * size * 3) return 0f
        var sum = 0.0
        var count = 0
        var y = 0
        while (y < size - 1) {
            var x = 0
            while (x < size - 1) {
                val o = (y * size + x) * 3
                val oRight = o + 3
                val oDown = o + size * 3
                val l = rgb[o] + rgb[o + 1] + rgb[o + 2]
                val lRight = rgb[oRight] + rgb[oRight + 1] + rgb[oRight + 2]
                val lDown = rgb[oDown] + rgb[oDown + 1] + rgb[oDown + 2]
                sum += kotlin.math.abs(lRight - l) / 3.0
                sum += kotlin.math.abs(lDown - l) / 3.0
                count += 2
                x++
            }
            y++
        }
        return if (count == 0) 0f else (sum / count).toFloat()
    }

    private fun updateSmoothedScores(pred: ClassificationResult): FloatArray? {
        val probs = pred.probabilities
        if (probs.isEmpty()) return null
        val prev = smoothedScores
        val arr = if (prev == null || prev.size != probs.size) {
            probs.copyOf()
        } else {
            FloatArray(probs.size) { i -> prev[i] * (1f - EMA_ALPHA) + probs[i] * EMA_ALPHA }
        }
        smoothedScores = arr
        return arr
    }

    private fun announceTooClose() {
        runOnUiThread {
            if (!isClosing) {
                updateStatusForTalkBack(
                    SpeechText.tooCloseVisible(),
                    SpeechText.tooCloseSpoken(),
                    forceAnnounce = true
                )
            }
        }
    }

    private fun announceNotRecognized() {
        runOnUiThread {
            if (!isClosing) {
                updateStatusForTalkBack(
                    SpeechText.notRecognizedVisible(),
                    SpeechText.notRecognizedSpoken(),
                    forceAnnounce = true
                )
            }
        }
    }

    private fun speak(text: String) {
        if (ttsReady && !isClosing) tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "NOMINAL_UTTERANCE")
    }

    private fun closeScannerWithAnnouncement() {
        if (isClosing) return
        isClosing = true
        isScanningCycleActive = false
        if (diagEnabled) runOnUiThread { overlayView.clear() }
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
        noteVerifier.close()
        tts?.stop()
        tts?.shutdown()
        super.onDestroy()
    }
}
