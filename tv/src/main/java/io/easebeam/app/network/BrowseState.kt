package io.easebeam.app.network

import io.easebeam.domain.lan.LanEntry
import io.easebeam.domain.lan.LanErrorCategory
import io.easebeam.domain.lan.LanProtocol
import java.text.Collator

/**
 * 浏览目录排序模式（M12 Task 1）。
 * 名称模式用注入的本地化 Collator；大小/时间模式以 `size`/`mtimeMs` 数值比较。
 */
enum class SortMode {
    NAME_ASC,
    NAME_DESC,
    SIZE_DESC,
    SIZE_ASC,
    DATE_DESC,
    DATE_ASC,
    ;

    companion object {
        /** 名称→模式；未知/null 回退 [NAME_ASC]。 */
        fun fromName(raw: String?): SortMode =
            values().firstOrNull { it.name == raw } ?: NAME_ASC
    }
}

/**
 * 浏览态状态机（spec §4.3；M2-W2 Task 10）——纯 Kotlin、零 Android import：
 * 路径栈、当前目录条目（排序/可见性过滤）、加载与错误态、大目录分批渲染游标。
 * NetworkActivity 驱动状态迁移并做「模型 → View」映射。
 *
 * 数据保留契约（§4.3 第 3 轮审查 P3-12）：每级目录保留 browser 返回的**全量条目**
 * （含 isSubtitle 条目）——W4 字幕匹配器消费目录缓存时零额外 IO；[visibleEntries]
 * 仅在 UI 渲染层隐藏字幕文件。若目录全部为字幕条目（无视频无子目录），UI 按
 * [subtitlesOnly] 显示禁用说明行。
 *
 * 排序（M12 Task 1）：文件夹恒前置且目录组内恒按本地化 Collator 名称升序；文件组按
 * [SortMode]（名称升/降、大小降/升、修改时间降/升），并列回退 Collator 名称升序。
 * Collator 构造注入（默认 locale 实例；JVM 纯实现无 Android 依赖）。
 *
 * 路径栈语义：path 为服务器内相对路径（`'/'` 分隔，`""`=根，LanBrowser 契约）；
 * 下钻 push、上级 pop（栈中各级条目随下钻缓存——上级返回零重取，MENU 刷新才重拉
 * 当前级）。根级 BACK 退出页面由调用方按 [canGoUp] 判定。
 *
 * 分批渲染（§4.3 大目录 >1000 条目）：[revealCount] 游标自 [PAGE_SIZE] 起步，
 * [ensureRevealedAround] 由滚动焦点逼近尾部时驱动，每批 [PAGE_SIZE] 条；
 * 状态条目数始终报过滤后全量可见数（[visibleTotal]）。
 *
 * 搜索过滤（M12 Task 1）：[visibleEntries]/[visibleTotal]/[ensureRevealedAround] 接受
 * 可选 `query`；null/空/全空白=不过滤，否则在隐藏字幕后的全量集合上按
 * `name.contains(query.trim(), ignoreCase = true)` 过滤，再按游标截断。
 *
 * 加载/错误态：[loading]/[error] 由调用方在发起/收尾 IO 时置位；错误经
 * LanErrorCategory 承载（UI 按 resKey 映射 strings——裁决 3-B），本类不做文案合成。
 */
