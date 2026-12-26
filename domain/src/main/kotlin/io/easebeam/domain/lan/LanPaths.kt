package io.easebeam.domain.lan

/**
 * 服务器相对路径规范化与穿越防护（spec §5：'..' 段折叠/绝对化——服务端裁决 +
 * 客户端规范化双保险）。
 *
 * normalize 规则：
 * - `'/'` 与 `'\'` 均视为分隔符（SMB 分隔符兼容），统一折叠为 `'/'`；
 * - 空段折叠（`a//b` → `a/b`），`.` 段丢弃；
 * - `..` 弹出上一段，栈空则直接丢弃（绝不产出逃逸根的路径，越界部分被"绝对化"吸收）；
 * - 保留前导 `'/'`（绝对路径进出的形态不变），去尾 `'/'`。
 *
 * isSafeRelative 为**原始段判定**（折叠前）：非空、非绝对（不以分隔符开头）、
 * 任意分隔符切分下不含 `..` 段才为 true——用于目录树导航跳转前的入口校验。
 *
 * requireSafe 为浏览器入口闸（spec §5 客户端侧双保险的第一道）：list/openStream 前置
 * 调用，非法路径抛 IllegalArgumentException。七协议浏览器共用（W3 T2 收敛——原
 * SmbBrowser/WebDavBrowser 各持一份逐字重复副本；T3/T4/T5 新协议浏览器直接用本函数，
 * 禁止第 3 份复制）。
 */
object LanPaths {

    fun normalize(p: String): String {
        val leading = p.startsWith('/') || p.startsWith('\\')
        val out = ArrayDeque<String>()
        for (seg in p.split('/', '\\')) {
            when (seg) {
                "", "." -> {}
                ".." -> out.removeLastOrNull()
                else -> out.addLast(seg)
            }
        }
        if (out.isEmpty()) return if (leading) "/" else ""
        return (if (leading) "/" else "") + out.joinToString("/")
    }

    fun isSafeRelative(p: String): Boolean {
        if (p.isEmpty()) return false
        if (p.startsWith('/') || p.startsWith('\\')) return false
        return p.split('/', '\\').none { it == ".." }
    }

    /**
     * 浏览器入口闸（收敛版，W3 T2）：空路径按 [allowEmpty] 裁决（list 允许空路径=列根；
     * openStream 要求真实文件路径），非空路径须过 [isSafeRelative]（`..` 段/绝对路径
     * 拒绝）。消息与被收敛的两份副本逐字一致（既有行为零改动）。
     */
    fun requireSafe(path: String, allowEmpty: Boolean) {
        if (path.isEmpty()) {
            if (!allowEmpty) {
                throw IllegalArgumentException(
                    "unsafe path: 空（list 用 \"\" 列根；openStream 需真实文件路径）",
                )
            }
            return
        }
        if (!isSafeRelative(path)) {
            throw IllegalArgumentException("unsafe path: $path（含 .. 段或绝对路径）")
        }
    }
}
