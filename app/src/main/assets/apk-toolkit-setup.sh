#!/bin/bash
# Arin's all-in-one Android app-building & APK engineering toolkit: always installs ONLY the latest versions,
# and includes an autonomous updater (`arin-update-tools` / `arin-doctor`) so Arin updates itself whenever needed.
# The Android SDK / Gradle / native aapt2 part is android-build-setup.sh (run before this).
#   Build & Compile:    JDK 21, Gradle (latest), Kotlin (kotlinc), Android SDK (sdkmanager, platforms, build-tools,
#                       apksigner, d8, r8, dexdump, apkanalyzer), native ARM aapt2/aidl/zipalign/adb, arin-build
#   Code Quality & Sec: detekt, ktlint, spotbugs, osv-scanner (dependency CVEs), xmllint
#   Assets & Data:      ImageMagick (convert), librsvg2 (rsvg-convert), optipng, webp (cwebp/dwebp), Pillow,
#                       arin-gen-icons, yq (YAML/TOML/XML), protoc (Protobuf), zstd, brotli, 7zz
#   APK Engineering:    apktool 3.x + Apktool-patched ARM aapt2, APKEditor, bundletool, uber-apk-signer, proguard & retrace,
#                       smali/baksmali 3.0.9, jadx CLI, vineflower, cfr, dex2jar, androguard, rebuild-sign.sh
#   Verify & Self-Heal: arin-verify-apk, arin-doctor, arin-update-tools, readelf/binutils, patchelf, ripgrep, patch, tree, cmake, ninja, jq, sqlite3
set -o pipefail
export DEBIAN_FRONTEND=noninteractive
fetch(){ if command -v arin-fetch >/dev/null 2>&1; then arin-fetch "$@"; else curl -fL --retry 5 -sS -o "$2" "$1"; fi; }
[ -f /root/.arin/github.env ] && . /root/.arin/github.env
T=/opt/arin-tools; mkdir -p $T /opt/rea-android /usr/local/bin /root/.arin
V=$T/VERSIONS; touch $V
STAMP=$T/LAST_UPDATED
ok=(); bad=()
ARCH=$(uname -m)
case "$ARCH" in
  aarch64|arm64) GO_ARCH=arm64; ABI=arm64-v8a; PROTOC_ARCH=aarch_64 ;;
  armv7*|armv8l|armhf|arm) GO_ARCH=armv7; ABI=armeabi-v7a; PROTOC_ARCH=arm_32 ;;
  x86_64|amd64) GO_ARCH=amd64; ABI=x86_64; PROTOC_ARCH=x86_64 ;;
  *) GO_ARCH=arm64; ABI=arm64-v8a; PROTOC_ARCH=aarch_64 ;;
esac

api(){ curl -fsSL --retry 3 -H "Accept: application/vnd.github+json" ${GH_TOKEN:+-H "Authorization: Bearer $GH_TOKEN"} "https://api.github.com/repos/$1/releases/latest"; }
have(){ grep -qx "$1=$2" $V; }
mark(){ sed -i "/^$1=/d" $V; echo "$1=$2" >> $V; }
# latest <name> <owner/repo> <asset regex> <fallback url> -> sets URL and TAG (API -> release page -> fallback)
latest(){
  local j t
  j=$(api "$2" 2>/dev/null || true)
  TAG=$(echo "$j" | grep -o '"tag_name": *"[^"]*"' | head -1 | cut -d'"' -f4)
  URL=$(echo "$j" | grep -o '"browser_download_url": *"[^"]*"' | cut -d'"' -f4 | grep -E "$3" | head -1)
  if [ -z "$URL" ]; then
    t=$(curl -fsSIL --connect-timeout 10 -o /dev/null -w '%{url_effective}' "https://github.com/$2/releases/latest" 2>/dev/null | sed 's#.*/tag/##' || true)
    if [ -n "$t" ]; then
      TAG="$t"
      URL=$(curl -fsSL --connect-timeout 10 "https://github.com/$2/releases/expanded_assets/$t" 2>/dev/null \
            | grep -o 'href="[^"]*"' | cut -d'"' -f2 | grep -E "$3" | head -1 | sed 's#^/#https://github.com/#' || true)
    fi
  fi
  if [ -z "$URL" ]; then URL="$4"; TAG="fallback:${4##*/}"; fi
}
step(){ echo; echo "== $1"; }

