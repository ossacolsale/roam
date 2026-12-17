#!/usr/bin/env bash
set -euo pipefail
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/28.2.13676358"
"$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" "platforms;android-35" "build-tools;35.0.0" "ndk;28.2.13676358"
rustup target add aarch64-linux-android
cargo test --locked -p roam-core -p roam-android
android/gradlew -p android testDebugUnitTest lintDebug assembleDebug assembleRelease
bash android/verify.sh android/app/build/outputs/apk/debug/app-debug.apk debug
bash android/verify.sh android/app/build/outputs/apk/release/app-release-unsigned.apk unsigned
