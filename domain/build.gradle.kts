plugins {
    id("org.jetbrains.kotlin.jvm")
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    // Android 运行时自带 XmlPullParser 实现，JVM 单测需要 kxml2
    compileOnly("net.sf.kxml:kxml2:2.3.0")
    testImplementation("net.sf.kxml:kxml2:2.3.0")
    // Android 运行时自带 JSONObject/JSONArray 实现，JVM 单测需要 org.json 真实现
    compileOnly("org.json:json:20240303")
    testImplementation("org.json:json:20240303")
    // DigestAuth（M2-W4 Task 1 自 app 抽层）实现 okhttp3.Authenticator——OkHttp 由 app
    // 模块运行时提供（implementation("com.squareup.okhttp3:okhttp:4.12.0")），domain 仅编译期可见
    compileOnly("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation("junit:junit:4.13.2")
}