step "Core dev, XML, image/icon, compression, native/ELF & ADB utilities"
PKGS="curl wget openssl unzip zip file xxd jq sqlite3 binutils python3-pip libxml2-utils imagemagick optipng webp librsvg2-bin patch ripgrep patchelf tree cmake ninja-build pkg-config adb zstd brotli 7zip"
apt-get update >/dev/null 2>&1 || true
for pkg in $PKGS; do
  dpkg -s "$pkg" >/dev/null 2>&1 || apt-get install -y --no-install-recommends "$pkg" >/dev/null 2>&1 || true
done
command -v xmllint >/dev/null 2>&1 && ok+=("xmllint") || bad+=("xmllint")
command -v convert >/dev/null 2>&1 && ok+=("imagemagick") || bad+=("imagemagick")
command -v cwebp >/dev/null 2>&1 && ok+=("webp") || bad+=("webp")
command -v rsvg-convert >/dev/null 2>&1 && ok+=("librsvg") || bad+=("librsvg")
command -v adb >/dev/null 2>&1 && ok+=("adb") || bad+=("adb")
if command -v adb >/dev/null 2>&1 && [ ! -e /usr/local/bin/logcat ]; then printf '#!/bin/sh\nexec adb logcat "$@"\n' > /usr/local/bin/logcat && chmod 755 /usr/local/bin/logcat; fi

