# libplist — 版本记录

- **版本**: jqssun/android-airplay-server submodule 钉版 commit = 2.6.0 开发线（jqssun CMakeLists `PACKAGE_VERSION="2.6.0"`）
- **上游 commit**: `f41b1ea67045e0c09339974d83e389972d84f166`（与 jqssun `refs_airplay_server` submodule 指针逐字节一致——「jqssun 同款源码形态」）
- **下载日期**: 2026-11-28
- **来源 URL**: https://github.com/libimobiledevice/libplist/archive/f41b1ea67045e0c09339974d83e389972d84f166.tar.gz（GitHub codeload tag-commit tarball）
- **完整性校验**: tarball sha256 = `78babb3267616444233aca10360cd7ac66f60b07aa133e1589edbda4c8e81465`（codeload tarball 无官方 sha 发布，完整性锚定 commit hash；目录内容含 `src/` 17 个 C 编译单元 + `libcnary/` 3 个，与 jqssun CMakeLists 44-64 行显式清单逐一对应——已核）
- **编译形态**: 后续 T-A3 以 CMake 显式清单编 17 个 C 文件（src/ 14 + libcnary/ 3）成静态库，不用上游 autotools。

## 许可核

- 库本体 = **LGPL-2.1**（`COPYING.LESSER` 上游原文；本目录 LICENSE 为其副本）。主 spec §2.1 注：与 GPLv3 兼容——本项目以**静态链接**使用且整 app 本身 GPLv3 开源， LGPL-2.1 §4 的动态链接豁免不触发也不需要，源码义务由 GPLv3 整体覆盖。
- 目录内 `COPYING`（GPL-2.1+，仅覆盖 tools/ 命令行工具与部分构建脚本）——这些文件不入 APK 编译面，无额外义务。
