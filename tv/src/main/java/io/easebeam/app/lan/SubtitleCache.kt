package io.easebeam.app.lan

import java.io.File
import java.io.IOException
import java.security.MessageDigest

/**
 * 外挂字幕 content 寻址磁盘缓存（设计 §3.4/§3.3 缓存治理；M2-W4 Task 3）。
 *
 * 落盘形态：`<cacheDir>/subtitles/<sha256-16>.<ext>`——文件名取内容 SHA-256 十六进制
 * 前 16 字符 + 原始扩展名（§3.4「统一转 UTF-8 写 cache/subtitles/<sha256-16>.<ext>」
 * 原文口径）。content 寻址的两层语义：
 * - **写盘去重**（T3 fix r1 ②I-1 措辞收敛）：同内容字幕命中既有文件（长度校验自愈后）
 *   直接复用，不重写盘、不重复占额度——下载本身每次 load 全量重发（content 寻址
 *   下载前去重不可知，非本层职责）；
 * - **命中即提新**：既有文件 touch `lastModified`=当前时刻——LRU 新鲜度由磁盘自持
 *   （进程重启后逐出序仍成立，无内存态索引需要重建）。
 *
 * **LRU 上限**：目录内全部文件总字节超 [maxBytes]（默认 20MB，§3.4 钉死值；测试经
 * 构造注入小阈值验证逐出序）即从最旧开始逐出至合规。逐出序=文件 `lastModified`
 * 升序（同刻按文件名字母序稳定），单文件自身超上限同样逐出（循环至合规或目录空）。
 *
 * **治理面（本 task 交付，接线归 T4）**：
 * - [evictLru]：超限回收语义（[put] 内自动触发，也可手动调用执行一次上限检查）；
 * - [evictAll]：全量清理语义——§3.4「App 启动与播放结束清理」两时机的调用面。
 *   落点定位（本 task 只定位不改动）：启动钩子=M1 无自定义 Application（manifest
 *   application 无 android:name，启动清理由 T4 在既有进程入口形态上决策落点）；
 *   播放结束=[PlayerActivity.onDestroy]（port.release 路径宿主）。
 *
 * 纯 java.io/File 实现（零 Android 依赖）——app JVM 单测源集直跑（LRU 纯逻辑钉序：
 * [SubtitleCacheTest] 临时目录真实读写 + 注入小阈值断言逐出对象与顺序）。
 *
 * 线程安全：全部公开方法 @Synchronized（put 与治理调用可并发，Loader 单候选串行
 * 落盘为既有形态，锁仅防 T4 治理调用与写盘交错）。
 *
 * 零遥测：无日志、无凭据语义（content 寻址文件名不含用户数据原文）。
 */
class SubtitleCache(
    private val dir: File,
    /** 缓存总字节上限（默认 20MB=§3.4；构造注入小阈值为测试专用口径）。 */
    private val maxBytes: Long = DEFAULT_MAX_BYTES,
) {

    /** 跨实例按规范化目录共享锁：多个 PlayerActivity 共享同一 cacheDir/subtitles/ 时串行互斥。 */
    private val dirLock: Any = lockForDir(dir)

    fun put(bytes: ByteArray, ext: String): File = synchronized(dirLock) {
        val normalizedExt = ext.trim().removePrefix(".").lowercase()
        require(EXT_REGEX.matches(normalizedExt)) { "字幕缓存扩展名非法：$ext" }
        if (!dir.exists() && !dir.mkdirs()) {
            throw IOException("字幕缓存目录创建失败：$dir")
        }
        val file = File(dir, sha256Hex16(bytes) + "." + normalizedExt)
        if (file.exists() && file.length() == bytes.size.toLong()) {
            file.setLastModified(System.currentTimeMillis())
            return@synchronized file
        }
        // 原子写入：先写临时文件再 rename，避免并发/崩溃留下半截字幕文件
        val tmp = File(dir, ".tmp_${file.name}_${System.nanoTime()}")
        try {
            tmp.writeBytes(bytes)
            if (file.exists() && !file.delete()) {
                throw IOException("旧字幕缓存文件替换失败：$file")
            }
            if (!tmp.renameTo(file)) {
                file.writeBytes(bytes)
                tmp.delete()
            }
        } catch (e: IOException) {
            tmp.delete()
            file.delete()
            throw e
        }
        evictLruLocked()
        file
    }

    /** 超限回收：总字节 > [maxBytes] 时按 LRU 序逐出至合规（[put] 内自动 + 可手动）。 */
    fun evictLru() = synchronized(dirLock) {
        evictLruLocked()
    }

    private fun evictLruLocked() {
        val files = dir.listFiles()?.filter { it.isFile && !it.name.startsWith(".tmp_") } ?: return
        var total = files.sumOf { it.length() }
        if (total <= maxBytes) return
        // LRU 序：lastModified 升序，同刻文件名字母序稳定（put 命中即提新保证序有效）
        val ordered = files.sortedWith(compareBy({ it.lastModified() }, { it.name }))
        for (f in ordered) {
            if (total <= maxBytes) break
            val len = f.length()
            if (f.delete()) total -= len
        }
    }

    /** 全量清理：目录内全部文件删除（目录本身保留——后续 put 复用同一路径）。 */
    fun evictAll() = synchronized(dirLock) {
        dir.listFiles()?.forEach { it.delete() }
    }

    /** 内容 SHA-256 十六进制（小写）前 16 字符——§3.4 文件名口径。 */
    private fun sha256Hex16(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
            .take(16)

    private companion object {
        /** §3.4 钉死：cache/subtitles LRU 上限 20MB。 */
        const val DEFAULT_MAX_BYTES: Long = 20L * 1024 * 1024

        /** 扩展名合法形态（归一化后）：1-8 位字母数字。 */
        val EXT_REGEX = Regex("[a-z0-9]{1,8}")

        val DIR_LOCKS = HashMap<String, Any>()

        fun lockForDir(dir: File): Any {
            val key = runCatching { dir.canonicalPath }.getOrElse { dir.absolutePath }
            return synchronized(DIR_LOCKS) {
                DIR_LOCKS.getOrPut(key) { Any() }
            }
        }
    }
}
