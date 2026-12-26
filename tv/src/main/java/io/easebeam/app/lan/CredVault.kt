package io.easebeam.app.lan

import android.content.Context
import android.os.Build
import android.provider.Settings
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.security.KeyStore
import java.security.KeyStoreException
import java.security.MessageDigest
import java.security.NoSuchAlgorithmException
import java.security.NoSuchProviderException
import java.security.ProviderException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * LAN 服务器凭据加解密壳（设计 D-M2-7 决策 B）：Android Keystore AES/GCM（密钥永不落盘、
 * TEE/StrongBox 背书由系统保证），prefs 侧只存密文+IV——**明文口令任何时刻不入 prefs、
 * 不入日志**（spec §5 零遥测纪律，[ServerStore] 消费方同责）。
 *
 * prefs 条目格式（D-M2-7 钉死）：`{ciphertextB64, ivB64, algoVer}`（org.json 序列化，
 * 沿 [io.easebeam.domain.lan.LanServerConfigCodec] 的 app 层 org.json 可用惯例——Android
 * 运行时自带实现）。
 *
 * **algoVer 语义**（§9 #6 Keystore 设备碎片化口径）：
 * - `algoVer=1`：AndroidKeyStore 密钥（alias `easebeam_cred`，AES/GCM/NoPadding，
 *   KeyGenParameterSpec 需 API 23+；IV 由 Keystore 随机生成 12B 随密文存条目）；
 * - `algoVer=0`：降级分支——`Settings.Secure.ANDROID_ID` 经 SHA-256 派生 AES-256 软件密钥。
 *   **降级安全语义弱化（诚实披露，设计 D-M2-7「非强加密」原话）**：
 *   ① 密钥派生自非保密设备标识，无硬件安全背书——本机 root/物理提取攻击面大于
 *      TEE 背书的 Keystore 密钥，仅具混淆强度；
 *   ② ANDROID_ID 可漂移（恢复出厂必变、部分 ROM 升级重置）——漂移后 algoVer=0
 *      旧密文不可解，[ServerStore.credentials] 按「凭据不可用」处理（guest/anonymous
 *      兜底路径仍可走），用户重新录入凭据即恢复。
 *
 * **降级触发条件（两支，均非静默——Log.w 披露后继续，绝不静默吞）**：
 * - API < 23（Android 5 老固件，设计 §9 #6「罕见」口径）——KeyGenParameterSpec 不可用；
 * - API >= 23 但 AndroidKeyStore 初始化/取钥/加解密异常（设备碎片化：KeyStore 损坏、
 *   TEE 异常、厂商 ROM 裁剪等）——捕获 Log 后降级，[ServerStore] 侧凭据照常可用。
 *
 * 线程模型：加解密低频（ServerStore setCredentials/credentials 调用），[Cipher] 每次
 * 新建（非线程安全）；Keystore 密钥生成 [synchronized] 防并发重复 generateKey 同名
 * 覆盖；降级软件密钥 @Volatile 缓存（派生含 binder 读取 + 哈希，避免重复开销）。
 */
class CredVault(context: Context) {

    private val appContext: Context = context.applicationContext

    /** 降级分支软件密钥缓存（SHA-256(ANDROID_ID) 派生；@Volatile 双检发布）。 */
    @Volatile
    private var fallbackKey: SecretKey? = null

    /**
     * 加密 [plain] 并产出 prefs 条目 JSON：优先 Keystore（algoVer=1），API<23 或
     * Keystore 路径任一步异常 → Log.w 披露 + 降级（algoVer=0）。GCM IV 由
     * `Cipher.init(ENCRYPT_MODE, key)` 随机生成（Keystore 与软件 provider 同语义），
     * 随密文一并写入条目。
     */
    fun encrypt(plain: String): JSONObject {
        val viaKeystore = if (Build.VERSION.SDK_INT >= 23) {
            try {
                encryptWith(keystoreKey(), plain, ALGO_VER_KEYSTORE)
            } catch (e: KeyStoreException) {
                logKeystoreFallback(e)
                null
            } catch (e: NoSuchAlgorithmException) {
                logKeystoreFallback(e)
                null
            } catch (e: NoSuchProviderException) {
                logKeystoreFallback(e)
                null
            } catch (e: ProviderException) {
                logKeystoreFallback(e)
                null
            } catch (e: UnsupportedOperationException) {
                logKeystoreFallback(e)
                null
            }
            // 其余瞬时/密钥状态异常（如 KeyPermanentlyInvalidated / InvalidKey 等）不上吞降级
        } else {
            null
        }
        return viaKeystore ?: encryptWith(fallbackKey(), plain, ALGO_VER_FALLBACK)
    }

