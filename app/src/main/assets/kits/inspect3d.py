#!/usr/bin/env python3
# arin-3d inspect: what a GLB model can do in an app, in plain English (Arin's model doctor, 2026-12-04).
import json, struct, sys, os

ARKIT = {"eyeblinkleft", "eyeblinkright", "jawopen", "mouthsmileleft", "mouthsmileright", "mouthfunnel", "mouthpucker",
         "browinnerup", "eyewideleft", "eyewideright", "mouthclose", "cheekpuff"}
VISEME = {"visemeaa", "visemeo", "visemeu", "visemee", "visemei", "visemepp", "visemeff", "visemeth", "visemedd", "visemekk",
          "visemech", "visemess", "visemenn", "visemerr", "visemesil", "vrcvaa", "vrcvoh", "fclmtha", "aa", "ih", "ou", "ee", "oh"}


def norm(s):
    return "".join(c for c in s.lower() if c.isalnum())


def load(path):
    b = open(path, "rb").read()
    if b[:4] != b"glTF":
        return json.loads(b), b""
    n = struct.unpack("<I", b[12:16])[0]
    j = json.loads(b[20:20 + n])
    rest = b[20 + n:]
    bin_ = rest[8:8 + struct.unpack("<I", rest[:4])[0]] if len(rest) >= 8 else b""
    return j, bin_


def image_size(data):
    if data[:8] == b"\x89PNG\r\n\x1a\n":
        return struct.unpack(">II", data[16:24])
    if data[:2] == b"\xff\xd8":
        i = 2
        while i < len(data) - 9:
            if data[i] != 0xFF:
                i += 1
                continue
            m = data[i + 1]
            if m in (0xC0, 0xC1, 0xC2):
                h, w = struct.unpack(">HH", data[i + 5:i + 9])
                return w, h
            i += 2 + struct.unpack(">H", data[i + 2:i + 4])[0]
    return None


def main(path):
    j, bin_ = load(path)
    tris = 0
    shapes = []
    for m in j.get("meshes", []):
        names = (m.get("extras") or {}).get("targetNames") or []
        shapes += names
        for p in m.get("primitives", []):
            if "indices" in p:
                tris += j["accessors"][p["indices"]]["count"] // 3
            elif "POSITION" in p.get("attributes", {}):
                tris += j["accessors"][p["attributes"]["POSITION"]]["count"] // 3
            if not names and p.get("targets"):
                shapes += ["shape%d" % i for i in range(len(p["targets"]))]
    shapes = list(dict.fromkeys(shapes))
    ns = {norm(s) for s in shapes}
    skins = j.get("skins", [])
    bones = max((len(s.get("joints", [])) for s in skins), default=0)
    anims = [a.get("name") or "animation %d" % i for i, a in enumerate(j.get("animations", []))]
    sizes = []
    for im in j.get("images", []):
        if "bufferView" in im and bin_:
            bv = j["bufferViews"][im["bufferView"]]
            sizes.append(image_size(bin_[bv.get("byteOffset", 0):bv.get("byteOffset", 0) + bv["byteLength"]]))
    big = max((max(s) for s in sizes if s), default=0)
    mb = os.path.getsize(path) / 1048576

    print("MODEL REPORT — %s (%.1f MB)" % (os.path.basename(path), mb))
    print("- Body: " + ("a skeleton with %d bones — she can move, dance and wave." % bones if skins else
                        "no skeleton — she can be shown and turned, but not animated (no dancing or waving)."))
    talk = ns & ({"jawopen", "mouthopen"} | VISEME)
    print("- Face: %d face shapes." % len(shapes) + (
        " Talking (mouth movement) works." if talk else " No mouth shapes — her lips can't move when she talks.") + (
        " Blinking works." if ns & {"eyeblinkleft", "eyeblinkright", "blink", "eyeblink", "eyesclosed"} else " No blink shape.") + (
        " Smiling works." if ns & {"mouthsmileleft", "mouthsmileright", "mouthsmile", "smile", "happy", "joy", "fclalljoy"} else ""))
    if len(ns & ARKIT) >= 8:
        print("  These are Apple ARKit face shapes: every expression in Arin's 3D kit works.")
    print("- Animations: " + (", ".join(anims[:15]) + (" …" if len(anims) > 15 else "") if anims else
                              "none inside the file (Arin can add animations from other files with the same kind of skeleton)."))
    print("- Size: %s triangles%s." % (format(tris, ","), ", textures up to %dpx" % big if big else ""))
    if tris > 150_000 or big > 2048 or mb > 40:
        print("  Heavy for a phone: run `arin-3d optimize` (Arin shrinks textures to 2K and keeps the face shapes).")
    else:
        print("  Fine for a phone.")
    print("ARIN3D_REPORT_OK")


if __name__ == "__main__":
    main(sys.argv[1])
