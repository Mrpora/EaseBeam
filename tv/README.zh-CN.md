<p align="center">
  <img src="../.github/assets/easebeam-logo.svg" alt="逸映 Logo" width="84">
</p>

<h1 align="center">逸映 TV（<code>io.easebeam</code>）</h1>

<p align="center">
  <a href="./README.md">English</a> | <strong>简体中文</strong>
</p>

基于 Kotlin（纯代码 UI、极少 XML）、Media3/ExoPlayer、Room 与原生 AirPlay 构建的 Android TV / 投影仪投屏接收端与本地媒体播放器。

← 返回 [EaseBeam 仓库主页](../README.zh-CN.md)

> 初衷很简单：不想再忍受广告和会员限制，打造一款**无广告、无会员、零外联且功能强大的投影/电视投屏 + 全能播放 App**。

<p align="center">
  <img src="../.github/assets/tv-splash-home.gif" alt="逸映 TV 开屏动画与首页导航" width="49%">
  <img src="../.github/assets/tv-cast-playback.gif" alt="逸映 TV 投屏起播与 OSD" width="49%">
</p>
<p align="center">
  <img src="../.github/assets/tv-home.png" alt="逸映 TV 首页待机界面" width="49%">
  <img src="../.github/assets/tv-player-drawer.png" alt="逸映 TV 播放页菜单抽屉" width="49%">
</p>

## 主要功能

- **DLNA / UPnP 投屏接收**：通过 SSDP 自动发现（`AVTransport` + `RenderingControl`），支持播放/暂停/拖动进度/音量/倍速、自然播完自动退出及最近观看同步。
- **AirPlay 接收**：内置基于 UxPlay 的原生 AirPlay 镜像与 RAOP 音频接收（支持自检诊断与会话抢占）。
- **局域网媒体浏览与播放**：支持 SMB（`smbj` + `dcerpc` 自动扫描共享，自动过滤隐藏/管理共享）、WebDAV、FTP、SFTP、NFS、RTSP 及 DLNA MediaServer 浏览与凭据保存。
- **IPTV 直播**：支持 M3U、TXT（`#genre#`）与 TVBox/FongMi JSON 订阅、XMLTV EPG（`.xml` / `.xml.gz`）、回看模板、换线与组播提示。
- **字幕与音轨**：支持内嵌与外挂字幕（`.srt`/`.ass`/`.vtt` 等）、默认优先中文轨、字幕大小/颜色实时调节及音轨切换。
- **历史记录、续播与缩略图**：基于 Room 的最近播放与断点续播、64 MB LRU 磁盘缓存（含 24 小时负缓存过期机制），并对 ExoPlayer 播放流提供 API 24+ `PixelCopy` 播中帧封面兜底。
- **4K HDR 播放**：针对 32 位低内存电视设备收紧 `DefaultLoadControl`（16 MB 目标缓冲）。安装并信任可选外置 [`codec/`](../codec) 解码包后，通过 `CodecPackAudioRenderer` 软解 AC-3 / E-AC-3 / DTS / TrueHD 等音轨，同时保留 4K HEVC 系统硬解；视频格式不支持时自动走 Matroska 兼容兜底（`StreamCompatPlayer`）。
- **配套遥控接口（`companion-v1`）**：提供局域网加密配对、遥控按键与配置读写接口，供 [`companion/`](../companion) 使用。
- **开机自启与自定义设备名**：支持开关开机自启及自定义接收端名称（默认 `逸映-xxxx`）。

## 遥控器按键说明（点播 / 投屏）

| 按键 | 功能 |
| --- | --- |
| `确认 (OK)` | 播放 / 暂停（错误态下重试） |
| `左` / `右` | 阶梯快退 / 快进 |
| `上` | 加速播放 |
| `下` | 减速播放 |
| `菜单 (Menu)` | 打开抽屉（字幕、音轨、播放列表、字幕样式） |
| `返回 (Back)` | 停止播放 / 退出播放器 |

## 工具链与钉死版本

| 项目 | 版本 |
| --- | --- |
| `minSdk` / `targetSdk` / `compileSdk` | `21` / `28` / `34` |
| JDK | `17` |
| Gradle / AGP / Kotlin / KSP | `8.12` / `8.2.2` / `1.9.22` / `1.9.22-1.0.17` |
| Media3 / ExoPlayer | `1.3.1` |
| Room | `2.6.1` |
| NDK / CMake | `27.0.12077973` / `3.22.1` |
| ABI 分包 | `arm64-v8a`、`armeabi-v7a`、`x86`、`x86_64` |

> **请勿随意升级 NDK / CMake / SDK 钉死版本**——原生 AirPlay 补丁管线与 `minSdk 21` 兼容依赖当前版本组合。

## 构建与安装

请在**仓库根目录**执行：

