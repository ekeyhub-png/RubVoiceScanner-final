package com.qin.rubscanner

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager

class KeyAccessibilityService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private var isKeyDown = false
    private var isScannerActive = false
    private var awaitingReleaseAfterStart = false
    private var wasMediaPlaying = false

    private lateinit var audioManager: AudioManager
    private var focusRequest: AudioFocusRequest? = null

    companion object {
        private const val HOLD_DURATION_MS = 3000L
        var instance: KeyAccessibilityService? = null
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
    }

    private val triggerScannerRunnable = Runnable {
        if (isKeyDown && !isScannerActive) {
            awaitingReleaseAfterStart = true
            vibrateShort()
            announceStartViaTalkBack()
            activateScanner()
        }
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        val action = event.action

        // Не перехватываем регулировку громкости
        if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN) {
            return super.onKeyEvent(event)
        }

        val isCenterKey = code == KeyEvent.KEYCODE_DPAD_CENTER ||
                code == KeyEvent.KEYCODE_ENTER ||
                code == KeyEvent.KEYCODE_NUMPAD_ENTER

        // 1. Сканер ещё не открыт: ждём удержания центральной кнопки 3 секунды
        if (!isScannerActive) {
            if (!isCenterKey) {
                return super.onKeyEvent(event)
            }

            when (action) {
                KeyEvent.ACTION_DOWN -> {
                    if (!isKeyDown && event.repeatCount == 0) {
                        isKeyDown = true
                        handler.postDelayed(triggerScannerRunnable, HOLD_DURATION_MS)
                    }
                    return isKeyDown && event.repeatCount > 0
                }

                KeyEvent.ACTION_UP -> {
                    handler.removeCallbacks(triggerScannerRunnable)
                    isKeyDown = false
                    return false
                }
            }
            return super.onKeyEvent(event)
        }

        // 2. Сканер только что запустился, палец ещё держит центральную кнопку — ждём отпускания
        if (awaitingReleaseAfterStart) {
            if (isCenterKey && action == KeyEvent.ACTION_UP) {
                awaitingReleaseAfterStart = false
                isKeyDown = false
            }
            return true
        }

        // 3. Сканер открыт:
        //    - Центральная кнопка -> запускает новый цикл анализа купюры
        //    - Любая другая кнопка -> закрывает приложение с озвучкой
        if (action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            if (isCenterKey) {
                sendBroadcast(Intent(ScannerActivity.ACTION_TRIGGER_SCAN))
            } else {
                deactivateScanner()
            }
            return true
        }

        return true
    }

    private fun activateScanner() {
        isScannerActive = true
        pauseBackgroundMedia()

        val intent = Intent(this, ScannerActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            )
        }
        startActivity(intent)
    }

    fun notifyScannerClosed() {
        isScannerActive = false
        isKeyDown = false
        awaitingReleaseAfterStart = false
        resumeBackgroundMedia()
    }

    private fun deactivateScanner() {
        isScannerActive = false
        isKeyDown = false
        awaitingReleaseAfterStart = false
        sendBroadcast(Intent(ScannerActivity.ACTION_STOP_SCANNER))
        resumeBackgroundMedia()
    }

    private fun vibrateShort() {
        try {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                vm.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(VibrationEffect.createOneShot(120, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(120)
            }
        } catch (_: Exception) {}
    }

    @Suppress("DEPRECATION")
    private fun announceStartViaTalkBack() {
        try {
            val am = getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
            if (am != null && am.isEnabled) {
                val event = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_ANNOUNCEMENT).apply {
                    packageName = packageName
                    className = javaClass.name
                    text.add("Запуск сканера купюр")
                }
                am.sendAccessibilityEvent(event)
            }
        } catch (_: Exception) {}
    }

    private fun pauseBackgroundMedia() {
        wasMediaPlaying = audioManager.isMusicActive

        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attrs)
            .build()
            .also { audioManager.requestAudioFocus(it) }

        if (wasMediaPlaying) {
            sendMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE)
        }
    }

    private fun resumeBackgroundMedia() {
        focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        focusRequest = null

        if (wasMediaPlaying) {
            handler.postDelayed({
                sendMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY)
                wasMediaPlaying = false
            }, 350)
        }
    }

    private fun sendMediaKey(keyCode: Int) {
        val down = KeyEvent(KeyEvent.ACTION_DOWN, keyCode)
        val up = KeyEvent(KeyEvent.ACTION_UP, keyCode)
        audioManager.dispatchMediaKeyEvent(down)
        audioManager.dispatchMediaKeyEvent(up)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onDestroy() {
        handler.removeCallbacks(triggerScannerRunnable)
        instance = null
        super.onDestroy()
    }
}
