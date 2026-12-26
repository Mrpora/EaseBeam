# playfair — 版本记录

- **版本**: 上游 master 最新（项目 2015 年后无更新，此即当前上游最新代码）
- **上游 commit**: `96c232ed7e65cccfbd1eae8e0d70e7179799290d`（2015-04-22）
- **下载日期**: 2026-11-28
- **来源 URL**: https://github.com/EstebanKubata/playfair（git clone --depth 1 后去除 .git）
- **完整性校验**: git clone 的 HEAD commit hash 即校验（无官方 release tarball/sha）
- **规模**: 9 个源文件（bplist/hand_garble/mirror_http/modified_md5/omg_hax/sap_hash + 头文件），与主 spec §2.1「5 文件 ~1.5k 行」口径同量级（含测试入口 hand_garble.c/mirror_http.c）

## 许可核

- **GPL-3.0**（LICENSE.md = GPLv3 原文，上游仓库提供）。与整 app GPLv3 兼容（同许可）。
- 披露（主 spec §5 第 3 条 / R2）：playfair 系 FairPlay 握手的逆向产物，上游自认 legal status unclear；此风险已按 D-AP1 路线 A 一并裁决接受，落 README「已知限制」（归 Task E-6）。

## 已知上游缺陷（①席审查 M1 披露）

- `omg_hax.c:8` `#include "omghax.h"` 拼写错误（目录内实际文件名=omg_hax.h）——上游 96c232ed 原样缺陷（UxPlay/jqssun 内嵌副本均已自行修复为 omg_hax.h 并静音 printf）。本目录按 vendored 原样保留不修（红线）。
- **处置预案**：T-D2（playfair 编译解封 task）前置应用 patch 文件 `third_party/patches/playfair/0001-fix-omghax-include-typo.patch` 修复（diff -u/-p1 流程同 patches/UxPlay/README.md）。
- 另注：omg_hax.c 内 printf 调试输出在上游 master 未静音——同批 patch 一并处理（0002，或并入 0001 视 patch 粒度）。
- 文件数口径勘误（②席 N-2）：主 spec §2.1/plan「5 文件 ~1.5k 行」按 5 个核心文件计；实际目录含 6 个 .c（bplist/hand_garble/mirror_http/modified_md5/omg_hax/sap_hash）+头文件——T-D2 编译清单以实际 6 个 .c 为准（hand_garble/mirror_http 为测试入口可按需排除）。
