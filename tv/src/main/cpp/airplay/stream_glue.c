/*
 * M6 T-D4 流通道面胶水实现。职责见 stream_glue.h 头注记。
 *
 * 两个自测都是「无 Apple 客户端」口径下的构造包回环（plan T-D4 自测节：
 * 「本地回环脚本（socket 发模拟 128B 包→log 分路正确，type 0/1/2 三例）」+
 * 「NTP 应答例」的 C 侧落地）：
 *   1) airplay_stream_channel_selftest —— 独立 raop_rtp_mirror 对象（与 SETUP
 *      stream type 110 后同构：raop_rtp_mirror_init(会话 aeskey)→init_aes(
 *      streamConnectionID)→start(7100)），真实 TCP 回环灌入构造的 128B 头三类包；
 *      测试密文由第二个 mirror_buffer 实例（同钥同 connID、同调用序）生成——
 *      AES-CTR 对合性 + 状态演化一致性保证 decrypt(encrypt(x))==x，AES 链全在
 *      vendored（mirror_buffer_init_aes 的 SHA-512 派生（①席 M-1 勘误） + crypto.c EVP CTR）。
 *   2) airplay_ntp_clock_selftest —— 独立 raop_ntp 对象（7011 绑定），宿主同进程
 *      临时 UDP 套接字扮演客户端主时钟应答方（UxPlay 消费结构 0xd3）。
 *
 * 隐私红线自守：全部载荷为合成数据（无真实帧）；logcat 只打长度/分路元数据，
 * 不打帧字节；不落盘。
 */
#include "stream_glue.h"

#include <android/log.h>
#include <arpa/inet.h>
#include <netinet/in.h>
#include <pthread.h>
#include <stdatomic.h>
#include <string.h>
#include <stdio.h>
#include <stdlib.h>
#include <stdint.h>
#include <stdbool.h>
#include <sys/socket.h>
#include <sys/types.h>
#include <unistd.h>

#include "logger.h"
#include "raop.h"
#include "raop_ntp.h"
#include "raop_rtp.h"       /* RAOP_AESKEY_LEN */
#include "raop_rtp_mirror.h"
#include "mirror_buffer.h"
#include "stream.h"
#include "byteutils.h"

#define STREAM_LOG_TAG "airplay-stream"
#define SLOGI(...) __android_log_print(ANDROID_LOG_INFO, STREAM_LOG_TAG, __VA_ARGS__)
#define SLOGW(...) __android_log_print(ANDROID_LOG_WARN, STREAM_LOG_TAG, __VA_ARGS__)
#define SLOGE(...) __android_log_print(ANDROID_LOG_ERROR, STREAM_LOG_TAG, __VA_ARGS__)

/* ---- 测试常量（tools/airplay_smoke.py --d4 同源，密钥仅测试合成数据用） ---- */
#define ST_AESKEY "EaseBeamD4Key123"     /* 16B 会话 aeskey（RAOP_AESKEY_LEN） */
#define ST_CONN_ID 0xD4ull               /* streamConnectionID */
#define ST_WIDTH 1280.0f
#define ST_HEIGHT 720.0f
#define ST_TS 0x1122334455667788ull      /* 128B 头 ts（type1/type0 一致=prepend 前提） */
static const unsigned char ST_NAL_START[4] = { 0x00, 0x00, 0x00, 0x01 };

/* ---- 捕获上下文（mirror 线程回调 + logger 捕获共用一把锁） ---- */
#define ST_LOG_LINES 16
#define ST_LOG_LINE_MAX 192
typedef struct stream_selftest_ctx {
    pthread_mutex_t lock;
    /* mirror 回调捕获 */
    int codec_seen;            /* video_codec_t（-1=未回调） */
    int params_seen;
    float param_w, param_h;
    int video_frames;
    int frame1_ok, frame2_ok;
    char frame_fail[192];
    int mirror_running_off;
    int conn_reset_seen;
    /* logger 捕获（DEBUG 行分路证据） */
    char logs[ST_LOG_LINES][ST_LOG_LINE_MAX];
    int log_count;
} stream_selftest_ctx_t;

