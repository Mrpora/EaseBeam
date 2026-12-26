package io.easebeam.companion.network

import io.easebeam.companion.contract.CompanionInfoDto
import io.easebeam.companion.contract.ConfigPayloadDto
import io.easebeam.companion.contract.ConfigPushResultDto
import io.easebeam.companion.contract.ControlResponse
import io.easebeam.companion.contract.GcmEnvelopeDto
import io.easebeam.companion.contract.PairConfirmResponse
import io.easebeam.companion.contract.PairStartResponse
import io.easebeam.companion.contract.PairedTvRecord
import io.easebeam.companion.crypto.CompanionCrypto
import io.easebeam.companion.crypto.EcKeyPairData
import io.easebeam.companion.crypto.PlatformCrypto
import io.easebeam.companion.platform.currentEpochSec
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

@Serializable
private data class PairStartBody(
    val deviceId: String,
    val deviceName: String,
    val clientPubB64: String,
)

@Serializable
private data class PairConfirmBody(
    val pairId: String,
    val proofB64: String,
)

@Serializable
private data class ControlBody(
    val action: String,
    val seekMs: Long? = null,
    val speed: Float? = null,
    val text: String? = null,
    val replaceAll: Boolean = true,
)

sealed class ApiResult<out T> {
    data class Ok<T>(val data: T) : ApiResult<T>()
    data class Err(val code: Int, val errorKey: String, val message: String) : ApiResult<Nothing>()
}

class PendingPairingSession(
    val host: String,
    val port: Int,
    val clientDeviceId: String,
    val keyPair: EcKeyPairData,
    val start: PairStartResponse,
)

