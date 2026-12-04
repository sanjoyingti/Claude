set -e
export DEBIAN_FRONTEND=noninteractive
# Downloads go through arin-fetch so Arin shows MB, %, speed and time left (falls back to plain curl).
fetch(){ if command -v arin-fetch >/dev/null 2>&1; then arin-fetch "$@"; else curl -fL --retry 5 -sS -o "$2" "$1"; fi; }
ARCH=$(uname -m)

# 1. JDK 21, Gradle, and the small tools the rest of this script needs
if ! command -v javac >/dev/null 2>&1 || ! command -v unzip >/dev/null 2>&1 || ! command -v curl >/dev/null 2>&1; then
  apt-get update
  apt-get install -y --no-install-recommends openjdk-21-jdk-headless unzip zip curl
fi
G=@@GRADLE@@
if [ ! -x /opt/gradle-$G/bin/gradle ]; then
  echo "Downloading Gradle $G…"
  fetch https://services.gradle.org/distributions/gradle-$G-bin.zip /tmp/gradle.zip "Gradle $G"
  mkdir -p /opt && unzip -q -o /tmp/gradle.zip -d /opt && rm /tmp/gradle.zip
fi
ln -sf /opt/gradle-$G/bin/gradle /usr/local/bin/gradle

# 2. Android SDK: command-line tools, platform, build-tools, platform-tools, licences
export ANDROID_HOME=/opt/android-sdk
mkdir -p $ANDROID_HOME
if [ ! -x $ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager ]; then
  echo "Downloading the Android SDK command-line tools…"
  Z=$(curl -fsSL https://dl.google.com/android/repository/repository2-3.xml | grep -o 'commandlinetools-linux-[0-9]*_latest.zip' | sort -V | tail -1)
  [ -n "$Z" ] || Z=commandlinetools-linux-13114758_latest.zip
  fetch "https://dl.google.com/android/repository/$Z" /tmp/clt.zip "Android SDK command-line tools"
  rm -rf /tmp/clt && unzip -q /tmp/clt.zip -d /tmp/clt && rm /tmp/clt.zip
  mkdir -p $ANDROID_HOME/cmdline-tools && rm -rf $ANDROID_HOME/cmdline-tools/latest
  mv /tmp/clt/cmdline-tools $ANDROID_HOME/cmdline-tools/latest
fi
SDKM=$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager
yes | $SDKM --sdk_root=$ANDROID_HOME --licenses >/dev/null 2>&1 || true
# Android SDK packages one at a time (owner's request, 2026-12-04): sdkmanager first; if it can't (an exact version that
# doesn't exist, a broken sdkmanager, a bad network moment), Arin reads Google's repository list itself, picks the
# package — or the newest release of that line (build-tools;37.0.0 → newest 37.x) — and downloads it directly.
mkdir -p /usr/local/lib
cat > /usr/local/lib/arin-sdk-url.py <<'PY'
import sys, re, urllib.request, xml.etree.ElementTree as ET
want = sys.argv[1]
base = "https://dl.google.com/android/repository/"
xml = urllib.request.urlopen(base + "repository2-3.xml", timeout=60).read()
root = ET.fromstring(xml)
def local(t): return t.rsplit('}', 1)[-1]
pkgs = {}
for p in root.iter():
    if local(p.tag) != "remotePackage": continue
    path = p.get("path", "")
    ch = ""
    url = None
    for e in p.iter():
        n = local(e.tag)
        if n == "channelRef": ch = e.get("ref", "")
        if n == "archive":
            host = None; u = None
            for a in e.iter():
                if local(a.tag) == "host-os": host = (a.text or "").strip()
                if local(a.tag) == "url" and u is None: u = (a.text or "").strip()
            if host in (None, "", "linux") and u: url = u
    if url and ch in ("", "channel-0"): pkgs[path] = url
def vkey(p): return [int(x) for x in re.findall(r"\d+", p)]
if want in pkgs:
    print(want, base + pkgs[want]); sys.exit(0)
m = re.match(r"platforms;android-(\d+)$", want)
if m:
    # Since Android 36.1 Google names platforms with a minor version: android-37 is "android-37.0" (else the newest 37.x).
    n = m.group(1)
    if "platforms;android-%s.0" % n in pkgs:
        print("platforms;android-%s.0" % n, base + pkgs["platforms;android-%s.0" % n]); sys.exit(0)
    c = sorted([p for p in pkgs if re.match(r"platforms;android-%s\.\d+$" % n, p)], key=vkey)
    if c: print(c[-1], base + pkgs[c[-1]]); sys.exit(0)
m = re.match(r"build-tools;(\d+)", want)
if m:
    c = sorted([p for p in pkgs if re.match(r"build-tools;%s\.\d+\.\d+$" % m.group(1), p)], key=vkey)
    if c: print(c[-1], base + pkgs[c[-1]]); sys.exit(0)
sys.exit(1)
PY
cat > /usr/local/bin/arin-sdk-get <<'G'
#!/bin/bash
# Usage: arin-sdk-get "platforms;android-37" "build-tools;37.0.0" …  — installs each Android SDK package that's missing.
export ANDROID_HOME="${ANDROID_HOME:-/opt/android-sdk}"
SDKM="$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager"
fetch(){ if command -v arin-fetch >/dev/null 2>&1; then arin-fetch "$@"; else curl -fL --retry 5 -sS -o "$2" "$1"; fi; }
have(){ local d="$ANDROID_HOME/$(echo "$1" | tr ';' '/')"; [ -f "$d/source.properties" ] || [ -f "$d/package.xml" ]; }
rc=0
for P in "$@"; do
  have "$P" && continue
  if [ -x "$SDKM" ]; then yes | "$SDKM" --sdk_root="$ANDROID_HOME" "$P" 2>&1 | grep -v '^\[' | tail -2; fi
  have "$P" && continue
  # build-tools;X.0.0 that doesn't exist: the newest X.y.z already here is enough.
  case "$P" in build-tools\;*) M=${P#build-tools;}; M=${M%%.*}; ls -d "$ANDROID_HOME/build-tools/$M".*/ >/dev/null 2>&1 && continue ;; esac
  L=$(python3 /usr/local/lib/arin-sdk-url.py "$P" 2>/dev/null) || { echo "Android SDK: $P isn't in Google's list"; rc=1; continue; }
  REAL=${L%% *}; URL=${L#* }
  have "$REAL" && continue
  echo "Downloading $REAL directly from Google…"
  rm -rf /tmp/sdkpkg && mkdir -p /tmp/sdkpkg
  if fetch "$URL" /tmp/sdkpkg/pkg.zip "$REAL" && unzip -q /tmp/sdkpkg/pkg.zip -d /tmp/sdkpkg/x; then
    TOPD=$(find /tmp/sdkpkg/x -mindepth 1 -maxdepth 1 -type d | head -1)
    DEST="$ANDROID_HOME/$(echo "$REAL" | tr ';' '/')"
    if [ -n "$TOPD" ]; then mkdir -p "$(dirname "$DEST")"; rm -rf "$DEST"; mv "$TOPD" "$DEST"; echo "Installed $REAL"; else rc=1; fi
  else
    echo "Couldn't download $REAL"; rc=1
  fi
  rm -rf /tmp/sdkpkg
done
exit $rc
G
chmod +x /usr/local/bin/arin-sdk-get
echo "Installing Android platform @@SDK@@ + build-tools + platform-tools…"
# One package at a time: one version that doesn't exist no longer stops the others. A fallback platform + build-tools
# too, so projects with a lower compileSdk also build. Gradle fetches the rest.
arin-sdk-get "platforms;android-@@SDK@@" "build-tools;@@SDK@@.0.0" "platform-tools" "platforms;android-35" "build-tools;35.0.0" || true

# 3. Native host tools for this CPU. Google ships aapt2/aidl/zipalign as x86-64 Linux binaries only, so on
#    an ARM phone Gradle's downloaded aapt2 fails with "Exec format error". Fetch native arm64 builds.
mkdir -p $ANDROID_HOME/arin
A2=$ANDROID_HOME/arin/aapt2
AIDL=$ANDROID_HOME/arin/aidl
ZA=$ANDROID_HOME/arin/zipalign
# Fetch if ANY of the three is missing (so an existing install that only has aapt2 still gains aidl/zipalign).
NEED=0
if [ "$ARCH" != "x86_64" ]; then
  TZ= "$A2" version >/dev/null 2>&1 || NEED=1
  [ -x "$AIDL" ] || NEED=1
  [ -x "$ZA" ] || NEED=1
fi
if [ "$NEED" = 1 ]; then
  echo "Getting native aapt2/aidl/zipalign for $ARCH…"
  for REPO in lzhiyong/android-sdk-tools hamza72x/android-sdk-linux-arm64; do
    URL=$(curl -fsSL "https://api.github.com/repos/$REPO/releases" | grep -o 'https://[^"]*\.\(zip\|tar\.gz\|tar\.xz\)' | grep -i "$ARCH" | grep -iv 'windows\|darwin\|macos' | head -1 || true)
    [ -n "$URL" ] || continue
    rm -rf /tmp/a2 && mkdir -p /tmp/a2
    fetch "$URL" /tmp/a2/pkg "native aapt2 tools" || continue
    case "$URL" in *.zip) unzip -q -o /tmp/a2/pkg -d /tmp/a2 ;; *) tar -xf /tmp/a2/pkg -C /tmp/a2 ;; esac
    for T in aapt2 aidl zipalign; do
      [ -x "$ANDROID_HOME/arin/$T" ] && continue
      F=$(find /tmp/a2 -type f -name "$T" | head -1)
      [ -n "$F" ] && { cp "$F" "$ANDROID_HOME/arin/$T"; chmod +x "$ANDROID_HOME/arin/$T"; }
    done
    TZ= "$A2" version >/dev/null 2>&1 && [ -x "$AIDL" ] && [ -x "$ZA" ] && { echo "native tools from $REPO"; break; }
  done
  if ! TZ= "$A2" version >/dev/null 2>&1; then
    echo "Trying Ubuntu's aapt2…"
    apt-get install -y --no-install-recommends aapt >/dev/null 2>&1 || true
    command -v aapt2 >/dev/null 2>&1 && ln -sf "$(command -v aapt2)" "$A2"
  fi