static void
ctx_log_line(stream_selftest_ctx_t *ctx, int level, const char *msg)
{
    pthread_mutex_lock(&ctx->lock);
    int idx = ctx->log_count < ST_LOG_LINES ? ctx->log_count : ST_LOG_LINES - 1;
    if (ctx->log_count < ST_LOG_LINES) ctx->log_count++;
    snprintf(ctx->logs[idx], ST_LOG_LINE_MAX, "%s", msg ? msg : "");
    pthread_mutex_unlock(&ctx->lock);
    /* logcat 路由（脚本观察面）：vendored 行带 vendored-debug: 前缀，同 tag 可 grep */
    int prio = level >= LOGGER_DEBUG ? ANDROID_LOG_DEBUG
             : level >= LOGGER_WARNING ? ANDROID_LOG_WARN : ANDROID_LOG_INFO;
    __android_log_print(prio, STREAM_LOG_TAG, "vendored-debug: %s", msg ? msg : "");
}

static int
ctx_log_contains(stream_selftest_ctx_t *ctx, const char *needle)
{
    pthread_mutex_lock(&ctx->lock);
    int found = 0;
    for (int i = 0; i < ctx->log_count && !found; i++) {
        if (strstr(ctx->logs[i], needle)) found = 1;
    }
    pthread_mutex_unlock(&ctx->lock);
    return found;
}

static void
st_logger_cb(void *cls, int level, const char *msg)
{
    stream_selftest_ctx_t *ctx = cls;
    if (!msg) return;
    ctx_log_line(ctx, level, msg);
}

/* ---- mirror 回调（捕获 + 断言材料采集；出口语义与 rtsp_glue 出口桩同形） ---- */
static void
st_video_process(void *cls, raop_ntp_t *ntp, video_decode_struct *data)
{
    stream_selftest_ctx_t *ctx = cls;
    (void) ntp;
    if (!data || !data->data || data->data_len <= 0) return;
    int start_ok = data->data_len >= 5 &&
                   memcmp(data->data, ST_NAL_START, 4) == 0;
    unsigned char nal_type = start_ok ? (unsigned char) (data->data[4] & 0x1f) : 0;
    /* 出口桩同款分路日志（元数据 only——隐私红线：帧字节不进 log） */
    SLOGI("video frame len=%d nals=%d h265=%d startcode=%d first_nal_type=%u "
          "pts_ntp_remote=%llu pts_ntp_local=%llu",
          data->data_len, data->nal_count, (int) data->is_h265, start_ok,
          (unsigned) nal_type,
          (unsigned long long) data->ntp_time_remote,
          (unsigned long long) data->ntp_time_local);

    pthread_mutex_lock(&ctx->lock);
    if (ctx->video_frames == 0) {
        /* 帧1 = avcC(SPS+PPS, 16B) prepend + 解密 32B。实况布局（hex 实证）：
         * [0:4]SC [4:8]SPS [8:12]SC [12:16]PPS [16:20]SC(=长度前缀就地换起始码)
         * [20]0x65(IDR) [21..]NAL 体 */
        int ok = data->data_len == 48 && data->nal_count == 3 && start_ok &&
                 data->data[4] == 0x67 &&
                 memcmp(data->data + 8, ST_NAL_START, 4) == 0 &&
                 data->data[12] == 0x68 &&
                 memcmp(data->data + 16, ST_NAL_START, 4) == 0 &&
                 data->data[20] == 0x65;
        ctx->frame1_ok = ok;
        if (!ok) {
            char hex[160];
            int n = data->data_len < 26 ? data->data_len : 26;
            int off = 0;
            for (int i = 0; i < n; i++) off += snprintf(hex + off, sizeof(hex) - (size_t) off,
                                                        "%02x ", data->data[i]);
            snprintf(ctx->frame_fail, sizeof(ctx->frame_fail),
                     "frame1 mismatch len=%d nals=%d startcode=%d b4=0x%02x head=%s",
                     data->data_len, data->nal_count, start_ok, data->data[4], hex);
            SLOGW("selftest frame1 hex head: %s", hex);
        }
    } else if (ctx->video_frames == 1) {
        /* 帧2 = 20B 解密（4B 长度前缀换起始码 + 16B 非 IDR NAL），无 prepend */
        int ok = data->data_len == 20 && data->nal_count == 1 && start_ok &&
                 data->data[4] == 0x61;
        ctx->frame2_ok = ok;
        if (!ok) snprintf(ctx->frame_fail, sizeof(ctx->frame_fail),
                          "frame2 mismatch len=%d nals=%d startcode=%d b4=0x%02x",
                          data->data_len, data->nal_count, start_ok, data->data[4]);
    }
    ctx->video_frames++;
    pthread_mutex_unlock(&ctx->lock);
}

