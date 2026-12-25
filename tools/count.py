"""Looks into the saved subtitles of the test video (see make-test-video.sh)."""
import difflib
import json
import re
import sys

raw = sys.stdin.read().strip()
data = json.loads(raw) if raw else {"done": [], "cues": []}
what = sys.argv[1]
if what == "done":
    print(len(data["done"]))
elif what == "lines":
    print(sum(c["l"] != "~" for c in data["cues"]))
elif what == "scene":  # the second video: everything in English, sounds named, words where the voice is
    cues = data["cues"]
    for c in cues:
        print(f"  {c['s'] / 1000:6.2f}-{c['e'] / 1000:6.2f} {c['l']:5} {c['t']}")
    words = [c for c in cues if c["l"] != "~"]
    sounds = [c for c in cues if c["l"] == "~"]
    first = min((c["s"] for c in words), default=0) / 1000
    japanese = " ".join(c["t"] for c in words if c["s"] < 9000 or c["s"] > 31000).lower()
    checks = {
        "only English letters": all(ord(ch) < 0x250 or 0x2000 <= ord(ch) < 0x2100 for c in cues for ch in c["t"]),
        "Japanese translated": any(w in japanese for w in ("school", "lunch", "bread", "bento")),
        "English kept": "fellow americans" in " ".join(c["t"] for c in words).lower().replace(",", ""),
        "starts with the voice": abs(first - 2.53) < 0.3,
        "hiss left out": not any(11 <= c["s"] / 1000 <= 16 for c in cues),
        "laugh written as it sounds": any("haha" in c["t"].lower() and 41.5 <= c["s"] / 1000 <= 44.5 for c in cues),
        "dog left out": not any(c["s"] / 1000 >= 48 for c in cues),
        "no [captions]": not any("[" in c["t"] for c in cues),
    }
    for k, v in checks.items():
        print(f"  {k}: {'OK' if v else 'NO'}")
    print("scene:", "OK" if all(checks.values()) else "NOT OK")
elif what == "between":  # lines inside and outside of a part, in seconds
    a, b = (float(x) * 1000 for x in sys.argv[2:4])
    inside = sum(a <= (c["s"] + c["e"]) / 2 <= b and c["l"] != "~" for c in data["cues"])
    print(inside, sum(c["l"] != "~" for c in data["cues"]) - inside)
else:
    cues = [c for c in data["cues"] if c["l"] != "~"]
    # where JFK speaks: (name, start, end) in seconds
    spoken = [("normal", 2, 13), ("very quiet", 25, 36), ("over the piece border", 54, 65), ("short clip", 85, 86.8),
              ("over a hum", 100, 111), ("half volume", 130, 141)]
    said = "and so my fellow americans ask not what your country can do for you ask what you can do for your country".split()
    ok = True
    for name, a, b in spoken:
        text = " ".join(c["t"] for c in cues if a - 1 <= (c["s"] + c["e"]) / 2000 <= b + 1)
        heard = re.sub(r"[^a-z ]", "", text.lower()).split()
        expected = ["ask", "not"] if name == "short clip" else said
        same = sum(m.size for m in difflib.SequenceMatcher(None, expected, heard, autojunk=False).get_matching_blocks())
        # one word misheard by the smallest model is not a missing subtitle
        good = same >= len(expected) - (1 if len(expected) > 2 else 0) and len(heard) <= len(expected) + 1
        ok = ok and good
        print(f"  {name:22} {'OK  ' if good else 'MISS'} {same}/{len(expected)} words right: {text}")
    stray = [c["t"] for c in cues if not any(a - 1.5 <= (c["s"] + c["e"]) / 2000 <= b + 1.5 for _, a, b in spoken)]
    print("  made-up lines in silence:", stray or "none")
    print("speech covered:", "OK" if ok else "NOT COMPLETE")