fi
# Drop native aidl/zipalign over the x86-64 copies inside each build-tools dir (used for AIDL + packaging).
if [ "$ARCH" != "x86_64" ] && [ -d "$ANDROID_HOME/build-tools" ]; then
  for BT in "$ANDROID_HOME"/build-tools/*/; do
    [ -x "$AIDL" ] && cp "$AIDL" "${BT}aidl" 2>/dev/null || true
    [ -x "$ZA" ] && cp "$ZA" "${BT}zipalign" 2>/dev/null || true
  done
fi

# 4. A debug keystore so debug builds always sign (AGP usually creates this itself; make sure it's there).
mkdir -p /root/.android
KS=/root/.android/debug.keystore
if [ ! -f "$KS" ] && command -v keytool >/dev/null 2>&1; then
  keytool -genkeypair -keystore "$KS" -storepass android -keypass android -alias androiddebugkey \
    -keyalg RSA -keysize 2048 -validity 10000 -dname 'CN=Android Debug,O=Android,C=US' >/dev/null 2>&1 || true
fi

# 5. Gradle settings for a phone: less memory, no background daemon, and the native aapt2.
mkdir -p /root/.gradle
{
  echo "org.gradle.jvmargs=-Xmx1536m -XX:MaxMetaspaceSize=512m -Dfile.encoding=UTF-8"
  echo "org.gradle.daemon=false"
  echo "org.gradle.workers.max=2"
  echo "kotlin.compiler.execution.strategy=in-process"
  echo "android.builder.sdkDownload=true"
  if [ "$ARCH" != "x86_64" ] && TZ= "$A2" version >/dev/null 2>&1; then echo "android.aapt2FromMavenOverride=$A2"; fi
} > /root/.gradle/gradle.properties
cat > /etc/profile.d/arin-android.sh <<'P'
export ANDROID_HOME=/opt/android-sdk
export ANDROID_SDK_ROOT=/opt/android-sdk
export PATH=$PATH:/opt/android-sdk/cmdline-tools/latest/bin:/opt/android-sdk/platform-tools
P

# 6a. arin-jdk / arin-ndk: any Java version or an NDK, downloaded the first time a project needs it (owner's request, 2026-12-04).
mkdir -p /opt/arin-jdks
cat > /usr/local/bin/arin-jdk <<'J'
#!/bin/bash
# Usage: arin-jdk <17|21|25|27|11…>  — makes sure that Java (JDK) is installed and prints its folder (JAVA_HOME).
# Newest Eclipse Temurin release for this CPU; falls back to Ubuntu's openjdk package.
N="$1"; [ -n "$N" ] || { echo "Usage: arin-jdk 17|21|25|27" >&2; exit 2; }
D=/opt/arin-jdks/$N
fetch(){ if command -v arin-fetch >/dev/null 2>&1; then arin-fetch "$@" >&2; else curl -fL --retry 5 -sS -o "$2" "$1"; fi; }
paths(){ mkdir -p /root/.gradle; P=/root/.gradle/gradle.properties; touch "$P"
  L=$(ls -d /opt/arin-jdks/*/ 2>/dev/null | sed 's:/$::' | paste -sd, -)
  grep -v '^org.gradle.java.installations.paths=' "$P" > "$P.tmp"; [ -n "$L" ] && echo "org.gradle.java.installations.paths=$L" >> "$P.tmp"; mv "$P.tmp" "$P"; }
