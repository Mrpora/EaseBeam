package io.easebeam.app.compat

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.PriorityQueue

/**
 * 解码桥输出流按媒体时间节流器（M11 4K HEVC 帧节奏修复）：
 *
 * 实测本机 HiPlayer/AVPlay 对 4K HEVC（8/10bit）视频不做 PTS 投递节拍：数据只要到达解码器，
 * 画面就按解码能力尽快输出（24fps 片源实测 ~30fps，30fps 片源 ~40fps，高码率 4K HEVC 可达
 * 1.46x），音频时钟仍按 1.0x 走 → 画面越播越快、音画偏移持续增大。4K H.264、1080p HEVC/H.264
 * 均正常（AVPlay 按 PTS 节拍）。
 *
 * 该缺陷由 HiSilicon 闭源 AVPlay/VDEC 内部决定，应用层无法改其同步实现；但桥输出 MKV 的字节
 * 由本方完全控制。此节流器解析桥输出 Matroska 元素流（Cluster Timecode + SimpleBlock/BlockGroup），
 * 以 HiPlayer 播放位置（音频时钟）为基准放行数据块：
 *  - 音频块（时间戳 T）在 pos ≥ T − leadMs 时放行 → 音频始终提前 leadMs 缓冲，不欠载；
 *  - 视频块（时间戳 T+shift）在 pos ≥ T+shift − leadMs 时放行 → 画面到达时刻 = 应显示时刻
 *    （shift 由调用方按 desiredDelay + leadMs − 解码延迟 计算，见 StreamCompatPlayer）。
 *
 * 只在 4K HEVC 会话启用；其余格式 HiPlayer 自带 PTS 同步，保持原速直通（不增加任何延迟）。
 * 流内容不做任何改写（字节原样透传，仅按块延迟写出）。
 */
private fun idLenOf(first: Int): Int? {
    if (first == 0) return null
    var len = 1
    var mask = 0x80
    while ((first and mask) == 0) { len++; mask = mask shr 1 }
    return if (len <= 4) len else null
}

