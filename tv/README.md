<p align="center">
  <img src="../.github/assets/easebeam-logo.svg" alt="EaseBeam logo" width="84">
</p>

<h1 align="center">EaseBeam TV (<code>io.easebeam</code>)</h1>

<p align="center">
  <strong>English</strong> | <a href="./README.zh-CN.md">简体中文</a>
</p>

Android TV and projector casting receiver & local media player built with Kotlin (pure programmatic UI, minimal XML), Media3/ExoPlayer, Room, and native AirPlay.

← Back to [EaseBeam monorepo](../README.md)

> Born out of frustration with ad-heavy, subscription-gated casting apps — built to be an **ad-free, zero-telemetry, all-in-one casting & media playback app** for projectors and Android TVs.

<p align="center">
  <img src="../.github/assets/tv-splash-home.gif" alt="EaseBeam TV splash and home" width="49%">
  <img src="../.github/assets/tv-cast-playback.gif" alt="EaseBeam TV casting playback" width="49%">
</p>
<p align="center">
  <img src="../.github/assets/tv-home.png" alt="EaseBeam TV home screen" width="49%">
  <img src="../.github/assets/tv-player-drawer.png" alt="EaseBeam TV player drawer menu" width="49%">
</p>

## Features

- **DLNA / UPnP Casting Receiver**: Auto-discovered via SSDP (`AVTransport` + `RenderingControl`), supports play/pause/seek/volume/playback speed, natural-end exit, and play history sync.
- **AirPlay Receiver**: Native UxPlay-based AirPlay mirroring and RAOP audio receiver (with self-discovery diagnostics and session preemption).
- **LAN Media Browsing & Playback**: SMB (`smbj` + `dcerpc` auto share discovery, hidden/system shares filtered), WebDAV, FTP, SFTP, NFS, RTSP, and DLNA MediaServer browsing with saved credentials.
- **Live TV (IPTV)**: M3U, TXT (`#genre#`), and TVBox/FongMi JSON sources, XMLTV EPG (`.xml` / `.xml.gz`), catchup templates, line switching, and multicast hints.
- **Subtitles & Tracks**: Embedded and external subtitles (`.srt`/`.ass`/`.vtt` etc.), preferred Chinese track selection, live size/color controls, and audio track switching.
- **History, Resume & Thumbnails**: Room-backed recent playback with automatic resume, 64 MB LRU disk cache with 24-hour negative-cache TTL, and API 24+ `PixelCopy` playback-frame fallback for ExoPlayer streams.
- **4K HDR Playback**: Tuned `DefaultLoadControl` (16 MB target buffer) for low-memory 32-bit TV devices. Automatically uses the optional external [`codec/`](../codec) pack for audio-only software decoding (`CodecPackAudioRenderer`) while keeping 4K HEVC on hardware decoding — or Matroska remux fallback (`StreamCompatPlayer`) when video/container fallback is required.
- **Companion Protocol (`companion-v1`)**: Encrypted local pairing, remote control, and config sync endpoint for [`companion/`](../companion).
- **Boot Auto-Start & Custom Name**: Toggleable start-on-boot and editable receiver name (default `逸映-xxxx`).

## Remote Control Keymap

| Key | Action (VOD / Cast) |
| --- | --- |
| `OK` | Play / Pause (Retry on error) |
| `Left` / `Right` | Stepped seek |
| `Up` | Speed up playback |
| `Down` | Speed down playback |
| `Menu` | Open drawer (subtitles, audio tracks, playlist, subtitle style) |
| `Back` | Stop playback / exit player |

## Toolchain & Pinned Versions

| Item | Version |
| --- | --- |
| `minSdk` / `targetSdk` / `compileSdk` | `21` / `28` / `34` |
| JDK | `17` |
| Gradle / AGP / Kotlin / KSP | `8.12` / `8.2.2` / `1.9.22` / `1.9.22-1.0.17` |
| Media3 / ExoPlayer | `1.3.1` |
| Room | `2.6.1` |
| NDK / CMake | `27.0.12077973` / `3.22.1` |
| ABI Splits | `arm64-v8a`, `armeabi-v7a`, `x86`, `x86_64` |

> **Do not upgrade pinned NDK/CMake/SDK versions casually** — the native AirPlay patch pipeline and `minSdk 21` desugaring depend on them.

## Build & Install

Run commands from the **repository root**:

```bash
# Unit tests (:domain + :tv)
./gradlew :domain:test :tv:testDebugUnitTest

# Build 4-ABI split debug APKs
./gradlew :tv:assembleDebug
# Output: tv/build/outputs/apk/debug/tv-<abi>-debug.apk

# Install onto a TV / projector (preserves user data)
adb connect <DEVICE_IP>:5555
adb install -r tv/build/outputs/apk/debug/tv-armeabi-v7a-debug.apk
```

