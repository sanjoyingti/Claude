#!/bin/bash
# Arin: self-healing rebuild + sign for ANY edited/decoded APK project, split bundle, .aab, or .apk.
#
#   bash rebuild-sign.sh <decoded-dir | app.apk | app.apks | app.xapk | app.apkm | app.aab> [out.apk]
#
# - a folder made by `apkeditor d`    -> rebuilt with APKEditor (pure Java, no aapt2 needed)
# - a folder made by `apktool d`      -> rebuilt with apktool using an Apktool-patched ARM aapt2,
#                                        with automatic multi-stage recovery (framework refresh, --no-crunch,
#                                        offline $-resource & manifest sanitizer, original-res reuse, smali DEX inject)
# - split bundles (.apks/.xapk/.apkm) -> merged into one APK, then signed
# - .aab                              -> universal APK via bundletool, signed
# - a plain .apk                      -> zip-aligned + re-signed so Android accepts it
# Automatically downloads any missing or broken tool on demand.
# Progress and errors go to stderr; the finished APK's path is the LAST line on stdout.
set -o pipefail
export DEBIAN_FRONTEND=noninteractive

IN="${1:?usage: rebuild-sign.sh <decoded-dir|apk|apks|xapk|apkm|aab> [out.apk]}"
[ "$IN" != "/" ] && IN="${IN%/}"
KS=/root/.arin/arin-rebuild.keystore
TOOLS=/opt/rea-android
ARIN_TOOLS=/opt/arin-tools
[ -f /root/.arin/github.env ] && . /root/.arin/github.env || true

say(){ echo "$*" >&2; }
die(){ say "ERROR: $*"; exit 1; }
fetch(){ if command -v arin-fetch >/dev/null 2>&1; then arin-fetch "$1" "$2" "$3" >&2; else curl -fL --retry 4 --connect-timeout 15 -sS -o "$2" "$1"; fi; }

[ -e "$IN" ] || die "No such path: $IN"

# ---- where the result goes (one name per app, so rebuilding two apps never overwrites each other) ----
base=$(basename "$IN"); base="${base%.*}"; [ -d "$IN" ] && base=$(basename "$IN")
OUT="${2:-/root/files/${base}-rebuilt-signed.apk}"

# ---- Java gets a heap sized to this phone (the default is too small for big apps -> "out of memory") ----
mem_kb=$(awk '/MemTotal/{print $2}' /proc/meminfo 2>/dev/null); mem_kb=${mem_kb:-4000000}
heap=$(( mem_kb / 1024 * 6 / 10 )); [ "$heap" -gt 4096 ] && heap=4096; [ "$heap" -lt 768 ] && heap=768
J(){ java "-Xmx${heap}m" "$@"; }

mkdir -p "$TOOLS" "$ARIN_TOOLS" /usr/local/bin /root/.arin
work=$(mktemp -d /root/.arin/work.XXXXXX 2>/dev/null) || work=$(mktemp -d) || die "Couldn't make a work folder (is the phone out of space?)"
trap 'rm -rf "$work"' EXIT
built="$work/rebuilt.apk"

# ---- Self-healing package & tool installers ----
ensure_apt_pkg(){
  local cmd="$1" pkg="$2"
  command -v "$cmd" >/dev/null 2>&1 && return 0
  say "Installing missing tool ($pkg)…"
  [ -f /root/.arin/dpkg-repair.sh ] && bash /root/.arin/dpkg-repair.sh >&2 || true
  apt-get install -y --no-install-recommends "$pkg" >&2 2>&1 \
    || { apt-get update >&2 2>&1 && apt-get install -y --no-install-recommends "$pkg" >&2 2>&1; } \
    || return 1
  command -v "$cmd" >/dev/null 2>&1
}

ensure_apt_pkg curl curl || true
ensure_apt_pkg unzip unzip || true
ensure_apt_pkg zip zip || true
ensure_apt_pkg python3 python3 || true
if ! command -v java >/dev/null 2>&1 || ! command -v keytool >/dev/null 2>&1; then
  ensure_apt_pkg java openjdk-21-jdk-headless || die "Java isn't installed and couldn't be downloaded. Check the internet connection and tap Resume rebuild."
fi

# Resolve latest GitHub release asset URL with API -> release page -> pinned fallback (never blocked by API rate limits).
ghurl(){
  local repo="$1" pat="$2" fallback="$3" u="" t=""
  u=$(curl -fsSL --retry 2 --connect-timeout 10 ${GH_TOKEN:+-H "Authorization: Bearer $GH_TOKEN"} "https://api.github.com/repos/$repo/releases/latest" 2>/dev/null \
        | grep -o 'https://[^"]*' | grep -E "$pat" | head -1 || true)
  if [ -z "$u" ]; then
    t=$(curl -fsSIL --connect-timeout 10 -o /dev/null -w '%{url_effective}' "https://github.com/$repo/releases/latest" 2>/dev/null | sed 's#.*/tag/##' || true)
    if [ -n "$t" ]; then
      u=$(curl -fsSL --connect-timeout 10 "https://github.com/$repo/releases/expanded_assets/$t" 2>/dev/null \
            | grep -o 'href="[^"]*"' | cut -d'"' -f2 | grep -E "$pat" | head -1 | sed 's#^/#https://github.com/#' || true)
    fi
  fi
  [ -n "$u" ] || u="$fallback"
  echo "$u"
}

