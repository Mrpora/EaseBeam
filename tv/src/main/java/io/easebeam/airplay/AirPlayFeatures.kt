package io.easebeam.airplay

import io.easebeam.airplay.discovery.AirPlayTxtRecords

/**
 * AirPlay features 64 位常量（主 spec §2.3 features 行 / plan T-D5 步骤 3 / I3——A3 判据）。
 *
 * **单点裁决（挂账⑤）**：本 object 是全仓 features 位值唯一权威——CMake 侧不重复定义：
 * vendored `dnssdint.h` 的 FEATURES_1/FEATURES_2（0x5A7FFEE6/0x0）仅作 shim 数据面缺省
 * 基线（vendored 原样，禁触碰），引擎 start 经 JNI 下传本常量位串，C 侧逐位经
 * `dnssd_set_airplay_features`（vendored 兼容通道，shim 同签名）落位——TXT（_airplay
 * `features` 键/_raop `ft` 键）与 GET /server-info（features 键）自动跟随（D-3 单点链）。
 * 跨语言同值由 [AirPlayFeaturesTest] 钉死（读 vendored dnssdint.h 基线 + bit27/bit42
 * 清除断言 + XOR 掩码只许这两位变化）。
 *
 * ## 值来源（vendored UxPlay 1.73.6 读出）
 * 基线 = `dnssdint.h` FEATURES_1="0x5A7FFEE6" / FEATURES_2="0x0"；
 * 逐位语义对照 = vendored `uxplay.cpp:1994-2055` 的 dnssd_set_airplay_features 全表。
 * 显式清除：**bit27=0（D-AP7：跳过 pair-setup/legacy pairing，连接快 ~5s——上游
 * README §6 同款做法，UxPlay 1.65+ 默认建议）**、**bit42=0（D-AP9：Supports Screen
 * Multi Codec（放行 h265）不声明——基线已 0，保持 0 即显式裁决；30fps H.264 白名单
 * 与 /stream.xml maximumFPS=30 联动）**。低 32 位 = 0x5A7FFEE6 & ~(1 shl 27) =
 * **0x527FFEE6**（= vendored dnssdint.h 注释行「bit27 OFF」备选值逐字）；高 32 位 =
 * 0x0。
 *
 * ## 逐位理由表（bit → 值 → 依据；uxplay.cpp 行号为 vendored 1.73.6 实况）
 *
 * bit | 值 | 语义（uxplay.cpp 注记） | 理由
 * ----|----|------------------------|------
 * 0 | 0 | AirPlay video supported | D-AP0：HLS 视频 URL 投屏不做（/play 明确拒绝）
 * 1 | 1 | photo supported | 位面基线保真（协议一致性；/photo 端点 501 拒响应面独立）
 * 2 | 1 | video protected with FairPlay DRM | 基线保真（镜像协商兼容）
 * 3 | 0 | volume control for videos | 基线保真（setClientVolume 不实现，§9）
 * 4 | 0 | http live streaming (HLS) | 基线=0，D-AP0 同向
 * 5 | 1 | slideshow supported | 基线保真（/slideshowFeatures 501 为响应面）
 * 6 | 1 | （上游未注记） | 基线保真
 * 7 | 1 | mirroring supported | 镜像为本 task 核心能力（A8）
 * 8 | 0 | screen rotation supported | 基线=0（旋转经 type1 重发+params 变化实况支持，v1.5 勘误）
 * 9 | 1 | audio supported | RAOP 纯音频为本 task 核心能力（A9）
 * 10 | 1 | （上游未注记） | 基线保真
 * 11 | 1 | audio packet redundancy | 基线保真（raop_rtp 冗余包处理在栈内）
 * 12 | 1 | FairPlay secure auth | 基线保真（fp-setup/playfair 链在，T-D2）
 * 13 | 1 | photo preloading | 基线保真
 * 14 | 1 | Authentication bit 4: FairPlay authentication | 基线保真
 * 15 | 1 | Metadata bit 1: Artwork | 封面 art 支持真实具备（A9 判据）
 * 16 | 1 | Metadata bit 2: Soundtrack Progress | 基线保真（M-2：progress payload 禁解析——声明面与解析面分离，披露）
 * 17 | 1 | Metadata bit 0: Text (DAACP) "Now Playing" | 歌名/艺术家/专辑支持真实具备
 * 18 | 1 | Audio format 1 support | cn=0,1,2,3 全量声明（I7）联动
 * 19 | 1 | Audio format 2 support (AirPlay2 multiroom) | 基线保真（cn 静态全量）
 * 20 | 1 | Audio format 3 support | 同上
 * 21 | 1 | Audio format 4 support | 同上
 * 22 | 1 | Authentication type 4: FairPlay | 基线保真（fp-setup et=3/5 在，T-D2）
 * 23 | 0 | Authentication type 1: RSA | 基线=0（零认证 posture，D-AP7）
 * 24 | 0 | （上游未注记） | 基线保真
 * 25 | 1 | （上游未注记） | 基线保真
 * 26 | 0 | Has Unified Advertiser info | 基线=0（BLE/统一通告面裁剪，§2.1）
 * **27** | **0** | **Supports Legacy Pairing** | **D-AP7 显式清除（基线 1→0）：跳过
 * pair-setup 共享密钥协商，连接快 ~5s；vendored dnssdint.h 注释行 0x527FFEE6 同值** |
 * 28 | 1 | （上游未注记） | 基线保真
 * 29 | 0 | （上游未注记） | 基线保真
 * 30 | 1 | RAOP support（AirTunes 服务可缺省） | 基线保真（_raop 双服务同端口宣告，口径①）
 * 31 | 0 | （上游未注记） | 基线保真
 * 32 | 0 | isCarPlay / InitialVolume | 基线=0
 * 33 | 0 | AirPlay Video Play Queue | 基线=0（D-AP0 同向）
 * 34 | 0 | AirPlay from cloud | 基线=0
 * 35 | 0 | TLS_PSK | 基线=0（pair-verify 走 Curve25519/Ed25519 面）
 * 36-41 | 0 | （上游未注记/Buffered Audio/PTP 等） | 基线=0
 * **42** | **0** | **Supports Screen Multi Codec（放行 h265）** | **D-AP9 显式裁决
 * （基线已 0，保持 0）：客户端不发 h265，30fps H.264 白名单（/stream.xml
 * maximumFPS=30 联动；raop_rtp_mirror.c:618 非 h264 路径即以此位为判据）** |
 * 43 | 0 | Supports System Pairing | 基线=0（D-AP7 同向）
 * 44 | 0 | is AP Valeria Screen Sender | 基线=0
 * 45-51 | 0 | （HomeKit Pairing/CoreUtils Pairing/bplist Now Playing 等） | 基线=0
 * 52-63 | 0 | （上游未注记高位） | 基线=0（FEATURES_2="0x0"）
 *
 * 红线（plan T-D5）：禁手改 bit27/bit42 之外的任何位（[AirPlayFeaturesTest] 以
 * XOR 掩码断言钉死；逐位理由表之外的变更=披露+控制者裁决）。
 */