    private fun logKeystoreFallback(e: Exception) {
        // 设备碎片化降级点（§9 #6）：披露后继续（不静默吞——algoVer=0 可审计）
        Log.w(TAG, "AndroidKeyStore 不可用，降级 ANDROID_ID 派生密钥（algoVer=0）: ${e.javaClass.simpleName}")
    }

    /**
     * 按条目 `algoVer` 路由解密：未知 algoVer 或密钥不可恢复（Keystore 被清/ANDROID_ID
     * 漂移后 AEAD 完整性校验失败）抛异常——由 [ServerStore] 捕获按「凭据不可用」降级
     * （返回 null 走 guest/anonymous 兜底），本类不吞。
     */
    fun decrypt(entry: JSONObject): String {
        val algoVer = entry.optInt(KEY_ALGO_VER, -1)
        val key = when (algoVer) {
            ALGO_VER_KEYSTORE -> {
                check(Build.VERSION.SDK_INT >= 23) {
                    "algoVer=1 条目出现在 API<23 设备（Keystore 密钥不可恢复）"
                }
                keystoreKey()
            }
            ALGO_VER_FALLBACK -> fallbackKey()
            else -> throw IllegalStateException("凭据条目 algoVer 未知: $algoVer")
        }
        val iv = Base64.decode(entry.getString(KEY_IV), Base64.NO_WRAP)
        val ciphertext = Base64.decode(entry.getString(KEY_CIPHERTEXT), Base64.NO_WRAP)
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        return String(cipher.doFinal(ciphertext), Charsets.UTF_8)
    }

    /** 单次加密（[Cipher] 每次新建——非线程安全；条目 JSON 组装 D-M2-7 钉死三键）。 */
    private fun encryptWith(key: SecretKey, plain: String, algoVer: Int): JSONObject {
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val ciphertext = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return JSONObject()
            .put(KEY_CIPHERTEXT, Base64.encodeToString(ciphertext, Base64.NO_WRAP))
            .put(KEY_IV, Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .put(KEY_ALGO_VER, algoVer)
    }

    /**
     * AndroidKeyStore 取钥/生成（同名首取后生成；[synchronized] 防并发重复生成覆盖）。
     * 任何异常上抛给 [encrypt] 的降级捕获点——本方法不吞不降级（降级决策集中在调用方）。
     */
    private fun keystoreKey(): SecretKey = synchronized(KEYSTORE_LOCK) {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                // 密钥长度显式钉死 256（与类 KDoc/降级分支 AES-256 叙述自证；免疫
                // 平台默认值——AndroidKeystore 默认 256 但不承诺不变）
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    /** 降级密钥（algoVer=0）：SHA-256(ANDROID_ID) 32B 直接作 AES-256 软件密钥；缺失/异常 fail-closed。 */
    private fun fallbackKey(): SecretKey {
        fallbackKey?.let { return it }
        return synchronized(this) {
            fallbackKey?.let { return it }
            val androidId = Settings.Secure.getString(
                appContext.contentResolver,
                Settings.Secure.ANDROID_ID,
            )?.trim()
            check(!androidId.isNullOrEmpty()) {
                "无法获取 ANDROID_ID，拒绝使用空静态密钥派生凭据加密密钥"
            }
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(androidId.toByteArray(Charsets.UTF_8))
            SecretKeySpec(digest, "AES").also { fallbackKey = it }
        }
    }

    private companion object {
        const val TAG = "CredVault"

        /** 进程级 Keystore 同名别名锁（多 CredVault 实例互斥，防并发重复 generateKey 覆盖）。 */
        val KEYSTORE_LOCK = Any()

        /** Keystore key alias（设计钉死）。 */
        const val KEY_ALIAS = "easebeam_cred"
        const val ANDROID_KEYSTORE = "AndroidKeyStore"

        /** AES/GCM/NoPadding（D-M2-7 决策 B）。 */
        const val TRANSFORM = "AES/GCM/NoPadding"

        /** GCM 认证标签位数。 */
        const val GCM_TAG_BITS = 128

        /** 条目键名（D-M2-7：cred_<id>={ciphertext, iv, algoVer}）。 */
        const val KEY_CIPHERTEXT = "ciphertextB64"
        const val KEY_IV = "ivB64"
        const val KEY_ALGO_VER = "algoVer"

        /** algoVer=1：AndroidKeyStore 密钥。 */
        const val ALGO_VER_KEYSTORE = 1

        /** algoVer=0：ANDROID_ID 派生降级（安全语义弱化披露见类 KDoc）。 */
        const val ALGO_VER_FALLBACK = 0
    }
}
