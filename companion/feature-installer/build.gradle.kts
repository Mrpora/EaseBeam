plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.compose.compiler)
}

android {
    namespace = "io.easebeam.companion.installer"
    compileSdk = 34

    defaultConfig {
        minSdk = 24
        // 官方 tv/ release 签名证书 SHA-256 指纹：正式 direct 发行构建时经 -PofficialTvCertSha256=<hex> 注入
        val officialCert = (project.findProperty("officialTvCertSha256") as? String)?.trim().orEmpty()
        buildConfigField("String", "OFFICIAL_TV_CERT_SHA256", "\"$officialCert\"")
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation(project(":composeApp"))
    implementation(platform("androidx.compose:compose-bom:2024.10.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.coroutines.android)
    implementation("dev.mobile:dadb:1.2.10")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation(libs.junit)
}
