package io.easebeam.app.lan

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import io.easebeam.domain.lan.LanPaths
import io.easebeam.domain.lan.LanProtocol
import io.easebeam.domain.lan.LanServerConfig
import io.easebeam.domain.lan.LanUri
import java.io.IOException

/**
 * LAN 媒体数据源（spec §3.5）：`lan://` scheme → [LanBrowser.openStream] → ExoPlayer。
 * LAN 视频进播放器的唯一通道。
 *
 * URI 语义：`lan://<protocol>/<serverId>/<逐段 URL 编码相对路径>`（domain [LanUri]），
 * DataSpec.position → openStream offset（ExoPlayer seek 重建 DataSpec 的标准路径）。
 *
 * scheme 分派（media3 1.3.1 字节码实证语义，审查 R2/I-2 纠错）：本类只接受 `lan://`，
 * 其余 scheme 拒绝（IOException）。
 *
 * ⚠ T6 接线禁令：`DefaultDataSource.open` 原生分支仅 file/asset/content/rtmp/udp/data/
 * rawresource，**其余一切 scheme（含 http/https）无条件落 baseDataSource**——若按
 * `DefaultDataSource.Factory(context, Factory(...))` 把本工厂直灌 base，http/https 会
 * 误入本类（LanUri.decode 失败 → IOException），M1 HTTP 投屏立即回归。
 *
 * ✅ 正确 T6 配方（届时落地）：scheme 分派复合 DataSource——open() 按
 * dataSpec.uri.scheme 分派：`http(s)` → 现有伪装栈（ExoPlayerPort.buildDataSourceFactory
 * 产出的 DefaultDataSource 链，http 经 base 兜底）；`lan` → 本源；其余 scheme 交该链
 * 现状行为。W1 本类不被播放器接线，由 androidTest 直测 + T6 按上述配方注入。
 *
 * 凭据来源：构造注入的 [resolve]（serverId → 配置）。W1 由测试注入；W2 换 ServerStore；
 * 凭据本体不进 URI、不进日志（零遥测）。
 *
 * 协议面（T10 fix r1 C1 门卫放宽 → W3 T7）：SMB+WEBDAV（W2 播放面）+FTP/SFTP/NFS
 * （W3 T7 播放面，浏览器随 T3/T4/T5 进场，复合浏览器分派见 NetworkActivity
 * playbackBrowser）；DLNA 显式拒绝（res URL 直连豁免，D-M2-3，不经 lan://）；RTSP
 * 显式拒绝（rtsp:// 官方 RtspMediaSource 独立路由豁免，§3.5 P3-14，LanUri 双侧拒绝
 * 同口径——W3 T2 钉死）。原「W1 仅 SMB」门卫已移除——debug 注入与正式装配
 * （NetworkActivity）下 WEBDAV/FTP/SFTP/NFS lan:// 播放可达。
 *
 * 线程模型：open/read/close 全部发生在 ExoPlayer 单一 loading 线程（media3 契约），
 * 无需额外同步；[stream]/[uri] 用 @Volatile 覆盖 close 后 getUri 的跨线程读取。
 */
class LanDataSource(
    private val browser: LanBrowser,
    private val resolve: (String) -> LanServerConfig?,
) : DataSource {

    @Volatile
    private var stream: LanInputStream? = null

    @Volatile
    private var uri: Uri? = null

    /**
     * 事件转发占位：W1 无遥测、无带宽统计消费方，登记即忽略（T6/W2 如需 ExoPlayer
     * 事件链路再接 TransferListener 转发）。
     */
    override fun addTransferListener(transferListener: TransferListener) = Unit

    override fun open(dataSpec: DataSpec): Long {
        val uriString = dataSpec.uri.toString()
        val decoded = try {
            LanUri.decode(uriString)
        } catch (e: IllegalArgumentException) {
            throw IOException(
                "非 lan:// URI，scheme 分派由 SchemeDispatchDataSource 承担（本源仅接 lan://）：$uriString",
                e,
            )
        }
        // 协议门卫（T10 fix r1 C1 放宽 → W3 T7 再放宽）：
        // - SMB/WEBDAV = W2 播放面、FTP/SFTP/NFS = W3 T7 播放面（各协议
        //   LanBrowser.openStream 独立建连）；
        // - DLNA 显式拒绝：设计豁免走 res URL 直连（D-M2-3），不产 lan:// 也不经本源；
        // - RTSP 显式拒绝：设计独立例外走 rtsp:// 官方 RtspMediaSource 直连（§3.5
        //   P3-14），LanUri 亦双侧拒绝 RTSP（W3 T2 钉死）。
        when (decoded.protocol) {
            LanProtocol.SMB, LanProtocol.WEBDAV, LanProtocol.FTP, LanProtocol.SFTP, LanProtocol.NFS -> Unit
            LanProtocol.DLNA ->
                throw IOException("DLNA 播放走 res URL 直连，不经 lan://（D-M2-3）")
            LanProtocol.RTSP ->
                throw IOException("RTSP 播放走 rtsp:// 直连（RtspMediaSource 独立路由），不经 lan://（P3-14）")
        }
        // 路径安全前置（spec §5 客户端侧双保险）：openStream 内部还有一道，此处早失败早诊断
        require(LanPaths.isSafeRelative(decoded.path)) { "unsafe lan:// path: ${decoded.path}" }
        val baseCfg = resolve(decoded.serverId)
            ?: throw IOException("未知服务器：${decoded.serverId}（resolve 未命中，W2=ServerStore）")
        val cfg = decoded.applyShareTo(baseCfg)
        uri = dataSpec.uri
        val s = browser.openStream(cfg, decoded.path, dataSpec.position)
        stream = s
        val remaining = (s.length - dataSpec.position).coerceAtLeast(0)
        return if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
            minOf(dataSpec.length, remaining)
        } else {
            remaining
        }
    }

    override fun read(target: ByteArray, offset: Int, length: Int): Int {
        val s = stream ?: throw IOException("read 前未 open（lan:// 数据源契约违反）")
        return s.read(target, offset, length)
    }

    override fun getUri(): Uri? = uri

    /** 关流（LanInputStream.close 全链回收独立连接）；getUri 语义：close 后返回 null。 */
    override fun close() {
        try {
            stream?.close()
        } finally {
            stream = null
            uri = null
        }
    }

    /**
     * 数据源工厂。⚠ T6 禁止作为 DefaultDataSource 的 base 直灌（media3 1.3.1 中
     * http/https 亦无条件落 base，会误入 [LanDataSource]）——须按类 KDoc"正确 T6 配方"
     * 以复合 DataSource 按 scheme 分派（http(s)→现有伪装栈 / lan://→本源）。
     */
    class Factory(
        private val browser: LanBrowser,
        private val resolve: (String) -> LanServerConfig?,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource = LanDataSource(browser, resolve)
    }
}
