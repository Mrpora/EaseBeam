package io.easebeam.app.compat

import java.io.EOFException
import java.io.IOException

/** 随机读源（供 MKV 索引解析；不要求整文件可读，仅按偏移小窗口读）。 */
interface RandomRange {
    val size: Long

    /** 从 offset 起读至多 len 字节；返回实际字节数（EOF 时可能小于 len）。 */
    fun readAt(offset: Long, dst: ByteArray, off: Int, len: Int): Int
}

class MkvIndexException(message: String) : IOException(message)

/** 视频关键帧定位（分片起点）。 */
data class Keyframe(val timeMs: Long, val clusterOffset: Long)

/** Tracks 元素中的一条轨（面板/音轨切换用）；视频轨附带分辨率（4K HEVC 帧节奏修复判定）。 */
data class MkvTrack(
    val number: Long,
    val type: Int,
    val codecId: String,
    val language: String?,
    val name: String?,
    val width: Int = 0,
    val height: Int = 0,
)

/**
 * 内嵌字幕默认轨选择：优先中文轨（语言 chi/zho/zh/zh-* 或名称含中/简/繁），
 * 否则第一条；无字幕轨返回 -1（关闭）。
 */
internal object SubtitleSelection {
    fun isChinese(track: MkvTrack): Boolean {
        val lang = track.language?.lowercase().orEmpty()
        if (lang.startsWith("zh") || lang == "chi" || lang == "zho" || lang == "chs" ||
            lang == "cht" || lang == "cmn" || lang == "yue"
        ) return true
        val name = track.name.orEmpty()
        return name.contains("中文") || name.contains("中字") || name.contains("简") ||
            name.contains("繁") || name.contains("Chinese", ignoreCase = true) ||
            name.contains("Chs", ignoreCase = true) || name.contains("Cht", ignoreCase = true)
    }

    fun defaultIndex(tracks: List<MkvTrack>): Int {
        if (tracks.isEmpty()) return -1
        val zh = tracks.indexOfFirst { isChinese(it) }
        return if (zh >= 0) zh else 0
    }
}

/**
 * Matroska 索引（D-M10-12/13）：只解析 EBML Header / Segment / SeekHead / Info / Tracks / Cues，
 * 不读 Cluster 数据（20GB 片源索引解析只触达头部与 Cues，SMB 上只发少量小读请求）。
 *
 * 分片头 = 原 EBML Header 原始字节 + Segment(ID + 未知长度 8 字节) + Info 原始元素 +
 * Tracks 原始元素；分片体 = 原文件从目标关键帧 Cluster 偏移到 EOF 的原始字节。VLC 顺序读
 * 分片即可从 0 正常解复用（绕开原生 demuxer seek 音画错位缺陷）。
 */
