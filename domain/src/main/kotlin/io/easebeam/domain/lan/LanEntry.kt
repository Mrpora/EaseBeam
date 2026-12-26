package io.easebeam.domain.lan

/**
 * 局域网文件树节点（spec §3.1）。由各 LanBrowser 产出，path 为服务器内相对路径
 * （各浏览器负责先经 [LanPaths.normalize] 规范化）。
 *
 * [isVideo]/[isSubtitle]/[isAudio]/[isImage] 由 [VideoTypes] 判定，仅对文件生效（目录恒为否）。
 */
data class LanEntry(
    val name: String,
    val path: String,
    val isDir: Boolean,
    val size: Long,
    val mtimeMs: Long,
    /**
     * DLNA `upnp:albumArtURI`（W5 T4 albumArt 先查后抓通路，spec D4 加分项）：仅 DLNA
     * 浏览通路由 [DidlParser] 填充，其余协议浏览器/构造点恒默认空串（非 DLNA 无此
     * 元数据语义）。缩略图 UI（M3BrowseActivity 视频行）消费：非空且 http(s) 时走
     * Fetcher `fetchFromAlbumArt` 入口，命中即不触发首帧抓取。
     */
    val albumArtUri: String = "",
) {
    val isVideo: Boolean get() = !isDir && VideoTypes.isVideo(name)

    val isSubtitle: Boolean get() = !isDir && VideoTypes.isSubtitle(name)

    val isAudio: Boolean get() = !isDir && VideoTypes.isAudio(name)

    val isImage: Boolean get() = !isDir && VideoTypes.isImage(name)

    val isMarkdown: Boolean get() = !isDir && VideoTypes.isMarkdown(name)

    val isPdf: Boolean get() = !isDir && VideoTypes.isPdf(name)

    val isText: Boolean get() = !isDir && VideoTypes.isText(name)
}
