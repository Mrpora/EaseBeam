pluginManagement {
    val useCnMirrors = providers.gradleProperty("easebeam.useCnMirrors").orNull == "true"
    repositories {
        if (useCnMirrors) {
            maven("https://maven.aliyun.com/repository/gradle-plugin")
            maven("https://maven.aliyun.com/repository/google")
            maven("https://mirrors.cloud.tencent.com/nexus/repository/maven-public/")
        }
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    val useCnMirrors = providers.gradleProperty("easebeam.useCnMirrors").orNull == "true"
    repositories {
        if (useCnMirrors) {
            maven("https://maven.aliyun.com/repository/google")
            maven("https://maven.aliyun.com/repository/public")
            maven("https://mirrors.cloud.tencent.com/nexus/repository/maven-public/")
        }
        google()
        mavenCentral()
    }
}

rootProject.name = "EaseBeamCompanion"
include(":composeApp")
include(":feature-installer")
include(":androidApp")
