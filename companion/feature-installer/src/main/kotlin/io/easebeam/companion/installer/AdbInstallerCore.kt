package io.easebeam.companion.installer

import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.ZipFile

/**
 * 直装版安装助手纯逻辑校验核心（便于单测完整覆盖篡改拒装与包体校验）。
 */
object AdbInstallerCore {

    const val CODEC_PACKAGE = "io.easebeam.codec"
    const val NOTICE_VERSION = "2026-12-25-v1"

    fun resolveMirrorUrl(rawUrl: String, mirrorPrefix: String): String {
        val cleanUrl = rawUrl.trim()
        val prefix = mirrorPrefix.trim().trimEnd('/')
        if (prefix.isEmpty()) return cleanUrl
        if (!cleanUrl.startsWith("https://github.com/") && !cleanUrl.startsWith("https://raw.githubusercontent.com/")) {
            return cleanUrl
        }
        return "$prefix/$cleanUrl"
    }

    fun sha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return toHex(md.digest())
    }

    fun sha256Hex(input: InputStream): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(16 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            md.update(buf, 0, n)
        }
        return toHex(md.digest())
    }

    fun verifyDigestAndCert(
        actualFileSha256: String,
        expectedFileSha256: String,
        actualCertSha256: String,
        pinnedOfficialCertSha256: String,
    ): String? {
        val expDigest = expectedFileSha256.trim().lowercase().replace(":", "")
        val actDigest = actualFileSha256.trim().lowercase().replace(":", "")
        if (expDigest.length != 64) return "缺少有效的官方 SHA-256 校验值，已拒绝安装"
        if (actDigest != expDigest) return "APK SHA-256 校验不匹配（可能被篡改或下载不完整），已拒绝安装"

        val pinCert = pinnedOfficialCertSha256.trim().lowercase().replace(":", "")
        val actCert = actualCertSha256.trim().lowercase().replace(":", "")
        if (pinCert.length != 64) return "当前直装版未注入官方发布签名指纹，正式发行包禁止跳过签名校验"
        if (actCert != pinCert) return "APK 签名证书指纹与官方不匹配，已拒绝安装"
        return null
    }

    fun validateCodecPackArchive(apkFile: File, expectedPackage: String, targetAbi: String): String? {
        if (expectedPackage != CODEC_PACKAGE) return "包名不匹配：$expectedPackage（期望 $CODEC_PACKAGE）"
        if (!apkFile.exists() || apkFile.length() == 0L) return "解码包 APK 不存在或为空"
        return try {
            ZipFile(apkFile).use { zip ->
                val hasNotice = zip.getEntry("assets/NOTICE.txt") != null
                val hasLgpl = zip.getEntry("assets/COPYING.LGPLv2.1") != null
                if (!hasNotice || !hasLgpl) return "解码包缺少 LGPL 合规资产（NOTICE.txt / COPYING.LGPLv2.1）"
                val libEntry = "lib/$targetAbi/libeasebeam_codec.so"
                if (zip.getEntry(libEntry) == null) {
                    val foundAbis = zip.entries().asSequence()
                        .map { it.name }
                        .filter { it.startsWith("lib/") && it.endsWith("/libeasebeam_codec.so") }
                        .map { it.removePrefix("lib/").substringBefore('/') }
                        .distinct()
                        .toList()
                    return if (foundAbis.isEmpty()) "解码包不包含 libeasebeam_codec.so"
                    else "解码包架构不匹配：电视为 $targetAbi，包内仅含 ${foundAbis.joinToString()}"
                }
                null
            }
        } catch (t: Throwable) {
            "解码包 APK 解析失败：${t.message ?: t.javaClass.simpleName}"
        }
    }

    private fun toHex(bytes: ByteArray): String {
        val hex = "0123456789abcdef"
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = hex[v ushr 4]
            out[i * 2 + 1] = hex[v and 0x0F]
        }
        return String(out)
    }
}
