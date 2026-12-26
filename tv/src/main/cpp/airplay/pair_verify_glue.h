/*
 * M6 T-D2 pair-verify / fp-setup / Ed25519 身份编排胶水（plan T-D2 Files「Create
 * pair_verify_glue.c（Curve25519/Ed25519 OpenSSL 编排）」；.h 为其最小伴生声明头，
 * Files 清单外必要新增——披露）。
 *
 * 职责边界：
 *   - Ed25519 长期身份编排：app 沙箱 PEM keyfile 的加载/创建（vendored pairing.c
 *     pairing_init_generate 同源语义，即 raop_init2 的同一把钥）+ 32B 公钥上出；
 *     私钥不出 C 边界（不进 Kotlin/不落 Prefs/调用结束即毁，plan T-D2 红线）；
 *   - pk 通道一致性核的比对原语（接线在 rtsp_glue.c airplay_engine_start）；
 *   - pair-verify M1-M4 本机回环自测（runtime 验证面，无 Apple 客户端也可跑）。
 *
 * 协议面归属（plan T-D2 步骤 2/3 的 D-1 实况收口）：/pair-verify 与 /fp-setup 端点
 * 分发及 M1-M4/fairplay 密码学编排已由 vendored raop.c/raop_handlers.h/pairing.c/
 * fairplay_playfair.c 在 T-D1 编入 libairplay.so（见 m6-d1 evidence §1）——本 glue
 * 不重复实现端点，只补 plan 钉的「调用面 glue」缺口：身份钥生命周期 + pk 通道 +
 * 上游对照表（见 pair_verify_glue.c 头注释）。
 */
#ifndef EASEBEAM_AIRPLAY_PAIR_VERIFY_GLUE_H
#define EASEBEAM_AIRPLAY_PAIR_VERIFY_GLUE_H

#include "crypto.h" /* ED25519_KEY_SIZE（vendored crypto.h，OpenSSL EVP 包装） */

#ifdef __cplusplus
extern "C" {
#endif

/* T-D2：Ed25519 长期身份 ensure——keyfile_path（app filesDir 下 PEM，Kotlin 只传路径）
 * 存在则加载、不存在/不可读则生成新钥并写回（vendored ed25519_key_generate 原生语义，
 * 与 raop_init2 同钥）。out_pk 出 32B 原始公钥（mDNS TXT pk / Prefs 持久化同源值）。
 * created 非空时出「本次是否新建钥」（1=新建并写盘）。私钥对象在本调用内即毁。
 * 返回 0=成功；-1 参数非法；-2 pairing 初始化失败。 */
int airplay_identity_ensure_ed25519(const char *device_id, const char *keyfile_path,
                                    unsigned char out_pk[ED25519_KEY_SIZE], int *created);

/* T-D2：pair-verify M1-M4 本机回环自测（vendored pairing.c/crypto.c 全真路径：
 * X25519 ECDH 一致性 → M2 服务器签名 AES-CTR 解密+Ed25519 验签 → M3 客户端签名
 * 加密 → M4 pairing_session_finish 校验 → 篡改签名必须拒绝）。
 * 返回 0=全过；负值=失败步骤码（见实现内 logcat 输出）。 */
int airplay_pair_verify_selftest(void);

#ifdef __cplusplus
}
#endif
#endif /* EASEBEAM_AIRPLAY_PAIR_VERIFY_GLUE_H */
