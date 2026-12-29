#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
NDK_DIR="${ANDROID_NDK_HOME:-${ANDROID_HOME:-/opt/android-sdk}/ndk/27.2.12479018}"

if [[ ! -d "$NDK_DIR" ]]; then
  echo "Android NDK not found at $NDK_DIR" >&2
  echo "Install it with: sdkmanager \"ndk;27.2.12479018\"" >&2
  exit 1
fi

export ANDROID_NDK_HOME="$NDK_DIR"

echo "==> Checking Rust Android targets..."
rustup target add aarch64-linux-android x86_64-linux-android >/dev/null

echo "==> Cross-compiling librustybrowser_core.so (arm64-v8a, x86_64)..."
cargo ndk -t arm64-v8a -t x86_64 -o "$ROOT/android/app/src/main/jniLibs" build --release --lib

BUILD_TYPE="${BUILD_TYPE:-debug}"
if [[ "$BUILD_TYPE" == "release" ]]; then
  GRADLE_TASK="assembleRelease"
  APK="$ROOT/android/app/build/outputs/apk/release/app-release.apk"
else
  GRADLE_TASK="assembleDebug"
  APK="$ROOT/android/app/build/outputs/apk/debug/app-debug.apk"
fi

echo "==> Building ${BUILD_TYPE} APK with Gradle (${GRADLE_TASK})..."
(
  cd "$ROOT/android"
  if [[ -x ./gradlew ]]; then
    ./gradlew "$GRADLE_TASK"
  else
    gradle "$GRADLE_TASK"
  fi
)

if [[ -f "$APK" ]]; then
  echo "==> Built APK: $APK"
  ls -lh "$APK"
else
  echo "Expected APK not found at $APK" >&2
  exit 1
fi
