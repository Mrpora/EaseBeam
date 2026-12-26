<p align="center">
  <img src="./.github/assets/easebeam-logo.svg" alt="逸映 EaseBeam Logo" width="96">
</p>

<h1 align="center">逸映 EaseBeam</h1>

<p align="center">
  <a href="./README.md">English</a> | <strong>简体中文</strong>
</p>

<p align="center">
  <img src="./.github/assets/readme-hero-banner.png" alt="逸映 EaseBeam 横幅" width="100%">
</p>

<p align="center">
  <em>开源、无广告、无会员、零外联的投屏接收端、本地媒体播放器与配套遥控生态。</em><br>
  <em>轻逸映照，安静抵达</em>
</p>

<p align="center">
  <img src="https://img.shields.io/badge/license-GPL--3.0%20%7C%20LGPL--2.1%20%7C%20Apache--2.0-blue" alt="许可证">
  <img src="https://img.shields.io/badge/Android%20TV-API%2021%2B-3DDC84" alt="Android TV API 21+">
  <img src="https://img.shields.io/badge/Companion-Android%20%2B%20iOS-7F52FF" alt="Companion KMP">
</p>

---

> **为什么做逸映？** 受够了市面上各种投屏软件的开屏广告、弹窗和会员付费墙（连投屏、高清晰度、倍速都要收费）。逸映最初只为了做一个**开源、无广告、无会员、零外联**的纯净投屏接收端，如今已逐步演进为**功能强大的投影/电视投屏 + 本地/网络/IPTV 全能播放生态**。

<table align="center">
  <tr>
    <td align="center" width="33%">
      <img src="./.github/assets/feature-cast.png" alt="即投即用" width="160"><br>
      <strong>即投即用</strong><br>
      <sub>DLNA/UPnP + AirPlay</sub>
    </td>
    <td align="center" width="33%">
      <img src="./.github/assets/feature-media.png" alt="全能播放" width="160"><br>
      <strong>全能播放</strong><br>
      <sub>SMB/WebDAV/FTP/SFTP/NFS/IPTV · 4K HDR</sub>
    </td>
    <td align="center" width="33%">
      <img src="./.github/assets/feature-companion.png" alt="配套遥控" width="160"><br>
      <strong>配套遥控</strong><br>
      <sub>Android &amp; iOS · 加密配对</sub>
    </td>
  </tr>
</table>

<p align="center">
  <img src="./.github/assets/tv-splash-home.gif" alt="逸映 TV 开屏动画与首页导航" width="49%">
  <img src="./.github/assets/tv-cast-playback.gif" alt="逸映 TV DLNA 投屏起播与 OSD 控制" width="49%">
</p>
<p align="center">
  <img src="./.github/assets/companion-showcase.png" alt="逸映配套遥控 App 平板与手机自适应界面" width="90%">
</p>

## 子项目一览

| 目录 | 应用 / 包名 | 说明 | 许可证 | 文档 |
| --- | --- | --- | --- | --- |
| [`tv/`](./tv) | **逸映 TV**<br>`io.easebeam` | Android TV / 投影仪投屏接收端（DLNA/UPnP + AirPlay）、局域网媒体浏览、IPTV 直播与本地播放引擎。 | GNU GPL-3.0 | [English](./tv/README.md) · [简体中文](./tv/README.zh-CN.md) |
| [`codec/`](./codec) | **逸映外置解码包**<br>`io.easebeam.codec` | 可选外置解码插件 APK（仅提供源码），基于 LGPL FFmpeg 4.4.5 构建，提供 AC-3 / E-AC-3 / DTS / TrueHD / Opus / FLAC 软解及 Matroska 转码桥。 | LGPL-2.1-or-later | [English](./codec/README.md) · [简体中文](./codec/README.zh-CN.md) |
| [`companion/`](./companion) | **逸映配套 App**<br>Android + iOS | KMP + Compose Multiplatform 配套遥控器、加密配对（`companion-v1`）、配置推送与 `direct` 渠道无线 ADB 安装工具。 | Apache-2.0 | [English](./companion/README.md) · [简体中文](./companion/README.zh-CN.md) |
| `domain/` | `:domain` | 供 `:tv` 复用的纯 Kotlin/JVM 共享领域逻辑。 | GNU GPL-3.0 | — |

