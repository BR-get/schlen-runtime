// SPDX-FileCopyrightText: 2026 Shundebo
// SPDX-License-Identifier: Apache-2.0

pluginManagement {
    repositories {
        maven { url = uri("https://mirrors.cloud.tencent.com/nexus/repository/gradle-plugins/") }
        maven { url = uri("https://maven.aliyun.com/repository/gradle-plugin") }
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        maven { url = uri("https://mirrors.cloud.tencent.com/nexus/repository/maven-public/") }
        maven { url = uri("https://maven.aliyun.com/repository/public") }
        google()
        mavenCentral()
    }
}

rootProject.name = "schlen-runtime"

include(":runtime")
include(":runtime-qemu")
include(":native-runtime")
include(":credential-store")
include(":winlator-runtime")

includeBuild("../schlen-runtime-api") {
    dependencySubstitution {
        substitute(module("top.schlen.terminal:runtime-api")).using(project(":runtime-api"))
        substitute(module("top.schlen.terminal:ipc")).using(project(":ipc"))
        substitute(module("top.schlen.terminal:core-model")).using(project(":core-model"))
    }
}
includeBuild("../schlen-agent") {
    dependencySubstitution {
        substitute(module("top.schlen.terminal:agent-core")).using(project(":agent-core"))
        substitute(module("top.schlen.terminal:plugin-api")).using(project(":plugin-api"))
        substitute(module("top.schlen.terminal:plugin-host")).using(project(":plugin-host"))
        substitute(module("top.schlen.terminal:shizuku-bridge")).using(project(":shizuku-bridge"))
    }
}