step "Gradle (latest)"
GJ=$(curl -fsSL https://services.gradle.org/versions/current 2>/dev/null || true)
GV=$(echo "$GJ" | jq -r .version 2>/dev/null); GU=$(echo "$GJ" | jq -r .downloadUrl 2>/dev/null)
[ -n "$GV" ] && [ "$GV" != null ] || { GV=9.9.2; GU=https://services.gradle.org/distributions/gradle-9.9.2-bin.zip; }
if [ ! -x /opt/gradle-$GV/bin/gradle ]; then
  fetch "$GU" /tmp/gradle.zip "Gradle $GV" && unzip -q -o /tmp/gradle.zip -d /opt && rm -f /tmp/gradle.zip
fi
[ -x /opt/gradle-$GV/bin/gradle ] && ln -sf /opt/gradle-$GV/bin/gradle /usr/local/bin/gradle && ok+=("Gradle $GV") || bad+=("Gradle")

step "Kotlin compiler (latest)"
latest kotlinc JetBrains/kotlin 'kotlin-compiler-[0-9.]+\.zip$' https://github.com/JetBrains/kotlin/releases/download/v2.4.20/kotlin-compiler-2.4.20.zip
if ! have kotlinc "$TAG" || [ ! -x /opt/kotlinc/bin/kotlinc ]; then
  fetch "$URL" /tmp/kc.zip "Kotlin $TAG" && rm -rf /opt/kotlinc && unzip -q /tmp/kc.zip -d /opt && rm -f /tmp/kc.zip && mark kotlinc "$TAG"
fi
for b in kotlinc kotlin kotlinr; do [ -x /opt/kotlinc/bin/$b ] && ln -sf /opt/kotlinc/bin/$b /usr/local/bin/$b; done
[ -x /opt/kotlinc/bin/kotlinc ] && ok+=("Kotlin $TAG") || bad+=("Kotlin")

jarTool(){ # jarTool <name> <owner/repo> <regex> <fallback> <dest.jar> <command>
  latest "$1" "$2" "$3" "$4"
  if ! have "$1" "$TAG" || [ ! -s "$5" ]; then
    fetch "$URL" "$5.new" "$1 $TAG" && mv "$5.new" "$5" && mark "$1" "$TAG" || rm -f "$5.new"
  fi
  printf '#!/bin/sh\nexec java -jar %s "$@"\n' "$5" > /usr/local/bin/$6; chmod +x /usr/local/bin/$6
  [ -s "$5" ] && ok+=("$1 $TAG") || bad+=("$1")
}

binTool(){ # binTool <name> <owner/repo> <regex> <fallback> <dest-bin>
  latest "$1" "$2" "$3" "$4"
  if ! have "$1" "$TAG" || [ ! -x "$5" ]; then
    fetch "$URL" "$5.new" "$1 $TAG" && chmod +x "$5.new" && mv "$5.new" "$5" && mark "$1" "$TAG" || rm -f "$5.new"
  fi
  [ -x "$5" ] && ok+=("$1 $TAG") || bad+=("$1")
}

zipTool(){ # zipTool <name> <owner/repo> <regex> <fallback> <dir>
  latest "$1" "$2" "$3" "$4"
  if ! have "$1" "$TAG" || [ ! -d "$5" ]; then
    fetch "$URL" /tmp/$1.zip "$1 $TAG" && rm -rf "$5" /tmp/$1.x && mkdir -p /tmp/$1.x && unzip -q /tmp/$1.zip -d /tmp/$1.x && rm -f /tmp/$1.zip \
      && { d=$(find /tmp/$1.x -mindepth 1 -maxdepth 1); [ "$(echo "$d" | wc -l)" = 1 ] && [ -d "$d" ] && mv "$d" "$5" || mv /tmp/$1.x "$5"; } && mark "$1" "$TAG"
  fi
}

step "apktool (latest) + Apktool-patched ARM aapt2"
jarTool apktool iBotPeaches/Apktool 'apktool_[0-9.]+\.jar$' https://github.com/iBotPeaches/Apktool/releases/download/v3.0.3/apktool_3.0.3.jar /opt/rea-android/apktool.jar apktool
if [ "$ARCH" != "x86_64" ] && [ -n "$ABI" ]; then
  if curl -fL --retry 2 --connect-timeout 12 -sS -o /opt/rea-android/aapt2-apktool.part \
       "https://raw.githubusercontent.com/anirudhmalik/apktool-android/main/brut.apktool/apktool-android/src/main/jniLibs/$ABI/libaapt2.so" 2>/dev/null; then
    chmod +x /opt/rea-android/aapt2-apktool.part
    if TZ= /opt/rea-android/aapt2-apktool.part version >/dev/null 2>&1; then
      mv -f /opt/rea-android/aapt2-apktool.part /opt/rea-android/aapt2-apktool
      ok+=("aapt2-apktool($ABI)")
    else
      rm -f /opt/rea-android/aapt2-apktool.part
    fi
  fi
fi
cat > /usr/local/bin/apktool <<'WRAP'
#!/bin/sh
if [ "$(uname -m)" != "x86_64" ]; then
  case "$1" in
    b|build)
      has_aapt=0
      for arg in "$@"; do
        case "$arg" in --aapt|-a|--aapt=*) has_aapt=1 ;; esac
      done
      if [ "$has_aapt" = 0 ]; then
        for cand in /opt/rea-android/aapt2-apktool /opt/android-sdk/arin/aapt2; do
          if [ -x "$cand" ] && TZ= "$cand" version >/dev/null 2>&1; then
            sub="$1"; shift
            exec env TZ= java -jar /opt/rea-android/apktool.jar "$sub" --aapt "$cand" "$@"
          fi
        done
      fi
      exec env TZ= java -jar /opt/rea-android/apktool.jar "$@"
      ;;
  esac
fi
exec java -jar /opt/rea-android/apktool.jar "$@"
WRAP
chmod +x /usr/local/bin/apktool

