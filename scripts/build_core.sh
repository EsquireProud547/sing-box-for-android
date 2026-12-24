#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"
ANDROID_DIR="$ROOT_DIR/clients/android"
VERSION="${VERSION:-1.15.0-beta.6}"

export JAVA_HOME="${JAVA_HOME:-/usr/lib/jvm/java-21-openjdk}"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
if [ -z "${ANDROID_NDK_HOME:-}" ] || [ ! -d "${ANDROID_NDK_HOME:-}" ]; then
  if [ -d "$ANDROID_HOME/ndk/28.0.13004108" ]; then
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

# All bundled AARs and Root libboxcore.so target arm64-v8a (matching app/build.gradle.kts splits.abi).
echo "==> Building libbox.aar via sing-ffi (non-Root VPN Service, NDK $NDK_VERSION)"
mkdir -p "$ANDROID_DIR/app/libs"
go tool sing-ffi build experimental/libbox/ffi.json \
  --platform android-main \
  --target android/arm64 \
  --set "VERSION=$VERSION" \
  --set "NDK_VERSION=$NDK_VERSION" \
  --set "OUT=$ANDROID_DIR/app/libs"

echo "==> Building libbox-legacy.aar (flavor otherLegacy, minSdk 21)"
go tool sing-ffi build experimental/libbox/ffi.json \
  --platform android-legacy \
  --target android/arm64 \
  --set "VERSION=$VERSION" \
  --set "NDK_VERSION=$NDK_VERSION" \
  --set "OUT=$ANDROID_DIR/app/libs"

echo "==> Building libboxcore.so (Root TUN standalone binary)"
mkdir -p "$ANDROID_DIR/app/src/main/jniLibs/arm64-v8a"
CGO_ENABLED=0 GOOS=android GOARCH=arm64 go build -trimpath -buildvcs=false \
  -tags "with_gvisor,with_quic,with_wireguard,with_utls,with_clash_api,with_openvpn,with_openconnect,with_ikev2,with_sstp,with_usbip,with_tailscale,badlinkname,tfogo_checklinkname0" \
  -ldflags "-X github.com/sagernet/sing-box/constant.Version=$VERSION -X runtime.godebugDefault=multipathtcp=0,tlssha1=1 -checklinkname=0 -s -w -buildid=" \
  -o "$ANDROID_DIR/app/src/main/jniLibs/arm64-v8a/libboxcore.so" ./cmd/sing-box

echo "Done."
