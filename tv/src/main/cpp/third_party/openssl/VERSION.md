# openssl — 版本记录

- **版本**: 3.4.4（VERSION.dat: MAJOR=3 MINOR=4 PATCH=4，RELEASE_DATE="27 Jan 2026"）
- **上游 commit/tag**: tag `openssl-3.4.4`
- **下载日期**: 2026-11-28
- **来源 URL**: https://github.com/openssl/openssl/releases/download/openssl-3.4.4/openssl-3.4.4.tar.gz
- **完整性校验**: tarball sha256 = `7bdf55ac20f2779e99e5eca306f824fad2b37dee5a06cc35ed5a8b85a6060010`，与上游随 release 发布的 `openssl-3.4.4.tar.gz.sha256` **逐字节一致**（已核）。
- **选型依据**: 与 jqssun/android-airplay-server openssl-cmake 钉版 3.4.4 同款（主 spec §2.1/§6 构建链钉版基线）。

## 许可核

- **Apache-2.0**（LICENSE.txt 上游原文；本目录 LICENSE 为其副本）。GPLv3 兼容（GPLv3 §7 明示可与 Apache-2.0 组合）。
- 满足 UxPlay `lib/`（GPLv3 无 OpenSSL exception）对 **OpenSSL ≥ 3.0** 的合规要求（D-AP1）。
- 全量源码树原样落位（未裁减文件），后续 T-A3 经 openssl-cmake 适配层 Configure 静态编译（no-tests no-apps no-docs），禁动态库出 .so。
