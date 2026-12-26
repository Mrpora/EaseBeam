package io.easebeam.airplay.audio

import android.media.MediaCodecList

/**
 * RAOP 音频编解码单点知识（plan M6 Task E-3；spec §3.4 / §2.2 onAudioPacket 载荷契约）。
 *
 * **防双写单点（D-5 ②席挂账移交）**：ct→codec 字符串映射此前仅存在于
 * [io.easebeam.airplay.JniAirPlayEngine.codecName]（死代码——sink 路径裸传 ct）；E-3 起
 * 本枚举为唯一权威面：JNI codecName / sealed 事件 codec 字符串（Fake 同源）/ sink 路径
 * ct（[fromCt]）→ mime（[mime]）→ csd（[buildCsd]）全走此单点，杜绝映射双写漂移。
 *
 * **ct 运行时真值域（控制者①席 C-1 裁决，E-3 fix 收编；jni_upcall.h 注记同步勘误）**：
 * `0`=PCM/L16（罕见，16bit LE 假设保留+A9 端序核对挂账）、`2`=ALAC、`8`=AAC-ELD、
 * 其余未知→null（[io.easebeam.airplay.session.AirPlaySession] 管线丢弃计数——含旧域值
 * 1/3）。裁决依据：vendored 活体分支 raop_rtp.c:596（ct==8 ELD 分支）/:612（ct==2 ALAC
 * 丢 44B 格式包）+上游 UxPlay 对真 iPhone 正常工作即真值域；原 0/1/2/3 系与 TXT cn
 * 声明域（RAOP_CN="0,1,2,3"）混同，勘误作废——**声明域（cn）与运行时域（ct）两域分离，
 * 禁再混同**。[AAC_LC] 无运行时 ct（真机主流 ELD/ALAC），保留供 sealed 事件 codec 名
 * 路径（Fake/§2.2 载荷域）。
 *
 * spf（每包帧数，csd 构造依据）：ALAC=352（vendored raop_rtp.c:549 实况）；AAC-ELD=480
 * （上游 AirPlay ELD 44.1k 惯例；参考实现 refs_airplay_server audio_decoder.h 同口径——
 * spf 通报面 vendored 不上抛 Kotlin，固定值披露，A9 联调核对）。
 */
enum class RaopCodec(val runtimeCt: Int?, val wireName: String, val mime: String?, val spf: Int) {

    /** PCM/L16（真值 ct=0）——不经 MediaCodec（mime=null），AudioTrack 直写（16bit LE/44.1k/双声道假设——A9 端序核对挂账）。 */
    PCM(0, "pcm", null, 352),

    /** ALAC（真值 ct=2）——`audio/alac` 经 MediaCodecList 查找（M7）；csd-0=36B alac atom cookie。 */
    ALAC(2, "alac", "audio/alac", 352),

    /** AAC-LC——无运行时 ct（真机主流 ELD/ALAC）；保留供 sealed 事件 codec 名路径；csd-0=2B ASC。 */
    AAC_LC(null, "aac-lc", "audio/mp4a.40", 960),

    /** AAC-ELD（真值 ct=8）——AAC 家族 mime；KEY_AAC_PROFILE=ELD；csd-0=4B ASC（AOT=39）。 */
    AAC_ELD(8, "aac-eld", "audio/mp4a.40", 480),
    ;

    /**
     * mime 候选表（configure 期按序探测——[DecoderFinder.find] 首个命中者创建）：
     * AAC 家族在安卓生态存在**两种合法 mime 拼写分裂**（主流镜像列 `audio/mp4a.40`，
     * AOSP TV 等镜像只列 `audio/mp4a-latm` 别名——API 34 TV 模拟器实测 dumpsys 全表
     * 零 mp4a.40），候选探测=生态分裂数据面（**仍是 mime 级查找，组件名零硬编码**，
     * M7 判据不变）；ALAC 全生态单拼写；PCM 无 mime（AudioTrack 直写）。
     */
    val mimeCandidates: List<String>
        get() = when (this) {
            ALAC -> listOf("audio/alac")
            AAC_LC, AAC_ELD -> listOf("audio/mp4a.40", "audio/mp4a-latm")
            PCM -> emptyList()
        }

    /** AAC 家族（KEY_AAC_PROFILE 适用面）。 */
    val isAac: Boolean get() = this == AAC_LC || this == AAC_ELD

    /** AAC profile 常量（MediaCodecInfo.CodecProfileLevel；PCM/ALAC=null 不适用）。 */
    val aacProfile: Int?
        get() = when (this) {
            AAC_LC -> android.media.MediaCodecInfo.CodecProfileLevel.AACObjectLC
            AAC_ELD -> android.media.MediaCodecInfo.CodecProfileLevel.AACObjectELD
            else -> null
        }

