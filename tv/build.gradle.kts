import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    // W5 T2：KSP 注解处理（Room room-compiler 编译期生成 *_Impl；插件版本钉死见根构建
    // ——1.9.22-1.0.17 配对 Kotlin 1.9.22，禁升 KSP2/Room 2.7+，设计增补轮 P3-7）
    id("com.google.devtools.ksp")
}

val releaseSigningProps = Properties().apply {
    val candidates = listOf(rootProject.file("keystore.properties"), file("keystore.properties"))
    candidates.firstOrNull { it.isFile }?.inputStream()?.use { load(it) }
}
val releaseStorePath: String? =
    System.getenv("ANDROID_KEYSTORE_PATH")?.takeIf { it.isNotBlank() }
        ?: releaseSigningProps.getProperty("storeFile")?.takeIf { it.isNotBlank() }
val releaseStorePassword: String? =
    System.getenv("ANDROID_KEYSTORE_PASSWORD")?.takeIf { it.isNotBlank() }
        ?: releaseSigningProps.getProperty("storePassword")?.takeIf { it.isNotBlank() }
val releaseKeyAlias: String? =
    System.getenv("ANDROID_KEY_ALIAS")?.takeIf { it.isNotBlank() }
        ?: releaseSigningProps.getProperty("keyAlias")?.takeIf { it.isNotBlank() }
val releaseKeyPassword: String? =
    System.getenv("ANDROID_KEY_PASSWORD")?.takeIf { it.isNotBlank() }
        ?: releaseSigningProps.getProperty("keyPassword")?.takeIf { it.isNotBlank() }
val hasReleaseSigning = releaseStorePath != null &&
    file(releaseStorePath).isFile &&
    releaseStorePassword != null &&
    releaseKeyAlias != null &&
    releaseKeyPassword != null

android {
    namespace = "io.easebeam.app"
    compileSdk = 34
    // M3 W1 T4 → M6 T-A2：NDK/CMake 钉版（airplay spec §6 M9，jqssun 在役组合基线，禁换版本，
    // 版本号逐字符钉死不得用 + 通配）；path 正名为 airplay 链（W1 spike 的 cpp/CMakeLists.txt
    // 占位留库不动，不再被构建引用）
    ndkVersion = "27.0.12077973"
    externalNativeBuild { cmake { path = file("src/main/cpp/airplay/CMakeLists.txt"); version = "3.22.1" } }

    defaultConfig {
        applicationId = "io.easebeam"
        minSdk = 21
        targetSdk = 28
        versionCode = 10101
        versionName = "1.1.1"
        // M3 W1 T4 构建链干跑：空 C 占位验证 externalNativeBuild 通路（零 GPL，D-AP1 gate
        // 前置）——STL=none 防空壳 .so 绑 libc++（体积红线 <20KB，spec §6 M9）
        externalNativeBuild { cmake { arguments += listOf("-DANDROID_STL=none") } }
        // spike 需跑 connectedDebugAndroidTest：项目此前无 androidTest 基建，
        // 补最小 runner 配置 + androidx.test 依赖（偏差说明见 task-2-report.md）
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // M8 P-D：per-ABI split（A11 用户裁决落实施——plan 2026-12-02 §0 R-A11 / §4 P-D，
    // m6-audit §5.3「收缩动作（per-ABI split）留用户裁决」本裁决清偿，jqssun 策略先例）。
    // include 四 ABI 钉面继承原 defaultConfig ndk.abiFilters（M6 T-A2 四 ABI 组合不变；
    // AGP 8.2.2 硬约束「abiFilters cannot be present when splits abi filters are set」
    // ——两者同存即 configure 红，abiFilters 撤销由本块接管钉面，语义等价披露见
    // （两者同存即 configure 红，abiFilters 撤销由本块接管钉面）。debug 不再产出 universal 包
    // （isUniversalApk=false），四包 app-<abi>-debug.apk 各含单份本 ABI libairplay.so
    // ——单设备视角增量口径（.so in-APK 压缩实占带，m6-audit §5.2「单设备视角=单份
    // .so 1.70~2.24MB」）取代 universal 混装口径；E-7 手册 §4-A11 的「universal」表述
    // 系历史时点记录不回改，以当前 per-ABI split 策略为准。
    // 取舍披露：splits 块 variant 无关（release 变体跑 assembleRelease 时同样四包化；
    // minify/R8 面零触碰=isMinifyEnabled 仍 false，release 收缩评估仍挂既有票不在本批）。
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
            isUniversalApk = true
        }
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(releaseStorePath!!)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        // SMBJ 0.13.0 引用 java.time（msdtyp/FileTime）/Predicate/Supplier——minSdk 21 需
        // core library desugaring（SMBJ java.time / Predicate / Supplier 兼容前置）
        isCoreLibraryDesugaringEnabled = true
    }
    kotlinOptions { jvmTarget = "17" }
    lint {
        disable += "ExpiredTargetSdkVersion"
    }
    testOptions {
        unitTests {
            // W3 T3 起 app 有 JVM 单测源集（FtpBrowser 假 FTP 控制流）：浏览器/凭据路径用
            // android.util.Log 打点，mockable android.jar 下默认抛 "not mocked"——JVM 单测
            // 置为返回默认值（零 APK 影响；本源集此前不存在，无既有测试面）
            isReturnDefaultValues = true
            // M9 T1：Robolectric 单测（ServerStore/HistoryStore）需资源表（R 类解析），
            // 置 true 是 Robolectric 官方要求；仅测试期生效，零 APK 影响
            isIncludeAndroidResources = true
        }
    }
}