static int
st_video_set_codec(void *cls, video_codec_t codec)
{
    stream_selftest_ctx_t *ctx = cls;
    SLOGI("stream codec=%d (0=UNKNOWN 1=H264 2=H265) — type1 分路出口（重建键=params 变化，②席 F1）",
          (int) codec);
    pthread_mutex_lock(&ctx->lock);
    ctx->codec_seen = (int) codec;
    pthread_mutex_unlock(&ctx->lock);
    return 0;
}

static void
st_video_report_size(void *cls, float *width_source, float *height_source,
                     float *width, float *height)
{
    stream_selftest_ctx_t *ctx = cls;
    SLOGI("stream params w=%f h=%f (src %fx%f) — onStreamParams 语义前置（§2.2/T-E2 MediaFormat）",
          *width, *height, *width_source, *height_source);
    pthread_mutex_lock(&ctx->lock);
    ctx->params_seen = 1;
    ctx->param_w = *width;
    ctx->param_h = *height;
    pthread_mutex_unlock(&ctx->lock);
}

static void
st_mirror_video_running(void *cls, bool is_running)
{
    stream_selftest_ctx_t *ctx = cls;
    SLOGI("mirror_video_running=%d", (int) is_running);
    if (!is_running) {
        pthread_mutex_lock(&ctx->lock);
        ctx->mirror_running_off = 1;
        pthread_mutex_unlock(&ctx->lock);
    }
}

static void
st_conn_reset(void *cls, int reason)
{
    stream_selftest_ctx_t *ctx = cls;
    pthread_mutex_lock(&ctx->lock);
    ctx->conn_reset_seen = 1;
    pthread_mutex_unlock(&ctx->lock);
    SLOGW("conn_reset reason=%d", reason);
}

/* ---- 包构造助手（vendored 读取语义对齐：payload_size=LE32、ts=LE64、float=native、
 *      NAL 长度前缀=BE32） ---- */
static void
put_le32(unsigned char *p, uint32_t v) { memcpy(p, &v, 4); }

static void
put_le64(unsigned char *p, uint64_t v) { memcpy(p, &v, 8); }

static void
put_f32(unsigned char *p, float v) { memcpy(p, &v, 4); }

static void
put_be32(unsigned char *p, uint32_t v)
{
    p[0] = (unsigned char) (v >> 24);
    p[1] = (unsigned char) (v >> 16);
    p[2] = (unsigned char) (v >> 8);
    p[3] = (unsigned char) v;
}

static void
build_header(unsigned char *h, int payload_size, int ptype, int opt_hi, int opt_lo)
{
    memset(h, 0, 128);
    put_le32(h, (uint32_t) payload_size);   /* byteutils_get_int（LE） */
    h[4] = (unsigned char) ptype;
    h[5] = 0x00;
    h[6] = (unsigned char) opt_hi;
    h[7] = (unsigned char) opt_lo;
    put_le64(h + 8, ST_TS);                 /* byteutils_get_long（LE） */
}

/* type1（avcC SPS+PPS 19B，尺寸字段落 128B 头 float 位） */
static int
build_type1(unsigned char *pkt)
{
    build_header(pkt, 19, 0x01, 0x16, 0x01);
    put_f32(pkt + 16, ST_WIDTH);
    put_f32(pkt + 20, ST_HEIGHT);
    put_f32(pkt + 40, ST_WIDTH);
    put_f32(pkt + 44, ST_HEIGHT);
    put_f32(pkt + 48, ST_WIDTH);
    put_f32(pkt + 52, ST_HEIGHT);
    put_f32(pkt + 56, ST_WIDTH);
    put_f32(pkt + 60, ST_HEIGHT);
    unsigned char *pl = pkt + 128;
    pl[0] = 0x01; pl[1] = 0x64; pl[2] = 0x00; pl[3] = 0x28; pl[4] = 0xff; pl[5] = 0xe1;
    pl[6] = 0x00; pl[7] = 4;                       /* sps_size BE */
    pl[8] = 0x67; pl[9] = 0x42; pl[10] = 0x00; pl[11] = 0x28;  /* SPS 4B */
    pl[12] = 0x01;                                 /* pps count */
    pl[13] = 0x00; pl[14] = 4;                     /* pps_size BE */
    pl[15] = 0x68; pl[16] = 0xce; pl[17] = 0x38; pl[18] = 0x80; /* PPS 4B */
    return 128 + 19;
}

