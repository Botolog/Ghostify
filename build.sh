#!/usr/bin/env bash
set -euo pipefail

REPO_DIR="$(cd "$(dirname "$0")" && pwd)"
APP_DIR="$REPO_DIR/app"
LOCAL_PROPS="$APP_DIR/local.properties"
TOOLCHAIN="${GHOSTIFY_TOOLCHAIN:-/home/duck/.toolchain}"

export JAVA_HOME="${GHOSTIFY_JAVA_HOME:-$TOOLCHAIN/jdk-17.0.21.1+2}"
export ANDROID_HOME="${GHOSTIFY_ANDROID_HOME:-$TOOLCHAIN/android-sdk}"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
export PATH="$TOOLCHAIN/python/bin:$JAVA_HOME/bin:$PATH"

if [[ ! -d "$ANDROID_HOME" ]]; then
  echo "ERROR: Android SDK not found at $ANDROID_HOME"
  exit 1
fi

echo "Using JDK: $JAVA_HOME"
echo "Using Android SDK: $ANDROID_HOME"

# Keep Gradle pointed at the complete toolchain SDK.
printf 'sdk.dir=%s\n' "$ANDROID_HOME" > "$LOCAL_PROPS"

cd "$APP_DIR"
./gradlew :app:assembleDebug --no-daemon --console=plain

echo ""
echo "Build complete. APK at: app/app/build/outputs/apk/debug/app-debug.apk"
