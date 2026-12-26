/*
 * M6 T-A3 链接探针（openssl-cmake/libplist 链接面冒烟，plan T-A3 步骤 3）。
 * 非新 JNI 导出（plan 红线）：仅被 jni_bridge.c 内部调用消费，
 * 以真实引用保证静态 libcrypto/libssl/libplist 对象真正拉入 libairplay.so。
 * 调用面按 spec §2.1 OpenSSL 行语义锚：EVP 摘要（SHA-256）+ Ed25519 参数组
 * （pair-verify M1-M4 / T-D2 前置）；libplist bplist/xplist 内存模型（plist_new_dict/plist_free）。
 */
#include <openssl/evp.h>
#include <plist/plist.h>
#include <string.h>

#include "airplay_config.h"
#include "probe.h"

int airplay_probe_link(void) {
    /* OpenSSL EVP 摘要面 */
    const EVP_MD *md = EVP_sha256();
    if (md == NULL || EVP_MD_size(md) != 32) {
        return -1;
    }
    /* Ed25519 参数组在场（不生成密钥，仅取 ctx 语义校验后即释放） */
    EVP_PKEY_CTX *pctx = EVP_PKEY_CTX_new_id(EVP_PKEY_ED25519, NULL);
    if (pctx == NULL) {
        return -2;
    }
    EVP_PKEY_CTX_free(pctx);
    /* libplist dict 内存模型 */
    plist_t dict = plist_new_dict();
    if (dict == NULL) {
        return -3;
    }
    plist_free(dict);
    return 0;
}

const char *airplay_probe_version(void) {
    static const char *cached = NULL;
    if (cached == NULL) {
        cached = (airplay_probe_link() == 0) ? AIRPLAY_ENGINE_VERSION
                                             : "airplay-engine-link-broken";
    }
    return cached;
}