/* 构造 type0 明文：BE32(NAL 长度) + NAL（nal0=首字节 0x65 IDR / 0x61 非 IDR） */
static int
build_plain(unsigned char *plain, int nal_bytes, unsigned char nal0)
{
    put_be32(plain, (uint32_t) nal_bytes);
    plain[4] = nal0;
    for (int i = 5; i < 4 + nal_bytes; i++) plain[i] = (unsigned char) (0x10 + (i & 0x0f));
    return 4 + nal_bytes;
}

static int
tcp_send_all(int fd, const unsigned char *buf, int len)
{
#ifndef MSG_NOSIGNAL
#define MSG_NOSIGNAL 0
#endif
    int off = 0;
    while (off < len) {
        ssize_t n = send(fd, buf + off, (size_t) (len - off), MSG_NOSIGNAL);
        if (n <= 0) return -1;
        off += (int) n;
    }
    return 0;
}

int
airplay_stream_channel_selftest(int hold_seconds)
{
    stream_selftest_ctx_t ctx;
    memset(&ctx, 0, sizeof(ctx));
    ctx.codec_seen = -1;
    pthread_mutex_init(&ctx.lock, NULL);

    logger_t *logger = logger_init();
    if (!logger) {
        SLOGE("selftest: logger_init failed");
        pthread_mutex_destroy(&ctx.lock);
        return -100;
    }
    logger_set_level(logger, LOGGER_DEBUG); /* type2/NTP 分路证据行=DEBUG */
    logger_set_callback(logger, &st_logger_cb, &ctx);

    /* 独立 raop_ntp（mirror 依赖；不 start——纯时间工具面） */
    raop_callbacks_t cbs;
    memset(&cbs, 0, sizeof(cbs));
    timing_protocol_t proto = NTP;
    raop_ntp_t *ntp = raop_ntp_init(logger, &cbs, "127.0.0.1", 4, 0, &proto);
    if (!ntp) {
        SLOGE("selftest: raop_ntp_init failed");
        logger_destroy(logger);
        pthread_mutex_destroy(&ctx.lock);
        return -101;
    }

    /* 与 SETUP 后同构的 mirror 会话对象：会话 aeskey 灌入（D-2 勘误口径的
     * fairplay_decrypt 产物位）→ AES-CTR 上下文（init_aes 按 connID 派生） */
    raop_callbacks_t mcbs = cbs;
    mcbs.cls = &ctx;
    mcbs.video_process = &st_video_process;
    mcbs.video_set_codec = &st_video_set_codec;
    mcbs.video_report_size = &st_video_report_size;
    mcbs.mirror_video_running = &st_mirror_video_running;
    mcbs.conn_reset = &st_conn_reset;
    const unsigned char aeskey[RAOP_AESKEY_LEN] = ST_AESKEY;
    raop_rtp_mirror_t *mirror = raop_rtp_mirror_init(logger, &mcbs, ntp,
                                                     "127.0.0.1", 4, aeskey);
    if (!mirror) {
        SLOGE("selftest: raop_rtp_mirror_init failed");
        raop_ntp_destroy(ntp);
        logger_destroy(logger);
        pthread_mutex_destroy(&ctx.lock);
        return -1;
    }
    uint64_t conn_id = ST_CONN_ID;
    raop_rtp_mirror_init_aes(mirror, &conn_id);

    /* 测试密文生成器：同钥同 connID 的第二个 mirror_buffer（对合+状态演化一致） */
    mirror_buffer_t *enc = mirror_buffer_init(logger, aeskey);
    if (!enc) {
        SLOGE("selftest: mirror_buffer_init failed");
        raop_rtp_mirror_destroy(mirror);
        raop_ntp_destroy(ntp);
        logger_destroy(logger);
        pthread_mutex_destroy(&ctx.lock);
        return -102;
    }
    mirror_buffer_init_aes(enc, &conn_id);

    /* 包组装：type2 心跳（0 载荷）→ type1 avcC（未加密）→ type0 解密帧×2 */
    unsigned char pkt2[128], pkt1[128 + 19], pkt3[128 + 32], pkt4[128 + 20];
    int len2 = 128;
    build_header(pkt2, 0, 0x02, 0x1e, 0x00);
    int len1 = build_type1(pkt1);

    unsigned char plain1[32], plain2[20], cipher1[32], cipher2[20];
    int plen1 = build_plain(plain1, 28, 0x65);   /* 32B：IDR NAL */
    int plen2 = build_plain(plain2, 16, 0x61);   /* 20B：非对齐（og 尾块路径） */
    build_header(pkt3, plen1, 0x00, 0x00, 0x00);
    build_header(pkt4, plen2, 0x00, 0x00, 0x00);
    /* mirror_buffer_decrypt 入参被就地改写——喂副本，收密文 */
    mirror_buffer_decrypt(enc, plain1, cipher1, plen1);
    mirror_buffer_decrypt(enc, plain2, cipher2, plen2);
    memcpy(pkt3 + 128, cipher1, (size_t) plen1);
    memcpy(pkt4 + 128, cipher2, (size_t) plen2);

    unsigned short lport = 7100;
    raop_rtp_mirror_start(mirror, &lport, 0);
    int rc = 0;
    SLOGI("mirror-hold listening 7100 hold=%ds (connID=%llu aeskey=%s)",
          hold_seconds, (unsigned long long) ST_CONN_ID, ST_AESKEY);

    if (hold_seconds > 0) {
        /* 保持窗模式（宿主脚本 --d4 外部灌包观察）：start 无返回值（上游 void，
         * lport 不回写）——探测连接验证监听在场后只保证建立/收尾干净 */
        int pfd = socket(AF_INET, SOCK_STREAM, 0);
        struct sockaddr_in pa;
        memset(&pa, 0, sizeof(pa));
        pa.sin_family = AF_INET;
        pa.sin_port = htons(7100);
        pa.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
        int probe = pfd >= 0 ? connect(pfd, (struct sockaddr *) &pa, sizeof(pa)) : -1;
        if (pfd >= 0) close(pfd);
        if (probe < 0) {
            SLOGE("selftest: mirror not listening on 7100 (start failed)");
            rc = -2;
        }
        for (int i = 0; i < hold_seconds && rc == 0; i++) sleep(1);
    } else {
        int cfd = socket(AF_INET, SOCK_STREAM, 0);
        if (cfd < 0) {
            rc = -3;
        } else {
            struct sockaddr_in sa;
            memset(&sa, 0, sizeof(sa));
            sa.sin_family = AF_INET;
            sa.sin_port = htons(7100);
            sa.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
            /* connect 失败=镜像 start 失败的同义（上游 start 无返回值） */
            if (connect(cfd, (struct sockaddr *) &sa, sizeof(sa)) < 0) {
                SLOGE("selftest: mirror not listening / connect 7100 failed");
                rc = -3;
            } else if (tcp_send_all(cfd, pkt2, len2) < 0 ||
                       tcp_send_all(cfd, pkt1, len1) < 0 ||
                       tcp_send_all(cfd, pkt3, 128 + plen1) < 0 ||
                       tcp_send_all(cfd, pkt4, 128 + plen2) < 0) {
                SLOGE("selftest: send failed");
                rc = -3;
            } else {
                /* 4 包 × select 5ms 轮 ≈ 富余等待 */
                for (int i = 0; i < 60; i++) {
                    struct timespec ts = { 0, 20 * 1000 * 1000 };
                    nanosleep(&ts, NULL);
                    pthread_mutex_lock(&ctx.lock);
                    int done = ctx.video_frames >= 2;
                    pthread_mutex_unlock(&ctx.lock);
                    if (done) break;
                }
                shutdown(cfd, SHUT_WR);
            }
            close(cfd);
        }
    }

    raop_rtp_mirror_stop(mirror);   /* 线程收尾 → mirror_video_running(false) */
    raop_rtp_mirror_destroy(mirror);
    mirror_buffer_destroy(enc);
    raop_ntp_destroy(ntp);

    if (rc == 0 && hold_seconds <= 0) {
        pthread_mutex_lock(&ctx.lock);
        int frames = ctx.video_frames;
        int f1 = ctx.frame1_ok, f2 = ctx.frame2_ok;
        int codec = ctx.codec_seen, params = ctx.params_seen;
        float w = ctx.param_w, h = ctx.param_h;
        int run_off = ctx.mirror_running_off;
        char fail[192];
        snprintf(fail, sizeof(fail), "%s", ctx.frame_fail);
        pthread_mutex_unlock(&ctx.lock);

        if (frames != 2)                 { SLOGE("selftest FAIL: video_frames=%d (expect 2)", frames); rc = -4; }
        else if (!f1 || !f2)             { SLOGE("selftest FAIL: %s", fail[0] ? fail : "frame assert"); rc = -5; }
        else if (codec != VIDEO_CODEC_H264) { SLOGE("selftest FAIL: codec=%d (expect H264=1)", codec); rc = -6; }
        else if (!params || w != ST_WIDTH || h != ST_HEIGHT) {
            SLOGE("selftest FAIL: params=%d %fx%f", params, w, h); rc = -7;
        } else if (!ctx_log_contains(&ctx, "old-protocol once-per-second")) {
            SLOGE("selftest FAIL: type2 heartbeat debug line missing"); rc = -8;
        } else if (!run_off) {
            SLOGE("selftest FAIL: mirror_video_running(false) missing"); rc = -9;
        } else {
            SLOGI("mirror stream channel selftest PASS: type2 分路 + type1 avcC/params/codec + "
                  "type0 AES-CTR 解密×2（prepend+对齐/尾块路径）+ 线程收尾");
        }
    }
    logger_destroy(logger);
    pthread_mutex_destroy(&ctx.lock);
    return rc;
}

