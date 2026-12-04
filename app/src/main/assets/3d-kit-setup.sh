#!/bin/bash
# Arin's 3D kit (owner's request, 2026-12-04): turns a downloaded 3D model (FBX, OBJ, glTF/GLB, in a zip or a folder,
# textures separate or inside) into one phone-ready GLB with its skeleton, face shapes, animations and textures — for
# apps that show a 3D character or assistant (Arin's Avatar3D kit plays it).
#  - FBX / glTF: Godot's official ARM64 build (Blender has no ARM Linux build); newest release, else an earlier one.
#  - OBJ: Cesium's obj2gltf (materials and textures from the .mtl). Assimp as a backup for both.
#  - glTF-Transform: shrinks textures to 2K and tidies the file, keeping the face shapes, skeleton and animations.
# Nothing is ever forced in: a package that doesn't fit is skipped and the next tool is used.
export DEBIAN_FRONTEND=noninteractive
[ -f /root/.arin/apt-heal.sh ] && bash /root/.arin/apt-heal.sh
fetch(){ if command -v arin-fetch >/dev/null 2>&1; then arin-fetch "$@"; else curl -fL --retry 5 -sS -o "$2" "$1"; fi; }
K=/opt/arin-3d; mkdir -p $K
case "$(uname -m)" in aarch64|arm64) GA=linux.arm64;; x86_64) GA=linux.x86_64;; *) GA="";; esac

