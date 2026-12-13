package com.qin.rubscanner

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent

class KeyAccessibilityService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private var isTriggerKeyDown = false
    private var ignoreNextRelease = false
    private var wasMediaPlaying = false

    private lateinit var audioManager: AudioManager
    private var focusRequest: AudioFocusRequest? = null

    companion object {
        // Удержание 3 секунды для запуска камеры
        private const val HOLD_DURATION_MS = 3000L
        var instance: KeyAccessibilityService? = null
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
    }

    private val triggerScannerRunnable = Runnable {
        if (isTriggerKeyDown && !ScannerActivity.isScannerOpen) {
            ignoreNextRelease = true
            activateScanner()
        }
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        val isTriggerKey = code == KeyEvent.KEYCODE_DPAD_CENTER ||
                code == KeyEvent.KEYCODE_ENTER ||
                code == KeyEvent.KEYCODE_NUMPAD_ENTER

        // 1. Если сканер УЖЕ открыт — закрываем его по нажатию ЛЮБОЙ кнопки
        if (ScannerActivity.isScannerOpen) {
            // Игнорируем отпускание той самой кнопки, которой только что запустили сканер
            if (isTriggerKey && ignoreNextRelease) {
                if (event.action == KeyEvent.ACTION_UP) {
                    ignoreNextRelease = false
                    isTriggerKeyDown = false
                }
                return true
            }

            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                deactivateScanner()
                return true
            }
            return true
        }

        // 2. Если сканер закрыт — ждём удержания центральной кнопки 3 секунды
        if (!isTriggerKey) {
            return super.onKeyEvent(event)
        }

        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (!isTriggerKeyDown) {
                    isTriggerKeyDown = true
                    handler.postDelayed(triggerScannerRunnable, HOLD_DURATION_MS)
                }
            }

            KeyEvent.ACTION_UP -> {
                handler.removeCallbacks(triggerScannerRunnable)
                isTriggerKeyDown = false
                ignoreNextRelease = false
            }
        }
        return super.onKeyEvent(event)
    }

    private fun activateScanner() {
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

    private fun deactivateScanner() {
        handler.removeCallbacks(triggerScannerRunnable)
        isTriggerKeyDown = false
        ignoreNextRelease = false

        sendBroadcast(
            Intent(ScannerActivity.ACTION_STOP_SCANNER).setPackage(packageName)
        )
        // Даём 1.4 секунды озвучке «Приложение закрыто» и возвращаем фоновый звук
        handler.postDelayed({
            resumeBackgroundMedia()
        }, 1450L)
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
        instance = null
        super.onDestroy()
    }
}