/* ==================== NTP 主时钟应答自测 ==================== */

#define NTP_CLOCK_DELTA_NS 5000000000ull   /* 客户端人工钟偏 +5s */
#define NTP_REQ_LEN 32
#define NTP_RESP_LEN 32

typedef struct ntp_responder_ctx {
    int fd;                  /* 临时 UDP 套接字（客户端应答方端点） */
    _Atomic int stop;
    _Atomic int exchanges;
    uint16_t port;
} ntp_responder_ctx_t;

static void *
ntp_responder_thread(void *arg)
{
    ntp_responder_ctx_t *ctx = arg;
    unsigned char req[NTP_REQ_LEN], resp[NTP_RESP_LEN];
    struct sockaddr_storage from;
    socklen_t fromlen;
    while (!atomic_load(&ctx->stop)) {
        fromlen = sizeof(from);
        ssize_t n = recvfrom(ctx->fd, req, sizeof(req), 0,
                             (struct sockaddr *) &from, &fromlen);
        if (n < (ssize_t) NTP_REQ_LEN) continue;      /* 超时/短包 */
        /* UxPlay 请求：[0]=0x80 [1]=0xd2，[24:32]=发送时刻 NTP ts */
        uint64_t t0 = byteutils_get_ntp_timestamp(req, 24);
        memset(resp, 0, sizeof(resp));
        resp[0] = 0x80;
        resp[1] = 0xd3;                               /* 应答 type */
        resp[2] = 0x00;
        resp[3] = 0x07;
        byteutils_put_ntp_timestamp(resp, 8, t0);     /* t0 回显 */
        byteutils_put_ntp_timestamp(resp, 16,
                                    raop_ntp_get_local_time() + NTP_CLOCK_DELTA_NS); /* t1 */
        byteutils_put_ntp_timestamp(resp, 24,
                                    raop_ntp_get_local_time() + NTP_CLOCK_DELTA_NS); /* t2 */
        sendto(ctx->fd, resp, NTP_RESP_LEN, 0, (struct sockaddr *) &from, fromlen);
        atomic_fetch_add(&ctx->exchanges, 1);
    }
    return NULL;
}

