package io.easebeam.companion.installer

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dadb.Dadb
import io.easebeam.companion.contract.ConfigValidator
import io.easebeam.companion.contract.InstallerEntryPoint
import io.easebeam.companion.ui.LocalEaseBeamPalette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * 仅限 Android `direct` 开源直装版编译的无线 ADB 安装助手。
 *
 * 合规边界：
 * - 不内置预编译 FFmpeg 或解码包下载 URL；
 * - 解码包必须由用户从本地文件（SAF）或局域网 PC HTTP 地址选取，并完整滚动勾选风险告知协议；
 * - 逸映主 APK 下载支持自定义中国镜像前缀，强制校验 SHA-256 + 官方发布签名指纹；
 * - 本模块绝不会被 `store` 或 iOS App Store 产物引用。
 */
class AdbInstallerEntryPoint : InstallerEntryPoint {
    override val supportsDirectAdbInstall: Boolean = true

    @Composable
    override fun RenderInstallerCard() {
        val ctx = LocalContext.current
        val palette = LocalEaseBeamPalette.current
        val scope = rememberCoroutineScope()

        var tvHost by remember { mutableStateOf("") }
        var tvPort by remember { mutableStateOf("5555") }
        var tvAbi by remember { mutableStateOf("") }
        var mirrorPrefix by remember { mutableStateOf("") }
        var tvApkUrl by remember { mutableStateOf("") }
        var expectedSha256 by remember { mutableStateOf("") }
        var codecLanUrl by remember { mutableStateOf("") }
        var statusMsg by remember { mutableStateOf("提示：请先在电视开启开发者选项与无线调试（Android 9/10 通常为 5555 端口）；安装完成后建议关闭调试。") }
        var busy by remember { mutableStateOf(false) }
        var pendingCodecFile by remember { mutableStateOf<File?>(null) }
        var showCodecNotice by remember { mutableStateOf(false) }

        val pickCodecLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.OpenDocument(),
        ) { uri: Uri? ->
            if (uri == null) return@rememberLauncherForActivityResult
            scope.launch {
                val copied = withContext(Dispatchers.IO) { copyUriToTemp(ctx, uri, "codecpack_picked.apk") }
                if (copied == null) {
                    statusMsg = "读取本地 APK 失败"
                } else {
                    pendingCodecFile = copied
                    showCodecNotice = true
                }
            }
        }