class MkvIndex constructor(
    val durationMs: Long,
    val timestampScaleNs: Long,
    val videoTrackNumber: Long,
    val videoCodecId: String,
    val videoWidth: Int,
    val videoHeight: Int,
    val audioTracks: List<MkvTrack>,
    val subtitleTracks: List<MkvTrack>,
    val keyframes: List<Keyframe>,
    private val ebmlRaw: ByteArray,
    private val segmentId: ByteArray,
    private val infoRaw: ByteArray,
    private val videoTrackPayload: ByteArray,
    private val audioTrackPayloads: List<ByteArray>,
    private val subtitleTrackPayloads: List<ByteArray>,
) {
    fun keyframeAtOrBefore(ms: Long): Keyframe? {
        var best: Keyframe? = null
        for (k in keyframes) {
            if (k.timeMs <= ms) best = k else break
        }
        return best ?: keyframes.firstOrNull()
    }

    /** 离目标最近的关键帧（用户 seek 用：±10s 步进不会因大 GOP 原地不动）。 */
    fun keyframeNearest(ms: Long): Keyframe? {
        if (keyframes.isEmpty()) return null
        var prev: Keyframe? = null
        for (k in keyframes) {
            if (k.timeMs >= ms) {
                return if (prev == null) k else if (ms - prev.timeMs <= k.timeMs - ms) prev else k
            }
            prev = k
        }
        return prev
    }

    /**
     * 4K HEVC 判定：本机 HiPlayer/AVPlay 对 4K HEVC 视频不做 PTS 节拍（见 [MkvOutputPacer]），
     * 该组合需要启用输出节流修复；其余格式保持原有直通链路。
     */
    val isUhdHevc: Boolean
        get() = videoHeight >= 2000 && videoCodecId.equals("V_MPEGH/ISO/HEVC", ignoreCase = true)

    /**
     * 分片头（只保留视频轨 + 所选音轨 + 可选所选内嵌字幕轨的 Tracks 条目）：
     * 下游 HiPlayer 只看到一条音轨/一条字幕轨，音轨与字幕切换统一通过重建会话实现
     * （避免播放中 selectTrack 引起时钟错乱）；[subtitleOrdinal] < 0 表示不携带字幕轨
     * （关闭字幕）；不携带字幕轨时原始切片里的字幕块由解复用器按未知轨忽略。
     */
    fun sliceHeader(audioOrdinal: Int = 0, subtitleOrdinal: Int = -1): ByteArray {
        val audioPayload = audioTrackPayloads.getOrNull(audioOrdinal.coerceAtLeast(0))
            ?: audioTrackPayloads.firstOrNull()
        val subtitlePayload = if (subtitleOrdinal >= 0) subtitleTrackPayloads.getOrNull(subtitleOrdinal) else null
        var tracksPayload = if (audioPayload != null) videoTrackPayload + audioPayload else videoTrackPayload
        if (subtitlePayload != null) tracksPayload += subtitlePayload
        val segmentUnknown = byteArrayOf(
            segmentId[0], segmentId[1], segmentId[2], segmentId[3],
            0x01, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(),
            0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(),
        )
        val tracksEl = byteArrayOf(0x16, 0x54, 0xAE.toByte(), 0x6B) + encodeSize(tracksPayload.size) + tracksPayload
        val out = java.io.ByteArrayOutputStream(ebmlRaw.size + 12 + infoRaw.size + tracksEl.size)
        out.write(ebmlRaw)
        out.write(segmentUnknown)
        out.write(infoRaw)
        out.write(tracksEl)
        return out.toByteArray()
    }

    private fun encodeSize(n: Int): ByteArray {
        for (len in 1..8) {
            val max = (1L shl (7 * len)) - 1
            if (n.toLong() < max) {
                val v = n.toLong() or (1L shl (7 * len))
                val out = ByteArray(len)
                for (i in len - 1 downTo 0) {
                    out[i] = ((v ushr (8 * (len - 1 - i))) and 0xFF).toByte()
                }
                return out
            }
        }
        return byteArrayOf(0x01, -1, -1, -1, -1, -1, -1, -1)
    }
}

object MkvIndexParser {

    private const val ID_EBML = 0x1A45DFA3
    private const val ID_SEGMENT = 0x18538067
    private const val ID_SEEK_HEAD = 0x114D9B74
    private const val ID_SEEK = 0x4DBB
    private const val ID_SEEK_ID = 0x53AB
    private const val ID_SEEK_POSITION = 0x53AC
    private const val ID_INFO = 0x1549A966
    private const val ID_TIMESTAMP_SCALE = 0x2AD7B1
    private const val ID_DURATION = 0x4489
    private const val ID_TRACKS = 0x1654AE6B
    private const val ID_TRACK_ENTRY = 0xAE
    private const val ID_TRACK_NUMBER = 0xD7
    private const val ID_TRACK_TYPE = 0x83
    private const val ID_TRACK_CODEC_ID = 0x86
    private const val ID_TRACK_LANGUAGE = 0x22B59C
    private const val ID_TRACK_NAME = 0x536E
    private const val ID_VIDEO = 0xE0
    private const val ID_PIXEL_WIDTH = 0xB0
    private const val ID_PIXEL_HEIGHT = 0xBA
    private const val ID_CUES = 0x1C53BB6B
    private const val ID_CUE_POINT = 0xBB
    private const val ID_CUE_TIME = 0xB3
    private const val ID_CUE_TRACK_POSITIONS = 0xB7
    private const val ID_CUE_TRACK = 0xF7
    private const val ID_CUE_CLUSTER_POSITION = 0xF1
    private const val ID_CLUSTER = 0x1F43B675

    private const val UNKNOWN = -1L
    private const val MAX_SCAN_ELEMENTS = 4096
    private const val MAX_HEADER_ELEMENT_BYTES = 4 * 1024 * 1024L
    private const val MAX_TOTAL_HEADER_BYTES = 12 * 1024 * 1024L