if [ "$2" = "--update" ] && [ -d "$D" ] && [ ! -L "$D" ]; then rm -rf "$D"; fi
if [ -x "$D/bin/javac" ]; then paths; echo "$D"; exit 0; fi
mkdir -p /opt/arin-jdks
for c in /usr/lib/jvm/java-$N-openjdk-*; do [ -x "$c/bin/javac" ] && { ln -sfn "$c" "$D"; paths; echo "$D"; exit 0; }; done
case "$(uname -m)" in aarch64|arm64) A=aarch64;; x86_64) A=x64;; *) A=$(uname -m);; esac
echo "Downloading Java $N (Eclipse Temurin, newest release)…" >&2
rm -rf /tmp/jdk$N && mkdir -p /tmp/jdk$N
if fetch "https://api.adoptium.net/v3/binary/latest/$N/ga/linux/$A/jdk/hotspot/normal/eclipse" /tmp/jdk$N/pkg.tar.gz "Java $N" && tar -xzf /tmp/jdk$N/pkg.tar.gz -C /tmp/jdk$N 2>/dev/null; then
  X=$(find /tmp/jdk$N -maxdepth 3 -path '*/bin/javac' | head -1)
  [ -n "$X" ] && { rm -rf "$D"; mv "$(dirname "$(dirname "$X")")" "$D"; }