## 核心特性

- **无广告、无会员**：同一局域网下，手机视频/音乐 App 点击 TV 投屏图标即可直接连接。
- **电视端零外联**：`:tv` 与 `:domain` 源码不含任何外部 `http(s)://` 端点，不采集遥测、不上报崩溃、不检查更新。
- **主应用零捆绑解码器**：`:tv` 的四个 ABI 分包（`arm64-v8a`、`armeabi-v7a`、`x86`、`x86_64`）包含**零** `ffmpeg`/`libav` 二进制；可选软解完全隔离在独立的 [`codec/`](./codec) 插件 APK 中。
- **清晰的多许可证隔离**：`:tv` 采用 GPL-3.0（兼容集成的 AirPlay 组件）；`codec/` 仅提供 LGPL-2.1-or-later 源码与构建脚本；`companion/` 采用 Apache-2.0，仅通过局域网 HTTP/JSON 协议通信，便于上架应用商店。
- **4K HDR 与多协议支持**：覆盖 DLNA HTTP、AirPlay 镜像/音频、SMB/WebDAV/FTP/SFTP/NFS/RTSP 浏览、IPTV（M3U/TXT/TVBox + XMLTV EPG + 回看）、字幕、缩略图与断点续播。

## 快速开始

### 环境要求

- **JDK 17**（推荐 Temurin）
- **Android SDK**（含 `compileSdk 34`、build-tools `34.0.0`）
- **Android NDK `27.0.12077973`** 与 **CMake `3.22.1`**（用于 `:tv` 原生 AirPlay 与 `codec/` 构建）
- **Git** 位于 `PATH`（`:tv` CMake configure 期自动应用第三方补丁需要）
- **Docker** *（可选）*——跨平台一键构建 [`codec/`](./codec) 的推荐方式
- **macOS + Xcode** *（可选）*——仅构建 [`companion/`](./companion) 的 iOS 目标需要

### 配置 SDK 路径

在仓库根目录创建 `local.properties`（或设置 `ANDROID_HOME` 环境变量）：

```properties
sdk.dir=/path/to/android-sdk
```

### 构建与测试

```bash
# 1. 电视端主应用（单元测试 + 四 ABI split debug APK）
./gradlew :domain:test :tv:testDebugUnitTest :tv:assembleDebug

# 2. 可选外置解码包（仅源码策略；推荐 Docker 本地构建）
docker build -t easebeam-codec-builder -f codec/Dockerfile codec/
docker run --rm -v "$PWD:/workspace" easebeam-codec-builder

# 3. 配套遥控 App（独立 Gradle 工程）
cd companion
./gradlew -Peasebeam.useCnMirrors=false :composeApp:testDebugUnitTest :feature-installer:testDebugUnitTest
./gradlew -Peasebeam.useCnMirrors=false :androidApp:assembleStoreDebug :androidApp:assembleDirectDebug
```

> Windows PowerShell 下请使用 `.\gradlew.bat`，Docker 挂载参数改为 `"${PWD}:/workspace"`。

各应用安装、配置、遥控键位、变体差异与限制请见对应子目录文档：
- [`tv/README.zh-CN.md`](./tv/README.zh-CN.md) — 电视端接收器与播放器
- [`codec/README.zh-CN.md`](./codec/README.zh-CN.md) — 外置解码包
- [`companion/README.zh-CN.md`](./companion/README.zh-CN.md) — 配套遥控与配置 App

## 安全与隐私

- **纯局域网通信**：投屏、设备发现（SSDP/mDNS）与配套配对（`companion-v1`）均仅在局域网内完成。
- **零硬编码密钥**：`local.properties`、签名 keystore、本地开发证书及预编译解码产物（`codec/out/`）均被 `.gitignore` 排除。
- **外置解码包 TOFU 信任**：主应用加载 `io.easebeam.codec` 前需在「设置 → 解码包」核对 SHA-256 签名指纹并显式信任。
- **专利声明**：主应用与解码包均不授予 HEVC、DTS、Dolby AC-3/E-AC-3 等标准的专利许可；若自行分发二进制，请结合所在地区评估相关合规义务。

## 已知限制

