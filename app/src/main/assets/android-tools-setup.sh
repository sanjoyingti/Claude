#!/bin/bash
# Installs JDK 21, apktool, APKEditor and uber-apk-signer (everything needed to REBUILD and sign apps), then JADX for
# REA's analysis. The rebuild tools come FIRST and JADX is optional: a failed JADX download never stops a rebuild setup.
set -e
export DEBIAN_FRONTEND=noninteractive
[ -f /root/.arin/github.env ] && . /root/.arin/github.env || true
fetch(){ if command -v arin-fetch >/dev/null 2>&1; then arin-fetch "$@"; else curl -fL --retry 5 -sS -o "$2" "$1"; fi; }

# ghurl <owner/repo> <file regex> [fallback url] -> prints a download URL of the newest release.
# Tries GitHub's API first (rate-limited without a token: 60 requests/hour), then the plain release pages (not
# rate-limited), then the fallback URL, so a busy API never stops an install.
ghurl(){
  local u="" t=""
  u=$(curl -fsSL --retry 2 ${GH_TOKEN:+-H "Authorization: Bearer $GH_TOKEN"} "https://api.github.com/repos/$1/releases/latest" 2>/dev/null \
        | grep -o 'https://[^"]*' | grep -E "$2" | head -1 || true)
  if [ -z "$u" ]; then
    t=$(curl -fsSIL -o /dev/null -w '%{url_effective}' "https://github.com/$1/releases/latest" 2>/dev/null | sed 's#.*/tag/##' || true)
    if [ -n "$t" ]; then
      u=$(curl -fsSL "https://github.com/$1/releases/expanded_assets/$t" 2>/dev/null | grep -o 'href="[^"]*"' | cut -d'"' -f2 \
            | grep -E "$2" | head -1 | sed 's#^/#https://github.com/#' || true)
    fi
  fi
  [ -n "$u" ] || u="$3"
  echo "$u"
}

if ! command -v javac >/dev/null 2>&1; then
  apt-get update
  apt-get install -y --no-install-recommends openjdk-21-jdk-headless
fi
mkdir -p /opt/rea-android /usr/local/bin /root/.arin
cd /opt/rea-android

# need <file> <name> <owner/repo> <regex> <fallback url>
need(){
  if [ ! -s "$1" ]; then
    local url; url=$(ghurl "$3" "$4" "$5")
    [ -n "$url" ] || { echo "Couldn't find the $2 download"; exit 1; }
    fetch "$url" "$1.part" "$2" && mv "$1.part" "$1"
    [ -s "$1" ] || { echo "The $2 download failed"; exit 1; }
  fi
}

need apktool.jar apktool iBotPeaches/Apktool 'apktool_[0-9.]+\.jar$' https://github.com/iBotPeaches/Apktool/releases/download/v3.0.3/apktool_3.0.3.jar

# Best-effort: fetch an Apktool-patched static ARM aapt2 (supports $-prefixed resources like $avd_hide_password__0).
ARCH=$(uname -m)
if [ "$ARCH" != "x86_64" ] && ! TZ= /opt/rea-android/aapt2-apktool version >/dev/null 2>&1; then
  case "$ARCH" in
    aarch64|arm64) ABI=arm64-v8a ;;
    armv7*|armv8l|armhf|arm) ABI=armeabi-v7a ;;
    *) ABI="" ;;
  esac
  if [ -n "$ABI" ]; then
    if curl -fL --retry 2 --connect-timeout 10 -sS -o /opt/rea-android/aapt2-apktool.part \
         "https://raw.githubusercontent.com/anirudhmalik/apktool-android/main/brut.apktool/apktool-android/src/main/jniLibs/$ABI/libaapt2.so" 2>/dev/null; then
      chmod +x /opt/rea-android/aapt2-apktool.part
      if TZ= /opt/rea-android/aapt2-apktool.part version >/dev/null 2>&1; then
        mv -f /opt/rea-android/aapt2-apktool.part /opt/rea-android/aapt2-apktool
      else
        rm -f /opt/rea-android/aapt2-apktool.part
      fi
    fi
  fi
fi

# Smart apktool wrapper: on ARM phones, `apktool b` automatically uses the Apktool-patched native aapt2 with TZ=.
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

# APKEditor: pure-Java decompile/rebuild, so rebuilding works on arm64 without aapt2.
need APKEditor.jar APKEditor REAndroid/APKEditor 'APKEditor-[0-9.]+\.jar$' https://github.com/REAndroid/APKEditor/releases/download/V1.4.9/APKEditor-1.4.9.jar
printf '#!/bin/sh\nexec java -jar /opt/rea-android/APKEditor.jar "$@"\n' > /usr/local/bin/apkeditor
chmod +x /usr/local/bin/apkeditor

# uber-apk-signer: pure-Java zipalign + sign.
need uber-apk-signer.jar uber-apk-signer patrickfav/uber-apk-signer 'uber-apk-signer-[0-9.]+\.jar$' https://github.com/patrickfav/uber-apk-signer/releases/download/v1.3.0/uber-apk-signer-1.3.0.jar
printf '#!/bin/sh\nexec java -jar /opt/rea-android/uber-apk-signer.jar "$@"\n' > /usr/local/bin/uber-apk-signer
chmod +x /usr/local/bin/uber-apk-signer

# One signing key, reused so each rebuild installs over the previous one.
KS=/root/.arin/arin-rebuild.keystore
if [ ! -f "$KS" ]; then
  keytool -genkeypair -v -keystore "$KS" -storepass arinrebuild -keypass arinrebuild -alias arin -keyalg RSA -keysize 2048 -validity 10000 -dname 'CN=Arin, OU=Arin, O=Arin, L=Arin, ST=Arin, C=IN'
fi

# JADX (REA's code analysis) comes last and is optional here: a failed download must never stop the rebuild tools.
JADX=jadx-headless-mcp-0.7.1-all.jar
SUM=6e5eacf500b64292bfb73c49797c1958f6ee44646e43e868039ae7feb573ff75
if ! echo "$SUM  $JADX" | sha256sum -c - >/dev/null 2>&1; then
  { fetch "https://github.com/1013503897/jadx-headless-mcp/releases/download/v0.7.1/$JADX" "$JADX" JADX && echo "$SUM  $JADX" | sha256sum -c -; } \
    || echo "Warning: couldn't download JADX (only REA's analysis needs it) — rebuilding apps still works."
fi

JH=$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")
{ echo "REA_JADX_MCP_JAR=/opt/rea-android/$JADX"; echo "JAVA_HOME=$JH"; echo "REA_APKTOOL_COMMAND=/usr/local/bin/apktool"; echo "REA_APKEDITOR_COMMAND=/usr/local/bin/apkeditor"; echo COLUMNS=120; echo LINES=40; } > /root/.arin/rea.env
java -version 2>&1 | head -1
apktool --version 2>/dev/null | head -1 || true
echo "Android tools ready: apktool, APKEditor, uber-apk-signer, JAVA_HOME=$JH"
# REA must restart to pick up the new settings; Arin starts it again on the next tool call.
pkill -f mcp-bridge.mjs || true