fi
rm -rf /tmp/jdk$N
if [ ! -x "$D/bin/javac" ]; then
  echo "Temurin $N isn't available — trying Ubuntu's openjdk-$N…" >&2
  export DEBIAN_FRONTEND=noninteractive
  apt-get install -y --no-install-recommends openjdk-$N-jdk-headless >&2 2>&1 || { apt-get update >&2 2>&1; apt-get install -y --no-install-recommends openjdk-$N-jdk-headless >&2 2>&1; } || true
  for c in /usr/lib/jvm/java-$N-openjdk-*; do [ -x "$c/bin/javac" ] && ln -sfn "$c" "$D"; done
fi
[ -x "$D/bin/javac" ] || { echo "Java $N couldn't be installed." >&2; exit 1; }
paths; echo "$D"
J
chmod +x /usr/local/bin/arin-jdk

cat > /usr/local/bin/arin-ndk <<'N'
#!/bin/bash
# Usage: arin-ndk [version]  — makes sure an Android NDK that runs on this phone is installed and prints its folder.
# PCs (x86-64): Google's NDK through sdkmanager. ARM phones: Google makes the NDK for PCs only, so a community build of
# the same NDK for ARM64 Linux is used; if none can be found, C/C++ projects build on GitHub instead.
export ANDROID_HOME="${ANDROID_HOME:-/opt/android-sdk}"
WANT="$1"
fetch(){ if command -v arin-fetch >/dev/null 2>&1; then arin-fetch "$@" >&2; else curl -fL --retry 5 -sS -o "$2" "$1"; fi; }
if [ "$(uname -m)" = x86_64 ]; then
  V=${WANT:-29.0.14206865}
  [ -d "$ANDROID_HOME/ndk/$V" ] || yes | "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" --sdk_root="$ANDROID_HOME" "ndk;$V" >&2
  [ -d "$ANDROID_HOME/ndk/$V" ] && { echo "$ANDROID_HOME/ndk/$V"; exit 0; }
  exit 1
