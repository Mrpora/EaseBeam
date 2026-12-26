package io.easebeam.app.codec

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import dalvik.system.PathClassLoader
import io.easebeam.app.Prefs
import java.security.MessageDigest

/**
 * 外置解码包（M11）：独立安装的 `io.easebeam.codec` APK（用户自行导入），内纯 LGPL
 * FFmpeg 动态库 + 本方转码桥。主 APK 不打包任何 copyleft 解码二进制。
 *
 * 加载方式：用 `PathClassLoader(dexPath=解码包 APK, librarySearchPath=其 nativeLibraryDir)`
 * 加载 `io.easebeam.codec.Bridge`，JNI 库在该 classloader 的命名空间内解析依赖，
 * 不依赖从应用私有目录加载 .so 的反射 hack；用户可卸载/替换解码包（LGPL 可替换要求）。
 *
 * B-04 TOFU 签名固定：不硬编码任何开发密钥；首次使用或签名变更时须由用户在
 * 「设置 → 解码包」核对 SHA-256 指纹后显式点击「信任并启用」才允许加载，
 * 同时保留 100% LGPL 动态链接可替换性。
 */
object CodecPack {
    private const val TAG = "CodecPack"
    const val PACKAGE = "io.easebeam.codec"

    enum class TrustState {
        TRUSTED,
        UNTRUSTED_FIRST_USE,
        TRUSTED_MISMATCH,
    }

    data class Info(
        val packageName: String,
        val versionName: String,
        val lastUpdateTime: Long,
        val abi: String,
        val apkPath: String,
        val libDir: String,
        val signingSha256: String? = null,
    )

    /** 是否已安装解码包（不加载 native，仅查 PackageManager）。 */
    fun info(context: Context): Info? {
        val pm = context.packageManager
        return try {
            val pi = pm.getPackageInfo(PACKAGE, 0)
            val ai = pi.applicationInfo ?: return null
            Info(
                packageName = PACKAGE,
                versionName = pi.versionName ?: "unknown",
                lastUpdateTime = pi.lastUpdateTime,
                abi = Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown",
                apkPath = ai.sourceDir,
                libDir = ai.nativeLibraryDir ?: "",
                signingSha256 = signingCertSha256(context),
            )
        } catch (_: PackageManager.NameNotFoundException) {
            null
        } catch (t: Throwable) {
            Log.w(TAG, "query package failed: ${t.javaClass.simpleName}")
            null
        }
    }

    /**
     * 计算已安装 `io.easebeam.codec` 签名证书的 SHA-256（小写 64 位 hex）。
     * API 28+ 走 `GET_SIGNING_CERTIFICATES`，API 21–27 走 `GET_SIGNATURES`。
     * 单签名与 `apksigner --print-certs` 完全一致；多签名按排序摘要再哈希保证稳定。
     */
    fun signingCertSha256(context: Context): String? {
        val pm = context.packageManager
        return try {
            val certsBytes: List<ByteArray> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val pi = pm.getPackageInfo(PACKAGE, PackageManager.GET_SIGNING_CERTIFICATES)
                val si = pi.signingInfo ?: return null
                val sigs = if (si.hasMultipleSigners()) si.apkContentsSigners else si.signingCertificateHistory
                sigs?.map { it.toByteArray() } ?: return null
            } else {
                @Suppress("DEPRECATION")
                val pi = pm.getPackageInfo(PACKAGE, PackageManager.GET_SIGNATURES)
                @Suppress("DEPRECATION")
                pi.signatures?.map { it.toByteArray() } ?: return null
            }
            if (certsBytes.isEmpty()) return null
            if (certsBytes.size == 1) {
                sha256Hex(certsBytes[0])
            } else {
                val sorted = certsBytes.map { sha256Hex(it) }.sorted().joinToString("|")
                sha256Hex(sorted.toByteArray(Charsets.UTF_8))
            }
        } catch (_: PackageManager.NameNotFoundException) {
            null
        } catch (t: Throwable) {
            Log.w(TAG, "query signing cert failed: ${t.javaClass.simpleName}")
            null
        }
    }

    /** 纯函数：对比已安装签名摘要与用户已信任签名摘要（常量时间比较）。 */
    fun trustState(installedSha256: String?, trustedSha256: String?): TrustState {
        val installed = normalizeFingerprint(installedSha256) ?: return TrustState.UNTRUSTED_FIRST_USE
        val trusted = normalizeFingerprint(trustedSha256) ?: return TrustState.UNTRUSTED_FIRST_USE
        val match = MessageDigest.isEqual(
            installed.toByteArray(Charsets.US_ASCII),
            trusted.toByteArray(Charsets.US_ASCII),
        )
        return if (match) TrustState.TRUSTED else TrustState.TRUSTED_MISMATCH
    }

    /** 格式化指纹供 TV 对话框展示（如 `aa:bb:cc:...`）。 */
    fun formatFingerprint(sha256Hex: String?): String {
        val norm = normalizeFingerprint(sha256Hex) ?: return "-"
        return norm.chunked(2).joinToString(":")
    }

    private fun normalizeFingerprint(raw: String?): String? =
        raw?.trim()?.lowercase()?.replace(":", "")?.replace(" ", "")?.takeIf { it.isNotEmpty() }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val hex = CharArray(digest.size * 2)
        val chars = "0123456789abcdef"
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            hex[i * 2] = chars[v ushr 4]
            hex[i * 2 + 1] = chars[v and 0x0F]
        }
        return String(hex)
    }
}

