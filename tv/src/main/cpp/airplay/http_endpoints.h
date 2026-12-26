/*
 * M6 T-D3 AirPlay HTTP 端点面（plan T-D3 Files Create）。
 *
 * 接入点：vendored raop.c 分发前置钩子（third_party/patches/UxPlay/
 * 0004-airplay-http-endpoint-face-hook.patch，两调用点+一 include）——上游分发
 * 对端点面无外挂挂点（raop_t/raop_conn_t 对 glue 不透明、httpd conn_request 回调
 * 在 raop.c 内部注册不可替换），走 patches 流程并披露（patches README/VERSION.md）。
 *
 * 端点语义（主 spec §2.3 第 5 行 / D-AP0 / D-AP9；A13 五例判据）：
 *   GET  /server-info          plist（libplist XML，text/x-apple-plist+xml——UxPlay
 *                              http_handler_server_info 同惯例）；键值与 TXT 常量
 *                              单点同源（dnssd 数据面 + dnssdint.h/global.h）。
 *   GET  /stream.xml           能力表只含 30fps 配置项（D-AP9；60 值禁出现在任何
 *                              节点——红线，本文件为唯一定义点）。
 *   POST /reverse              200 协议应答（反向通道占位——M3 不消费事件载荷，
 *                              spec §2.3「通道活着但不解析」/调研 I-5 例 5）。
 *   POST /play                 明确拒绝（400 + 正文不支持说明 + 断连；非 501——
 *                              协议拒绝语义，D-AP0；对照 vendored
 *                              http_handler_play play_error 惯例=400+disconnect）。
 *   /photo /slideshowFeatures  501 Not Implemented（照片/幻灯同族不做，I-8；
 *                              红线：禁返回 200——上游无路由会落默认 200，故必须
 *                              在端点面拦截）。
 *
 * conn 以 void* 传入（raop_conn_t 不透明，本文件不解引用）；会话数据（dnssd TXT
 * 常量单点数据源）经 airplay_http_endpoints_bind() 由 rtsp_glue 引擎生命周期装配。
 */
#ifndef EASEBEAM_AIRPLAY_HTTP_ENDPOINTS_H
#define EASEBEAM_AIRPLAY_HTTP_ENDPOINTS_H

#include <stddef.h> /* vendored http_request.h 裸用 size_t（上游依赖先序 stdlib.h），self-contained 需自备 */

#include "http_request.h"
#include "http_response.h"

#ifdef __cplusplus
extern "C" {
#endif

/* 引擎生命周期装配（rtsp_glue start/stop 调用；单槽 D-AP4，NULL=解绑） */
void airplay_http_endpoints_bind(void *dnssd);

/* 1 = url 属端点面（patch 0004 no-CSeq 门放行判据：端点面请求必须得到应答——
 * D-AP0「视频 URL 投屏请求到达时返回明确拒绝响应」；上游对 no-CSeq 请求默认
 * 整体忽略不回包），0 = 非端点面（上游分发路径不变） */
int easebeam_http_endpoint_url(const char *url);

/* 端点面分发：返回 1 = 已应答（raop.c 侧 goto finish 收尾），0 = 不属端点面。
 * 签名同 vendored raop_handler_t 契约（response_data 所有权归 raop.c——
 * 本文件 malloc 转移，raop.c 应答后释放）。 */
int easebeam_http_endpoint_face(void *conn, http_request_t *request,
                                http_response_t *response,
                                char **response_data, int *response_datalen);

#ifdef __cplusplus
}
#endif
#endif /* EASEBEAM_AIRPLAY_HTTP_ENDPOINTS_H */
