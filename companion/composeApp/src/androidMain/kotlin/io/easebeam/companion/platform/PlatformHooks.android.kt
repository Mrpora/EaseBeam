package io.easebeam.companion.platform

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Process
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

private var appContextRef: Context? = null
private val LOG_LOCK = Any()

fun initAndroidPlatform(context: Context) {
    appContextRef = context.applicationContext
}

actual fun performHaptic() {
    val ctx = appContextRef ?: return
    runCatching {
        val vib = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            ctx.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        } ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vib.vibrate(VibrationEffect.createOneShot(14L, VibrationEffect.DEFAULT_AMPLITUDE))
        } else {
            @Suppress("DEPRECATION")
            vib.vibrate(14L)
        }
    }
}

actual fun currentEpochSec(): Long = System.currentTimeMillis() / 1000L

actual fun currentEpochMs(): Long = System.currentTimeMillis()

actual fun defaultDeviceName(): String {
    val model = Build.MODEL?.trim().orEmpty()
    val manu = Build.MANUFACTURER?.trim().orEmpty()
    return when {
        model.isBlank() -> "Android 遥控"
        manu.isNotBlank() && !model.startsWith(manu, ignoreCase = true) -> "$manu $model"
        else -> model
    }.take(32)
}

internal actual fun <T> withLogLock(block: () -> T): T = synchronized(LOG_LOCK) { block() }

actual fun exportDiagLog(extraSummary: String): Result<String> = runCatching {
    val ctx = appContextRef ?: error("platform not initialized")
    val now = Date()
    val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(now)
    val utcNow = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }.format(now)

    val pkgInfo = runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0) }.getOrNull()
    val verName = pkgInfo?.versionName ?: "1.1.1"
    @Suppress("DEPRECATION")
    val verCode = pkgInfo?.versionCode ?: 0
    val pid = Process.myPid()

    val report = buildString {
        appendLine("=== EaseBeam Companion Diagnostic Log ===")
        appendLine("ExportedAtUTC: $utcNow")
        appendLine("App: ${ctx.packageName} v$verName ($verCode)")
        appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
        appendLine("Android: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
        appendLine("ABIs: ${Build.SUPPORTED_ABIS.joinToString(",")}")
        appendLine("Privacy: local-only, redacted URLs/credentials/tokens/PINs; no automatic upload.")
        if (extraSummary.isNotBlank()) {
            appendLine()
            appendLine("=== App State Summary ===")
            extraSummary.lineSequence().forEach { appendLine(AppLog.redact(it)) }
        }
        appendLine()
        appendLine("=== App Ring Buffer ===")
        val appLines = AppLog.snapshot()
        if (appLines.isEmpty()) appendLine("(none)") else appLines.forEach { appendLine(it) }
        appendLine()
        appendLine("=== Process Logcat (tail, max 600 lines) ===")
        val catLines = readAndroidPidLogcat(pid, 600)
        if (catLines.isEmpty()) appendLine("(no logcat entries)") else catLines.forEach { appendLine(it) }
    }

    val dir = ctx.getExternalFilesDir("logs") ?: File(ctx.filesDir, "logs")
    dir.mkdirs()
    val file = File(dir, "easebeam-companion-diag-$stamp.txt")
    file.writeText(report, Charsets.UTF_8)
    pruneCompanionLogs(dir)

    val shareText = if (report.length > 120_000) {
        report.substring(report.length - 120_000)
    } else {
        report
    }
    val shared = runCatching {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "EaseBeam Companion 诊断日志 ($verName)")
            putExtra(Intent.EXTRA_TEXT, shareText)
        }
        val chooser = Intent.createChooser(send, "导出诊断日志").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        ctx.startActivity(chooser)
    }.isSuccess

    if (shared) {
        "已保存并打开分享：${file.absolutePath}"
    } else {
        "已保存到本地：${file.absolutePath}"
    }
}

private fun pruneCompanionLogs(dir: File) {
    val files = dir.listFiles { f ->
        f.isFile && f.name.startsWith("easebeam-companion-diag-") && f.name.endsWith(".txt")
    } ?: return
    if (files.size <= 5) return
    files.sortedByDescending { it.lastModified() }.drop(5).forEach { runCatching { it.delete() } }
}

private fun readAndroidPidLogcat(pid: Int, maxLines: Int): List<String> {
    var proc: java.lang.Process? = null
    return try {
        proc = ProcessBuilder("logcat", "-d", "-v", "threadtime", "--pid=$pid")
            .redirectErrorStream(true)
            .start()
        val tail = ArrayDeque<String>()
        BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8)).use { reader ->
            var line = reader.readLine()
            while (line != null) {
                tail.addLast(AppLog.redact(line))
                if (tail.size > maxLines) tail.removeFirst()
                line = reader.readLine()
            }
        }
        proc.waitFor(2, TimeUnit.SECONDS)
        tail.toList()
    } catch (t: Throwable) {
        listOf("(logcat capture failed: ${t.javaClass.simpleName})")
    } finally {
        runCatching { proc?.destroy() }
    }
}
