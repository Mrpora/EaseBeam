plugins {
    id("com.android.application")
}

android {
    namespace = "io.easebeam.codec"
    compileSdk = 34
    ndkVersion = "27.0.12077973"

    defaultConfig {
        applicationId = "io.easebeam.codec"
        minSdk = 21
        targetSdk = 28
        versionCode = 3
        versionName = "1.1.1-ffmpeg4.4.5-lgpl"
        // 按 codec/out/ 实际编译出的 ABI 动态纳入（支持全四架构：arm64-v8a / armeabi-v7a / x86 / x86_64）
        val supportedAbis = listOf("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
        val outDir = file("../out")
        val builtAbis = supportedAbis.filter { abi ->
            file("$outDir/$abi/libeasebeam_codec.so").isFile
        }
        ndk { abiFilters += if (builtAbis.isNotEmpty()) builtAbis else listOf("armeabi-v7a", "x86") }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    sourceSets {
        getByName("main") {
            jniLibs.srcDirs("../out")
            assets.srcDirs("src/main/assets")
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    lint {
        disable += "ExpiredTargetSdkVersion"
    }
}
