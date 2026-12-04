#!/bin/bash
# The full build kit (owner's request, 2026-12-04): every Java version, the Android NDK with CMake and Ninja, and the
# tools for React Native / Expo, Capacitor and Cordova projects — so any project builds without waiting for a download.
# Run with "update" to fetch the newest release of each. Arin also installs any of these by itself when a project needs it.
export DEBIAN_FRONTEND=noninteractive
UPD=""; [ "$1" = update ] && UPD="--update"
[ -f /etc/profile.d/arin-android.sh ] && . /etc/profile.d/arin-android.sh
if [ ! -x /usr/local/bin/arin-jdk ] || [ ! -x /usr/local/bin/arin-ndk ]; then
  echo "The Android build tools must be installed first."; exit 3
fi
echo "Space free before: $(df -h / 2>/dev/null | awk 'NR==2{print $4}')"
for n in 17 21 25 27; do
  echo "Java $n…"
  if arin-jdk $n $UPD >/dev/null; then echo "  ✓ Java $n"; else echo "  Java $n couldn't be installed now (Arin tries again when a project needs it)"; fi
done
echo "C/C++ kit: CMake and Ninja…"
command -v cmake >/dev/null 2>&1 && command -v ninja >/dev/null 2>&1 || { apt-get update >/dev/null 2>&1; apt-get install -y --no-install-recommends cmake ninja-build 2>&1 | tail -1; }
command -v cmake >/dev/null 2>&1 && echo "  ✓ $(cmake --version | head -1)"
echo "C/C++ kit: Android NDK…"
if D=$(arin-ndk "" $UPD); then echo "  ✓ NDK $(basename "$D")"; else echo "  No NDK for this phone's processor could be downloaded: apps with C/C++ code build on GitHub instead"; fi
echo "Node.js project tools (React Native, Expo, Capacitor, Cordova)…"
command -v node >/dev/null 2>&1 && command -v npm >/dev/null 2>&1 || apt-get install -y --no-install-recommends nodejs npm 2>&1 | tail -1
if command -v npm >/dev/null 2>&1; then
  npm install -g cordova --no-audit --no-fund >/dev/null 2>&1 && echo "  ✓ Cordova $(cordova --version 2>/dev/null | tail -1)" || echo "  Cordova couldn't be installed now (Arin tries again when a project needs it)"
  echo "  ✓ Node.js $(node -v 2>/dev/null), npm $(npm -v 2>/dev/null) (React Native, Expo and Capacitor use their own project tools)"
fi
echo "Space free after: $(df -h / 2>/dev/null | awk 'NR==2{print $4}')"
echo "BUILD_KIT_READY"
