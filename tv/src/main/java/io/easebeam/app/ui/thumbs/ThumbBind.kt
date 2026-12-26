package io.easebeam.app.ui.thumbs

/**
 * 缩略图绑 id/占位分派纯函数面（W5 T4 Step 1，spec §1.5 绑 id 条款 / §1.7 边界表）：
 * 回调派发前由调用方（RecentRowView/HistoryCardView、M3BrowseActivity/BrowseRowView）
 * 核对「当前 bind 的 id == 请求句柄 recordId」——不一致即丢（Log.i `ThumbFetch`
 * "drop-by-id" 在调用方落，U17c 断言面）。
 *
 * **与 ThumbnailFetcher.classifySource 的同义披露**：[isPlaceholderSource] 只复刻
 * classifySource 的非 http(s) 分支（lan:// / rtsp:// / ftp:// 等 → 恒占位）——本函数
 * 是 UI 侧**请求前**的快速路（避免明知占位仍投池占队列），Fetcher 侧 classifySource
 * 是**池内**权威判定（音频 mime/扩展名兜底在彼侧），两处对「非 http(s)→占位」的
 * 判定语义一致，均有单测钉面；修改任一侧须同步核对另一侧。
 */
object ThumbBind {

    /** 未绑哨兵（bind 前回调到达）：恒拒绝落图，防复用错绑。 */
    const val UNBOUND: Long = -1L

    /**
     * 绑 id 校验（纯函数）：[boundId]=当前 View 已绑定的 record.id；[incomingId]=请求
     * 句柄携带的 recordId。同 id 放行；异 id / 未绑哨兵 [UNBOUND] 丢弃。
     */
    fun acceptBind(boundId: Long, incomingId: Long): Boolean =
        boundId != UNBOUND && boundId == incomingId

    /**
     * 源形态→占位分派（纯函数）：非 http(s)（`lan://` 持久源 / `rtsp://` / 空串等）→
     * true=恒占位（不发起请求——spec §1.7 诚实边界）；http(s) → false=可抓。
     */
    fun isPlaceholderSource(url: String): Boolean {
        val u = url.trim().lowercase()
        return !(u.startsWith("http://") || u.startsWith("https://"))
    }
}
