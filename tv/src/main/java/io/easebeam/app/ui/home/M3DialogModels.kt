package io.easebeam.app.ui.home

import io.easebeam.app.live.model.LiveSource
import io.easebeam.app.live.parse.LiveSourceValidator

/**
 * 添加服务器表单校验纯模型（M3-W2 Task 5 Step 1，plan「host 非空/端口 1-65535/协议枚举
 * 五项 SMB/WEBDAV/FTP/SFTP/NFS+RTSP 单字段」）：校验口径照 M2 AddServerDialog 现状零变更
 * （buildConfig 实码：host 空白显红第一闸 → RTSP rtsp:// 前缀第二闸 → 端口
 * `toIntOrNull()?.coerceIn(1, 65535) ?: defaultPort(t)`——非法回落预填默认值，显红不拒存）。
 * 纯 Kotlin 零 Android import（JVM 可测，M3DialogModelTest ground truth）。
 *
 * 协议枚举钉面（plan Step 1）：五项表单协议+RTSP 单字段——DLNA 不进手动表单（M3 主页
 * DLNA 走发现流，spec §4.1 发现分区），较 M2 AddServerDialog 七协议轮播收窄为 plan 钉面
 * 六值（披露见 TDR）。
 */
object M3DialogModel {

    /** 表单协议（轮播序=枚举序；RTSP 单字段——host 即完整 rtsp:// 地址，端口/凭据隐藏）。 */
    enum class Protocol { SMB, WEBDAV, FTP, SFTP, NFS, RTSP }

    /** RTSP=单字段（仅 host 行——AddServerDialog.applyType noFields 同构）。 */
    fun isSingleField(p: Protocol): Boolean = p == Protocol.RTSP

    /**
     * host 校验：非空（现状第一闸）；RTSP 追加 rtsp:// 前缀（现状第二闸）；
     * 非 RTSP 协议拒绝非法纯数字点分 IPv4（如 10.0.2.28765 / 999.1.2.3 / 1.2.3）。
     */
    fun validateHost(raw: String, p: Protocol): Boolean {
        val host = raw.trim()
        if (host.isEmpty()) return false
        if (p == Protocol.RTSP) return host.startsWith(RTSP_SCHEME, ignoreCase = true)
        if (DOTTED_NUMERIC_REGEX.matches(host)) {
            val parts = host.split('.')
            if (parts.size != 4) return false
            return parts.all { part ->
                val v = part.toIntOrNull() ?: return@all false
                v in 0..255
            }
        }
        return true
    }

    private val DOTTED_NUMERIC_REGEX = Regex("^\\d+(\\.\\d+)+$")

    /** 端口值域校验（plan Step 1 钉面 1-65535；null=无值）。 */
    fun validPort(port: Int?): Boolean = port != null && port in MIN_PORT..MAX_PORT

    /**
     * 端口文本落库口径（现状零变更）：`toIntOrNull()?.coerceIn(1, 65535) ?: defaultPort`
     * ——非数字/空白回落类型默认端口，越界值钳回 1-65535（现状 coerce 语义，不拒存）。
     */
    fun resolvePort(raw: String, p: Protocol): Int =
        raw.trim().toIntOrNull()?.coerceIn(MIN_PORT, MAX_PORT) ?: defaultPort(p)

    /** 端口预填表（AddServerDialog.defaultPort 现状平移；RTSP 无端口字段返回 0 不可达）。 */
    fun defaultPort(p: Protocol): Int = when (p) {
        Protocol.SMB -> 445
        Protocol.WEBDAV -> 80 // https 开=443 的预填糖不进 M3 简化表单——TLS 恒由端口 443 判定（WebDavBrowser.buildUrl 口径）
        Protocol.FTP -> 21
        Protocol.SFTP -> 22
        Protocol.NFS -> 2049
        Protocol.RTSP -> 0 // 端口含在 rtsp:// URL 内
    }

    /**
     * 缓存占用 MB 格式化（W5 T5 设置面「缓存」行 value；纯函数 JVM 可测，plan 钉面）：
     * <1KB → "0 B"（空目录=「0 B」）；其余恒 MB 一位小数表述（>1024MB 亦 MB，不做 GB
     * 升位——设置行 value 单行语义）；<0.1MB 零头不落 "0.0 MB" 假零值，落 "< 0.1 MB"
     * （诚实边界）。Locale.US 钉死小数点（纯格式化非文案键，不进字体子集面）。
     */
    fun formatCacheBytes(bytes: Long): String {
        if (bytes < BYTES_PER_KB) return "0 B"
        val mb = bytes / (BYTES_PER_KB * BYTES_PER_KB.toDouble())
        return String.format(java.util.Locale.US, "%.1f MB", mb)
            .takeUnless { it == "0.0 MB" } ?: "< 0.1 MB"
    }

    // ------------------------------------------------------------ 直播源管理表单模型（A2.2）

