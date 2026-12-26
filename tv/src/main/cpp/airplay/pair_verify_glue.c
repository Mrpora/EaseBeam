/*
 * M6 T-D2 pair-verify / fp-setup / Ed25519 身份编排胶水。见 pair_verify_glue.h。
 *
 * ============================================================================
 * 上游对照表（plan T-D2 自测节「公开常量（curves/签名序）与上游对照表写入代码注释」）
 * —— vendored UxPlay 1.73.6（app/src/main/cpp/third_party/uxplay/lib/）为唯一权威，
 * 本表为代码走查锚点（真机端到端归 A7 双态）：
 *
 * [pair-verify M1-M4]（POST /pair-verify，RTSP 面 raop.c:419 → raop_handler_pairverify
 * → pairing.c；密码学全在 vendored crypto.c（OpenSSL EVP：X25519=EVP_PKEY_X25519，
 * Ed25519=EVP_PKEY_ED25519，AES-128-CTR，SHA-512 KDF））
 *   framing（TLV8 简化形态，body[0]=step，body[1..3] 填充忽略）：
 *     M1 client→server：68B = [1][pad3][client eph X25519 pk(32)][client 长期 Ed25519 pk(32)]
 *        → pairing_session_handshake(session, eph_pk, ed_pk)（本侧 ephemeral 在内部生成，
 *          ECDH secret = X25519(eph_ours, eph_theirs)，状态→HANDSHAKE）
 *     M2 server→client：96B = [server eph X25519 pk(32)][enc_sig(64)]
 *        → pairing_session_get_signature：sig_msg = eph_ours||eph_theirs(64B)，
 *          Ed25519_sign(长期钥) 后以 KDF("Pair-Verify-AES-Key"/"Pair-Verify-AES-IV",
 *          SHA512(salt||ecdh_secret) 前 16B) 的 AES-CTR（keystream 自块 0）加密
 *     M3 client→server：68B = [0][pad3][enc_sig(64)]
 *        → pairing_session_finish：同 KDF 解密（keystream 先 64B 假轮预推进——上游
 *          「one fake round for the initial handshake encryption」注释原位），再
 *          Ed25519_verify(sig_plain, msg2 = eph_theirs||eph_ours, client 长期钥)
 *     M4 server→client：verify 过 → 200（Content-Type: application/octet-stream，空 body）；
 *        不过 → http_response_set_disconnect(1) 断连
 *   状态门（上游语义实录）：pairing_session_check_handshake_status 仅 SETUP/HANDSHAKE
 *   返 0——INITIAL 会话且 use_pin=false（EaseBeam 恒 false，D-AP7 禁 PIN）时 M1 直落
 *   默认空 200（不签不验）。非 PIN 客户端经 POST /pair-setup（body 32B=client Ed pk，
 *   应答 32B=server Ed pk，raop_handler_pairsetup）置会话 SETUP 后 M1-M4 才走通。
 *
 * [fp-setup et=3/5]（POST /fp-setup，raop.c:421 → raop_handler_fpsetup → fairplay_playfair.c；
 * plan 步骤 3 所书 API 名「playfair_decoder_init」在本 vendored 副本不存在——内嵌副本
 * playfair.h 只导出 playfair_decrypt，et=3/5 的分派点=datalen 门，如实勘误）
 *     et=3（datalen==16，req[4]==0x03 版本门，mode=req[14]）→ fairplay_setup：回硬编码
 *        reply_message[mode]（142B，"FPLY" 头），keymsglen 清零
 *     et=5（datalen==164）→ fairplay_handshake：keymsg=164B 请求留存，回 32B
 *        （fp_header 12B + req[144..164) 20B）
 *     会话密钥解出点：首个 SETUP（bplist ekey 72B）→ fairplay_decrypt → playfair_decrypt
 *        （keymsg, ekey, aeskey16）（raop_handlers.h:809，playfair 唯一调用面=vendored
 *        fairplay_playfair.c，红线「playfair 调用面只经 glue/vendored 编排、零源码改动」）
 *     T-D4 消费口径（落桩）：aeskey(16B) → （bit27=ON 时与 pair-verify ecdh_secret 做
 *        sha_init（EVP_sha512）混合，raop_handlers.h:849-855——D-4 ①席 I-1 勘误：行内
 *        「SHA256」debug 串为 vendored 过期标签；bit27=0 不混合）→ 镜像面
 *        raop_rtp_mirror/mirror_buffer_init AES-CTR 流解密上下文（raop_handlers.h:928）；
 *        音频面 aesiv(16B) → raop_rtp AES-CBC（raop_handlers.h:930）。两路均 vendored
 *        既有装配，T-D4 只需接 video_process/audio_process 上行（rtsp_glue 现为桩）。
 * ============================================================================
 */
