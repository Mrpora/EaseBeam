/*
 * M6 T-D4 流通道面胶水（镜像 7100 二进制通道 + RAOP UDP 三通道 + NTP 主时钟）。
 *
 * plan T-D4 字面（Create mirror_unpack.c/aes_ctr.c + stream_glue.c 新增 socket）的
 * 实况核正（v1.5 同款勘误口径，evidence m6-d4 §1）：128B 头三类包拆解（type 0 视频
 * VCL/1 avcC SPS+PPS/2 心跳，另有 5=streaming report）与 AES-CTR 流解密上下文在
 * vendored 栈原生在场——raop_rtp_mirror.c（拆包+分路+avcC 缓存+prepend）与
 * mirror_buffer.c（AES-CTR，密钥派生 SHA-512（crypto.c sha_init=EVP_sha512，①席 M-1 勘误——初版注记误写 SHA256
 * ‖会话 aeskey)）；socket 面也全由 vendored 在 SETUP 时建立（7100=raop_rtp_mirror，
 * 6000/6001=raop_rtp，7011=raop_ntp）。本 task 实质=接通与验证，故本文件=：
 *   - 流通道回环自测（无 Apple 客户端的构造包自测）：经 vendored 公开 API 建立与
 *     SETUP 后同构的独立会话对象，真实 TCP/UDP 回环灌包，断言分路/解密/回调出口；
 *   - 出口桩在 rtsp_glue.c（tag airplay-stream，D-1 回调桩扩展），真 JNI 上抛归 T-D5。
 *
 * 零 vendored 改动（红线）：全部经公开头消费（raop_rtp_mirror.h/raop_ntp.h/
 * mirror_buffer.h/crypto.h/stream.h）；测试密文由第二个 mirror_buffer 实例以与解密侧
 * 完全相同的调用序生成（CTR 对合+状态演化一致），不重实现任何密码学。
 */
#ifndef EASEBEAM_AIRPLAY_STREAM_GLUE_H
#define EASEBEAM_AIRPLAY_STREAM_GLUE_H

#ifdef __cplusplus
extern "C" {
#endif

/* 镜像 7100 回环自测（构造 type 2→1→0 三类 128B 头包经真实 TCP 回环灌入独立
 * raop_rtp_mirror；断言 codec/尺寸回调（type1）、AES-CTR 解密帧内容与 NAL 起点
 * （type0，含 avcC prepend）、type2 分路 debug 行、线程收尾）。
 * hold_seconds==0：全断言模式（0=PASS，负值=失败步骤码）。
 * hold_seconds>0：保持窗模式——建立 7100 监听后保持 N 秒供宿主
 * tools/airplay_smoke.py --d4 经 adb forward 外部灌包（logcat 分路证据），只断言
 * 建立/收尾干净（外部包断言归脚本 logcat 面）。 */
int airplay_stream_channel_selftest(int hold_seconds);

/* NTP 主时钟应答自测（7011，UxPlay 同款应答结构）：vendored raop_ntp 为纯客户端
 * （每 3s 轮询客户端 timing_rport；主时钟=客户端，7011 只收应答从不应答——plan
 * 「脚本发 NTP 请求验应答」的方向按上游实况倒置，见 evidence m6-d4 §4）。
 * 本自测=脚本扮演客户端应答方：临时 UDP 套接字收 raop_ntp 轮询（type 0xd2），
 * 按 UxPlay 消费结构回 32B 应答（0xd3：t0 回显@8/t1@16/t2@24，客户端钟=本机+5s
 * 人工偏移），断言 raop_ntp 消费应答后 sync_offset≈+5s（convert_remote_time 把
 * 客户钟拉回本机钟线）+ receive debug 行在案。监听面=7011（端口组内）；应答方
 * 套接字=临时端口（测试客户端端点，非服务监听——披露）。0=PASS，负值=失败步骤码。 */
int airplay_ntp_clock_selftest(void);

#ifdef __cplusplus
}
#endif
#endif /* EASEBEAM_AIRPLAY_STREAM_GLUE_H */