fi
D=$(ls -d /opt/arin-ndk/*/ 2>/dev/null | sort -V | tail -1)
if [ -z "$D" ] || [ "$2" = "--update" ]; then
  echo "Downloading an Android NDK built for ARM64 Linux…" >&2
  for REPO in HomuHomu833/android-ndk-custom SnowNF/ndk-aarch64-linux; do
    URL=$( { curl -fsSL "https://api.github.com/repos/$REPO/releases" 2>/dev/null; curl -fsSL "https://github.com/$REPO/releases/expanded_assets/$(curl -fsSLI -o /dev/null -w '%{url_effective}' https://github.com/$REPO/releases/latest 2>/dev/null | sed 's:.*/tag/::')" 2>/dev/null | sed 's:href=":\nhttps\://github.com:g'; } \
      | grep -oE 'https://github\.com/[^" ]*/releases/download/[^" ]*\.(zip|tar\.xz|tar\.gz|tar\.zst|7z)' \
      | grep -iE 'aarch64|arm64' | grep -iE 'linux' | grep -viE 'musl|windows|darwin|macos|termux|bionic|riscv|x86' | head -1 || true)
    [ -n "$URL" ] || continue
    rm -rf /tmp/ndk && mkdir -p /tmp/ndk
    fetch "$URL" /tmp/ndk/pkg "Android NDK (ARM64)" || continue
    case "$URL" in
      *.zip) unzip -q /tmp/ndk/pkg -d /tmp/ndk ;;
      *.7z) 7z x -o/tmp/ndk /tmp/ndk/pkg >/dev/null ;;
      *.zst) tar --zstd -xf /tmp/ndk/pkg -C /tmp/ndk ;;
      *) tar -xf /tmp/ndk/pkg -C /tmp/ndk ;;
    esac
    rm -f /tmp/ndk/pkg
    SP=$(find /tmp/ndk -maxdepth 3 -name source.properties | head -1)
    [ -n "$SP" ] || continue
    S=$(dirname "$SP")
    V=$(grep -oE 'Pkg.Revision *= *[0-9.]+' "$SP" | grep -oE '[0-9.]+$')
    mkdir -p /opt/arin-ndk && rm -rf "/opt/arin-ndk/${V:-ndk}" && mv "$S" "/opt/arin-ndk/${V:-ndk}"
    break
  done
  rm -rf /tmp/ndk
  D=$(ls -d /opt/arin-ndk/*/ 2>/dev/null | sort -V | tail -1)
fi
[ -n "$D" ] || { echo "No Android NDK for ARM64 could be downloaded: apps with C/C++ code build on GitHub instead." >&2; exit 1; }
D=${D%/}
# Gradle looks for the NDK in the SDK's ndk/<version> folder: point it there too.
V=$(basename "$D"); mkdir -p "$ANDROID_HOME/ndk"; [ -e "$ANDROID_HOME/ndk/$V" ] || ln -sfn "$D" "$ANDROID_HOME/ndk/$V"
# CMake and Ninja that run on this CPU (Google's SDK copies are for PCs only).
command -v cmake >/dev/null 2>&1 && command -v ninja >/dev/null 2>&1 || DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends cmake ninja-build >&2 2>&1 || true
echo "$D"
N
chmod +x /usr/local/bin/arin-ndk
arin-jdk 21 >/dev/null 2>&1 || true

# 6. arin-build: self-healing compiler for Android projects (auto-installs missing tools/SDK platforms, Java versions, NDK
#    and CMake, and retries env errors).
cat > /usr/local/bin/arin-build <<'B'
#!/bin/bash
# Usage: arin-build /path/to/project  — builds a debug APK and prints ARIN_APK=<path> when it works.
# Android Studio projects (Gradle, Kotlin/Java, C/C++), React Native / Expo, Capacitor and Cordova projects.
set -o pipefail
[ -f /etc/profile.d/arin-android.sh ] && . /etc/profile.d/arin-android.sh
export ANDROID_HOME="${ANDROID_HOME:-/opt/android-sdk}"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
export UV_USE_IO_URING=0 GLIBC_TUNABLES=glibc.pthread.rseq=0
export DEBIAN_FRONTEND=noninteractive
ARCH=$(uname -m)

# Preflight: auto-install any missing build tool instead of giving up.
check_missing(){
  local m=""
  command -v javac >/dev/null 2>&1 || m="$m JDK(javac)"
  [ -x "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" ] || m="$m SDK-cmdline-tools"
  ls "$ANDROID_HOME"/platforms/android-* >/dev/null 2>&1 || m="$m Android-platform"
  ls "$ANDROID_HOME"/build-tools/*/ >/dev/null 2>&1 || m="$m build-tools"
  if [ "$ARCH" != "x86_64" ]; then TZ= "$ANDROID_HOME/arin/aapt2" version >/dev/null 2>&1 || m="$m aapt2($ARCH)"; fi
  echo "$m"
}

miss=$(check_missing)
if [ -n "$miss" ] && [ -f /root/.arin/setup-android-build.sh ]; then
  echo "Auto-installing missing build tools:$miss…"
  [ -f /root/.arin/dpkg-repair.sh ] && bash /root/.arin/dpkg-repair.sh || true
  bash /root/.arin/setup-android-build.sh || true
  [ -f /etc/profile.d/arin-android.sh ] && . /etc/profile.d/arin-android.sh
  miss=$(check_missing)
fi
if [ -n "$miss" ]; then echo "ARIN_TOOLS_MISSING: this phone's Android build tools aren't complete ($miss) — not a problem in the app's code. Settings → Linux → Install Android build tools repairs them."; exit 3; fi

cd "${1:-.}" || { echo "No such folder: $1"; exit 2; }
TOP=$(pwd)

# Project type (owner's request, 2026-12-04): Flutter, React Native / Expo, Capacitor and Cordova besides plain Gradle.
if [ -f pubspec.yaml ] && grep -q 'flutter' pubspec.yaml; then
  echo "Flutter apps can't be compiled on an ARM phone (Flutter makes no tools for ARM Linux) — Arin builds them on GitHub instead."
  exit 4
