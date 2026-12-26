# patches/UxPlay — UxPlay vendored 源码补丁目录

## 补丁流程（红线：禁 in-tree 修改）

对 `app/src/main/cpp/third_party/uxplay/` 的任何本地修改，一律走 patch 文件，**禁止直接编辑 vendored 文件**：

1. **制作**：在干净 vendored 树副本上修改后，`diff -u`（相对路径 `-p1` 可 apply 的形态）生成 patch：
   ```
   diff -u a/lib/raop.c b/lib/raop.c > 000N-<slug>.patch
   ```
   多文件改动用 `diff -ruN a/ b/` 或从上游 git commit 导出：`git format-patch -1 <sha>`。
2. **命名**：`000N-<topic>.patch`，序号即应用顺序；首个补丁预计为 `0001-cve-2025-60458-malicious-teardown.patch`（Task D-1）。
3. **应用**：构建前置步骤 `git apply` / `patch -p1 -d third_party/uxplay/`；应用失败即 BUILD 失败，不带病编译。
4. **登记**：每个补丁在 `third_party/uxplay/VERSION.md` 登记（补丁号+来源 commit hash+目的）。
5. **复放校验**：干净树 apply 成功 = 控制者验收判据（补丁必须可在原样 tarball 上重放）。

## 上游同步（季度，§10-R3）

- 每季度核对上游 UxPlay 新 release/安全修复；升级=换 vendored 树+重放 patches（冲突逐个 rebase）+更新 VERSION.md。
- 安全补丁（CVE 类）不受季度窗口限制，随上游发布即跟进（R11）。

## 当前补丁清单

- `0001-cve-2025-60458-malicious-teardown.patch` — Task D-1。上游修复 commit
  `747d9ffa`（v1.72.3，「fix for DOS exploit reported in CVE-2025-60458」）的修复语义
  在 vendored 基线 1.73.6 已内含（上游 1.73 线已删除 TEARDOWN handler 中的
  plist_xml 调试转换路径并零初始化 data_len）。本补丁为**残余加固**：TEARDOWN
  handler 对 NULL/空 body 显式短路 `plist_from_bin`（移植上游修复的防御意图到
  1.73.6 代码路径），保证 A6 畸形 TEARDOWN 基准下零危险解析。
- `0002-setpeers-noop-200.patch` — Task D-1（**v2，①席 M-1 修**）。1.73.6 上游已随
  AirPlay2 壳裁剪移除 SETPEERS handler（未知方法落 501）；按 plan T-D1 端点组要求
  恢复为 no-op 200（D-AP0：不做多房间对端协商），并在 OPTIONS Public 能力头补回
  SETPEERS。注：llhttp 9.x 生成的 token 表没有 SETPEERS 条目（解析层
  HPE_INVALID_METHOD 直接断连），故 no-op 应答在 httpd.c 解析前置点完成（请求字节
  不进 llhttp）；raop.c 分发分支与 Public 头为一致性补齐。
  **v2 修（M-1）**：v1 的前置点 `strstr(buffer,...)` 存在越栈读——上游 recv 路径不
  NUL 终止 buffer[1024]，recv_datalen==1024 且块内无 CRLFCRLF 时 strstr 越过栈缓冲
  （pre-auth 可达）。v2 在分支入口加 NUL 门：`recv_datalen < sizeof(buffer)` 时就地
  终止后扫描；满 1024 块（无终止符≠完整请求）不扫描，落 llhttp 路径解析/拒绝。
  边界用例（恰好 1024B 无 CRLFCRLF）入 tools/airplay_smoke.py A6-5 与 instrumented
  smoke 6b，实测不崩不越界。
- `0003-oversized-header-response-finish.patch` — Task D-1 **A6 冒烟发现的上游缺陷
  修复**。raop.c 431 超长 header 拒绝路径在 `http_response_finish()` 之前 return，
  未完成态 response 进入 httpd 的 `http_response_get_data()` 触发
  `assert(response->complete)` SIGABRT——即超长 header 请求本身是 1.73.6 的远程
  DoS（A6 冒烟实测复现，logcat crash buffer 取证）。补丁在 return 前补
  `http_response_finish(*response, NULL, 0)`。另实测披露：上游
  `http_request_header_get_size` 的 max_value_len 分支不可达（i 步进 2 恒
  i%2==0），超长 header VALUE 目前被上游接受（200），仅字段名/字段数上限生效——
  如实记录，不在本 task 扩大补丁面。
- `0004-airplay-http-endpoint-face-hook.patch` — Task D-3。AirPlay HTTP 端点面
  （/server-info /stream.xml /reverse /play /photo /slideshowFeatures，主 spec
  §2.3 第 5 行/D-AP0/D-AP9）分发前置钩子，`lib/raop.c` 三 hunk：include
  `http_endpoints.h` + no-CSeq 门放行（上游 hls_support=false 时对无 CSeq 的
  HTTP 面请求整体忽略不回包——端点面请求必须得到应答，D-AP0「到达时返回明确
  拒绝响应」）+ 分发前置 `easebeam_http_endpoint_face()`（上游对 /stream.xml
  /photo /slideshowFeatures 无路由，落默认 200 空 body——/photo 族 200 违反
  D-AP0 红线，必须在分发前拦截）。实现体全在 glue `airplay/http_endpoints.c`
  （patch 只挂接零语义；/play 400+断连、/reverse 200 占位、/server-info TXT
  常量单点同源等对照结论见该文件头注记与 docs/evidence/m6-d3-http-endpoints-evidence.md）。
