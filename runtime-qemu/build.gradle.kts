// SPDX-FileCopyrightText: 2026 Shundebo
// SPDX-License-Identifier: Apache-2.0

plugins { alias(libs.plugins.android.library) }

android {
    namespace = "top.schlen.terminal.qemu"
    compileSdk = 37
    defaultConfig { minSdk = 29 }
    sourceSets {
        getByName("main") {
            jniLibs.srcDir(rootProject.file("prebuilt/qemu"))
        }
    }
}

dependencies {
    implementation("top.schlen.terminal:runtime-api")
    implementation(project(":native-runtime"))
    implementation("top.schlen.terminal:ipc")
    implementation(libs.androidx.core.ktx)
    testImplementation(libs.junit)
}