dependencies {
    implementation(project(":domain"))
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    // M11 合规版：主 APK 不含任何 copyleft 解码二进制（无 libVLC/FFmpeg）；
    // 系统 MediaCodec 解不动的 4K HEVC/DTS 片源由 compat 管线（HiPlayer 视频 +
    // 可选外置解码包 APK 音频桥）兜底，见 codec/README.md。
    implementation("androidx.media3:media3-exoplayer:1.3.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.3.1")
    implementation("androidx.media3:media3-ui:1.3.1")

    // brief 原稿 0.13.13 不存在（Maven Central 实为 0.13.0/0.14.0/0.15.0），取 0.13.x 主线最近版本
    // ——spike 数据见 task-2-report.md；T5 起主源集实现 SmbBrowser，由 androidTestImplementation 提升为 implementation
    implementation("com.hierynomus:smbj:0.13.0")
    // T8 G4 例外（spec §3.6.1，dcerpc spike：排除 guava 以复用 media3 已有 guava:32.1.3-android，
    // 实测 dcerpc 全部 6 个 guava 引用类在 32.1.3-android 中均存在且免升 33.4.0 与注解传递依赖）
    implementation("com.rapid7.client:dcerpc:0.12.13") {
        exclude(group = "com.google.guava", module = "guava")
    }
    // M2 唯一新增运行时依赖（W2 T6，设计 §3.2 依赖表；dependencyChanges 口径：Apache-2.0，
    // 传递依赖 okhttp/okio 同为 Apache-2.0）：WebDAV PROPFIND/GET 浏览+播放（D-M2-3 修订：
    // 播放不经 HttpDataSource，统一走 LanInputStream）+ Digest/Basic 认证头载体
    // （OkHttp 无内置 Digest，自实现见 DigestAuth；W3 复用于字幕下载等）
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // W3 T3 FTP 浏览+播放（设计 §3.2 依赖表 commons-net 3.10 ~0.3MB，Apache-2.0）：
    // FTPClient 被动模式+UTF-8 控制编码+REST offset；FTPS 不做（设计 §5 范围取舍——
    // 库自带 FTPSClient 能力在、未启用）。MLSD/LIST 行解析走 domain FtpListParser 纯函数
    implementation("commons-net:commons-net:3.10.0")
    // W3 T4 SFTP 浏览+播放（设计 §3.2 依赖表 sshj 0.37 ~1MB，Apache-2.0——体积滚动
    // 复测输入，T8 回填 §3.2）：SSHClient TOFU 主机密钥钩子（拒绝 AcceptAll，设计 §5
    // 安全红线）+SFTPClient 列目录/offset 读；KEX/算法协商失败人话映射见 SftpBrowser
    implementation("com.hierynomus:sshj:0.37.0")
    // W3 T5 NFS 浏览+播放（设计 §3.2 依赖表 nfs-client 1.0.3 ~0.3MB，Apache-2.0）：
    // NFS v3 mount/readdirplus/offset 读；NetMgr 生命周期纪律（进程级单例，禁 shutdown）
    // 见 NfsBrowser KDoc；Android 兼容面已实测验证。
    implementation("com.emc.ecs:nfs-client:1.0.3")
    // coreLibraryDesugaring 对应库（java.time/Predicate/Supplier——SMBJ 依赖，spike 三件套③）
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.0.4")

    // spike/SmbBrowser 测试基建最小集（AndroidJUnit4 / InstrumentationRegistry 所需）
    androidTestImplementation("androidx.test.ext:junit:1.1.5")
    androidTestImplementation("androidx.test:runner:1.5.2")
    // W3 T3 app JVM 单测源集首用（FtpBrowser 假 FTP 控制流，宿主 gradle 直跑不经模拟器）
    testImplementation("junit:junit:4.13.2")
    // M9 T1：ServerStore/HistoryStore JVM 单测需 Android 运行时（Prefs/Keystore 降级链/
    // Room in-memory），引 Robolectric 宿主模拟——4.11.1 对齐 compileSdk 34；android-all
    // jar 为测试期下载，不进 APK（版本与 AGP/Kotlin 无耦合，不碰 Room/KSP 钉面）
    testImplementation("org.robolectric:robolectric:4.11.1")
    // M9 T1：Robolectric 测试取 ApplicationContext（androidTest 面同坐标先例 1.1.5 系）
    testImplementation("androidx.test:core:1.5.0")

    // ── W3 T1 双 spike 临时依赖（仅 androidTest 源集）──
    // NFS：nfs-client 已随 T5 提升为 implementation（主源集 NfsBrowser；androidTest 面
    // NfsSpikeTest 回归类经主源集传递可见，无需独立声明）——传递 netty 3.2.8 实测 ART
    // 传递 netty 3.2.8 实测 ART 可用

    // W3 T6：RTSP 播放第三路由（设计 §3.5 P3-14 / §3.2 依赖表，Apache-2.0 ~0.2MB，
    // 与现有 media3 同版本 1.3.1）——spike 临时依赖由 androidTestImplementation 提升
    // implementation（基本通路已证；androidTest 面
    // RtspSpikeTest/RtspRouteDurationTest 经主源集传递可见，无需独立声明）
    implementation("androidx.media3:media3-exoplayer-rtsp:1.3.1")

    // A3b.1 G4 例外（spec D4.3/D9，全计划唯一 gradle 依赖变更，独立 commit）：
    // media3 1.3.1 无 RtmpMediaSource，rtmp:// 由既有 DefaultDataSource 反射加载
    // RtmpDataSource（DefaultDataSource.getRtmpDataSource → Class.forName，缺依赖时
    // IOException "Attempting to play RTMP stream without depending on the RTMP
    // extension"）→ LiveRouteResolver 路由 ProgressiveMediaSource（FlvExtractor 嗅探）。
    // 传递 io.antmedia:rtmp-client:3.2.0（AAR 四 ABI librtmp-jni.so 全、Apache-2.0、
    // PT_LOAD p_align=4096 即 4KB 对齐——16KB 页对齐遗留票，不额外引入新 AAR）。
    implementation("androidx.media3:media3-datasource-rtmp:1.3.1")

    // ── W5 T2：Room 播放历史持久层（play_record 单表，HistoryStore.kt 同文件三件）──
    // 版本红线（设计增补轮 P3-7）：Room 2.6.1 + KSP 1.9.22-1.0.17 与 Kotlin 1.9.22
    // 配对钉死，禁升 Room 2.7+/KSP2（需 Kotlin 2.0）。Apache-2.0，体积预估 ~0.2MB。
    // 线程模型：suspend DAO（room-ktx）+Store 层 withContext(Dispatchers.IO)，
    // 禁 allowMainThreadQueries（HistoryStore KDoc 披露）。
    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")
}