internal class MkvOutputPacer(
    private val posMs: () -> Long,
    private val leadMs: Long,
    private val startupThresholdMs: Long,
    private val debugStats: ((String) -> Unit)? = null,
    private val shouldStop: () -> Boolean,
) {
    private var lastStatsWallNs = 0L
    private var lastReleaseWallNs = 0L
    private var lastPosSeen = -1L
    private var maxPosStep = 0L
    private var maxReadMs = 0L
    private var maxGateMs = 0L
    private var maxWriteMs = 0L
    private var maxAbsTsJump = 0L
    private var lastAbsTs = -1L
    private val releaseDts = ArrayList<Long>(128)

    /** B 帧解码序节拍队列：原样保留字节顺序，仅对视频块按最小堆提取真实解码序时间戳（DTS）节流。 */
    private var videoTrackNum = -1L
    private val pending = ArrayDeque<Pending>()
    private val videoPtsHeap = PriorityQueue<Long>()
    private var queuedVideo = 0

    private sealed class Pending {
        class Raw(val bytes: ByteArray) : Pending()
        class Block(
            val header: ByteArray,
            val payload: ByteArray,
            val absTs: Long,
            val isVideo: Boolean,
        ) : Pending()
    }

    fun forward(input: InputStream, output: OutputStream) {
        val r = Reader(input)
        while (!shouldStop()) {
            val h = r.readHeader() ?: break
            when (h.id) {
                ID_SEGMENT -> {
                    output.write(h.raw)
                    forwardSegmentChildren(r, output, if (h.size < 0) -1L else r.pos + h.size)
                    return
                }
                ID_CLUSTER -> forwardCluster(h, r, output, if (h.size < 0) -1L else r.pos + h.size)
                else -> {
                    output.write(h.raw)
                    if (h.size < 0) throw IOException("unexpected unknown-size top element")
                    r.copyTo(output, h.size)
                }
            }
        }
    }

    private fun forwardSegmentChildren(r: Reader, out: OutputStream, limit: Long) {
        while (!shouldStop()) {
            if (limit >= 0 && r.pos >= limit) {
                drainPending(out)
                return
            }
            val h = r.readHeader() ?: run {
                drainPending(out)
                return
            }
            when (h.id) {
                ID_TRACKS -> {
                    if (h.size < 0 || h.size > MAX_TRACKS_BYTES) {
                        drainPending(out)
                        out.write(h.raw)
                        if (h.size < 0) throw IOException("unexpected unknown-size tracks element")
                        r.copyTo(out, h.size)
                    } else {
                        val bytes = r.readBytes(h.size.toInt())
                        videoTrackNum = parseVideoTrackNumber(bytes)
                        drainPending(out)
                        out.write(h.raw)
                        out.write(bytes)
                    }
                }
                ID_CLUSTER -> forwardCluster(h, r, out, if (h.size < 0) -1L else r.pos + h.size)
                else -> {
                    drainPending(out)
                    out.write(h.raw)
                    if (h.size < 0) throw IOException("unexpected unknown-size segment child")
                    r.copyTo(out, h.size)
                }
            }
        }
        drainPending(out)
    }

    private fun forwardCluster(h: Header, r: Reader, out: OutputStream, limit: Long) {
        enqueueRaw(h.raw, out)
        while (!shouldStop()) {
            if (limit >= 0 && r.pos >= limit) return
            val peek = r.peekHeader() ?: return
            val (child, rawHeader) = peek
            if (limit < 0 && isSegmentLevelId(child.id)) return // 未知长度 Cluster 的下一个 Segment 级元素
            r.consume(rawHeader.size)
            when (child.id) {
                ID_TIMECODE -> {
                    if (child.size < 0 || child.size > MAX_TIMECODE_BYTES) {
                        throw IOException("invalid Timecode size ${child.size}")
                    }
                    val payload = r.readBytes(child.size.toInt())
                    clusterTc = uintOf(payload)
                    enqueueRaw(rawHeader + payload, out)
                }
                ID_SIMPLE_BLOCK, ID_BLOCK -> {
                    if (child.size < 0 || child.size > MAX_BLOCK_BYTES) {
                        throw IOException("invalid Block size ${child.size}")
                    }
                    val t0 = if (debugStats != null) System.nanoTime() else 0L
                    val payload = r.readBytes(child.size.toInt())
                    val readNs = if (debugStats != null) System.nanoTime() - t0 else 0L
                    val (track, ts) = blockTrackAndTs(payload)
                    val isVideo = videoTrackNum > 0L && track == videoTrackNum && ts > 0L
                    enqueueBlock(rawHeader, payload, ts, isVideo, readNs, out)
                }
                ID_BLOCK_GROUP -> {
                    if (child.size < 0 || child.size > MAX_BLOCK_BYTES) {
                        throw IOException("invalid BlockGroup size ${child.size}")
                    }
                    val t0 = if (debugStats != null) System.nanoTime() else 0L
                    val payload = r.readBytes(child.size.toInt())
                    val readNs = if (debugStats != null) System.nanoTime() - t0 else 0L
                    val (track, ts) = blockGroupTrackAndTs(payload)
                    val isVideo = videoTrackNum > 0L && track == videoTrackNum && ts > 0L
                    enqueueBlock(rawHeader, payload, ts, isVideo, readNs, out)
                }
                else -> {
                    if (child.size < 0) throw IOException("unknown-size cluster child 0x${child.id.toString(16)}")
                    val payload = r.readBytes(child.size.toInt())
                    enqueueRaw(rawHeader + payload, out)
                }
            }
        }
    }

    private fun enqueueRaw(bytes: ByteArray, out: OutputStream) {
        if (videoTrackNum <= 0L) {
            out.write(bytes)
            return
        }
        pending.addLast(Pending.Raw(bytes))
    }

    private fun enqueueBlock(
        header: ByteArray,
        payload: ByteArray,
        absTs: Long,
        isVideo: Boolean,
        readNs: Long,
        out: OutputStream,
    ) {
        if (videoTrackNum <= 0L) {
            val t1 = if (debugStats != null) System.nanoTime() else 0L
            gate(absTs)
            val t2 = if (debugStats != null) System.nanoTime() else 0L
            out.write(header)
            out.write(payload)
            val t3 = if (debugStats != null) System.nanoTime() else 0L
            if (debugStats != null) recordIo(readNs, t2 - t1, t3 - t2, absTs)
            return
        }
        pending.addLast(Pending.Block(header, payload, absTs, isVideo))
        if (isVideo) {
            videoPtsHeap.add(absTs)
            queuedVideo++
        }
        while (!shouldStop() && queuedVideo > VIDEO_REORDER_WINDOW) {
            emitOne(out, readNs)
        }
    }

    private fun drainPending(out: OutputStream) {
        while (!shouldStop() && pending.isNotEmpty()) {
            emitOne(out, 0L)
        }
    }

    private fun emitOne(out: OutputStream, readNs: Long) {
        val item = pending.removeFirst()
        when (item) {
            is Pending.Raw -> out.write(item.bytes)
            is Pending.Block -> {
                val gateTs = if (item.isVideo && videoPtsHeap.isNotEmpty()) {
                    queuedVideo = (queuedVideo - 1).coerceAtLeast(0)
                    videoPtsHeap.poll() ?: item.absTs
                } else {
                    item.absTs
                }
                val t1 = if (debugStats != null) System.nanoTime() else 0L
                gate(gateTs)
                val t2 = if (debugStats != null) System.nanoTime() else 0L
                out.write(item.header)
                out.write(item.payload)
                val t3 = if (debugStats != null) System.nanoTime() else 0L
                if (debugStats != null) recordIo(readNs, t2 - t1, t3 - t2, gateTs)
            }
        }
    }

    /** 从 Tracks 元素载荷中解析首条视频轨（TrackType == 1）的 TrackNumber。 */
    private fun parseVideoTrackNumber(tracks: ByteArray): Long {
        var p = 0
        while (p < tracks.size) {
            val idLen = idLenOf(tracks[p].toInt() and 0xFF) ?: return -1L
            if (p + idLen >= tracks.size) return -1L
            var id = 0
            for (i in 0 until idLen) id = (id shl 8) or (tracks[p + i].toInt() and 0xFF)
            val (size, vl) = readVintAt(tracks, p + idLen) ?: return -1L
            val ds = p + idLen + vl
            val de = if (size < 0 || size > (tracks.size - ds).toLong()) tracks.size else ds + size.toInt()
            if (id == ID_TRACK_ENTRY) {
                var q = ds
                var num = -1L
                var type = -1L
                while (q < de) {
                    val cidLen = idLenOf(tracks[q].toInt() and 0xFF) ?: break
                    if (q + cidLen >= de) break
                    var cid = 0
                    for (i in 0 until cidLen) cid = (cid shl 8) or (tracks[q + i].toInt() and 0xFF)
                    val (csize, cvl) = readVintAt(tracks, q + cidLen) ?: break
                    val cds = q + cidLen + cvl
                    val cde = if (csize < 0 || csize > (de - cds).toLong()) de else cds + csize.toInt()
                    when (cid) {
                        ID_TRACK_NUMBER -> num = uintSlice(tracks, cds, cde)
                        ID_TRACK_TYPE -> type = uintSlice(tracks, cds, cde)
                    }
                    if (cde <= q) break
                    q = cde
                }
                if (type == 1L && num > 0L) return num
            }
            if (de <= p) return -1L
            p = de
        }
        return -1L
    }

    private fun uintSlice(b: ByteArray, from: Int, to: Int): Long {
        var v = 0L
        for (i in from until to) v = (v shl 8) or (b[i].toLong() and 0xFF)
        return v
    }

    /** 按绝对时间戳（ms）与播放位置节流；异常跳变超过 MAX_WAIT_HORIZON_MS 时直接放行防卡死（B-07）。 */
    private fun gate(absTs: Long) {
        if (absTs <= 0) return
        while (!shouldStop()) {
            val pos = posMs().coerceAtLeast(0L)
            val threshold = if (pos <= 0L) {
                maxOf(leadMs, startupThresholdMs)
            } else {
                if (pos > Long.MAX_VALUE - leadMs) Long.MAX_VALUE else pos + leadMs
            }
            if (absTs <= threshold) {
                recordRelease(pos)
                return
            }
            if (absTs - threshold > MAX_WAIT_HORIZON_MS) return
            val wait = (absTs - threshold).coerceIn(2L, 12L)
            try {
                Thread.sleep(wait)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
        }
    }

    private fun recordIo(readNs: Long, gateNs: Long, writeNs: Long, absTs: Long) {
        val rm = readNs / 1_000_000L
        val gm = gateNs / 1_000_000L
        val wm = writeNs / 1_000_000L
        if (rm > maxReadMs) maxReadMs = rm
        if (gm > maxGateMs) maxGateMs = gm
        if (wm > maxWriteMs) maxWriteMs = wm
        if (lastAbsTs >= 0L && absTs > lastAbsTs) {
            val j = absTs - lastAbsTs
            if (j > maxAbsTsJump) maxAbsTsJump = j
        }
        lastAbsTs = absTs
    }

    private fun recordRelease(pos: Long) {
        val sink = debugStats ?: return
        val now = System.nanoTime()
        if (lastPosSeen >= 0L && pos > lastPosSeen) {
            val step = pos - lastPosSeen
            if (step > maxPosStep) maxPosStep = step
        }
        lastPosSeen = pos
        if (pos <= 200L) {
            // 跳过起播预充阶段
            lastReleaseWallNs = now
            lastStatsWallNs = now
            releaseDts.clear()
            maxPosStep = 0L
            maxReadMs = 0L
            maxGateMs = 0L
            maxWriteMs = 0L
            maxAbsTsJump = 0L
            return
        }
        if (lastReleaseWallNs > 0L) {
            releaseDts.add((now - lastReleaseWallNs) / 1_000_000L)
        }
        lastReleaseWallNs = now
        if (now - lastStatsWallNs >= 2_000_000_000L && releaseDts.isNotEmpty()) {
            val sorted = releaseDts.sorted()
            val p50 = sorted[sorted.size / 2]
            val p95 = sorted[((sorted.size * 95) / 100).coerceAtMost(sorted.size - 1)]
            val maxDt = sorted.last()
            val stalls = sorted.count { it > 80L }
            sink(
                "blocks=${sorted.size} dtMs(p50=$p50 p95=$p95 max=$maxDt) stalls>80=$stalls " +
                    "posStepMax=${maxPosStep}ms maxRead=${maxReadMs}ms maxGate=${maxGateMs}ms " +
                    "maxWrite=${maxWriteMs}ms maxTsJump=${maxAbsTsJump}ms",
            )
            releaseDts.clear()
            maxPosStep = 0L
            maxReadMs = 0L
            maxGateMs = 0L
            maxWriteMs = 0L
            maxAbsTsJump = 0L
            lastStatsWallNs = now
        }
    }

    private fun safeAddTs(base: Long, delta: Long): Long {
        if (delta > 0 && base > Long.MAX_VALUE - delta) return -1L
        if (delta < 0 && base < Long.MIN_VALUE - delta) return -1L
        return base + delta
    }

    private var clusterTc: Long = 0L
    /** SimpleBlock/Block 负载：track vint + int16 相对时间戳 + flags + 数据。 */
    private fun blockTrackAndTs(payload: ByteArray): Pair<Long, Long> {
        if (payload.size < 4) return -1L to -1L
        val (track, vlen) = readTrackVint(payload, 0) ?: return -1L to -1L
        val off = vlen
        if (off + 1 >= payload.size) return track to -1L
        val rel = ((payload[off].toInt() and 0xFF) shl 8 or (payload[off + 1].toInt() and 0xFF)).toShort().toLong()
        return track to safeAddTs(clusterTc, rel)
    }

    private fun blockGroupTrackAndTs(payload: ByteArray): Pair<Long, Long> {
        var p = 0
        while (p < payload.size) {
            val idLen = idLenOf(payload[p].toInt() and 0xFF) ?: return -1L to -1L
            if (p + idLen >= payload.size) return -1L to -1L
            var id = 0
            for (i in 0 until idLen) id = (id shl 8) or (payload[p + i].toInt() and 0xFF)
            val (size, vl) = readVintAt(payload, p + idLen) ?: return -1L to -1L
            val ds = p + idLen + vl
            val de = if (size < 0 || size > (payload.size - ds).toLong()) payload.size else ds + size.toInt()
            if (id == ID_BLOCK) {
                if (de - ds < 4 || ds >= payload.size) return -1L to -1L
                val (track, vlen) = readTrackVint(payload, ds) ?: return -1L to -1L
                val off = ds + vlen
                if (off + 1 >= payload.size) return track to -1L
                val rel = ((payload[off].toInt() and 0xFF) shl 8 or (payload[off + 1].toInt() and 0xFF)).toShort().toLong()
                return track to safeAddTs(clusterTc, rel)
            }
            if (de <= p) return -1L to -1L
            p = de
        }
        return -1L to -1L
    }

    private fun readTrackVint(b: ByteArray, off: Int): Pair<Long, Int>? {
        if (off >= b.size) return null
        val first = b[off].toInt() and 0xFF
        if (first == 0) return null
        var len = 1
        var mask = 0x80
        while ((first and mask) == 0) { len++; mask = mask shr 1 }
        if (len > 8 || off + len > b.size) return null
        var v = (first and (mask - 1)).toLong()
        for (i in 1 until len) v = (v shl 8) or (b[off + i].toLong() and 0xFF)
        return v to len
    }

    private fun readVintAt(b: ByteArray, off: Int): Pair<Long, Int>? {
        if (off >= b.size) return null
        val first = b[off].toInt() and 0xFF
        if (first == 0) return null
        var len = 1
        var mask = 0x80
        while ((first and mask) == 0) { len++; mask = mask shr 1 }
        if (len > 8 || off + len > b.size) return null
        var v = (first and (mask - 1)).toLong()
        var allOnes = v == (mask - 1).toLong()
        for (i in 1 until len) {
            val x = b[off + i].toInt() and 0xFF
            v = (v shl 8) or x.toLong()
            if (x != 0xFF) allOnes = false
        }
        return (if (allOnes) -1L else v) to len
    }

    private fun uintOf(b: ByteArray): Long {
        var v = 0L
        for (x in b) v = (v shl 8) or (x.toLong() and 0xFF)
        return v
    }

    private fun isSegmentLevelId(id: Int): Boolean = when (id) {
        ID_CLUSTER, ID_EBML, ID_SEEK_HEAD, ID_INFO, ID_TRACKS, ID_CUES, ID_TAGS, ID_ATTACHMENTS, ID_CHAPTERS -> true
        else -> false
    }

    private class Header(val id: Int, val size: Long, val raw: ByteArray)

    /** 带 64KB 缓冲的顺序 EBML 读取器（pos=已消费绝对字节）。 */
    private class Reader(private val ins: InputStream) {
        private val buf = ByteArray(64 * 1024)
        private var len = 0
        private var ptr = 0
        private var pushback: ByteArray? = null
        private var pushbackPos = 0
        var pos: Long = 0
            private set

        private fun fill(): Boolean {
            val pb = pushback
            if (pb != null) {
                if (pushbackPos < pb.size) return true
                pushback = null
            }
            if (ptr < len) return true
            val n = ins.read(buf)
            if (n <= 0) return false
            ptr = 0
            len = n
            return true
        }

        fun readByte(): Int {
            if (!fill()) return -1
            pos++
            val pb = pushback
            return if (pb != null) pb[pushbackPos++].toInt() and 0xFF else buf[ptr++].toInt() and 0xFF
        }

        fun unread(bytes: ByteArray) {
            pushback = bytes
            pushbackPos = 0
            pos -= bytes.size
        }

        fun readHeader(): Header? {
            val idBytes = readId() ?: return null
            val sizeBytes = readVintBytes() ?: return null
            return buildHeader(idBytes, sizeBytes)
        }

        fun peekHeader(): Pair<Header, ByteArray>? {
            val idBytes = readId() ?: return null
            val sizeBytes = readVintBytes() ?: return null
            val h = buildHeader(idBytes, sizeBytes)
            unread(h.raw)
            return h to h.raw
        }

        fun consume(n: Int) {
            var left = n
            while (left > 0) {
                val pb = pushback
                if (pb != null) {
                    val take = minOf(left, pb.size - pushbackPos)
                    pushbackPos += take
                    pos += take
                    left -= take
                    if (pushbackPos >= pb.size) pushback = null
                    continue
                }
                if (ptr >= len) {
                    if (!fill()) throw IOException("EOF in header consume")
                }
                val take = minOf(left, len - ptr)
                ptr += take
                pos += take
                left -= take
            }
        }

        private fun buildHeader(idBytes: ByteArray, sizeBytes: ByteArray): Header {
            var id = 0
            for (x in idBytes) id = (id shl 8) or (x.toInt() and 0xFF)
            val size = decodeSize(sizeBytes)
            val raw = ByteArray(idBytes.size + sizeBytes.size)
            System.arraycopy(idBytes, 0, raw, 0, idBytes.size)
            System.arraycopy(sizeBytes, 0, raw, idBytes.size, sizeBytes.size)
            return Header(id, size, raw)
        }

        fun readId(): ByteArray? {
            val first = readByte()
            if (first < 0) return null
            val l = idLenOf(first) ?: throw IOException("invalid EBML ID")
            val out = ByteArray(l)
            out[0] = first.toByte()
            for (i in 1 until l) {
                val b = readByte()
                if (b < 0) throw IOException("EOF in EBML ID")
                out[i] = b.toByte()
            }
            return out
        }

        fun readVintBytes(): ByteArray? {
            val first = readByte()
            if (first < 0) return null
            if (first == 0) throw IOException("invalid EBML size")
            var l = 1
            var mask = 0x80
            while ((first and mask) == 0) { l++; mask = mask shr 1 }
            if (l > 8) throw IOException("invalid EBML size")
            val out = ByteArray(l)
            out[0] = first.toByte()
            for (i in 1 until l) {
                val b = readByte()
                if (b < 0) throw IOException("EOF in EBML size")
                out[i] = b.toByte()
            }
            return out
        }

        fun readBytes(n: Int): ByteArray {
            if (n < 0 || n > MAX_BLOCK_BYTES) throw IOException("EBML payload size out of bounds: $n")
            val out = ByteArray(n)
            var done = 0
            while (done < n) {
                val pb = pushback
                if (pb != null) {
                    val take = minOf(n - done, pb.size - pushbackPos)
                    System.arraycopy(pb, pushbackPos, out, done, take)
                    pushbackPos += take
                    pos += take
                    done += take
                    if (pushbackPos >= pb.size) pushback = null
                    continue
                }
                if (ptr < len) {
                    val take = minOf(n - done, len - ptr)
                    System.arraycopy(buf, ptr, out, done, take)
                    ptr += take
                    pos += take
                    done += take
                } else {
                    val remain = n - done
                    if (remain >= buf.size) {
                        val got = ins.read(out, done, remain)
                        if (got <= 0) throw IOException("EOF reading payload ($done/$n)")
                        pos += got
                        done += got
                    } else if (!fill()) {
                        throw IOException("EOF reading payload ($done/$n)")
                    }
                }
            }
            return out
        }

        fun copyTo(out: OutputStream, n: Long) {
            var left = n
            val tmp = ByteArray(64 * 1024)
            while (left > 0) {
                val pb = pushback
                if (pb != null) {
                    val take = minOf(left, (pb.size - pushbackPos).toLong()).toInt()
                    out.write(pb, pushbackPos, take)
                    pushbackPos += take
                    pos += take
                    left -= take
                    if (pushbackPos >= pb.size) pushback = null
                    continue
                }
                if (ptr >= len) {
                    val got = ins.read(tmp, 0, minOf(left, tmp.size.toLong()).toInt())
                    if (got <= 0) throw IOException("unexpected EOF copying $n")
                    out.write(tmp, 0, got)
                    pos += got
                    left -= got
                } else {
                    val take = minOf(left, (len - ptr).toLong()).toInt()
                    out.write(buf, ptr, take)
                    ptr += take
                    pos += take
                    left -= take
                }
            }
        }

        fun skipTo(target: Long) {
            if (pos >= target) return
            copyTo(NullOutputStream, target - pos)
        }

        private fun decodeSize(b: ByteArray): Long {
            if (b.isEmpty()) return -1
            val first = b[0].toInt() and 0xFF
            var len = 1
            var mask = 0x80
            while ((first and mask) == 0) { len++; mask = mask shr 1 }
            var v = (first and (mask - 1)).toLong()
            var allOnes = v == (mask - 1).toLong()
            for (i in 1 until b.size) {
                val x = b[i].toInt() and 0xFF
                v = (v shl 8) or x.toLong()
                if (x != 0xFF) allOnes = false
            }
            return if (allOnes) -1L else v
        }
    }

    private object NullOutputStream : OutputStream() {
        override fun write(b: Int) {}
        override fun write(b: ByteArray, off: Int, len: Int) {}
    }

    private companion object {
        const val ID_EBML = 0x1A45DFA3
        const val ID_SEGMENT = 0x18538067
        const val ID_SEEK_HEAD = 0x114D9B74
        const val ID_INFO = 0x1549A966
        const val ID_TRACKS = 0x1654AE6B
        const val ID_TRACK_ENTRY = 0xAE
        const val ID_TRACK_NUMBER = 0xD7
        const val ID_TRACK_TYPE = 0x83
        const val ID_CLUSTER = 0x1F43B675
        const val ID_TIMECODE = 0xE7
        const val ID_SIMPLE_BLOCK = 0xA3
        const val ID_BLOCK_GROUP = 0xA0
        const val ID_BLOCK = 0xA1
        const val ID_CUES = 0x1C53BB6B
        const val ID_TAGS = 0x1254C367
        const val ID_ATTACHMENTS = 0x1941A469
        const val ID_CHAPTERS = 0x1043A770
        const val MAX_TIMECODE_BYTES = 64L
        const val MAX_TRACKS_BYTES = 2 * 1024 * 1024L
        const val MAX_BLOCK_BYTES = 32 * 1024 * 1024L
        const val MAX_WAIT_HORIZON_MS = 60_000L
        const val VIDEO_REORDER_WINDOW = 8
    }
}
