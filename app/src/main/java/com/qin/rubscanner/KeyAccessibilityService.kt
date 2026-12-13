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
    private var isKeyDown = false
    private var isScannerActive = false
    private var wasMediaPlaying = false

    private lateinit var audioManager: AudioManager
    private var focusRequest: AudioFocusRequest? = null

    companion object {
        // 1.2 секунды — срабатывает раньше, чем системный перехват Qin F22 Pro
        private const val HOLD_DURATION_MS = 1200L
        var instance: KeyAccessibilityService? = null
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
    }

    private val triggerScannerRunnable = Runnable {
        if (isKeyDown && !isScannerActive) {
            activateScanner()
        }
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        val isTriggerKey = code == KeyEvent.KEYCODE_DPAD_CENTER ||
                code == KeyEvent.KEYCODE_ENTER ||
                code == KeyEvent.KEYCODE_NUMPAD_ENTER

        if (!isTriggerKey) {
            return super.onKeyEvent(event)
        }

        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (!isKeyDown) {
                    isKeyDown = true
                    handler.postDelayed(triggerScannerRunnable, HOLD_DURATION_MS)
                }
                if (isScannerActive) return true
            }

            KeyEvent.ACTION_UP -> {
                handler.removeCallbacks(triggerScannerRunnable)
                isKeyDown = false

                if (isScannerActive) {
                    deactivateScanner()
                    return true
                }
            }
        }
        return super.onKeyEvent(event)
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

    private fun deactivateScanner() {
        isScannerActive = false
        sendBroadcast(Intent(ScannerActivity.ACTION_STOP_SCANNER))
        resumeBackgroundMedia()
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
