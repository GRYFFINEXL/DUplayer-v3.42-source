#!/usr/bin/env bash
# DuPlayer v3.32 一键构建（在带 Android SDK 的 Linux / macOS 上执行）
#
#   ./build_apk.sh
#
# 需要：JDK 17、Android SDK（platforms;android-36、build-tools;35.0.0、ndk;25.2.9519653、cmake;3.22.1）、
#       local.properties 里的 sdk.dir（或 ANDROID_HOME / ANDROID_SDK_ROOT）。
# 产物：./DuPlayer-v3.42-arm64.apk（已使用工程内 keystore/duplayer-release.jks 自动签名）
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
PROJ="$HERE/Android/LumenPlayer"
cd "$PROJ"

# 1) SDK 路径
if [[ ! -f local.properties ]]; then
  SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
  if [[ -z "$SDK" ]]; then
    echo "请设置 ANDROID_HOME，或复制 local.properties.example 为 local.properties 并填 sdk.dir" >&2
    exit 1
  fi
  printf 'sdk.dir=%s\n' "${SDK//://\\:}" > local.properties
fi

# 2) JDK 17（AGP 8.13.2 要求）
if [[ -n "${JAVA_HOME:-}" ]] && "$JAVA_HOME/bin/java" -version 2>&1 | grep -q 'version "17'; then
  :
elif java -version 2>&1 | grep -q 'version "17'; then
  :
else
  echo "需要 JDK 17，请设置 JAVA_HOME" >&2
  exit 1
fi

# 3) 仓库镜像：默认 Google/MavenCentral，网络不通时用 -Pmirror=cn 走国内镜像
if [[ "${1:-}" == "-Pmirror=cn" ]]; then
  INIT="$(mktemp)"
  cat > "$INIT" <<'EOF'
settingsEvaluated { settings ->
    settings.pluginManagement.repositories.clear()
    settings.pluginManagement.repositories {
        maven { url "https://mirrors.cloud.tencent.com/nexus/repository/maven-public/" }
        maven { url "https://maven.aliyun.com/repository/gradle-plugin" }
        gradlePluginPortal()
    }
    settings.dependencyResolutionManagement.repositories.clear()
    settings.dependencyResolutionManagement.repositories {
        maven { url "https://mirrors.cloud.tencent.com/nexus/repository/maven-public/" }
        maven { url "https://maven.aliyun.com/repository/google" }
    }
}
EOF
  echo "使用国内镜像：$INIT"
  GRADLE_ARGS=(--init-script "$INIT")
else
  GRADLE_ARGS=()
fi

# 4) 构建 release
chmod +x ./gradlew
./gradlew assembleRelease --no-daemon "${GRADLE_ARGS[@]}"

APK="app/build/outputs/apk/release/app-release.apk"
[[ -f "$APK" ]] || { echo "未找到构建产物 $APK" >&2; exit 1; }

OUT="$HERE/DuPlayer-v3.42-arm64.apk"
cp "$APK" "$OUT"
echo "已生成：$OUT"
echo "签名：工程内 keystore/duplayer-release.jks（与 v3.29~v3.32 同证书，可直接覆盖安装；更早版本不含该证书，需先卸载旧版）。"
