pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
    plugins {
        id("com.android.application") version "8.7.3"
        id("org.jetbrains.kotlin.android") version "2.0.21"
        id("org.jetbrains.kotlin.jvm") version "2.0.21"
        id("org.jetbrains.kotlin.multiplatform") version "2.0.21"
        id("org.jetbrains.kotlin.plugin.compose") version "2.0.21"
        id("org.jetbrains.compose") version "1.7.3"
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        // Optional mirror for environments where Maven Central is rate limited.
        if (providers.gradleProperty("usePluginPortalMirror").orNull == "true") gradlePluginPortal()
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
    }
}
rootProject.name = "realtime-captions-android"
include(":core")
// JVM harness that runs the sherpa-onnx engine on wav files and writes docs/benchmark.md.
include(":desktop")
// 電腦版即時字幕（Windows／Mac）：擷取電腦正在播放的聲音，字幕顯示在置頂的字幕列（ADR-043）。
include(":pc")
// 影片／音檔轉逐字稿的指令列工具（ADR-047）。
include(":transcribe")
// The Android app needs the Android SDK. Set -PcoreOnly=true to build/test only the pure-Kotlin core.
if (providers.gradleProperty("coreOnly").orNull != "true") {
    include(":app")
}
