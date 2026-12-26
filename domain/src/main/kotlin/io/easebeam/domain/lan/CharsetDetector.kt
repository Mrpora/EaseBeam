package io.easebeam.domain.lan

import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * 外挂字幕字符集检测（设计 D-M2-4 决策 A 自实现；M2-W4 Task 1）——返回 charset 名
 * （`Charset.forName` 可直接消费），调用方（W4 SubtitleLoader）据此解码后统一转
 * UTF-8 落缓存（§3.4）。
 *
 * 检测阶梯（D-M2-4）：
 * 1. **BOM 嗅探**：EF BB BF→UTF-8；FF FE→UTF-16LE；FE FF→UTF-16BE；
 * 2. **NUL 字节探针**：无 BOM 的 UTF-16 纯 ASCII 内容是合法 UTF-8——NUL 合法通过
 *    严格解码而产出乱码，NUL 是唯一可靠信号（第 2 轮审查 P2-5）：前 16 字节内
 *    奇数位全 NUL 且偶数位无 NUL→UTF-16LE；偶数位全 NUL 且奇数位无 NUL→UTF-16BE；
 * 3. **UTF-8 严格解码探针**（malformed/unmappable 均 REPORT）成功→UTF-8；
 * 4. **GBK 严格解码探针**成功→GBK（中文互联网字幕 UTF-8 之外的主流编码）；
 * 5. **回落 UTF-8**：以上全不命中（损坏字节等）——不抛异常，由解码端替换处理。
 *    （计划口径：终态回落 UTF-8 而非 D-M2-4 原文的 ISO-8859-1——下游 Media3 字幕
 *    parser 默认按 UTF-8 读，回落口径与消费端默认一致；GBK 中间层保留，即「GBK 仅在
 *    解码成功时命中」语义强于原文的无校验直取。）
 *
 * **Big5 显式不支持**（D-M2-4 用户裁决）：GBK 编码空间稠密，Big5 字节序列常能通过
 * GBK 解码（不报错但产出乱码）——简体用户场景优先，§6 限制披露既有，轨 language
 * 仍标 zho；单测按此文档化行为断言。
 *
 * 测试样例五类：无 BOM UTF-8/带 BOM UTF-8/无 BOM UTF-16LE（NUL 探针回归）/GBK/
 * 损坏字节（回落 UTF-8 不抛）。
 */
object CharsetDetector {

    fun detect(bytes: ByteArray): String {
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            return "UTF-8"
        }
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) return "UTF-16LE"
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) return "UTF-16BE"
        nulProbe(bytes)?.let { return it }
        if (decodesStrictly(bytes, Charsets.UTF_8)) return "UTF-8"
        if (decodesStrictly(bytes, charset("GBK"))) return "GBK"
        return "UTF-8"
    }

    /** 前 16 字节（向下取偶、至少 2 字节）按 2 字节一对扫 NUL 分布；成规律返回 UTF-16 名，否则 null。 */
    private fun nulProbe(bytes: ByteArray): String? {
        val n = minOf(bytes.size, 16)
        if (n < 2) return null
        val pairs = n / 2
        var evenNul = 0
        var oddNul = 0
        for (i in 0 until pairs * 2) {
            if (bytes[i] == 0.toByte()) {
                if (i % 2 == 0) evenNul++ else oddNul++
            }
        }
        if (oddNul == pairs && evenNul == 0) return "UTF-16LE"
        if (evenNul == pairs && oddNul == 0) return "UTF-16BE"
        return null
    }

    /** 严格解码探针：malformed/unmappable 均 REPORT，任一失败即 false（不抛）。 */
    private fun decodesStrictly(bytes: ByteArray, cs: Charset): Boolean = try {
        cs.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
        true
    } catch (e: CharacterCodingException) {
        false
    }
}