jar_ok(){ [ -s "$1" ] && unzip -tq "$1" >/dev/null 2>&1; }

# ensure_jar <dest> <label> <owner/repo> <asset-regex> <fallback-url> [force]
ensure_jar(){
  local dest="$1" label="$2" repo="$3" pat="$4" fb="$5" force="${6:-0}"
  if [ "$force" != "1" ] && jar_ok "$dest"; then return 0; fi
  say "Downloading $label…"
  local url; url=$(ghurl "$repo" "$pat" "$fb")
  [ -n "$url" ] || return 1
  if fetch "$url" "$dest.part" "$label" && jar_ok "$dest.part"; then
    mv -f "$dest.part" "$dest"
    return 0
  fi
  rm -f "$dest.part"
  if [ "$url" != "$fb" ] && [ -n "$fb" ]; then
    if fetch "$fb" "$dest.part" "$label" && jar_ok "$dest.part"; then
      mv -f "$dest.part" "$dest"
      return 0
    fi
    rm -f "$dest.part"
  fi
  return 1
}

ensure_maven_jar(){
  local dest="$1" label="$2" url="$3"
  jar_ok "$dest" && return 0
  say "Downloading $label…"
  if fetch "$url" "$dest.part" "$label" && jar_ok "$dest.part"; then
    mv -f "$dest.part" "$dest"
    return 0
  fi
  rm -f "$dest.part"
  return 1
}

# Ensure core rebuild + signing jars are present and uncorrupted.
ensure_jar "$TOOLS/APKEditor.jar" "APKEditor" "REAndroid/APKEditor" 'APKEditor-[0-9.]+\.jar$' \
  "https://github.com/REAndroid/APKEditor/releases/download/V1.4.9/APKEditor-1.4.9.jar" \
  || die "Couldn't download APKEditor. Check the internet connection and tap Resume rebuild."
ensure_jar "$TOOLS/uber-apk-signer.jar" "uber-apk-signer" "patrickfav/uber-apk-signer" 'uber-apk-signer-[0-9.]+\.jar$' \
  "https://github.com/patrickfav/uber-apk-signer/releases/download/v1.3.0/uber-apk-signer-1.3.0.jar" \
  || die "Couldn't download uber-apk-signer. Check the internet connection and tap Resume rebuild."

# ---- the signing key is created on the spot if it is missing (never a reason to stop) ----
if [ ! -f "$KS" ]; then
  say "Creating the signing key…"
  mkdir -p "$(dirname "$KS")"
  keytool -genkeypair -keystore "$KS" -storepass arinrebuild -keypass arinrebuild -alias arin -keyalg RSA -keysize 2048 \
    -validity 10000 -dname 'CN=Arin, OU=Arin, O=Arin, L=Arin, ST=Arin, C=IN' >&2 || die "Couldn't create the signing key."
fi

# A real APK is a zip that contains AndroidManifest.xml.
is_apk(){ [ -s "$1" ] && unzip -l "$1" 2>/dev/null | grep -q 'AndroidManifest.xml'; }

# Keep /usr/local/bin/apktool aware of the native Apktool-patched aapt2 on ARM phones so direct `apktool b` calls work too.
write_apktool_wrapper(){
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
  chmod +x /usr/local/bin/apktool 2>/dev/null || true
}