- `0005-conn-init-peer-addr.patch` — M8 P-C（plan I-1「连接中 addr=对端 IP」清偿）。
  conn_init 回调签名扩展两 hunk（lib/raop.h 签名+lib/raop.c 调用点）：accept 面对端
  地址（`raop_conn_t.remote` 原始 4/16B；v4-mapped IPv6 已被 netutils_get_address
  归一为 IPv4）透传 glue——上游 httpd_add_connection 收到 remote 后在回调前丢弃，
  glue 全回调面 cls-only 无对端身份通道（getpeername 所需连接 fd 私有于 httpd.c
  `struct http_connection_s`，glue 侧不可达，故走 patch 路线）。实现体在 glue
  `airplay/rtsp_glue.c`（cb_conn_init 捕获入会话槽→sess_resolve_starting 随
  Starting 上抛；`conn_init peer=` log 行为回环冒烟断言锚，见
  docs/evidence/m8-pc-addr-ip-evidence.md）。
- `0006-security-bounds-and-null-guards.patch` — 安全审计 Batch S1 加固
  （B-01/B-02/B-03/B-06/B-08 原生子集）：
  - `lib/raop_handlers.h`：`audio_set_client_volume` 调用前判空（B-01）；
    `raop_handler_fpsetup` 判空与错误返回 400（B-02）；`raop_handler_setup`
    校验 `eiv>=16`/`ekey>=72` 且调试日志固定 72B、`user_agent` 判空（B-06）。
  - `lib/fairplay_playfair.c`：`fairplay_setup` 校验 `mode in [0, 3]` 防越界读
    与内存泄露，`fairplay_setup`/`fairplay_handshake` 判空（B-02）。
  - `lib/raop_rtp_mirror.c`：accept 对端 IP 校验（经 `netutils_get_address`
    兼容 IPv4/IPv6/v4-mapped，不匹配即关闭并继续等待）；`payload_size` 无符号
    上限 16 MiB 并安全跳过 0 字节负载；移除 `exit(1)`/`assert` 改为 `malloc`
    判空与错误退出；修复 `case 0x00` 1B 堆越界读与有符号整数溢出；修复
    `case 0x01` HEVC/H.264 长度与 `uint16_t` 越界解析及畸形包中止；`case 0x05`
    `root_node` 判空与释放；EOF 关闭 `stream_fd` 及 init 失败释放 buffer（B-03）。
  - `lib/raop.c`：`X-Apple-Session-ID` 移除 `assert` 改为 NULL 安全比对与
    400+断连；`conn->client_session_id` 分配判空（B-06）。
  - `lib/http_request.c`：`on_url` 按当前输入块边界复制 `protocol`（防越界读）；
    URL/Header/Body 设上限并移除分配 `assert`；修复 `http_request_header_get_size`
    永不计算 `max_value_len` 的缺陷；补充 header 空指针防守（B-06）。
  - `lib/crypto.c`：创建私钥文件改用 `O_WRONLY|O_CREAT|O_TRUNC|O_NOFOLLOW` +
    `0600` + `fdopen`；`gcm_encrypt`/`gcm_decrypt`/`ed25519_verify` 改为错误返回
    而非 `exit(EXIT_FAILURE)`（其中 `ed25519_verify` 失败返回 `0` 以匹配
    `pairing.c` `!ed25519_verify` 语义）（B-06）。
  - `lib/httpd.c`：两处 `send()` 改用 `MSG_NOSIGNAL`；reverse HTTP 调试日志
    NUL 终止前增加 `recv_datalen < sizeof(buffer)` 防 1B 栈越界（B-06/B-08）。
- `0007-mirror-cleanup-and-fchmod.patch` — 安全审计 Batch S1 后续加固：
  - `lib/raop_rtp_mirror.c`：`while (1)` 循环退出后统一 `free(payload)` / `free(sps_pps)`
    并置 `NULL`，避免错误 `break` 路径泄漏至多 16 MiB（S1 P2）。
  - `lib/crypto.c`：引入 `<sys/stat.h>`，创建/打开私钥文件后在 `fdopen()` 前调用
    `fchmod(fd, 0600)`（失败即关闭拒绝写入），即使文件已存在且权限较宽也强制收敛至
    `0600`（S1 P3）。

应用方式：CMake configure 期 `git apply`（见 `app/src/main/cpp/airplay/CMakeLists.txt`
patch 前置步骤；已应用则跳过，应用失败即 BUILD 失败）。构建会临时改动 vendored
工作树文件（jqssun 同款模式）；入库树保持原样（零 in-tree 修改，`git checkout --`
即复原）。

EOL 机制（I-1 勘误，防「索引行匹配」误导）：本仓 `core.autocrlf=true`——检出时
vendored 文件工作树为 CRLF（仓库 blob=上游 LF）；`git apply` 对工作树 CRLF 文件
apply LF patch 时由 git 按 index 归一处理，实测可 apply。**复放判据**=干净状态
（新 clone 或 `git checkout --` 后）逐个 apply 成功且结果与工作树内容一致
（EOL 差异不算差异，`diff --strip-trailing-cr` 口径）；D-1 已在独立 LF 仓库
（`git config core.autocrlf false`）完成终版三件逐字复验。