    private fun elementBytes(r: BufferedRange, el: Element, label: String, budget: LongArray): ByteArray {
        val len = if (el.size < 0) -1L else el.end - el.start
        if (len < 0 || len > MAX_HEADER_ELEMENT_BYTES || len > budget[0]) {
            throw MkvIndexException("$label 大小异常: $len")
        }
        budget[0] -= len
        return r.bytes(el.start, len.toInt())
    }

    @Throws(IOException::class)
    fun parse(source: RandomRange): MkvIndex {
        if (source.size < 12) throw MkvIndexException("文件过小")
        val r = BufferedRange(source, 256 * 1024)
        val headerBudget = longArrayOf(MAX_TOTAL_HEADER_BYTES)

        // 1) EBML header 原始字节
        val ebml = r.element(0)
        if (ebml.id != ID_EBML) throw MkvIndexException("非 Matroska 文件（缺 EBML 头）")
        val ebmlRaw = elementBytes(r, ebml, "EBML 头", headerBudget)

        // 2) Segment
        val seg = r.element(ebml.end)
        if (seg.id != ID_SEGMENT) throw MkvIndexException("缺 Segment")
        val segmentDataStart = seg.dataStart
        val segmentEnd = if (seg.size < 0 || seg.size > source.size - seg.dataStart) source.size else seg.dataStart + seg.size
        val segmentIdBytes = r.bytes(seg.start, 4)

        var infoRaw: ByteArray? = null
        var tracksRaw: ByteArray? = null
        var cuesPos: Long? = null
        var cuesRaw: ByteArray? = null
        var durationMs = -1L
        var trackScaleNs = 0L
        var videoTrack = -1L
        var tracks: List<MkvTrack> = emptyList()
        var trackPayloads: List<Pair<MkvTrack, ByteArray>> = emptyList()
        var videoCodecId = ""
        var videoWidth = 0
        var videoHeight = 0

        // 3) 顺序扫 top-level 子元素（头、SeekHead、Info、Tracks 都靠近开头；遇首个 Cluster 停）
        var pos = segmentDataStart
        var scanned = 0
        while (pos < segmentEnd && scanned++ < MAX_SCAN_ELEMENTS) {
            val el = try { r.element(pos) } catch (e: EOFException) { break }
            if (el.id == ID_CLUSTER) break
            when (el.id) {
                ID_SEEK_HEAD -> {
                    val c = parseSeekHead(r, el)
                    val cpos = c[ID_CUES]
                    if (cpos != null && cuesPos == null && cpos in 0 until (source.size - segmentDataStart)) {
                        cuesPos = segmentDataStart + cpos
                    }
                }
                ID_INFO -> {
                    if (infoRaw == null) {
                        infoRaw = elementBytes(r, el, "Info", headerBudget)
                        val (scale, dur) = parseInfo(r, el)
                        trackScaleNs = scale
                        durationMs = dur
                    }
                }
                ID_TRACKS -> {
                    if (tracksRaw == null) {
                        tracksRaw = elementBytes(r, el, "Tracks", headerBudget)
                        trackPayloads = parseTrackPayloads(r, el)
                        tracks = trackPayloads.map { it.first }
                        val vt = tracks.firstOrNull { it.type == 1 }
                        videoTrack = vt?.number ?: -1L
                        videoCodecId = vt?.codecId.orEmpty()
                        videoWidth = vt?.width ?: 0
                        videoHeight = vt?.height ?: 0
                    }
                }
                ID_CUES -> {
                    if (cuesRaw == null) cuesRaw = elementBytes(r, el, "Cues", headerBudget)
                }
            }
            // 所需索引元素齐了立即停（不必扫描到首个 Cluster；大文件头区后面可能是
            // 附件/标签等大元素，逐元素跳过会触发多余 SMB 往返）
            if (infoRaw != null && tracksRaw != null && cuesPos != null) break
            if (el.size < 0 || el.end <= pos) break // 未知长度或异常子元素无法顺序跳过
            pos = el.end
        }

        if (infoRaw == null) throw MkvIndexException("缺 Info")
        if (tracksRaw == null) throw MkvIndexException("缺 Tracks")
        if (trackScaleNs <= 0) trackScaleNs = 1_000_000L

        // 4) Cues：优先 SeekHead 指的位置；否则（若顺序扫到）用已读原始字节
        if (cuesRaw == null && cuesPos != null && cuesPos < source.size) {
            val cuesEl = r.element(cuesPos)
            if (cuesEl.id != ID_CUES) throw MkvIndexException("Cues 偏移无效")
            cuesRaw = elementBytes(r, cuesEl, "Cues", headerBudget)
        }
        if (cuesRaw == null) throw MkvIndexException("缺 Cues（无法定位关键帧）")
        if (videoTrack <= 0) throw MkvIndexException("缺视频轨")

        val keyframes = parseCues(cuesRaw, trackScaleNs, videoTrack, segmentDataStart, source.size)
            .sortedBy { it.timeMs }
            .distinctBy { it.clusterOffset }
        if (keyframes.isEmpty()) throw MkvIndexException("Cues 无视频关键帧")
        if (durationMs <= 0) durationMs = keyframes.last().timeMs

        // 顺序构建：不再创建未使用的字节缓冲 out（分片头由各 payload 现拼）
        val videoPayload = trackPayloads.firstOrNull { it.first.type == 1 }?.second ?: ByteArray(0)
        val audioPayloads = trackPayloads.filter { it.first.type == 2 }.map { it.second }
        val subtitlePayloads = trackPayloads.filter { it.first.type == 0x11 }.map { it.second }
        return MkvIndex(
            durationMs,
            trackScaleNs,
            videoTrack,
            videoCodecId,
            videoWidth,
            videoHeight,
            tracks.filter { it.type == 2 },
            tracks.filter { it.type == 0x11 },
            keyframes,
            ebmlRaw,
            segmentIdBytes,
            infoRaw,
            videoPayload,
            audioPayloads,
            subtitlePayloads,
        )
    }

