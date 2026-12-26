/*
 * M6 T-D1 dnssd 数据桩（plan 降级 shim 分支裁决，见 airplay_config.h
 * AIRPLAY_NO_DNSSD_ANNOUNCE 注记）。
 *
 * 背景：vendored dnssd.c 依赖 dns_sd.h（mDNSResponder），Android 无此头；
 * raop 状态机经 dnssd_t 访问面（TXT/features/hw_addr/name/pk）深度耦合。
 * 本桩只提供 dnssd.h 契约的**数据面**实现：
 *   - TXT 记录按 DNS TXT 打包格式（len 字节前缀 + "key=value"）在本桩内构造，
 *     键值常量单点来自 vendored lib/dnssdint.h（与 Kotlin T-C1 TXT 键表同源）；
 *   - dnssd_register_raop/dnssd_register_airplay/dnssd_unregister_* = no-op
 *     （只触发 TXT 构造/释放，零 socket、零 mDNS）——宣告全权归 Kotlin
 *     NsdServiceManager（主 spec §1.1 裁剪注记）。
 * 本文件不 include 任何 vendored 头之外的实现，禁止修改 vendored 文件。
 */
#ifndef EASEBEAM_AIRPLAY_DNSSD_SHIM_H
#define EASEBEAM_AIRPLAY_DNSSD_SHIM_H

#include "dnssd.h"

/* vendored lib 在 target_include_directories 中提供（dnssd.h/dnssdint.h/global.h） */

#endif /* EASEBEAM_AIRPLAY_DNSSD_SHIM_H */
