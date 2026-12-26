# uxplay — 版本记录

- **版本**: 1.73.6（上游 release tag `v1.73.6`）
- **上游 commit**: `21eef8df25d91e12635c36d8176ad192725baca2`（tag v1.73.6 指向）
- **下载日期**: 2026-11-28
- **来源 URL**: https://github.com/FDH2/UxPlay/archive/refs/tags/v1.73.6.tar.gz（GitHub releases tag tarball，解压后原样落位）
- **完整性校验**: tarball sha256 = `3a1a754bc7ed4b0f72b6237aa4d769238b9c20a71b651bc3fe9ac679e2a67f18`
- **上游 commit 对齐**: jqssun/android-airplay-server 同仓库 submodule 钉的是 v1.73.7（`df67c212`）；本项目按 M6 plan 钉 **1.73.6**（D-AP8 指定版本），后续 CVE 补丁经 `third_party/patches/UxPlay/` 打入（含 CVE-2025-60458，归 Task D-1）。

## 许可核

- 本目录源码 = **GPL-3.0-only**（根目录 LICENSE = GPLv3 官方原文，上游随 tarball 提供）。
- 上游 UxPlay `lib/` 为 GPLv3、**无 OpenSSL linking exception**——须配合 **OpenSSL ≥ 3.0**（Apache-2.0，GPLv3 下自由再分发）才合规。本项目 vendored OpenSSL 3.4.4（≥3.0）满足该条件（主 spec §0.1 D-AP1/§2.1）。
- 与整 app GPLv3（D-AP1 路线 A）兼容：同许可，无义务冲突。
- 本目录内 `lib/llhttp`（MIT）与 `lib/playfair`（GPLv3）为上游内嵌副本；本项目另行在 `third_party/{llhttp,playfair}/` 独立落位同款副本供 CMake 直接引用（源码逐字节同源，来自同一 tarball/上游）。

## 裁剪策略

不删任何物理文件；renderers/、lib/ 内 dnssd 宣告面、Bluetooth_LE_beacon/、AirPlay2 壳由 CMake 排除编译（见 `third_party/README.md`）。

## 补丁登记

| 补丁号 | 来源 | 目的 |
| --- | --- | --- |
| 0001-cve-2025-60458-malicious-teardown.patch | 上游修复 commit `747d9ffadfc126c6951eca7eae7063e50a7c3f78`（v1.72.3）；1.73.6 已内含其语义，本补丁为残余加固（TEARDOWN 空 body 短路 plist_from_bin） | CVE-2025-60458 恶意 TEARDOWN DoS——A6 回归基准 |
| 0002-setpeers-noop-200.patch | 本项目自作（plan T-D1 端点组要求；v2=①席 M-1 修） | SETPEERS no-op 200（D-AP0 不做多房间），Public 头补回 SETPEERS；v2 修 v1 越栈读（recv 路径不 NUL 终止，满 1024 块不扫描落 llhttp） |
| 0003-oversized-header-response-finish.patch | 本项目自作（A6 冒烟实测发现的上游缺陷） | 431 拒绝路径 response 未 finish 即 return→httpd assert(response->complete) SIGABRT（超长 header 远程 DoS）；return 前补 http_response_finish |
| 0004-airplay-http-endpoint-face-hook.patch | 本项目自作（plan T-D3 端点面要求） | AirPlay HTTP 端点面分发前置钩子（lib/raop.c 三 hunk：include+no-CSeq 门放行+分发前置 `easebeam_http_endpoint_face`）——上游对 /server-info /reverse /play 的路由为 HLS 支出面（hls_support 门控，no-CSeq 请求整体忽略不回包），对 /stream.xml /photo /slideshowFeatures 无路由（落默认 200 空 body，/photo 族 200 违反 D-AP0 红线）；实现体在 glue `airplay/http_endpoints.c`（本补丁只挂接，语义见该文件头注记） |
| 0005-conn-init-peer-addr.patch | 本项目自作（M8 P-C / plan I-1 连接中 addr=对端 IP） | conn_init 回调签名扩展（lib/raop.h 一 hunk + lib/raop.c 调用点一 hunk）：accept 面对端地址（`raop_conn_t.remote` 原始 4/16B，v4-mapped 已被 netutils_get_address 归一）透传给 glue 回调——上游 1.73.6 在 httpd_add_connection 收到 remote 后于回调前丢弃，glue 无对端身份通道；实现体在 glue `airplay/rtsp_glue.c`（conn_init 捕获→Starting.peerAddr 上抛，语义见该文件） |

应用：CMake configure 期 `git apply`（已应用自动跳过）；禁 in-tree 修改，入库树保持 vendored 原样。
