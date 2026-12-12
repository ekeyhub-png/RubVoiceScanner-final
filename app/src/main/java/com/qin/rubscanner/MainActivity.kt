package com.qin.rubscanner

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 48, 32, 48)
        }

        val info = TextView(this).apply {
            text = "Настройка Определителя рублей:\nВыдайте 3 разрешения и отключите контроль батареи для приложения.\n"
            textSize = 16f
        }

        val btnCamera = Button(this).apply {
            text = "1. Разрешить камеру"
            setOnClickListener {
                if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.CAMERA)
                    != PackageManager.PERMISSION_GRANTED
                ) {
                    ActivityCompat.requestPermissions(
                        this@MainActivity,
                        arrayOf(Manifest.permission.CAMERA),
                        101
                    )
                }
            }
        }

        val btnOverlay = Button(this).apply {
            text = "2. Поверх других окон"
            setOnClickListener {
                if (!Settings.canDrawOverlays(this@MainActivity)) {
                    val intent = Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                    startActivity(intent)
                }
            }
        }

        val btnAccessibility = Button(this).apply {
            text = "3. Спец. возможности (перехват кнопки)"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        }

        val btnTestScan = Button(this).apply {
            text = "Проверить камеру сейчас"
            setOnClickListener {
                startActivity(Intent(this@MainActivity, ScannerActivity::class.java))
            }
        }

        layout.addView(info)
        layout.addView(btnCamera)
        layout.addView(btnOverlay)
        layout.addView(btnAccessibility)
        layout.addView(btnTestScan)
        setContentView(layout)
    }
}