fi
need_node(){ command -v node >/dev/null 2>&1 && command -v npm >/dev/null 2>&1 || { apt-get update >/dev/null 2>&1; apt-get install -y --no-install-recommends nodejs npm 2>&1 | tail -1; }; }
if [ -f package.json ] && [ ! -f settings.gradle ] && [ ! -f settings.gradle.kts ]; then
  if grep -q '"@capacitor/core"' package.json; then
    echo "Capacitor project: installing its packages and preparing the Android part…"; need_node
    npm install --no-audit --no-fund 2>&1 | tail -2
    if grep -q '"build"' package.json; then npm run build 2>&1 | tail -3; fi
    [ -d android ] || npx --yes cap add android 2>&1 | tail -2
    npx --yes cap sync android 2>&1 | tail -2
    cd android || { echo "Capacitor didn't create the android folder."; exit 1; }
  elif grep -q '"react-native"' package.json; then
    echo "React Native project: installing its packages…"; need_node
    { [ -f package-lock.json ] && npm ci --no-audit --no-fund; } 2>&1 | tail -2 || npm install --no-audit --no-fund 2>&1 | tail -2
    [ -d node_modules ] || npm install --no-audit --no-fund 2>&1 | tail -2
    if [ ! -d android ] && grep -q '"expo"' package.json; then echo "Expo project: creating its Android part…"; npx --yes expo prebuild --platform android --no-install 2>&1 | tail -3; fi
    cd android || { echo "This React Native project has no android folder."; exit 1; }
  elif grep -q '"cordova-android"' package.json || [ -f config.xml ]; then
    echo "Cordova project: installing Cordova and preparing the Android part…"; need_node
    npm install --no-audit --no-fund 2>&1 | tail -2
    command -v cordova >/dev/null 2>&1 || npm install -g cordova --no-audit --no-fund 2>&1 | tail -1
    [ -d platforms/android ] || cordova platform add android --nosave 2>&1 | tail -2
    cordova prepare android 2>&1 | tail -2
    cd platforms/android || { echo "Cordova didn't create platforms/android."; exit 1; }
  fi
fi

if ! { [ -x ./gradlew ] && [ -f gradle/wrapper/gradle-wrapper.jar ]; } && ! command -v gradle >/dev/null 2>&1; then
  echo "No Gradle: this project has no ./gradlew wrapper and system gradle is missing."; exit 3
fi

# Auto-install the project's exact compileSdk platform if missing, and accept SDK licenses.
SDKM="$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager"
if [ -x "$SDKM" ]; then
  req_sdk=$(grep -rhEo 'compileSdk(Version)?[[:space:]=]+([0-9]{2})' --include='build.gradle*' . 2>/dev/null | grep -oE '[0-9]{2}' | sort -u | tail -1 || true)
  if [ -n "$req_sdk" ] && ! ls -d "$ANDROID_HOME/platforms/android-$req_sdk" "$ANDROID_HOME/platforms/android-$req_sdk".* >/dev/null 2>&1; then
    echo "Installing Android SDK platform android-$req_sdk for this project…"
    yes | "$SDKM" --sdk_root="$ANDROID_HOME" --licenses >/dev/null 2>&1 || true
    arin-sdk-get "platforms;android-$req_sdk" "build-tools;${req_sdk}.0.0" || true
  fi
fi

# Ensure Gradle uses native ARM aapt2 on non-x86_64 phones.
if [ "$ARCH" != "x86_64" ] && TZ= "$ANDROID_HOME/arin/aapt2" version >/dev/null 2>&1; then
  mkdir -p /root/.gradle
  if ! grep -q '^android\.aapt2FromMavenOverride=' /root/.gradle/gradle.properties 2>/dev/null; then
    echo "android.aapt2FromMavenOverride=$ANDROID_HOME/arin/aapt2" >> /root/.gradle/gradle.properties
  fi
fi

# The right Java for this project (owner's request, 2026-12-04): old Gradle needs old Java, new Gradle new Java.
ver(){ printf '%s' "$1" | awk -F. '{ printf "%d%03d", $1, $2 }'; }
GV=$(grep -o 'gradle-[0-9.]*-' gradle/wrapper/gradle-wrapper.properties 2>/dev/null | head -1 | sed 's/gradle-//; s/-$//')
[ -n "$GV" ] || GV=$(gradle --version 2>/dev/null | grep -m1 -oE '[0-9]+\.[0-9]+(\.[0-9]+)?')
JV=21
if [ -n "$GV" ]; then
  if [ "$(ver "$GV")" -lt "$(ver 7.3)" ]; then JV=11
  elif [ "$(ver "$GV")" -lt "$(ver 8.5)" ]; then JV=17; fi
