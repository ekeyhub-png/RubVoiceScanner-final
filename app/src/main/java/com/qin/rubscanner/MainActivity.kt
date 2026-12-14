package com.qin.rubscanner

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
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

    private lateinit var infoText: TextView
    private lateinit var btnCamera: Button
    private lateinit var btnOverlay: Button
    private lateinit var btnAccessibility: Button
    private lateinit var btnBattery: Button
    private lateinit var btnTestScan: Button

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
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.CAMERA),
                    101
                )
            } else {
                announce("Разрешение на камеру уже выдано")
            }
        }

        btnOverlay = createAccessibleButton {
            if (!Settings.canDrawOverlays(this)) {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                startActivity(intent)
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
                        val intent = Intent(
                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:$packageName")
                        )
                        startActivity(intent)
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

        layout.addView(infoText)
        layout.addView(btnCamera)
        layout.addView(btnOverlay)
        layout.addView(btnAccessibility)
        layout.addView(btnBattery)
        layout.addView(btnTestScan)

        scroll.addView(layout)
        setContentView(scroll)

        refreshStatuses()
        btnTestScan.requestFocus()
    }

    override fun onResume() {
        super.onResume()
        refreshStatuses()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refreshStatuses()
    }

    private fun createAccessibleButton(onClick: () -> Unit): Button {
        return Button(this).apply {
            textSize = 16f
            isFocusable = true
            isFocusableInTouchMode = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = 16
            }
            layoutParams = lp
            setOnClickListener { onClick() }
        }
    }

    private fun refreshStatuses() {
        val camGranted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        setButtonState(btnCamera, "1. Камера", camGranted)

        val overlayGranted = Settings.canDrawOverlays(this)
        setButtonState(btnOverlay, "2. Поверх других окон", overlayGranted)

        val accEnabled = isMyAccessibilityServiceEnabled()
        setButtonState(btnAccessibility, "3. Спец. возможности", accEnabled)

        val batteryIgnored = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            pm.isIgnoringBatteryOptimizations(packageName)
        } else {
            true
        }
        setButtonState(btnBattery, "4. Работа без ограничения батареи", batteryIgnored)
    }

    private fun setButtonState(button: Button, title: String, enabled: Boolean) {
        val stateLabel = if (enabled) "Включено" else "Не включено"
        val full = "$title: $stateLabel"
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