- **默认无认证投屏**：与常见 DLNA/AirPlay 接收端一致，同网段设备可直接投屏，适合家庭可信局域网，不建议用于公共 Wi-Fi。
- **不支持 Miracast 镜像**（依赖系统 ROM 级 sink 支持）。
- **不支持 4K AV1 软解**（FFmpeg 4.4.5 不内置 `dav1d`，32 位 `armeabi-v7a` 电视芯片也无法实时软解）。
- **FairPlay DRM 与 AirPlay 边界**：加密内容（如 Apple TV+）不可投屏；完整限制与 `playfair` 披露见 [`tv/README.zh-CN.md`](./tv/README.zh-CN.md)。
- **不分发预编译解码包**：如需在固件缺解码器的设备上播放 AC-3/E-AC-3/DTS/TrueHD，请自行本地构建 [`codec/`](./codec)。

## 致谢

逸映基于以下优秀的开源项目与字体资源构建，特此致谢：

| 分类 | 项目 | 许可证 |
| --- | --- | --- |
| AirPlay 协议栈 | [UxPlay](https://github.com/FDH2/UxPlay) · [playfair](https://github.com/EstebanKubata/playfair) · [libplist](https://github.com/libimobiledevice/libplist) · [OpenSSL](https://github.com/openssl/openssl) · [llhttp](https://github.com/nodejs/llhttp) | GPL-3.0 / LGPL-2.1 / Apache-2.0 / MIT |
| 可选外置解码包 | [FFmpeg 4.4.5](https://github.com/FFmpeg/FFmpeg)（仅提供源码与构建脚本） | LGPL-2.1-or-later |
| 播放与 Android 核心 | [AndroidX Media3 / ExoPlayer](https://github.com/androidx/media) · [LibRtmp-Client-for-Android](https://github.com/ant-media/LibRtmp-Client-for-Android) · [Room](https://developer.android.com/training/data-storage/room) · [OkHttp](https://github.com/square/okhttp) · [desugar_jdk_libs](https://github.com/google/desugar_jdk_libs) | Apache-2.0 |
| 局域网协议库 | [SMBJ](https://github.com/hierynomus/smbj) · [dcerpc](https://github.com/rapid7/dcerpc) · [Apache Commons Net](https://github.com/apache/commons-net) · [SSHJ](https://github.com/hierynomus/sshj) · [nfs-client-java](https://github.com/EMCECS/nfs-client-java) | Apache-2.0 / MIT |
| 配套遥控（KMP） | [Kotlin Multiplatform](https://github.com/JetBrains/kotlin) · [Compose Multiplatform](https://github.com/JetBrains/compose-multiplatform) · [Ktor](https://github.com/ktorio/ktor) · [kotlinx.coroutines](https://github.com/Kotlin/kotlinx.coroutines) · [kotlinx.serialization](https://github.com/Kotlin/kotlinx.serialization) | Apache-2.0 |
| 字体 | 小米 [MiSans](https://hyperos.mi.com/font/)（已按许可协议在应用内注明） | MiSans 许可协议 |

同时感谢所有参与实机测试、反馈问题与提出建议的朋友。

## 作者与联系方式

- **作者：** [Mr.Pora](mailto:mrpora@163.com) · Agent 开发工程师 / Vibe Coding 深度用户
- **GitHub 主页：** [https://github.com/Mrpora](https://github.com/Mrpora)

## 许可证

- 仓库根、`:tv` 与 `:domain`：**GNU GPL-3.0** — 见 [`LICENSE`](./LICENSE)。
- `codec/`（`io.easebeam.codec`）：**LGPL-2.1-or-later** — 见 [`codec/pack/src/main/assets/COPYING.LGPLv2.1`](./codec/pack/src/main/assets/COPYING.LGPLv2.1) 与 [`codec/pack/src/main/assets/NOTICE.txt`](./codec/pack/src/main/assets/NOTICE.txt)。
- `companion/`：**Apache-2.0** — 见 [`companion/LICENSE`](./companion/LICENSE)。
- `:tv` 内置第三方声明：[`tv/src/main/assets/licenses/THIRD_PARTY_NOTICES.txt`](./tv/src/main/assets/licenses/THIRD_PARTY_NOTICES.txt)。
