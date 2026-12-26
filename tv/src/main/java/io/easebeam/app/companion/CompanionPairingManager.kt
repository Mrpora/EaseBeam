package io.easebeam.app.companion

import java.security.KeyPair
import java.util.UUID

/**
 * 配对会话状态机：
 * - 单并发配对会话（防弹窗轰炸，活跃中新请求返回 [StartResult.Busy]）；
 * - 每 IP 失败 5 次锁定 60s（[StartResult.Locked] / [ConfirmResult.Locked]）；
 * - 60s TTL；取消/过期/成功后立即销毁活跃会话与 PIN；
 * - **严禁日志输出 PIN、sessionKey 或 proof**。
 */
class CompanionPairingManager(
    private val store: CompanionStore,
    private val onPairingUiRequested: (PairingUiState) -> Unit = {},
    private val onPairingUiDismissed: (pairId: String) -> Unit = {},
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val keyPairGen: () -> KeyPair = { CompanionCrypto.generateEcKeyPair() },
    private val pinGen: () -> String = { CompanionCrypto.randomPin() },
    private val saltGen: () -> ByteArray = { CompanionCrypto.randomBytes(CompanionCrypto.SALT_BYTES) },
) {

    data class PairingUiState(
        val pairId: String,
        val deviceName: String,
        val pin: String,
        val tvPubFpHex: String,
        val expiresAtMs: Long,
    )

    sealed class StartResult {
        data class Ok(
            val pairId: String,
            val serverPubB64: String,
            val saltB64: String,
            val expiresInSec: Int,
        ) : StartResult()
        object Busy : StartResult()
        data class Locked(val retryAfterSec: Int) : StartResult()
        data class BadRequest(val message: String) : StartResult()
    }

    sealed class ConfirmResult {
        data class Ok(val deviceId: String, val serverProofB64: String) : ConfirmResult()
        data class Invalid(val remainingAttempts: Int) : ConfirmResult()
        data class Locked(val retryAfterSec: Int) : ConfirmResult()
        object Expired : ConfirmResult()
    }

    private class ActiveSession(
        val pairId: String,
        val peerIpKey: String,
        val deviceId: String,
        val deviceName: String,
        val pin: String,
        val salt: ByteArray,
        val sharedSecret: ByteArray,
        val expiresAtMs: Long,
        var failedAttempts: Int = 0,
    )

    private class IpRateState(
        var failures: Int = 0,
        var lockedUntilMs: Long = 0L,
    )

    private val lock = Any()
    private var active: ActiveSession? = null
    private val rateByIp = LinkedHashMap<String, IpRateState>()

    fun start(
        peerIpKey: String,
        deviceId: String,
        deviceName: String,
        clientPubB64: String,
    ): StartResult {
        val cleanId = deviceId.trim()
        val cleanName = deviceName.trim().ifEmpty { "手机遥控" }.take(48)
        if (cleanId.isEmpty() || cleanId.length > 128) {
            return StartResult.BadRequest("无效的 deviceId")
        }
        val clientPub = try {
            val raw = CompanionCrypto.base64Decode(clientPubB64)
            CompanionCrypto.decodePublicKeyX963(raw)
        } catch (_: Throwable) {
            return StartResult.BadRequest("无效的 clientPubB64")
        }

        val uiState: PairingUiState
        val result: StartResult.Ok
        synchronized(lock) {
            val now = clockMs()
            lockedRemainingSecLocked(peerIpKey, now)?.let { return StartResult.Locked(it) }
            active?.let { cur ->
                if (now < cur.expiresAtMs) return StartResult.Busy
                active = null
            }
            val serverKp = keyPairGen()
            val serverPubRaw = CompanionCrypto.encodePublicKeyX963(serverKp.public)
            val shared = CompanionCrypto.ecdhSharedSecret(serverKp.private, clientPub)
            val salt = saltGen()
            val pin = pinGen()
            val pairId = UUID.randomUUID().toString()
            val expiresAt = now + PAIR_TTL_MS
            active = ActiveSession(
                pairId = pairId,
                peerIpKey = peerIpKey,
                deviceId = cleanId,
                deviceName = cleanName,
                pin = pin,
                salt = salt,
                sharedSecret = shared,
                expiresAtMs = expiresAt,
            )
            uiState = PairingUiState(
                pairId = pairId,
                deviceName = cleanName,
                pin = pin,
                tvPubFpHex = CompanionCrypto.sha256Hex(serverPubRaw),
                expiresAtMs = expiresAt,
            )
            result = StartResult.Ok(
                pairId = pairId,
                serverPubB64 = CompanionCrypto.base64Encode(serverPubRaw),
                saltB64 = CompanionCrypto.base64Encode(salt),
                expiresInSec = (PAIR_TTL_MS / 1000L).toInt(),
            )
        }
        onPairingUiRequested(uiState)
        return result
    }

    fun confirm(
        peerIpKey: String,
        pairId: String,
        proofB64: String,
    ): ConfirmResult {
        val provided = try {
            CompanionCrypto.base64Decode(proofB64)
        } catch (_: Throwable) {
            ByteArray(0)
        }

        var dismissId: String? = null
        val outcome: ConfirmResult
        synchronized(lock) {
            val now = clockMs()
            lockedRemainingSecLocked(peerIpKey, now)?.let { return ConfirmResult.Locked(it) }
            val cur = active
            if (cur == null || cur.pairId != pairId || now >= cur.expiresAtMs) {
                if (cur != null && now >= cur.expiresAtMs) {
                    dismissId = cur.pairId
                    active = null
                }
                outcome = ConfirmResult.Expired
            } else if (cur.peerIpKey != peerIpKey) {
                recordFailureLocked(peerIpKey, now)
                outcome = ConfirmResult.Expired
            } else {
                val sessionKey = CompanionCrypto.deriveSessionKey(cur.sharedSecret, cur.salt, cur.pin)
                val expected = CompanionCrypto.base64Decode(
                    CompanionCrypto.clientProofB64(sessionKey, cur.pairId, cur.deviceId),
                )
                if (provided.size == expected.size && CompanionCrypto.constantTimeEquals(provided, expected)) {
                    store.savePaired(cur.deviceId, cur.deviceName, sessionKey, now)
                    rateByIp.remove(peerIpKey)
                    dismissId = cur.pairId
                    active = null
                    outcome = ConfirmResult.Ok(
                        deviceId = cur.deviceId,
                        serverProofB64 = CompanionCrypto.serverProofB64(sessionKey, cur.pairId, cur.deviceId),
                    )
                } else {
                    cur.failedAttempts++
                    val remaining = recordFailureLocked(peerIpKey, now)
                    if (remaining <= 0 || cur.failedAttempts >= MAX_FAILURES) {
                        dismissId = cur.pairId
                        active = null
                        outcome = ConfirmResult.Locked((LOCKOUT_MS / 1000L).toInt())
                    } else {
                        outcome = ConfirmResult.Invalid(remaining)
                    }
                }
            }
        }
        dismissId?.let(onPairingUiDismissed)
        return outcome
    }

    fun cancel(pairId: String? = null) {
        val dismissId: String
        synchronized(lock) {
            val cur = active ?: return
            if (pairId != null && cur.pairId != pairId) return
            dismissId = cur.pairId
            active = null
        }
        onPairingUiDismissed(dismissId)
    }

    fun activePairId(): String? = synchronized(lock) {
        val cur = active ?: return null
        if (clockMs() >= cur.expiresAtMs) {
            active = null
            null
        } else {
            cur.pairId
        }
    }

    private fun lockedRemainingSecLocked(ipKey: String, nowMs: Long): Int? {
        val st = rateByIp[ipKey] ?: return null
        if (st.lockedUntilMs <= nowMs) return null
        return ((st.lockedUntilMs - nowMs + 999L) / 1000L).toInt().coerceAtLeast(1)
    }

    private fun recordFailureLocked(ipKey: String, nowMs: Long): Int {
        if (rateByIp.size >= MAX_TRACKED_IPS && !rateByIp.containsKey(ipKey)) {
            val firstKey = rateByIp.entries.iterator().next().key
            rateByIp.remove(firstKey)
        }
        val st = rateByIp.getOrPut(ipKey) { IpRateState() }
        if (st.lockedUntilMs <= nowMs && st.failures >= MAX_FAILURES) {
            st.failures = 0
        }
        st.failures++
        return if (st.failures >= MAX_FAILURES) {
            st.lockedUntilMs = nowMs + LOCKOUT_MS
            0
        } else {
            MAX_FAILURES - st.failures
        }
    }

    companion object {
        const val PAIR_TTL_MS = 60_000L
        const val LOCKOUT_MS = 60_000L
        const val MAX_FAILURES = 5
        private const val MAX_TRACKED_IPS = 64
    }
}
