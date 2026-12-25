#!/bin/bash
# Builds the native libraries into ./distribution inside a Linux container.
# Needs only Docker Desktop, running. Put this file in the project's root folder.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")" && pwd)"
[ -f "$ROOT/libbaresip-android/Makefile" ] || { echo "libbaresip-android/Makefile not found; run this from the project folder"; exit 1; }
docker info >/dev/null 2>&1 || { echo "Start Docker Desktop first"; exit 1; }
mkdir -p "$ROOT/distribution"

# The named volume keeps the NDK and sources, so a rerun does not download them again
docker run --rm -i --platform linux/amd64 \
    -v "$ROOT:/project" -v baresip4flip-build:/build \
    -e ABIS="${ABIS:-armeabi-v7a arm64-v8a}" \
    debian:13 bash -s <<'CONTAINER'
set -euo pipefail
export DEBIAN_FRONTEND=noninteractive
apt-get update -qq
apt-get install -y -qq build-essential git wget unzip patch perl python3 cmake \
    autoconf automake libtool m4 pkg-config ca-certificates >/dev/null

# Android NDK r30 (30.0.16248370), the version the app uses
NDK=/build/android-ndk-r30
if [ ! -f /build/.ndk-ok ]; then
    wget -q --show-progress -O /build/ndk.zip https://dl.google.com/android/repository/android-ndk-r30-linux.zip
    echo "5107f898313790e449e87eee2183d9a20602dee9  /build/ndk.zip" | sha1sum -c -
    rm -rf "$NDK"
    unzip -q /build/ndk.zip -d /build
    rm /build/ndk.zip
    touch /build/.ndk-ok
fi

mkdir -p /build/src
cp /project/libbaresip-android/Makefile /project/libbaresip-android/*patch* /build/src/
[ ! -d /project/libbaresip-android/baresip-app-modules ] ||
    cp -r /project/libbaresip-android/baresip-app-modules /build/src/
cd /build/src
if [ ! -f /build/.sources-ok ]; then
    make download-sources
    touch /build/.sources-ok
fi

for ABI in $ABIS; do
    make libbaresip ANDROID_TARGET_ARCH="$ABI" NDK_PATH="$NDK" OUTPUT_DIR=/project/distribution
done
echo "Done. Now build the app in Android Studio."
CONTAINER