class BrowseState(
    private val collator: Collator = Collator.getInstance(),
    sortMode: SortMode = SortMode.NAME_ASC,
) {

    /** 已加载目录级（path + 浏览器返回的**原始**条目缓存；排序在读取时按当前模式计算）。 */
    data class Level(val path: String, val raw: List<LanEntry>)

    private val levels = ArrayList<Level>()

    /** 加载态（UI 显示行级 spinner 文案）。 */
    var loading: Boolean = false

    /** 错误态（非 null=整页错误视图，按类别映射文案；OK 重试由调用方重拉当前级）。 */
    var error: LanErrorCategory? = null

    /** 分批渲染游标：当前级已揭示的可见条目数上限。 */
    var revealCount: Int = PAGE_SIZE
        private set

    /**
     * 当前排序模式。修改后整栈各级立即按新模式排序（排序在读取时按 raw 计算，故栈内
     * 各级同时生效），并重置分批揭示游标。
     */
    @set:JvmName("setSortModeProperty")
    var sortMode: SortMode = sortMode
        set(value) {
            field = value
            resetReveal()
        }

    /** 等价属性 setter（供调用方以方法形式切换排序模式）。 */
    fun setSortMode(mode: SortMode) {
        sortMode = mode
    }

    // ------------------------------------------------------------ 路径栈

    /** 当前目录相对路径（`""`=根）。 */
    val currentPath: String get() = levels.lastOrNull()?.path ?: ""

    /** 已加载目录级数（只读；M12 Task 5 共享根 BACK 判据：loading 且已有一级才取消留在当前级）。 */
    val levelCount: Int get() = levels.size

    /**
     * 是否可上级：**栈深 ≥2 才存在上级**（根级=深度 1，仅表示入栈的根目录本身、无上级，
     * BACK 语义=退出页面）。此前的 isNotEmpty() 口径会把根级误判为「有上级」——渲染出
     * 指向自身的 ".." 行、OK 又误入空栈态（fix r2 M-N）。
     */
    val canGoUp: Boolean get() = levels.size > 1

    /** 面包屑段（不含服务器名；根级为空列表）。 */
    val breadcrumbSegments: List<String> get() = currentPath.split('/').filter { it.isNotEmpty() }

    /** 进入子目录（下钻）。保留原始条目，排序读取时按当前 [sortMode] 计算。 */
    fun push(path: String, entries: List<LanEntry>) {
        levels += Level(path, entries.toList())
        resetReveal()
    }

    /** 刷新当前级（MENU）：原位替换条目，路径栈深度不变。 */
    fun replaceTop(entries: List<LanEntry>) {
        if (levels.isEmpty()) return
        levels[levels.size - 1] = Level(levels[levels.size - 1].path, entries.toList())
        resetReveal()
    }

    /** 上级（弹出栈顶；调用方随后以弹出的 path 定位焦点行）。 */
    fun pop(): String? {
        val top = levels.removeLastOrNull() ?: return null
        resetReveal()
        return top.path
    }

    /** 整栈重置（切换服务器进入浏览态时）。 */
    fun reset() {
        levels.clear()
        resetReveal()
    }

    // ------------------------------------------------------------ 条目视图

    /** 当前级全量条目（按当前 [sortMode] 排序，含字幕文件——数据保留契约）。 */
    val currentEntries: List<LanEntry>
        get() = levels.lastOrNull()?.let { sort(it.raw) } ?: emptyList()

    /** UI 可见条目（字幕隐藏 → 可选 query 过滤 → 分批游标截断）。 */
    fun visibleEntries(query: String? = null): List<LanEntry> =
        visibleBase(query).take(revealCount)

    /** 当前级可见条目总数（状态栏「N 个条目」口径，不受分批游标影响）。 */
    fun visibleTotal(query: String? = null): Int = visibleBase(query).size

    /** 兼容属性访问（等价 `visibleTotal(null)`）；后续 UI 改造可迁至方法调用。 */
    val visibleTotal: Int get() = visibleTotal(null)

    /** 目录仅含字幕条目（无视频无子目录）→ UI 显示禁用说明行。 */
    val subtitlesOnly: Boolean
        get() = currentEntries.isNotEmpty() && currentEntries.all { it.isSubtitle }

    /** 滚动逼近已揭示尾部时续载一批；有续载发生返回 true（UI 需重渲染）。 */
    fun ensureRevealedAround(focusIndex: Int, query: String? = null): Boolean {
        val total = visibleTotal(query)
        if (focusIndex >= revealCount - PRE_REVEAL_MARGIN && revealCount < total) {
            revealCount = minOf(revealCount + PAGE_SIZE, total)
            return true
        }
        return false
    }

    /** 隐藏字幕后的全量集合（可选 query 过滤；query 为 null/空/全空白不过滤）。 */
    private fun visibleBase(query: String?): List<LanEntry> {
        val nonSubtitles = currentEntries.filter { !it.isSubtitle }
        val needle = query?.trim().orEmpty()
        if (needle.isEmpty()) return nonSubtitles
        return nonSubtitles.filter { it.name.contains(needle, ignoreCase = true) }
    }

    /** 重置分批揭示游标（搜索查询变更/跨目录清空时由调用方显式调用，M12 Task 6）。 */
    fun resetReveal() {
        revealCount = PAGE_SIZE
    }

    /**
     * 排序：文件夹恒前置且目录组内恒按 Collator 名称升序；文件按 [sortMode]，并列回退
     * Collator 名称升序。返回新列表，不改传入序。
     */
    private fun sort(entries: List<LanEntry>): List<LanEntry> {
        val mode = sortMode
        return entries.sortedWith(Comparator { a, b ->
            if (a.isDir != b.isDir) return@Comparator if (a.isDir) -1 else 1
            if (a.isDir) return@Comparator collator.compare(a.name, b.name)
            val primary = when (mode) {
                SortMode.NAME_ASC -> collator.compare(a.name, b.name)
                SortMode.NAME_DESC -> collator.compare(b.name, a.name)
                SortMode.SIZE_DESC -> b.size.compareTo(a.size)
                SortMode.SIZE_ASC -> a.size.compareTo(b.size)
                SortMode.DATE_DESC -> b.mtimeMs.compareTo(a.mtimeMs)
                SortMode.DATE_ASC -> a.mtimeMs.compareTo(b.mtimeMs)
            }
            if (primary != 0) primary else collator.compare(a.name, b.name)
        })
    }

    companion object {
        /** 分批渲染批大小（spec §4.3 每批 200）。 */
        const val PAGE_SIZE = 200

        /** 焦点距揭示尾部的提前量（逼近尾部即续载，滚动无感）。 */
        private const val PRE_REVEAL_MARGIN = 20
    }
}