object AirPlayFeatures {

    /** bit27（Supports Legacy Pairing）——D-AP7 清除位（基线 0x5A7FFEE6 该位=1）。 */
    const val BIT_LEGACY_PAIRING = 27

    /** bit42（Supports Screen Multi Codec，h265）——D-AP9 裁决位（基线已 0，保持 0）。 */
    const val BIT_SCREEN_MULTI_CODEC = 42

    /**
     * features 低 32 位 = vendored 基线 0x5A7FFEE6 清 bit27 = **0x527FFEE6**
     * （= vendored dnssdint.h:33 注释行「bit27 OFF」备选值逐字）。
     */
    const val LOW32: Long = 0x527FFEE6

    /** features 高 32 位 = vendored FEATURES_2 基线 **0x0**（bit42 已 0，D-AP9）。 */
    const val HIGH32: Long = 0x0

    /**
     * features 位串：`0x<低32位>,0x<高32位>`（UxPlay snprintf("0x%X,0x%X") 同款格式，
     * [AirPlayTxtRecords.featuresBitmask] 同源；start 下传 C 侧解析同格式）。
     * TXT（_airplay `features` 键/_raop `ft` 键）与 /server-info 单点同源即本值。
     */
    fun bitmaskString(): String = AirPlayTxtRecords.featuresBitmask(LOW32, HIGH32)

    /** 位测试（64 位合成值；bit 0..63）。 */
    fun hasBit(bit: Int): Boolean {
        require(bit in 0..63) { "bit out of range: $bit" }
        val word = if (bit < 32) LOW32 else HIGH32
        val shift = if (bit < 32) bit else bit - 32
        return ((word shr shift) and 1L) == 1L
    }
}
