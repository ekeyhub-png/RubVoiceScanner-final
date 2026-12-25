package com.qin.rubscanner

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.Process
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Отдельный лог производительности (Download/banknote_system.csv), пишется только
 * при включённом диагностическом режиме: тайминги кадра, загрузка CPU, память, температура.
 */
class SystemLogger(private val context: Context) {

    data class FrameInfo(val seq: Long, val intervalMs: Long)

    private var file: File? = null
    private var frameSeq = 0L
    private var lastFrameStart = 0L
    private var lastLogWall = 0L
    private var lastCpuSampleWall = 0L
    private var lastCpuTimeMs = 0L
    private var lastProcTotal = 0L
    private var lastProcIdle = 0L

    fun init() {
        try {
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (!dir.exists()) dir.mkdirs()
            val f = File(dir, "banknote_system.csv")
            if (!f.exists() || f.length() == 0L) {
                f.appendText(
                    "ts,cycle,frame_seq,frame_interval_ms,total_ms,prepare_ms,inference_ms," +
                        "shape_ms,verify_ms,diag_ms,app_cpu_pct,sys_cpu_pct,load1,mem_mb,battery_temp\n"
                )
            }
            val versionName = try {
                context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "?"
            } catch (_: Exception) {
                "?"
            }
            val sessionTs = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
            val device = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
            f.appendText(
                "# session ts=$sessionTs version=$versionName device=$device cores=${Runtime.getRuntime().availableProcessors()}\n"
            )
            file = f
        } catch (_: Exception) {
            file = null
        }
    }

    fun resetCycle() {
        lastFrameStart = 0L
    }

    fun beginFrame(nowElapsed: Long): FrameInfo {
        frameSeq++
        val interval = if (lastFrameStart == 0L) 0L else nowElapsed - lastFrameStart
        lastFrameStart = nowElapsed
        return FrameInfo(frameSeq, interval)
    }

    fun maybeLog(
        nowElapsed: Long,
        cycle: Int,
        frame: FrameInfo,
        totalMs: Long,
        prepareMs: Long,
        inferenceMs: Long,
        shapeMs: Long,
        verifyMs: Long,
        diagMs: Long,
        force: Boolean
    ) {
        val f = file ?: return
        if (!force && nowElapsed - lastLogWall < 1000L) return
        try {
            val intervalWall = if (lastCpuSampleWall == 0L) 0L else nowElapsed - lastCpuSampleWall
            val cpuMs = Process.getElapsedCpuTime()
            val appCpuPct = if (intervalWall > 0L) {
                ((cpuMs - lastCpuTimeMs).toFloat() * 100f / intervalWall).coerceAtLeast(0f)
            } else {
                -1f
            }
            lastCpuSampleWall = nowElapsed
            lastCpuTimeMs = cpuMs

            val sysCpuPct = readSysCpuPct()
            val load1 = readLoad1()
            val memMb = readRssMb()
            val temp = readBatteryTemp()
            val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())

            val line = buildString {
                append(ts).append(',')
                append(cycle).append(',')
                append(frame.seq).append(',')
                append(frame.intervalMs).append(',')
                append(totalMs).append(',')
                append(prepareMs).append(',')
                append(inferenceMs).append(',')
                append(shapeMs).append(',')
                append(verifyMs).append(',')
                append(diagMs).append(',')
                append("%.1f".format(Locale.US, appCpuPct)).append(',')
                append("%.1f".format(Locale.US, sysCpuPct)).append(',')
                append("%.2f".format(Locale.US, load1)).append(',')
                append("%.1f".format(Locale.US, memMb)).append(',')
                append("%.1f".format(Locale.US, temp)).append('\n')
            }
            f.appendText(line)
            lastLogWall = nowElapsed
        } catch (_: Exception) {
        }
    }

    private fun readSysCpuPct(): Float {
        try {
            val line = File("/proc/stat").bufferedReader().use { it.readLine() } ?: return -1f
            val parts = line.trim().split(Regex("\\s+"))
            if (parts.size < 6 || parts[0] != "cpu") return -1f
            var total = 0L
            var idle = 0L
            val limit = minOf(parts.size, 9)
            for (i in 1 until limit) {
                val v = parts[i].toLongOrNull() ?: continue
                total += v
                if (i == 4 || i == 5) idle += v
            }
            val prevTotal = lastProcTotal
            val prevIdle = lastProcIdle
            lastProcTotal = total
            lastProcIdle = idle
            if (prevTotal == 0L || total <= prevTotal) return -1f
            val dt = total - prevTotal
            val di = idle - prevIdle
            if (dt <= 0L) return -1f
            return ((1.0 - di.toDouble() / dt) * 100.0).coerceIn(0.0, 100.0).toFloat()
        } catch (_: Throwable) {
            return -1f
        }
    }

    private fun readLoad1(): Float {
        try {
            val line = File("/proc/loadavg").bufferedReader().use { it.readLine() } ?: return -1f
            return line.trim().split(Regex("\\s+")).firstOrNull()?.toFloatOrNull() ?: -1f
        } catch (_: Throwable) {
            return -1f
        }
    }

    private fun readRssMb(): Float {
        try {
            File("/proc/self/status").bufferedReader().useLines { lines ->
                for (line in lines) {
                    if (line.startsWith("VmRSS:")) {
                        val kb = line.replace("VmRSS:", "").trim().split(Regex("\\s+")).firstOrNull()?.toLongOrNull()
                        if (kb != null) return kb / 1024f
                    }
                }
            }
        } catch (_: Throwable) {
        }
        return try {
            val rt = Runtime.getRuntime()
            (rt.totalMemory() - rt.freeMemory()) / 1048576f
        } catch (_: Throwable) {
            -1f
        }
    }

    private fun readBatteryTemp(): Float {
        return try {
            val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val tenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
            if (tenths == Int.MIN_VALUE) -1f else tenths / 10f
        } catch (_: Throwable) {
            -1f
        }
    }
}