# Fetch Apktool-patched static ARM aapt2 (supports $-prefixed resources, uppercase names, <item type="layout">, etc.).
ensure_arm_aapt2(){
  local arch="$1" abi=""
  case "$arch" in
    aarch64|arm64) abi=arm64-v8a ;;
    armv7*|armv8l|armhf|arm) abi=armeabi-v7a ;;
  esac
  local a2_patched="$TOOLS/aapt2-apktool"
  local a2_sdk="/opt/android-sdk/arin/aapt2"

  if ! TZ= "$a2_patched" version >/dev/null 2>&1 && [ -n "$abi" ]; then
    say "Getting Apktool-patched aapt2 for $abi…"
    mkdir -p "$TOOLS" "$work/a2p"
    # 1. anirudhmalik/apktool-android: static bionic binary with apktool_ibotpeaches.patch + PR #3130.
    if curl -fL --retry 2 --connect-timeout 12 -sS -o "$work/a2p/libaapt2.so" \
         "https://raw.githubusercontent.com/anirudhmalik/apktool-android/main/brut.apktool/apktool-android/src/main/jniLibs/$abi/libaapt2.so" 2>/dev/null; then
      chmod +x "$work/a2p/libaapt2.so"
      if TZ= "$work/a2p/libaapt2.so" version >/dev/null 2>&1; then
        mv -f "$work/a2p/libaapt2.so" "$a2_patched"
      fi
    fi
    # 2. Fallback: ReVanced/aapt2 latest release (also carries apktool_ibotpeaches.patch).
    if ! TZ= "$a2_patched" version >/dev/null 2>&1; then
      local rurl="" rtag="" f=""
      rurl=$(ghurl "ReVanced/aapt2" "$abi" "")
      if [ -n "$rurl" ] && curl -fL --retry 2 --connect-timeout 12 -sS -o "$work/a2p/rv" "$rurl" 2>/dev/null; then
        case "$rurl" in
          *.zip) unzip -q -o "$work/a2p/rv" -d "$work/a2p/x" 2>/dev/null || true
                 f=$(find "$work/a2p/x" -type f -name '*aapt2*' | head -1) ;;
          *.tar.*) mkdir -p "$work/a2p/x"; tar -xf "$work/a2p/rv" -C "$work/a2p/x" 2>/dev/null || true
                   f=$(find "$work/a2p/x" -type f -name '*aapt2*' | head -1) ;;
          *) f="$work/a2p/rv" ;;
        esac
        if [ -n "$f" ]; then
          chmod +x "$f"
          TZ= "$f" version >/dev/null 2>&1 && mv -f "$f" "$a2_patched"
        fi
      fi
    fi
  fi
  if TZ= "$a2_patched" version >/dev/null 2>&1; then
    A2="$a2_patched"
    write_apktool_wrapper
    return 0
  fi

  # 3. Offline or GitHub unreachable: fall back to stock native aapt2 (the sanitizer below handles $-resources).
  A2="$a2_sdk"
  if ! TZ= "$A2" version >/dev/null 2>&1; then
    local sys; sys=$(command -v aapt2 2>/dev/null || true)
    if [ -n "$sys" ] && TZ= "$sys" version >/dev/null 2>&1; then
      mkdir -p "$(dirname "$A2")"; ln -sf "$sys" "$A2"
    else
      say "Getting a native aapt2 for $arch…"
      mkdir -p "$(dirname "$A2")"; rm -rf "$work/a2"; mkdir -p "$work/a2"
      local repo url f
      for repo in lzhiyong/android-sdk-tools hamza72x/android-sdk-linux-arm64; do
        url=$(curl -fsSL --connect-timeout 10 "https://api.github.com/repos/$repo/releases" 2>/dev/null \
              | grep -o 'https://[^"]*\.\(zip\|tar\.gz\|tar\.xz\)' | grep -i "$arch" | grep -iv 'windows\|darwin\|macos' | head -1 || true)
        [ -n "$url" ] || continue
        curl -fL --retry 3 --connect-timeout 12 -sS -o "$work/a2/pkg" "$url" || continue
        case "$url" in *.zip) unzip -q -o "$work/a2/pkg" -d "$work/a2" ;; *) tar -xf "$work/a2/pkg" -C "$work/a2" ;; esac
        f=$(find "$work/a2" -type f -name aapt2 | head -1)
        [ -n "$f" ] && { cp -f "$f" "$A2"; chmod +x "$A2"; }
        f=$(find "$work/a2" -type f -name zipalign | head -1)
        [ -n "$f" ] && [ ! -x /opt/android-sdk/arin/zipalign ] && { cp -f "$f" /opt/android-sdk/arin/zipalign; chmod +x /opt/android-sdk/arin/zipalign; }
        TZ= "$A2" version >/dev/null 2>&1 && break
      done
      if ! TZ= "$A2" version >/dev/null 2>&1; then
        ensure_apt_pkg aapt2 aapt || true
        sys=$(command -v aapt2 2>/dev/null || true)
        [ -n "$sys" ] && TZ= "$sys" version >/dev/null 2>&1 && ln -sf "$sys" "$A2"
      fi
    fi
  fi
  TZ= "$A2" version >/dev/null 2>&1 || return 1
  write_apktool_wrapper
  return 0
}