#include "pair_verify_glue.h"

#include <android/log.h>
#include <openssl/sha.h> /* SHA512_DIGEST_LENGTH（pairing.c 同款 include） */
#include <stdbool.h>     /* pairing.h 的 bool 形参（pairing.c 同款 include 序） */
#include <string.h>

#include "pairing.h"

#define LOG_TAG "airplay-engine"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)

int
airplay_identity_ensure_ed25519(const char *device_id, const char *keyfile_path,
                                unsigned char out_pk[ED25519_KEY_SIZE], int *created)
{
    if (created) {
        *created = 0;
    }
    if (!keyfile_path || strlen(keyfile_path) == 0 || !out_pk) {
        return -1;
    }
    /* vendored pairing_init_generate（raop_init2 同源入口）：keyfile 可读→加载 PEM；
     * 不可读/缺失→EVP_PKEY_ED25519 keygen 生成并 PEM 写回（ed25519_key_generate）。
     * device_id 仅空 keyfile 的确定性派生分支消费，keyfile 模式下不参与。 */
    int result = 0;
    pairing_t *pairing = pairing_init_generate(device_id ? device_id : "", keyfile_path, &result);
    if (!pairing) {
        return -2;
    }
    pairing_get_public_key(pairing, out_pk);
    pairing_destroy(pairing); /* 私钥对象即用即毁——内存驻留仅本调用（T-D2 红线） */
    if (created) {
        *created = result;
    }
    return 0;
}

/* KDF 复刻 pairing.c derive_key_internal（SHA512(salt||secret) 前 keylen 字节）——
 * 自测客户端侧解密/加密 M2/M3 签名所需，与服务器侧同式。 */
static void
pv_derive_key(const unsigned char secret[X25519_KEY_SIZE], const char *salt,
              unsigned char *key, unsigned int keylen)
{
    unsigned char hash[SHA512_DIGEST_LENGTH] = { 0 };
    sha_ctx_t *ctx = sha_init();
    sha_update(ctx, (const uint8_t *) salt, (int) strlen(salt));
    sha_update(ctx, secret, X25519_KEY_SIZE);
    sha_final(ctx, hash, NULL);
    sha_destroy(ctx);
    memcpy(key, hash, keylen);
}

