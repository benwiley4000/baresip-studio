#!/bin/bash
# Builds the native libraries the app links against into ./distribution (run once, on macOS).
# Needs: Homebrew, and the NDK from Android Studio (SDK Manager > SDK Tools > NDK).
set -euo pipefail
ROOT="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
NDK_VERSION="$(sed -n 's/.*ndkVersion = "\(.*\)".*/\1/p' "$ROOT/app/build.gradle.kts")"
NDK="$SDK/ndk/$NDK_VERSION"
[ -d "$NDK" ] || { echo "Install NDK $NDK_VERSION in Android Studio first ($NDK not found)"; exit 1; }
command -v brew >/dev/null || { echo "Homebrew is required: https://brew.sh"; exit 1; }
brew install cmake autoconf automake libtool pkg-config wget

BREW="$(brew --prefix)"
TOOLS="$NDK/toolchains/llvm/prebuilt/darwin-x86_64/bin"
# GNU libtool names (libtoolize) first, then Homebrew, then the system
BUILD_PATH="$TOOLS:$BREW/opt/libtool/libexec/gnubin:$BREW/bin:/usr/bin:/bin:/usr/sbin"

cd "$ROOT/libbaresip-android"
[ -f Makefile ] || { git -C "$ROOT" submodule update --init; }
[ -d baresip ] || make download-sources

for ABI in ${ABIS:-armeabi-v7a arm64-v8a}; do
    make libbaresip ANDROID_TARGET_ARCH="$ABI" NDK_PATH="$NDK" \
        OUTPUT_DIR="$ROOT/distribution" PATH="$BUILD_PATH" CPU_COUNT="$(sysctl -n hw.ncpu)"
done
echo "Done. Now build the app in Android Studio."
