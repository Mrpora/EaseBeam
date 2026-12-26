package io.easebeam.companion.state

import io.easebeam.companion.contract.CompanionInfoDto
import io.easebeam.companion.contract.CompanionPrefs
import io.easebeam.companion.contract.ConfigPayloadDto
import io.easebeam.companion.contract.ConfigPushResultDto
import io.easebeam.companion.contract.ConfigValidator
import io.easebeam.companion.contract.DiscoveredTv
import io.easebeam.companion.contract.LiveSourceTemplate
import io.easebeam.companion.contract.M3uPreviewStats
import io.easebeam.companion.contract.PairedTvRecord
import io.easebeam.companion.contract.RemoteMode
import io.easebeam.companion.contract.ServerTemplate
import io.easebeam.companion.contract.ThemeMode
import io.easebeam.companion.contract.VaultSnapshot
import io.easebeam.companion.crypto.CompanionCrypto
import io.easebeam.companion.discovery.TvDiscovery
import io.easebeam.companion.network.ApiResult
import io.easebeam.companion.network.CompanionClient
import io.easebeam.companion.network.PendingPairingSession
import io.easebeam.companion.platform.AppLog
import io.easebeam.companion.platform.currentEpochMs
import io.easebeam.companion.platform.currentEpochSec
import io.easebeam.companion.platform.defaultDeviceName
import io.easebeam.companion.platform.performHaptic
import io.easebeam.companion.storage.CompanionVault
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

enum class AppTab(val label: String) {
    REMOTE("遥控"),
    RESOURCES("资源"),
    DEVICES("设备"),
    SETTINGS("设置"),
}

data class PushReportItem(
    val tvId: String,
    val tvName: String,
    val success: Boolean,
    val summary: String,
    val errors: List<String> = emptyList(),
)

data class CompanionUiState(
    val tab: AppTab = AppTab.REMOTE,
    val prefs: CompanionPrefs = CompanionPrefs(),
    val discovered: List<DiscoveredTv> = emptyList(),
    val isScanning: Boolean = false,
    val pairedTvs: List<PairedTvRecord> = emptyList(),
    val activeInfo: CompanionInfoDto? = null,
    val activeOnline: Boolean = false,
    val servers: List<ServerTemplate> = emptyList(),
    val liveSources: List<LiveSourceTemplate> = emptyList(),
    val pairingTargetName: String? = null,
    val pairingInProgress: Boolean = false,
    val pairingError: String? = null,
    val toastMessage: String? = null,
    val m3uPreviewStats: M3uPreviewStats? = null,
    val m3uPreviewError: String? = null,
    val m3uPreviewLoading: Boolean = false,
    val pushInProgress: Boolean = false,
    val pushReports: List<PushReportItem> = emptyList(),
    val manualAddLoading: Boolean = false,
    val manualAddError: String? = null,
) {
    val activeTv: PairedTvRecord?
        get() = pairedTvs.firstOrNull { it.instanceId == prefs.activeInstanceId } ?: pairedTvs.firstOrNull()
}

