<p align="center">
  <img src="./.github/assets/easebeam-logo.svg" alt="EaseBeam logo" width="96">
</p>

<h1 align="center">EaseBeam (逸映)</h1>

<p align="center">
  <strong>English</strong> | <a href="./README.zh-CN.md">简体中文</a>
</p>

<p align="center">
  <img src="./.github/assets/readme-hero-banner.png" alt="EaseBeam hero banner" width="100%">
</p>

<p align="center">
  <em>Open-source, ad-free, zero-telemetry casting receiver, local media player, and companion remote ecosystem.</em><br>
  <em>Cast lightly, arrive quietly.</em>
</p>

<p align="center">
  <img src="https://img.shields.io/badge/license-GPL--3.0%20%7C%20LGPL--2.1%20%7C%20Apache--2.0-blue" alt="Licenses">
  <img src="https://img.shields.io/badge/Android%20TV-API%2021%2B-3DDC84" alt="Android TV API 21+">
  <img src="https://img.shields.io/badge/Companion-Android%20%2B%20iOS-7F52FF" alt="Companion KMP">
</p>

---

> **Why EaseBeam?** Tired of casting apps packed with splash ads, pop-ups, and paywalls locking basic casting, resolution, or playback speed behind subscriptions? EaseBeam started with a simple promise — **open source, ad-free, no subscriptions, zero outbound traffic** — and has grown into a full-featured **casting receiver + local/network/IPTV playback ecosystem**.

<table align="center">
  <tr>
    <td align="center" width="33%">
      <img src="./.github/assets/feature-cast.png" alt="Instant casting" width="160"><br>
      <strong>Instant Casting</strong><br>
      <sub>DLNA/UPnP + AirPlay</sub>
    </td>
    <td align="center" width="33%">
      <img src="./.github/assets/feature-media.png" alt="All-in-one playback" width="160"><br>
      <strong>All-in-One Playback</strong><br>
      <sub>SMB/WebDAV/FTP/SFTP/NFS/IPTV · 4K HDR</sub>
    </td>
    <td align="center" width="33%">
      <img src="./.github/assets/feature-companion.png" alt="Companion remote" width="160"><br>
      <strong>Companion Remote</strong><br>
      <sub>Android &amp; iOS · Encrypted Pairing</sub>
    </td>
  </tr>
</table>

<p align="center">
  <img src="./.github/assets/tv-splash-home.gif" alt="EaseBeam TV splash and home navigation" width="49%">
  <img src="./.github/assets/tv-cast-playback.gif" alt="EaseBeam TV DLNA casting and OSD playback" width="49%">
</p>
<p align="center">
  <img src="./.github/assets/companion-showcase.png" alt="EaseBeam Companion tablet and phone adaptive layout" width="90%">
</p>

## Applications

| Directory | App / Package ID | Description | License | Docs |
| --- | --- | --- | --- | --- |
| [`tv/`](./tv) | **EaseBeam TV**<br>`io.easebeam` | Android TV / projector casting receiver (DLNA/UPnP + AirPlay), LAN media browser, IPTV/live player, and local playback engine. | GNU GPL-3.0 | [English](./tv/README.md) · [简体中文](./tv/README.zh-CN.md) |
| [`codec/`](./codec) | **EaseBeam Codec Pack**<br>`io.easebeam.codec` | Optional external decoder plugin APK (source-only policy) built from LGPL FFmpeg 4.4.5 for AC-3, E-AC-3, DTS, TrueHD, Opus, FLAC, and Matroska remuxing. | LGPL-2.1-or-later | [English](./codec/README.md) · [简体中文](./codec/README.zh-CN.md) |
| [`companion/`](./companion) | **EaseBeam Companion**<br>Android + iOS | KMP + Compose Multiplatform remote control, encrypted pairing (`companion-v1`), config pusher, and optional `direct` wireless ADB installer. | Apache-2.0 | [English](./companion/README.md) · [简体中文](./companion/README.zh-CN.md) |
| `domain/` | `:domain` | Shared pure Kotlin/JVM domain logic used by `:tv`. | GNU GPL-3.0 | — |

