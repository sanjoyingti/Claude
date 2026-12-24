#!/usr/bin/env bash
# Builds Arin 415. The APK is written to app/build/outputs/apk/debug/app-debug.apk
cd "$(dirname "$0")" && chmod +x gradlew && ./gradlew -I gradle/arin-415.init.gradle assembleDebug "$@"
