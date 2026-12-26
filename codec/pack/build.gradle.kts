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
        versionCode = 2
        versionName = "1.1.0-ffmpeg4.4.5-lgpl"
        ndk { abiFilters += listOf("armeabi-v7a", "x86") }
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
