/*
 * M6 JNI 桥。沿革：T-A2 空桥 → T-B3 导出名对齐 → T-D1 冒烟挂钩 → T-D2 身份/pk 通道
 * → T-D4 流通道自测探针 → T-D5 本文件：§2.2 JNI 契约全表落位。
 *
 * T-D5 契约面：
 *   - 下行：nativeStart（config 五参展开+身份 keyfile 路径——六参披露见
 *     JniAirPlayEngine KDoc）/nativeStop/nativeIsRunning；
 *   - 上行：vendored 回调线程 → 本文件 airplay_jni_* 直调 Kotlin object 方法，
 *     高频包直通不 marshal（挂账⑧严格执行），事件类由 Kotlin 主 Handler marshal；
 *     停机在途丢弃（挂账④，s_active 门）。
 *   - 探针处置（D-4 挂账终裁）：nativeProbeSmokeStart/Stop **移除**（冒烟改走真
 *     start/stop——T-D1 挂账承诺的「换真」路径）；nativePairVerifySelftest/
 *     nativeStreamChannelSelftest/nativeNtpClockSelftest **保留为 instrumented
 *     资产**（无 Apple 客端口径的密码学/回环验证面，非 §2.2 契约，工具
 *     tools/airplay_smoke.py --d4 消费，KDoc 同口径披露）。
 * JNI 命名按 airplay spec §1.1：io_easebeam_airplay_JniAirPlayEngine。
 */
#include <jni.h>
#include <android/log.h>
#include <pthread.h>
#include <stdatomic.h>
#include <string.h>
#include <stdlib.h>

#include "airplay_config.h"
#include "pair_verify_glue.h"
#include "probe.h"
#include "rtsp_glue.h"
#include "stream_glue.h" /* instrumented 自测资产（挂账⑥保留裁决） */
#include "jni_upcall.h"

#define BRIDGE_LOG_TAG "airplay-engine"
#define BLOGW(...) __android_log_print(ANDROID_LOG_WARN, BRIDGE_LOG_TAG, __VA_ARGS__)
#define BLOGE(...) __android_log_print(ANDROID_LOG_ERROR, BRIDGE_LOG_TAG, __VA_ARGS__)

/* ---- 桥全局态 ----
 * s_engine_obj：JniAirPlayEngine 单例的 global ref——进程期持有不删除（引擎单例，
 *   一个 ref 的存续即安全；避免 stop 时在途回调 use-after-free——挂账④配套取舍）。
 * s_active：上抛门。0=停机（静默丢弃）；1=运行。
 * s_mids：Kotlin object 的 11 个回调方法 ID（nativeStart 首次触达时缓存；
 *   附着线程直调无需 FindClass）。 */
static JavaVM *s_vm = NULL;
static jobject s_engine_obj = NULL;
static jmethodID s_mids[11];
static _Atomic int s_active = 0;
static pthread_mutex_t s_init_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_mutex_t s_lifecycle_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_key_t s_detach_key;
static int s_detach_key_ready = 0;
static int s_initialized = 0;

static void
bridge_thread_detach(void *marker)
{
    (void) marker;
    if (s_vm) {
        (*s_vm)->DetachCurrentThread(s_vm);
    }
}

/* Kotlin 方法签名（JniAirPlayEngine 内部回调面，名称不混淆——简单签名无 mangling） */
typedef enum {
    MID_VIDEO_PACKET = 0,   /* onNativeVideoPacket(I[BJ)V */
    MID_AUDIO_PACKET,       /* onNativeAudioPacket(I[BJ)V */
    MID_STARTING,           /* onNativeStarting([B[B[BI)V */
    MID_MIRROR_READY,       /* onNativeMirrorStreamReady()V */
    MID_STREAM_PARAMS,      /* onNativeStreamParams(FF)V */
    MID_VIDEO_RESET,        /* onNativeVideoReset(I)V */
    MID_FLUSH,              /* onNativeFlush(I)V */
    MID_METADATA,           /* onNativeMetadata([B[B[B[B)V */
    MID_FEEDBACK_TIMEOUT,   /* onNativeFeedbackTimeout()V */
    MID_ENDED,              /* onNativeEnded(Ljava/lang/String;)V */
    MID_FORMAT_QUERY,       /* onNativeAudioFormatQuery(IIJ)Ljava/lang/String; */
    MID_COUNT
} bridge_mid_t;

