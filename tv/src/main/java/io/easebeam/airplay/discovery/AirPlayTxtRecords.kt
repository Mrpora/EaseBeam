package io.easebeam.airplay.discovery

/**
 * AirPlay mDNS TXT 记录构造纯函数（主 spec §2.3 第 1 条键表 + §3.1；plan M6 Task C-1）。
 *
 * 无 Android 依赖——JVM 单测直接覆盖（A3 判据）。
 *
 * 值来源（单点钉面，主 spec §2.3 I-8 补值 + vendored UxPlay 1.73.6 dnssdint.h/global.h）：
 * - srcvers = "220.68"（GLOBAL_VERSION，D-AP5 版本伪装）
 * - model/am = "AppleTV3,2"（GLOBAL_MODEL，D-AP5）
 * - pi = UxPlay 上游固定 UUID（dnssdint.h AIRPLAY_PI）
 * - features 位串格式 = "0x<低32位>,0x<高32位>"（UxPlay snprintf "0x%X,0x%X" 同款）
 * - deviceid = 小写冒号分隔 MAC（UxPlay utils_hwaddr_airplay 同款）
 * - RAOP 实例名 = <MAC 无分隔大写>.<name>@<name>（D-AP5 钉面；UxPlay 上游为 <MAC>@<name> 无中点——取舍披露见 evidence）
 *
 * 红线（I7）：cn=0,1,2,3 静态全量声明，禁随会话动态收窄（全 Kotlin 注册后无 shim 的 set_codecs 通道）。
 */
object AirPlayTxtRecords {

    // ---- D-AP5 版本伪装常量（vendored UxPlay 1.73.6 global.h / dnssdint.h 单点读出） ----
    const val SRCVERS = "220.68"
    const val MODEL = "AppleTV3,2"

    /** UxPlay 上游固定 pi（dnssdint.h AIRPLAY_PI）。 */
    const val PI = "2e388006-13ba-4041-9a67-25dd4a43d536"

    /** _airplay flags（UxPlay dnssd.c 非 pin_pw 分支同款 "0x4"）。 */
    const val FLAGS = "0x4"

    /** _raop sf（UxPlay dnssdint.h RAOP_SF 非 pin_pw 分支同款）。 */
    const val SF = "0x4"

    /**
     * _raop pw（D-M10-5 真机对齐：规范取 "true"/"false" 布尔串；旧值 "0" 在 iOS 侧
     * 可能被读作「需要密码」而把设备从隔空播放列表滤掉——对齐同网可见实现的 "false"）。
     */
    const val PW = "false"

    // ---- _raop 静态键值（主 spec §2.3 I-8 补值逐字；vendored dnssdint.h 对照） ----
    const val RAOP_CH = "2"
    const val RAOP_CN = "0,1,2,3" // I7：静态全量，禁动态收窄
    const val RAOP_ET = "0,3,5"
    const val RAOP_MD = "0,1,2"
    const val RAOP_SR = "44100"
    const val RAOP_SS = "16"
    const val RAOP_TP = "UDP"
    const val RAOP_VN = "65537"

    // ---- D-M10-5 真机补齐键（对齐同网可见实现当贝投屏的 RAOP TXT） ----
    const val RAOP_TXTVERS = "1"
    const val RAOP_DA = "true"
    const val RAOP_RHD = "5.6.0.0"
    const val RAOP_SV = "false"

    /** 协议版本标记（D-M10-5：与同网可见实现双记录一致）。 */
    const val VV = "2"

    /**
     * features 64 位位串：`0x<低32位>,0x<高32位>`（UxPlay snprintf("0x%X,0x%X") 同款格式）。
     * 位值钉面（bit27=0 D-AP7 / bit42=0 D-AP9 逐位理由单测）归 plan T-D5 AirPlayFeatures——本函数只管格式。
     */
    fun featuresBitmask(low32: Long, high32: Long): String =
        "0x%X,0x%X".format(low32, high32)

