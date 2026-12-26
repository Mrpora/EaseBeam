pluginManagement {
    val useCnMirrors = providers.gradleProperty("easebeam.useCnMirrors").orNull == "true"
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
        if (useCnMirrors) {
            // Opt-in CN mirrors: pass -Peasebeam.useCnMirrors=true
            maven("https://maven.aliyun.com/repository/gradle-plugin")
            maven("https://maven.aliyun.com/repository/google")
            maven("https://mirrors.cloud.tencent.com/nexus/repository/maven-public/")
        }
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    val useCnMirrors = providers.gradleProperty("easebeam.useCnMirrors").orNull == "true"
    repositories {
        google()
        mavenCentral()
        if (useCnMirrors) {
            // Opt-in CN mirrors: pass -Peasebeam.useCnMirrors=true
            maven("https://maven.aliyun.com/repository/google")
            maven("https://maven.aliyun.com/repository/public")
            maven("https://mirrors.cloud.tencent.com/nexus/repository/maven-public/")
        }
    }
}

rootProject.name = "EaseBeam"
include(":tv")
include(":codecpack")
project(":codecpack").projectDir = file("codec/pack")
include(":domain")
