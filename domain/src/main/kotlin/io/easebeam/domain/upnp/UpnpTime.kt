package io.easebeam.domain.upnp

import java.util.Locale

/**
 * UPnP 时间格式（H:MM:SS，可带小数秒）与毫秒互转。
 * 手机进度条、Seek 单位 REL_TIME 都用这个格式。
 */
object UpnpTime {

    /**
     * IEEE-754 double 边界：`Long.MAX_VALUE / 1000L` 转为 double 后向上舍入为
     * `9_223_372_036_854_776.0`，故采用严格小于（`s >= MAX_SAFE_SECONDS` 返回 null）。
     */
    private const val MAX_SAFE_SECONDS = (Long.MAX_VALUE / 1000L).toDouble()

    fun formatMs(ms: Long): String {
        if (ms < 0) return "0:00:00"
        val totalSec = ms / 1000
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        // G-3：必须用 Locale.US 固化拉丁数字——"%02d".format 默认走 locale 的
        // 本地化数字（Formatter 按 locale 的 zero digit 本地化 %d 输出），设备系统
        // 语言为 ar/fa 等非拉丁 locale 时会产出 ٠١٢٣ 类本地数字，破坏 UPnP
        // H:MM:SS 协议格式（sender 解析 Seek Target/进度直接失败）。与 app 层
        // PlayerActivity.formatHms 的既有做法一致。
        return "$h:${String.format(Locale.US, "%02d", m)}:${String.format(Locale.US, "%02d", s)}"
    }

    /** 解析 "1:23:45"、"0:00:12.500"；非法或 NOT_IMPLEMENTED 返回 null */
    fun parseHmsToMs(value: String?): Long? {
        val v = value?.trim() ?: return null
        if (v.isEmpty() || v.equals("NOT_IMPLEMENTED", true) || v.equals("UNINITIALIZED", true)) return null
        val parts = v.split(":")
        if (parts.size !in 2..3) return null
        val h = if (parts.size == 3) parts[0].toLongOrNull() ?: return null else 0L
        val m = parts[parts.size - 2].toLongOrNull() ?: return null
        val secPart = parts.last()
        val s = secPart.toDoubleOrNull() ?: return null
        if (h < 0 || m < 0 || s < 0 || !s.isFinite()) return null
        if (h > Long.MAX_VALUE / 3600_000L || m > Long.MAX_VALUE / 60_000L || s >= MAX_SAFE_SECONDS) {
            return null
        }
        val hMs = h * 3600_000L
        val mMs = m * 60_000L
        val sMs = (s * 1000.0).toLong()
        if (hMs > Long.MAX_VALUE - mMs) return null
        val hmMs = hMs + mMs
        if (hmMs > Long.MAX_VALUE - sMs) return null
        return hmMs + sMs
    }

    /**
     * 解析 UPnP Seek `REL_TIME`（BUG-BB-03）：在 [parseHmsToMs] 基础上严格校验
     * 分钟与秒字段范围（3 段时 m/s 均需 <60；2 段时 s 需 <60），拒绝如 `99:99:99`。
     */
    fun parseRelTimeToMs(value: String?): Long? {
        val ms = parseHmsToMs(value) ?: return null
        val parts = value!!.trim().split(":")
        val m = parts[parts.size - 2].toLongOrNull() ?: return null
        val s = parts.last().toDoubleOrNull() ?: return null
        if (s >= 60.0) return null
        if (parts.size == 3 && m >= 60L) return null
        return ms
    }
}
