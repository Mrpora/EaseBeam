package io.easebeam.app.thumbs

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * 自研轻量 DiskLruCache——缩略图缓存盘上层（W5 spec §2.1 / C-D1 / C-D2，plan T2）。
 *
 * - **位置/容量**：root=`cacheDir/thumbnails/`（生产装配处传入），64MB LRU（默认
 *   [DEFAULT_MAX_BYTES]）；写入后超限 → 逐出至 **90% 水位**（防抖动：避免 1 图进
 *   1 图出的临界震荡）；负缓存 marker 计入容量、随淘汰一并删除。
 * - **形态**（JakeWharton DiskLruCache 思想自写，零新依赖）：
 *   ```
 *   root/
 *     journal                     # 头行 + 每行 PUT/DEL <entryName> <size>（文本追加）
 *     <idHash 前 2 位>/<idHash>-<resHash>.jpg    # 正缓存 entry（JPEG q75）
 *     <idHash 前 2 位>/<idHash>-<resHash>.neg    # 负缓存 marker（体=原因+时间戳）
 *   ```
 * - **journal 兜底**：打开失败/校验失败/与实际文件不一致 → **删目录 + 全量重建**
 *   （与 [clear] 共用同一 [rebuildEmpty] 实现）；读取路径全量容忍 miss，**零崩溃**
 *   ——cacheDir 被系统低存储清理/「清除缓存」突袭清空 = 常态输入非异常（C-D2 实证坑）。
 * - **负缓存两层模型**：盘上 marker 落点=本类；进程内 5min 冷却层由 T3 ThumbnailFetcher
 *   持有（本类只落盘上契约，不实现进程内层）。
 *
 * **线程纪律**：全部方法（get/put/putNegative/isNegative/totalBytes/clear）**仅可自
 * 后台线程调用**（T3 起统一走 ThumbnailExecutor 或等价后台线程）；主线程无 IO 纪律
 * 由调用方守护——本类内部另有互斥锁兜底，但不承诺主线程可调用。
 *
 * **异常收敛**：磁盘异常全吞并记 `Log.w("ThumbFetch", …)`（logtag 约定件④，T2 即
 * 生效）——对外表现为返回 null/false，零抛出。
 */
