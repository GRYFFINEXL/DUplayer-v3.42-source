import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.io.File
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    // v3.41：Kotlin 2.x 起 Compose 编译器由独立插件提供，版本与 Kotlin 保持一致
    id("org.jetbrains.kotlin.plugin.compose")
}

// ---- v3.4 体积优化开关（全部走 -P 属性，默认值即交付形态）----
// 真机分发默认只打 arm64；模拟器/32 位兼容包用 -PincludeX86=true / -PincludeV7a=true 单独出。
val includeX86: Boolean = providers.gradleProperty("includeX86").orNull == "true"
val includeV7a: Boolean = providers.gradleProperty("includeV7a").orNull == "true"
// 把 .so 以压缩方式打进 APK（安装时解压到 /data），体积再降约 40%。
val compressNative: Boolean = providers.gradleProperty("compressNative").orNull == "true"

// v3.43：发布签名配置只从环境变量或未入库的 keystore.properties 读取，严禁在源码中硬编码明文口令。
val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.isFile) keystorePropsFile.inputStream().use { load(it) }
}
fun signingProp(envKey: String, propKey: String): String? =
    System.getenv(envKey)?.takeIf { it.isNotBlank() }
        ?: keystoreProps.getProperty(propKey)?.takeIf { it.isNotBlank() }

val releaseStoreFile = signingProp("DUPLAYER_STORE_FILE", "storeFile")
    ?.let { path -> File(path).let { if (it.isAbsolute) it else rootProject.file(path) } }
    ?.takeIf { it.isFile }
    ?: rootProject.file("keystore/duplayer-release.jks").takeIf { it.isFile }
val releaseStorePassword = signingProp("DUPLAYER_STORE_PASSWORD", "storePassword")
val releaseKeyAlias = signingProp("DUPLAYER_KEY_ALIAS", "keyAlias")
val releaseKeyPassword = signingProp("DUPLAYER_KEY_PASSWORD", "keyPassword")
val hasReleaseSigning = releaseStoreFile != null &&
    !releaseStorePassword.isNullOrBlank() &&
    !releaseKeyAlias.isNullOrBlank() &&
    !releaseKeyPassword.isNullOrBlank()

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

android {
    namespace = "com.duplayer.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.duplayer.app"
        minSdk = 31
        targetSdk = 34
        versionCode = 43
        versionName = "3.43"
        vectorDrawables { useSupportLibrary = true }
        // 真机分发只保留 arm64（minSdk 31 → Android 12+ 真机均为 64 位）。
        // 需要模拟器/32 位兼容时用 -PincludeX86=true / -PincludeV7a=true 单独出测试包。
        ndk {
            val abis = mutableListOf("arm64-v8a")
            if (includeX86) abis += "x86_64"
            if (includeV7a) abis += "armeabi-v7a"
            abiFilters += abis
        }
        // 只打包中文/英文资源，砍掉三方库带来的几十种语言 strings
        resourceConfigurations += listOf("zh", "en")
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = releaseStoreFile
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
            // 只删未引用代码 + 不混淆（VLC JNI 靠类名/方法名回调，混淆必崩）
            isMinifyEnabled = true
            isShrinkResources = true
            isDebuggable = false
            isJniDebuggable = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    // v3.41：Kotlin 2.3.0 使用新的 compilerOptions DSL；Kotlin 2.3 可直接读取
    // mediainfo-android（Kotlin 2.1 编译）的 metadata，不再需要 -Xskip-metadata-version-check。
    buildFeatures { compose = true }
    testOptions { unitTests.isReturnDefaultValues = true }
    packaging {
        // v3.29：youtubedl-android 需要从 nativeLibraryDir 找到 libpython.so / libpython.zip.so，
        // 必须解压原生库（manifest 同步设置 extractNativeLibs=true）。
        jniLibs { useLegacyPackaging = true }
        resources {
            excludes += setOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "/META-INF/LICENSE*",
                "/META-INF/NOTICE*",
                "/META-INF/*.kotlin_module",
                "/META-INF/DEPENDENCIES",
                "/META-INF/INDEX.LIST",
                "/META-INF/version"
            )
        }
    }
    bundle { language { enableSplit = true } }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("androidx.activity:activity-compose:1.9.2")
    // v3.41：官方 BOM 映射表核对，Compose 1.10.x 对应 2025.12.00（December '25 稳定版）
    implementation(platform("androidx.compose:compose-bom:2025.12.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.4")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.4")
    implementation("androidx.media:media:1.7.0")   // 通知栏媒体控制
    // v3.34：单一原生播放器处理 DASH/分离音轨，取代 WebView 手工同步 <audio>
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-exoplayer-dash:1.4.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.4.1")
    implementation("androidx.media3:media3-ui:1.4.1")
    implementation("androidx.datastore:datastore-preferences:1.1.7") // 液态玻璃配置（禁 SharedPreferences）
    implementation(project(":usb-exclusive-audio")) // USB 独占输出（Bit-perfect）
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    // v3.41：真液态玻璃底层渲染（背景采样 / 模糊 / 透镜折射 / 高光），Apache-2.0
    implementation("io.github.kyant0:backdrop:1.0.3")

    // v3.4：移除 io.coil-kt:coil-compose（全源码 0 引用，纯体积负担）
    implementation("org.videolan.android:libvlc-all:3.6.0")

    // v3.8：MediaInfo（MediaInfoLib 的 JNI 封装，Maven Central，BSD-2-Clause）
    // 只用于「完整属性」页读取元数据；播放链路不依赖它，读失败也只是信息页降级。
    // 该 AAR 用 Kotlin 2.1 编译，会带进 kotlin-stdlib 2.1.21（本工程是 1.9.24，编译器读不了
    // 2.1 的 metadata）。这里排掉它自带的 stdlib，改用工程里的 1.9.24；
    // 调用侧再包一层 Java bridge（见 util/mediainfo/MediaInfoBridge.java），
    // 让 Kotlin 编译器完全不碰这个 AAR 的 Kotlin metadata。
    implementation("io.github.marlboro-advance:mediainfo-android:1.0.2") {
        exclude(group = "org.jetbrains.kotlin", module = "kotlin-stdlib")
        exclude(group = "org.jetbrains.kotlin", module = "kotlin-stdlib-jdk7")
        exclude(group = "org.jetbrains.kotlin", module = "kotlin-stdlib-jdk8")
    }

    debugImplementation("androidx.compose.ui:ui-tooling")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")

    // v3.29：真实可执行的 yt-dlp + Python 3.12 + QuickJS（Android 原生进程封装）。
    // 内置 res/raw/ytdlp 覆盖为官方 2026.12.12；运行时由 YtDlpUpdater 从 GitHub 拉取新版并替换。
    implementation("io.github.junkfood02.youtubedl-android:library:0.18.1") {
        exclude(group = "androidx.appcompat", module = "appcompat")
    }
}