    private fun parseSeekHead(r: BufferedRange, el: Element): Map<Int, Long> {
        val out = HashMap<Int, Long>()
        r.forEachChild(el) { child, dataStart, dataEnd ->
            if (child == ID_SEEK) {
                var seekId = 0
                var seekPos = -1L
                r.forEachChild(child, dataStart, dataEnd) { c, s, e ->
                    when (c) {
                        ID_SEEK_ID -> seekId = r.uint(s, (e - s).toInt()).toInt()
                        ID_SEEK_POSITION -> seekPos = r.uint(s, (e - s).toInt())
                    }
                    true
                }
                if (seekPos >= 0) out[seekId] = seekPos
            }
            true
        }
        return out
    }

    private fun parseInfo(r: BufferedRange, el: Element): Pair<Long, Long> {
        var scale = 1_000_000L
        var durationMs = -1L
        var rawDur = -1.0
        r.forEachChild(el) { child, s, e ->
            when (child) {
                ID_TIMESTAMP_SCALE -> scale = r.uint(s, (e - s).toInt())
                ID_DURATION -> {
                    val n = (e - s).toInt()
                    rawDur = when (n) {
                        4 -> java.lang.Float.intBitsToFloat(r.uint(s, 4).toInt()).toDouble()
                        8 -> java.lang.Double.longBitsToDouble(r.uint(s, 8))
                        else -> -1.0
                    }
                }
            }
            true
        }
        if (rawDur > 0) durationMs = (rawDur * scale / 1_000_000.0).toLong()
        return scale to durationMs
    }

