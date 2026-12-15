// SPDX-FileCopyrightText: 2026 Shundebo
// SPDX-License-Identifier: Apache-2.0

plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "top.schlen.terminal.runtime"
    compileSdk = 37

    defaultConfig {
        minSdk = 29
    }
}

dependencies {
    implementation("top.schlen.terminal:ipc")
    implementation("top.schlen.terminal:runtime-api")
    implementation(project(":runtime-qemu"))
    implementation("top.schlen.terminal:core-model")
    implementation(project(":credential-store"))
    implementation("top.schlen.terminal:agent-core")
    implementation("top.schlen.terminal:plugin-api")
    implementation("top.schlen.terminal:plugin-host")
    implementation("top.schlen.terminal:shizuku-bridge")
    implementation(project(":native-runtime"))
    implementation(project(":winlator-runtime"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.commons.compress)

    testImplementation(libs.junit)
}
