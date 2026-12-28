#!/usr/bin/env bash
# Builds Arin with One Brain. The APK is written to app/build/outputs/apk/debug/app-debug.apk
cd "$(dirname "$0")" && chmod +x gradlew && ./gradlew -I gradle/one-brain.init.gradle assembleDebug "$@"
