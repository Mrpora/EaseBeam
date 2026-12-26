package io.easebeam.app.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.widget.TextView
import androidx.core.content.ContextCompat
import io.easebeam.app.R
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * 全局 24 小时制时钟纯格式化（M12 Task 3）：`HH:mm` 固定 24h、零填充、默认时区。
 * `SimpleDateFormat` 非线程安全——每次调用新建实例（调用面=主线程 TextView 刷新，成本可忽略）。
 */
object ClockFormat {
    fun hhmm(nowMs: Long): String =
        SimpleDateFormat("HH:mm", Locale.US).format(java.util.Date(nowMs))
}

/**
 * 全局时钟组件（M12 Task 3）：M3Text/BodyM 文本 + m3_text_secondary + 等宽数字
 * （`fontFeatureSettings="tnum"` 防分钟跳动时宽度抖动）、不可焦点/不可点击。
 *
 * 刷新机制双通道：
 * - 系统分钟广播（ACTION_TIME_TICK / ACTION_TIME_CHANGED / ACTION_TIMEZONE_CHANGED）
 *   ——attach 时注册、detach 时反注册；
 * - 分钟边界 `postDelayed` 兜底（延迟 = 60000 − nowMs % 60000 + 50）——TIME_TICK 被系统
 *   节流或未送达时仍按分钟对齐刷新；detach 时 removeCallbacks。
 */
class ClockView(context: Context) : TextView(context, null, 0, R.style.M3Text_BodyM) {

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            refresh()
        }
    }
    private var receiverRegistered = false
    private val tickRunnable = Runnable { refresh() }

    init {
        text = ClockFormat.hhmm(System.currentTimeMillis())
        setTextColor(ContextCompat.getColor(context, R.color.m3_text_secondary))
        fontFeatureSettings = "tnum"
        isFocusable = false
        isClickable = false
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!receiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_TIME_TICK)
                addAction(Intent.ACTION_TIME_CHANGED)
                addAction(Intent.ACTION_TIMEZONE_CHANGED)
            }
            context.registerReceiver(receiver, filter)
            receiverRegistered = true
        }
        refresh()
    }

    override fun onDetachedFromWindow() {
        if (receiverRegistered) {
            try {
                context.unregisterReceiver(receiver)
            } catch (_: IllegalArgumentException) {
                // 已反注册（系统销毁窗/重复 detach）——安全忽略
            }
            receiverRegistered = false
        }
        removeCallbacks(tickRunnable)
        super.onDetachedFromWindow()
    }

    private fun refresh() {
        val now = System.currentTimeMillis()
        text = ClockFormat.hhmm(now)
        removeCallbacks(tickRunnable)
        if (isAttachedToWindow) {
            val delay = 60_000L - now % 60_000L + 50L
            postDelayed(tickRunnable, delay)
        }
    }
}
