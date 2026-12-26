/*
 * M6 T-A2 占位 → T-D1 落实：版本/裁剪宏（airplay spec §6 / §2.1）。
 * 裁剪策略：不删 vendored 物理文件，靠 CMake 构建排除 + patches 流程
 * （third_party/patches/UxPlay/README.md）。
 */
#ifndef EASEBEAM_AIRPLAY_CONFIG_H
#define EASEBEAM_AIRPLAY_CONFIG_H

/* 空桥探针串：T-B3 JniAirPlayEngine 连通性断言消费（plan T-A2 步骤 3） */
#define AIRPLAY_ENGINE_VERSION "airplay-engine-0"

/* vendored 版本锚（与 app/src/main/cpp/third_party 各目录 VERSION.md 同源，人工对账）：
 *   UxPlay 1.73.6 / OpenSSL 3.4.4 / llhttp(UxPlay 内嵌版) / libplist(jqssun 同款) / playfair(上游 96c232ed)
 */

/* ---- 裁剪宏（T-D1 落实；裁剪清单与主 spec §2.1 一致） ---- */

/* renderers/（GStreamer 渲染器族）——G3：C 引擎不解码不渲染，Android 全 Kotlin */
#define AIRPLAY_NO_RENDERERS 1

/* dnssd 宣告面——mDNS 归 Kotlin NsdServiceManager（主 spec §1.1 裁剪注记）。
 * 裁决：dnssd.c 依赖 dns_sd.h（Android 无此头，且引入 mDNSResponder 头即宣告面回潮），
 * raop 状态机（raop.c/raop_handlers.h/http_handlers.h）经 dnssd_t 数据访问面
 * 深度耦合（TXT/features/deviceid/name/pk），纯编译期桩掉调用面不可行
 * → 走 plan 降级 shim 分支（jqssun android_dnssd_shim.c 同款形态）：
 * airplay_dnssd_shim.c 只实现 dnssd.h 的数据桩（init/destroy/get_* 与 set_*），
 * dnssd_register_raop/airplay 与 unregister_* 为 no-op（不碰任何 mDNS socket），
 * CMake 排除 vendored dnssd.c 编译。宣告全权归 Kotlin NsdManager（T-C1）。 */
#define AIRPLAY_NO_DNSSD_ANNOUNCE 1

/* Bluetooth_LE_beacon——§2.1 裁剪清单（BLE 服务发现不做） */
#define AIRPLAY_NO_BLE 1

/* AirPlay2 壳（uxplay.cpp 主程序 + HLS/mirror_http 面）——M3 只走 legacy 内核（§1.1） */
#define AIRPLAY_NO_AIRPLAY2 1

/* ---- 端口组常量（D-AP6 六端口；Kotlin PortGate/公告同源值，T-D5 start 下传为准） ---- */
#define AIRPLAY_PORT_RTSP        7000
#define AIRPLAY_PORT_MIRROR_TCP  7100
#define AIRPLAY_PORT_UDP_DATA    6000
#define AIRPLAY_PORT_UDP_CONTROL 6001
#define AIRPLAY_PORT_UDP_TIMING  7011

#endif /* EASEBEAM_AIRPLAY_CONFIG_H */