int
airplay_pair_verify_selftest(void)
{
    /* 纯内存回环：服务器角色=vendored pairing 会话（空 keyfile→device_id 确定性钥，
     * 零磁盘写）；客户端角色=vendored crypto.c 原语编排（M1-M4 客户端行为按上游
     * 对照表复刻）。全部密钥材料用后即毁。 */
    int r = 0;
    pairing_t *sp = pairing_init_generate("AA:BB:CC:DD:EE:01", "", &r);
    if (!sp) {
        LOGI("pair-verify selftest FAIL: server pairing init");
        return -1;
    }
    pairing_session_t *ss = pairing_session_init(sp);
    ed25519_key_t *ced = ed25519_key_generate("pairverify-selftest-client", "", &r);
    x25519_key_t *cex = x25519_key_generate();
    if (!ss || !ced || !cex) {
        LOGI("pair-verify selftest FAIL: session/client init ss=%d ced=%d cex=%d",
             ss != NULL, ced != NULL, cex != NULL);
        if (ss) pairing_session_destroy(ss);
        if (ced) ed25519_key_destroy(ced);
        if (cex) x25519_key_destroy(cex);
        pairing_destroy(sp);
        return -2;
    }

    unsigned char cepk[X25519_KEY_SIZE], cedpk[ED25519_KEY_SIZE];
    x25519_key_get_raw(cepk, cex);
    ed25519_key_get_raw(cedpk, ced);

    unsigned char sepk[X25519_KEY_SIZE], ssig[PAIRING_SIG_SIZE];
    unsigned char srvpk[ED25519_KEY_SIZE];
    pairing_get_public_key(sp, srvpk);

    unsigned char sig_plain[PAIRING_SIG_SIZE], pv_key[16], pv_iv[16];
    unsigned char msg[2 * X25519_KEY_SIZE], msg2[2 * X25519_KEY_SIZE];
    unsigned char csig[PAIRING_SIG_SIZE], csig_enc[PAIRING_SIG_SIZE], dummy[PAIRING_SIG_SIZE] = { 0 };
    unsigned char csecret[X25519_KEY_SIZE], ssecret[X25519_KEY_SIZE];
    aes_ctx_t *ctx = NULL;
    x25519_key_t *sex = NULL;
    ed25519_key_t *spk = NULL;
    pairing_session_t *ss2 = NULL;
    int rc;

    /* M1 → 服务器握手（ephemeral 对交换 + ECDH） */
    rc = pairing_session_handshake(ss, cepk, cedpk);
    if (rc != 0) { rc = -3; goto out; }

    /* M2 ← 服务器：eph pk + 加密签名 */
    if (pairing_session_get_public_key(ss, sepk) != 0 ||
        pairing_session_get_signature(ss, ssig) != 0) { rc = -4; goto out; }

    /* ECDH 一致性：客户端复算共享密钥须等于服务器侧 secret */
    sex = x25519_key_from_raw(sepk);
    if (!sex) { rc = -5; goto out; }
    x25519_derive_secret(csecret, cex, sex);
    if (!pairing_get_ecdh_secret_key(ss, ssecret) ||
        memcmp(csecret, ssecret, X25519_KEY_SIZE) != 0) { rc = -6; goto out; }

    /* 客户端验 M2：CTR 解密（keystream 自块 0）+ Ed25519 验签（msg=eph_srv||eph_cli） */
    pv_derive_key(csecret, "Pair-Verify-AES-Key", pv_key, sizeof(pv_key));
    pv_derive_key(csecret, "Pair-Verify-AES-IV", pv_iv, sizeof(pv_iv));
    ctx = aes_ctr_init(pv_key, pv_iv);
    aes_ctr_encrypt(ctx, ssig, sig_plain, PAIRING_SIG_SIZE); /* CTR 解密=同函数（in=密文,out=明文） */
    aes_ctr_destroy(ctx);
    ctx = NULL;
    spk = ed25519_key_from_raw(srvpk);
    memcpy(msg, sepk, X25519_KEY_SIZE);
    memcpy(msg + X25519_KEY_SIZE, cepk, X25519_KEY_SIZE);
    if (!spk || !ed25519_verify(sig_plain, PAIRING_SIG_SIZE, msg, sizeof(msg), spk)) {
        rc = -7; goto out;
    }

    /* M3 → 客户端签名（msg2=eph_cli||eph_srv）+ CTR 加密（finish 侧 64B 假轮预推进同式） */
    memcpy(msg2, cepk, X25519_KEY_SIZE);
    memcpy(msg2 + X25519_KEY_SIZE, sepk, X25519_KEY_SIZE);
    ed25519_sign(csig, PAIRING_SIG_SIZE, msg2, sizeof(msg2), ced);
    ctx = aes_ctr_init(pv_key, pv_iv);
    aes_ctr_encrypt(ctx, dummy, dummy, PAIRING_SIG_SIZE); /* fake round（上游注释原位） */
    aes_ctr_encrypt(ctx, csig, csig_enc, PAIRING_SIG_SIZE); /* in=明文签名,out=密文 */
    aes_ctr_destroy(ctx);
    ctx = NULL;

    /* M4：pairing_session_finish 全真路径校验 */
    if (pairing_session_finish(ss, csig_enc) != 0) { rc = -8; goto out; }

    /* 负例：M3 签名篡改 1 字节必须在全新会话被拒（finish 后会话即 FINISHED，
     * 原会话不可复用） */
    ss2 = pairing_session_init(sp);
    if (!ss2 || pairing_session_handshake(ss2, cepk, cedpk) != 0) { rc = -9; goto out; }
    csig_enc[7] ^= 0x01;
    if (pairing_session_finish(ss2, csig_enc) == 0) { rc = -10; goto out; }

    LOGI("pair-verify selftest PASS: ECDH agree + M2 sig verify + M4 finish ok + tamper rejected");
    rc = 0;
out:
    if (ctx) aes_ctr_destroy(ctx);
    if (sex) x25519_key_destroy(sex);
    if (spk) ed25519_key_destroy(spk);
    if (ss2) pairing_session_destroy(ss2);
    pairing_session_destroy(ss);
    ed25519_key_destroy(ced);
    x25519_key_destroy(cex);
    pairing_destroy(sp);
    return rc;
}