    private fun parseTrackPayloads(
        r: BufferedRange,
        el: Element,
    ): List<Pair<MkvTrack, ByteArray>> {
        val out = ArrayList<Pair<MkvTrack, ByteArray>>()
        r.forEachChild(el) { child, s, e ->
            if (child == ID_TRACK_ENTRY) {
                var num = -1L
                var type = -1
                var codec = ""
                var lang: String? = null
                var name: String? = null
                var width = 0
                var height = 0
                r.forEachChild(child, s, e) { c, cs, ce ->
                    val nLong = ce - cs
                    if (nLong < 0 || nLong > MAX_HEADER_ELEMENT_BYTES) {
                        throw MkvIndexException("Track 子元素长度越界: $nLong")
                    }
                    val n = nLong.toInt()
                    when (c) {
                        ID_TRACK_NUMBER -> num = r.uint(cs, n)
                        ID_TRACK_TYPE -> type = r.uint(cs, n).toInt()
                        ID_TRACK_CODEC_ID -> codec = r.string(cs, n)
                        ID_TRACK_LANGUAGE -> lang = r.string(cs, n)
                        ID_TRACK_NAME -> name = r.string(cs, n)
                        ID_VIDEO -> r.forEachChild(c, cs, ce) { vc, vs, ve ->
                            val vnLong = ve - vs
                            if (vnLong < 0 || vnLong > 8L) return@forEachChild true
                            val vn = vnLong.toInt()
                            when (vc) {
                                ID_PIXEL_WIDTH -> width = r.uint(vs, vn).toInt()
                                ID_PIXEL_HEIGHT -> height = r.uint(vs, vn).toInt()
                            }
                            true
                        }
                    }
                    true
                }
                if (num > 0 && type > 0) {
                    val lenLong = e - s
                    if (lenLong < 0 || lenLong > MAX_HEADER_ELEMENT_BYTES) {
                        throw MkvIndexException("TrackEntry 长度越界: $lenLong")
                    }
                    val len = lenLong.toInt()
                    val sizeBytes = rawSize(len)
                    val rawEntry = ByteArray(1 + sizeBytes.size + len)
                    rawEntry[0] = 0xAE.toByte()
                    System.arraycopy(sizeBytes, 0, rawEntry, 1, sizeBytes.size)
                    r.readInto(s, rawEntry, 1 + sizeBytes.size, len)
                    out.add(
                        MkvTrack(
                            num, type, codec,
                            lang?.takeIf { it.isNotBlank() },
                            name?.takeIf { it.isNotBlank() },
                            width, height,
                        ) to rawEntry,
                    )
                }
            }
            true
        }
        return out
    }

    private fun rawSize(n: Int): ByteArray {
        for (len in 1..8) {
            val max = (1L shl (7 * len)) - 1
            if (n.toLong() < max) {
                val v = n.toLong() or (1L shl (7 * len))
                val out = ByteArray(len)
                for (i in len - 1 downTo 0) out[i] = ((v ushr (8 * (len - 1 - i))) and 0xFF).toByte()
                return out
            }
        }
        return byteArrayOf(0x01, -1, -1, -1, -1, -1, -1, -1)
    }

    private fun parseCues(
        cuesRaw: ByteArray,
        scaleNs: Long,
        videoTrack: Long,
        segmentDataStart: Long,
        fileSize: Long,
    ): List<Keyframe> {
        val out = ArrayList<Keyframe>()
        val bytes = ByteArrayRange(cuesRaw)
        val cues = bytes.element(0)
        bytes.forEachChild(cues) { id, s, e ->
            if (id == ID_CUE_POINT) {
                var timeTicks = -1L
                var track = -1L
                var clusterPos = -1L
                bytes.forEachChild(IdSizeStartEnd(id, s, e)) { cid, cs, ce ->
                    when (cid) {
                        ID_CUE_TIME -> timeTicks = bytes.uint(cs, (ce - cs).toInt())
                        ID_CUE_TRACK_POSITIONS -> {
                            bytes.forEachChild(IdSizeStartEnd(cid, cs, ce)) { pid, ps, pe ->
                                when (pid) {
                                    ID_CUE_TRACK -> track = bytes.uint(ps, (pe - ps).toInt())
                                    ID_CUE_CLUSTER_POSITION -> clusterPos = bytes.uint(ps, (pe - ps).toInt())
                                }
                                true
                            }
                        }
                    }
                    true
                }
                if (timeTicks >= 0 && clusterPos >= 0 && (track == videoTrack || track < 0)) {
                    val abs = segmentDataStart + clusterPos
                    if (abs in 0 until fileSize) {
                        out.add(Keyframe(timeTicks * scaleNs / 1_000_000L, abs))
                    }
                }
            }
            true
        }
        return out
    }

    // ------------------------------------------------------------ EBML 基础

    private data class Element(val id: Int, val size: Long, val start: Long, val dataStart: Long) {
        val end: Long get() = if (size >= 0) dataStart + size else -1L
    }

    internal data class IdSizeStartEnd(val id: Int, val s: Long, val e: Long)

    /** 带 256KB 窗口的随机读缓存（顺序解析时避免逐字节 SMB 往返）。 */
    private class BufferedRange(private val src: RandomRange, private val chunk: Int) {
        private val buf = ByteArray(chunk)
        private var bufStart = -1L
        private var bufLen = 0

