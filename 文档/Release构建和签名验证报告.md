# DuPlayer v3.40 Release 构建和签名验证报告

- 版本：versionCode 40 / versionName 3.40
- 包名：`com.duplayer.app`
- 日期：2026-12-25
- 产物：`DuPlayer-Android.apk`（由 `Android/LumenPlayer/app/build/outputs/apk/release/app-release.apk` 原样复制交付）

## 一、构建环境与命令

| 项目 | 值 |
|---|---|
| 操作系统 | Linux 云主机（x86_64） |
| JDK | OpenJDK 17（`/home/user/tools/jdk-17.0.2`） |
| Android SDK | `/home/user/android-sdk`（platforms/android-34、build-tools/34.0.0、ndk 25.2.9519653、cmake 3.22.1） |
| Gradle | 8.9（`/home/user/tools/gradle-8.9`，`--no-daemon`） |
| 构建命令 | `gradle :app:assembleRelease --console=plain --no-daemon` |
| 构建前测试 | `gradle :app:testReleaseUnitTest --console=plain --no-daemon` → **BUILD SUCCESSFUL in 3m 57s**，122 / 122 通过 |

最终构建日志（`/home/user/build_release_v340_final.log`）：

```text
> Task :app:packageRelease
> Task :app:createReleaseApkListingFileRedirect UP-TO-DATE
> Task :app:assembleRelease

BUILD SUCCESSFUL in 6m 5s
92 actionable tasks: 12 executed, 80 up-to-date
```

- 构建仅出现 R8 解析较新 Kotlin metadata 的常规 WARNING（第三方依赖导致，不影响产物），以及项目原有弃用 API/未使用参数 warning。
- release 构建配置：`isMinifyEnabled = true`、`isShrinkResources = true`、`isDebuggable = false`、`isJniDebuggable = false`；`signingConfig = signingConfigs.release`；使用工程自带 `keystore/duplayer-release.jks`（alias `duplayer`，与 `keystore/签名说明.txt` 记录一致）。

## 二、产物信息

| 字段 | 值 |
|---|---|
| 输出文件 | `app/build/outputs/apk/release/app-release.apk` → 交付名 `DuPlayer-Android.apk` |
| 文件大小 | 51,437,408 字节（约 49.05 MiB） |
| 生成时间（mtime） | 2026-12-25 03:48:57 +0800 |
| SHA-256 | `b4979298e63024ce6b2de556fb70be91c752a0d35ffaf7b1e13133cb1dd596be` |
| 包名 | `com.duplayer.app` |
| versionCode / versionName | **40 / 3.40** |
| minSdkVersion | 31（Android 12） |
| targetSdkVersion / compileSdkVersion | 34 / 34 |
| 应用标签 | DuPlayer |
| 原生 ABI | `arm64-v8a` |

`aapt2 dump badging` 关键输出：

```text
package: name='com.duplayer.app' versionCode='40' versionName='3.40' platformBuildVersionName='14' platformBuildVersionCode='34' compileSdkVersion='34' compileSdkVersionCodename='14'
sdkVersion:'31'
targetSdkVersion:'34'
application-label:'DuPlayer'
native-code: 'arm64-v8a'
```

APK 内关键原生库（`unzip -l`）：

```text
lib/arm64-v8a/libvlc.so                      43,227,576 B
lib/arm64-v8a/libvlcjni.so                       96,080 B
lib/arm64-v8a/libusb_exclusive_audio.so       3,155,584 B
lib/arm64-v8a/libpython.so                        4,384 B
lib/arm64-v8a/libpython.zip.so               14,305,904 B
```

## 三、签名验证

命令与完整输出：

```text
$ /home/user/android-sdk/build-tools/34.0.0/apksigner verify --verbose --print-certs app-release.apk
Verifies
Verified using v1 scheme (JAR signing): false
Verified using v2 scheme (APK Signature Scheme v2): true
Verified using v3 scheme (APK Signature Scheme v3): false
Verified using v3.1 scheme (APK Signature Scheme v3.1): false
Verified using v4 scheme (APK Signature Scheme v4): false
Verified for SourceStamp: false
Number of signers: 1
Signer #1 certificate DN: CN=DuPlayer, OU=DuPlayer, O=DuPlayer, C=CN
Signer #1 certificate SHA-256 digest: 6fa04a9e4e1d92c3e032878649aff6a1f58f83780b9871021c5fde3069dd34f3
Signer #1 certificate SHA-1 digest: fbcfdff62dd51d1ac2e06130e145118d7abf417b
Signer #1 certificate MD5 digest: b36ca712709941fffefa3fb8d4317b05
Signer #1 key algorithm: RSA
Signer #1 key size (bits): 4096
Signer #1 public key SHA-256 digest: 381e16e5fd7028fcdc81e6b38a5a09bcc3619e6a3e01118577202a9983eb14b3
```

- 验证结果：**Verifies**，单签名者，APK Signature Scheme v2 有效（与 v3.29~v3.39 发布签名策略一致；v1/v3 未启用）。
- 证书 SHA-256 `6F:A0:4A:9E:4E:1D:92:C3:E0:32:87:86:49:AF:F6:A1:F5:8F:83:78:0B:98:71:02:1C:5F:DE:30:69:DD:34:F3`，与工程 `keystore/签名说明.txt` 中登记的指纹一致；可覆盖安装使用同一 `duplayer-release.jks` 签名的历史版本（若旧版本使用其他签名则需先卸载，见该说明）。

## 四、zipalign 验证

```text
$ /home/user/android-sdk/build-tools/34.0.0/zipalign -c -v 4 app-release.apk
...
50970780 resources.arsc (OK)
Verification succesful
exit_code=0
```

- 结果：**通过**（exit 0），APK 已按 4 字节边界对齐。

## 五、APK 与源码版本一致性

- APK badging：`versionCode='40' versionName='3.40'`。
- 源码 `app/build.gradle.kts`：`versionCode = 40`、`versionName = "3.40"`，源码包 `DuPlayer-完整源码.zip` 包含同一份 `app/build.gradle.kts`、`PlaybackRecovery.kt`、`VlcEngine.kt`、`TurboCore.kt`、`MainActivity.kt`、`DuVideoSurface.kt`、四套 UI 修改及 `PlaybackRecoveryTest.kt`；打包后已用脚本对源码包内 15 个关键文件（构建脚本、PiP 相关 Kotlin 源码、四套 UI、单测、三份报告与交付说明）与构建工作区文件逐一做 SHA-256 比对，结果全部一致。
- 源码包已排除本机构建缓存（`.gradle/`、`app/build/`、`usb-exclusive-audio/build/`、`usb-exclusive-audio/.cxx/`）与本地 `local.properties`（保留 `local.properties.example` 与 `gradlew`），避免把本机路径与 800MB+ 中间产物带入交付包。
- 源码包 SHA-256 见交付目录 `SHA256SUMS.txt`。

## 六、未验证项与提示

- **未在真实 Android 设备安装/启动该 APK**（环境无真机 / 模拟器，`adb devices` 为空）；因此未执行真机安装、启动、PiP、在线解析播放与 CPU/内存占用测试。Release 构建、v2 签名、zipalign、badging 与 JVM 测试均通过，但不替代真机验收。
- 未生成或验证 v4 签名 / SourceStamp；如使用 `adb install --incremental` 或应用商店要求 v3/v4，请按发布渠道要求补充签名策略。
- 首次安装包较大（约 49 MiB）主要来自 `libvlc.so` 与 `libpython.zip.so` 等 arm64-v8a 原生库；未做 ABI 拆分或资源进一步优化。