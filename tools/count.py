"""Looks into the saved subtitles of the test video (see make-test-video.sh)."""
import json
import sys

raw = sys.stdin.read().strip()
data = json.loads(raw) if raw else {"done": [], "cues": []}
what = sys.argv[1]
if what == "done":
    print(len(data["done"]))
elif what == "lines":
    print(len(data["cues"]))
else:
    cues = data["cues"]
    # where JFK speaks: (name, start, end) in seconds
    spoken = [("normal", 2, 13), ("very quiet", 25, 36), ("over the piece border", 54, 65), ("short clip", 85, 86.8),
              ("over a hum", 100, 111), ("half volume", 130, 141)]
    ok = True
    for name, a, b in spoken:
        text = " ".join(c["t"] for c in cues if a - 1 <= (c["s"] + c["e"]) / 2000 <= b + 1)
        low = text.lower()
        good = "ask" in low and "not" in low if name == "short clip" else all(
            w in low for w in ("fellow", "americans", "ask not", "do for you", "for your country")) and low.count("ask") == 2
        ok = ok and good
        print(f"  {name:22} {'OK  ' if good else 'MISS'} {text}")
    stray = [c["t"] for c in cues if not any(a - 1.5 <= (c["s"] + c["e"]) / 2000 <= b + 1.5 for _, a, b in spoken)]
    print("  made-up lines in silence:", stray or "none")
    print("speech covered:", "OK" if ok else "NOT COMPLETE")
