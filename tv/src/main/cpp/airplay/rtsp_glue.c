/*
 * M6 T-D1 RTSP 端点组胶水实现。见 rtsp_glue.h 职责注记。
 *
 * T-D5 状态：上行回调=真 JNI 上抛（jni_upcall.h；高频包直通/事件类 Kotlin 主线程
 * marshal/停机在途丢弃）；§2.2 上行 12 回调 ← vendored raop_callbacks_t 映射对照表
 * 见文件尾「T-D5 映射对照表」注释块。
 */
#include "rtsp_glue.h"
#include "airplay_config.h"
#include "jni_upcall.h"

#include <android/log.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#include "raop.h"
#include "pairing.h" /* ED25519_KEY_SIZE（T-D2 pk 通道） */
#include "pair_verify_glue.h"
#include "http_endpoints.h" /* T-D3 端点面 TXT 常量单点数据源装配 */
#include "logger.h"
#include "utils.h"
#include "dnssd.h" /* dnssd_set/get_airplay_features（T-D5 features 位面通道） */

#define LOG_TAG "airplay-engine"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static pthread_mutex_t g_engine_lock = PTHREAD_MUTEX_INITIALIZER;
static raop_t *g_raop = NULL;
static dnssd_t *g_dnssd = NULL;

/* ---- /feedback 心跳看门狗（spec §3.5「连缺 15 次→onFeedbackTimeout」）----
 * vendored 1.73.6 只在 raop_handler_feedback 收到心跳时触发 conn_feedback 回调，
 * 服务端无缺漏计时面（-reset 语义的判定器在上游主程序）——判定器落本 glue：
 * 每秒巡检，单连接内静默 >15s（≈1s 节奏连缺 15 次）→ 单次上抛
 * onFeedbackTimeout（会话终结判定归 Kotlin W6-E，本层不拆连接）。 */
#define FEEDBACK_TIMEOUT_MS 15000
#define FEEDBACK_TICK_MS 1000

/* ---- 会话状态（单槽 D-AP4；conn_init..conn_destroy 生命周期） ---- */
#define SESS_NAME_MAX 192
#define SESS_DEVICE_ID_MAX 64
#define SESS_MD_MAX 1024
/* 对端 IP 文本上限：utils_ipaddress_to_string 最长形态=IPv6 八组十六进制 39 字符
 * （zone_id=0 不附 %zone 后缀）+NUL；64 富余。 */
#define SESS_PEER_ADDR_MAX 64

typedef struct engine_session {
    pthread_mutex_t lock;
    int active;                 /* conn_init..conn_destroy */
    int have_client;            /* report_client_request 已到（SETUP 内，身份已知） */
    unsigned char client_name[SESS_NAME_MAX];
    int client_name_len;
    unsigned char client_device_id[SESS_DEVICE_ID_MAX];
    int client_device_id_len;
    char peer_addr[SESS_PEER_ADDR_MAX]; /* 对端 IP 文本（conn_init accept 面捕获，M8 P-C） */
    int peer_addr_len;
    int starting_emitted;       /* 本连接 onSessionStarting 已解析上抛（恰一次） */
    int conn_reset_reason;      /* 最近 conn_reset reason（0=无；1=镜像 ECONNRESET 2=/play 错误） */
    int feedback_timeout_emitted;
    long long last_feedback_ms; /* CLOCK_MONOTONIC ms */
    /* 元数据/封面缓存（§2.2 onMetadata 单事件载荷组装——vendored 分两个回调送达） */
    unsigned char *md_title;
    int md_title_len;
    unsigned char *md_artist;
    int md_artist_len;
    unsigned char *md_album;
    int md_album_len;
    unsigned char *coverart;
    int coverart_len;
} engine_session_t;

static engine_session_t s_sess = {
    .lock = PTHREAD_MUTEX_INITIALIZER,
    .active = 0,
    .have_client = 0,
    .client_name = {0},
    .client_name_len = 0,
    .client_device_id = {0},
    .client_device_id_len = 0,
    .peer_addr = {0},
    .peer_addr_len = 0,
    .starting_emitted = 0,
    .conn_reset_reason = 0,
    .feedback_timeout_emitted = 0,
    .last_feedback_ms = 0,
    .md_title = NULL,
    .md_title_len = 0,
    .md_artist = NULL,
    .md_artist_len = 0,
    .md_album = NULL,
    .md_album_len = 0,
    .coverart = NULL,
    .coverart_len = 0,
};

static uint64_t s_conn_gen = 0;
/* 严格串行化 Starting 与 Ended 上抛，防止 cb_conn_destroy 先于在途 Starting 发出导致幽灵 CONNECTING 会话。 */
static pthread_mutex_t s_emit_lock = PTHREAD_MUTEX_INITIALIZER;

static pthread_t s_watchdog;
static _Atomic int s_watchdog_stop = 0;
static int s_watchdog_up = 0;

