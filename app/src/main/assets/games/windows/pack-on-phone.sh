set -e
# Arin (Games tab): packs the game for Windows in Arin's Linux. Electron for Windows is downloaded once and kept.
V="__ELECTRON__"
C=/root/.arin/electron-cache
mkdir -p "$C"
Z="$C/electron-v$V-win32-x64.zip"
if [ ! -s "$Z" ]; then
  echo "Downloading Electron $V for Windows (about 110 MB)..."
  curl -fsSL --retry 3 --connect-timeout 30 -o "$Z.part" "https://github.com/electron/electron/releases/download/v$V/electron-v$V-win32-x64.zip"
  mv "$Z.part" "$Z"
fi
cd "__WORK__"
echo "Packing the game with Electron..."
rm -f "__NAME__-windows.zip"
python3 pack.py "$Z" src "__NAME__" "__NAME__-windows.zip"
echo "Packed: __NAME__-windows.zip"
