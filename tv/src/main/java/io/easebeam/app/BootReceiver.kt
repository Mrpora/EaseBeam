package io.easebeam.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * 开机自启（Task 9，spec §4.2）：BOOT_COMPLETED → Prefs.autoStart 为 true →
 * [ReceiverService.start]（API≥26 走 startForegroundService，服务内 5s 契约自管）。
 *
 * - 开关默认开（接收端"开机即可被发现"是默认期望，Prefs 契约）；关闭则静默跳过；
 * - targetSdk 28 不受 Android 12+ 的 FGS 后台启动限制，BOOT_COMPLETED 回调内
 *   startForegroundService 属允许路径；
 * - onReceive 内仅做一次异步 IPC 启动（毫秒级），无需 goAsync；
 * - 全路径 try/catch：个别 ROM 裁剪 BOOT_COMPLETED 或限制自启时不能崩溃。
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        if (!Prefs(context).autoStart) {
            Log.i(TAG, "boot completed: autoStart off, skip")
            return
        }
        Log.i(TAG, "boot completed: starting receiver service")
        try {
            ReceiverService.start(context)
        } catch (t: Throwable) {
            Log.w(TAG, "start service on boot failed: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private companion object {
        const val TAG = "BootReceiver"
    }
}
