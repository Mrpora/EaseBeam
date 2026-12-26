<p align="center">
  <img src="../.github/assets/easebeam-logo.svg" alt="逸映 Logo" width="84">
</p>

<h1 align="center">逸映外置解码包（<code>io.easebeam.codec</code>）</h1>

<p align="center">
  <a href="./README.md">English</a> | <strong>简体中文</strong>
</p>

逸映 TV 的可选外置解码插件 APK（无桌面图标与界面）。基于上游 **LGPL-2.1-or-later FFmpeg 4.4.5** 动态链接库与本方原生桥（`libeasebeam_codec.so`）构建。

← 返回 [EaseBeam 仓库主页](../README.zh-CN.md)

## 仅提供源码策略

本仓库**仅提供**源码、FFmpeg 最小补丁、`Dockerfile` 与可复现构建脚本。预编译 `.so`（`codec/out/`）及 APK 产物均已加入 `.gitignore`，**不随仓库提交或分发**。

## 设计目的

部分 Android TV / 投影仪固件缺少 AC-3、E-AC-3、DTS、TrueHD 等音频解码库。将 FFmpeg 隔离在独立、可替换的插件 APK 中，可同时保证：

1. **主应用 `:tv` 零捆绑解码二进制**。
2. **LGPL-2.1-or-later 动态链接可替换性**：用户可随时自行重编并替换 `io.easebeam.codec`。
3. **TOFU 签名固定信任**：逸映 TV 在「设置 → 解码包」中展示已安装 APK 的 SHA-256 签名指纹，仅在用户显式确认信任后才允许加载。

## 目录结构

| 路径 | 说明 |
| --- | --- |
| `Dockerfile` | 可复现构建容器镜像（JDK 17 + Android SDK 34 + NDK `27.0.12077973`） |
| `ffmpeg/build.sh` | 下载并校验 FFmpeg 4.4.5、应用补丁、交叉编译共享库并编译 `libeasebeam_codec.so` |
| `ffmpeg/patches/` | 对 FFmpeg 4.4.5 的最小本地补丁（`matroskadec` 与 `matroskaenc`） |
| `bridge/easebeam_codec.c` | 原生 JNI 桥源码（含 Matroska 转码桥与纯音频 PCM 软解桥） |
| `pack/` | 独立 APK Gradle 模块（`io.easebeam.codec`，内置 `COPYING.LGPLv2.1` 与 `NOTICE.txt`） |
| `out/<abi>/` | 本地编译产物（已加入 `.gitignore`，由 `build.sh` 生成） |

## 原生桥能力

`io.easebeam.codec.Bridge` 提供两套模式：

1. **纯音频 PCM 软解桥**（供 ExoPlayer `CodecPackAudioRenderer` 调用）：
   - 将 `ac3`、`eac3`、`dts`/`dca`、`truehd`、`mlp`、`opus`、`flac`、`mp2`、`alac`、`vorbis`、`aac` 经 `libswresample` 解码并下混为交错立体声 `PCM 16-bit LE`。
   - **4K HEVC 视频继续走系统硬解**，同时覆盖**直播**（HLS / MPEG-TS / RTSP）与**点播**（MKV / MP4 / SMB / DLNA）。
   - 接口：`audioOpen`、`audioDecode`、`audioFlush`、`audioGetSampleRate`、`audioGetChannels`、`audioClose`。
2. **Matroska 转码桥**（供 `StreamCompatPlayer` 兼容兜底调用）：
   - 通过带鉴权 token 的本机回环 socket（`transcodeWithToken`）读取 Matroska 分片，视频 ES 原样直通、所选音轨转码为 48 kHz 立体声 AAC、内嵌字幕原样透传。
   - 接口：`version`、`transcode`、`transcodeWithToken`、`stop`。

## FFmpeg 构建配置