class CompanionClient(
    private val http: HttpClient = HttpClient {
        install(HttpTimeout) {
            requestTimeoutMillis = 8_000L
            connectTimeoutMillis = 4_000L
            socketTimeoutMillis = 8_000L
        }
    },
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    private fun baseUrl(host: String, port: Int): String = "http://${formatHost(host)}:$port"

    private fun formatHost(host: String): String {
        val h = host.trim()
        return if (h.contains(':') && !h.startsWith('[')) "[$h]" else h
    }

    suspend fun fetchInfo(host: String, port: Int): ApiResult<CompanionInfoDto> = safeCall {
        val resp = http.get("${baseUrl(host, port)}/companion/v1/info")
        val text = resp.bodyAsText()
        if (resp.status.value !in 200..299) parseErr(resp.status.value, text)
        else ApiResult.Ok(json.decodeFromString<CompanionInfoDto>(text))
    }

    suspend fun startPairing(
        host: String,
        port: Int,
        clientDeviceId: String,
        clientDeviceName: String,
    ): ApiResult<PendingPairingSession> = safeCall {
        val kp = PlatformCrypto.generateEcP256KeyPair()
        val reqBody = json.encodeToString(
            PairStartBody(
                deviceId = clientDeviceId,
                deviceName = clientDeviceName,
                clientPubB64 = CompanionCrypto.base64Encode(kp.publicX963),
            ),
        )
        val resp = http.post("${baseUrl(host, port)}/companion/v1/pair/start") {
            contentType(ContentType.Application.Json)
            setBody(reqBody)
        }
        val text = resp.bodyAsText()
        if (resp.status.value !in 200..299) parseErr(resp.status.value, text)
        else {
            val start = json.decodeFromString<PairStartResponse>(text)
            ApiResult.Ok(PendingPairingSession(host, port, clientDeviceId, kp, start))
        }
    }

    suspend fun confirmPairing(
        session: PendingPairingSession,
        pin: String,
    ): ApiResult<ByteArray> = safeCall {
        val serverPub = CompanionCrypto.base64Decode(session.start.serverPubB64)
        val salt = CompanionCrypto.base64Decode(session.start.saltB64)
        val shared = PlatformCrypto.ecdhSharedSecret(session.keyPair, serverPub)
        val sessionKey = CompanionCrypto.deriveSessionKey(shared, salt, pin.trim())
        val proof = CompanionCrypto.clientProofB64(sessionKey, session.start.pairId, session.clientDeviceId)
        val reqBody = json.encodeToString(PairConfirmBody(session.start.pairId, proof))

        val resp = http.post("${baseUrl(session.host, session.port)}/companion/v1/pair/confirm") {
            contentType(ContentType.Application.Json)
            setBody(reqBody)
        }
        val text = resp.bodyAsText()
        if (resp.status.value !in 200..299) parseErr(resp.status.value, text)
        else {
            val confirmed = json.decodeFromString<PairConfirmResponse>(text)
            val expectedServerProof = CompanionCrypto.serverProofB64(
                sessionKey,
                session.start.pairId,
                session.clientDeviceId,
            )
            if (!CompanionCrypto.constantTimeEquals(
                    CompanionCrypto.base64Decode(confirmed.serverProofB64),
                    CompanionCrypto.base64Decode(expectedServerProof),
                )
            ) {
                ApiResult.Err(401, "bad_server_proof", "电视端配对校验未通过，请重试")
            } else {
                ApiResult.Ok(sessionKey)
            }
        }
    }

    suspend fun sendControl(
        tv: PairedTvRecord,
        clientDeviceId: String,
        action: String,
        seekMs: Long? = null,
        speed: Float? = null,
        text: String? = null,
        replaceAll: Boolean = true,
        onClockOffsetUpdated: (Long) -> Unit = {},
    ): ApiResult<ControlResponse> = signedCallWithSkewRetry(
        tv = tv,
        clientDeviceId = clientDeviceId,
        method = "POST",
        path = "/companion/v1/control",
        rawBody = json.encodeToString(ControlBody(action, seekMs, speed, text, replaceAll)).encodeToByteArray(),
        onClockOffsetUpdated = onClockOffsetUpdated,
    ) { respText, _, _ ->
        ApiResult.Ok(json.decodeFromString<ControlResponse>(respText))
    }

    suspend fun pullConfig(
        tv: PairedTvRecord,
        clientDeviceId: String,
        onClockOffsetUpdated: (Long) -> Unit = {},
    ): ApiResult<ConfigPayloadDto> {
        val key = CompanionCrypto.base64Decode(tv.sessionKeyB64)
        return signedCallWithSkewRetry(
            tv = tv,
            clientDeviceId = clientDeviceId,
            method = "GET",
            path = "/companion/v1/config",
            rawBody = ByteArray(0),
            onClockOffsetUpdated = onClockOffsetUpdated,
        ) { respText, ts, nonce ->
            val env = json.decodeFromString<GcmEnvelopeDto>(respText)
            val plain = PlatformCrypto.decryptAesGcm(
                key = key,
                iv = CompanionCrypto.base64Decode(env.ivB64),
                ciphertextWithTag = CompanionCrypto.base64Decode(env.ctB64),
                aad = CompanionCrypto.responseAad("GET", "/companion/v1/config", ts, nonce),
            )
            ApiResult.Ok(json.decodeFromString<ConfigPayloadDto>(plain.decodeToString()))
        }
    }

    suspend fun pushConfig(
        tv: PairedTvRecord,
        clientDeviceId: String,
        payload: ConfigPayloadDto,
        onClockOffsetUpdated: (Long) -> Unit = {},
    ): ApiResult<ConfigPushResultDto> {
        val key = CompanionCrypto.base64Decode(tv.sessionKeyB64)
        val plainBytes = json.encodeToString(payload).encodeToByteArray()
        return signedCallWithSkewRetryEnvelope(
            tv = tv,
            clientDeviceId = clientDeviceId,
            method = "PUT",
            path = "/companion/v1/config",
            plainBytes = plainBytes,
            key = key,
            onClockOffsetUpdated = onClockOffsetUpdated,
        ) { respText, ts, nonce ->
            val env = json.decodeFromString<GcmEnvelopeDto>(respText)
            val plain = PlatformCrypto.decryptAesGcm(
                key = key,
                iv = CompanionCrypto.base64Decode(env.ivB64),
                ciphertextWithTag = CompanionCrypto.base64Decode(env.ctB64),
                aad = CompanionCrypto.responseAad("PUT", "/companion/v1/config", ts, nonce),
            )
            ApiResult.Ok(json.decodeFromString<ConfigPushResultDto>(plain.decodeToString()))
        }
    }

    suspend fun unpair(
        tv: PairedTvRecord,
        clientDeviceId: String,
    ): ApiResult<Unit> = signedCallWithSkewRetry(
        tv = tv,
        clientDeviceId = clientDeviceId,
        method = "POST",
        path = "/companion/v1/unpair",
        rawBody = ByteArray(0),
        onClockOffsetUpdated = {},
    ) { _, _, _ -> ApiResult.Ok(Unit) }

    /** 用户手动点击时预检直播源（提取频道/分组数与自带 EPG URL）。 */
    suspend fun previewM3uUrl(url: String): ApiResult<String> = safeCall {
        val resp = http.get(url)
        if (resp.status.value !in 200..299) {
            ApiResult.Err(resp.status.value, "http_error", "服务器返回 HTTP ${resp.status.value}")
        } else {
            val body = resp.bodyAsText()
            if (body.length > 8 * 1024 * 1024) ApiResult.Err(413, "too_large", "订阅内容过大")
            else ApiResult.Ok(body)
        }
    }

    private suspend fun <T> signedCallWithSkewRetryEnvelope(
        tv: PairedTvRecord,
        clientDeviceId: String,
        method: String,
        path: String,
        plainBytes: ByteArray,
        key: ByteArray,
        onClockOffsetUpdated: (Long) -> Unit,
        decodeOk: (respText: String, ts: String, nonce: String) -> ApiResult<T>,
    ): ApiResult<T> = safeCall {
        var offset = tv.clockOffsetSec
        repeat(2) { attempt ->
            val ts = (currentEpochSec() + offset).toString()
            val nonce = CompanionCrypto.randomHex(CompanionCrypto.NONCE_BYTES)
            val iv = PlatformCrypto.randomBytes(CompanionCrypto.GCM_IV_BYTES)
            val ct = PlatformCrypto.encryptAesGcm(
                key = key,
                iv = iv,
                plaintext = plainBytes,
                aad = CompanionCrypto.requestAad(method, path, ts, nonce),
            )
            val rawBody = json.encodeToString(
                GcmEnvelopeDto(
                    v = 1,
                    ivB64 = CompanionCrypto.base64Encode(iv),
                    ctB64 = CompanionCrypto.base64Encode(ct),
                ),
            ).encodeToByteArray()
            val resp = executeSigned(tv, clientDeviceId, key, method, path, ts, nonce, rawBody)
            val text = resp.bodyAsText()
            if (resp.status.value in 200..299) return@safeCall decodeOk(text, ts, nonce)
            if (attempt == 0 && resp.status.value == 401) {
                val skewServerTime = extractServerTimeOnSkew(text)
                if (skewServerTime != null) {
                    offset = skewServerTime - currentEpochSec()
                    onClockOffsetUpdated(offset)
                    return@repeat
                }
            }
            return@safeCall parseErr(resp.status.value, text)
        }
        ApiResult.Err(401, "clock_skew", "设备时钟偏差过大，请重试")
    }

    private suspend fun <T> signedCallWithSkewRetry(
        tv: PairedTvRecord,
        clientDeviceId: String,
        method: String,
        path: String,
        rawBody: ByteArray,
        onClockOffsetUpdated: (Long) -> Unit,
        decodeOk: (respText: String, ts: String, nonce: String) -> ApiResult<T>,
    ): ApiResult<T> = safeCall {
        val key = CompanionCrypto.base64Decode(tv.sessionKeyB64)
        var offset = tv.clockOffsetSec
        repeat(2) { attempt ->
            val ts = (currentEpochSec() + offset).toString()
            val nonce = CompanionCrypto.randomHex(CompanionCrypto.NONCE_BYTES)
            val resp = executeSigned(tv, clientDeviceId, key, method, path, ts, nonce, rawBody)
            val text = resp.bodyAsText()
            if (resp.status.value in 200..299) return@safeCall decodeOk(text, ts, nonce)
            if (attempt == 0 && resp.status.value == 401) {
                val skewServerTime = extractServerTimeOnSkew(text)
                if (skewServerTime != null) {
                    offset = skewServerTime - currentEpochSec()
                    onClockOffsetUpdated(offset)
                    return@repeat
                }
            }
            return@safeCall parseErr(resp.status.value, text)
        }
        ApiResult.Err(401, "clock_skew", "设备时钟偏差过大，请重试")
    }

    private suspend fun executeSigned(
        tv: PairedTvRecord,
        clientDeviceId: String,
        key: ByteArray,
        method: String,
        path: String,
        ts: String,
        nonce: String,
        rawBody: ByteArray,
    ): HttpResponse {
        val sig = CompanionCrypto.signRequestB64(key, method, path, ts, nonce, rawBody)
        val url = "${baseUrl(tv.host, tv.port)}$path"
        return when (method) {
            "GET" -> http.get(url) {
                header("X-EB-Device", clientDeviceId)
                header("X-EB-Ts", ts)
                header("X-EB-Nonce", nonce)
                header("X-EB-Sig", sig)
            }
            "PUT" -> http.put(url) {
                header("X-EB-Device", clientDeviceId)
                header("X-EB-Ts", ts)
                header("X-EB-Nonce", nonce)
                header("X-EB-Sig", sig)
                contentType(ContentType.Application.Json)
                setBody(rawBody)
            }
            else -> http.post(url) {
                header("X-EB-Device", clientDeviceId)
                header("X-EB-Ts", ts)
                header("X-EB-Nonce", nonce)
                header("X-EB-Sig", sig)
                if (rawBody.isNotEmpty()) {
                    contentType(ContentType.Application.Json)
                    setBody(rawBody)
                }
            }
        }
    }

    private fun extractServerTimeOnSkew(text: String): Long? = runCatching {
        val obj = json.parseToJsonElement(text).jsonObject
        if (obj["error"]?.jsonPrimitive?.content == "clock_skew") {
            obj["serverTimeSec"]?.jsonPrimitive?.longOrNull
        } else null
    }.getOrNull()

    private fun parseErr(code: Int, text: String): ApiResult.Err {
        val parsed = runCatching {
            val obj = json.parseToJsonElement(text).jsonObject
            val key = obj["error"]?.jsonPrimitive?.content ?: "http_$code"
            val msg = obj["message"]?.jsonPrimitive?.content ?: "请求失败（HTTP $code）"
            key to msg
        }.getOrNull()
        return ApiResult.Err(code, parsed?.first ?: "http_$code", parsed?.second ?: "请求失败（HTTP $code）")
    }

    private suspend fun <T> safeCall(block: suspend () -> ApiResult<T>): ApiResult<T> = try {
        block()
    } catch (t: Throwable) {
        ApiResult.Err(-1, "network_error", t.message?.take(120) ?: "网络连接失败，请确认与电视在同一 Wi-Fi")
    }
}
