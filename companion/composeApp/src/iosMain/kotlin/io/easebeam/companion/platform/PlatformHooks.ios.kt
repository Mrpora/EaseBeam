package io.easebeam.companion.platform

import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSDate
import platform.Foundation.NSRecursiveLock
import platform.Foundation.NSString
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURL
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.create
import platform.Foundation.timeIntervalSince1970
import platform.Foundation.writeToFile
import platform.UIKit.UIActivityViewController
import platform.UIKit.UIApplication
import platform.UIKit.UIDevice
import platform.UIKit.UIImpactFeedbackGenerator
import platform.UIKit.UIImpactFeedbackStyle
import platform.UIKit.UIViewController
import platform.UIKit.UIWindow
import platform.UIKit.popoverPresentationController

private val LOG_LOCK = NSRecursiveLock()

actual fun performHaptic() {
    val gen = UIImpactFeedbackGenerator(style = UIImpactFeedbackStyle.UIImpactFeedbackStyleLight)
    gen.impactOccurred()
}

actual fun currentEpochSec(): Long = NSDate().timeIntervalSince1970.toLong()

actual fun currentEpochMs(): Long = (NSDate().timeIntervalSince1970 * 1000.0).toLong()

actual fun defaultDeviceName(): String = UIDevice.currentDevice.name.take(32).ifBlank { "iOS 遥控" }

internal actual fun <T> withLogLock(block: () -> T): T {
    LOG_LOCK.lock()
    return try {
        block()
    } finally {
        LOG_LOCK.unlock()
    }
}

@OptIn(ExperimentalForeignApi::class)
actual fun exportDiagLog(extraSummary: String): Result<String> = runCatching {
    val dev = UIDevice.currentDevice
    val epoch = currentEpochSec()
    val filename = "easebeam-companion-diag-$epoch.txt"
    val path = NSTemporaryDirectory() + filename
    val report = buildString {
        appendLine("=== EaseBeam Companion iOS Diagnostic Log ===")
        appendLine("ExportedAtEpochSec: $epoch")
        appendLine("App: io.easebeam.companion v1.1.1")
        appendLine("Device: ${dev.model} (${dev.name})")
        appendLine("OS: ${dev.systemName} ${dev.systemVersion}")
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
    }
    val nsText = NSString.create(string = report)
    nsText.writeToFile(path, atomically = true, encoding = NSUTF8StringEncoding, error = null)

    val url = NSURL.fileURLWithPath(path)
    val vc = findTopViewController()
    if (vc != null) {
        val sheet = UIActivityViewController(activityItems = listOf(url), applicationActivities = null)
        sheet.popoverPresentationController?.sourceView = vc.view
        vc.presentViewController(sheet, animated = true, completion = null)
        "已导出并打开分享：$filename"
    } else {
        "已保存到临时目录：$path"
    }
}

private fun findTopViewController(): UIViewController? {
    val windows = UIApplication.sharedApplication.windows
    val keyWin = windows.firstOrNull { (it as? UIWindow)?.isKeyWindow() == true } as? UIWindow
    var top = keyWin?.rootViewController ?: return null
    while (top.presentedViewController != null) {
        top = top.presentedViewController!!
    }
    return top
}