echo "3D converter (Godot)…"
if [ -n "$GA" ] && { [ ! -x $K/godot ] || [ "$1" = update ]; }; then
  LATEST=$(curl -fsSL https://api.github.com/repos/godotengine/godot/releases/latest 2>/dev/null | grep -oE '"tag_name": *"[^"]+' | grep -oE '[0-9][^"]*-stable' || true)
  for V in $LATEST 4.7-stable 4.6.2-stable 4.6.1-stable 4.6-stable 4.5.1-stable 4.5-stable 4.4.1-stable; do
    rm -rf /tmp/godot && mkdir -p /tmp/godot
    fetch "https://github.com/godotengine/godot/releases/download/$V/Godot_v${V}_$GA.zip" /tmp/godot/g.zip "Godot $V" || continue
    unzip -q /tmp/godot/g.zip -d /tmp/godot 2>/dev/null || continue
    B=$(find /tmp/godot -maxdepth 2 -type f -name 'Godot_v*' | head -1)
    [ -n "$B" ] || continue
    chmod +x "$B"
    if "$B" --headless --version >/dev/null 2>&1; then mv "$B" $K/godot; echo "  ✓ Godot $V"; break; fi
    echo "  Godot $V doesn't start on this phone — trying an earlier version…"
  done
  rm -rf /tmp/godot
fi
[ -x $K/godot ] || echo "  Godot couldn't be installed now — FBX files use Assimp instead."
mkdir -p $K/proj && [ -f $K/proj/project.godot ] || printf 'config_version=5\n[application]\nconfig/name="arin-3d"\n' > $K/proj/project.godot

echo "OBJ converter and model optimizer (Node.js)…"
command -v npm >/dev/null 2>&1 || apt-get install -y --no-install-recommends nodejs npm 2>&1 | tail -1
for P in obj2gltf @gltf-transform/cli; do
  npm install -g $P --no-audit --no-fund >/dev/null 2>&1 && echo "  ✓ $P" || {
    # An earlier release when the newest doesn't install here.
    npm install -g "$P@$(npm view $P versions --json 2>/dev/null | tr -d '[]" \n' | tr ',' '\n' | grep -vE 'alpha|beta|rc' | tail -2 | head -1)" --no-audit --no-fund >/dev/null 2>&1 \
      && echo "  ✓ $P (earlier release)" || echo "  $P couldn't be installed now"; }
done

echo "Backup converter (Assimp)…"
command -v assimp >/dev/null 2>&1 || apt-get install -y --no-install-recommends assimp-utils 2>&1 | tail -1 || true
command -v assimp >/dev/null 2>&1 && echo "  ✓ Assimp" || echo "  Assimp isn't available for this Linux (Godot and obj2gltf cover it)"
command -v python3 >/dev/null 2>&1 || apt-get install -y --no-install-recommends python3 2>&1 | tail -1

cat > /usr/local/bin/arin-3d <<'T'
#!/bin/bash
# arin-3d prepare <model file | folder | zip> [out.glb]  — any downloaded model → one phone-ready GLB + a report
# arin-3d convert <in> <out.glb>   arin-3d optimize <in.glb> <out.glb>   arin-3d inspect <model.glb>
K=/opt/arin-3d
inspect(){ python3 -I $K/inspect3d.py "$1"; }
optimize(){ gltf-transform optimize "$1" "$2" --compress false --texture-compress false --simplify false --join false \
  --flatten false --instance false --palette false --texture-size 2048 >/dev/null 2>&1 || cp "$1" "$2"; }
convert1(){ # $1 in, $2 out.glb
  local in="$1" out="$2" ext; ext=$(echo "${in##*.}" | tr 'A-Z' 'a-z')
  case "$ext" in
    glb|gltf)
      if command -v gltf-transform >/dev/null 2>&1 && gltf-transform copy "$in" "$out" >/dev/null 2>&1; then return 0; fi ;;
    obj)
      if command -v obj2gltf >/dev/null 2>&1 && obj2gltf -i "$in" -o "$out" >/dev/null 2>&1; then return 0; fi ;;
  esac
  if [ -x $K/godot ] && { [ "$ext" = fbx ] || [ "$ext" = gltf ] || [ "$ext" = glb ]; }; then
    (cd "$(dirname "$in")" && $K/godot --headless --path $K/proj --script $K/convert3d.gd -- "$in" "$out") 2>&1 | grep -E 'ARIN3D_(OK|FAIL)'
    [ -s "$out" ] && return 0
  fi
  if command -v assimp >/dev/null 2>&1; then assimp export "$in" "$out" -fglb2 >/dev/null 2>&1 && [ -s "$out" ] && return 0; fi
  echo "Couldn't convert $(basename "$in") (.$ext): no converter here could read it."; return 1
}
case "$1" in
  inspect) inspect "$2" ;;
  optimize) optimize "$2" "${3:-$2}"; inspect "${3:-$2}" ;;
  convert) convert1 "$(readlink -f "$2")" "$(readlink -f "$3")" && inspect "$3" ;;
  prepare)
    SRC=$(readlink -f "$2"); W=$(mktemp -d)
    if [ -f "$SRC" ] && echo "$SRC" | grep -qiE '\.(zip|rar|7z|tar|gz|xz)$'; then
      case "$SRC" in *.zip|*.ZIP) unzip -q "$SRC" -d "$W" ;; *.rar|*.7z) 7z x -o"$W" "$SRC" >/dev/null ;; *) tar -xf "$SRC" -C "$W" ;; esac
    elif [ -d "$SRC" ]; then cp -r "$SRC"/. "$W"/
    else cp "$SRC" "$W"/; fi
    # Textures stored apart (a "textures" folder, absolute paths from another computer): next to the model too.
    M=$(find "$W" -type f \( -iname '*.glb' -o -iname '*.gltf' -o -iname '*.fbx' -o -iname '*.obj' \) | awk '{ e=tolower($0); p=(e ~ /\.glb$/)?1:(e ~ /\.gltf$/)?2:(e ~ /\.fbx$/)?3:4; print p" "$0 }' | sort -n | head -1 | cut -d' ' -f2-)
    [ -n "$M" ] || { echo "No 3D model (FBX, OBJ, glTF or GLB) found in it."; rm -rf "$W"; exit 1; }
    find "$W" -type f \( -iname '*.png' -o -iname '*.jpg' -o -iname '*.jpeg' -o -iname '*.tga' -o -iname '*.webp' \) -exec cp -n {} "$(dirname "$M")"/ \; 2>/dev/null
    OUT=$(readlink -f "${3:-$(basename "${M%.*}").glb}")
    echo "Converting $(basename "$M")…"
    convert1 "$M" "$W/raw.glb" || { rm -rf "$W"; exit 1; }
    echo "Optimizing for a phone (textures to 2K; skeleton, face shapes and animations kept)…"
    optimize "$W/raw.glb" "$OUT"; rm -rf "$W"
    inspect "$OUT"; echo "ARIN3D_GLB=$OUT" ;;
  kit) # arin-3d kit <project dir> — adds Arin's 3D assistant kit (Avatar3D.kt) and the SceneView library to an app.
    P=$(readlink -f "${2:-.}"); G=$P/app/build.gradle.kts; [ -f "$G" ] || G=$P/app/build.gradle
    [ -f "$G" ] || { echo "No app/build.gradle(.kts) in $P"; exit 1; }
    PKG=$(grep -oE 'namespace *=? *"[^"]+"' "$G" | grep -oE '"[^"]+"' | tr -d '"' | head -1)
    [ -n "$PKG" ] || PKG=$(grep -oE 'applicationId *=? *"[^"]+"' "$G" | grep -oE '"[^"]+"' | tr -d '"' | head -1)
    D=$P/app/src/main/java/$(echo "$PKG" | tr . /)/avatar; mkdir -p "$D"
    sed "s/@@PACKAGE@@/$PKG/" $K/Avatar3D.kt.txt > "$D/Avatar3D.kt"
    if ! grep -q 'io.github.sceneview:sceneview' "$G"; then
      if [ "${G##*.}" = kts ]; then L='    implementation("io.github.sceneview:sceneview:4.79.0")'; else L="    implementation 'io.github.sceneview:sceneview:4.79.0'"; fi
      awk -v l="$L" '{print} !d && /^dependencies *\{/ {print l; d=1}' "$G" > "$G.tmp" && mv "$G.tmp" "$G"
    fi
    mkdir -p "$P/app/src/main/assets/models"
    echo "Added Avatar3D ($PKG.avatar) and SceneView. Put the model at app/src/main/assets/models/<name>.glb and call Avatar3D(\"models/<name>.glb\", controller)." ;;
  *) echo "Usage: arin-3d prepare <model|folder|zip> [out.glb] | convert <in> <out.glb> | optimize <in.glb> [out.glb] | inspect <model.glb> | kit <project dir>"; exit 2 ;;
esac
T
chmod +x /usr/local/bin/arin-3d
echo "THREE_D_KIT_READY"