static long long
now_ms(void)
{
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (long long) ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

static void
engine_log_callback(void *cls, int level, const char *msg)
{
    (void) cls;
    if (!msg) return;
    switch (level) {
    case LOGGER_ERR:     LOGE("%s", msg); break;
    case LOGGER_WARNING: LOGW("%s", msg); break;
    default:             LOGI("%s", msg); break;
    }
}

/* ---- DMAP 最小解析（§2.2 onMetadata「DMAP 解析产物」）----
 * 结构对照 vendored uxplay.cpp parse_dmap_header/audio_set_metadata（上游惯例走查）：
 * 顶层 mlit 容器 → 8B 头（4 字符 tag + BE32 长度）条目串；文本项 type 9。
 * 取 minm（歌名）/asar（艺术家）/asal（专辑）三键；其余键（进度等）不解析
 * （M-2 红线：progress payload 禁解析）。字段上限 SESS_MD_MAX（防大分配）。 */
static int
dmap_parse_header(const unsigned char *p, int remaining, char tag[5], int *len)
{
    if (!p || remaining < 8) return -1;
    for (int i = 0; i < 4; i++) {
        unsigned char c = p[i];
        if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z'))) return -1;
        tag[i] = (char) c;
    }
    tag[4] = '\0';
    uint32_t raw_len = ((uint32_t) p[4] << 24) | ((uint32_t) p[5] << 16) |
                       ((uint32_t) p[6] << 8) | (uint32_t) p[7];
    if (raw_len > (uint32_t) (remaining - 8)) return -1;
    *len = (int) raw_len;
    return 0;
}

static unsigned char *
dmap_extract_string(const void *buffer, int buflen, const char *want, int *out_len)
{
    const unsigned char *p = (const unsigned char *) buffer;
    int rem = buflen;
    char tag[5];
    int len = 0;
    if (!p || buflen < 8) return NULL;
    if (dmap_parse_header(p, rem, tag, &len) != 0 || strcmp(tag, "mlit") != 0) {
        return NULL;
    }
    p += 8;
    rem -= 8;
    while (rem >= 8) {
        if (dmap_parse_header(p, rem, tag, &len) != 0) return NULL;
        p += 8;
        rem -= 8;
        if (strcmp(tag, want) == 0 && len > 0 && len <= SESS_MD_MAX) {
            unsigned char *out = (unsigned char *) malloc((size_t) len + 1);
            if (!out) return NULL;
            memcpy(out, p, (size_t) len);
            out[len] = '\0';
            if (out_len) *out_len = len;
            return out;
        }
        p += len;
        rem -= len;
    }
    return NULL;
}

static void
sess_store_text(unsigned char **slot, int *slot_len, const unsigned char *data, int len)
{
    free(*slot);
    *slot = NULL;
    *slot_len = 0;
    if (data && len > 0 && len <= SESS_MD_MAX) {
        unsigned char *copy = (unsigned char *) malloc((size_t) len + 1);
        if (copy) {
            memcpy(copy, data, (size_t) len);
            copy[len] = '\0';
            *slot = copy;
            *slot_len = len;
        }
    }
}

static unsigned char *
sess_dup_text(const unsigned char *slot, int slot_len, int *out_len)
{
    if (!slot || slot_len <= 0) return NULL;
    unsigned char *copy = (unsigned char *) malloc((size_t) slot_len + 1);
    if (!copy) return NULL;
    memcpy(copy, slot, (size_t) slot_len);
    copy[slot_len] = '\0';
    if (out_len) *out_len = slot_len;
    return copy;
}

/* 组装并上抛 onMetadata（锁外发射——JNI 调用不持任何锁）。 */
static void
sess_emit_metadata(void)
{
    unsigned char *t = NULL, *a = NULL, *al = NULL, *art = NULL;
    int tl = 0, aln = 0, all = 0, artl = 0;
    pthread_mutex_lock(&s_sess.lock);
    t = sess_dup_text(s_sess.md_title, s_sess.md_title_len, &tl);
    a = sess_dup_text(s_sess.md_artist, s_sess.md_artist_len, &aln);
    al = sess_dup_text(s_sess.md_album, s_sess.md_album_len, &all);
    art = sess_dup_text(s_sess.coverart, s_sess.coverart_len, &artl);
    pthread_mutex_unlock(&s_sess.lock);
    airplay_jni_on_metadata(t, tl, a, aln, al, all, art, artl);
    free(t);
    free(a);
    free(al);
    free(art);
}

static void
sess_clear_metadata_locked(void)
{
    free(s_sess.md_title);   s_sess.md_title = NULL;   s_sess.md_title_len = 0;
    free(s_sess.md_artist);  s_sess.md_artist = NULL;  s_sess.md_artist_len = 0;
    free(s_sess.md_album);   s_sess.md_album = NULL;    s_sess.md_album_len = 0;
    free(s_sess.coverart);   s_sess.coverart = NULL;    s_sess.coverart_len = 0;
}

/* onSessionStarting 解析（恰一次/连接）：report_client_request 只带身份不带流型
 * （raop_handler_setup 内先于 stream 分派调用），流型由本连接首个方向性回调解析——
 * audio_get_format→AUDIO_ONLY / mirror_video_running(true)|video_set_codec|
 * video_report_size→MIRRORING（镜像 SETUP 110 在 handler 内即 raop_rtp_mirror_start
 * →mirror_video_running(true)，解析仍处「建链协商期」，spec §2.2 时机吻合）。 */
static void
sess_resolve_starting(int stream_type)
{
    unsigned char name[SESS_NAME_MAX];
    unsigned char devid[SESS_DEVICE_ID_MAX];
    char peer[SESS_PEER_ADDR_MAX];
    int name_len = 0, devid_len = 0, peer_len = 0;
    uint64_t my_gen = 0;
    int should_emit = 0;
    pthread_mutex_lock(&s_emit_lock);
    pthread_mutex_lock(&s_sess.lock);
    if (s_sess.active && s_sess.have_client && !s_sess.starting_emitted) {
        s_sess.starting_emitted = 1;
        should_emit = 1;
        my_gen = s_conn_gen;
        name_len = s_sess.client_name_len;
        devid_len = s_sess.client_device_id_len;
        peer_len = s_sess.peer_addr_len;
        memcpy(name, s_sess.client_name, (size_t) name_len);
        memcpy(devid, s_sess.client_device_id, (size_t) devid_len);
        memcpy(peer, s_sess.peer_addr, (size_t) peer_len + 1);
    }
    pthread_mutex_unlock(&s_sess.lock);
    if (should_emit) {
        pthread_mutex_lock(&s_sess.lock);
        int still_valid = s_sess.active && s_conn_gen == my_gen;
        pthread_mutex_unlock(&s_sess.lock);
        if (still_valid) {
            airplay_jni_on_session_starting(name, name_len, devid, devid_len,
                                           (const unsigned char *) peer, peer_len,
                                           stream_type);
        }
    }
    pthread_mutex_unlock(&s_emit_lock);
}

/* ==================== 上行回调（vendored → JNI 上抛） ==================== */
/* 高频包直通（不 marshal 主线程，禁解码/禁重对象——载荷 byte[] 复制即数据通路）；
 * 事件类进 Kotlin 后由 JniAirPlayEngine 主 Handler marshal。 */

static void
cb_audio_process(void *cls, raop_ntp_t *ntp, audio_decode_struct *data)
{
    (void) cls; (void) ntp;
    if (!data || !data->data || data->data_len <= 0) return;
    LOGI("[airplay-stream] audio frame ct=%u len=%d rtp=%u seq=%u sync=%d pts_ntp_remote=%llu",
         (unsigned) data->ct, data->data_len, (unsigned) data->rtp_time,
         (unsigned) data->seqnum, data->sync_status,
         (unsigned long long) data->ntp_time_remote);
    /* pts=ntp_time_local（本机钟线——R7 同步直接可用，对照表披露） */
    airplay_jni_on_audio_packet((int) data->ct, data->data, data->data_len,
                                data->rtp_time);
}

static void
cb_video_process(void *cls, raop_ntp_t *ntp, video_decode_struct *data)
{
    (void) cls; (void) ntp;
    if (!data || !data->data || data->data_len <= 0) return;
    static const unsigned char start_code[4] = { 0x00, 0x00, 0x00, 0x01 };
    int start_ok = data->data_len >= 5 && memcmp(data->data, start_code, 4) == 0;
    unsigned char nal_type = start_ok ? (unsigned char) (data->data[4] & 0x1f) : 0;
    LOGI("[airplay-stream] video frame len=%d nals=%d h265=%d startcode=%d first_nal_type=%u "
         "pts_ntp_remote=%llu pts_ntp_local=%llu",
         data->data_len, data->nal_count, (int) data->is_h265, start_ok,
         (unsigned) nal_type,
         (unsigned long long) data->ntp_time_remote,
         (unsigned long long) data->ntp_time_local);
    /* §2.2 type 契约对照（挂账⑦终裁）：出此处者恒 type 0——type1 avcC 被 vendored
     * 缓存并 prepend 进 type0 帧（SPS/PPS in-band Annex-B 随帧到 Kotlin），
     * type2 心跳 vendored 内部全消费。type 恒 0，pts=ntp_time_local。 */
    airplay_jni_on_video_packet(0, data->data, data->data_len, data->ntp_time_local);
}

static void
cb_conn_reset(void *cls, int reason)
{
    (void) cls;
    LOGI("conn_reset reason=%d", reason);
    pthread_mutex_lock(&s_sess.lock);
    s_sess.conn_reset_reason = reason;
    pthread_mutex_unlock(&s_sess.lock);
    /* §3.5：TCP 断链与 /feedback 缺漏同收敛到 onSessionEnded——Ended 恰一次在
     * conn_destroy 发射（连接关闭单点），此处只记录 reason 供 Ended 载荷。 */
}

static void
cb_video_reset(void *cls, reset_type_t reset_type)
{
    (void) cls;
    LOGI("video_reset type=%d", (int) reset_type);
    airplay_jni_on_video_reset((int) reset_type);
}

static void
cb_conn_teardown(void *cls, bool *teardown_96, bool *teardown_110)
{
    (void) cls;
    /* vendored 1.73.6 实况：conn_teardown 回调在 lib 内零调用点（1.73 线随 HLS/AirPlay2
     * 裁剪成死面）——teardown 终结统一走 conn_destroy。保留日志留痕（对照表披露）。 */
    LOGI("conn_teardown 96=%d 110=%d (vendored dead callback, no invocation site)",
         (int) *teardown_96, (int) *teardown_110);
}

/* conn_init（patch 0005 签名）：accept 面对端地址捕获（M8 P-C——连接中 addr=对端 IP
 * 数据源单点）。remote=原始地址字节（4/16B；v4-mapped IPv6 已被 netutils_get_address
 * 归一为 IPv4），zone_id 不透传（本补丁最小签名，v6 link-local 落标准十六进制形）；
 * 文本化沿 vendored conn_init 上游日志同款 utils_ipaddress_to_string。解析失败=空串
 * （Starting 载荷空→JNI null→UI 兜底 deviceId，B-1 兼容路径）。 */
static void
cb_conn_init(void *cls, const unsigned char *remote, int remotelen)
{
    (void) cls;
    char peer[SESS_PEER_ADDR_MAX];
    int peer_len = 0;
    if (remote && (remotelen == 4 || remotelen == 16)) {
        utils_ipaddress_to_string(remotelen, remote, 0, peer, (int) sizeof(peer));
        peer_len = (int) strlen(peer);
        if (peer_len < 0 || peer_len >= SESS_PEER_ADDR_MAX) {
            peer_len = 0;
            peer[0] = '\0';
        }
    } else {
        peer[0] = '\0';
    }
    LOGI("conn_init peer=%s", peer_len > 0 ? peer : "(unresolved)");
    pthread_mutex_lock(&s_sess.lock);
    s_conn_gen++;
    s_sess.active = 1;
    s_sess.have_client = 0;
    s_sess.client_name_len = 0;
    s_sess.client_device_id_len = 0;
    s_sess.peer_addr_len = peer_len;
    memcpy(s_sess.peer_addr, peer, (size_t) peer_len + 1);
    s_sess.starting_emitted = 0;
    s_sess.conn_reset_reason = 0;
    s_sess.feedback_timeout_emitted = 0;
    s_sess.last_feedback_ms = now_ms();
    sess_clear_metadata_locked();
    pthread_mutex_unlock(&s_sess.lock);
}

static void
cb_conn_destroy(void *cls)
{
    (void) cls;
    LOGI("conn_destroy");
    int reason = 0;
    pthread_mutex_lock(&s_emit_lock);
    pthread_mutex_lock(&s_sess.lock);
    s_sess.active = 0;
    reason = s_sess.conn_reset_reason;
    s_sess.have_client = 0;
    s_sess.peer_addr_len = 0;
    s_sess.peer_addr[0] = '\0';
    s_sess.starting_emitted = 0;
    s_sess.feedback_timeout_emitted = 0;
    sess_clear_metadata_locked();
    pthread_mutex_unlock(&s_sess.lock);
    /* Ended 恰一次/连接（§3.5 断链同路径收敛）；在 s_emit_lock 内确保绝不早于 Starting 发出 */
    if (reason != 0) {
        char buf[48];
        snprintf(buf, sizeof(buf), "连接重置(%d)", reason);
        airplay_jni_on_session_ended(buf);
    } else {
        airplay_jni_on_session_ended("客户端断开");
    }
    pthread_mutex_unlock(&s_emit_lock);
}

static double
cb_audio_set_client_volume(void *cls)
{
    (void) cls;
    return 0.0;
}

static void
cb_audio_flush(void *cls)
{
    (void) cls;
    LOGI("audio_flush");
    airplay_jni_on_flush(0); /* I-终1 AUDIO 分路 */
}

static void
cb_video_flush(void *cls)
{
    (void) cls;
    LOGI("video_flush");
    airplay_jni_on_flush(1); /* I-终1 VIDEO 分路 */
}

static void
cb_video_pause(void *cls)
{ (void)cls; LOGI("video_pause"); }

static void
cb_video_resume(void *cls)
{ (void)cls; LOGI("video_resume"); }

static void
cb_conn_feedback(void *cls)
{
    (void) cls;
    pthread_mutex_lock(&s_sess.lock);
    s_sess.last_feedback_ms = now_ms();
    pthread_mutex_unlock(&s_sess.lock);
}

static void
cb_audio_set_metadata(void *cls, const void *buffer, int buflen)
{
    (void) cls;
    LOGI("audio_set_metadata len=%d", buflen);
    pthread_mutex_lock(&s_sess.lock);
    int tl = 0, aln = 0, all = 0;
    unsigned char *t = dmap_extract_string(buffer, buflen, "minm", &tl);
    unsigned char *a = dmap_extract_string(buffer, buflen, "asar", &aln);
    unsigned char *al = dmap_extract_string(buffer, buflen, "asal", &all);
    if (t) sess_store_text(&s_sess.md_title, &s_sess.md_title_len, t, tl);
    if (a) sess_store_text(&s_sess.md_artist, &s_sess.md_artist_len, a, aln);
    if (al) sess_store_text(&s_sess.md_album, &s_sess.md_album_len, al, all);
    free(t);
    free(a);
    free(al);
    pthread_mutex_unlock(&s_sess.lock);
    sess_emit_metadata();
}

static void
cb_audio_set_coverart(void *cls, const void *buffer, int buflen)
{
    (void) cls;
    LOGI("audio_set_coverart len=%d", buflen);
    int stored = 0;
    pthread_mutex_lock(&s_sess.lock);
    if (buffer && buflen > 0 && buflen <= 512 * 1024) { /* 封面上限 512KB（防大分配） */
        unsigned char *copy = (unsigned char *) malloc((size_t) buflen);
        if (copy) {
            memcpy(copy, buffer, (size_t) buflen);
            free(s_sess.coverart);
            s_sess.coverart = copy;
            s_sess.coverart_len = buflen;
            stored = 1;
        }
    }
    pthread_mutex_unlock(&s_sess.lock);
    if (stored) {
        /* 封面晚于文本到（AirPlay SET_PARAMETER 序）——重发 onMetadata 携新 art
         * （文本缓存复用），UI 单事件面更新（对照表披露）。 */
        sess_emit_metadata();
    }
}

static void
cb_audio_stop_coverart(void *cls)
{
    (void) cls;
    pthread_mutex_lock(&s_sess.lock);
    free(s_sess.coverart);
    s_sess.coverart = NULL;
    s_sess.coverart_len = 0;
    pthread_mutex_unlock(&s_sess.lock);
}

static void
cb_audio_remote_control_id(void *cls, const char *dacp_id, const char *active_remote_header)
{ (void)cls; LOGI("audio_remote_control_id dacp=%s", dacp_id ? dacp_id : "(null)");
  (void)active_remote_header; } /* DACP 回控不做（§7/§9），仅留痕 */

static void
cb_audio_set_progress(void *cls, uint32_t *start, uint32_t *curr, uint32_t *end)
{ (void)cls; (void)start; (void)curr; (void)end; } /* M-2 红线：progress payload 禁解析 */

static void
cb_audio_get_format(void *cls, unsigned char *ct, unsigned short *spf, bool *usingScreen,
                    bool *isMedia, uint64_t *audioFormat)
{ (void)cls;
  /* 数值出参直通（上游 uxplay.cpp audio_get_format 同款不改写——SETUP 自带值即协商
   * 真值；cn=0,1,2,3 静态全量声明在 TXT，I7）。本连接 Starting 流型在此解析。
   * §2.2「→ 静态应答」通道：上抛 Kotlin 取声明集应答串（主线程 marshal+有界闩），
   * 与 cn 声明一致性核对（声明面校验——数值真值仍 vendored 直通，KDoc 披露）。 */
  LOGI("[airplay-stream] audio format query ct=%u spf=%u screen=%d media=%d fmt=0x%llx "
       "(pass-through, no override)", (unsigned) *ct, (unsigned) *spf,
       (int) *usingScreen, (int) *isMedia, (unsigned long long) *audioFormat);
  sess_resolve_starting(1 /* AUDIO_ONLY */);
  char *answer = airplay_jni_on_audio_format_query((int) *ct, (int) *spf,
                                                   (unsigned long long) *audioFormat);
  if (answer) {
      if (strcmp(answer, "0,1,2,3") != 0) {
          LOGW("audio format declared cn=\"%s\" != TXT cn=0,1,2,3 (I7 static full set)", answer);
      } else {
          LOGI("audio format query: declared cn=%s (static, matches TXT)", answer);
      }
      free(answer);
  } else {
      LOGW("audio format query: no Kotlin answer (idle/timeout) — pass-through kept");
  }
}

static void
cb_video_report_size(void *cls, float *width_source, float *height_source,
                     float *width, float *height)
{ (void)cls;
  sess_resolve_starting(0 /* MIRRORING */);
  LOGI("[airplay-stream] stream params w=%f h=%f (src %fx%f) — onStreamParams（fps 恒 30=D-AP9 白名单）",
       *width, *height, *width_source, *height_source);
  airplay_jni_on_stream_params(*width, *height);
}

static void
cb_mirror_video_running(void *cls, bool is_running)
{ (void)cls;
  LOGI("mirror_video_running=%d", (int) is_running);
  if (is_running) {
      sess_resolve_starting(0 /* MIRRORING */);
      airplay_jni_on_mirror_stream_ready(); /* SETUP 完成（110 分派即启动 mirror 接收） */
  }
}

static void
cb_report_client_request(void *cls, char *deviceid, char *model, char *name, bool *admit)
{ (void)cls; *admit = true; /* D-AP7 零认证：一律放行（A10 抢占在 Kotlin 槽协议层） */
  LOGI("report_client_request id=%s model=%s name=%s",
       deviceid ? deviceid : "?", model ? model : "?", name ? name : "?");
  pthread_mutex_lock(&s_sess.lock);
  if (deviceid && strlen(deviceid) < SESS_DEVICE_ID_MAX) {
      s_sess.client_device_id_len = (int) strlen(deviceid);
      memcpy(s_sess.client_device_id, deviceid, strlen(deviceid));
  }
  if (name && strlen(name) < SESS_NAME_MAX) {
      s_sess.client_name_len = (int) strlen(name);
      memcpy(s_sess.client_name, name, strlen(name));
  }
  s_sess.have_client = 1;
  pthread_mutex_unlock(&s_sess.lock);
  /* Starting 不在此发射——流型未知（SETUP stream 分派在回调之后）；由首个方向性
   * 回调解析（sess_resolve_starting）。 */

}

static int
cb_video_set_codec(void *cls, video_codec_t codec)
{ (void)cls;
  sess_resolve_starting(0 /* MIRRORING */);
  /* §2.2 无对应上行行（挂账⑥/⑦终裁）：仅 codec 首定/错配触发（raop_rtp_mirror.c:
   * 711-725）——T-E2 解码器重建以 params 变化为键，不消费本出口；log 留痕。 */
  LOGI("[airplay-stream] stream codec=%d (0=UNKNOWN 1=H264 2=H265)", (int) codec);
  return 0; }

/* ---- /feedback 心跳看门狗线程（spec §3.5 判定器落点，见文件头注记） ---- */
static void *
feedback_watchdog_thread(void *arg)
{
    (void) arg;
    while (!atomic_load(&s_watchdog_stop)) {
        struct timespec ts = { FEEDBACK_TICK_MS / 1000, (FEEDBACK_TICK_MS % 1000) * 1000 * 1000 };
        nanosleep(&ts, NULL);
        if (atomic_load(&s_watchdog_stop)) break;
        int fire = 0;
        pthread_mutex_lock(&s_sess.lock);
        if (s_sess.active && s_sess.have_client && !s_sess.feedback_timeout_emitted &&
            now_ms() - s_sess.last_feedback_ms > FEEDBACK_TIMEOUT_MS) {
            s_sess.feedback_timeout_emitted = 1; /* 单次/连接（终结判定归 Kotlin W6-E） */
            fire = 1;
        }
        pthread_mutex_unlock(&s_sess.lock);
        if (fire) {
            LOGW("feedback silent >%dms — onFeedbackTimeout (UxPlay -reset 语义/spec §3.5)",
                 FEEDBACK_TIMEOUT_MS);
            airplay_jni_on_feedback_timeout();
        }
    }
    return NULL;
}

/* ---- T-D5 features 位面（挂账⑤单点链）----
 * Kotlin AirPlayFeatures 常量（64 位唯一权威）经 start 下传位串
 * "0x<低32>,0x<高32>"（AirPlayTxtRecords.featuresBitmask 同款格式=shim
 * shim_build_features_str 同款），此处逐位经 dnssd_set_airplay_features
 * （vendored dnssd.h 兼容通道，shim 同签名）落 shim 数据面——TXT（ft/features 键）
 * 与 /server-info（features 键）自动跟随（D-3 单点链）。落位后组合值回读断言。 */
static int
apply_features_bitmask(dnssd_t *dnssd, const char *bitmask)
{
    unsigned long low = 0, high = 0;
    if (!dnssd || !bitmask ||
        sscanf(bitmask, "0x%lx,0x%lx", &low, &high) != 2) {
        LOGE("features bitmask invalid: %s", bitmask ? bitmask : "(null)");
        return -1;
    }
    for (int bit = 0; bit < 64; bit++) {
        int val = bit < 32 ? (int) ((low >> bit) & 1ul)
                           : (int) ((high >> (bit - 32)) & 1ul);
        dnssd_set_airplay_features(dnssd, bit, val);
    }
    uint64_t want = ((uint64_t) high << 32) | (uint64_t) low;
    uint64_t got = dnssd_get_airplay_features(dnssd);
    if (got != want) {
        LOGE("features apply mismatch got=0x%08X%08X want=0x%08X%08X",
             (unsigned) (got >> 32), (unsigned) got,
             (unsigned) (want >> 32), (unsigned) want);
        return -1;
    }
    LOGI("features applied 0x%08X%08X (bit27=%u legacy-pairing D-AP7 / bit42=%u "
         "screen-multi-codec D-AP9)",
         (unsigned) (got >> 32), (unsigned) got,
         (unsigned) ((got >> 27) & 1u), (unsigned) ((got >> 42) & 1u));
    return 0;
}

static int
parse_mac_colon(const char *device_id, unsigned char out[6])
{
    /* device_id 形如 "AA:BB:CC:DD:EE:FF"（Kotlin start 归一化保证，冒号 17 字符） */
    if (!device_id || strlen(device_id) != 17) return -1;
    for (int i = 0; i < 6; i++) {
        const char *p = device_id + i * 3;
        char hex[3] = { p[0], p[1], 0 };
        char *end = NULL;
        unsigned long v = strtoul(hex, &end, 16);
        if (end != hex + 2) return -1;
        out[i] = (unsigned char) v;
    }
    return 0;
}

/* ---- T-D5 会话状态复位（start 幂等面：新引擎期=新连接语义） ---- */
static void
session_reset(void)
{
    pthread_mutex_lock(&s_sess.lock);
    s_sess.active = 0;
    s_sess.have_client = 0;
    s_sess.client_name_len = 0;
    s_sess.client_device_id_len = 0;
    s_sess.peer_addr_len = 0;
    s_sess.peer_addr[0] = '\0';
    s_sess.starting_emitted = 0;
    s_sess.conn_reset_reason = 0;
    s_sess.feedback_timeout_emitted = 0;
    s_sess.last_feedback_ms = now_ms();
    sess_clear_metadata_locked();
    pthread_mutex_unlock(&s_sess.lock);
}

int
airplay_engine_start(const airplay_engine_params_t *params)
{
    if (!params || !params->device_name || !params->device_id || !params->keyfile ||
        !params->features_bitmask || strlen(params->keyfile) == 0) {
        return -1;
    }
    unsigned char hw[6];
    if (parse_mac_colon(params->device_id, hw) < 0) {
        return -1;
    }

    /* ---- T-D2 Ed25519 长期身份编排（pair_verify_glue；无共享态，锁外文件 IO） ----
     * 加载/创建 app 沙箱 PEM keyfile（Kotlin 只传路径；与 raop_init2 同文件同钥）。
     * 私钥不出本调用；identity_pk 出 32B 公钥供 pk 通道比对。 */
    unsigned char identity_pk[ED25519_KEY_SIZE];
    int key_created = 0;
    int have_identity = airplay_identity_ensure_ed25519(params->device_id, params->keyfile,
                                                        identity_pk, &key_created) == 0;
    if (!have_identity) {
        LOGE("ed25519 identity ensure failed keyfile=%s", params->keyfile);
    } else if (key_created) {
        LOGI("ed25519 identity key created (first run) keyfile=%s", params->keyfile);
    }

    /* ---- 挂账①（v1.5 勘误 D-1 ②席 F1）收紧：单槽判空与装配全程同一锁内——
     * 并发双 start 败者在此确定性返回 -1；stop-during-start 阻塞到装配完成后
     * 必然执行 teardown（消除原「判空锁内/置值末尾锁内」分离的 no-op 竞窗）。 ---- */
    pthread_mutex_lock(&g_engine_lock);
    if (g_raop) {
        pthread_mutex_unlock(&g_engine_lock);
        return -1; /* 单槽：已在运行（D-AP4 抢占在 Kotlin 层先 teardown） */
    }

    raop_callbacks_t cbs;
    memset(&cbs, 0, sizeof(cbs));
    cbs.cls = NULL;
    cbs.audio_process = &cb_audio_process;
    cbs.video_process = &cb_video_process;
    cbs.conn_reset = &cb_conn_reset;
    cbs.video_reset = &cb_video_reset;
    cbs.conn_teardown = &cb_conn_teardown;
    cbs.conn_init = &cb_conn_init;
    cbs.conn_destroy = &cb_conn_destroy;
    cbs.audio_flush = &cb_audio_flush;
    cbs.audio_set_client_volume = &cb_audio_set_client_volume;
    cbs.video_flush = &cb_video_flush;
    cbs.video_pause = &cb_video_pause;
    cbs.video_resume = &cb_video_resume;
    cbs.conn_feedback = &cb_conn_feedback;
    cbs.audio_set_metadata = &cb_audio_set_metadata;
    cbs.audio_set_coverart = &cb_audio_set_coverart;
    cbs.audio_stop_coverart_rendering = &cb_audio_stop_coverart;
    cbs.audio_remote_control_id = &cb_audio_remote_control_id;
    cbs.audio_set_progress = &cb_audio_set_progress;
    cbs.audio_get_format = &cb_audio_get_format;
    cbs.video_report_size = &cb_video_report_size;
    cbs.mirror_video_running = &cb_mirror_video_running;
    cbs.report_client_request = &cb_report_client_request;
    cbs.video_set_codec = &cb_video_set_codec;

    raop_t *raop = raop_init(&cbs);
    if (!raop) {
        LOGE("raop_init failed");
        pthread_mutex_unlock(&g_engine_lock);
        return -2;
    }
    raop_set_log_level(raop, LOGGER_INFO);
    raop_set_log_callback(raop, &engine_log_callback, NULL);

    /* nohold=1：UxPlay 默认（NOHOLD，第三连接进来断旧连接）——跨协议抢占语义在
     * Kotlin 槽协议层（D-AP4），C 侧沿上游默认 */
    if (raop_init2(raop, 1, params->device_id, params->keyfile) < 0) {
        LOGE("raop_init2 failed");
        raop_destroy(raop);
        pthread_mutex_unlock(&g_engine_lock);
        return -2;
    }

    int dnssd_error = 0;
    dnssd_t *dnssd = dnssd_init(params->device_name, (int) strlen(params->device_name),
                                (const char *) hw, 6, &dnssd_error, 0);
    if (!dnssd) {
        LOGE("dnssd shim init failed error=%d", dnssd_error);
        raop_destroy(raop);
        pthread_mutex_unlock(&g_engine_lock);
        return -2;
    }

    raop_set_dnssd(raop, dnssd);

    /* ---- T-D5 features 位面（挂账⑤）：Kotlin 常量单点下传→shim 逐位落位。
     * 必须先于 register（shim_build_txt 在 register 时读 features1/2 打包 TXT），
     * /server-info 走 dnssd_get_airplay_features 实时读取天然跟随。 ---- */
    if (apply_features_bitmask(dnssd, params->features_bitmask) < 0) {
        LOGE("features bitmask apply failed");
        raop_destroy(raop);
        dnssd_destroy(dnssd);
        pthread_mutex_unlock(&g_engine_lock);
        return -1;
    }

    /* ---- T-D3 端点面数据源装配（TXT 常量单点：deviceid/features/srcvers/vv/
     * model 经 dnssd 数据面 + dnssdint.h/global.h 进 /server-info /stream.xml） ---- */
    airplay_http_endpoints_bind(dnssd);

    /* ---- T-D2 pk 通道（D-1 ②席 I-3 挂账） ----
     * raop_set_dnssd 已按 vendored 语义调 dnssd_set_pk(raop->pk_str)。此处 register
     * 前显式重申落位（shim 持指针，必须引擎期生命周期存储——static 单槽），并核
     * Kotlin 下传参数通道（params->ed25519_pk 与 C 身份钥一致性三态，同 D-2 口径）。 */
    if (have_identity) {
        static char s_pk_hex[2 * ED25519_KEY_SIZE + 1]; /* 引擎单槽（D-AP4），引擎期生命周期 */
        char *hex = utils_hex_to_string(identity_pk, ED25519_KEY_SIZE);
        if (hex) {
            snprintf(s_pk_hex, sizeof(s_pk_hex), "%s", hex);
            free(hex);
        } else {
            s_pk_hex[0] = '\0';
        }
        dnssd_set_pk(dnssd, s_pk_hex);
        if (params->ed25519_pk &&
            memcmp(params->ed25519_pk, identity_pk, ED25519_KEY_SIZE) != 0) {
            char *p_hex = utils_hex_to_string(params->ed25519_pk, ED25519_KEY_SIZE);
            LOGE("pk channel mismatch: params=%s c_keyfile=%s — keep C keyfile (signing truth)",
                 p_hex ? p_hex : "?", s_pk_hex);
            free(p_hex);
        } else {
            LOGI("pk channel ok: %s (%s)", s_pk_hex,
                 params->ed25519_pk ? "params==keyfile" : "params absent, keyfile only");
        }
    }

    /* 端口组（D-AP6 六端口，固定不回退；宣告归 Kotlin，此两调用为 shim no-op 但
     * 会构造 TXT 数据面供 /info 等端点消费——features 位面已随上文落位） */
    unsigned short udp[3] = { params->udp_timing_port, params->udp_control_port,
                              params->udp_data_port };
    unsigned short tcp[2] = { params->mirror_tcp_port, params->rtsp_port };
    raop_set_udp_ports(raop, udp);
    raop_set_tcp_ports(raop, tcp);
    dnssd_register_raop(dnssd, params->rtsp_port);
    dnssd_register_airplay(dnssd, params->rtsp_port);

    unsigned short port = params->rtsp_port;
    if (raop_start_httpd(raop, &port) < 0) {
        LOGE("httpd start failed on port %u", (unsigned) params->rtsp_port);
        airplay_http_endpoints_bind(NULL);
        raop_destroy(raop);
        dnssd_destroy(dnssd);
        pthread_mutex_unlock(&g_engine_lock);
        return -3;
    }

    /* 会话状态复位 + 心跳看门狗（看门狗失败=仅缺超时判定面，非致命，披露降级） */
    session_reset();
    atomic_store(&s_watchdog_stop, 0);
    if (pthread_create(&s_watchdog, NULL, &feedback_watchdog_thread, NULL) == 0) {
        s_watchdog_up = 1;
    } else {
        s_watchdog_up = 0;
        LOGE("feedback watchdog start failed (timeout detection degraded)");
    }

    g_raop = raop;
    g_dnssd = dnssd;
    pthread_mutex_unlock(&g_engine_lock);
    LOGI("engine started rtsp=%u mirror=%u udp=%u/%u/%u", (unsigned) port,
         (unsigned) params->mirror_tcp_port, (unsigned) params->udp_data_port,
         (unsigned) params->udp_control_port, (unsigned) params->udp_timing_port);
    return 0;
}

void
airplay_engine_stop(void)
{
    /* 全程持 g_engine_lock 完成拆卸（所有上行回调均不获取 g_engine_lock，无死锁），
     * 防止并发 double-stop 双重 pthread_join 或 stop-then-start 误杀新引擎与新线程。 */
    pthread_mutex_lock(&g_engine_lock);
    raop_t *raop = g_raop;
    dnssd_t *dnssd = g_dnssd;
    g_raop = NULL;
    g_dnssd = NULL;
    int join_wd = s_watchdog_up;
    pthread_t wd = s_watchdog;
    s_watchdog_up = 0;
    if (join_wd) {
        atomic_store(&s_watchdog_stop, 1);
    }

    if (raop) {
        raop_destroy(raop); /* httpd 停止+活动连接拆除（conn_destroy→Ended 由上抛门丢弃） */
        LOGI("engine stopped");
    }
    airplay_http_endpoints_bind(NULL); /* T-D3 端点面数据源解绑（后于 raop_destroy、先于 dnssd_destroy） */
    if (dnssd) {
        dnssd_destroy(dnssd);
    }
    if (join_wd) {
        pthread_join(wd, NULL);
    }
    session_reset();
    pthread_mutex_unlock(&g_engine_lock);
}

int
airplay_engine_is_running(void)
{
    pthread_mutex_lock(&g_engine_lock);
    raop_t *raop = g_raop;
    int running = raop ? raop_is_running(raop) : 0;
    pthread_mutex_unlock(&g_engine_lock);
    return running;
}

/* =====================================================================
 * T-D5 映射对照表（§2.2 上行 12 回调 ← vendored raop_callbacks_t 实况；
 * 对照依据=lib/ 调用点走查，evidence m6-d5 §2 同表落档）：
 *
 *  onSessionStarting      ← report_client_request（raop_handler_setup 内，身份已知）
 *                           + 流型由首个方向性回调解析（audio_get_format→AUDIO_ONLY /
 *                           mirror_video_running(true)|video_set_codec|
 *                           video_report_size→MIRRORING）；恰一次/连接。
 *                           对端 IP 载荷 ← conn_init（patch 0005 签名扩展，accept 面
 *                           raop_conn_t.remote 透传——M8 P-C，会话槽 peer_addr）。
 *  onMirrorStreamReady    ← mirror_video_running(true)（SETUP 110 分派即启动）。
 *  onVideoPacket(type0)   ← video_process（高频直通；恒 type 0——type1 avcC vendored
 *                           缓存+prepend 进 type0 帧（SPS/PPS in-band，挂账⑦终裁），
 *                           type2 心跳内部全消费（挂账⑥终裁=no-op 无独立事件）。
 *                           pts=ntp_time_local 本机钟线）。
 *  onAudioPacket          ← audio_process（高频直通；ct 原样过界，Kotlin 映射字符串）。
 *  onMetadata             ← audio_set_metadata（DMAP minm/asar/asal 三键）+
 *                           audio_set_coverart（缓存并重发同事件携 art）。
 *  onFeedbackTimeout      ← conn_feedback 静默 >15s（glue 看门狗，单次/连接）。
 *  onSessionEnded         ← conn_destroy（恰一次/连接；conn_reset reason 入载荷）。
 *  onAudioFlush/onVideoFlush ← audio_flush（raop_rtp FLUSH）/video_flush（conn_destroy
 *                           与 FLUSHBUFFERED 路径，raop.c:590）。
 *  onVideoReset           ← video_reset（NOHOLD 接管/RTP 关停等全型 faithful 透传）。
 *  onStreamParams         ← video_report_size（w/h 透传；fps 恒 30=D-AP9 白名单）。
 *  onAudioFormatQuery     ← audio_get_format（数值出参 vendored 直通；应答串=声明面
 *                           校验，主线程 marshal+有界闩）。
 *  [无 §2.2 行] video_set_codec ← type1 avcC（codec 首定/错配触发）——log 留痕，
 *                           T-E2 重建键=params 变化（②席 F1 勘误）。
 *  [无 §2.2 行] video_pause/resume/audio_remote_control_id/audio_set_progress/
 *                           conn_teardown（vendored 死回调零调用点）——log/忽略。
 * ===================================================================== */