step "APKEditor, uber-apk-signer & bundletool (latest)"
jarTool APKEditor REAndroid/APKEditor 'APKEditor-[0-9.]+\.jar$' https://github.com/REAndroid/APKEditor/releases/download/V1.4.9/APKEditor-1.4.9.jar /opt/rea-android/APKEditor.jar apkeditor
jarTool uber-apk-signer patrickfav/uber-apk-signer 'uber-apk-signer-[0-9.]+\.jar$' https://github.com/patrickfav/uber-apk-signer/releases/download/v1.3.0/uber-apk-signer-1.3.0.jar /opt/rea-android/uber-apk-signer.jar uber-apk-signer
jarTool bundletool google/bundletool 'bundletool-all-[0-9.]+\.jar$' https://github.com/google/bundletool/releases/download/1.18.1/bundletool-all-1.18.1.jar $T/bundletool.jar bundletool

step "Kotlin & Java code quality, bug & CVE scanners (detekt, ktlint, spotbugs, osv-scanner)"
jarTool detekt detekt/detekt 'detekt-cli-[0-9.]+-all\.jar$' https://github.com/detekt/detekt/releases/download/v1.23.8/detekt-cli-1.23.8-all.jar $T/detekt-cli.jar detekt
binTool ktlint pinterest/ktlint '/ktlint$' https://github.com/pinterest/ktlint/releases/latest/download/ktlint /usr/local/bin/ktlint
zipTool spotbugs spotbugs/spotbugs 'spotbugs-[0-9.]+\.zip$' https://github.com/spotbugs/spotbugs/releases/download/4.9.3/spotbugs-4.9.3.zip /opt/spotbugs
if [ -f /opt/spotbugs/bin/spotbugs ]; then
  chmod +x /opt/spotbugs/bin/spotbugs
  printf '#!/bin/sh\nexec /opt/spotbugs/bin/spotbugs "$@"\n' > /usr/local/bin/spotbugs
  chmod +x /usr/local/bin/spotbugs
  ok+=("spotbugs $TAG")
else bad+=("spotbugs"); fi
binTool osv-scanner google/osv-scanner "osv-scanner_linux_${GO_ARCH}$" "https://github.com/google/osv-scanner/releases/latest/download/osv-scanner_linux_${GO_ARCH}" /usr/local/bin/osv-scanner

