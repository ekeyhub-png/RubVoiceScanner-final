package com.qin.rubscanner

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.view.accessibility.AccessibilityManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    companion object {
        const val PREFS_NAME = "rub_scanner_prefs"
        const val KEY_DIAG_LOGGING = "diag_logging_enabled"
        const val KEY_FREEZE_DEBUG = "freeze_debug_enabled"

        fun isDiagLoggingEnabled(context: Context): Boolean {
            return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_DIAG_LOGGING, false)
        }

        /** Отладочный режим «Стоп-кадр ×5»: по ОК снимаются 5 кадров подряд без живого цикла. */
        fun isFreezeDebugEnabled(context: Context): Boolean {
            return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_FREEZE_DEBUG, false)
        }
    }

    private lateinit var infoText: TextView
    private lateinit var btnCamera: Button
    private lateinit var btnOverlay: Button
    private lateinit var btnAccessibility: Button
    private lateinit var btnBattery: Button
    private lateinit var btnTestScan: Button
    private lateinit var btnDiagLog: Button
    private lateinit var btnFreezeDebug: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        title = "Настройка определителя рублей"

        val scroll = ScrollView(this).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        }

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 40, 32, 40)
        }

        infoText = TextView(this).apply {
            text = "Настройка Определителя рублей. Выдайте разрешения по списку ниже и отключите контроль батареи."
            contentDescription = text
            textSize = 17f
            isFocusable = true
            setPadding(0, 0, 0, 24)
        }

        btnCamera = createAccessibleButton {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), 101)
            } else {
                announce("Разрешение на камеру уже выдано")
            }
        }

        btnOverlay = createAccessibleButton {
            if (!Settings.canDrawOverlays(this)) {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            } else {
                announce("Разрешение поверх других окон уже выдано")
            }
        }

        btnAccessibility = createAccessibleButton {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        btnBattery = createAccessibleButton {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                    try {
                        startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
                    } catch (_: Exception) {
                        startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                    }
                } else {
                    announce("Оптимизация батареи уже отключена")
                }
            }
        }

        btnTestScan = createAccessibleButton {
            startActivity(Intent(this, ScannerActivity::class.java))
        }.apply {
            text = "Открыть сканер купюр"
            contentDescription = "Открыть сканер купюр"
        }

        // Визуальный разделитель перед отдельной кнопкой отладки в самом низу
        val divider = View(this).apply {
            setBackgroundColor(0x55888888)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                3
            ).apply {
                topMargin = 28
                bottomMargin = 28
            }
        }

        btnDiagLog = createAccessibleButton {
            val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val newState = !prefs.getBoolean(KEY_DIAG_LOGGING, false)
            prefs.edit().putBoolean(KEY_DIAG_LOGGING, newState).apply()
            refreshStatuses()
            val msg = if (newState) "Отладка включена, логи пишутся в папку Download" else "Отладка выключена"
            announce(msg)
        }

        btnFreezeDebug = createAccessibleButton {
            val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val newState = !prefs.getBoolean(KEY_FREEZE_DEBUG, false)
            prefs.edit().putBoolean(KEY_FREEZE_DEBUG, newState).apply()
            refreshStatuses()
            val msg = if (newState) {
                "Режим стоп-кадров включён: по ОК снимаются 5 кадров и пишутся в Download"
            } else {
                "Режим стоп-кадров выключен"
            }
            announce(msg)
        }

        layout.addView(infoText)
        layout.addView(btnCamera)
        layout.addView(btnOverlay)
        layout.addView(btnAccessibility)
        layout.addView(btnBattery)
        layout.addView(btnTestScan)
        layout.addView(divider)
        layout.addView(btnDiagLog)
        layout.addView(btnFreezeDebug)

        scroll.addView(layout)
        setContentView(scroll)

        refreshStatuses()
        btnTestScan.requestFocus()
    }

    override fun onResume() {
        super.onResume()
        refreshStatuses()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refreshStatuses()
    }

    private fun createAccessibleButton(onClick: () -> Unit): Button {
        return Button(this).apply {
            textSize = 16f
            isFocusable = true
            isFocusableInTouchMode = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 16 }
            setOnClickListener { onClick() }
        }
    }

    private fun refreshStatuses() {
        val camGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        setButtonState(btnCamera, "1. Камера", camGranted)

        val overlayGranted = Settings.canDrawOverlays(this)
        setButtonState(btnOverlay, "2. Поверх других окон", overlayGranted)

        val accEnabled = isMyAccessibilityServiceEnabled()
        setButtonState(btnAccessibility, "3. Спец. возможности", accEnabled)

        val batteryIgnored = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            (getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(packageName)
        } else true
        setButtonState(btnBattery, "4. Работа без ограничения батареи", batteryIgnored)

        val diagEnabled = isDiagLoggingEnabled(this)
        val diagLabel = if (diagEnabled) {
            "Логирование / Отладка: Включена"
        } else {
            "Логирование / Отладка: Выключена"
        }
        btnDiagLog.text = diagLabel
        btnDiagLog.contentDescription = diagLabel

        val bgDrawable = GradientDrawable().apply {
            cornerRadius = 14f
            if (diagEnabled) {
                setColor(Color.parseColor("#2E7D32")) // Зелёный
            } else {
                setColor(Color.parseColor("#F9A825")) // Жёлтый
            }
        }
        btnDiagLog.background = bgDrawable
        btnDiagLog.setTextColor(if (diagEnabled) Color.WHITE else Color.BLACK)

        val freezeEnabled = isFreezeDebugEnabled(this)
        val freezeLabel = if (freezeEnabled) {
            "Стоп-кадры ×5 (отладка): Включены"
        } else {
            "Стоп-кадры ×5 (отладка): Выключены"
        }
        btnFreezeDebug.text = freezeLabel
        btnFreezeDebug.contentDescription = freezeLabel
        val freezeBg = GradientDrawable().apply {
            cornerRadius = 14f
            if (freezeEnabled) {
                setColor(Color.parseColor("#2E7D32"))
            } else {
                setColor(Color.parseColor("#F9A825"))
            }
        }
        btnFreezeDebug.background = freezeBg
        btnFreezeDebug.setTextColor(if (freezeEnabled) Color.WHITE else Color.BLACK)
    }

    private fun setButtonState(button: Button, title: String, enabled: Boolean) {
        val stateLabel = if (enabled) "Включено" else "Не включено"
        val full = "$title:$stateLabel"
        button.text = full
        button.contentDescription = full
    }

    private fun isMyAccessibilityServiceEnabled(): Boolean {
        val am = getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager ?: return false
        val enabledServices = am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
        return enabledServices.any {
            it.resolveInfo?.serviceInfo?.packageName == packageName &&
                it.resolveInfo?.serviceInfo?.name == KeyAccessibilityService::class.java.name
        }
    }

    @Suppress("DEPRECATION")
    private fun announce(text: String) {
        try {
            infoText.announceForAccessibility(text)
        } catch (_: Exception) {}
    }
}
