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
}
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // chat-sdk-android (same role as the SwiftPM `chat-sdk-ios` package on iOS).
        maven {
            url = uri("https://raw.githubusercontent.com/CoNET-project/chat-sdk-android/main/maven")
            content { includeGroup("network.conet") }
        }
        // Local check of an unreleased chat SDK only: -PchatSdkLocalRepo=<dir with network/conet/chat/...>
        // together with -PchatSdkVersion=<version published there>. Not used by release builds.
        providers.gradleProperty("chatSdkLocalRepo").orNull?.let { dir ->
            maven {
                url = uri(dir)
                content { includeGroup("network.conet") }
            }
        }
    }
}

// Chat SDK minimum for the shell (F7 end after the answer, MarkActive/MarkEnded). Kept in the settings script because
// app/build.gradle.kts is pinned by the frozen-source checker and must not change. Runs on every build before the project loads.
run {
    val locked = file("app/chat-sdk.lock").readLines()
        .firstOrNull { it.startsWith("chat_sdk_version=") }?.substringAfter("=")?.trim().orEmpty()
    val minimum = "0.2.42"
    val lockedParts = locked.split(".").map { it.toIntOrNull() ?: -1 }
    val minimumParts = minimum.split(".").map { it.toInt() }
    val atLeast = lockedParts.size == 3 &&
        (lockedParts.zip(minimumParts).firstOrNull { it.first != it.second }?.let { it.first > it.second } ?: true)
    if (!atLeast) throw GradleException("app/chat-sdk.lock pins chat SDK $locked; the shell needs $minimum or later.")
}

rootProject.name = "CaehTrees"
include(":app")