/**
 * LanEntry.path → 浏览/播放用的协议口径**绝对路径**映射（T10 fix r1 C2；纯函数可测形态，
 * 本文件保持零 Android import）。
 *
 * 协议口径表（①席 C2 实证起源=SMB/DLNA/WEBDAV 三行，行随协议扩表；勿动各浏览器内部实现）：
 * - **SMB**：SmbBrowser 产出的 path 已是**服务器根相对全路径**（父路径拼名，
 *   `"$parentPath/$name"`）→ 原样返回，不组合（组合会产出 `A/A/B` 双前缀→错误页）；
 * - **DLNA**：path=子对象**自身 objectId**（DidlParser container/item 同口径）→ 原样
 *   返回，不组合（组合会污染 objectId→NOT_FOUND；播放用 resUrl(cfg, objectId) 同键）；
 * - **WEBDAV**：path 为**目录相对**（PropfindParser 剥 selfHref 后缀，domain 测试钉死）
 *   → 下钻与播放都需叠当前目录栈（[BrowseState.currentPath]），根级（空栈）原样；
 * - **FTP**（W3 T3 增行）：FtpBrowser 产出的 path 与 **SMB 同型**——服务器根相对全路径
 *   （父路径拼名，无前导 `/`，requireSafe 非绝对不变式；任务书 `"/a/b.mp4"` 口径的
 *   前导斜杠为表述宽泛，实测以无斜杠相对形态为准）→ 落原样返回分支（既有
 *   `protocol != WEBDAV` 判定零逻辑改动）；rootPath（初始目录）前缀由 FtpBrowser 在
 *   服务端指令侧叠加（与 SmbBrowser.toSmbPath 同型分工），不进条目 path；兼容性由
 *   FtpBrowserTest.rootPathComposesServerPathButEntriesStayBrowserSide 与 domain
 *   FtpListParser path 组合测试钉死。
 * - **SFTP**（W3 T4 增行）：SftpBrowser 产出的 path 与 **SMB/FTP 同型**——服务器根相对
 *   全路径（父路径拼名，无前导 `/`；sshj ls 条目名拼 parentPath）→ 落原样返回分支
 *   （`protocol != WEBDAV` 判定零逻辑改动）；rootPath（初始目录）前缀由 SftpBrowser 在
 *   服务端指令侧（SSH_FXP_OPENDIR 路径）叠加，不进条目 path（与 FtpBrowser.toFtpPath
 *   同型分工）。
 * - **NFS**（W3 T5 增行）：NfsBrowser 产出的 path 与 **SMB/FTP/SFTP 同型**——export
 *   相对全路径（父路径拼名，无前导 `/`，requireSafe 非绝对不变式）→ 落原样返回分支
 *   （`protocol != WEBDAV` 判定零逻辑改动）；export 前缀（cfg.share）由 NfsBrowser 在
 *   mount 侧承载（export 即浏览根——「所见目录树」从 export 根起算），条目 path 不含
 *   export 前缀（与 FTP/SFTP 的 rootPath 不入条目 path 同型分工；NFS 无 rootPath，
 *   初始目录语义由 export 承载）。兼容性由 NfsBrowserTest 路径闸+NfsBrowser.toNfsPath
 *   恒补前导 `/` 契约钉死。
 *
 * 调用点：openEntry 下钻（目录）与 playLanUri 的 LanUri.encode（文件）共用本映射，
 * 保证「所见即所播」。
 */
fun lanEntryAbsolutePath(protocol: LanProtocol, currentPath: String, entryPath: String): String {
    if (protocol != LanProtocol.WEBDAV) return entryPath
    val base = currentPath.trim('/')
    val rel = entryPath.trim('/')
    return when {
        base.isEmpty() -> rel
        rel.isEmpty() -> base
        else -> "$base/$rel"
    }
}
