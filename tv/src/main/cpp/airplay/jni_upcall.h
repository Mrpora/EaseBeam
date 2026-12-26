/*
 * M6 T-D5 JNI 上抛面（C 回调 → Kotlin JniAirPlayEngine）。
 *
 * 职责：把 vendored raop_callbacks_t 的回调载荷转成 §2.2 上行 12 回调上抛。
 *   - 高频包（video/audio packet）：直通 JNI 线程（不 marshal 主线程，§2.2 线程模型
 *     红线，v1.5 勘误 B-2 ②席——严格执行），Kotlin 侧入无锁队列由解码线程派发
 *     （管线 W6-E 消费口径）；
 *   - 事件类回调：C 侧只做直调（进入 Kotlin object 方法），主线程 marshal 在
 *     JniAirPlayEngine 内（主 Handler），消费面所见=主线程回调；
 *   - 停机在途处置（①席挂账）：airplay_jni_set_active(0) 后所有上抛静默丢弃
 *     （不缓存不重放），与 FakeAirPlayEngine「stop 后 emit 不投递」同语义。
 *
 * 线程纪律（红线）：本头文件各函数都在 vendored 回调线程上执行——只做载荷
 * 复制进 JNI byte[]（数据通路本身，非「重对象」），禁解码/禁大分配。
 * 客户端提供的字符串（设备名/DMAP 文本）一律以 UTF-8 byte[] 过界
 * （4 字节序（emoji 等星表面）NewStringUTF 不安全，Kotlin 侧解码）。
 */
#ifndef EASEBEAM_AIRPLAY_JNI_UPCALL_H
#define EASEBEAM_AIRPLAY_JNI_UPCALL_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/* 上抛门（挂账④：stop 后在途事件丢弃）。start 成功置 1，stop 入口置 0。 */
void airplay_jni_set_active(int active);

/* ---- 高频包：直通 JNI 线程 ---- */
/* type=§2.2 包类型（实况恒 0——type1/2 被 vendored 内部消费，见 stream.h 对照表）；
 * pts=ntp_time_local（本机钟线，R7 同步直接可用——对照表披露）。 */
void airplay_jni_on_video_packet(int type, const unsigned char *data, int len,
                                 uint64_t pts_ntp_local);
/* ct=RAOP codec id——**vendored 运行时真值域**（控制者①席 C-1 裁决，E-3 fix 收编）：
 * 0=PCM/L16（罕见，端序随 A9 核对）、2=ALAC、8=AAC-ELD、其余未知（Kotlin 侧丢弃计数）。
 * 勘误：原注记 0=PCM 1=ALAC 2=AAC-LC 3=AAC-ELD 系与 TXT cn 声明域（RAOP_CN="0,1,2,3"）
 * 混同，作废——真值域证据=vendored 活体分支 raop_rtp.c:596（ct==8 ELD）/:612（ct==2
 * ALAC 丢 44B 格式包）+上游 UxPlay 对真 iPhone 正常工作。声明域（cn）与运行时域（ct）
 * 两域分离，禁再混同。Kotlin 侧映射单点=RaopCodec.fromCt。 */
void airplay_jni_on_audio_packet(int ct, const unsigned char *data, int len,
                                 uint32_t rtp_ts);

/* ---- 事件类：Kotlin 内 marshal 主线程 ---- */
/* peer_addr=对端 IP 文本（UTF-8/ASCII；conn_init accept 面捕获——patch 0005 通道，
 * M8 P-C「连接中 addr=对端 IP」）。空串/NULL=兼容路径（捕获失败/Fake），Kotlin 侧
 * UI 兜底 deviceId（ReceiverSessionEvent.Starting.peerAddr null 同口径）。 */
void airplay_jni_on_session_starting(const unsigned char *name, int name_len,
                                     const unsigned char *device_id, int device_id_len,
                                     const unsigned char *peer_addr, int peer_addr_len,
                                     int stream_type /* 0=MIRRORING 1=AUDIO_ONLY */);
void airplay_jni_on_mirror_stream_ready(void);
void airplay_jni_on_stream_params(float width, float height);
void airplay_jni_on_video_reset(int reset_type);
void airplay_jni_on_flush(int channel /* 0=AUDIO 1=VIDEO */);
void airplay_jni_on_metadata(const unsigned char *title, int title_len,
                             const unsigned char *artist, int artist_len,
                             const unsigned char *album, int album_len,
                             const unsigned char *art, int art_len);
void airplay_jni_on_feedback_timeout(void);
void airplay_jni_on_session_ended(const char *reason);

/* 同步问询（audio_get_format）：主线程 marshal（有界闩，超时回 ""）后取静态应答。
 * 返回 malloc 串（调用方 free）；数值出参不在此改写（vendored 直通=上游同款）。 */
char *airplay_jni_on_audio_format_query(int ct, int spf, uint64_t audio_format);

#ifdef __cplusplus
}
#endif
#endif /* EASEBEAM_AIRPLAY_JNI_UPCALL_H */