step "ProGuard + ReTrace (shrinker/obfuscator/stacktrace decoder, latest)"
zipTool proguard Guardsquare/proguard 'proguard-[0-9.]+\.zip$' https://github.com/Guardsquare/proguard/releases/download/v7.10.0/proguard-7.10.0.zip /opt/proguard
if [ -d /opt/proguard/bin ]; then
  chmod +x /opt/proguard/bin/*.sh 2>/dev/null || true
  if [ -x /opt/proguard/bin/proguard.sh ]; then
    printf '#!/bin/sh\nexec /opt/proguard/bin/proguard.sh "$@"\n' > /usr/local/bin/proguard
    chmod +x /usr/local/bin/proguard
  fi
  if [ -x /opt/proguard/bin/retrace.sh ]; then
    printf '#!/bin/sh\nexec /opt/proguard/bin/retrace.sh "$@"\n' > /usr/local/bin/retrace
    chmod +x /usr/local/bin/retrace
  fi
  ok+=("proguard $TAG")
else bad+=("proguard"); fi

step "YAML/TOML/XML processor (yq) & Protobuf compiler (protoc, latest)"
binTool yq mikefarah/yq "yq_linux_${GO_ARCH}$" "https://github.com/mikefarah/yq/releases/latest/download/yq_linux_${GO_ARCH}" /usr/local/bin/yq
zipTool protoc protocolbuffers/protobuf "protoc-[0-9.]+-linux-${PROTOC_ARCH}\.zip$" "https://github.com/protocolbuffers/protobuf/releases/download/v29.3/protoc-29.3-linux-${PROTOC_ARCH}.zip" /opt/protoc
[ -x /opt/protoc/bin/protoc ] && ln -sf /opt/protoc/bin/protoc /usr/local/bin/protoc && ok+=("protoc $TAG") || bad+=("protoc")

step "Modern JVM/Kotlin decompilers (Vineflower, CFR, jadx, dex2jar)"
jarTool vineflower Vineflower/vineflower 'vineflower-[0-9.]+\.jar$' https://github.com/Vineflower/vineflower/releases/download/1.11.1/vineflower-1.11.1.jar $T/vineflower.jar vineflower
jarTool cfr leibnitz27/cfr 'cfr-[0-9.]+\.jar$' https://github.com/leibnitz27/cfr/releases/download/0.152/cfr-0.152.jar $T/cfr.jar cfr

# smali/baksmali (google/smali): a current assembler/disassembler.
step "smali/baksmali (latest)"
jarTool baksmali google/smali 'baksmali-[0-9.]+-fat\.jar$' https://github.com/baksmali/smali/releases/download/3.0.9/baksmali-3.0.9-fat.jar /opt/rea-android/baksmali.jar baksmali
[ -s /opt/rea-android/baksmali.jar ] || { fetch https://github.com/JesusFreke/smali/releases/download/v3.0.9/baksmali-3.0.9-fat.jar /opt/rea-android/baksmali.jar.new "baksmali 3.0.9" && mv /opt/rea-android/baksmali.jar.new /opt/rea-android/baksmali.jar && mark baksmali 3.0.9 || rm -f /opt/rea-android/baksmali.jar.new; }
jarTool smali google/smali 'smali-[0-9.]+-fat\.jar$' https://github.com/baksmali/smali/releases/download/3.0.9/smali-3.0.9-fat.jar /opt/rea-android/smali.jar smali
[ -s /opt/rea-android/smali.jar ] || { fetch https://github.com/JesusFreke/smali/releases/download/v3.0.9/smali-3.0.9-fat.jar /opt/rea-android/smali.jar.new "smali 3.0.9" && mv /opt/rea-android/smali.jar.new /opt/rea-android/smali.jar && mark smali 3.0.9 || rm -f /opt/rea-android/smali.jar.new; }

zipTool jadx skylot/jadx 'jadx-[0-9.]+\.zip$' https://github.com/skylot/jadx/releases/download/v1.5.6/jadx-1.5.6.zip /opt/jadx
[ -f /opt/jadx/bin/jadx ] && chmod +x /opt/jadx/bin/* && ln -sf /opt/jadx/bin/jadx /usr/local/bin/jadx && ok+=("jadx $TAG") || bad+=("jadx")
zipTool dex2jar ThexXTURBOXx/dex2jar 'dex-tools.*\.zip$' https://github.com/ThexXTURBOXx/dex2jar/releases/download/2.4.34/dex-tools-2.4.34.zip /opt/dex2jar
if ls /opt/dex2jar/d2j-*.sh >/dev/null 2>&1; then
  chmod +x /opt/dex2jar/*.sh
  for s in /opt/dex2jar/d2j-*.sh; do n=$(basename "$s" .sh); ln -sf "$s" /usr/local/bin/$n; done
  ok+=("dex2jar $TAG")
else bad+=("dex2jar"); fi

step "Python packages (androguard + Pillow)"
pip3 install -q --break-system-packages --upgrade androguard pillow >/dev/null 2>&1 && ok+=("androguard+pillow") || bad+=("androguard+pillow")

step "Android SDK & build-tools commands on PATH (apksigner, d8, r8, apkanalyzer, aapt2, zipalign)"
BT=$(ls -d /opt/android-sdk/build-tools/*/ 2>/dev/null | sort -V | tail -1)
if [ -n "$BT" ]; then
  for c in apksigner d8 r8 dexdump; do [ -e "$BT$c" ] && ln -sf "$BT$c" /usr/local/bin/$c; done
  [ -x /opt/android-sdk/arin/aapt2 ] && ln -sf /opt/android-sdk/arin/aapt2 /usr/local/bin/aapt2
  [ -x /opt/android-sdk/arin/zipalign ] && ln -sf /opt/android-sdk/arin/zipalign /usr/local/bin/zipalign
  ok+=("build-tools $(basename "$BT")")
else bad+=("Android build-tools (run Install Android build tools first)"); fi
[ -x /opt/android-sdk/cmdline-tools/latest/bin/apkanalyzer ] && ln -sf /opt/android-sdk/cmdline-tools/latest/bin/apkanalyzer /usr/local/bin/apkanalyzer && ok+=("apkanalyzer")