int
airplay_ntp_clock_selftest(void)
{
    stream_selftest_ctx_t ctx;
    memset(&ctx, 0, sizeof(ctx));
    pthread_mutex_init(&ctx.lock, NULL);
    logger_t *logger = logger_init();
    if (!logger) {
        pthread_mutex_destroy(&ctx.lock);
        return -200;
    }
    logger_set_level(logger, LOGGER_DEBUG);
    logger_set_callback(logger, &st_logger_cb, &ctx);

    /* 客户端应答方：临时 UDP 端口（非端口组——测试端点，披露见 .h） */
    int rfd = socket(AF_INET, SOCK_DGRAM, 0);
    if (rfd < 0) {
        logger_destroy(logger);
        pthread_mutex_destroy(&ctx.lock);
        return -201;
    }
    struct sockaddr_in ra;
    memset(&ra, 0, sizeof(ra));
    ra.sin_family = AF_INET;
    ra.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    ra.sin_port = 0;
    if (bind(rfd, (struct sockaddr *) &ra, sizeof(ra)) < 0) {
        close(rfd);
        logger_destroy(logger);
        pthread_mutex_destroy(&ctx.lock);
        return -202;
    }
    struct sockaddr_in got;
    socklen_t gotlen = sizeof(got);
    getsockname(rfd, (struct sockaddr *) &got, &gotlen);
    uint16_t rport = ntohs(got.sin_port);

    struct timeval tv;
    tv.tv_sec = 1;
    tv.tv_usec = 0;
    setsockopt(rfd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));

    ntp_responder_ctx_t rctx;
    memset(&rctx, 0, sizeof(rctx));
    rctx.fd = rfd;
    pthread_t tid;
    int thread_ok = pthread_create(&tid, NULL, &ntp_responder_thread, &rctx) == 0;
    if (!thread_ok) {
        close(rfd);
        logger_destroy(logger);
        pthread_mutex_destroy(&ctx.lock);
        return -203;
    }

    /* vendored raop_ntp：7011 绑定（端口组内），轮询客户端应答方（UxPlay 纯客户端语义） */
    raop_callbacks_t cbs;
    memset(&cbs, 0, sizeof(cbs));
    timing_protocol_t proto = NTP;
    raop_ntp_t *ntp = raop_ntp_init(logger, &cbs, "127.0.0.1", 4, rport, &proto);
    if (!ntp) {
        atomic_store(&rctx.stop, 1);
        pthread_join(tid, NULL);
        close(rfd);
        logger_destroy(logger);
        pthread_mutex_destroy(&ctx.lock);
        return -204;
    }
    unsigned short timing_lport = 7011;
    raop_ntp_start(ntp, &timing_lport);
    SLOGI("ntp-hold timing socket UDP 7011, polling client responder @%u", (unsigned) rport);

    /* 轮询周期 3s——7s 内至少两次交换 */
    for (int i = 0; i < 70 && atomic_load(&rctx.exchanges) < 2; i++) {
        struct timespec ts = { 0, 100 * 1000 * 1000 };
        nanosleep(&ts, NULL);
    }

    int rc = 0;
    int exchanges = atomic_load(&rctx.exchanges);
    /* 消费证明：客户钟（local+5s）经 convert_remote_time 拉回本机钟线 */
    uint64_t now_local = raop_ntp_get_local_time();
    uint64_t converted = raop_ntp_convert_remote_time(ntp, now_local + NTP_CLOCK_DELTA_NS);
    uint64_t remote_now = raop_ntp_get_remote_time(ntp);
    int64_t diff = (int64_t) (converted - now_local);
    if (diff < 0) diff = -diff;

    if (exchanges < 1)            { SLOGE("ntp selftest FAIL: exchanges=%d", exchanges); rc = -205; }
    else if (converted == 0)      { SLOGE("ntp selftest FAIL: client_time_received=false"); rc = -206; }
    else if (remote_now == 0)     { SLOGE("ntp selftest FAIL: get_remote_time=0"); rc = -207; }
    else if (diff > 1000000000ll) { SLOGE("ntp selftest FAIL: offset residual %lld ns", (long long) diff); rc = -208; }
    else if (!ctx_log_contains(&ctx, "raop_ntp receive time")) {
        SLOGE("ntp selftest FAIL: receive debug line missing"); rc = -209;
    } else {
        SLOGI("ntp clock selftest PASS: exchanges=%d offset residual=%lldns "
              "(sync_offset≈+5s consumed, convert_remote_time on local timeline)",
              exchanges, (long long) diff);
    }

    raop_ntp_stop(ntp);
    raop_ntp_destroy(ntp);
    atomic_store(&rctx.stop, 1);
    pthread_join(tid, NULL);
    close(rfd);
    logger_destroy(logger);
    pthread_mutex_destroy(&ctx.lock);
    return rc;
}