static const char *const s_mid_names[MID_COUNT] = {
    "onNativeVideoPacket", "onNativeAudioPacket", "onNativeStarting",
    "onNativeMirrorStreamReady", "onNativeStreamParams", "onNativeVideoReset",
    "onNativeFlush", "onNativeMetadata", "onNativeFeedbackTimeout",
    "onNativeEnded", "onNativeAudioFormatQuery",
};
static const char *const s_mid_sigs[MID_COUNT] = {
    "(I[BJ)V", "(I[BJ)V", "([B[B[BI)V", "()V", "(FF)V", "(I)V", "(I)V",
    "([B[B[B[B)V", "()V", "(Ljava/lang/String;)V", "(IIJ)Ljava/lang/String;",
};

/* 回调线程附着（vendor 线程为裸 pthread：每线程首次 Attach，随线程退出由
 * runtime 回收——ART 有 detach 提示日志，无资源泄漏，披露） */
static JNIEnv *
bridge_env(void)
{
    JNIEnv *env = NULL;
    if (!s_vm) return NULL;
    if ((*s_vm)->GetEnv(s_vm, (void **) &env, JNI_VERSION_1_6) == JNI_OK) {
        return env;
    }
    JavaVMAttachArgs args;
    args.version = JNI_VERSION_1_6;
    args.group = NULL;
    args.name = (char *) "airplay-engine-cb";
    if ((*s_vm)->AttachCurrentThread(s_vm, &env, &args) != JNI_OK) {
        return NULL;
    }
    /* 注册 pthread TLS 析构钩子，原生线程退出时显式 DetachCurrentThread（防 API 21/CheckJNI abort）。 */
    if (s_detach_key_ready) {
        pthread_setspecific(s_detach_key, (void *) 1);
    }
    return env;
}

/* nativeStart 首次触达：缓存 JavaVM/单例 global ref/方法 ID（幂等，锁内） */
static int
bridge_ensure_init(JNIEnv *env, jobject thiz)
{
    int ok = 0;
    pthread_mutex_lock(&s_init_lock);
    if (s_initialized) {
        ok = 1;
        goto out;
    }
    if ((*env)->GetJavaVM(env, &s_vm) != JNI_OK) goto out;
    if (!s_detach_key_ready && pthread_key_create(&s_detach_key, bridge_thread_detach) == 0) {
        s_detach_key_ready = 1;
    }
    jobject g = (*env)->NewGlobalRef(env, thiz);
    if (!g) goto out;
    jclass cls = (*env)->GetObjectClass(env, g);
    if (!cls) { (*env)->DeleteGlobalRef(env, g); goto out; }
    for (int i = 0; i < MID_COUNT; i++) {
        jmethodID mid = (*env)->GetMethodID(env, cls, s_mid_names[i], s_mid_sigs[i]);
        if (!mid) {
            BLOGE("bridge init: method %s not found", s_mid_names[i]);
            (*env)->DeleteGlobalRef(env, g);
            goto out;
        }
        s_mids[i] = mid;
    }
    s_engine_obj = g;
    s_initialized = 1;
    ok = 1;
out:
    pthread_mutex_unlock(&s_init_lock);
    return ok;
}

/* 异常防穿：回调进 Kotlin 后若抛异常，C 侧必须清栈防状态机崩 */
static void
bridge_clear_exception(JNIEnv *env, const char *where)
{
    if ((*env)->ExceptionCheck(env)) {
        BLOGE("kotlin callback threw at %s:", where);
        (*env)->ExceptionDescribe(env);
        (*env)->ExceptionClear(env);
    }
}