        fun byteAt(pos: Long): Int {
            if (pos < 0 || pos >= src.size) throw EOFException("EOF @$pos")
            if (bufStart < 0 || pos < bufStart || pos >= bufStart + bufLen) {
                bufStart = pos
                bufLen = 0
                var got = 0
                while (got < chunk) {
                    val n = src.readAt(pos + got, buf, got, chunk - got)
                    if (n <= 0) break
                    got += n
                }
                bufLen = got
                if (bufLen <= 0) throw EOFException("EOF @$pos")
            }
            return buf[(pos - bufStart).toInt()].toInt() and 0xFF
        }

        fun readInto(start: Long, dst: ByteArray, dstOff: Int, len: Int) {
            if (len < 0 || len > MAX_HEADER_ELEMENT_BYTES || dstOff < 0 || len > dst.size - dstOff) {
                throw MkvIndexException("EBML 元素长度越界: $len")
            }
            if (bufStart >= 0 && start >= bufStart && len <= bufLen && start - bufStart <= bufLen - len) {
                System.arraycopy(buf, (start - bufStart).toInt(), dst, dstOff, len)
                return
            }
            var done = 0
            while (done < len) {
                val n = src.readAt(start + done, dst, dstOff + done, len - done)
                if (n <= 0) throw EOFException("EOF @${start + done}")
                done += n
            }
        }

        fun bytes(start: Long, len: Int): ByteArray {
            if (len < 0 || len > MAX_HEADER_ELEMENT_BYTES) {
                throw MkvIndexException("EBML 元素长度越界: $len")
            }
            val out = ByteArray(len)
            readInto(start, out, 0, len)
            return out
        }

        /** 读取 pos 处的 EBML 元素头。 */
        fun element(pos: Long): Element {
            val id = readId(pos)
            val idLen = idLenOf(byteAt(pos))
            val sizeInfo = readVint(pos + idLen)
            val size = if (sizeInfo.second) -1L else sizeInfo.first
            val dataStart = pos + idLen + sizeInfo.third
            return Element(id, size, pos, dataStart)
        }

        fun uint(pos: Long, len: Int): Long {
            if (len <= 0 || len > 8) return -1L
            var v = 0L
            for (i in 0 until len) v = (v shl 8) or byteAt(pos + i).toLong()
            return v
        }

        fun string(pos: Long, len: Int): String = String(bytes(pos, len), Charsets.UTF_8).trimEnd('\u0000')

        fun forEachChild(parentId: Int, start: Long, end: Long, fn: (Int, Long, Long) -> Boolean) {
            var p = start
            while (p < end) {
                val id = readId(p)
                val idLen = idLenOf(byteAt(p))
                val v = readVint(p + idLen)
                val size = if (v.second) end - (p + idLen + v.third) else v.first
                val ds = p + idLen + v.third
                val de = if (size < 0) end else ds + size
                if (!fn(id, ds, de)) return
                if (de <= p) return
                p = de
            }
        }

        fun forEachChild(el: Element, fn: (Int, Long, Long) -> Boolean) {
            if (el.size < 0) return
            forEachChild(el.id, el.dataStart, el.end, fn)
        }

        private fun idLenOf(first: Int): Int {
            if (first == 0) throw MkvIndexException("非法 EBML ID")
            var len = 1
            var mask = 0x80
            while ((first and mask) == 0) { len++; mask = mask shr 1 }
            return len
        }

        private fun readId(pos: Long): Int {
            val l = idLenOf(byteAt(pos))
            if (l > 4) throw MkvIndexException("EBML ID 过长")
            var v = 0
            for (i in 0 until l) v = (v shl 8) or byteAt(pos + i)
            return v
        }

        /** 返回 (值, 是否未知长度, 占用字节数)。 */
        private fun readVint(pos: Long): Triple<Long, Boolean, Int> {
            val first = byteAt(pos)
            if (first == 0) throw MkvIndexException("非法 EBML size")
            var len = 1
            var mask = 0x80
            while ((first and mask) == 0) { len++; mask = mask shr 1 }
            if (len > 8) throw MkvIndexException("EBML size 过长")
            var v = (first and (mask - 1)).toLong()
            var allOnes = v == (mask - 1).toLong()
            for (i in 1 until len) {
                val b = byteAt(pos + i)
                v = (v shl 8) or b.toLong()
                if (b != 0xFF) allOnes = false
            }
            return Triple(v, allOnes, len)
        }
    }