## Key Highlights

- **No Ads, No Subscriptions**: Works directly with mobile video/music apps' TV cast buttons on your home Wi-Fi.
- **Zero Outbound Traffic on TV**: `:tv` and `:domain` source code contains no external `http(s)://` endpoints and sends no analytics, crash reports, or update checks.
- **Zero Bundled Decoder Binaries in `:tv`**: All four split APKs (`arm64-v8a`, `armeabi-v7a`, `x86`, `x86_64`) contain zero `ffmpeg`/`libav` binaries. Optional software audio/remux decoding lives strictly in the separate [`codec/`](./codec) APK.
- **Clean License Separation**: `:tv` stays GPL-3.0 (required by vendored AirPlay components), `codec/` ships LGPL-2.1-or-later source and build scripts only, and `companion/` is Apache-2.0 communicating strictly over the LAN HTTP/JSON protocol for app store compatibility.
- **4K HDR & Multi-Protocol Ready**: Supports DLNA HTTP, AirPlay mirroring/audio, SMB/WebDAV/FTP/SFTP/NFS/RTSP browsing, IPTV (M3U/TXT/TVBox + XMLTV EPG + catchup), subtitles, thumbnails, and playback resume.

## Quick Start

### Prerequisites

- **JDK 17** (Temurin recommended)
- **Android SDK** with `compileSdk 34` and build-tools `34.0.0`
- **Android NDK `27.0.12077973`** and **CMake `3.22.1`** (required for `:tv` native AirPlay build and `codec/`)
- **Git** on `PATH` (required by `:tv`'s CMake patch step)
- **Docker** *(optional)* — easiest way to build [`codec/`](./codec) cross-platform
- **macOS + Xcode** *(optional)* — required only to build the iOS target of [`companion/`](./companion)

### Configure SDK Path

Create `local.properties` at the repository root (or set `ANDROID_HOME`):

```properties
sdk.dir=/path/to/android-sdk
```

### Build & Test

```bash
# 1. Main TV app (unit tests + 4-ABI split debug APKs)
./gradlew :domain:test :tv:testDebugUnitTest :tv:assembleDebug

# 2. Optional external codec pack (source-only; build locally with Docker)
docker build -t easebeam-codec-builder -f codec/Dockerfile codec/
docker run --rm -v "$PWD:/workspace" easebeam-codec-builder

# 3. Companion app (independent Gradle project)
cd companion
./gradlew -Peasebeam.useCnMirrors=false :composeApp:testDebugUnitTest :feature-installer:testDebugUnitTest
./gradlew -Peasebeam.useCnMirrors=false :androidApp:assembleStoreDebug :androidApp:assembleDirectDebug
```

> On Windows PowerShell, use `.\gradlew.bat` and `"${PWD}:/workspace"` for Docker volume mounts.

See each application's README for installation, configuration, remote keymaps, and flavor details:
- [`tv/README.md`](./tv/README.md) — TV Receiver & Player
- [`codec/README.md`](./codec/README.md) — External Codec Pack
- [`companion/README.md`](./companion/README.md) — Companion Remote & Config App

## Security & Privacy

- **LAN-only TV receiver**: All streaming, discovery (SSDP/mDNS), and companion pairing (`companion-v1`) happen strictly on your local network.
- **No hardcoded secrets or signing keys**: `local.properties`, keystores, self-signed dev certs, and prebuilt codec binaries (`codec/out/`) are excluded from version control.
- **TOFU trust for external codec pack**: The TV app verifies and pins the SHA-256 signing fingerprint of `io.easebeam.codec` after explicit user approval in Settings → Codec Pack.
- **Patent notice**: Neither the TV app nor the codec pack grants patent licenses for HEVC, DTS, Dolby AC-3/E-AC-3, or other codec standards. Evaluate applicable obligations before distributing binaries.

## Known Limitations

- **Zero-auth casting by default**: Like standard DLNA/AirPlay receivers, any device on the same LAN can cast to `:tv`. Recommended for trusted home networks, not public/shared Wi-Fi.
- **Miracast is not supported** (requires ROM-level sink support).
- **4K AV1 software decode** is not supported in FFmpeg 4.4.5 and is impractical on 32-bit `armeabi-v7a` TV chipsets.
- **FairPlay DRM & AirPlay details**: DRM-protected apps (e.g., Apple TV+) cannot be cast; see [`tv/README.md`](./tv/README.md) for the full list of AirPlay limitations and legal disclosure regarding `playfair`.
- **No prebuilt codec binaries distributed**: Users compile [`codec/`](./codec) locally if they need software decoding for codecs missing from device firmware.

## Acknowledgements

EaseBeam is built with the following open-source projects and resources:

| Category | Project | License |
| --- | --- | --- |
| AirPlay | [UxPlay](https://github.com/FDH2/UxPlay) · [playfair](https://github.com/EstebanKubata/playfair) · [libplist](https://github.com/libimobiledevice/libplist) · [OpenSSL](https://github.com/openssl/openssl) · [llhttp](https://github.com/nodejs/llhttp) | GPL-3.0 / LGPL-2.1 / Apache-2.0 / MIT |
| Optional Codec Pack | [FFmpeg 4.4.5](https://github.com/FFmpeg/FFmpeg) (source-only build scripts) | LGPL-2.1-or-later |
| Media & Android | [AndroidX Media3 / ExoPlayer](https://github.com/androidx/media) · [LibRtmp-Client-for-Android](https://github.com/ant-media/LibRtmp-Client-for-Android) · [Room](https://developer.android.com/training/data-storage/room) · [OkHttp](https://github.com/square/okhttp) · [desugar_jdk_libs](https://github.com/google/desugar_jdk_libs) | Apache-2.0 |
| LAN Protocols | [SMBJ](https://github.com/hierynomus/smbj) · [dcerpc](https://github.com/rapid7/dcerpc) · [Apache Commons Net](https://github.com/apache/commons-net) · [SSHJ](https://github.com/hierynomus/sshj) · [nfs-client-java](https://github.com/EMCECS/nfs-client-java) | Apache-2.0 / MIT |
| Companion (KMP) | [Kotlin Multiplatform](https://github.com/JetBrains/kotlin) · [Compose Multiplatform](https://github.com/JetBrains/compose-multiplatform) · [Ktor](https://github.com/ktorio/ktor) · [kotlinx.coroutines](https://github.com/Kotlin/kotlinx.coroutines) · [kotlinx.serialization](https://github.com/Kotlin/kotlinx.serialization) | Apache-2.0 |
| Typography | [MiSans](https://hyperos.mi.com/font/en/) by Xiaomi (attributed in-app per MiSans license) | MiSans License |

Thanks as well to everyone who tests builds, reports issues, and shares feedback.

## Author & Contact

- **Author:** [Mr.Pora](mailto:mrpora@163.com) · Agent Developer / Vibe Coding Enthusiast
- **GitHub:** [https://github.com/Mrpora](https://github.com/Mrpora)

## License

- Repository root, `:tv`, and `:domain`: **GNU GPL-3.0** — see [`LICENSE`](./LICENSE).
- `codec/` (`io.easebeam.codec`): **LGPL-2.1-or-later** — see [`codec/pack/src/main/assets/COPYING.LGPLv2.1`](./codec/pack/src/main/assets/COPYING.LGPLv2.1) and [`codec/pack/src/main/assets/NOTICE.txt`](./codec/pack/src/main/assets/NOTICE.txt).
- `companion/`: **Apache-2.0** — see [`companion/LICENSE`](./companion/LICENSE).
- Third-party notices bundled in `:tv`: [`tv/src/main/assets/licenses/THIRD_PARTY_NOTICES.txt`](./tv/src/main/assets/licenses/THIRD_PARTY_NOTICES.txt).
