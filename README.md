# Arin player

Android video player that writes English subtitles for whatever language is spoken. Rebuilt from the 1.14 APK.

Build: `./gradlew assembleRelease` (JDK 17, Android SDK 35, NDK 27.2.12479018). The APK is in `app/build/outputs/apk/release`.
Every push to the `arin-player` branch is built, tried on an emulator and released by `.github/workflows/arin-player.yml`.

- `engine/` listening, checking, translating, background service (`Pipeline.kt` is the heart)
- `ui/` screens, `online/` web videos, `vr/` VR mode, `update/` updates inside the app
- `app/arinplayer.keystore` signs every version. Keep it: without it a new version can't be installed over the old one.

For a new version raise `versionCode` and `versionName` in `app/build.gradle.kts` and edit `CHANGES.md`.