# ---- Built-in power command 1: arin-verify-apk <app.apk> ----
cat > /usr/local/bin/arin-verify-apk <<'VAPK'
#!/bin/bash
# Verifies an APK end-to-end: ZIP integrity, manifest, DEX, 16KB ELF .so alignment, and signature.
set -o pipefail
APK="${1:?usage: arin-verify-apk <file.apk>}"
[ -s "$APK" ] || { echo "ERROR: APK not found or empty: $APK" >&2; exit 1; }
echo "=== Verifying $APK ($(du -h "$APK" | cut -f1)) ==="
unzip -tq "$APK" >/dev/null 2>&1 && echo "[OK] ZIP integrity" || { echo "[FAIL] Corrupt ZIP"; exit 1; }
unzip -Z1 "$APK" | grep -qx 'AndroidManifest.xml' && echo "[OK] AndroidManifest.xml present" || { echo "[FAIL] Missing AndroidManifest.xml"; exit 1; }
dex_n=$(unzip -Z1 "$APK" | grep -cE '^classes[0-9]*\.dex$' || true)
echo "[INFO] DEX files: $dex_n"
if command -v apksigner >/dev/null 2>&1; then
  apksigner verify --print-certs "$APK" 2>&1 | head -6 && echo "[OK] apksigner signature valid" || echo "[WARN] apksigner verification reported an issue"
fi
if command -v zipalign >/dev/null 2>&1; then
  zipalign -c -v 4 "$APK" >/dev/null 2>&1 && echo "[OK] 4-byte zipalign" || echo "[WARN] Not 4-byte zipaligned"
fi
if command -v readelf >/dev/null 2>&1 && unzip -Z1 "$APK" | grep -qE '^lib/(arm64-v8a|x86_64)/.*\.so$'; then
  tmp=$(mktemp -d); trap 'rm -rf "$tmp"' EXIT
  unzip -q "$APK" 'lib/arm64-v8a/*.so' 'lib/x86_64/*.so' -d "$tmp" 2>/dev/null || true
  bad_elf=0
  for so in $(find "$tmp" -name '*.so'); do
    align=$(readelf -l "$so" 2>/dev/null | awk '/LOAD/{print $NF}' | head -1)
    case "$align" in 0x4000|0x10000|0x20000|0x40000) ;; *) echo "[WARN] $(basename "$so") ELF align=$align (not 16KB)"; bad_elf=1 ;; esac
  done
  [ "$bad_elf" = 0 ] && echo "[OK] All 64-bit .so libs are 16KB ELF aligned"
fi
VAPK
chmod +x /usr/local/bin/arin-verify-apk

# ---- Built-in power command 2: arin-gen-icons <source.png|svg> <res_dir> ----
cat > /usr/local/bin/arin-gen-icons <<'GIC'
#!/bin/bash
# Generates mipmap-mdpi..xxxhdpi ic_launcher.png and ic_launcher_round.png from any PNG or SVG.
set -e
SRC="${1:?usage: arin-gen-icons <source.png|svg> <res_dir>}"
RES="${2:?usage: arin-gen-icons <source.png|svg> <res_dir>}"
[ -s "$SRC" ] || { echo "ERROR: source image not found: $SRC" >&2; exit 1; }
tmp=$(mktemp -d); trap 'rm -rf "$tmp"' EXIT
BASE="$SRC"
case "$(echo "$SRC" | tr 'A-Z' 'a-z')" in
  *.svg)
    if command -v rsvg-convert >/dev/null 2>&1; then
      rsvg-convert -w 512 -h 512 "$SRC" -o "$tmp/base.png"
    elif command -v convert >/dev/null 2>&1; then
      convert -background none -resize 512x512 "$SRC" "$tmp/base.png"
    else
      echo "ERROR: install librsvg2-bin or imagemagick to render SVG" >&2; exit 1
    fi
    BASE="$tmp/base.png"
    ;;