# Offline-safe sanitizer for $-prefixed resource names (e.g. drawable/$avd_hide_password__0.xml) and
# unrecognized manifest attributes reported by aapt2. Operates ONLY on a temporary copy ($1) using atomic
# os.replace so hard-linked files in the original project directory are never modified.
sanitize_apktool_project(){
  local target="$1" logf="$2"
  python3 - "$target" "$logf" <<'PY'
import os, re, sys

root = sys.argv[1]
log_path = sys.argv[2]
res_dir = os.path.join(root, "res")
log_txt = ""
if os.path.isfile(log_path):
    try:
        with open(log_path, "r", encoding="utf-8", errors="ignore") as f:
            log_txt = f.read()
    except OSError:
        pass

changes = 0

def atomic_write(path, text):
    tmp = path + ".arin_tmp"
    with open(tmp, "w", encoding="utf-8", errors="surrogateescape") as f:
        f.write(text)
    os.replace(tmp, path)

# --- A. Sanitize $-prefixed / $-containing resource names while keeping exact public.xml hex IDs ---
if os.path.isdir(res_dir):
    existing_names = set()
    dollar_names = set()
    file_renames = []

    def strip_res_ext(fname):
        if fname.endswith(".9.png"):
            return fname[:-6], ".9.png"
        stem, ext = os.path.splitext(fname)
        return stem, ext

    for dirpath, _, filenames in os.walk(res_dir):
        rel = os.path.relpath(dirpath, res_dir)
        if rel == "." or rel.startswith("values"):
            continue
        for fn in filenames:
            stem, ext = strip_res_ext(fn)
            existing_names.add(stem)
            if "$" in stem:
                dollar_names.add(stem)
                file_renames.append((dirpath, fn, stem, ext))

    pub_name_re = re.compile(r'name="([^"]+)"')
    for dirpath, _, filenames in os.walk(res_dir):
        rel = os.path.relpath(dirpath, res_dir)
        if not rel.startswith("values"):
            continue
        for fn in filenames:
            if not fn.endswith(".xml"):
                continue
            p = os.path.join(dirpath, fn)
            try:
                with open(p, "r", encoding="utf-8", errors="ignore") as f:
                    txt = f.read()
            except OSError:
                continue
            if "$" not in txt:
                continue
            for m in pub_name_re.finditer(txt):
                n = m.group(1)
                existing_names.add(n)
                if "$" in n:
                    dollar_names.add(n)

    if dollar_names:
        mapping = {}
        used = set(existing_names)
        for old in sorted(dollar_names):
            cand = ("aapt_d_" + old[1:]) if old.startswith("$") else old
            cand = cand.replace("$", "_d_")
            cand = re.sub(r"[^A-Za-z0-9_.]", "_", cand)
            if not cand or not (cand[0].isalpha() or cand[0] == "_"):
                cand = "aapt_" + cand
            base_cand = cand
            idx = 1
            while cand in used:
                cand = f"{base_cand}_{idx}"
                idx += 1
            used.add(cand)
            mapping[old] = cand

        for dirpath, fn, stem, ext in file_renames:
            src = os.path.join(dirpath, fn)
            dst = os.path.join(dirpath, mapping[stem] + ext)
            if src != dst and os.path.exists(src):
                os.rename(src, dst)

        keys_pat = "|".join(re.escape(k) for k in sorted(mapping.keys(), key=len, reverse=True))
        ref_re = re.compile(
            r'(name=")(' + keys_pat + r')(")'
            r'|(@[+*]?[A-Za-z0-9_.:-]+/)(' + keys_pat + r')(?![A-Za-z0-9_.$])'
            r'|(res/[^/\s"\']+/)(' + keys_pat + r')(\.9\.png|\.[A-Za-z0-9]+)'
        )

        def repl(m):
            if m.group(2) is not None:
                return m.group(1) + mapping[m.group(2)] + m.group(3)
            if m.group(5) is not None:
                return m.group(4) + mapping[m.group(5)]
            return m.group(6) + mapping[m.group(7)] + m.group(8)

        def rewrite_file(path):
            try:
                with open(path, "r", encoding="utf-8", errors="surrogateescape") as f:
                    txt = f.read()
            except OSError:
                return
            if "$" not in txt:
                return
            new_txt = ref_re.sub(repl, txt)
            if new_txt != txt:
                atomic_write(path, new_txt)

        for dirpath, _, filenames in os.walk(res_dir):
            for fn in filenames:
                if fn.endswith(".xml"):
                    rewrite_file(os.path.join(dirpath, fn))
        for extra in ("AndroidManifest.xml", "apktool.yml"):
            ep = os.path.join(root, extra)
            if os.path.isfile(ep):
                rewrite_file(ep)
        changes += len(mapping)

# --- B. Strip only specific unrecognized android:<attr> attributes that aapt2 explicitly rejected in AndroidManifest.xml ---
bad_attrs = set(re.findall(r"error:\s*attribute\s+(android:[A-Za-z0-9_]+)\s+not found", log_txt))
manifest = os.path.join(root, "AndroidManifest.xml")
if bad_attrs and os.path.isfile(manifest):
    try:
        with open(manifest, "r", encoding="utf-8", errors="surrogateescape") as f:
            mtxt = f.read()
        new_mtxt = mtxt
        for attr in bad_attrs:
            new_mtxt = re.sub(r'\s+' + re.escape(attr) + r'="[^"]*"', "", new_mtxt)
        if new_mtxt != mtxt:
            atomic_write(manifest, new_mtxt)
            changes += len(bad_attrs)
    except OSError:
        pass

print(changes)
PY
}

