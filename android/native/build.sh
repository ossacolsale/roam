#!/usr/bin/env bash
set -euo pipefail
ndk="${ANDROID_NDK_HOME:-$ANDROID_HOME/ndk/28.2.13676358}"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android26-clang"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384 -C strip=symbols"
cargo build --locked --release -p roam-android --target aarch64-linux-android
install -Dm644 target/aarch64-linux-android/release/libroam_android.so \
    android/app/build/native/arm64-v8a/libroam_android.so
