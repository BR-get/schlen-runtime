// SPDX-FileCopyrightText: 2026 Shundebo
// SPDX-License-Identifier: Apache-2.0

plugins { alias(libs.plugins.android.library) }

android {
    namespace = "top.schlen.terminal.native_runtime"
    compileSdk = 37

    defaultConfig {
        minSdk = 29
        ndkVersion = "27.0.12077973"
        externalNativeBuild {
            cmake {
                cppFlags += listOf("-std=c++17", "-Wl,-z,max-page-size=16384", "-Wl,-z,common-page-size=16384")
                abiFilters += listOf("arm64-v8a")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src2/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    sourceSets {
        getByName("main") {
            jniLibs.srcDir(rootProject.file("prebuilt/proot"))
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
}