# Find original APK on device for resource-preservation / smali-only fallback when res/ wasn't edited.
find_original_apk(){
  local in_dir="$1" orig_name="$2" folder_name
  folder_name=$(basename "$in_dir")
  local d c
  if [ -n "$orig_name" ]; then
    for d in "$(dirname "$in_dir")" /root/files /root /sdcard/Download /storage/emulated/0/Download /sdcard /storage/emulated/0; do
      [ -d "$d" ] || continue
      local md=4; case "$d" in /sdcard|/storage/*) md=2 ;; esac
      c=$(find "$d" -maxdepth "$md" -type f -name "$orig_name" 2>/dev/null | head -1)
      [ -n "$c" ] && is_apk "$c" && { echo "$c"; return 0; }
    done
  fi
  for d in "$(dirname "$in_dir")" /root/files /root /sdcard/Download /storage/emulated/0/Download; do
    [ -d "$d" ] || continue
    c=$(find "$d" -maxdepth 3 -type f -iname "${folder_name}.apk" 2>/dev/null | head -1)
    [ -n "$c" ] && is_apk "$c" && { echo "$c"; return 0; }
  done
  return 1
}

# Pure-Java nuclear fallback: assemble smali* directly with smali.jar and inject DEX into a copy of the original APK.
smali_direct_inject(){
  local in_dir="$1" orig_apk="$2" out_apk="$3"
  ensure_jar "$TOOLS/smali.jar" "smali 3.0.9" "google/smali" 'smali-[0-9.]+-fat\.jar$' \
    "https://github.com/baksmali/smali/releases/download/3.0.9/smali-3.0.9-fat.jar" || return 1
  local dexdir="$work/smali_dex"
  mkdir -p "$dexdir"
  local sdir name dex_name built_any=0
  # apktool layout: smali/, smali_classes2/…   APKEditor layout: smali/classes/, smali/classes2/…
  for sdir in "$in_dir"/smali "$in_dir"/smali_classes* "$in_dir"/smali/classes*; do
    [ -d "$sdir" ] || continue
    name=$(basename "$sdir")
    case "$name" in
      smali) [ -d "$in_dir/smali/classes" ] && continue; dex_name="classes.dex" ;;
      smali_*) dex_name="${name#smali_}.dex" ;;
      *) dex_name="$name.dex" ;;
    esac
    say "Assembling $name -> $dex_name…"
    J -jar "$TOOLS/smali.jar" assemble "$sdir" -o "$dexdir/$dex_name" >&2 || return 1
    built_any=1
  done
  [ "$built_any" = "1" ] || return 1
  cp -f "$orig_apk" "$out_apk" || return 1
  # Remove old signatures before updating DEX files.
  zip -q -d "$out_apk" 'META-INF/*.SF' 'META-INF/*.RSA' 'META-INF/*.DSA' 'META-INF/*.EC' 'META-INF/MANIFEST.MF' 2>/dev/null || true
  (cd "$dexdir" && zip -q -u "$out_apk" classes*.dex) || return 1
  is_apk "$out_apk"
}

# ---------------------------------------- 1. produce an unsigned APK ----------------------------------------
if [ -d "$IN" ]; then
  if [ -f "$IN/apktool.yml" ]; then
    ensure_jar "$TOOLS/apktool.jar" "apktool" "iBotPeaches/Apktool" 'apktool_[0-9.]+\.jar$' \
      "https://github.com/iBotPeaches/Apktool/releases/download/v3.0.3/apktool_3.0.3.jar" \
      || die "Couldn't download apktool. Check the internet connection and tap Resume rebuild."

    say "Rebuilding $IN with apktool…"
    ARCH=$(uname -m)
    A2=""
    if [ "$ARCH" != "x86_64" ]; then
      ensure_arm_aapt2 "$ARCH" || die "No aapt2 that runs on this phone ($ARCH) could be installed — check the internet connection and tap Resume rebuild."
      say "Using native aapt2: $(TZ= "$A2" version 2>/dev/null | head -1)"
    fi

    run_apktool_build(){
      local src="$1"; shift
      rm -rf "$src/build"
      if [ "$ARCH" = "x86_64" ]; then
        J -jar "$TOOLS/apktool.jar" b -f "$@" -o "$built" "$src" 2>&1 | tee "$work/apktool.log" >&2
      else
        # Native bionic aapt2 looks for Android's tzdata unless TZ is empty.
        TZ= J -jar "$TOOLS/apktool.jar" b --aapt "$A2" -f "$@" -o "$built" "$src" 2>&1 | tee "$work/apktool.log" >&2
      fi
    }

    # Stage 1: standard apktool build
    if ! run_apktool_build "$IN"; then

      # Stage 1b: auto-update apktool.jar + aapt2-apktool to the newest upstream release if an API/format error occurred
      if ! grep -qiE "has invalid entry name|Invalid character" "$work/apktool.log" && grep -qiE "Invalid chunk|unknown type|unsupported|attribute android:|NoSuchMethodError|UnsupportedClassVersionError|AndrolibException" "$work/apktool.log"; then
        say "Checking for newer apktool / patched aapt2 releases and retrying…"
        ensure_jar "$TOOLS/apktool.jar" "apktool (latest)" "iBotPeaches/Apktool" 'apktool_[0-9.]+\.jar$'           "https://github.com/iBotPeaches/Apktool/releases/download/v3.0.3/apktool_3.0.3.jar" 1 || true
        if [ "$ARCH" != "x86_64" ]; then
          rm -f "$TOOLS/aapt2-apktool"
          ensure_arm_aapt2 "$ARCH" || true
        fi
        run_apktool_build "$IN" || true
      fi

      # Stage 2: stale/outdated framework cache or outdated apktool.jar
      if grep -qiE "framework/1\.apk|Invalid framework|attribute android:|resource android:" "$work/apktool.log"; then
        say "Refreshing Apktool's Android framework cache and retrying…"
        rm -rf /root/.local/share/apktool/framework "${HOME:-/root}/.local/share/apktool/framework" 2>/dev/null || true
        J -jar "$TOOLS/apktool.jar" empty-framework-dir >/dev/null 2>&1 || true
        newest_plat=$(ls -1 /opt/android-sdk/platforms/android-*/android.jar 2>/dev/null | sort -V | tail -1 || true)
        [ -n "$newest_plat" ] && J -jar "$TOOLS/apktool.jar" if "$newest_plat" >/dev/null 2>&1 || true
        run_apktool_build "$IN" || true
      fi

      # Stage 3: PNG / 9-patch crunch errors -> retry with --no-crunch
      if ! is_apk "$built" && grep -qiE "libpng|PNG signature|9-patch|crunch|\.png.*error" "$work/apktool.log"; then
        say "PNG crunching failed — retrying apktool with --no-crunch…"
        run_apktool_build "$IN" --no-crunch || true
      fi

      # Stage 4: $-prefixed resources or unrecognized manifest attributes -> sanitize in a temporary copy (never touches $IN)
      if ! is_apk "$built" && grep -qiE "has invalid entry name|Invalid character|attribute android:.*not found" "$work/apktool.log" && command -v python3 >/dev/null 2>&1; then
        say "Sanitizing aapt2-incompatible resource/attribute names in a temporary copy (preserving original IDs and your edits)…"
        san="$work/sanitized"
        rm -rf "$san"
        cp -al "$IN" "$san" 2>/dev/null || cp -a "$IN" "$san" || die "Couldn't copy $IN (is the phone out of space?)"
        count=$(sanitize_apktool_project "$san" "$work/apktool.log" 2>/dev/null || true)
        if [ -n "$count" ] && [ "$count" -gt 0 ] 2>/dev/null; then
          say "Applied $count automatic resource/manifest fix(es); rebuilding…"
          run_apktool_build "$san" || run_apktool_build "$san" --no-crunch || true
        fi
      fi
    fi

    # Stage 5 & 6: original-APK resource reuse + pure-Java smali direct DEX injection when res/ wasn't edited
    if ! is_apk "$built"; then
      why=$(grep -E 'error:|: error|E/|invalid|not found' "$work/apktool.log" | grep -v 'BrutException' | head -3 | tr '\n' ' ' | cut -c1-260)
      edited=$(find "$IN/res" "$IN/AndroidManifest.xml" -newer "$IN/apktool.yml" -type f 2>/dev/null | head -1)
      orig_name=$(sed -n 's/^apkFileName:[[:space:]]*//p' "$IN/apktool.yml" | head -1 | tr -d "\"'")
      orig=$(find_original_apk "$IN" "$orig_name" || true)

      [ -n "$edited" ] && die "aapt2 couldn't compile the app's resources: ${why:-see the messages above}. You edited $edited — check that file, then tap Resume rebuild."
      [ -n "$orig" ] || die "aapt2 couldn't compile the app's resources: ${why:-see the messages above}. To rebuild without recompiling them, put the original ${orig_name:-APK} in /root/files and tap Resume rebuild."

      say "aapt2 couldn't recompile the resources (${why:-unknown reason}). They weren't edited, so keeping the original ones from $orig and rebuilding only the code…"
      raw="$work/raw"
      rm -rf "$raw"
      cp -al "$IN" "$raw" 2>/dev/null || cp -a "$IN" "$raw" || die "Couldn't copy $IN (is the phone out of space?)"
      rm -rf "$raw/res" "$raw/build" "$raw/AndroidManifest.xml" "$raw/resources.arsc"
      (cd "$raw" && unzip -q -o "$orig" 'resources.arsc' 'AndroidManifest.xml' 'res/*' 2>/dev/null) || true
      if [ -f "$raw/resources.arsc" ] && [ -f "$raw/AndroidManifest.xml" ]; then
        run_apktool_build "$raw" || true
      fi

      if ! is_apk "$built"; then
        say "apktool couldn't pack $raw — falling back to direct smali DEX assembly into $orig…"
        smali_direct_inject "$IN" "$orig" "$built" \
          || die "Couldn't rebuild $IN with apktool or direct smali assembly (${why:-see the messages above})."
      fi
    fi

  elif [ -f "$IN/AndroidManifest.xml" ] || [ -f "$IN/AndroidManifest.xml.json" ] || ls "$IN"/smali* >/dev/null 2>&1; then
    say "Rebuilding $IN with APKEditor…"
    # APKEditor's own output is kept, so a failure names the file and the reason instead of "see the messages above".
    run_apkeditor_build(){ J -jar "$TOOLS/APKEditor.jar" b -f -i "$IN" -o "$built" 2>&1 | tee "$work/apkeditor.log" >&2; }
    if ! run_apkeditor_build || ! is_apk "$built"; then
      say "APKEditor failed — checking for a newer APKEditor release and retrying…"
      if ensure_jar "$TOOLS/APKEditor.jar" "APKEditor" "REAndroid/APKEditor" 'APKEditor-[0-9.]+\.jar$' \
           "https://github.com/REAndroid/APKEditor/releases/download/V1.4.9/APKEditor-1.4.9.jar" 1; then
        run_apkeditor_build || true
      fi
    fi
    if ! is_apk "$built"; then
      why=$(grep -iE 'error|exception|invalid|failed|not found|unexpected|line [0-9]+' "$work/apkeditor.log" 2>/dev/null \
        | grep -vE '^\s+at ' | head -4 | tr '\n' ' ' | cut -c1-400)
      # The code (smali) can still be rebuilt on its own when only the code was changed: assemble it and put it into a
      # copy of the original APK (its resources and manifest kept as they were).
      decoded=$(find "$IN" -type f -printf '%T@\n' 2>/dev/null | sort -n | head -1 | cut -d. -f1)
      edited=$(find "$IN/resources" "$IN/res" "$IN/AndroidManifest.xml" "$IN/AndroidManifest.xml.json" -type f \
        -newermt "@$(( ${decoded:-0} + 120 ))" 2>/dev/null | head -1)
      [ -n "$edited" ] && die "APKEditor couldn't rebuild $IN: ${why:-no reason given}. You edited $edited — check that file, then tap Resume rebuild."
      orig=$(find_original_apk "$IN" "" || true)
      if [ -z "$orig" ]; then
        # The APK attached in the chat (Arin keeps attachments in /root/files): the newest one there.
        orig=$(find /root/files -maxdepth 2 -type f -iname '*.apk' ! -path '*/signed/*' -printf '%T@ %p\n' 2>/dev/null \
          | sort -rn | awk '{ $1=""; sub(/^ /,""); print }' | while read -r c; do is_apk "$c" && { echo "$c"; break; }; done)
      fi
      [ -n "$orig" ] || die "APKEditor couldn't rebuild $IN: ${why:-no reason given}. Put the original APK in /root/files and tap Resume rebuild."
      say "APKEditor couldn't rebuild it (${why:-no reason given}). Only the code was changed, so rebuilding the code into a copy of $orig…"
      smali_direct_inject "$IN" "$orig" "$built" \
        || die "APKEditor couldn't rebuild $IN (${why:-no reason given}), and assembling its smali code failed too (see the smali error above)."
    fi
  else
    one=$(ls "$IN"/*.apk 2>/dev/null | head -1)
    [ -n "$one" ] || die "$IN doesn't look like a decoded app (no AndroidManifest.xml, smali or apktool.yml) and has no .apk in it."
    say "No decoded files in $IN — signing the APK inside it: $one"
    cp -f "$one" "$built"
  fi
else
  lower=$(echo "$IN" | tr 'A-Z' 'a-z')
  case "$lower" in
    *.aab)
      say "Making a universal APK from the .aab with bundletool…"
      BT_JAR="$ARIN_TOOLS/bundletool.jar"
      if ! command -v bundletool >/dev/null 2>&1 && ! jar_ok "$BT_JAR"; then
        ensure_jar "$BT_JAR" "bundletool" "google/bundletool" 'bundletool-all-[0-9.]+\.jar$' \
          "https://github.com/google/bundletool/releases/download/1.18.1/bundletool-all-1.18.1.jar" \
          || die "Couldn't download bundletool. Check the internet connection and tap Resume rebuild."
        printf '#!/bin/sh\nexec java -jar %s "$@"\n' "$BT_JAR" > /usr/local/bin/bundletool
        chmod +x /usr/local/bin/bundletool
      fi
      if jar_ok "$BT_JAR"; then
        J -jar "$BT_JAR" build-apks --mode=universal --bundle="$IN" --output="$work/out.apks" --ks="$KS" \
          --ks-pass=pass:arinrebuild --ks-key-alias=arin --key-pass=pass:arinrebuild >&2 || die "bundletool couldn't convert the .aab."
      else
        bundletool build-apks --mode=universal --bundle="$IN" --output="$work/out.apks" --ks="$KS" \
          --ks-pass=pass:arinrebuild --ks-key-alias=arin --key-pass=pass:arinrebuild >&2 || die "bundletool couldn't convert the .aab."
      fi
      unzip -p "$work/out.apks" universal.apk > "$built" 2>/dev/null || die "bundletool produced no universal.apk."
      ;;
    *.apks|*.xapk|*.apkm|*.zip)
      n=$(unzip -Z1 "$IN" 2>/dev/null | grep -ci '\.apk$')
      if [ "${n:-0}" -gt 1 ]; then
        say "Merging the split APKs into one with APKEditor…"
        J -jar "$TOOLS/APKEditor.jar" m -f -i "$IN" -o "$built" >&2 || die "APKEditor couldn't merge the splits (see the messages above)."
      elif [ "${n:-0}" -eq 1 ]; then
        name=$(unzip -Z1 "$IN" | grep -i '\.apk$' | head -1)
        unzip -p "$IN" "$name" > "$built" 2>/dev/null || die "Couldn't unpack the APK inside $IN."
      else
        die "$IN has no APK inside it."
      fi
      ;;
    *)
      cp -f "$IN" "$built" || die "Couldn't read $IN."
      ;;
  esac
fi

is_apk "$built" || die "The rebuild produced no valid APK (no AndroidManifest.xml in the result). Check the messages above for the file that broke it."

# ---------------------------------------- 2. zip-align + sign ----------------------------------------
say "Signing…"
mkdir -p "$work/signed"
signed=""
if J -jar "$TOOLS/uber-apk-signer.jar" --allowResign -a "$built" --ks "$KS" --ksAlias arin --ksPass arinrebuild \
     --ksKeyPass arinrebuild --out "$work/signed" >&2; then
  signed=$(ls "$work"/signed/*.apk 2>/dev/null | head -1)
fi

# Fallback signing path: native zipalign (preferring 16 KB page alignment when supported) + apksigner / uber-apk-signer --skipZipAlign
if [ -z "$signed" ] || [ ! -s "$signed" ]; then
  say "Retrying alignment and signing with fallback path…"
  aligned="$built"
  ZA=$(command -v zipalign 2>/dev/null || echo /opt/android-sdk/arin/zipalign)
  if [ -x "$ZA" ]; then
    if "$ZA" -P 16 -f 4 "$built" "$work/aligned.apk" >/dev/null 2>&1 \
       || "$ZA" -p -f 4 "$built" "$work/aligned.apk" >/dev/null 2>&1; then
      aligned="$work/aligned.apk"
    fi
  fi
  if command -v apksigner >/dev/null 2>&1 && \
     apksigner sign --ks "$KS" --ks-key-alias arin --ks-pass pass:arinrebuild --key-pass pass:arinrebuild \
       --out "$work/signed/rebuilt-signed.apk" "$aligned" >&2; then
    signed="$work/signed/rebuilt-signed.apk"
  else
    J -jar "$TOOLS/uber-apk-signer.jar" --allowResign --skipZipAlign -a "$aligned" --ks "$KS" --ksAlias arin \
      --ksPass arinrebuild --ksKeyPass arinrebuild --out "$work/signed" >&2 \
      || die "Signing failed (see the messages above)."
    signed=$(ls "$work"/signed/*.apk 2>/dev/null | head -1)
  fi
fi
[ -n "$signed" ] && [ -s "$signed" ] || die "Signing produced no APK."

# A second opinion from Android's own verifier (only a warning: uber-apk-signer already verifies).
if command -v apksigner >/dev/null 2>&1; then
  apksigner verify "$signed" >/dev/null 2>&1 || say "Note: apksigner could not verify the signature, but the APK was built."
fi

mkdir -p "$(dirname "$OUT")"
cp -f "$signed" "$OUT" || die "Couldn't save the finished APK to $OUT."
say "Done: $OUT ($(du -h "$OUT" | cut -f1))"
echo "$OUT"