/* 可空 byte[] 装配（客户端提供的 UTF-8 文本/载荷过界形态；data NULL → 返 NULL） */
static jbyteArray
bridge_bytes(JNIEnv *env, const unsigned char *data, int len)
{
    if (!data || len <= 0) return NULL;
    jbyteArray arr = (*env)->NewByteArray(env, len);
    if (!arr) return NULL;
    (*env)->SetByteArrayRegion(env, arr, 0, len, (const jbyte *) data);
    return arr;
}

/* ==================== JNI 上抛实现（jni_upcall.h 消费面） ==================== */

void
airplay_jni_set_active(int active)
{
    atomic_store(&s_active, active ? 1 : 0);
}

void
airplay_jni_on_video_packet(int type, const unsigned char *data, int len,
                            uint64_t pts_ntp_local)
{
    if (!atomic_load(&s_active) || len <= 0 || !data) return; /* 挂账④：停机在途丢弃 */
    JNIEnv *env = bridge_env();
    if (!env) return;
    jbyteArray arr = bridge_bytes(env, data, len);
    if (!arr) { bridge_clear_exception(env, "video_packet alloc"); return; }
    (*env)->CallVoidMethod(env, s_engine_obj, s_mids[MID_VIDEO_PACKET],
                           (jint) type, arr, (jlong) pts_ntp_local);
    (*env)->DeleteLocalRef(env, arr);
    bridge_clear_exception(env, "video_packet");
}

void
airplay_jni_on_audio_packet(int ct, const unsigned char *data, int len,
                            uint32_t rtp_ts)
{
    if (!atomic_load(&s_active) || len <= 0 || !data) return;
    JNIEnv *env = bridge_env();
    if (!env) return;
    jbyteArray arr = bridge_bytes(env, data, len);
    if (!arr) { bridge_clear_exception(env, "audio_packet alloc"); return; }
    (*env)->CallVoidMethod(env, s_engine_obj, s_mids[MID_AUDIO_PACKET],
                           (jint) ct, arr, (jlong) rtp_ts);
    (*env)->DeleteLocalRef(env, arr);
    bridge_clear_exception(env, "audio_packet");
}

void
airplay_jni_on_session_starting(const unsigned char *name, int name_len,
                                const unsigned char *device_id, int device_id_len,
                                const unsigned char *peer_addr, int peer_addr_len,
                                int stream_type)
{
    if (!atomic_load(&s_active)) return;
    JNIEnv *env = bridge_env();
    if (!env) return;
    jbyteArray n = bridge_bytes(env, name, name_len);
    if ((*env)->ExceptionCheck(env)) {
        bridge_clear_exception(env, "starting name alloc");
        return;
    }
    jbyteArray d = bridge_bytes(env, device_id, device_id_len);
    if ((*env)->ExceptionCheck(env)) {
        if (n) (*env)->DeleteLocalRef(env, n);
        bridge_clear_exception(env, "starting device_id alloc");
        return;
    }
    jbyteArray p = bridge_bytes(env, peer_addr, peer_addr_len);
    if ((*env)->ExceptionCheck(env)) {
        if (n) (*env)->DeleteLocalRef(env, n);
        if (d) (*env)->DeleteLocalRef(env, d);
        bridge_clear_exception(env, "starting peer_addr alloc");
        return;
    }
    (*env)->CallVoidMethod(env, s_engine_obj, s_mids[MID_STARTING],
                           n, d, p, (jint) stream_type);
    if (n) (*env)->DeleteLocalRef(env, n);
    if (d) (*env)->DeleteLocalRef(env, d);
    if (p) (*env)->DeleteLocalRef(env, p); /* 本地串生命周期沿本文件惯例：过界即删 */
    bridge_clear_exception(env, "starting");
}

void
airplay_jni_on_mirror_stream_ready(void)
{
    if (!atomic_load(&s_active)) return;
    JNIEnv *env = bridge_env();
    if (!env) return;
    (*env)->CallVoidMethod(env, s_engine_obj, s_mids[MID_MIRROR_READY]);
    bridge_clear_exception(env, "mirror_ready");
}