class CompanionController(
    private val vault: CompanionVault,
    private val discovery: TvDiscovery,
    private val client: CompanionClient = CompanionClient(),
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var snapshot: VaultSnapshot = loadAndBootstrapVault()
    private var pendingPairing: PendingPairingSession? = null
    private var pendingPairingMeta: Pair<String, CompanionInfoDto>? = null
    private var pollJob: Job? = null
    private var isForeground: Boolean = true

    private val _state = MutableStateFlow(
        CompanionUiState(
            prefs = snapshot.prefs,
            pairedTvs = snapshot.pairedTvs,
            servers = snapshot.servers,
            liveSources = snapshot.liveSources,
        ),
    )
    val state: StateFlow<CompanionUiState> = _state.asStateFlow()

    init {
        scope.launch {
            discovery.devices.collect { found ->
                rebindDiscoveredIps(found)
                _state.update { it.copy(discovered = found) }
            }
        }
        scope.launch {
            discovery.isScanning.collect { scanning ->
                _state.update { it.copy(isScanning = scanning) }
            }
        }
        if (snapshot.prefs.privacyAccepted) {
            startDiscovery()
            startPolling()
        }
    }

    private fun loadAndBootstrapVault(): VaultSnapshot {
        val loaded = vault.load()
        if (loaded.prefs.clientDeviceId.isNotBlank()) return loaded
        val updated = loaded.copy(
            prefs = loaded.prefs.copy(
                clientDeviceId = "cp-${CompanionCrypto.randomHex(8)}",
                clientDeviceName = defaultDeviceName(),
            ),
        )
        vault.save(updated)
        return updated
    }

    private fun commitSnapshot(next: VaultSnapshot) {
        snapshot = next
        vault.save(next)
        _state.update {
            it.copy(
                prefs = next.prefs,
                pairedTvs = next.pairedTvs,
                servers = next.servers,
                liveSources = next.liveSources,
            )
        }
    }

    fun onForegroundChanged(foreground: Boolean) {
        isForeground = foreground
        if (foreground && snapshot.prefs.privacyAccepted) {
            startDiscovery()
            startPolling()
        } else {
            pollJob?.cancel()
            pollJob = null
            discovery.stop()
        }
    }

    fun acceptPrivacy() {
        val next = snapshot.copy(prefs = snapshot.prefs.copy(privacyAccepted = true))
        commitSnapshot(next)
        startDiscovery()
        startPolling()
    }

    fun selectTab(tab: AppTab) {
        _state.update { it.copy(tab = tab) }
    }

    fun clearToast() {
        _state.update { it.copy(toastMessage = null) }
    }

    private fun showToast(msg: String) {
        _state.update { it.copy(toastMessage = msg) }
    }

    fun startDiscovery() {
        if (!snapshot.prefs.privacyAccepted) return
        AppLog.info("Discovery", "scan started")
        discovery.start()
    }

    private fun startPolling() {
        pollJob?.cancel()
        pollJob = scope.launch {
            while (isActive && isForeground) {
                val tv = _state.value.activeTv
                if (tv != null) {
                    when (val res = client.fetchInfo(tv.host, tv.port)) {
                        is ApiResult.Ok -> {
                            val info = res.data
                            if (info.instanceId.isNotBlank() && info.instanceId == tv.instanceId) {
                                val offset = info.serverTimeSec - currentEpochSec()
                                updateTvMeta(info, tv.host, tv.port, offset)
                            }
                            _state.update { it.copy(activeInfo = info, activeOnline = true) }
                        }
                        is ApiResult.Err -> {
                            _state.update { it.copy(activeOnline = false) }
                        }
                    }
                } else {
                    _state.update { it.copy(activeInfo = null, activeOnline = false) }
                }
                delay(2_000L)
            }
        }
    }

    private fun rebindDiscoveredIps(found: List<DiscoveredTv>) {
        if (found.isEmpty() || snapshot.pairedTvs.isEmpty()) return
        var changed = false
        val updated = snapshot.pairedTvs.map { rec ->
            val hit = found.firstOrNull { it.instanceId == rec.instanceId }
            if (hit != null && (hit.host != rec.host || hit.port != rec.port || hit.name != rec.name || hit.codecInstalled != rec.codecInstalled)) {
                changed = true
                rec.copy(
                    host = hit.host,
                    port = hit.port,
                    name = hit.name,
                    appVersion = hit.appVersion.ifBlank { rec.appVersion },
                    abi = hit.abi.ifBlank { rec.abi },
                    codecInstalled = hit.codecInstalled,
                    codecVersion = hit.codecVersion,
                    lastSeenMs = currentEpochMs(),
                )
            } else {
                rec
            }
        }
        if (changed) commitSnapshot(snapshot.copy(pairedTvs = updated))
    }

    private fun updateTvMeta(info: CompanionInfoDto, host: String, port: Int, clockOffset: Long) {
        val list = snapshot.pairedTvs.map { rec ->
            if (rec.instanceId == info.instanceId) {
                rec.copy(
                    name = info.name.ifBlank { rec.name },
                    host = host,
                    port = port,
                    appVersion = info.appVersion,
                    abi = info.abi,
                    codecInstalled = info.codecInstalled,
                    codecVersion = info.codecVersion,
                    clockOffsetSec = clockOffset,
                    lastSeenMs = currentEpochMs(),
                )
            } else rec
        }
        snapshot = snapshot.copy(pairedTvs = list)
        _state.update { it.copy(pairedTvs = list) }
    }

    fun selectActiveTv(instanceId: String) {
        commitSnapshot(snapshot.copy(prefs = snapshot.prefs.copy(activeInstanceId = instanceId)))
        startPolling()
    }

    fun addManualTvAndStartPairing(host: String, portStr: String) {
        val cleanHost = host.trim()
        val port = portStr.trim().toIntOrNull() ?: 49152
        if (cleanHost.isEmpty() || port !in 1..65535) {
            _state.update { it.copy(manualAddError = "请输入正确的局域网 IP 和端口（默认 49152）") }
            return
        }
        scope.launch {
            _state.update { it.copy(manualAddLoading = true, manualAddError = null) }
            when (val infoRes = client.fetchInfo(cleanHost, port)) {
                is ApiResult.Ok -> {
                    _state.update { it.copy(manualAddLoading = false) }
                    beginPairing(cleanHost, port, infoRes.data)
                }
                is ApiResult.Err -> {
                    _state.update { it.copy(manualAddLoading = false, manualAddError = "连接失败：${infoRes.message}") }
                }
            }
        }
    }

    fun startPairingWithDiscovered(tv: DiscoveredTv) {
        scope.launch {
            when (val infoRes = client.fetchInfo(tv.host, tv.port)) {
                is ApiResult.Ok -> beginPairing(tv.host, tv.port, infoRes.data)
                is ApiResult.Err -> showToast("无法连接 ${tv.name}：${infoRes.message}")
            }
        }
    }

    private suspend fun beginPairing(host: String, port: Int, info: CompanionInfoDto) {
        if (!info.companionEnabled) {
            showToast("电视端已关闭「手机遥控」开关，请在电视设置中开启")
            return
        }
        _state.update {
            it.copy(
                pairingTargetName = info.name.ifBlank { host },
                pairingInProgress = true,
                pairingError = null,
            )
        }
        when (val res = client.startPairing(host, port, snapshot.prefs.clientDeviceId, snapshot.prefs.clientDeviceName)) {
            is ApiResult.Ok -> {
                pendingPairing = res.data
                pendingPairingMeta = host to info
                _state.update { it.copy(pairingInProgress = false) }
            }
            is ApiResult.Err -> {
                _state.update {
                    it.copy(
                        pairingTargetName = null,
                        pairingInProgress = false,
                        pairingError = res.message,
                    )
                }
                showToast("配对发起失败：${res.message}")
            }
        }
    }

    fun submitPairingPin(pin: String) {
        val sess = pendingPairing ?: return
        val (host, info) = pendingPairingMeta ?: return
        if (pin.length != 6 || !pin.all { it.isDigit() }) {
            _state.update { it.copy(pairingError = "请输入 6 位数字配对码") }
            return
        }
        scope.launch {
            _state.update { it.copy(pairingInProgress = true, pairingError = null) }
            when (val res = client.confirmPairing(sess, pin)) {
                is ApiResult.Ok -> {
                    val now = currentEpochMs()
                    val rec = PairedTvRecord(
                        instanceId = info.instanceId,
                        name = info.name.ifBlank { host },
                        host = host,
                        port = sess.port,
                        appVersion = info.appVersion,
                        abi = info.abi,
                        codecInstalled = info.codecInstalled,
                        codecVersion = info.codecVersion,
                        sessionKeyB64 = CompanionCrypto.base64Encode(res.data),
                        clockOffsetSec = info.serverTimeSec - currentEpochSec(),
                        pairedAtMs = now,
                        lastSeenMs = now,
                    )
                    val list = snapshot.pairedTvs.filterNot { it.instanceId == rec.instanceId } + rec
                    commitSnapshot(
                        snapshot.copy(
                            pairedTvs = list,
                            prefs = snapshot.prefs.copy(activeInstanceId = rec.instanceId),
                        ),
                    )
                    pendingPairing = null
                    pendingPairingMeta = null
                    _state.update {
                        it.copy(
                            pairingTargetName = null,
                            pairingInProgress = false,
                            pairingError = null,
                            activeInfo = info,
                            activeOnline = true,
                            tab = AppTab.REMOTE,
                        )
                    }
                    showToast("已配对：${rec.name}")
                }
                is ApiResult.Err -> {
                    _state.update { it.copy(pairingInProgress = false, pairingError = res.message) }
                    if (res.code == 410 || res.code == 429) {
                        pendingPairing = null
                        pendingPairingMeta = null
                    }
                }
            }
        }
    }

    fun cancelPairing() {
        pendingPairing = null
        pendingPairingMeta = null
        _state.update { it.copy(pairingTargetName = null, pairingInProgress = false, pairingError = null) }
    }

    fun removePairedTv(instanceId: String) {
        val target = snapshot.pairedTvs.firstOrNull { it.instanceId == instanceId }
        val remaining = snapshot.pairedTvs.filterNot { it.instanceId == instanceId }
        val nextActive = if (snapshot.prefs.activeInstanceId == instanceId) remaining.firstOrNull()?.instanceId else snapshot.prefs.activeInstanceId
        commitSnapshot(
            snapshot.copy(
                pairedTvs = remaining,
                prefs = snapshot.prefs.copy(activeInstanceId = nextActive),
            ),
        )
        if (target != null) {
            scope.launch { client.unpair(target, snapshot.prefs.clientDeviceId) }
        }
        showToast("已移除设备")
    }

    fun sendKey(action: String, seekMs: Long? = null, speed: Float? = null, haptic: Boolean = true) {
        if (haptic && snapshot.prefs.hapticsEnabled) performHaptic()
        val tv = _state.value.activeTv ?: run {
            showToast("请先在「设备」页配对电视")
            return
        }
        scope.launch {
            when (val res = client.sendControl(
                tv = tv,
                clientDeviceId = snapshot.prefs.clientDeviceId,
                action = action,
                seekMs = seekMs,
                speed = speed,
                onClockOffsetUpdated = { newOffset -> saveClockOffset(tv.instanceId, newOffset) },
            )) {
                is ApiResult.Ok -> if (!res.data.ok && res.data.message.isNotBlank()) showToast(res.data.message)
                is ApiResult.Err -> if (res.code != 409) showToast(res.message) else showToast(res.message)
            }
        }
    }

    fun sendText(text: String, replaceAll: Boolean) {
        val tv = _state.value.activeTv ?: run {
            showToast("请先配对电视")
            return
        }
        scope.launch {
            when (val res = client.sendControl(
                tv = tv,
                clientDeviceId = snapshot.prefs.clientDeviceId,
                action = "INPUT_TEXT",
                text = text,
                replaceAll = replaceAll,
                onClockOffsetUpdated = { newOffset -> saveClockOffset(tv.instanceId, newOffset) },
            )) {
                is ApiResult.Ok -> showToast(if (res.data.ok) "已发送到电视输入框" else res.data.message)
                is ApiResult.Err -> showToast(res.message)
            }
        }
    }

    private fun saveClockOffset(instanceId: String, offset: Long) {
        val list = snapshot.pairedTvs.map { if (it.instanceId == instanceId) it.copy(clockOffsetSec = offset) else it }
        commitSnapshot(snapshot.copy(pairedTvs = list))
    }

    // ---- 资源模板 CRUD ----

    fun saveServer(server: ServerTemplate): String? {
        ConfigValidator.validateServer(server)?.let { return it }
        val list = snapshot.servers.toMutableList()
        val idx = list.indexOfFirst { it.id == server.id }
        if (idx >= 0) list[idx] = server else list.add(server)
        commitSnapshot(snapshot.copy(servers = list))
        showToast("已保存服务器模板")
        return null
    }

    fun deleteServer(id: String) {
        commitSnapshot(snapshot.copy(servers = snapshot.servers.filterNot { it.id == id }))
    }

    fun saveLiveSource(source: LiveSourceTemplate): String? {
        ConfigValidator.validateLiveSource(source)?.let { return it }
        val list = snapshot.liveSources.toMutableList()
        val idx = list.indexOfFirst { it.id == source.id }
        if (idx >= 0) list[idx] = source else list.add(source)
        commitSnapshot(snapshot.copy(liveSources = list))
        showToast("已保存直播源模板")
        return null
    }

    fun deleteLiveSource(id: String) {
        commitSnapshot(snapshot.copy(liveSources = snapshot.liveSources.filterNot { it.id == id }))
    }

    fun previewM3u(url: String) {
        if (!ConfigValidator.isHttpUrl(url)) {
            _state.update { it.copy(m3uPreviewError = "地址须为 http:// 或 https://", m3uPreviewStats = null) }
            return
        }
        scope.launch {
            _state.update { it.copy(m3uPreviewLoading = true, m3uPreviewError = null, m3uPreviewStats = null) }
            when (val res = client.previewM3uUrl(url.trim())) {
                is ApiResult.Ok -> {
                    val stats = ConfigValidator.extractM3uStats(res.data)
                    _state.update { it.copy(m3uPreviewLoading = false, m3uPreviewStats = stats) }
                }
                is ApiResult.Err -> {
                    _state.update { it.copy(m3uPreviewLoading = false, m3uPreviewError = res.message) }
                }
            }
        }
    }

    fun clearM3uPreview() {
        _state.update { it.copy(m3uPreviewStats = null, m3uPreviewError = null, m3uPreviewLoading = false) }
    }

    fun pushConfigToTvs(
        tvIds: Set<String>,
        mode: String,
        serverIds: Set<String>,
        liveIds: Set<String>,
    ) {
        if (tvIds.isEmpty()) {
            showToast("请至少选择一台电视")
            return
        }
        val payload = ConfigPayloadDto(
            mode = mode,
            servers = snapshot.servers.filter { it.id in serverIds },
            liveSources = snapshot.liveSources.filter { it.id in liveIds },
        )
        scope.launch {
            _state.update { it.copy(pushInProgress = true, pushReports = emptyList()) }
            val reports = ArrayList<PushReportItem>()
            for (tv in snapshot.pairedTvs.filter { it.instanceId in tvIds }) {
                when (val res = client.pushConfig(
                    tv = tv,
                    clientDeviceId = snapshot.prefs.clientDeviceId,
                    payload = payload,
                    onClockOffsetUpdated = { off -> saveClockOffset(tv.instanceId, off) },
                )) {
                    is ApiResult.Ok -> {
                        val r: ConfigPushResultDto = res.data
                        AppLog.info("Config", "push ok tv=${tv.name} applied=${r.applied} skipped=${r.skipped} errs=${r.errors.size}")
                        reports.add(
                            PushReportItem(
                                tvId = tv.instanceId,
                                tvName = tv.name,
                                success = r.errors.isEmpty(),
                                summary = "已应用 ${r.applied} 项 · 跳过 ${r.skipped} 项",
                                errors = r.errors,
                            ),
                        )
                    }
                    is ApiResult.Err -> {
                        AppLog.warn("Config", "push err tv=${tv.name} msg=${res.message}")
                        reports.add(
                            PushReportItem(
                                tvId = tv.instanceId,
                                tvName = tv.name,
                                success = false,
                                summary = res.message,
                            ),
                        )
                    }
                }
            }
            _state.update { it.copy(pushInProgress = false, pushReports = reports) }
        }
    }

    fun pullConfigFromActiveTv() {
        val tv = _state.value.activeTv ?: run {
            showToast("请先选择一台已配对电视")
            return
        }
        scope.launch {
            when (val res = client.pullConfig(
                tv = tv,
                clientDeviceId = snapshot.prefs.clientDeviceId,
                onClockOffsetUpdated = { off -> saveClockOffset(tv.instanceId, off) },
            )) {
                is ApiResult.Ok -> {
                    val mergedServers = snapshot.servers.toMutableList()
                    for (srv in res.data.servers) {
                        val idx = mergedServers.indexOfFirst { it.id == srv.id || (it.protocol == srv.protocol && it.host.equals(srv.host, true) && it.port == srv.port && it.share == srv.share) }
                        if (idx >= 0) mergedServers[idx] = srv else mergedServers.add(srv)
                    }
                    val mergedLive = snapshot.liveSources.toMutableList()
                    for (lv in res.data.liveSources) {
                        val idx = mergedLive.indexOfFirst { it.id == lv.id || it.url == lv.url }
                        if (idx >= 0) mergedLive[idx] = lv else mergedLive.add(lv)
                    }
                    commitSnapshot(snapshot.copy(servers = mergedServers, liveSources = mergedLive))
                    AppLog.info("Config", "pull ok servers=${res.data.servers.size} live=${res.data.liveSources.size}")
                    showToast("已拉取 ${res.data.servers.size} 个服务器、${res.data.liveSources.size} 个直播源")
                }
                is ApiResult.Err -> {
                    AppLog.warn("Config", "pull err msg=${res.message}")
                    showToast("拉取失败：${res.message}")
                }
            }
        }
    }

    fun setThemeMode(mode: ThemeMode) {
        commitSnapshot(snapshot.copy(prefs = snapshot.prefs.copy(themeMode = mode)))
    }

    fun setHaptics(enabled: Boolean) {
        commitSnapshot(snapshot.copy(prefs = snapshot.prefs.copy(hapticsEnabled = enabled)))
    }

    fun setRemoteMode(mode: RemoteMode) {
        commitSnapshot(snapshot.copy(prefs = snapshot.prefs.copy(remoteMode = mode)))
    }

    fun updateClientName(name: String) {
        val clean = name.trim().take(32).ifEmpty { defaultDeviceName() }
        commitSnapshot(snapshot.copy(prefs = snapshot.prefs.copy(clientDeviceName = clean)))
    }
}