```bash
# 运行单元测试（:domain + :tv）
./gradlew :domain:test :tv:testDebugUnitTest

# 构建四 ABI split debug APK
./gradlew :tv:assembleDebug
# 产物：tv/build/outputs/apk/debug/tv-<abi>-debug.apk

# 升级安装到电视 / 投影仪（保留用户数据）
adb connect <设备IP>:5555
adb install -r tv/build/outputs/apk/debug/tv-armeabi-v7a-debug.apk
```

请根据设备架构选择对应 APK（现代 64 位盒子用 `arm64-v8a`，32 位投影仪/老电视用 `armeabi-v7a`，模拟器用 `x86`/`x86_64`）。

### 校验主包零捆绑解码器

每个 split APK 只能包含 `lib/<abi>/libairplay.so` 与 `lib/<abi>/librtmp-jni.so`（来自 `media3-datasource-rtmp`，Apache-2.0），必须包含**零** `ffmpeg`/`libav` 条目：

```bash
unzip -l tv/build/outputs/apk/debug/tv-armeabi-v7a-debug.apk | grep '\.so$'
```

## 可选：外置解码包

如果电视/投影仪固件缺少 AC-3、E-AC-3、DTS、TrueHD 等音频解码器，请自行构建并安装 [`codec/`](../codec)（`io.easebeam.codec`），然后在逸映 TV 的 **设置 → 解码包** 中核对 SHA-256 签名指纹并显式点击信任启用（TOFU 固定）。

## 已知限制

- **默认局域网无认证**：仅适用于家庭可信局域网，请勿在公共 Wi-Fi 下使用。
- **不支持 Miracast**：安卓系统级镜像依赖 ROM 层 sink 支持。
- **AirPlay 边界**：
  - FairPlay DRM 加密内容（如 Apple TV+）不会向第三方接收端发流。
  - 纯音频模式不做 DACP 音量回控；约 0.25s 操作延迟为 ALAC 链路固有特性。
  - 不支持 `/play` 直投 HLS/YouTube 视频地址（请使用屏幕镜像）。
  - 刻意不声明 4K/H.265 镜像能力。
  - 镜像/音频接收期间不支持后台化，按返回键即结束会话。
  - 发送端元数据不含进度时，纯音频态不显示进度/时长。
  - `playfair`（AirPlay 镜像握手指纹依赖）上游自认存在法律灰色地带，分发二进制前请自行评估。
- **海思 sideband 缩略图边界**：走 `StreamCompatPlayer`（Matroska 视频兜底）时，部分硬件 overlay 机型绕过 Android `BufferQueue`，`PixelCopy` 会返回 `ERROR_SOURCE_NO_DATA`。仅音频不支持的 4K MKV 在安装并信任外置解码包后会直接留在 ExoPlayer 内播放，缩略图可正常生成。
- **4K AV1**：FFmpeg 4.4.5 不支持 4K AV1 软解。
- **界面语言**：当前界面文案统一为简体中文（`tv/src/main/res/values/strings.xml`）。

## 安全与隐私

- Kotlin/Java 源码零外部 `http(s)://` 端点（唯一 XML 字面量为从不发起请求的 SOAP 命名空间 `schemas.xmlsoap.org`）。
- 无统计、无广告、无云账号。
- `tv/src/main/cpp/third_party/` 第三方源码保持原样，本地补丁统一放在 `tv/src/main/cpp/third_party/patches/`。

## 致谢

感谢 [UxPlay](https://github.com/FDH2/UxPlay)、[playfair](https://github.com/EstebanKubata/playfair)、[libplist](https://github.com/libimobiledevice/libplist)、[OpenSSL](https://github.com/openssl/openssl)、[llhttp](https://github.com/nodejs/llhttp)、[AndroidX Media3 / ExoPlayer](https://github.com/androidx/media)、[LibRtmp-Client-for-Android](https://github.com/ant-media/LibRtmp-Client-for-Android)、[Room](https://developer.android.com/training/data-storage/room)、[SMBJ](https://github.com/hierynomus/smbj)、[dcerpc](https://github.com/rapid7/dcerpc)、[OkHttp](https://github.com/square/okhttp)、[Apache Commons Net](https://github.com/apache/commons-net)、[SSHJ](https://github.com/hierynomus/sshj)、[nfs-client-java](https://github.com/EMCECS/nfs-client-java)、[desugar_jdk_libs](https://github.com/google/desugar_jdk_libs) 以及小米 [MiSans](https://hyperos.mi.com/font/) 字体等开源项目与资源。

## 作者与联系方式

- **作者：** [Mr.Pora](mailto:mrpora@163.com) · Agent 开发工程师 / Vibe Coding 深度用户
- **GitHub 主页：** [https://github.com/Mrpora](https://github.com/Mrpora)

## 许可证

**GNU GPL-3.0** — 见 [`../LICENSE`](../LICENSE) 及内置第三方声明 [`src/main/assets/licenses/THIRD_PARTY_NOTICES.txt`](./src/main/assets/licenses/THIRD_PARTY_NOTICES.txt)。
