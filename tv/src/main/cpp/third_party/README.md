# third_party — vendored 第三方源码（M6 AirPlay，D-AP8）

五个 vendored 依赖，均**上游原样源码**落位，各目录附 `LICENSE`（上游原文）与 `VERSION.md`（版本/commit/sha/下载日期/来源 URL/许可核）。

| 目录 | 上游 | 版本/commit | 许可 | 角色 |
|---|---|---|---|---|
| `uxplay/` | FDH2/UxPlay | v1.73.6（tag commit `21eef8df`） | GPL-3.0-only | raop/RTSP 状态机 + mirror 拆包 + AES-CTR（`lib/` 裁剪接入） |
| `playfair/` | EstebanKubata/playfair | master `96c232ed`（2015，上游最新） | GPL-3.0 | FairPlay fp-setup 握手 |
| `openssl/` | openssl/openssl | 3.4.4（官方 sha256 已核） | Apache-2.0 | Curve25519/Ed25519/AES/SHA（源码静态构建） |
| `llhttp/` | UxPlay 内嵌 `lib/llhttp` | 同 UxPlay v1.73.6 | MIT | HTTP 解析 |
| `libplist/` | libimobiledevice/libplist | `f41b1ea6`（jqssun 同款，≈2.6.0） | LGPL-2.1 | bplist/xplist 解析 |

## 裁剪策略（只裁编译，不动文件）

**红线：不删、不改任何 vendored 物理文件。** 一切裁剪由 CMake 排除编译完成（后续 task 的 `app/src/main/cpp/airplay/CMakeLists.txt` + `airplay_config.h` 宏）：

- `uxplay/renderers/`（GStreamer 渲染器，Android 无用）——不进源文件清单。
- `uxplay/lib/` 内 **dnssd 宣告面**（dnssd.c/dnssdint.h 及调用点）——mDNS 全权归 Kotlin NsdManager（主 spec §1.1 裁剪注记）；若状态机耦合过深，降级 shim 方案（分支决策点，主 spec §2.1）。
- `uxplay/Bluetooth_LE_beacon/`（BLE 发现，D-AP0 不做）。
- `uxplay/uxplay.cpp` + AirPlay2 壳（main 入口/AirPlay2 多房间，M3 只走 legacy 内核）。
- `uxplay/lib/playfair`、`uxplay/lib/llhttp` 目录树保留不编（编译取独立落位的 `third_party/playfair/`、`third_party/llhttp/`）。
- `openssl/` 全量保留（后续 Configure no-tests no-apps no-docs 静态构建）；`libplist/` 只编 17 个显式清单 C 文件。

上游同步=季度（§10-R3），补丁目录通用化=`patches/<pkg>/`（patches/UxPlay/ 已设；playfair/openssl/libplist/llhttp 需补丁时同款建立，流程同 patches/UxPlay/README.md——playfair 已知缺陷见其 VERSION.md）。

## 补丁与红线

- 本地修改一律 diff -u patch 文件放 `patches/<pkg>/`，`git apply`/`patch -p1` 打入，**禁 in-tree 修改**（流程详见 `patches/UxPlay/README.md`，各包通用）。
- 零捆绑审计红线（D-AP3）：本树禁引入 ffmpeg/任何第三方解码库——判据=**无 ffmpeg 源码/二进制/构建引用**（A2 审计口径：APK .so 清单 + CMake 源文件清单零 ffmpeg）。注：`uxplay/README*` 的 ffmpeg 字样属上游文档原文；`uxplay/renderers/audio_renderer.c:106-107` 为 GStreamer 运行时提示串字面量（非解码依赖）——该渲染器 CMake 排除编译，vendored 原样保留、不入编译面。另注：Windows 检出致 vendored 文件磁盘 EOL=CRLF（上游 LF）——内容级零修改不违红线，上游对账/复放一律以 patches README「干净 tarball 复放」判据执行。
