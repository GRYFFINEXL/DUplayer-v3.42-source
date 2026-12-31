import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
    // 本模块没有 Compose 代码和依赖：启用 Compose 编译器插件会导致编译直接抛异常，故不启用
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

android {
    namespace = "com.musicplayer.usbexclusive"
    compileSdk = 36
    // 锁定与 SDK 中预置 NDK 一致的版本，避免 AGP 因找不到默认版本而拒绝配置 native 构建
    ndkVersion = "25.2.9519653"

    defaultConfig {
        minSdk = 31
        consumerProguardFiles("consumer-rules.pro")

        externalNativeBuild {
            cmake {
                cppFlags += listOf("-std=c++17", "-O2", "-Wall", "-Wextra")
                arguments += listOf("-DANDROID_STL=c++_static")
            }
        }
        ndk {
            // 交付包默认只打 arm64-v8a（与宿主 App 的默认分发 ABI 保持一致）；联调时可按需附带其它 ABI
            val abis = mutableListOf("arm64-v8a")
            if (project.findProperty("includeX86") == "true") abis += "x86_64"
            if (project.findProperty("includeV7a") == "true") abis += "armeabi-v7a"
            abiFilters += abis
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "consumer-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }


    buildFeatures {
        viewBinding = true
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.fragment:fragment-ktx:1.8.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("androidx.lifecycle:lifecycle-service:2.8.4")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("com.google.android.material:material:1.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