esac
python3 - "$BASE" "$RES" <<'PY'
import os, sys
from PIL import Image, ImageDraw
src, res = sys.argv[1], sys.argv[2]
im = Image.open(src).convert("RGBA")
sizes = [("mdpi", 48), ("hdpi", 72), ("xhdpi", 96), ("xxhdpi", 144), ("xxxhdpi", 192)]
for dpi, sz in sizes:
    d = os.path.join(res, f"mipmap-{dpi}")
    os.makedirs(d, exist_ok=True)
    sq = im.resize((sz, sz), Image.LANCZOS)
    sq.save(os.path.join(d, "ic_launcher.png"), "PNG")
    mask = Image.new("L", (sz, sz), 0)
    ImageDraw.Draw(mask).ellipse((0, 0, sz - 1, sz - 1), fill=255)
    rnd = Image.new("RGBA", (sz, sz), (0, 0, 0, 0))
    rnd.paste(sq, (0, 0), mask)
    rnd.save(os.path.join(d, "ic_launcher_round.png"), "PNG")
print(f"Generated mipmap icons (mdpi..xxxhdpi) in {res}")
PY
GIC
chmod +x /usr/local/bin/arin-gen-icons

# ---- Built-in power command 3: arin-update-tools (updates Android SDK + Gradle + all APK/app-building tools to latest) ----
cat > /usr/local/bin/arin-update-tools <<'UPD'
#!/bin/bash
# Updates all Android SDK packages, Gradle, Kotlin, and all APK/app-building tools to their latest releases.
set -o pipefail
[ -f /etc/profile.d/arin-android.sh ] && . /etc/profile.d/arin-android.sh
echo "=== Arin Self-Updater: checking for newest tool versions ==="
[ -f /root/.arin/dpkg-repair.sh ] && bash /root/.arin/dpkg-repair.sh || true
SDKM="${ANDROID_HOME:-/opt/android-sdk}/cmdline-tools/latest/bin/sdkmanager"
if [ -x "$SDKM" ]; then
  yes | "$SDKM" --sdk_root="${ANDROID_HOME:-/opt/android-sdk}" --licenses >/dev/null 2>&1 || true
  "$SDKM" --sdk_root="${ANDROID_HOME:-/opt/android-sdk}" --update 2>&1 | grep -v '^\[' | tail -5 || true
fi
[ -f /root/.arin/setup-android-build.sh ] && bash /root/.arin/setup-android-build.sh || true
[ -f /root/.arin/setup-apk-toolkit.sh ] && bash /root/.arin/setup-apk-toolkit.sh || true
UPD
chmod +x /usr/local/bin/arin-update-tools

# ---- Built-in power command 4: arin-doctor (self-healing toolchain repair + auto-update when stale > 7 days) ----
cat > /usr/local/bin/arin-doctor <<'DOC'
#!/bin/bash
# Checks all Android build & APK engineering tools; auto-installs missing tools and updates stale ones (>7 days).
set -o pipefail
echo "=== Arin Toolchain Doctor ==="
need_build=0; need_kit=0
for c in javac gradle sdkmanager; do command -v "$c" >/dev/null 2>&1 || need_build=1; done
[ "$(uname -m)" != "x86_64" ] && ! TZ= /opt/android-sdk/arin/aapt2 version >/dev/null 2>&1 && need_build=1
for c in apktool apkeditor uber-apk-signer bundletool smali baksmali jadx vineflower cfr detekt ktlint spotbugs osv-scanner proguard yq protoc xmllint apkanalyzer; do
  command -v "$c" >/dev/null 2>&1 || need_kit=1
done
[ "$(uname -m)" != "x86_64" ] && ! TZ= /opt/rea-android/aapt2-apktool version >/dev/null 2>&1 && need_kit=1
# Also auto-update if LAST_UPDATED is older than 7 days (604800s)
if [ -f /opt/arin-tools/LAST_UPDATED ]; then
  last=$(cat /opt/arin-tools/LAST_UPDATED 2>/dev/null || echo 0)
  now=$(date +%s)
  [ $(( now - last )) -gt 604800 ] && { echo "Tools are >7 days old — checking for newer versions…"; need_kit=1; }