class ThumbnailCache(
    private val root: File,
    private val maxSizeBytes: Long = DEFAULT_MAX_BYTES,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {

    /** 单 entry 状态（LRU 序由 LinkedHashMap 访问序维护）。 */
    private class Entry(val size: Long, val negative: Boolean)

    private val lock = Any()
    private val lru = LinkedHashMap<String, Entry>(64, 0.75f, true) // accessOrder=true
    private var opened = false
    private var lastJournalWriteMs: Long = 0L

    // ---------------------------------------------------------------- 公开 API

    /**
     * 取缩略图位图：命中→解码位图；miss/源变（校验键不匹配）/负缓存命中/磁盘异常→
     * null（全量容忍 miss，零崩溃）。
     */
    fun get(key: CacheKey): Bitmap? {
        val bytes = getEncoded(key) ?: return null
        return decodeJpeg(bytes)
    }

    /** 放位图：JPEG q75、短边 ≤480px 编码后落盘（C-D2 裁决）；编码失败静默 false。 */
    fun put(key: CacheKey, bitmap: Bitmap): Boolean {
        val bytes = encodeJpeg(bitmap) ?: return false
        return putBytes(key, bytes)
    }

    /**
     * 负缓存写入：marker 文件（体=`原因\n时间戳`）；命中语义=「无图且短期勿重试」。
     * 盘上层的一半——进程内 5min 冷却在 T3 Fetcher。
     */
    fun putNegative(key: CacheKey, reason: String): Boolean = withLock {
        if (!ensureOpen()) return false
        val f = entryFile(key, negative = true)
        try {
            f.parentFile?.mkdirs()
            f.writeText("$reason\n${clock()}")
        } catch (e: Exception) {
            Log.w(TAG, "negative marker write fail: ${e.message}")
            return false
        }
        // 对偶清理（I-3）：同键旧 .jpg 正缓存 entry 一并清（镜像 putBytes 清旧负缓存
        // marker 的对称面）——同键落负缓存即「该源当前无图」，旧图不得再由 get 返回
        val jpgName = key.entryName() + JPG_SUFFIX
        if (lru[jpgName]?.negative == false) {
            entryFile(key, negative = false).delete()
            lru.remove(jpgName)
        }
        lru[key.entryName() + NEG_SUFFIX] = Entry(f.length(), negative = true)
        writeJournal()
        evictIfNeeded()
        true
    }

    /** 负缓存命中判定（只看盘上 marker，超 TTL 或损坏即失效并清理；零崩溃）。 */
    fun isNegative(key: CacheKey): Boolean = withLock {
        if (!ensureOpen()) return false
        val name = key.entryName() + NEG_SUFFIX
        val e = lru[name]
        val f = entryFile(key, negative = true)
        if (e != null) {
            if (!e.negative || !f.exists()) return false
            if (isNegativeExpired(f, clock())) {
                f.delete()
                lru.remove(name)
                writeJournal()
                return false
            }
            return true
        }
        // marker 文件在而 journal 不在（异常态）→ 重建兜底
        return if (f.exists()) {
            rebuildEmpty()
            false
        } else {
            false
        }
    }

    /** 仅查正缓存是否存在（不解码位图，供播中帧兜底低开销跳过）。 */
    fun hasPositive(key: CacheKey): Boolean = withLock {
        if (!ensureOpen()) return false
        val e = lru[key.entryName() + JPG_SUFFIX] ?: return false
        !e.negative && entryFile(key, negative = false).exists()
    }

    /** 当前占用字节数（正缓存 + 负缓存 marker；磁盘异常=0）。 */
    fun totalBytes(): Long = withLock {
        ensureOpen()
        lru.values.sumOf { it.size }
    }

    /** 清理：删目录 + 重建空缓存（journal 兜底共用实现；与设置面「缓存」行共用）。 */
    fun clear(): Unit = withLock {
        rebuildEmpty()
        Unit
    }

    // -------------------------------------------------- 编码字节层（测试/T3 接缝）

    /**
     * 直写编码字节（落盘管线与 [put] 完全一致）。JVM 单测面：android.graphics.Bitmap
     * 在 mockable android.jar 下不可构造，位图往返以字节往返判定（类注释披露）。
     */
    fun putBytes(key: CacheKey, bytes: ByteArray): Boolean = withLock {
        if (!ensureOpen()) return false
        val f = entryFile(key, negative = false)
        try {
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeBytes(bytes)
            // C-1 同款铁律（禁预 delete）：Windows renameTo 对已存在目标失败，
            // Files.move(REPLACE_EXISTING) 原子覆盖（见 [replaceFile] KDoc）
            if (!replaceFile(tmp, f)) {
                f.writeBytes(bytes)
                tmp.delete()
            }
        } catch (e: Exception) {
            Log.w(TAG, "entry write fail: ${e.message}")
            return false
        }
        // 同 entryName 的旧负缓存 marker 一并清（同键换新图）
        val negName = key.entryName() + NEG_SUFFIX
        if (lru.containsKey(negName)) {
            entryFile(key, negative = true).delete()
            lru.remove(negName)
        }
        // lru 键=盘上文件名（带 .jpg 后缀）——loadJournal 重载与内存态键一致
        // （T3 顺手修 T2 潜伏面：旧行为无后缀，重开实例的 journal 一致性校验必 miss）
        lru[key.entryName() + JPG_SUFFIX] = Entry(bytes.size.toLong(), negative = false)
        writeJournal()
        evictIfNeeded()
        true
    }

    /** 取编码字节（[get] 的字节面；miss/负缓存/异常→null）。 */
    fun getEncoded(key: CacheKey): ByteArray? {
        synchronized(lock) {
            if (!ensureOpen()) return null
            val negName = key.entryName() + NEG_SUFFIX
            val neg = lru[negName]
            if (neg != null && neg.negative) {
                val nf = entryFile(key, negative = true)
                if (nf.exists() && !isNegativeExpired(nf, clock())) return null // 未过期负缓存命中
                nf.delete()
                lru.remove(negName)
                writeJournal()
            }
            val e = lru[key.entryName() + JPG_SUFFIX]
            if (e == null || e.negative) return null
            val f = entryFile(key, negative = false)
            if (!f.exists()) {
                // journal 与实际文件不一致（cacheDir 突袭）→ 删目录重建，返回 miss
                Log.w(TAG, "journal/file mismatch → rebuild")
                rebuildEmpty()
                return null
            }
            val bytes = try {
                f.readBytes()
            } catch (ex: Exception) {
                Log.w(TAG, "entry read fail: ${ex.message}")
                rebuildEmpty()
                return null
            }
            // lru accessOrder=true → 命中即触碰（内存 MRU 化）；journal 节流回写避免频繁闪存写放大
            val nowMs = System.currentTimeMillis()
            if (nowMs < lastJournalWriteMs || nowMs - lastJournalWriteMs >= JOURNAL_HIT_FLUSH_INTERVAL_MS) {
                writeJournal()
            }
            return bytes
        }
    }

    // ---------------------------------------------------------------- 内部实现

    private fun readBytesQuiet(f: File): ByteArray? =
        try { f.readBytes() } catch (e: Exception) { null }

    /** 解析 marker 第二行写入时间戳：缺失/损坏/超 [NEG_TTL_MS]/时钟回退均视为过期。 */
    private fun isNegativeExpired(f: File, nowMs: Long): Boolean {
        val ts = try {
            f.readLines().getOrNull(1)?.trim()?.toLongOrNull()
        } catch (_: Exception) {
            null
        } ?: return true
        if (ts <= 0L || nowMs < ts) return true
        return nowMs - ts >= NEG_TTL_MS
    }

    private fun entryFile(key: CacheKey, negative: Boolean): File =
        File(File(root, key.idHash.take(2)), key.entryName() + if (negative) NEG_SUFFIX else JPG_SUFFIX)

    private inline fun <T> withLock(block: () -> T): T = synchronized(lock) { block() }

    private fun ensureOpen(): Boolean {
        if (opened) return true
        try {
            if (!root.exists() && !root.mkdirs()) {
                Log.w(TAG, "cache root mkdir fail: ${root.path}")
                return false
            }
            if (loadJournal()) {
                opened = true
                return true
            }
            Log.w(TAG, "journal invalid → rebuild")
            rebuildEmpty()
            opened = true
            return true
        } catch (e: Exception) {
            Log.w(TAG, "cache open fail: ${e.message}")
            rebuildEmpty()
            opened = true
            return true
        }
    }

    /** 载入 journal 并校验与磁盘一致；合法 true，损坏/不一致 false（调用方重建）。 */
    private fun loadJournal(): Boolean {
        val jf = File(root, JOURNAL)
        if (!jf.exists()) {
            // 目录非空但 journal 缺失（C-1 挂账②）：entry 文件已成孤儿——journal 是
            // 唯一索引，无索引文件无法被 LRU 计入/逐出/清理，泄漏面；此时**不得**当
            // 全新空缓存收留无主文件，返回 false 走 rebuildEmpty 删目录重建
            if (hasEntryFiles()) return false
            // 全新缓存（或被系统清空）——空 journal 属合法常态输入
            return writeJournalRaw(headerOnly())
        }
        val entries = LinkedHashMap<String, Entry>()
        try {
            val lines = jf.readLines()
            if (lines.isEmpty() || lines[0] != HEADER) return false
            for (i in 1 until lines.size) {
                val parts = lines[i].split(" ")
                if (parts.size != 3) return false
                val size = parts[2].toLongOrNull() ?: return false
                if (size < 0) return false
                entries[parts[1]] =
                    Entry(size, negative = parts[1].endsWith(NEG_SUFFIX))
            }
        } catch (e: Exception) {
            return false
        }
        // 与实际文件一致性校验（未在 journal 登记的孤立文件仅单删，避免误清整个 64MB 缓存）
        val disk = HashSet<String>()
        val strayFiles = ArrayList<File>()
        val dirs = root.listFiles() ?: return false
        for (d in dirs) {
            if (!d.isDirectory) continue
            for (f in d.listFiles() ?: emptyArray()) {
                if (f.name.endsWith(".tmp") || f.name.endsWith(".bak")) continue
                if (f.name in entries) {
                    disk.add(f.name)
                } else {
                    strayFiles.add(f)
                }
            }
        }
        for (stray in strayFiles) {
            if (stray.delete()) {
                Log.w(TAG, "deleted stray cache file: ${stray.name}")
            } else {
                Log.w(TAG, "failed to delete stray cache file: ${stray.name}")
                return false
            }
        }
        if (disk != entries.keys) return false
        for ((name, e) in entries) {
            val f = File(File(root, name.take(2)), name)
            if (!f.exists() || f.length() != e.size) return false
        }
        lru.clear()
        lru.putAll(entries)
        return true
    }

    /**
     * 分目录 entry 是否存在实际文件（journal 消失但目录非空判定；.tmp/.bak 不计——
     * T4 ②席 I-3 清偿：[replaceFile] 保序链会留下 `.bak` 残留，journal 消失瞬间
     * 仅剩 .bak 时误判「目录非空」触发无谓 rebuildEmpty 全删）。
     */
    private fun hasEntryFiles(): Boolean {
        val dirs = root.listFiles() ?: return false
        for (d in dirs) {
            if (!d.isDirectory) continue
            if (d.listFiles()?.any {
                    !it.name.endsWith(".tmp") && !it.name.endsWith(".bak")
                } == true
            ) {
                return true
            }
        }
        return false
    }

    private fun headerOnly(): String = HEADER + "\n"

    /** 删目录 + 重建空缓存（clear 与 journal 兜底共用）。 */
    private fun rebuildEmpty() {
        try {
            root.deleteRecursively()
        } catch (e: Exception) {
            Log.w(TAG, "rebuild delete fail: ${e.message}")
        }
        try {
            root.mkdirs()
            writeJournalRaw(headerOnly())
        } catch (e: Exception) {
            Log.w(TAG, "rebuild mkdir fail: ${e.message}")
        }
        lru.clear()
    }

    /** 超 64MB → 逐出至 ≤90% 水位（LRU 头先出，负缓存 marker 随淘汰一并删除；累计值 O(n)——审查 I 项，禁每步 sumOf 的 O(n²)）。 */
    private fun evictIfNeeded() {
        val floor = (maxSizeBytes * 0.9).toLong()
        var total = lru.values.sumOf { it.size }
        if (total <= maxSizeBytes) return
        val it = lru.entries.iterator()
        while (it.hasNext() && total > floor) {
            val en = it.next()
            File(File(root, en.key.take(2)), en.key).delete()
            total -= en.value.size
            it.remove()
        }
        writeJournal()
    }

    /** journal 全量重写（tmp + rename 原子化；accessOrder 即 LRU 序）。 */
    private fun writeJournal(): Boolean = writeJournalRaw(buildString {
        append(HEADER).append('\n')
        for ((name, e) in lru) append("PUT ").append(name).append(' ').append(e.size).append('\n')
    })

    private fun writeJournalRaw(text: String): Boolean = try {
        val tmp = File(root, JOURNAL + ".tmp")
        tmp.writeText(text)
        val jf = File(root, JOURNAL)
        // C-1 修复（禁预 delete）：旧实现「先 delete 再 renameTo」在 Windows 上是
        // 必然路径（renameTo 对已存在目标恒失败），delete 与 rename 之间的崩溃/掉电
        // 窗口会丢 journal——改 [replaceFile] 原子覆盖
        if (!replaceFile(tmp, jf)) {
            jf.writeText(text)
            tmp.delete()
        }
        lastJournalWriteMs = System.currentTimeMillis()
        true
    } catch (e: Exception) {
        Log.w(TAG, "journal write fail: ${e.message}")
        false
    }

    /**
     * tmp → 目标原子替换（C-1 修复核心，putBytes 与 journal 共用铁律）。
     *
     * **Windows rename 语义依据**：POSIX `rename(2)` 对已存在目标为原子覆盖；Windows
     * 的 `MoveFile` 家族默认拒绝覆盖已有目标，JDK `File.renameTo` 直接映射为
     * `MoveFile`（无 REPLACE 标志）→ 对已存在目标**恒失败**——先 delete 再 rename
     * 不是优化而是唯一通路，但引入非原子窗口。修复主路径用
     * `java.nio.file.Files.move(…, ATOMIC_MOVE, REPLACE_EXISTING)`：Windows 落
     * `MoveFileEx(MOVEFILE_REPLACE_EXISTING | MOVEFILE_WRITE_THROUGH)`，目标存在时
     * 原子覆盖，两端平台语义收敛；`AtomicMoveNotSupportedException`（跨卷/文件系统
     * 不支持）回退 REPLACE_EXISTING 单参；再失败回退「先 rename 到 .bak 再覆盖、
     * 失败还原」的保序链（File.renameTo 备选铁律路径）。
     */
    private fun replaceFile(src: File, dst: File): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                Api26Move.moveReplace(src, dst)
                return true
            } catch (_: Exception) {
                // fall through to .bak + renameTo fallback
            }
        }
        val bak = File(dst.parentFile, dst.name + ".bak")
        return try {
            if (bak.exists()) bak.delete()
            if (dst.exists() && !dst.renameTo(bak)) return false
            if (src.renameTo(dst)) {
                if (bak.exists()) bak.delete()
                return true
            }
            // rename 仍失败 → 还原目标（不丢旧数据）
            if (!dst.exists() && bak.exists()) bak.renameTo(dst)
            false
        } finally {
            if (bak.exists() && dst.exists()) bak.delete()
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private object Api26Move {
        fun moveReplace(src: File, dst: File) {
            try {
                java.nio.file.Files.move(
                    src.toPath(), dst.toPath(),
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                java.nio.file.Files.move(
                    src.toPath(), dst.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                )
            }
        }
    }

    // ------------------------------------------------- JPEG 编解码（android.graphics）

    /** JPEG q75 编码 + 短边 ≤480px 缩放（超限才缩，两倍余量留白 C-D2）。 */
    private fun encodeJpeg(bitmap: Bitmap): ByteArray? = try {
        val b = scaleShortSide(bitmap)
        val out = ByteArrayOutputStream()
        b.compress(Bitmap.CompressFormat.JPEG, 75, out)
        out.toByteArray()
    } catch (e: Exception) {
        Log.w(TAG, "jpeg encode fail: ${e.message}")
        null
    }

    private fun scaleShortSide(bitmap: Bitmap): Bitmap {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return bitmap
        val shortSide = minOf(w, h)
        if (shortSide <= SHORT_SIDE_MAX) return bitmap
        val ratio = SHORT_SIDE_MAX.toFloat() / shortSide
        val nw = (w * ratio).toInt().coerceAtLeast(1)
        val nh = (h * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, nw, nh, true)
    }

    private fun decodeJpeg(bytes: ByteArray): Bitmap? = try {
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    } catch (e: Exception) {
        Log.w(TAG, "jpeg decode fail: ${e.message}")
        null
    }

    /** 测试辅助：负缓存 marker 文件定位（体断言面；生产路径勿用）。 */
    fun negativeMarkerFileForTest(key: CacheKey): File? =
        entryFile(key, negative = true).takeIf { it.exists() }

    /** 测试辅助：清临时目录（teardown 卫生；生产清理走 [clear]）。 */
    fun clearForTest() {
        root.deleteRecursively()
    }

    companion object {
        private const val TAG = "ThumbFetch" // logtag 约定件④（spec §4 前置声明④）
        private const val JOURNAL = "journal"
        private const val HEADER = "easebeam-thumbs-journal-v1"
        private const val JPG_SUFFIX = ".jpg"
        private const val NEG_SUFFIX = ".neg"

        /** 命中触碰后 journal 落盘节流间隔（避免列表滚动高频闪存写放大）。 */
        internal const val JOURNAL_HIT_FLUSH_INTERVAL_MS: Long = 30_000L

        /** 负缓存盘上过期时间（避免临时失败或后续播中帧兜底前永久深色占位）。 */
        const val NEG_TTL_MS: Long = 24L * 60 * 60 * 1000

        /** C-D2 裁决：64MB 上限。 */
        const val DEFAULT_MAX_BYTES: Long = 64L * 1024 * 1024

        /** 编码短边上限（C-D2：≤480px）。 */
        const val SHORT_SIDE_MAX: Int = 480
    }
}
