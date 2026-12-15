// SPDX-FileCopyrightText: 2026 Shundebo
// SPDX-License-Identifier: LGPL-2.1

plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.winlator"
    compileSdk = 37

    defaultConfig {
        minSdk = 29
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    externalNativeBuild {
        cmake {
            version = "3.22.1"
            path = file("src/main/cpp/CMakeLists.txt")
        }
    }

    ndkVersion = "27.0.12077973"

    packaging {
        jniLibs.useLegacyPackaging = true
    }
}

dependencies {
    implementation("androidx.annotation:annotation:1.7.1")
    implementation("com.github.luben:zstd-jni:1.5.7-29@aar")
    implementation("org.tukaani:xz:1.7")
    implementation("org.apache.commons:commons-compress:1.27.1")
}