fi
use_java(){ local h; h=$(arin-jdk "$1" 2>/dev/null) || return 1; export JAVA_HOME="$h"; export PATH="$h/bin:$PATH"; JV=$1; echo "Using Java $1 for this project (Gradle ${GV:-?})"; }
command -v arin-jdk >/dev/null 2>&1 && { use_java "$JV" || true; }

# C/C++ code: an NDK, CMake and Ninja that run on this phone.
LP=local.properties
echo "sdk.dir=$ANDROID_HOME" > $LP
need_ndk(){
  local d; d=$(arin-ndk "$1" 2>/dev/null) || return 1
  grep -v '^ndk.dir=' $LP > $LP.tmp; echo "ndk.dir=$d" >> $LP.tmp; mv $LP.tmp $LP
  command -v cmake >/dev/null 2>&1 && { grep -v '^cmake.dir=' $LP > $LP.tmp; echo "cmake.dir=/usr" >> $LP.tmp; mv $LP.tmp $LP; }
  echo "Using the Android NDK at $d"
}
if grep -rqsE 'externalNativeBuild|ndkVersion|ndkBuild|cmake *\{' --include='build.gradle*' . ; then
  need_ndk "$(grep -rhoE 'ndkVersion *=? *"[0-9.]+"' --include='build.gradle*' . | grep -oE '[0-9.]+' | head -1)" || \
    echo "This app has C/C++ code and no NDK could be installed on this phone — it may need GitHub's build."
fi
if [ -x ./gradlew ] && [ -f gradle/wrapper/gradle-wrapper.jar ]; then GR=./gradlew; else GR=gradle; fi

run_gradle(){
  $GR assembleDebug --console=plain --stacktrace 2>&1 | tee build.log \
    | grep -E --line-buffered '^> Task|^e: |error:|BUILD|FAILURE|What went wrong|^w: ' \
    | grep -v ' UP-TO-DATE$\| NO-SOURCE$\| SKIPPED$'
  return ${PIPESTATUS[0]}
}

run_gradle
code=$?

# Self-healing retry once on environment / SDK / aapt2 / corrupt-cache errors.
if [ "$code" != 0 ] && grep -qiE 'Exec format error|cannot execute binary|licen[cs]e|Failed to install the following Android SDK|zip END header not found|Could not open init generic class cache|No such file or directory: .*aapt2' build.log 2>/dev/null; then
  echo "Detected build environment issue — auto-repairing and retrying once…"
  if grep -qiE 'licen[cs]e|Failed to install the following Android SDK' build.log 2>/dev/null && [ -x "$SDKM" ]; then
    yes | "$SDKM" --sdk_root="$ANDROID_HOME" --licenses >/dev/null 2>&1 || true
    miss_pkg=$(grep -oE '(platforms;android-[0-9]+|build-tools;[0-9.]+)' build.log | sort -u | tr '\n' ' ' || true)
    [ -n "$miss_pkg" ] && arin-sdk-get $miss_pkg || true
  fi
  if grep -qiE 'Exec format error|cannot execute binary|No such file or directory: .*aapt2' build.log 2>/dev/null && [ -f /root/.arin/setup-android-build.sh ]; then
    bash /root/.arin/setup-android-build.sh || true
  fi
  if grep -qiE 'zip END header not found|Could not open init generic class cache' build.log 2>/dev/null; then
    rm -rf /root/.gradle/caches/transforms-* /root/.gradle/wrapper/dists 2>/dev/null || true
  fi
  run_gradle
  code=$?
fi