else
  need_kit=1
fi
if [ "$need_build" = 1 ] && [ -f /root/.arin/setup-android-build.sh ]; then
  echo "Updating/repairing Android SDK & build tools…"
  [ -f /root/.arin/dpkg-repair.sh ] && bash /root/.arin/dpkg-repair.sh || true
  bash /root/.arin/setup-android-build.sh || true
fi
if [ "$need_kit" = 1 ] && [ -f /root/.arin/setup-apk-toolkit.sh ]; then
  echo "Updating/repairing APK & app-building toolkit…"
  [ -f /root/.arin/dpkg-repair.sh ] && bash /root/.arin/dpkg-repair.sh || true
  bash /root/.arin/setup-apk-toolkit.sh || true
fi
arin-tools
DOC
chmod +x /usr/local/bin/arin-doctor

# arin-tools: one command that lists every tool with its version, updates them all, or runs doctor.
cat > /usr/local/bin/arin-tools <<'A'
#!/bin/bash
if [ "$1" = update ]; then exec /usr/local/bin/arin-update-tools; fi
if [ "$1" = doctor ]; then exec /usr/local/bin/arin-doctor; fi
. /etc/profile.d/arin-android.sh 2>/dev/null
v(){ printf '%-18s %s\n' "$1" "$( { eval "$2"; } 2>&1 | grep -m1 -oE '[0-9]+(\.[0-9]+)+[^ ]*' || echo MISSING)"; }
v java 'java -version'; v gradle 'gradle --version'; v kotlinc 'kotlinc -version'
v apktool 'apktool --version'; v apkeditor 'grep ^APKEditor= /opt/arin-tools/VERSIONS'; v jadx 'jadx --version'
v vineflower 'grep ^vineflower= /opt/arin-tools/VERSIONS'; v cfr 'grep ^cfr= /opt/arin-tools/VERSIONS'
v detekt 'grep ^detekt= /opt/arin-tools/VERSIONS'; v ktlint 'grep ^ktlint= /opt/arin-tools/VERSIONS'
v spotbugs 'grep ^spotbugs= /opt/arin-tools/VERSIONS'; v osv-scanner 'osv-scanner --version'
v proguard 'grep ^proguard= /opt/arin-tools/VERSIONS'; v yq 'yq --version'; v protoc 'protoc --version'
v dex2jar 'grep ^dex2jar= /opt/arin-tools/VERSIONS'; v bundletool 'bundletool version'
v smali 'grep ^smali= /opt/arin-tools/VERSIONS'; v uber-apk-signer 'grep ^uber-apk-signer= /opt/arin-tools/VERSIONS'
v apksigner 'apksigner --version'; v aapt2 'TZ= aapt2 version'; v aapt2-apktool 'TZ= /opt/rea-android/aapt2-apktool version'
v adb 'adb version'; v xmllint 'xmllint --version'; v androguard 'pip3 show androguard'
printf '%-18s %s\n' zipalign "$(command -v zipalign >/dev/null && echo present || echo MISSING)"
printf '%-18s %s\n' apkanalyzer "$(command -v apkanalyzer >/dev/null && echo present || echo MISSING)"
printf '%-18s %s\n' imagemagick "$(command -v convert >/dev/null && echo present || echo MISSING)"
echo "SDK platforms: $(ls /opt/android-sdk/platforms 2>/dev/null | tr '\n' ' ')"
echo "Build-tools:   $(ls /opt/android-sdk/build-tools 2>/dev/null | tr '\n' ' ')"
echo "Commands: arin-build <dir> · rebuild-sign.sh <dir|apk> · arin-verify-apk <apk> · arin-gen-icons <img|svg> <res> · arin-update-tools · arin-doctor"
A
chmod +x /usr/local/bin/arin-tools

date +%s > "$STAMP"
echo
echo "Installed / up to date: ${ok[*]}"
[ ${#bad[@]} -gt 0 ] && echo "Not installed: ${bad[*]}"
echo APK_TOOLKIT_READY