void
airplay_jni_on_stream_params(float width, float height)
{
    if (!atomic_load(&s_active)) return;
    JNIEnv *env = bridge_env();
    if (!env) return;
    (*env)->CallVoidMethod(env, s_engine_obj, s_mids[MID_STREAM_PARAMS],
                           (jfloat) width, (jfloat) height);
    bridge_clear_exception(env, "stream_params");
}

void
airplay_jni_on_video_reset(int reset_type)
{
    if (!atomic_load(&s_active)) return;
    JNIEnv *env = bridge_env();
    if (!env) return;
    (*env)->CallVoidMethod(env, s_engine_obj, s_mids[MID_VIDEO_RESET],
                           (jint) reset_type);
    bridge_clear_exception(env, "video_reset");
}

void
airplay_jni_on_flush(int channel)
{
    if (!atomic_load(&s_active)) return;
    JNIEnv *env = bridge_env();
    if (!env) return;
    (*env)->CallVoidMethod(env, s_engine_obj, s_mids[MID_FLUSH], (jint) channel);
    bridge_clear_exception(env, "flush");
}

void
airplay_jni_on_metadata(const unsigned char *title, int title_len,
                        const unsigned char *artist, int artist_len,
                        const unsigned char *album, int album_len,
                        const unsigned char *art, int art_len)
{
    if (!atomic_load(&s_active)) return;
    JNIEnv *env = bridge_env();
    if (!env) return;
    jbyteArray t = bridge_bytes(env, title, title_len);
    if ((*env)->ExceptionCheck(env)) {
        bridge_clear_exception(env, "metadata title alloc");
        return;
    }
    jbyteArray a = bridge_bytes(env, artist, artist_len);
    if ((*env)->ExceptionCheck(env)) {
        if (t) (*env)->DeleteLocalRef(env, t);
        bridge_clear_exception(env, "metadata artist alloc");
        return;
    }
    jbyteArray al = bridge_bytes(env, album, album_len);
    if ((*env)->ExceptionCheck(env)) {
        if (t) (*env)->DeleteLocalRef(env, t);
        if (a) (*env)->DeleteLocalRef(env, a);
        bridge_clear_exception(env, "metadata album alloc");
        return;
    }
    jbyteArray ar = bridge_bytes(env, art, art_len);
    if ((*env)->ExceptionCheck(env)) {
        if (t) (*env)->DeleteLocalRef(env, t);
        if (a) (*env)->DeleteLocalRef(env, a);
        if (al) (*env)->DeleteLocalRef(env, al);
        bridge_clear_exception(env, "metadata art alloc");
        return;
    }
    (*env)->CallVoidMethod(env, s_engine_obj, s_mids[MID_METADATA],
                           t, a, al, ar);
    if (t) (*env)->DeleteLocalRef(env, t);
    if (a) (*env)->DeleteLocalRef(env, a);
    if (al) (*env)->DeleteLocalRef(env, al);
    if (ar) (*env)->DeleteLocalRef(env, ar);
    bridge_clear_exception(env, "metadata");
}

void
airplay_jni_on_feedback_timeout(void)
{
    if (!atomic_load(&s_active)) return;
    JNIEnv *env = bridge_env();
    if (!env) return;
    (*env)->CallVoidMethod(env, s_engine_obj, s_mids[MID_FEEDBACK_TIMEOUT]);
    bridge_clear_exception(env, "feedback_timeout");
}

void
airplay_jni_on_session_ended(const char *reason)
{
    if (!atomic_load(&s_active)) return;
    JNIEnv *env = bridge_env();
    if (!env) return;
    jstring r = (*env)->NewStringUTF(env, reason ? reason : "客户端断开");
    if (!r) { bridge_clear_exception(env, "ended alloc"); return; }
    (*env)->CallVoidMethod(env, s_engine_obj, s_mids[MID_ENDED], r);
    (*env)->DeleteLocalRef(env, r);
    bridge_clear_exception(env, "ended");
}