/** 一次可用的解码包桥会话；`transcode` / `transcodeWithToken` 阻塞调用方线程直到会话结束/停止。 */
class CodecPackSession private constructor(
    val version: String,
    private val bridgeClass: Class<*>,
) {
    private val transcodeMethod = bridgeClass.getMethod(
        "transcode",
        Int::class.javaPrimitiveType,
        Int::class.javaPrimitiveType,
    )
    private val transcodeWithTokenMethod = runCatching {
        bridgeClass.getMethod(
            "transcodeWithToken",
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            String::class.java,
        )
    }.getOrNull()
    private val stopMethod = bridgeClass.getMethod("stop")

    private val audioOpenMethod = runCatching {
        bridgeClass.getMethod(
            "audioOpen",
            String::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            ByteArray::class.java,
        )
    }.getOrNull()
    private val audioDecodeMethod = runCatching {
        bridgeClass.getMethod(
            "audioDecode",
            Long::class.javaPrimitiveType,
            ByteArray::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        )
    }.getOrNull()
    private val audioFlushMethod = runCatching {
        bridgeClass.getMethod("audioFlush", Long::class.javaPrimitiveType)
    }.getOrNull()
    private val audioGetSampleRateMethod = runCatching {
        bridgeClass.getMethod("audioGetSampleRate", Long::class.javaPrimitiveType)
    }.getOrNull()
    private val audioGetChannelsMethod = runCatching {
        bridgeClass.getMethod("audioGetChannels", Long::class.javaPrimitiveType)
    }.getOrNull()
    private val audioCloseMethod = runCatching {
        bridgeClass.getMethod("audioClose", Long::class.javaPrimitiveType)
    }.getOrNull()

    /** 解码桥是否支持 B-05 回环鉴权 token。 */
    val supportsTokenAuth: Boolean get() = transcodeWithTokenMethod != null

    /** 解码桥是否支持纯音频 PCM 软解 ABI（ExoPlayer 直播与 VOD 音频直通渲染）。 */
    val supportsAudioDecoder: Boolean
        get() = audioOpenMethod != null &&
            audioDecodeMethod != null &&
            audioFlushMethod != null &&
            audioGetSampleRateMethod != null &&
            audioGetChannelsMethod != null &&
            audioCloseMethod != null

    fun audioOpen(codecName: String, sampleRate: Int, channels: Int, extradata: ByteArray?): Long {
        val m = audioOpenMethod ?: return 0L
        return (m.invoke(null, codecName, sampleRate, channels, extradata) as? Long) ?: 0L
    }

    fun audioDecode(handle: Long, data: ByteArray, offset: Int, length: Int): ByteArray? {
        val m = audioDecodeMethod ?: return null
        return m.invoke(null, handle, data, offset, length) as? ByteArray
    }

    fun audioFlush(handle: Long) {
        audioFlushMethod?.let { runCatching { it.invoke(null, handle) } }
    }

    fun audioGetSampleRate(handle: Long): Int {
        val m = audioGetSampleRateMethod ?: return 0
        return (m.invoke(null, handle) as? Int) ?: 0
    }

    fun audioGetChannels(handle: Long): Int {
        val m = audioGetChannelsMethod ?: return 0
        return (m.invoke(null, handle) as? Int) ?: 0
    }

    fun diagSnapshot(): String? = runCatching { val l = bridgeClass.classLoader ?: return@runCatching null; l.loadClass("io.easebeam.codec.DiagLog").getMethod("snapshot").invoke(null) as? String }.getOrNull(); fun audioClose(handle: Long) {
        audioCloseMethod?.let { runCatching { it.invoke(null, handle) } }
    }

    /** 阻塞（旧版无 token ABI 兜底）：输入/输出均为主应用本机回环端口。返回 0=成功，负值=错误。 */
    fun transcode(inPort: Int, outPort: Int): Int {
        val ret = transcodeMethod.invoke(null, inPort, outPort)
        return (ret as? Int) ?: -1
    }

    /** 阻塞（B-05 鉴权模式）：桥连接输入/输出端口后先发送 token + '\n'。 */
    fun transcodeWithToken(inPort: Int, outPort: Int, token: String): Int {
        val m = transcodeWithTokenMethod ?: return transcode(inPort, outPort)
        val ret = m.invoke(null, inPort, outPort, token)
        return (ret as? Int) ?: -1
    }

    /** 线程安全请求停止当前会话。 */
    private val remuxToMkvMethod = runCatching { bridgeClass.getMethod("remuxToMkv", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, String::class.java) }.getOrNull(); val supportsRemuxToMkv: Boolean get() = remuxToMkvMethod != null; fun remuxToMkv(inPort: Int, outPort: Int, token: String): Int = ((remuxToMkvMethod?.invoke(null, inPort, outPort, token)) as? Int) ?: -1; fun stop() {
        runCatching { stopMethod.invoke(null) }
    }

    enum class LoadError {
        NOT_INSTALLED,
        UNTRUSTED_FIRST_USE,
        TRUSTED_MISMATCH,
        LOAD_FAILED,
    }

    companion object {
        private const val TAG = "CodecPack"

        @Volatile
        private var cached: CodecPackSession? = null

        @Volatile
        private var cachedIdentity: String? = null

        @Volatile
        private var loadFailed = false

        /** 上次加载失败时的解码包身份；包被替换后允许重试（LGPL 可替换/用户重装场景）。 */
        @Volatile
        private var failedIdentity: String? = null

        /** 最近一次 `load()` 失败原因（供播放器区分「未安装」与「待信任/签名已变更」）。 */
        @Volatile
        var lastLoadError: LoadError? = null
            private set

        /** 加载（按包身份+签名信任状态缓存）；未安装/未信任/签名不符/加载失败返回 null。 */
        @Synchronized
        fun load(context: Context): CodecPackSession? {
            val info = CodecPack.info(context) ?: run {
                cached = null
                cachedIdentity = null
                lastLoadError = LoadError.NOT_INSTALLED
                return null
            }
            val installedSha = info.signingSha256
            val trustedSha = Prefs(context).codecPackTrustedSha256
            val state = CodecPack.trustState(installedSha, trustedSha)
            if (state != CodecPack.TrustState.TRUSTED) {
                cached = null
                cachedIdentity = null
                lastLoadError = if (state == CodecPack.TrustState.TRUSTED_MISMATCH) {
                    LoadError.TRUSTED_MISMATCH
                } else {
                    LoadError.UNTRUSTED_FIRST_USE
                }
                Log.w(TAG, "untrusted codec pack sha256=${installedSha ?: "unknown"} state=$state")
                return null
            }
            val identity = "${info.apkPath}|${info.versionName}|${info.lastUpdateTime}|${info.abi}|$installedSha"
            if (cached != null && cachedIdentity == identity) {
                lastLoadError = null
                return cached
            }
            cached = null
            cachedIdentity = null
            if (loadFailed && failedIdentity == identity) {
                lastLoadError = LoadError.LOAD_FAILED
                return null
            }
            return try {
                val loader = PathClassLoader(info.apkPath, info.libDir, CodecPackSession::class.java.classLoader)
                val cls = loader.loadClass("io.easebeam.codec.Bridge")
                val ver = cls.getMethod("version").invoke(null) as? String ?: info.versionName
                CodecPackSession(ver, cls).also {
                    cached = it
                    cachedIdentity = identity
                    loadFailed = false
                    failedIdentity = null
                    lastLoadError = null
                    Log.i(TAG, "codec pack loaded: version=$ver abi=${info.abi} tokenAuth=${it.supportsTokenAuth}")
                }
            } catch (t: Throwable) {
                loadFailed = true
                failedIdentity = identity
                lastLoadError = LoadError.LOAD_FAILED
                Log.e(TAG, "codec pack load failed: ${t.javaClass.simpleName}: ${t.message}")
                null
            }
        }

        /** 测试/重装/变更信任后允许重新加载。 */
        @Synchronized
        fun cachedDiagSnapshot(): String? = cached?.diagSnapshot(); @Synchronized fun invalidateCache() {
            cached = null
            cachedIdentity = null
            loadFailed = false
            failedIdentity = null
            lastLoadError = null
        }
    }
}