    /** 直播源表单原始输入（名称/订阅地址/EPG/高级头字段；纯数据，UI 与模型解耦）。 */
    data class LiveFormInput(
        val name: String = "",
        val url: String = "",
        val epgUrl: String = "",
        val userAgent: String = "",
        val referer: String = "",
    )

    /** 直播源表单校验错误（映射中文文案在 M3Dialogs.liveFormErrorRes，纯模型零 Android）。 */
    enum class LiveFormError {
        NAME_REQUIRED,
        NAME_TOO_LONG,
        URL_REQUIRED,
        URL_INVALID,
        EPG_INVALID,
        UA_INVALID,
        UA_TOO_LONG,
        REFERER_INVALID,
        REFERER_TOO_LONG,
    }

    /**
     * 表单保存前的导入/预览回调结果（A2.2 定义；A2.3 由 LiveSourceRepository 填充）：
     * - 成功：`error==null`，携带解析计数与订阅源自带 EPG 建议（仅建议，不自动拉取）；
     * - 失败：`error` 为中文人话原因（如「连接超时」），表单显红且不保存。
     */
    data class LivePreviewResult(
        val channelCount: Int = 0,
        val groupCount: Int = 0,
        val epgSuggestions: List<String> = emptyList(),
        val error: String? = null,
    ) {
        val ok: Boolean get() = error == null

        companion object {
            fun success(
                channelCount: Int,
                groupCount: Int,
                epgSuggestions: List<String> = emptyList(),
            ): LivePreviewResult = LivePreviewResult(
                channelCount = channelCount,
                groupCount = groupCount,
                epgSuggestions = epgSuggestions,
            )

            fun failure(message: String): LivePreviewResult = LivePreviewResult(error = message)
        }
    }

    /**
     * 直播源表单校验（spec §3.1/§3.2）：
     * - 名称必填、trim 后 ≤40 字；
     * - 订阅地址必填、http/https、严格 host 非 loopback（复用 A1.1 [LiveSourceValidator]）；
     * - EPG 可选；非空时 http/https 严格 host 校验；
     * - User-Agent / Referer 各 ≤512 字符且拒绝 CR/LF 及任何控制字符。
     * 返回 null 表示通过；错误顺序固定（名称→地址→EPG→UA→Referer）。
     */
    fun validateLiveSourceForm(input: LiveFormInput): LiveFormError? {
        val name = input.name.trim()
        if (name.isEmpty()) return LiveFormError.NAME_REQUIRED
        if (name.codePointCount(0, name.length) > LIVE_NAME_MAX) return LiveFormError.NAME_TOO_LONG

        val url = input.url.trim()
        if (url.isEmpty()) return LiveFormError.URL_REQUIRED
        if (!LiveSourceValidator.validateSourceUrl(url)) return LiveFormError.URL_INVALID

        val epg = input.epgUrl.trim()
        if (epg.isNotEmpty() && !LiveSourceValidator.validateEpgUrl(epg)) {
            return LiveFormError.EPG_INVALID
        }

        if (hasHeaderControlChar(input.userAgent)) return LiveFormError.UA_INVALID
        if (input.userAgent.trim().codePointCount(0, input.userAgent.trim().length) > LIVE_HEADER_MAX) {
            return LiveFormError.UA_TOO_LONG
        }
        if (hasHeaderControlChar(input.referer)) return LiveFormError.REFERER_INVALID
        if (input.referer.trim().codePointCount(0, input.referer.trim().length) > LIVE_HEADER_MAX) {
            return LiveFormError.REFERER_TOO_LONG
        }
        return null
    }

    /**
     * 由表单构造待保存 [LiveSource]（纯函数）：
     * - 新增用 [newId]；编辑保留 [initial] 的 id 及既有缓存/记忆字段（只覆盖表单五字段）；
     * - 文本 trim；EPG/UA/Referer 空串归一为 null（用户清空预填 EPG = epgUrl null）。
     */
    fun buildLiveSource(
        initial: LiveSource?,
        input: LiveFormInput,
        newId: String,
    ): LiveSource {
        val base = initial ?: LiveSource(id = newId, name = "", url = "")
        return base.copy(
            name = input.name.trim(),
            url = input.url.trim(),
            epgUrl = input.epgUrl.trim().ifEmpty { null },
            userAgent = input.userAgent.trim().ifEmpty { null },
            referer = input.referer.trim().ifEmpty { null },
        )
    }

    private fun hasHeaderControlChar(raw: String): Boolean = raw.any { ch ->
        val code = ch.code
        code < 0x20 || code == 0x7F || code in 0x80..0x9F
    }

    private const val BYTES_PER_KB = 1024L
    private const val RTSP_SCHEME = "rtsp://"
    private const val MIN_PORT = 1
    private const val MAX_PORT = 65535
    const val LIVE_NAME_MAX = 40
    const val LIVE_HEADER_MAX = 512
}
