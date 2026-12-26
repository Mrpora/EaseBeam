/*
 * M6 T-D1 RTSP 端点组胶水（raop 状态机接入面）。
 *
 * 职责（plan T-D1 步骤 3）：
 *   - 装配 vendored raop 状态机：raop_init → raop_init2 → raop_set_dnssd(shim)
 *     → 端口组 → raop_start_httpd；
 *   - RTSP 端点组由 vendored raop.c 分发表承接（OPTIONS/ANNOUNCE(SDP)/SETUP/
 *     RECORD/FLUSH/GET_PARAMETER/SET_PARAMETER/TEARDOWN/feedback/audioMode/
 *     GET|POST /info），SETPEERS 经 patch 0002 为 no-op 200（D-AP0）；
 *     AirPlay HTTP 端点面（/server-info /stream.xml /reverse /play /photo /
 *     /slideshowFeatures）自 T-D3 起由 http_endpoints.c 承接（patch 0004 分发
 *     前置钩子；本 glue 经 http_endpoints_bind 装/解绑 TXT 常量单点数据源）；
 *   - 上行事件回调本 task 全为日志桩（tag airplay-engine），真 JNI 上抛归 T-D5，
 *     流通道（7100/UDP 三通道/AES）归 T-D4。
 *
 * T-D2 增量：params 增 ed25519_pk 下传通道（I-3 挂账 pk 通道）；pair-verify/fp-setup
 * 端点分发在 vendored raop.c（T-D1 编入），Ed25519 身份编排+pk 通道一致性核见
 * pair_verify_glue.c/.h。
 * T-D3 增量：AirPlay HTTP 端点面落位（http_endpoints.c，patch 0004 钩子接入）
 * ——A13 五例冒烟判据 server-info/stream.xml/play/photo/reverse。
 * T-D4 增量：流通道出口桩落位（audio_process/video_process/video_report_size/
 * video_set_codec/audio_get_format → tag airplay-stream 分路元数据 log；T-E2 消费
 * 口径注记见 rtsp_glue.c 桩注释块）+ 流通道回环自测（stream_glue.c）。
 * T-D5 增量：上行回调桩换真 JNI 上抛（jni_upcall.h/jni_bridge.c——高频包直通、
 * 事件类 Kotlin 主线程 marshal、停机在途丢弃）；start 全程持 g_engine_lock
 * （v1.5 勘误 D-1 ②席 F1：判空/置值分离竞窗+stop-during-start no-op 窗收紧）；
 * features 位面经 dnssd_set_airplay_features 通道逐位落 shim（挂账⑤单点下传）；
 * /feedback 心跳看门狗（15s 静默→onFeedbackTimeout，spec §3.5「连缺 15 次」）；
 * 会话事件编排（Starting 解析/Ended 单点收敛）见 rtsp_glue.c 会话状态块。
 */
#ifndef EASEBEAM_AIRPLAY_RTSP_GLUE_H
#define EASEBEAM_AIRPLAY_RTSP_GLUE_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct airplay_engine_params {
    const char *device_name;        /* 实例名（_airplay 名面，"逸映-XXXX"） */
    const char *device_id;          /* MAC 冒号串 "AA:BB:CC:DD:EE:FF"（pairing 种子+deviceid） */
    const char *keyfile;            /* Ed25519 PEM 路径（非空；T-D2 起 Kotlin 传持久化路径） */
    const char *features_bitmask;   /* T-D5 features 位串 "0x<低32>,0x<高32>"（Kotlin
                                      * AirPlayFeatures 常量单点下传——挂账⑤跨语言单点；
                                      * 非 NULL。start 内逐位经 dnssd_set_airplay_features
                                      * 落 shim（vendored 兼容通道），TXT/server-info 自动跟随） */
    const unsigned char *ed25519_pk; /* T-D2 pk 通道（I-3 挂账）：Kotlin Prefs 持久化公钥
                                      * 32B 原始字节（可 NULL=仅 C keyfile 面如冒烟）；
                                      * start 内与 C 身份钥公钥比对一致性，register 前
                                      * 显式 dnssd_set_pk 落位 TXT pk */
    uint16_t rtsp_port;             /* 7000（=config.portGroup 基端口；组内其余端口固定） */
    uint16_t mirror_tcp_port;       /* 7100 */
    uint16_t udp_data_port;         /* 6000 */
    uint16_t udp_control_port;      /* 6001 */
    uint16_t udp_timing_port;       /* 7011 */
} airplay_engine_params_t;

/* 0 = 成功；-1 参数非法；-2 状态机初始化失败；-3 httpd 启动失败 */
int airplay_engine_start(const airplay_engine_params_t *params);

/* 全通道 teardown+端口释放（幂等） */
void airplay_engine_stop(void);

int airplay_engine_is_running(void);

#ifdef __cplusplus
}
#endif
#endif /* EASEBEAM_AIRPLAY_RTSP_GLUE_H */