char *
airplay_jni_on_audio_format_query(int ct, int spf, uint64_t audio_format)
{
    if (!atomic_load(&s_active)) return NULL;
    JNIEnv *env = bridge_env();
    if (!env) return NULL;
    jstring r = (jstring) (*env)->CallObjectMethod(env, s_engine_obj,
                                                   s_mids[MID_FORMAT_QUERY],
                                                   (jint) ct, (jint) spf,
                                                   (jlong) audio_format);
    bridge_clear_exception(env, "format_query");
    if (!r) return NULL;
    const char *utf = (*env)->GetStringUTFChars(env, r, NULL);
    char *out = NULL;
    if (utf) {
        out = strdup(utf);
        (*env)->ReleaseStringUTFChars(env, r, utf);
    }
    (*env)->DeleteLocalRef(env, r);
    return out; /* 调用方 free；NULL=无应答（停机/主线程超时） */
}

/* ==================== 下行（§2.2 下行表） ==================== */

JNIEXPORT jstring JNICALL
Java_io_easebeam_airplay_JniAirPlayEngine_nativeVersion(JNIEnv *env, jobject thiz) {
    (void) thiz;
    /* T-A3 探针消费点：链坏时返回降级串，JNI 导出面与探针串语义不变（plan T-A2/T-A3） */
    return (*env)->NewStringUTF(env, airplay_probe_version());
}

/* ---- T-D5 下行 start：config 五参展开（端口组/设备名/MAC/features 位串/公钥）
 *      +身份 keyfile 路径（六参披露）。rc=0 成功；-1 参数/单槽冲突；-2 状态机
 *      初始化失败；-3 httpd 启动失败（rtsp_glue.h 同码）。 ---- */
JNIEXPORT jint JNICALL
Java_io_easebeam_airplay_JniAirPlayEngine_nativeStart(
        JNIEnv *env, jobject thiz, jint port_group, jstring device_name,
        jstring mac, jstring features_bitmask, jbyteArray ed25519_pk,
        jstring keyfile) {
    if (!bridge_ensure_init(env, thiz)) {
        return -2;
    }
    const char *name = device_name ? (*env)->GetStringUTFChars(env, device_name, NULL) : NULL;
    const char *id = mac ? (*env)->GetStringUTFChars(env, mac, NULL) : NULL;
    const char *ft = features_bitmask ? (*env)->GetStringUTFChars(env, features_bitmask, NULL) : NULL;
    const char *kf = keyfile ? (*env)->GetStringUTFChars(env, keyfile, NULL) : NULL;
    jbyte *pk = ed25519_pk ? (*env)->GetByteArrayElements(env, ed25519_pk, NULL) : NULL;
    jsize pk_len = ed25519_pk ? (*env)->GetArrayLength(env, ed25519_pk) : 0;
    if (!name || !id || !ft || !kf || strlen(kf) == 0) {
        if (name) (*env)->ReleaseStringUTFChars(env, device_name, name);
        if (id) (*env)->ReleaseStringUTFChars(env, mac, id);
        if (ft) (*env)->ReleaseStringUTFChars(env, features_bitmask, ft);
        if (kf) (*env)->ReleaseStringUTFChars(env, keyfile, kf);
        if (pk) (*env)->ReleaseByteArrayElements(env, ed25519_pk, pk, JNI_ABORT);
        return -1;
    }
    airplay_engine_params_t p;
    memset(&p, 0, sizeof(p));
    p.device_name = name;
    p.device_id = id;
    p.keyfile = kf;
    p.features_bitmask = ft;
    p.ed25519_pk = (pk && pk_len == 32) ? (const unsigned char *) pk : NULL;
    p.rtsp_port = (unsigned short) port_group;
    p.mirror_tcp_port = AIRPLAY_PORT_MIRROR_TCP;
    p.udp_data_port = AIRPLAY_PORT_UDP_DATA;
    p.udp_control_port = AIRPLAY_PORT_UDP_CONTROL;
    p.udp_timing_port = AIRPLAY_PORT_UDP_TIMING;
    /* 串行化 nativeStart / nativeStop 与上抛门翻转，防 stop 竞态导致 s_active 滞留 1。 */
    pthread_mutex_lock(&s_lifecycle_lock);
    airplay_jni_set_active(0);
    int rc = airplay_engine_start(&p);
    if (rc == 0) {
        airplay_jni_set_active(1);
    }
    pthread_mutex_unlock(&s_lifecycle_lock);
    if (pk) (*env)->ReleaseByteArrayElements(env, ed25519_pk, pk, JNI_ABORT);
    (*env)->ReleaseStringUTFChars(env, device_name, name);
    (*env)->ReleaseStringUTFChars(env, mac, id);
    (*env)->ReleaseStringUTFChars(env, features_bitmask, ft);
    (*env)->ReleaseStringUTFChars(env, keyfile, kf);
    return rc;
}