    /** 内存字节版（解析已读出的 Cues 原始字节；全部索引/长度均做显式边界检查）。 */
    internal class ByteArrayRange(private val data: ByteArray) {
        fun element(pos: Int): IdSizeStartEnd {
            if (pos < 0 || pos >= data.size) throw MkvIndexException("EBML 偏移越界: $pos")
            val id = readId(pos)
            val idLen = idLenOf(data[pos].toInt() and 0xFF)
            val (size, unknown, vl) = readVint(pos + idLen)
            val ds = pos + idLen + vl
            val rem = (data.size - ds).toLong()
            if (rem < 0) throw MkvIndexException("EBML 头截断")
            val de = if (unknown) {
                data.size
            } else {
                if (size < 0 || size > rem) throw MkvIndexException("EBML 元素长度越界: $size > $rem")
                ds + size.toInt()
            }
            return IdSizeStartEnd(id, ds.toLong(), de.toLong())
        }

        fun uint(pos: Long, len: Int): Long {
            if (len <= 0 || len > 8) return -1L
            if (pos < 0 || pos > (data.size - len).toLong()) {
                throw MkvIndexException("EBML uint 越界: pos=$pos len=$len size=${data.size}")
            }
            val p = pos.toInt()
            var v = 0L
            for (i in 0 until len) v = (v shl 8) or (data[p + i].toLong() and 0xFF)
            return v
        }

        fun forEachChild(el: IdSizeStartEnd, fn: (Int, Long, Long) -> Boolean) {
            if (el.s < 0 || el.s > data.size.toLong()) throw MkvIndexException("EBML 子元素起点越界: ${el.s}")
            var p = el.s.toInt()
            val end = el.e.coerceIn(0L, data.size.toLong()).toInt()
            while (p < end) {
                val id = readId(p)
                val idLen = idLenOf(data[p].toInt() and 0xFF)
                val (size, unknown, vl) = readVint(p + idLen)
                val ds = p + idLen + vl
                if (ds > end) throw MkvIndexException("EBML 子元素头越界")
                val de = if (unknown) {
                    end
                } else {
                    val rem = (end - ds).toLong()
                    if (size < 0 || size > rem) throw MkvIndexException("EBML 子元素长度越界: $size > $rem")
                    ds + size.toInt()
                }
                if (!fn(id, ds.toLong(), de.toLong())) return
                if (de <= p) return
                p = de
            }
        }

        private fun idLenOf(first: Int): Int {
            if (first == 0) throw MkvIndexException("非法 EBML ID")
            var len = 1
            var mask = 0x80
            while ((first and mask) == 0) { len++; mask = mask shr 1 }
            return len
        }

        private fun readId(pos: Int): Int {
            if (pos < 0 || pos >= data.size) throw MkvIndexException("EBML ID 偏移越界: $pos")
            val l = idLenOf(data[pos].toInt() and 0xFF)
            if (l > 4) throw MkvIndexException("EBML ID 过长")
            if (l > data.size - pos) throw MkvIndexException("EBML ID 截断")
            var v = 0
            for (i in 0 until l) v = (v shl 8) or (data[pos + i].toInt() and 0xFF)
            return v
        }

        private fun readVint(pos: Int): Triple<Long, Boolean, Int> {
            if (pos < 0 || pos >= data.size) throw MkvIndexException("EBML size 偏移越界: $pos")
            val first = data[pos].toInt() and 0xFF
            if (first == 0) throw MkvIndexException("非法 EBML size")
            var len = 1
            var mask = 0x80
            while ((first and mask) == 0) { len++; mask = mask shr 1 }
            if (len > 8) throw MkvIndexException("EBML size 过长")
            if (len > data.size - pos) throw MkvIndexException("EBML size 截断")
            var v = (first and (mask - 1)).toLong()
            var allOnes = v == (mask - 1).toLong()
            for (i in 1 until len) {
                val b = data[pos + i].toInt() and 0xFF
                v = (v shl 8) or b.toLong()
                if (b != 0xFF) allOnes = false
            }
            return Triple(v, allOnes, len)
        }
    }
}