    /**
     * csd-0 构造（纯函数——单测钉面；字节口径=参考实现 refs_airplay_server
     * audio_decoder.h 逐字节同源）：
     * - ALAC：36B atom cookie（12B atom 头 `size(0x24)+'alac'+version/flags` + 24B
     *   ALACSpecificConfig：frameLength=spf 大端/compat 0/位深 16/pb 40/mb 10/kb 14/
     *   声道数/maxRun 0x00FF/maxFrameBytes/avgBitRate 0/sampleRate 大端）；
     * - AAC-LC：2B ASC（AOT=2 + GASpecificConfig，44.1k 双声道）；
     * - AAC-ELD：4B ASC（AOT=39 SBR+ELD 分支 + ELDSpecificConfig，spf=480→0x50）；
     * - PCM：null（无 csd 概念）。
     */
    fun buildCsd(sampleRate: Int, channels: Int): ByteArray? = when (this) {
        PCM -> null
        ALAC -> buildAlacAtomCookie(spf, sampleRate, channels)
        // ASC 位流：AOT 5bit + freqIdx 4bit + chanCfg 4bit（44100=索引4，双声道=2）
        AAC_LC -> byteArrayOf(0x12, 0x10) // AOT=2 → 00010|0100|0010 → 00010010|00010+000 = 0x12,0x10
        AAC_ELD -> byteArrayOf(0xF8.toByte(), 0xE8.toByte(), 0x50, 0x00)
        // AOT=39>31 → escape：11111+(39-32=7) → 11111000|1110 1000|…；尾部 0x50=ELD 具体配置
        // （AirPlay 惯例配置 F8E85000——Shairport/参考实现同源，A9 真机核对点）
    }

    companion object {

        /**
         * sink 路径 ct→枚举（**真值域**：0=PCM/2=ALAC/8=AAC-ELD；其余含旧域值 1/3→null
         * ——调用方兜底 `ct$ct` 名丢弃计数，AirPlaySession 管线 dropsBadCodec 面）。
         */
        fun fromCt(ct: Int): RaopCodec? = entries.firstOrNull { it.runtimeCt == ct }

        /** sealed 事件路径 codec 字符串→枚举（Fake/§2.2 载荷同名）。 */
        fun fromName(name: String): RaopCodec? = entries.firstOrNull { it.wireName == name }

        /** 未知编解码兜底名（与 D-5 codecName 兜底同形——单点挪入）。 */
        fun fallbackName(ct: Int): String = "ct$ct"
    }
}

/**
 * 24B ALACSpecificConfig（big-endian）打包进 36B atom cookie——参考实现
 * refs_airplay_server `buildAlacAtomCookie` 逐字节同源（纯函数，单测钉面）。
 */
internal fun buildAlacAtomCookie(spf: Int, sampleRate: Int, channels: Int): ByteArray {
    val out = ByteArray(36)
    // atom 头：size(36=0x24) 大端 + 'alac' + version/flags 0
    out[0] = 0; out[1] = 0; out[2] = 0; out[3] = 0x24
    out[4] = 'a'.code.toByte(); out[5] = 'l'.code.toByte()
    out[6] = 'a'.code.toByte(); out[7] = 'c'.code.toByte()
    out[8] = 0; out[9] = 0; out[10] = 0; out[11] = 0
    // ALACSpecificConfig（24B）
    out[12] = (spf shr 24).toByte(); out[13] = (spf shr 16).toByte()
    out[14] = (spf shr 8).toByte(); out[15] = spf.toByte() // frameLength
    out[16] = 0 // compatibleVersion
    out[17] = 16 // bitDepth（16bit——AudioTrack ENCODING_PCM_16BIT 口径）
    out[18] = 40 // pb
    out[19] = 10 // mb
    out[20] = 14 // kb
    out[21] = channels.toByte()
    out[22] = 0; out[23] = 0xFF.toByte() // maxRun=255（大端 0x00FF）
    out[24] = 0; out[25] = 0; out[26] = 0; out[27] = 0 // maxFrameBytes（0=解码器自适应）
    out[28] = 0; out[29] = 0; out[30] = 0; out[31] = 0 // avgBitRate
    out[32] = (sampleRate shr 24).toByte(); out[33] = (sampleRate shr 16).toByte()
    out[34] = (sampleRate shr 8).toByte(); out[35] = sampleRate.toByte()
    return out
}

/**
 * ALAC/AAC 平台解码器查找（plan E-3 步骤 1；主 spec §3.4 M7 裁决）：
 * `MediaCodecList(REGULAR_CODECS)` 遍历 `isDecoder && supportedTypes.contains(mime)`——
 * **禁硬编码解码器组件名**（M7：平台 ALAC 组件名随 API 层级不同——背景知识见主 spec
 * §3.4；硬编码任一层级名在目标盒子都会落空。判据：本源码树零组件名字面量——
 * DecoderFinderTest 可执行 grep 断言）。
 *
 * 返回值用途=能力探测+诊断日志（命中组件名随管线启动日志落 logcat——A9 模拟器侧判据）；
 * 实际创建走 `MediaCodec.createDecoderByType(mime)`（平台按 MediaCodecList 优先级自选，
 * 与 MirrorPipeline `createDecoderByType` 先例同口径）。无解码器返回 null（管线丢弃计数，
 * 不硬造回退）。
 */
object DecoderFinder {

    /**
     * 按 mime 找首个支持的解码器组件名（REGULAR_CODECS 遍历序=平台优先级序）。
     * Android 侧执行（MediaCodecList 无 JVM 面）；单测覆盖 [matches] 策略纯函数。
     */
    fun find(mime: String): String? {
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        for (info in list.codecInfos) {
            // isDecoder 属性 API 29+——minSdk 21 面用 !isEncoder（CodecInfo 互斥等价）
            if (matches(!info.isEncoder, info.supportedTypes.toList(), mime)) return info.name
        }
        return null
    }

    /** 查找策略纯函数（plan 步骤 1「策略抽纯函数」——JVM 单测钉面）：解码器+类型表含 mime（忽略大小写）。 */
    fun matches(isDecoder: Boolean, supportedTypes: Collection<String>, mime: String): Boolean =
        isDecoder && supportedTypes.any { it.equals(mime, ignoreCase = true) }
}