/* ---- T-D5 下行 stop：先关上抛门（停机在途丢弃），再全通道 teardown+端口释放
 *      （幂等——C 侧 g_raop 判空 no-op）。 ---- */
JNIEXPORT void JNICALL
Java_io_easebeam_airplay_JniAirPlayEngine_nativeStop(JNIEnv *env, jobject thiz) {
    (void) env;
    (void) thiz;
    pthread_mutex_lock(&s_lifecycle_lock);
    airplay_jni_set_active(0);
    airplay_engine_stop();
    pthread_mutex_unlock(&s_lifecycle_lock);
}

JNIEXPORT jint JNICALL
Java_io_easebeam_airplay_JniAirPlayEngine_nativeIsRunning(JNIEnv *env, jobject thiz) {
    (void) env;
    (void) thiz;
    return airplay_engine_is_running();
}

/* ---- T-D2：Ed25519 长期身份 ensure（pair_verify_glue 编排）。Kotlin 只传 PEM 路径，
 *      出参仅 32B 公钥；私钥不出 C 边界（失败返回 null）。 ---- */
JNIEXPORT jbyteArray JNICALL
Java_io_easebeam_airplay_JniAirPlayEngine_nativeEnsureEd25519Identity(
        JNIEnv *env, jobject thiz, jstring keyfile) {
    (void) thiz;
    if (!keyfile) {
        return NULL;
    }
    const char *kf = (*env)->GetStringUTFChars(env, keyfile, NULL);
    if (!kf) {
        return NULL;
    }
    unsigned char pk[ED25519_KEY_SIZE];
    int created = 0;
    int rc = airplay_identity_ensure_ed25519("", kf, pk, &created);
    (*env)->ReleaseStringUTFChars(env, keyfile, kf);
    if (rc != 0) {
        return NULL;
    }
    jbyteArray out = (*env)->NewByteArray(env, ED25519_KEY_SIZE);
    if (out) {
        (*env)->SetByteArrayRegion(env, out, 0, ED25519_KEY_SIZE, (const jbyte *) pk);
    }
    return out;
}

/* ---- T-D2/T-D4 instrumented 自测资产（挂账⑥ T-D5 终裁：保留。非 §2.2 上抛契约面
 *      ——pair-verify M1-M4 密码学回环 / 镜像 7100 回环 / NTP 7011 交换，无 Apple
 *      客户端口径的 runtime 验证面；tools/airplay_smoke.py --pair-verify/--d4 与
 *      androidTest StreamChannelSelftestInstrumentedTest 消费。 ---- */
JNIEXPORT jint JNICALL
Java_io_easebeam_airplay_JniAirPlayEngine_nativePairVerifySelftest(
        JNIEnv *env, jobject thiz) {
    (void) env;
    (void) thiz;
    return airplay_pair_verify_selftest();
}

JNIEXPORT jint JNICALL
Java_io_easebeam_airplay_JniAirPlayEngine_nativeStreamChannelSelftest(
        JNIEnv *env, jobject thiz, jint hold_seconds) {
    (void) env;
    (void) thiz;
    return airplay_stream_channel_selftest((int) hold_seconds);
}

JNIEXPORT jint JNICALL
Java_io_easebeam_airplay_JniAirPlayEngine_nativeNtpClockSelftest(
        JNIEnv *env, jobject thiz) {
    (void) env;
    (void) thiz;
    return airplay_ntp_clock_selftest();
}
