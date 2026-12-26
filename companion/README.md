<p align="center">
  <img src="../.github/assets/easebeam-logo.svg" alt="EaseBeam logo" width="84">
</p>

<h1 align="center">EaseBeam Companion (Android + iOS)</h1>

<p align="center">
  <strong>English</strong> | <a href="./README.zh-CN.md">简体中文</a>
</p>

Cross-platform companion remote control, LAN device discovery, and configuration pusher for **EaseBeam TV**, built with Kotlin Multiplatform (KMP) and Compose Multiplatform.

← Back to [EaseBeam monorepo](../README.md)

<p align="center">
  <img src="../.github/assets/companion-showcase.png" alt="EaseBeam Companion tablet and phone adaptive remote UI" width="95%">
</p>

## Features

- **LAN TV Discovery**: Automatically discovers EaseBeam TV receivers on the same local network (with manual IP entry fallback).
- **Encrypted Pairing (`companion-v1`)**: PIN-based pairing with authenticated encrypted JSON/HTTP communication verified against shared golden vectors.
- **In-App Remote Control**: D-pad navigation, OK, Back, Menu, volume, playback controls, and remote text input (useful for bypassing restricted TV IMEs).
- **One-Click Configuration Sync**: Manage and push saved network sources (SMB/WebDAV/FTP/SFTP/NFS) and IPTV live subscriptions/EPG URLs to selected TV devices.
- **Adaptive Multi-Form-Factor UI**:
  - Single-hand ergonomic layout on phones (portrait & compact landscape)
  - Respects cutouts, punch-holes, and Dynamic Island safe areas
  - Foldable cover screen, tabletop/book half-fold postures, and unfolded inner displays
  - Two-hand layouts for Android tablets and iPad
- **Wireless ADB Installer (`direct` flavor only)**: Optional module to install/update EaseBeam TV and the codec pack over wireless ADB with mirror selection and explicit user copyright disclaimer for the codec pack.

## Module Layout

This directory is an **independent Gradle project** (`EaseBeamCompanion`):

| Path | Description |
| --- | --- |
| `contract/vectors/` | Shared `companion-v1` protocol and cryptography golden test vectors |
| `composeApp/` | Shared KMP business logic, `companion-v1` client, and adaptive Compose UI |
| `feature-installer/` | Android `direct`-flavor-only wireless ADB installer & disclaimer flow |
| `androidApp/` | Android host app with `store` and `direct` product flavors |
| `iosApp/` | iOS Xcode host project wrapping the Kotlin/Native Compose framework |

## Flavor Matrix (Store Compliance)

| Flavor | Target | `feature-installer` / `REQUEST_INSTALL_PACKAGES` |
| --- | --- | --- |
| `store` | Google Play / App Stores | **Excluded** (verified by CI compliance gate) |
| `direct` | Sideloading / Direct distribution | Included (wireless ADB + codec disclaimer) |

> **Why Apache-2.0?** Companion is licensed under **Apache-2.0** (separate from `tv/`'s GPL-3.0) and communicates strictly over the LAN HTTP/JSON `companion-v1` protocol, avoiding licensing conflicts with Apple App Store distribution terms.

## Build & Test

Run commands from the **`companion/` directory**:

### Android

```bash
cd companion

# Unit tests (including companion-v1 golden vectors)
./gradlew -Peasebeam.useCnMirrors=false :composeApp:testDebugUnitTest :feature-installer:testDebugUnitTest

# Build store & direct debug APKs
./gradlew -Peasebeam.useCnMirrors=false :androidApp:assembleStoreDebug :androidApp:assembleDirectDebug
```

> Pass `-Peasebeam.useCnMirrors=true` to prefer Alibaba/Tencent Maven mirrors during resolution.

### iOS (requires macOS + Xcode)

```bash
cd companion
./gradlew -Peasebeam.useCnMirrors=false :composeApp:linkDebugFrameworkIosSimulatorArm64
```

Then open `iosApp/` in Xcode to run on the iOS Simulator or a physical iOS device. `Info.plist` configures `NSLocalNetworkUsageDescription`, `_easebeam._tcp`, and `NSAllowsLocalNetworking` without `NSAllowsArbitraryLoads`.

## Known Limitations

- **iOS build requires macOS/Xcode**: Kotlin/Native iOS frameworks cannot be compiled on Windows or Linux.
- **In-app remote scope**: Controls EaseBeam TV directly over LAN (not a system-wide Bluetooth/IR TV remote).
- **Wireless ADB requires developer options**: The `direct` flavor installer requires ADB over TCP enabled on the target TV/projector.

## Acknowledgements

Built with [Kotlin Multiplatform](https://github.com/JetBrains/kotlin), [Compose Multiplatform](https://github.com/JetBrains/compose-multiplatform), [Ktor](https://github.com/ktorio/ktor), [kotlinx.coroutines](https://github.com/Kotlin/kotlinx.coroutines), and [kotlinx.serialization](https://github.com/Kotlin/kotlinx.serialization).

## Author & Contact

- **Author:** [Mr.Pora](mailto:mrpora@163.com) · Agent Developer / Vibe Coding Enthusiast
- **GitHub:** [https://github.com/Mrpora](https://github.com/Mrpora)

## License

**Apache License 2.0** — see [`LICENSE`](./LICENSE).