# Tool doctor (owner's request, 2026-12-04): a missing tool, Java version, NDK or CMake is downloaded, installed and
# the build tried again — at most 3 times, and never the same fix twice.
done_fixes=" "
for round in 1 2 3; do
  [ "$code" = 0 ] && break
  fix=""
  L=$(grep -m1 -oE "Unsupported class file major version [0-9]+" build.log)
  if [ -n "$L" ] && [ "$JV" -gt 11 ]; then
    for n in 25 21 17 11; do [ "$n" -lt "$JV" ] && { fix="java-$n"; break; }; done
  fi
  N=$(grep -m1 -oiE "(requires Java|requires at least JVM runtime version|Android Gradle plugin requires Java|languageVersion=|JavaLanguageVersion\(|release version|invalid target release:|invalid source release:) *'?([0-9]+)" build.log | grep -oE '[0-9]+$' | head -1)
  [ -z "$fix" ] && [ -n "$N" ] && [ "$N" -ge 8 ] && [ "$N" -le 40 ] && {
    case "$N" in 8|9|10|11) N=11;; 12|13|14|15|16|17) N=17;; 18|19|20|21) N=21;; 22|23|24|25) N=25;; esac
    fix="java-$N"; }
  if [ -z "$fix" ] && grep -qiE 'class file has wrong version ([0-9]+)' build.log; then
    M=$(grep -m1 -oiE 'class file has wrong version [0-9]+' build.log | grep -oE '[0-9]+$'); N=$((M-44))
    for n in 11 17 21 25 27; do [ "$n" -ge "$N" ] && { fix="java-$n"; break; }; done
  fi
  if [ -z "$fix" ] && grep -qiE 'NDK (is )?not (installed|configured)|No version of NDK matched|CXX1101|NDK at .* did not have a source\.properties|ndk\.dir' build.log; then fix="ndk"; fi
  if [ -z "$fix" ] && grep -qiE "CMake '?[0-9.]*'? (was )?not found|CXX1300|Failed to find CMake|cmake: (command )?not found|ninja: (command )?not found" build.log; then fix="cmake"; fi
  if [ -z "$fix" ]; then
    T=$(grep -m1 -oE "(Cannot run program \"[A-Za-z0-9_.+-]+\"|[A-Za-z0-9_.+-]+: (command )?not found)" build.log | sed -E 's/Cannot run program "([^"]+)"/\1/; s/: (command )?not found//')
    [ -n "$T" ] && fix="pkg-$(basename "$T")"
  fi
  if [ -z "$fix" ] && grep -qiE 'Could not (GET|HEAD|download)|Read timed out|Connection reset|UnknownHostException|Could not resolve all (files|dependencies)' build.log && ! grep -qE '^e: ' build.log; then fix="network-$round"; fi
  [ -n "$fix" ] || break
  case "$done_fixes" in *" $fix "*) break;; esac
  done_fixes="$done_fixes$fix "
  echo "Tool doctor: $fix — installing what's missing and building again…"
  case "$fix" in
    java-*) use_java "${fix#java-}" || break ;;
    ndk) need_ndk || break ;;
    cmake) apt-get install -y --no-install-recommends cmake ninja-build 2>&1 | tail -1; grep -v '^cmake.dir=' $LP > $LP.tmp; echo "cmake.dir=/usr" >> $LP.tmp; mv $LP.tmp $LP ;;
    pkg-*) P=${fix#pkg-}
      case "$P" in node|npm|npx) P="nodejs npm";; python) P=python3;; ninja) P=ninja-build;; protoc) P=protobuf-compiler;; g++|c++) P=g++;; cc) P=gcc;; 7z) P=7zip;; esac
      apt-get install -y --no-install-recommends $P 2>&1 | tail -1 || { apt-get update >/dev/null 2>&1; apt-get install -y --no-install-recommends $P 2>&1 | tail -1; } || break ;;
    network-*) sleep 5 ;;
  esac
  run_gradle
  code=$?
done

if [ "$code" = 0 ]; then
  APK=$(find . -path '*/build/outputs/apk/*' -name '*.apk' -newer local.properties | head -1)
  [ -n "$APK" ] || APK=$(find . -path '*/build/outputs/apk/*' -name '*.apk' | head -1)
  echo "ARIN_APK=$(readlink -f "$APK")"
else
  echo "---- errors ----"
  grep -E '^e: |error:|What went wrong|Could not|Execution failed|AAPT|^> ' -A3 build.log | head -80
fi
exit $code
B
chmod +x /usr/local/bin/arin-build

# 7. Report what landed, so a missing piece is obvious.
echo "Checks:"
java -version 2>&1 | head -1
gradle --version 2>/dev/null | grep -m1 Gradle
echo "Platforms: $(ls $ANDROID_HOME/platforms 2>/dev/null | tr '\n' ' ')"
echo "Build-tools: $(ls $ANDROID_HOME/build-tools 2>/dev/null | tr '\n' ' ')"
if [ "$ARCH" != "x86_64" ]; then
  TZ= "$A2" version >/dev/null 2>&1 && echo "aapt2: $(TZ= "$A2" version 2>/dev/null | head -1)" || echo "aapt2: MISSING for $ARCH"
  [ -x "$AIDL" ] && echo "aidl: native $ARCH" || echo "aidl: not replaced (only needed for AIDL projects)"
fi
[ -f "$KS" ] && echo "debug keystore: ready"
if [ "$ARCH" = "x86_64" ] || TZ= "$A2" version >/dev/null 2>&1; then echo "ANDROID_BUILD_READY"; else echo "aapt2 for $ARCH is missing: apps will still build on GitHub."; fi
