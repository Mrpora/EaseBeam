package io.easebeam.app.companion

import android.util.Log
import io.easebeam.app.Net
import io.easebeam.app.Prefs
import io.easebeam.app.lan.ServerStore
import io.easebeam.app.live.data.LiveSourceStore
import io.easebeam.app.live.model.LiveSource
import io.easebeam.app.live.model.LiveSourceFormat
import io.easebeam.domain.lan.LanPaths
import io.easebeam.domain.lan.LanProtocol
import io.easebeam.domain.lan.LanServerConfig
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetAddress
import java.util.UUID

/**
 * `/companion/v1/...` 局域网 HTTP 处理器（挂载到 [io.easebeam.app.ControlServer]）。
 *
 * 纪律：
 * - 零外联、零日志输出密码/PIN/sessionKey/proof/INPUT_TEXT 内容；
 * - 敏感端点 `/companion/v1/config` 强制 AES-256-GCM 请求/响应信封并绑定请求 nonce AAD；
 * - `GET /info` 读取无锁快照，绝不阻塞主线程；`POST /control` 由 [controlExecutor] 有界等待执行。
 */
class CompanionApiHandler(
    private val store: CompanionStore,
    private val pairing: CompanionPairingManager,
    private val nonceCache: CompanionNonceCache = CompanionNonceCache(),
    private val infoProvider: () -> CompanionInfo,
    private val controlExecutor: (ControlCommand) -> ControlOutcome,
    private val serverStore: ServerStore? = null,
    private val liveStore: LiveSourceStore? = null,
    private val prefs: Prefs? = null,
    private val onConfigUpdated: () -> Unit = {},
    private val allowLoopback: Boolean = false,
    private val clockSec: () -> Long = { System.currentTimeMillis() / 1000L },
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {

    data class HttpResponse(val status: Int, val reason: String, val jsonBody: String)

    data class PlaybackSummary(
        val title: String,
        val state: String,
        val positionMs: Long,
        val durationMs: Long,
        val speed: Float,
        val volume: Int,
        val muted: Boolean,
        val isLive: Boolean,
    )

    data class CompanionInfo(
        val instanceId: String,
        val name: String,
        val appVersion: String,
        val abi: String,
        val codecInstalled: Boolean,
        val codecVersion: String?,
        val companionEnabled: Boolean,
        val activeScreen: String,
        val playback: PlaybackSummary?,
        val textInputFocused: Boolean,
        val textInputIsPassword: Boolean,
    )

    data class ControlCommand(
        val action: String,
        val seekMs: Long? = null,
        val speed: Float? = null,
        val text: String? = null,
        val replaceAll: Boolean = true,
    )

    data class ControlOutcome(
        val status: Int,
        val reason: String,
        val message: String,
    )

    private data class AuthContext(
        val deviceId: String,
        val sessionKey: ByteArray,
        val ts: String,
        val nonce: String,
    )

    fun handle(
        method: String,
        rawPath: String,
        hasQuery: Boolean,
        headers: Map<String, String>,
        body: ByteArray,
        peerAddress: InetAddress?,
    ): HttpResponse {
        // 1) 严格局域网私网校验（无对端地址一律拒绝）
        if (peerAddress == null || !Net.isPrivateLan(peerAddress, allowLoopback = allowLoopback)) {
            return err(403, "Forbidden", "lan_only", "仅允许局域网设备访问")
        }
        // 2) 拒绝未知 query 参数（避免签名规范化歧义）
        if (hasQuery) {
            return err(400, "Bad Request", "query_not_allowed", "不支持查询参数")
        }
        val path = rawPath.lowercase()
        val peerIpKey = Net.normalizeAddressKey(peerAddress)

        // 3) 非敏感信息端点：即使关闭开关也返回 companionEnabled=false 便于手机展示状态
        if (method == "GET" && path == PATH_INFO) {
            return ok(buildInfoJson(infoProvider()))
        }
        // 4) 开关门禁
        if (!store.enabled) {
            return err(403, "Forbidden", "disabled", "电视端已关闭手机遥控与配对")
        }

        return when {
            method == "POST" && path == PATH_PAIR_START -> handlePairStart(peerIpKey, body)
            method == "POST" && path == PATH_PAIR_CONFIRM -> handlePairConfirm(peerIpKey, body)
            method == "POST" && path == PATH_UNPAIR -> handleUnpair(method, path, headers, body)
            method == "POST" && path == PATH_CONTROL -> handleControl(method, path, headers, body)
            method == "GET" && path == PATH_CONFIG -> handleGetConfig(method, path, headers, body)
            method == "PUT" && path == PATH_CONFIG -> handlePutConfig(method, path, headers, body)
            else -> err(404, "Not Found", "not_found", "接口不存在")
        }
    }

    private fun handlePairStart(peerIpKey: String, body: ByteArray): HttpResponse {
        val json = parseJson(body) ?: return err(400, "Bad Request", "bad_json", "请求 JSON 格式错误")
        val deviceId = json.optString("deviceId")
        val deviceName = json.optString("deviceName")
        val clientPubB64 = json.optString("clientPubB64")
        return when (val r = pairing.start(peerIpKey, deviceId, deviceName, clientPubB64)) {
            is CompanionPairingManager.StartResult.Ok -> ok(
                JSONObject()
                    .put("pairId", r.pairId)
                    .put("serverPubB64", r.serverPubB64)
                    .put("saltB64", r.saltB64)
                    .put("expiresInSec", r.expiresInSec),
            )
            is CompanionPairingManager.StartResult.Busy ->
                err(409, "Conflict", "pair_busy", "电视正在与其他设备配对，请稍后再试")
            is CompanionPairingManager.StartResult.Locked ->
                err(429, "Too Many Requests", "pair_locked", "尝试次数过多，请 ${r.retryAfterSec} 秒后重试")
                    .let { it.copy(jsonBody = JSONObject(it.jsonBody).put("retryAfterSec", r.retryAfterSec).toString()) }
            is CompanionPairingManager.StartResult.BadRequest ->
                err(400, "Bad Request", "bad_request", r.message)
        }
    }

    private fun handlePairConfirm(peerIpKey: String, body: ByteArray): HttpResponse {
        val json = parseJson(body) ?: return err(400, "Bad Request", "bad_json", "请求 JSON 格式错误")
        val pairId = json.optString("pairId")
        val proofB64 = json.optString("proofB64")
        return when (val r = pairing.confirm(peerIpKey, pairId, proofB64)) {
            is CompanionPairingManager.ConfirmResult.Ok -> ok(
                JSONObject()
                    .put("deviceId", r.deviceId)
                    .put("serverProofB64", r.serverProofB64),
            )
            is CompanionPairingManager.ConfirmResult.Invalid -> {
                val obj = JSONObject()
                    .put("error", "invalid_pin")
                    .put("message", "配对码错误，还剩 ${r.remainingAttempts} 次机会")
                    .put("remainingAttempts", r.remainingAttempts)
                HttpResponse(401, "Unauthorized", obj.toString())
            }
            is CompanionPairingManager.ConfirmResult.Locked -> {
                val obj = JSONObject()
                    .put("error", "pair_locked")
                    .put("message", "尝试次数过多，请 ${r.retryAfterSec} 秒后重试")
                    .put("retryAfterSec", r.retryAfterSec)
                HttpResponse(429, "Too Many Requests", obj.toString())
            }
            is CompanionPairingManager.ConfirmResult.Expired ->
                err(410, "Gone", "pair_expired", "配对会话已失效，请重新发起配对")
        }
    }

    private fun handleUnpair(
        method: String,
        path: String,
        headers: Map<String, String>,
        body: ByteArray,
    ): HttpResponse {
        val auth = authenticate(method, path, headers, body) ?: return lastAuthFailure(headers)
        store.remove(auth.deviceId)
        return ok(JSONObject().put("unpaired", true))
    }

    private fun handleControl(
        method: String,
        path: String,
        headers: Map<String, String>,
        body: ByteArray,
    ): HttpResponse {
        authenticate(method, path, headers, body) ?: return lastAuthFailure(headers)
        val json = parseJson(body) ?: return err(400, "Bad Request", "bad_json", "请求 JSON 格式错误")
        val action = json.optString("action").trim().uppercase()
        if (action !in ALLOWED_ACTIONS) {
            return err(400, "Bad Request", "unknown_action", "不支持的控制指令")
        }
        val cmd = ControlCommand(
            action = action,
            seekMs = if (json.has("seekMs") && !json.isNull("seekMs")) json.optLong("seekMs") else null,
            speed = if (json.has("speed") && !json.isNull("speed")) json.optDouble("speed").toFloat() else null,
            text = if (action == "INPUT_TEXT" && json.has("text") && !json.isNull("text")) json.optString("text") else null,
            replaceAll = json.optBoolean("replaceAll", true),
        )
        val out = controlExecutor(cmd)
        val respJson = JSONObject()
            .put("ok", out.status in 200..299)
            .put("action", action)
            .put("message", out.message)
        return HttpResponse(out.status, out.reason, respJson.toString())
    }

    private fun handleGetConfig(
        method: String,
        path: String,
        headers: Map<String, String>,
        body: ByteArray,
    ): HttpResponse {
        val auth = authenticate(method, path, headers, body) ?: return lastAuthFailure(headers)
        val payload = exportConfigJson()
        return okEnvelope(auth, method, path, payload.toString())
    }

    private fun handlePutConfig(
        method: String,
        path: String,
        headers: Map<String, String>,
        body: ByteArray,
    ): HttpResponse {
        val auth = authenticate(method, path, headers, body) ?: return lastAuthFailure(headers)
        val envJson = parseJson(body) ?: return err(400, "Bad Request", "bad_json", "信封 JSON 格式错误")
        if (envJson.optInt("v", -1) != ENVELOPE_VERSION) {
            return err(400, "Bad Request", "bad_envelope", "不支持的加密信封版本")
        }
        val plainBytes = try {
            val env = CompanionCrypto.GcmEnvelope(
                ivB64 = envJson.getString("ivB64"),
                ctB64 = envJson.getString("ctB64"),
            )
            CompanionCrypto.decryptGcm(
                sessionKey = auth.sessionKey,
                envelope = env,
                aad = CompanionCrypto.requestAad(method, path, auth.ts, auth.nonce),
            )
        } catch (_: Throwable) {
            return err(400, "Bad Request", "decrypt_failed", "配置密文解密或校验失败")
        }
        val cfgJson = parseJson(plainBytes)
            ?: return err(400, "Bad Request", "bad_payload", "解密后的配置 JSON 格式错误")

        val resultJson = applyConfig(cfgJson)
        return okEnvelope(auth, method, path, resultJson.toString())
    }

    private fun exportConfigJson(): JSONObject {
        val serversArr = JSONArray()
        val ss = serverStore
        if (ss != null) {
            for (cfg in ss.all()) {
                val creds = ss.credentials(cfg.id)
                val o = JSONObject()
                    .put("id", cfg.id)
                    .put("protocol", cfg.protocol.name)
                    .put("host", cfg.host)
                    .put("port", cfg.port)
                    .put("share", cfg.share)
                    .put("rootPath", cfg.rootPath)
                    .put("displayName", cfg.displayName)
                    .put("anonymous", cfg.anonymous)
                    .put("hostKeyFingerprint", cfg.hostKeyFingerprint ?: JSONObject.NULL)
                if (creds != null) {
                    o.put("user", creds.first)
                    o.put("pass", creds.second)
                }
                serversArr.put(o)
            }
        }
        val liveArr = JSONArray()
        val ls = liveStore
        if (ls != null) {
            for (src in ls.loadAll()) {
                val hdr = JSONObject()
                for ((k, v) in src.defaultHeaders) hdr.put(k, v)
                liveArr.put(
                    JSONObject()
                        .put("id", src.id)
                        .put("name", src.name)
                        .put("url", src.url)
                        .put("epgUrl", src.epgUrl ?: JSONObject.NULL)
                        .put("userAgent", src.userAgent ?: JSONObject.NULL)
                        .put("referer", src.referer ?: JSONObject.NULL)
                        .put("defaultHeaders", hdr),
                )
            }
        }
        val settingsObj = JSONObject()
        prefs?.let {
            settingsObj
                .put("deviceName", it.deviceName)
                .put("autoStart", it.autoStart)
                .put("subtitleTextSp", it.subtitleTextSp)
                .put("subtitleColorIndex", it.subtitleColorIndex)
        }
        return JSONObject()
            .put("servers", serversArr)
            .put("liveSources", liveArr)
            .put("settings", settingsObj)
    }

    private fun applyConfig(payload: JSONObject): JSONObject {
        val mode = payload.optString("mode", "merge").lowercase()
        if (mode != "merge" && mode != "replace") {
            return JSONObject()
                .put("applied", 0)
                .put("skipped", 0)
                .put("errors", JSONArray().put("mode 仅支持 merge 或 replace"))
        }
        var applied = 0
        var skipped = 0
        val errors = JSONArray()
        var changed = false

        val ss = serverStore
        if (payload.has("servers") && ss != null) {
            val arr = payload.optJSONArray("servers")
            if (arr != null) {
                val validIncoming = ArrayList<Triple<LanServerConfig, Pair<String, String>?, Boolean>>()
                val existing = ss.all()
                val matchedIds = HashSet<String>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i)
                    if (o == null) {
                        errors.put("servers[$i]: 不是对象")
                        continue
                    }
                    val parsed = parseServerEntry(o, i)
                    if (parsed.error != null) {
                        errors.put(parsed.error)
                        skipped++
                        continue
                    }
                    val incoming = parsed.config!!
                    val match = existing.firstOrNull { it.id == incoming.id }
                        ?: existing.firstOrNull {
                            it.protocol == incoming.protocol &&
                                it.host.equals(incoming.host, ignoreCase = true) &&
                                it.port == incoming.port &&
                                it.share == incoming.share
                        }
                    val finalCfg = if (match != null) {
                        incoming.copy(
                            id = match.id,
                            lastSuccessAt = match.lastSuccessAt,
                            rootEntryCount = match.rootEntryCount,
                            hostKeyFingerprint = incoming.hostKeyFingerprint ?: match.hostKeyFingerprint,
                        )
                    } else {
                        incoming
                    }
                    matchedIds.add(finalCfg.id)
                    validIncoming.add(Triple(finalCfg, parsed.creds, parsed.hasCredFields))
                }
                if (mode == "replace") {
                    for (old in existing) {
                        if (old.id !in matchedIds) {
                            ss.delete(old.id)
                            changed = true
                        }
                    }
                }
                for ((cfg, creds, hasCredFields) in validIncoming) {
                    try {
                        ss.upsert(cfg)
                        if (cfg.anonymous) {
                            ss.setCredentials(cfg.id, "", "")
                        } else if (hasCredFields && creds != null) {
                            ss.setCredentials(cfg.id, creds.first, creds.second)
                        }
                        applied++
                        changed = true
                    } catch (t: Throwable) {
                        errors.put("server(${cfg.id}): ${t.message ?: t.javaClass.simpleName}")
                        skipped++
                    }
                }
            }
        }

        val ls = liveStore
        if (payload.has("liveSources") && ls != null) {
            val arr = payload.optJSONArray("liveSources")
            if (arr != null) {
                val existing = ls.loadAll()
                val keptIds = HashSet<String>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i)
                    if (o == null) {
                        errors.put("liveSources[$i]: 不是对象")
                        continue
                    }
                    val name = o.optString("name").trim()
                    val url = o.optString("url").trim()
                    if (name.isEmpty()) {
                        errors.put("liveSources[$i]: 名称不能为空")
                        skipped++
                        continue
                    }
                    if (!isHttpUrl(url)) {
                        errors.put("liveSources[$i]: 订阅地址必须为 http/https")
                        skipped++
                        continue
                    }
                    val epgRaw = if (o.isNull("epgUrl")) "" else o.optString("epgUrl").trim()
                    if (epgRaw.isNotEmpty() && !isHttpUrl(epgRaw)) {
                        errors.put("liveSources[$i]: EPG 地址必须为 http/https")
                        skipped++
                        continue
                    }
                    val reqId = o.optString("id").trim()
                    val match = (if (reqId.isNotEmpty()) existing.firstOrNull { it.id == reqId } else null)
                        ?: existing.firstOrNull { normalizeLiveUrl(it.url) == normalizeLiveUrl(url) }
                    val finalId = match?.id ?: reqId.ifEmpty { UUID.randomUUID().toString() }
                    val urlSame = match != null && normalizeLiveUrl(match.url) == normalizeLiveUrl(url)
                    val epgSame = match != null && (match.epgUrl ?: "") == epgRaw
                    val headers = HashMap<String, String>()
                    o.optJSONObject("defaultHeaders")?.let { hObj ->
                        val keys = hObj.keys()
                        while (keys.hasNext()) {
                            val k = keys.next().trim()
                            val v = hObj.optString(k).trim()
                            if (k.isNotEmpty() && !k.contains('\r') && !k.contains('\n') && !v.contains('\r') && !v.contains('\n')) {
                                headers[k] = v
                            }
                        }
                    }
                    val source = LiveSource(
                        id = finalId,
                        name = name.take(64),
                        url = url,
                        format = match?.format ?: LiveSourceFormat.AUTO,
                        epgUrl = epgRaw.ifEmpty { null },
                        userAgent = if (o.isNull("userAgent")) null else o.optString("userAgent").trim().ifEmpty { null },
                        referer = if (o.isNull("referer")) null else o.optString("referer").trim().ifEmpty { null },
                        defaultHeaders = headers,
                        // url 未变时保留 TV 端运行态记忆与已缓存台数，防止下发清空进度
                        updatedAtMs = if (urlSame) match!!.updatedAtMs else 0L,
                        lastChannelKey = if (urlSame) match!!.lastChannelKey else null,
                        lastLineUrl = if (urlSame) match!!.lastLineUrl else null,
                        lastLineLabel = if (urlSame) match!!.lastLineLabel else null,
                        channelCount = if (urlSame) match!!.channelCount else 0,
                        groupCount = if (urlSame) match!!.groupCount else 0,
                        lastError = if (urlSame) match!!.lastError else null,
                        epgLastError = if (epgSame && epgRaw.isNotEmpty()) match!!.epgLastError else null,
                    )
                    ls.upsert(source)
                    keptIds.add(finalId)
                    applied++
                    changed = true
                }
                if (mode == "replace") {
                    for (old in existing) {
                        if (old.id !in keptIds) {
                            ls.delete(old.id)
                            changed = true
                        }
                    }
                }
            }
        }

        val p = prefs
        val settingsObj = payload.optJSONObject("settings")
        if (settingsObj != null && p != null) {
            if (settingsObj.has("deviceName")) {
                val dn = settingsObj.optString("deviceName").trim()
                if (dn.isNotEmpty()) {
                    p.deviceName = dn.take(32)
                    applied++
                    changed = true
                }
            }
            if (settingsObj.has("autoStart")) {
                p.autoStart = settingsObj.optBoolean("autoStart", p.autoStart)
                applied++
                changed = true
            }
            if (settingsObj.has("subtitleTextSp")) {
                p.subtitleTextSp = settingsObj.optInt("subtitleTextSp", p.subtitleTextSp)
                applied++
                changed = true
            }
            if (settingsObj.has("subtitleColorIndex")) {
                p.subtitleColorIndex = settingsObj.optInt("subtitleColorIndex", p.subtitleColorIndex)
                applied++
                changed = true
            }
        }

        if (changed) {
            runCatching { onConfigUpdated() }
                .onFailure { Log.w(TAG, "onConfigUpdated failed: ${it.javaClass.simpleName}") }
        }
        return JSONObject()
            .put("applied", applied)
            .put("skipped", skipped)
            .put("errors", errors)
    }

    private data class ParsedServer(
        val config: LanServerConfig? = null,
        val creds: Pair<String, String>? = null,
        val hasCredFields: Boolean = false,
        val error: String? = null,
    )

    private fun parseServerEntry(o: JSONObject, index: Int): ParsedServer {
        val protoName = o.optString("protocol").trim().uppercase()
        val proto = try {
            LanProtocol.valueOf(protoName)
        } catch (_: Throwable) {
            return ParsedServer(error = "servers[$index]: 不支持的协议 $protoName")
        }
        val host = o.optString("host").trim()
        if (host.isEmpty()) return ParsedServer(error = "servers[$index]: 主机地址不能为空")
        val port = o.optInt("port", 0)
        if (proto == LanProtocol.DLNA && port != 0) {
            return ParsedServer(error = "servers[$index]: DLNA 端口必须为 0")
        }
        if (proto != LanProtocol.DLNA && port !in 0..65535) {
            return ParsedServer(error = "servers[$index]: 端口越界")
        }
        val rootPath = o.optString("rootPath").trim()
        if (rootPath.isNotEmpty() && !LanPaths.isSafeRelative(rootPath)) {
            return ParsedServer(error = "servers[$index]: rootPath 必须是相对路径且不含 ..")
        }
        val id = o.optString("id").trim().ifEmpty { UUID.randomUUID().toString() }
        val cfg = try {
            LanServerConfig(
                id = id,
                protocol = proto,
                host = host,
                port = port,
                share = o.optString("share").trim(),
                rootPath = rootPath,
                displayName = o.optString("displayName").trim(),
                anonymous = o.optBoolean("anonymous", false),
                hostKeyFingerprint = if (o.isNull("hostKeyFingerprint")) null else o.optString("hostKeyFingerprint").trim().ifEmpty { null },
            )
        } catch (t: Throwable) {
            return ParsedServer(error = "servers[$index]: ${t.message}")
        }
        val hasCreds = o.has("user") || o.has("pass")
        val creds = if (hasCreds) (o.optString("user") to o.optString("pass")) else null
        return ParsedServer(config = cfg, creds = creds, hasCredFields = hasCreds)
    }

    private fun authenticate(
        method: String,
        path: String,
        headers: Map<String, String>,
        body: ByteArray,
    ): AuthContext? {
        val deviceId = headers[HDR_DEVICE]?.trim().orEmpty()
        val tsStr = headers[HDR_TS]?.trim().orEmpty()
        val nonce = headers[HDR_NONCE]?.trim()?.lowercase().orEmpty()
        val sigB64 = headers[HDR_SIG]?.trim().orEmpty()
        if (deviceId.isEmpty() || tsStr.isEmpty() || nonce.length < 16 || sigB64.isEmpty()) return null

        val ts = tsStr.toLongOrNull() ?: return null
        val nowSec = clockSec()
        if (kotlin.math.abs(nowSec - ts) > CLOCK_SKEW_TOLERANCE_SEC) return null

        val key = store.sessionKey(deviceId) ?: return null
        val expectedB64 = CompanionCrypto.signRequestB64(key, method, path, tsStr, nonce, body)
        val got = try {
            CompanionCrypto.base64Decode(sigB64)
        } catch (_: Throwable) {
            return null
        }
        val exp = CompanionCrypto.base64Decode(expectedB64)
        if (got.size != exp.size || !CompanionCrypto.constantTimeEquals(got, exp)) return null
        if (!nonceCache.recordIfFresh(deviceId, nonce)) return null
        store.touch(deviceId, clockMs())
        return AuthContext(deviceId, key, tsStr, nonce)
    }

    private fun lastAuthFailure(headers: Map<String, String>): HttpResponse {
        val ts = headers[HDR_TS]?.trim()?.toLongOrNull()
        val nowSec = clockSec()
        if (ts != null && kotlin.math.abs(nowSec - ts) > CLOCK_SKEW_TOLERANCE_SEC) {
            val obj = JSONObject()
                .put("error", "clock_skew")
                .put("message", "设备时间偏差过大，请重新校时")
                .put("serverTimeSec", nowSec)
            return HttpResponse(401, "Unauthorized", obj.toString())
        }
        return err(401, "Unauthorized", "unauthorized", "未配对或签名校验失败")
    }

    private fun okEnvelope(auth: AuthContext, method: String, path: String, plaintext: String): HttpResponse {
        val env = CompanionCrypto.encryptGcm(
            sessionKey = auth.sessionKey,
            plaintext = plaintext.toByteArray(Charsets.UTF_8),
            aad = CompanionCrypto.responseAad(method, path, auth.ts, auth.nonce),
        )
        return ok(
            JSONObject()
                .put("v", ENVELOPE_VERSION)
                .put("ivB64", env.ivB64)
                .put("ctB64", env.ctB64),
        )
    }

    private fun buildInfoJson(info: CompanionInfo): JSONObject {
        val o = JSONObject()
            .put("protocolVersion", PROTOCOL_VERSION)
            .put("instanceId", info.instanceId)
            .put("serverTimeSec", clockSec())
            .put("name", info.name)
            .put("appVersion", info.appVersion)
            .put("abi", info.abi)
            .put("codecInstalled", info.codecInstalled)
            .put("codecVersion", info.codecVersion ?: JSONObject.NULL)
            .put("companionEnabled", info.companionEnabled)
            .put("activeScreen", info.activeScreen)
            .put("textInputFocused", info.textInputFocused)
            .put("textInputIsPassword", info.textInputIsPassword)
        val pb = info.playback
        if (pb != null) {
            o.put(
                "playback",
                JSONObject()
                    .put("title", pb.title)
                    .put("state", pb.state)
                    .put("positionMs", pb.positionMs)
                    .put("durationMs", pb.durationMs)
                    .put("speed", pb.speed.toDouble())
                    .put("volume", pb.volume)
                    .put("muted", pb.muted)
                    .put("isLive", pb.isLive),
            )
        } else {
            o.put("playback", JSONObject.NULL)
        }
        return o
    }

    private fun parseJson(bytes: ByteArray): JSONObject? = try {
        if (bytes.isEmpty()) null else JSONObject(String(bytes, Charsets.UTF_8))
    } catch (_: Throwable) {
        null
    }

    private fun ok(obj: JSONObject): HttpResponse = HttpResponse(200, "OK", obj.toString())

    private fun err(status: Int, reason: String, code: String, message: String): HttpResponse =
        HttpResponse(status, reason, JSONObject().put("error", code).put("message", message).toString())

    private fun isHttpUrl(url: String): Boolean {
        val low = url.lowercase()
        return (low.startsWith("http://") || low.startsWith("https://")) && url.length > 10
    }

    private fun normalizeLiveUrl(url: String): String = url.trim().trimEnd('/')

    companion object {
        private const val TAG = "CompanionApi"
        const val PROTOCOL_VERSION = 1
        const val ENVELOPE_VERSION = 1
        const val CLOCK_SKEW_TOLERANCE_SEC = 60L

        const val PATH_PREFIX = "/companion/v1/"
        const val PATH_INFO = "/companion/v1/info"
        const val PATH_PAIR_START = "/companion/v1/pair/start"
        const val PATH_PAIR_CONFIRM = "/companion/v1/pair/confirm"
        const val PATH_UNPAIR = "/companion/v1/unpair"
        const val PATH_CONTROL = "/companion/v1/control"
        const val PATH_CONFIG = "/companion/v1/config"

        const val BODY_LIMIT_DEFAULT = 32 * 1024
        const val BODY_LIMIT_CONFIG = 1024 * 1024

        const val HDR_DEVICE = "x-eb-device"
        const val HDR_TS = "x-eb-ts"
        const val HDR_NONCE = "x-eb-nonce"
        const val HDR_SIG = "x-eb-sig"

        val ALLOWED_ACTIONS = setOf(
            "DPAD_UP", "DPAD_DOWN", "DPAD_LEFT", "DPAD_RIGHT",
            "OK", "BACK", "MENU", "HOME",
            "PLAY", "PAUSE", "PLAY_PAUSE",
            "SEEK_BY", "SEEK_TO", "SPEED_SET",
            "VOL_UP", "VOL_DOWN", "MUTE_TOGGLE",
            "CHANNEL_UP", "CHANNEL_DOWN", "CHANNEL_LIST_TOGGLE",
            "LINE_NEXT", "LINE_PREV",
            "INPUT_TEXT",
        )

        fun bodyLimitForPath(pathLower: String): Int = when {
            pathLower == PATH_CONFIG -> BODY_LIMIT_CONFIG
            pathLower.startsWith(PATH_PREFIX) -> BODY_LIMIT_DEFAULT
            else -> -1
        }
    }
}
