<p align="center">
  <img src="../.github/assets/easebeam-logo.svg" alt="逸映 Logo" width="84">
</p>

<h1 align="center">逸映配套 App（Android + iOS）</h1>

<p align="center">
  <a href="./README.md">English</a> | <strong>简体中文</strong>
</p>

面向 **逸映 TV** 的跨平台配套遥控器、局域网设备发现与配置推送应用，基于 Kotlin Multiplatform（KMP）与 Compose Multiplatform 构建。

← 返回 [EaseBeam 仓库主页](../README.zh-CN.md)

<p align="center">
  <img src="../.github/assets/companion-showcase.png" alt="逸映配套遥控 App 平板与手机自适应界面" width="95%">
</p>

## 主要功能

- **局域网设备探测**：自动发现同一局域网内的逸映 TV 接收端，并支持手动输入 IP。
- **加密配对（`companion-v1`）**：基于 PIN 配对的加密局域网 JSON/HTTP 协议，与 TV 端通过黄金测试向量双向校验。
- **应用内遥控器**：方向键、确认、返回、菜单、音量、播控及文本输入（可绕开部分电视输入法限制）。
- **一键配置推送**：在手机/平板端维护网络资源（SMB/WebDAV/FTP/SFTP/NFS）与 IPTV 直播源/EPG 地址，一键推送到选定设备。
- **多形态自适应界面**：
  - 手机单手友好布局（支持竖屏与矮屏横屏）
  - 适配刘海屏、挖孔屏与灵动岛安全区
  - 适配折叠机外屏、悬停半折态（Tabletop / Book）与展开内屏
  - 适配 Android 平板与 iPad 双手使用
- **无线 ADB 安装助手（仅 `direct` 变体）**：可选功能，支持通过无线 ADB 推送安装逸映 TV 与外置解码包（含镜像选择及解码包版权风险用户须知确认）。

## 模块结构

本目录为**独立 Gradle 工程**（`EaseBeamCompanion`）：

| 路径 | 说明 |
| --- | --- |
| `contract/vectors/` | 与 `tv/` 双向对账的 `companion-v1` 协议与密码学黄金测试向量 |
| `composeApp/` | KMP 共享业务、`companion-v1` 客户端与多形态 Compose UI |
| `feature-installer/` | 仅 Android `direct` 变体编译的无线 ADB 安装与须知确认模块 |
| `androidApp/` | Android 宿主（提供 `store` / `direct` 双变体） |
| `iosApp/` | iOS Xcode 宿主工程 |

## 渠道变体差异（应用商店合规）

| 变体 | 目标分发 | `feature-installer` / `REQUEST_INSTALL_PACKAGES` |
| --- | --- | --- |
| `store` | Google Play / 各大应用商店 | **完全排除**（由 CI 合规门禁强制校验） |
| `direct` | 官网/侧载直装分发 | 包含（无线 ADB 安装与解码包须知） |

> **为什么使用 Apache-2.0？** 配套 App 独立采用 **Apache-2.0** 许可证（独立于 `tv/` 的 GPL-3.0），仅通过局域网 HTTP/JSON 协议与电视端通信，避免与 Apple App Store 分发条款产生潜在冲突。

## 构建与测试

请在 **`companion/` 目录**下执行：

### Android

```bash
cd companion

# 单元测试（含 companion-v1 黄金测试向量）
./gradlew -Peasebeam.useCnMirrors=false :composeApp:testDebugUnitTest :feature-installer:testDebugUnitTest

# 构建 store 与 direct debug APK
./gradlew -Peasebeam.useCnMirrors=false :androidApp:assembleStoreDebug :androidApp:assembleDirectDebug
```

> 如处于国内网络环境，可传入 `-Peasebeam.useCnMirrors=true` 优先使用阿里云/腾讯 Maven 镜像。

### iOS（需 macOS + Xcode）

```bash
cd companion
./gradlew -Peasebeam.useCnMirrors=false :composeApp:linkDebugFrameworkIosSimulatorArm64
```

随后在 Xcode 中打开 `iosApp/` 编译运行至模拟器或真机。`Info.plist` 已配置 `NSLocalNetworkUsageDescription`、`_easebeam._tcp` 与 `NSAllowsLocalNetworking`，未开启 `NSAllowsArbitraryLoads`。

## 已知限制

- **iOS 需 macOS/Xcode 环境构建**：Windows/Linux 下无法编译 Kotlin/Native iOS Framework。
- **仅控制逸映应用内界面**：通过局域网协议控制逸映 TV，并非系统级蓝牙/红外通用遥控器。
- **无线 ADB 依赖开发者选项**：`direct` 变体的安装功能需目标电视/投影仪开启无线 ADB 调试。

## 致谢

基于 [Kotlin Multiplatform](https://github.com/JetBrains/kotlin)、[Compose Multiplatform](https://github.com/JetBrains/compose-multiplatform)、[Ktor](https://github.com/ktorio/ktor)、[kotlinx.coroutines](https://github.com/Kotlin/kotlinx.coroutines) 与 [kotlinx.serialization](https://github.com/Kotlin/kotlinx.serialization) 构建。

## 作者与联系方式

- **作者：** [Mr.Pora](mailto:mrpora@163.com) · Agent 开发工程师 / Vibe Coding 深度用户
- **GitHub 主页：** [https://github.com/Mrpora](https://github.com/Mrpora)

## 许可证

**Apache License 2.0** — 见 [`LICENSE`](./LICENSE)。
