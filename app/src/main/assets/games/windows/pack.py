#!/usr/bin/env python3
# Arin: packs a game for Windows on the phone. Electron for Windows (the zip from GitHub) + the game -> NAME-windows.zip
# with NAME/NAME.exe inside. Usage: pack.py electron-win32-x64.zip SRC_DIR NAME OUT_ZIP
import os, shutil, sys, zipfile

electron_zip, src, name, out = sys.argv[1:5]
tmp = out + ".part"
with zipfile.ZipFile(electron_zip) as zin, zipfile.ZipFile(tmp, "w", zipfile.ZIP_DEFLATED, compresslevel=1) as zout:
    for item in zin.infolist():
        if item.is_dir() or item.filename == "resources/default_app.asar":
            continue
        target = name + "/" + (name + ".exe" if item.filename == "electron.exe" else item.filename)
        info = zipfile.ZipInfo(target, item.date_time)
        info.compress_type = zipfile.ZIP_DEFLATED
        info.external_attr = item.external_attr
        with zin.open(item) as fsrc, zout.open(info, "w") as fdst:
            shutil.copyfileobj(fsrc, fdst, 1 << 20)
    for root, dirs, files in os.walk(src):
        dirs.sort()
        for f in sorted(files):
            p = os.path.join(root, f)
            zout.write(p, name + "/resources/app/" + os.path.relpath(p, src).replace(os.sep, "/"))
os.replace(tmp, out)
print("ARIN_ZIP=" + out)
