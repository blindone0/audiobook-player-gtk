#!/bin/bash
# Builds the debug APK with the toolchain in ~/android-build.   usage: ./build.sh [gradle args]
export JAVA_HOME="$HOME/android-build/jdk" ANDROID_HOME="$HOME/android-build/sdk"
export PATH="$JAVA_HOME/bin:$PATH"
cd "$(dirname "$(readlink -f "$0")")"
exec "$HOME/android-build/gradle/bin/gradle" --console=plain -q "${@:-:app:assembleDebug}"