        Surface(
            color = palette.surface,
            shape = RoundedCornerShape(20.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("无线 ADB 安装助手", style = MaterialTheme.typography.titleMedium, color = palette.textPrimary)
                    Surface(color = palette.accentDim, shape = RoundedCornerShape(10.dp)) {
                        Text(
                            "仅直装版",
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.accentReadable,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = tvHost,
                        onValueChange = { tvHost = it.trim() },
                        label = { Text("电视 IP") },
                        singleLine = true,
                        modifier = Modifier.weight(1.7f),
                    )
                    OutlinedTextField(
                        value = tvPort,
                        onValueChange = { tvPort = it.filter(Char::isDigit).take(5) },
                        label = { Text("端口") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        enabled = !busy && tvHost.isNotBlank(),
                        onClick = {
                            scope.launch {
                                busy = true
                                statusMsg = "正在连接 $tvHost:$tvPort 并读取 ABI…"
                                val result = withContext(Dispatchers.IO) {
                                    runCatching {
                                        Dadb.create(tvHost, tvPort.toIntOrNull() ?: 5555).use { adb ->
                                            adb.shell("getprop ro.product.cpu.abi").output.trim()
                                        }
                                    }
                                }
                                busy = false
                                result.onSuccess { abi ->
                                    tvAbi = abi
                                    statusMsg = "连接成功 · 电视架构：$abi"
                                }.onFailure { err ->
                                    statusMsg = "ADB 连接失败：${err.message ?: err.javaClass.simpleName}"
                                }
                            }
                        },
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                    ) { Text("探测架构") }
                }

                OutlinedTextField(
                    value = mirrorPrefix,
                    onValueChange = { mirrorPrefix = it },
                    label = { Text("中国镜像前缀（可选，仅用于 GitHub）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = tvApkUrl,
                    onValueChange = { tvApkUrl = it },
                    label = { Text("逸映 TV APK 地址（HTTPS）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = expectedSha256,
                    onValueChange = { expectedSha256 = it },
                    label = { Text("官方 SHA-256 校验值（64 位 hex，必填）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Button(
                    enabled = !busy && tvHost.isNotBlank() && tvApkUrl.isNotBlank(),
                    onClick = {
                        scope.launch {
                            busy = true
                            val finalUrl = AdbInstallerCore.resolveMirrorUrl(tvApkUrl, mirrorPrefix)
                            statusMsg = "正在下载并校验逸映 TV APK…"
                            val out = withContext(Dispatchers.IO) {
                                downloadVerifyAndInstallTv(ctx, tvHost, tvPort.toIntOrNull() ?: 5555, finalUrl, expectedSha256)
                            }
                            busy = false
                            statusMsg = out
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = palette.accent),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) { Text("下载、校验并安装逸映 TV") }

                Text("外置解码包（须自行编译，绝不内置下载）", style = MaterialTheme.typography.titleSmall, color = palette.textPrimary)
                OutlinedTextField(
                    value = codecLanUrl,
                    onValueChange = { codecLanUrl = it },
                    label = { Text("局域网 PC HTTP 地址（codec/serve_local.py）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        enabled = !busy,
                        onClick = { pickCodecLauncher.launch(arrayOf("application/vnd.android.package-archive")) },
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                    ) { Text("选本地 APK") }
                    Button(
                        enabled = !busy && codecLanUrl.isNotBlank(),
                        onClick = {
                            scope.launch {
                                busy = true
                                statusMsg = "正在从局域网拉取解码包…"
                                val file = withContext(Dispatchers.IO) { fetchLanCodecPack(ctx, codecLanUrl) }
                                busy = false
                                if (file.isSuccess) {
                                    pendingCodecFile = file.getOrNull()
                                    showCodecNotice = true
                                } else {
                                    statusMsg = "拉取失败：${file.exceptionOrNull()?.message}"
                                }
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = palette.accent),
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                    ) { Text("从局域网拉取") }
                }

                Text(statusMsg, style = MaterialTheme.typography.bodySmall, color = palette.textSecondary)
            }
        }

        if (showCodecNotice && pendingCodecFile != null) {
            CodecNoticeDialog(
                onDismiss = {
                    showCodecNotice = false
                    pendingCodecFile?.delete()
                    pendingCodecFile = null
                },
                onConfirmed = {
                    val file = pendingCodecFile ?: return@CodecNoticeDialog
                    showCodecNotice = false
                    ctx.getSharedPreferences("easebeam_installer", Context.MODE_PRIVATE).edit()
                        .putLong("codec_notice_accepted_ms", System.currentTimeMillis())
                        .putString("codec_notice_version", AdbInstallerCore.NOTICE_VERSION)
                        .apply()
                    scope.launch {
                        busy = true
                        statusMsg = "正在校验并推送解码包到电视…"
                        val res = withContext(Dispatchers.IO) {
                            verifyAndInstallCodec(ctx, tvHost, tvPort.toIntOrNull() ?: 5555, file, tvAbi)
                        }
                        file.delete()
                        pendingCodecFile = null
                        busy = false
                        statusMsg = res
                    }
                },
            )
        }
    }

    @Composable
    private fun CodecNoticeDialog(onDismiss: () -> Unit, onConfirmed: () -> Unit) {
        val palette = LocalEaseBeamPalette.current
        val scroll = rememberScrollState()
        var checked by remember { mutableStateOf(false) }
        val reachedBottom = scroll.value >= (scroll.maxValue - 20).coerceAtLeast(0)

        AlertDialog(
            onDismissRequest = onDismiss,
            containerColor = palette.surface,
            title = { Text("外置解码包安装须知与风险告知", color = palette.textPrimary) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Column(modifier = Modifier.heightIn(max = 220.dp).verticalScroll(scroll)) {
                        Text(
                            "1. 本解码包（io.easebeam.codec）基于 LGPL-2.1-or-later 的 FFmpeg 源码，由您自行在本地/PC/Docker 编译生成。\n\n" +
                                "2. 本仓库与本应用不托管、不打包、不分发任何预编译 FFmpeg 二进制库。\n\n" +
                                "3. 涉及 HEVC、DTS、Dolby AC-3 / EAC-3 / TrueHD 等编解码标准的专利许可与地区合规义务，本软件不授予任何专利许可，相关风险与责任由使用者自行评估与承担。\n\n" +
                                "4. 安装完成后，请立即前往电视系统设置关闭开发者模式/无线调试，确保家庭局域网安全。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = palette.textSecondary,
                        )
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().clickable(enabled = reachedBottom) { checked = !checked },
                    ) {
                        Checkbox(checked = checked, enabled = reachedBottom, onCheckedChange = { checked = it })
                        Text(
                            if (reachedBottom) "我已阅读并理解上述全部风险与许可条款" else "请先滑到底部阅读全部条款",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (reachedBottom) palette.textPrimary else palette.textTertiary,
                        )
                    }
                }
            },
            dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
            confirmButton = {
                Button(
                    onClick = onConfirmed,
                    enabled = reachedBottom && checked,
                    colors = ButtonDefaults.buttonColors(containerColor = palette.accent),
                ) { Text("确认安装") }
            },
        )
    }

    private fun downloadVerifyAndInstallTv(
        ctx: Context,
        host: String,
        port: Int,
        url: String,
        expectedSha: String,
    ): String {
        if (!url.startsWith("https://")) return "安全要求：逸映主 APK 仅允许通过 HTTPS 下载"
        val tmp = File(ctx.cacheDir, "tv_download.apk")
        return try {
            val client = OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()
            client.newCall(Request.Builder().url(url).build()).execute().use { resp ->
                if (!resp.isSuccessful) return "下载失败：HTTP ${resp.code}"
                val body = resp.body ?: return "下载内容为空"
                tmp.outputStream().use { out -> body.byteStream().copyTo(out) }
            }
            val actualSha = AdbInstallerCore.sha256Hex(tmp)
            val actualCert = extractCertSha256(ctx, tmp) ?: return "无法解析下载 APK 签名，已拒绝安装"
            val err = AdbInstallerCore.verifyDigestAndCert(actualSha, expectedSha, actualCert, BuildConfig.OFFICIAL_TV_CERT_SHA256)
            if (err != null) return err

            Dadb.create(host, port).use { adb -> adb.install(tmp) }
            "安装成功！请关闭电视开发者调试，回到「设备」页通过 mDNS 配对使用。"
        } catch (t: Throwable) {
            "安装失败：${t.message ?: t.javaClass.simpleName}"
        } finally {
            tmp.delete()
        }
    }

    private fun fetchLanCodecPack(ctx: Context, url: String): Result<File> = runCatching {
        val parsed = java.net.URI(url.trim())
        val host = parsed.host ?: error("无效 URL")
        require(parsed.scheme == "http" || parsed.scheme == "https") { "仅支持 http/https" }
        require(ConfigValidator.isPrivateLanHost(host)) { "仅允许从局域网私网地址拉取自编译解码包" }
        val tmp = File(ctx.cacheDir, "codecpack_lan.apk")
        val client = OkHttpClient.Builder().connectTimeout(6, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()
        client.newCall(Request.Builder().url(url.trim()).build()).execute().use { resp ->
            if (!resp.isSuccessful) error("HTTP ${resp.code}")
            resp.body?.byteStream()?.use { input -> tmp.outputStream().use { out -> input.copyTo(out) } } ?: error("空响应")
        }
        tmp
    }

    private fun verifyAndInstallCodec(ctx: Context, host: String, port: Int, file: File, knownAbi: String): String {
        if (host.isBlank()) return "请先填写电视 IP"
        return try {
            val pkgInfo = ctx.packageManager.getPackageArchiveInfo(file.absolutePath, 0)
                ?: return "无法解析解码包 APK"
            Dadb.create(host, port).use { adb ->
                val abi = knownAbi.ifBlank { adb.shell("getprop ro.product.cpu.abi").output.trim() }
                val err = AdbInstallerCore.validateCodecPackArchive(file, pkgInfo.packageName, abi)
                if (err != null) return err
                adb.install(file)
            }
            "解码包安装成功！请关闭电视开发者调试。首次使用时在电视「设置 → 解码包」核对签名并信任即可。"
        } catch (t: Throwable) {
            "解码包安装失败：${t.message ?: t.javaClass.simpleName}"
        }
    }

    private fun copyUriToTemp(ctx: Context, uri: Uri, name: String): File? = runCatching {
        val out = File(ctx.cacheDir, name)
        ctx.contentResolver.openInputStream(uri)?.use { input ->
            out.outputStream().use { os -> input.copyTo(os) }
        } ?: return null
        out
    }.getOrNull()

    @Suppress("DEPRECATION")
    private fun extractCertSha256(ctx: Context, apk: File): String? = runCatching {
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }
        val info = ctx.packageManager.getPackageArchiveInfo(apk.absolutePath, flags) ?: return null
        val sig = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.apkContentsSigners?.firstOrNull()
        } else {
            info.signatures?.firstOrNull()
        } ?: return null
        val digest = MessageDigest.getInstance("SHA-256").digest(sig.toByteArray())
        digest.joinToString("") { "%02x".format(it) }
    }.getOrNull()
}