Use the matching ABI APK for your device (`arm64-v8a` for modern 64-bit boxes, `armeabi-v7a` for 32-bit projectors/TVs, `x86`/`x86_64` for emulators).

### Verify Zero Bundled Decoders

Each split APK must contain **only** `lib/<abi>/libairplay.so` and `lib/<abi>/librtmp-jni.so` (Apache-2.0 from `media3-datasource-rtmp`), with zero `ffmpeg`/`libav` entries:

```bash
unzip -l tv/build/outputs/apk/debug/tv-armeabi-v7a-debug.apk | grep '\.so$'
```

## Optional External Codec Pack

If your TV firmware lacks decoders for AC-3, E-AC-3, DTS, TrueHD, or other formats, build and install [`codec/`](../codec) (`io.easebeam.codec`), then open **Settings → 解码包 (Codec Pack)** inside EaseBeam TV to inspect its SHA-256 signing fingerprint and explicitly enable trust (TOFU pinning).

## Known Limitations

- **Zero-auth LAN casting**: Suitable for trusted home networks only; do not expose on public/shared Wi-Fi.
- **No Miracast**: Android Miracast sink requires system/ROM integration.
- **AirPlay boundaries**:
  - FairPlay DRM apps (e.g., Apple TV+) do not emit video streams to third-party receivers.
  - No DACP reverse volume sync in audio-only mode; ~0.25s control latency is inherent to ALAC.
  - No `/play` HLS/YouTube direct URL casting (use screen mirroring instead).
  - 4K/H.265 mirroring is intentionally not advertised.
  - No background playback while mirroring/audio receiving; pressing `Back` ends the session.
  - Audio-only mode may not display progress/duration when sender metadata omits it.
  - `playfair` (FairPlay handshake dependency inside vendored AirPlay) has an upstream-acknowledged unclear legal status; review before distributing binaries.
- **Hardware sideband thumbnail limit**: Devices whose firmware video player bypasses Android's `BufferQueue` return `ERROR_SOURCE_NO_DATA` for `PixelCopy` during `StreamCompatPlayer` (Matroska fallback) playback. Audio-only fallback files (e.g., 4K HEVC + AC-3/E-AC-3) stay inside ExoPlayer when the external codec pack is trusted, so thumbnails work normally there.
- **4K AV1**: Not software-decoded by FFmpeg 4.4.5.
- **UI language**: Current UI strings are Simplified Chinese (`tv/src/main/res/values/strings.xml`).

## Security & Privacy

- Zero external `http(s)://` endpoints in Kotlin/Java source code (the only XML URI literal is the SOAP namespace `schemas.xmlsoap.org`, which is never fetched).
- No analytics, no ads, no cloud accounts.
- `tv/src/main/cpp/third_party/` upstream sources are preserved unmodified; local fixes live under `tv/src/main/cpp/third_party/patches/`.

## Acknowledgements

Built with [UxPlay](https://github.com/FDH2/UxPlay), [playfair](https://github.com/EstebanKubata/playfair), [libplist](https://github.com/libimobiledevice/libplist), [OpenSSL](https://github.com/openssl/openssl), [llhttp](https://github.com/nodejs/llhttp), [AndroidX Media3 / ExoPlayer](https://github.com/androidx/media), [LibRtmp-Client-for-Android](https://github.com/ant-media/LibRtmp-Client-for-Android), [Room](https://developer.android.com/training/data-storage/room), [SMBJ](https://github.com/hierynomus/smbj), [dcerpc](https://github.com/rapid7/dcerpc), [OkHttp](https://github.com/square/okhttp), [Apache Commons Net](https://github.com/apache/commons-net), [SSHJ](https://github.com/hierynomus/sshj), [nfs-client-java](https://github.com/EMCECS/nfs-client-java), [desugar_jdk_libs](https://github.com/google/desugar_jdk_libs), and Xiaomi's [MiSans](https://hyperos.mi.com/font/en/) font.

## Author & Contact

- **Author:** [Mr.Pora](mailto:mrpora@163.com) · Agent Developer / Vibe Coding Enthusiast
- **GitHub:** [https://github.com/Mrpora](https://github.com/Mrpora)

## License

**GNU GPL-3.0** — see [`../LICENSE`](../LICENSE) and bundled third-party notices in [`src/main/assets/licenses/THIRD_PARTY_NOTICES.txt`](./src/main/assets/licenses/THIRD_PARTY_NOTICES.txt).
