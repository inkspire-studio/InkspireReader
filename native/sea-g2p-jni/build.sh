#!/usr/bin/env bash
# Rebuilds libsea_g2p_jni.so for arm64 phones into app/src/main/jniLibs. Needs rustup with the aarch64-linux-android target,
# cargo-ndk, and an Android NDK (ANDROID_NDK_HOME, or the newest one under the SDK).
set -euo pipefail
cd "$(dirname "$0")"
if [ -z "${ANDROID_NDK_HOME:-}" ]; then
    sdk="${ANDROID_HOME:-${LOCALAPPDATA:-$HOME}/Android/Sdk}"
    ANDROID_NDK_HOME="$(ls -d "$sdk"/ndk/* | sort -V | tail -1)"
    export ANDROID_NDK_HOME
fi
cargo ndk --platform 26 -t arm64-v8a -o ../../app/src/main/jniLibs build --release
# cargo-ndk copies every cdylib in the build, including sea-g2p's own, which the app does not load.
rm -f ../../app/src/main/jniLibs/arm64-v8a/libsea_g2p_rs.so
