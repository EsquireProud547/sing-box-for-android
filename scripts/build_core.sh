#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"
ANDROID_DIR="$ROOT_DIR/clients/android"
VERSION="${VERSION:-1.15.0-beta.6}"

export JAVA_HOME="${JAVA_HOME:-/usr/lib/jvm/java-21-openjdk}"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
if [ -z "${ANDROID_NDK_HOME:-}" ] || [ ! -d "${ANDROID_NDK_HOME:-}" ]; then
  if [ -n "${NDK_VERSION:-}" ] && [ -d "$ANDROID_HOME/ndk/$NDK_VERSION" ]; then
    export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/$NDK_VERSION"
  elif [ -d "$ANDROID_HOME/ndk/28.0.13004108" ]; then
    export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/28.0.13004108"
  elif [ -d "$ANDROID_HOME/ndk" ]; then
    LATEST_NDK="$(ls -1 "$ANDROID_HOME/ndk" | sort -V | tail -n 1)"
    if [ -n "$LATEST_NDK" ]; then
      export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/$LATEST_NDK"
    fi
  fi
fi
NDK_VERSION="${NDK_VERSION:-$(basename "${ANDROID_NDK_HOME:-28.0.13004108}")}"
export PATH="$(go env GOPATH)/bin:$PATH"
if ! command -v kotlinc >/dev/null 2>&1 && [ -d "/opt/android-studio/plugins/Kotlin/kotlinc/bin" ]; then
  export PATH="/opt/android-studio/plugins/Kotlin/kotlinc/bin:$PATH"
fi

cd "$ROOT_DIR"

# All bundled AARs and Root launcher libboxcore.so target arm64-v8a (matching app/build.gradle.kts splits.abi).
echo "==> Building libbox.aar via sing-ffi (VPN + Root shared core, NDK $NDK_VERSION)"
mkdir -p "$ANDROID_DIR/app/libs"
go tool sing-ffi build experimental/libbox/ffi.json \
  --platform android-main \
  --target android/arm64 \
  --set "VERSION=$VERSION" \
  --set "NDK_VERSION=$NDK_VERSION" \
  --set "OUT=$ANDROID_DIR/app/libs"

echo "==> Building libbox-legacy.aar (flavor otherLegacy, minSdk 23)"
go tool sing-ffi build experimental/libbox/ffi.json \
  --platform android-legacy \
  --target android/arm64 \
  --set "VERSION=$VERSION" \
  --set "NDK_VERSION=$NDK_VERSION" \
  --set "OUT=$ANDROID_DIR/app/libs"

echo "==> Verifying exported narabox_run_root symbol in libbox.so"
TMP_LIB="$(mktemp)"
trap 'rm -f "$TMP_LIB"' EXIT
for aar in "$ANDROID_DIR/app/libs/libbox.aar" "$ANDROID_DIR/app/libs/libbox-legacy.aar"; do
  unzip -p "$aar" jni/arm64-v8a/libbox.so > "$TMP_LIB"
  if ! nm -D "$TMP_LIB" | grep -E ' T narabox_run_root$' >/dev/null; then
    echo "ERROR: $aar libbox.so does not export narabox_run_root!" >&2
    exit 1
  fi
done

echo "==> Building lightweight libboxcore.so launcher (delegates to sibling libbox.so)"
mkdir -p "$ANDROID_DIR/app/src/main/jniLibs/arm64-v8a"
HOST_OS="$(uname -s | tr '[:upper:]' '[:lower:]')"
NDK_CLANG="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/${HOST_OS}-x86_64/bin/aarch64-linux-android23-clang"
if [ ! -x "$NDK_CLANG" ]; then
  echo "ERROR: NDK clang not found at $NDK_CLANG" >&2
  exit 1
fi
"$NDK_CLANG" -Os -Wall -Wextra -fPIE -pie \
  -Wl,-z,max-page-size=16384 -s \
  -o "$ANDROID_DIR/app/src/main/jniLibs/arm64-v8a/libboxcore.so" \
  "$ANDROID_DIR/scripts/narabox_launcher.c" -ldl

ls -lh "$ANDROID_DIR/app/libs/libbox.aar" "$ANDROID_DIR/app/libs/libbox-legacy.aar" "$ANDROID_DIR/app/src/main/jniLibs/arm64-v8a/libboxcore.so"
echo "Done."
