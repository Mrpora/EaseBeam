plugins {
    id("com.android.application") version "8.2.2" apply false
    id("com.android.library") version "8.2.2" apply false
    id("org.jetbrains.kotlin.android") version "1.9.22" apply false
    id("org.jetbrains.kotlin.jvm") version "1.9.22" apply false
    // W5 T2：KSP 注解处理插件（Room 2.6.1 编译期代码生成，app 模块应用）。
    // 版本红线（设计增补轮 P3-7）：1.9.22-1.0.17 与 Kotlin 1.9.22 配对钉死，
    // 禁升级 Room 2.7+/KSP2（需 Kotlin 2.0，与现 Kotlin 1.9.22 不兼容）。
    id("com.google.devtools.ksp") version "1.9.22-1.0.17" apply false
}