- **上游源码**：`https://ffmpeg.org/releases/ffmpeg-4.4.5.tar.xz`
- **SHA-256**：`f9514e0d3515aee5a271283df71636e1d1ff7274b15853bcd84e144be416ab07`（由 `ffmpeg/build.sh` 自动校验）
- **合规参数**：`--enable-shared --disable-static --disable-gpl --disable-nonfree --disable-everything`
- **已启用**：Matroska 解复用/封装、AAC 编码、音频解码器（`dca`、`ac3`、`eac3`、`mlp`、`truehd`、`aac`、`alac`、`flac`、`opus`、`vorbis`、`mp3`、`mp2`、`pcm_*`）及对应 parser。
- **已禁用**：`avdevice`、`avfilter`、`swscale`、网络协议、CLI 程序与文档。
- **本地补丁（`ffmpeg/patches/`）**：
  - `0001-matroskadec-ignore-unknown-tracks.patch`：忽略分片 cluster 内未选中的轨道块，避免返回 `AVERROR_INVALIDDATA` 丢流。
  - `0002-matroskaenc-subtitles-simpleblock-and-live-duration.patch`：字幕块改写为 SimpleBlock 并在已知时长时保留 Duration。

## 构建方法

### 方式一：Docker 构建（推荐，跨平台免配 NDK）

请在**仓库根目录**执行：

```bash
# 构建工具镜像（仅含构建工具，不含任何 FFmpeg 二进制）
docker build -t easebeam-codec-builder -f codec/Dockerfile codec/

# 一键编译双 ABI（armeabi-v7a + x86）并打包 APK
docker run --rm -v "$PWD:/workspace" easebeam-codec-builder

# Windows PowerShell 请将挂载参数改为：
# docker run --rm -v "${PWD}:/workspace" easebeam-codec-builder

# 可选：仅构建真机 armeabi-v7a
docker run --rm -e ABIS=armeabi-v7a -v "$PWD:/workspace" easebeam-codec-builder
```

> 若宿主存在 `local.properties`，容器启动时会自动临时备份并在退出时恢复。

### 方式二：本机 NDK 构建

依赖 Android NDK `27.0.12077973`、JDK 17、`curl`、`patch`、`make`、`tar`/`xz`：

```bash
export ANDROID_NDK_ROOT=/path/to/android-ndk-27.0.12077973
./codec/ffmpeg/build.sh                      # 默认 armeabi-v7a x86
# ABIS=armeabi-v7a ./codec/ffmpeg/build.sh   # 仅真机 ABI
./gradlew :codecpack:assembleDebug :codecpack:assembleRelease
```

## 产物与安装

- `codec/pack/build/outputs/apk/debug/codecpack-debug.apk`：自带 debug 签名，可直接安装自用：
  ```bash
  adb install -r codec/pack/build/outputs/apk/debug/codecpack-debug.apk
  ```
- `codec/pack/build/outputs/apk/release/codecpack-release-unsigned.apk`：未签名包，安装前须用自己的 keystore 经 `apksigner` 签名。

安装后打开逸映 TV 的 **设置 → 解码包**，核对 SHA-256 指纹并点击信任启用。

## 致谢

基于上游 [FFmpeg 4.4.5](https://ffmpeg.org/)（LGPL-2.1-or-later）与 Android NDK 工具链构建。

## 作者与联系方式

- **作者：** [Mr.Pora](mailto:mrpora@163.com) · Agent 开发工程师 / Vibe Coding 深度用户
- **GitHub 主页：** [https://github.com/Mrpora](https://github.com/Mrpora)

## 许可证与专利声明

- **LGPL-2.1-or-later** — 全文见 [`pack/src/main/assets/COPYING.LGPLv2.1`](./pack/src/main/assets/COPYING.LGPLv2.1)，组件说明见 [`pack/src/main/assets/NOTICE.txt`](./pack/src/main/assets/NOTICE.txt)。
- **专利声明**：本解码包与逸映 TV 均不授予 HEVC、DTS、Dolby AC-3/E-AC-3 等标准的专利许可；若需分发二进制，请结合所在地区评估相关合规义务。