    /**
     * MAC 归一化：去分隔符（: - 空格）、大写——RAOP 实例名前缀用（D-AP5「MAC 无分隔大写进实例名」）。
     * 入参接受 "aa:bb:cc:dd:ee:ff" / "AA-BB-CC-DD-EE-FF" / "aabbccddeeff" 等形态。
     */
    fun normalizeMac(mac: String): String =
        mac.replace(":", "").replace("-", "").replace(" ", "").uppercase()

    /**
     * deviceid：小写冒号分隔 MAC（UxPlay utils_hwaddr_airplay 同款，_airplay TXT deviceid 键）。
     */
    fun deviceId(mac: String): String =
        normalizeMac(mac)
            .chunked(2)
            .joinToString(":") { it.lowercase() }

    /**
     * RAOP 实例名：<MAC 无分隔大写>.<name>@<name>（主 spec D-AP5 钉面字面）。
     * 取舍披露：UxPlay 上游为 <MAC>@<name>（无中点段）；以 spec D-AP5 字面为准。
     */
    fun raopInstanceName(mac: String, name: String): String =
        "${normalizeMac(mac)}@$name"

    /**
     * `_airplay._tcp` TXT 键表（主 spec §2.3：deviceid/features/srcvers/model/flags/pi/psi/pk）。
     *
     * @param deviceId    小写冒号分隔 MAC（[deviceId] 产物）
     * @param featuresHex features 位串（[featuresBitmask] 产物；位值钉面归 T-D5）
     * @param srcvers     D-AP5 版本伪装（默认 [SRCVERS]）
     * @param model       D-AP5 型号伪装（默认 [MODEL]）
     * @param pi          固定 UUID（默认 [PI]）；psi 与 pi 同值（spec 钉面列出 psi 键、未钉值——取 pi 同值，披露）
     * @param pk          Ed25519 公钥 hex（T-D2 真实派生前由调用方传占位值）
     */
    fun build(
        deviceId: String,
        featuresHex: String,
        srcvers: String = SRCVERS,
        model: String = MODEL,
        pi: String = PI,
        pk: String,
    ): Map<String, String> = mapOf(
        "deviceid" to deviceId,
        "features" to featuresHex,
        "srcvers" to srcvers,
        "model" to model,
        "flags" to FLAGS,
        "pi" to pi,
        "psi" to pi,
        "pk" to pk,
        // D-M10-5 真机对齐：同网可见实现（当贝投屏）双记录均带 vv=2
        "vv" to VV,
    )

    /**
     * `_raop._tcp` TXT 键表（主 spec §2.3 I-8 补值 + D-M10-5 真机补齐：
     * ch=2/cn=0,1,2,3/et=0,3,5/md=0,1,2/sr=44100/ss=16/tp=UDP/vn=65537/vs/am/sf/pw=0
     * 之上补 txtvers=1/da=true/ft=features/rhd=5.6.0.0/sv=false/pk —— 键集合与本机
     * 同一台投影仪上「当贝投屏」的可见记录对齐；缺失这些键时 iOS 控制中心的音频输出
     * （隔空播放）列表不收录本机（D-M10-5 真机实证：同网同设备仅当贝可见）。
     *
     * vs = srcvers 同值（"220.68"，UxPlay RAOP_VS=GLOBAL_VERSION 同款）；am = model 同值；
     * ft = features 位串（与 _airplay features 同源，D-3 单点链）。
     */
    fun buildRaop(
        srcvers: String = SRCVERS,
        model: String = MODEL,
        featuresHex: String = "",
        pk: String = "",
    ): Map<String, String> = mapOf(
        "ch" to RAOP_CH,
        "cn" to RAOP_CN,
        "et" to RAOP_ET,
        "md" to RAOP_MD,
        "sr" to RAOP_SR,
        "ss" to RAOP_SS,
        "tp" to RAOP_TP,
        "vn" to RAOP_VN,
        "vs" to srcvers,
        "am" to model,
        "sf" to SF,
        "pw" to PW,
        // D-M10-5 补齐键（对齐可见实现）
        "txtvers" to RAOP_TXTVERS,
        "da" to RAOP_DA,
        "ft" to featuresHex,
        "rhd" to RAOP_RHD,
        "sv" to RAOP_SV,
        "pk" to pk,
        "vv" to VV,
    )
}
