#!/usr/bin/env python3
"""
Arin film studio renderer. Runs inside Arin's built-in Linux, in /root/movie.

Reads project.json (the production bible your model wrote) and renders it shot by shot:
  1. a photoreal still per shot (Pollinations, free, keyless), with the characters' fixed look
     descriptions written into every prompt for continuity;
  2. the spoken line per shot (Pollinations TTS, free, keyless), one fixed voice per character;
  3. optional real motion: image-to-video on a Hugging Face ZeroGPU Space (Wan 2.2), using the
     person's own free HF quota. When the quota runs out the shot falls back to a camera move
     over the still, and is marked so "Add motion" can upgrade it later;
  4. quality checks on every asset, scene-level resume, subtitles, and the final ffmpeg assembly.

Everything is resumable: finished shots are kept in state.json and never redone unless asked.
Nothing here ever calls a paid endpoint.
"""
import hashlib
import json
import os
import random
import re
import subprocess
import sys
import threading
import time
import urllib.parse

D = os.environ.get("ARIN_MOVIE_DIR", "/root/movie")
os.chdir(D)

HF_TOKEN = os.environ.get("ARIN_HF_TOKEN", "").strip()
# Several Hugging Face tokens (owner's request, 2026-12-06): when one's free GPU time is used up or it has expired, the
# next is used; when all are used up, talking goes offline on the phone (Wav2Lip) and voices offline too (Piper).
TOKENS = []
for _t in (os.environ.get("ARIN_HF_TOKENS", "") + "\n" + HF_TOKEN).splitlines():
    if _t.strip() and _t.strip() not in TOKENS:
        TOKENS.append(_t.strip())
HF_TOKEN = TOKENS[0] if TOKENS else ""
# "perchance": every picture comes from Perchance (made by Arin before this runs) — no other picture source is used.
PICTURES = os.environ.get("ARIN_PICTURES", "").strip()
MODELS = "/root/movie-models"
# Kaggle's free GPUs make the moving and speaking shots (owner's request, 2026-12-06), with the owner's own key.
# Several Kaggle accounts (owner's request): when one's weekly GPU time is used up or its token stops working, the next.
KAGGLE_ACCOUNTS = []
try:
    for _a in json.loads(os.environ.get("ARIN_KAGGLE_ACCOUNTS", "") or "[]"):
        if _a.get("user") and _a.get("key"):
            KAGGLE_ACCOUNTS.append((_a["user"].strip(), _a["key"].strip()))
except Exception:
    pass
if os.environ.get("ARIN_KAGGLE_USER", "").strip() and os.environ.get("ARIN_KAGGLE_KEY", "").strip():
    _one = (os.environ["ARIN_KAGGLE_USER"].strip(), os.environ["ARIN_KAGGLE_KEY"].strip())
    if _one not in KAGGLE_ACCOUNTS:
        KAGGLE_ACCOUNTS.insert(0, _one)
KAGGLE_USER, KAGGLE_KEY = KAGGLE_ACCOUNTS[0] if KAGGLE_ACCOUNTS else ("", "")
KAGGLE = bool(KAGGLE_ACCOUNTS) and os.environ.get("ARIN_KAGGLE", "0") == "1"
KAGGLE_JOB = os.path.join(os.path.dirname(os.path.abspath(__file__)), "kaggle_job.py")
TALK_OFFLINE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "talk_offline.py")
SPACE = os.environ.get("ARIN_SPACE", "").strip()
SPACE_API = os.environ.get("ARIN_SPACE_API", "generate_video").strip()
SUBS = os.environ.get("ARIN_SUBS", "1") == "1"
# Characters speak their lines: picture + voice -> lip-synced talking clip on a Hugging Face Space (owner's request,
# 2026-12-06). Any Space with a picture + voice endpoint works; Arin finds the endpoint by itself.
TALK = os.environ.get("ARIN_TALK", "1") == "1"
TALK_SPACE = os.environ.get("ARIN_TALK_SPACE", "").strip()
MODE = os.environ.get("ARIN_MODE", "render")   # render = finish/resume; motion = upgrade still shots

# "9:16" makes a vertical film for phones (Shorts/Reels), "16:9" a wide one (owner's request, 2026-12-06).
FORMAT = os.environ.get("ARIN_FORMAT", "16:9").strip()
W, H, FPS = (720, 1280, 25) if FORMAT == "9:16" else (1280, 720, 25)
W2, H2 = W * 3 // 2, H * 3 // 2   # working size for camera moves
MAX_IMAGE_TRIES = 3
MAX_MOTION_TRIES = 2
QUOTA_COOLDOWN = 6 * 3600   # free ZeroGPU quota resets 24h after first use; re-check after 6h

PHOTOREAL = ("photorealistic live-action film still, real human actors, natural skin texture and pores, "
             "realistic eyes, teeth and hands, shot on 35mm cinema camera, cinematic lighting, film grain")
NEGATIVE = ("cartoon, anime, illustration, painting, drawing, 3d render, cgi, video game, doll, toy, "
            "plastic skin, deformed, extra fingers, extra limbs, distorted face, blurry, text, watermark, logo, "
            "static, frozen, low quality")

LOG = open("render.log", "a")


_SAY_LOCK = threading.Lock()


def say(msg):
    with _SAY_LOCK, open("progress", "a") as f:
        f.write(msg + "\n")


def log(msg):
    with _SAY_LOCK:
        _log(msg)


def _log(msg):
    LOG.write(time.strftime("%H:%M:%S ") + msg + "\n")
    LOG.flush()


def run(args, timeout=900):
    try:
        return subprocess.run(args, stdout=LOG, stderr=LOG, timeout=timeout).returncode == 0
    except Exception as e:  # timeout or missing tool
        log(f"run failed: {args[0]}: {e}")
        return False


def out(args, timeout=900):
    try:
        return subprocess.run(args, capture_output=True, text=True, timeout=timeout).stdout
    except Exception as e:
        log(f"out failed: {args[0]}: {e}")
        return ""


def load(path, default):
    try:
        with open(path) as f:
            return json.load(f)
    except Exception:
        return default


def save(path, data):
    tmp = path + ".tmp"
    with open(tmp, "w") as f:
        json.dump(data, f, indent=1)
    os.replace(tmp, path)


def backoff(attempt):
    time.sleep(min(60, 2 ** attempt) + random.uniform(0, 1.5))


# ---------- media checks (quality control) ----------

def probe(path):
    """(duration, has_video, has_audio, width) or None if the file isn't playable media."""
    if not os.path.exists(path) or os.path.getsize(path) < 1000:
        return None
    raw = out(["ffprobe", "-v", "error", "-show_entries", "format=duration:stream=codec_type,width",
               "-of", "json", path], 60)
    try:
        j = json.loads(raw)
    except Exception:
        return None
    streams = j.get("streams", [])
    vids = [s for s in streams if s.get("codec_type") == "video"]
    dur = float(j.get("format", {}).get("duration") or 0)
    return dur, bool(vids), any(s.get("codec_type") == "audio" for s in streams), (vids[0].get("width") if vids else 0) or 0


def mean_luma(path):
    """Average brightness 0-255 of the image (signalstats prints to stderr)."""
    try:
        r = subprocess.run(["ffmpeg", "-v", "info", "-i", path, "-vf",
                            "scale=160:-1,signalstats,metadata=print:key=lavfi.signalstats.YAVG",
                            "-frames:v", "1", "-f", "null", "-"], capture_output=True, text=True, timeout=60)
        m = re.search(r"YAVG=([\d.]+)", r.stderr)
        return float(m.group(1)) if m else None
    except Exception:
        return None


def image_ok(path):
    p = probe(path)
    if not p or not p[1] or p[3] < 256 or os.path.getsize(path) < 15000:
        return False, "not a usable image"
    y = mean_luma(path)
    if y is not None and y < 12:
        return False, "almost black"
    return True, ""


# ---------- production bible helpers ----------

PROJECT, CHARS, SHOTS, STYLE = None, {}, [], ""


def reload_project():
    """Re-read the plan. The person can steer the film while it renders; changes apply to unfilmed shots."""
    global PROJECT, CHARS, SHOTS, STYLE
    p = load("project.json", None)
    if p and p.get("shots"):
        PROJECT, CHARS, SHOTS, STYLE = p, {c["id"]: c for c in p.get("characters", [])}, p["shots"], p.get("style", "")


reload_project()
if not PROJECT:
    say("FAILED")
    sys.exit(1)


def shot_prompt(s):
    pos = s.get("positions") or {}
    looks = [f'{CHARS[c]["name"]}' + (f' (on the {pos[c]})' if pos.get(c) else "") + f': {CHARS[c]["look"]}'
             for c in s.get("characters", []) if c in CHARS]
    if len(looks) > 1:
        looks.append(f"all {len(looks)} of them fully in the frame")
    parts = [s.get("shot", ""), s.get("action", "")]
    if looks:
        parts.append("Characters (keep exactly): " + "; ".join(looks))
    if s.get("location"):
        parts.append("Location: " + s["location"])
    if STYLE:
        parts.append("Look: " + STYLE)
    parts.append(PHOTOREAL)
    return ". ".join(p.strip() for p in parts if p and p.strip())[:1800]


def motion_prompt(s):
    return ". ".join(x for x in [s.get("action", ""), "Camera: " + s.get("camera", "slow push in"),
                                 "realistic natural human motion, physically plausible", PHOTOREAL] if x)[:900]


def shot_seed(i, s):
    # A stable seed per lead character keeps faces from drifting as much between shots.
    lead = (s.get("characters") or ["scene"])[0]
    return (sum(ord(ch) for ch in lead) * 131 + i) % 2_000_000


def voice_for(s):
    sp = s.get("speaker", "narrator")
    if sp in CHARS and CHARS[sp].get("voice"):
        return CHARS[sp]["voice"]
    return PROJECT.get("narrator_voice", "onyx")


# ---------- free providers ----------

def fit_frame(path):
    """A picture of another shape becomes the film's shape without cutting anyone off: the whole picture in the
    middle, a soft blurred copy of it filling the rest."""
    try:
        w, h = [int(x) for x in out(["ffprobe", "-v", "error", "-select_streams", "v:0", "-show_entries",
                                     "stream=width,height", "-of", "csv=p=0:s=x", path], 60).strip().split("x")[:2]]
    except Exception:
        return
    if not h or abs((w / h) / (W / H) - 1) < 0.15:
        return
    vf = (f"[0:v]split[a][b];[a]scale={W2}:{H2}:force_original_aspect_ratio=increase,crop={W2}:{H2},boxblur=30:3[bg];"
          f"[b]scale={W2}:{H2}:force_original_aspect_ratio=decrease[fg];[bg][fg]overlay=(W-w)/2:(H-h)/2")
    if run(["ffmpeg", "-y", "-i", path, "-filter_complex", vf, "-q:v", "2", path + ".fit.jpg"], 120):
        os.replace(path + ".fit.jpg", path)


def get_image(i, s):
    path = f"s{i}.jpg"
    if os.path.exists(path) and image_ok(path)[0]:
        fit_frame(path)
        return True
    if PICTURES == "perchance":
        return False   # Perchance only: Arin makes this picture again on Resume
    if PICTURES == "kaggle" and os.path.exists(f"s{i}.raw.mp4"):
        # Kaggle made this shot from its description: its first frame is the picture.
        if run(["ffmpeg", "-y", "-i", f"s{i}.raw.mp4", "-frames:v", "1", "-q:v", "2", path], 60) and image_ok(path)[0]:
            return True
    prompt = urllib.parse.quote(shot_prompt(s))
    for attempt in range(MAX_IMAGE_TRIES):
        seed = shot_seed(i, s) + attempt * 7919
        url = (f"https://image.pollinations.ai/prompt/{prompt}?width={W}&height={H}"
               f"&nologo=true&model=flux&seed={seed}")
        run(["curl", "-sL", "--max-time", "180", "-A", "Arin", "-e", "https://arin.app", url, "-o", path], 200)
        ok, why = image_ok(path)
        if ok:
            return True
        log(f"shot {i}: image rejected ({why}), attempt {attempt + 1}")
        backoff(attempt)
    return False


VOICE_BY = {}   # shot -> who made its voice (shown in the log)


def get_voice(i, s):
    path = f"s{i}.mp3"
    line = (s.get("line") or "").strip()
    if os.path.exists(path) and (probe(path) or (0,))[0] > 0.3:
        return True
    if line:
        q = urllib.parse.quote(line[:900])
        url = f"https://text.pollinations.ai/{q}?model=openai-audio&voice={voice_for(s)}"
        for attempt in range(2):
            run(["curl", "-sL", "--max-time", "120", "-A", "Arin", "-e", "https://arin.app", url, "-o", path], 140)
            p = probe(path)
            if p and p[2] and p[0] > 0.3:
                VOICE_BY[i] = "Pollinations (online voice)"
                return True
            log(f"shot {i}: voice failed, attempt {attempt + 1}")
            backoff(attempt)
        # The free online voice didn't come: the same line, spoken offline on the phone (Piper).
        if line and piper_voice(i, s, line):
            VOICE_BY[i] = "Piper (offline voice on the phone)"
            return True
    # No line, or TTS unavailable: room-tone silence so the shot still has its planned length.
    secs = str(max(2.5, float(s.get("seconds") or 4)))
    return run(["ffmpeg", "-y", "-f", "lavfi", "-i", "anullsrc=r=44100:cl=mono", "-t", secs,
                "-c:a", "libmp3lame", path], 60)


class Quota(Exception):
    pass


class BadToken(Exception):
    pass


# ---------- the Hugging Face token pool ----------

def token_key(t):
    return hashlib.sha1(t.encode()).hexdigest()[:12]


def live_token():
    """The first token whose free GPU time isn't used up (and that hasn't expired), or None."""
    st = load("tokens.json", {})
    for t in TOKENS:
        if time.time() >= st.get(token_key(t), 0):
            return t
    return None


def rest_token(t, secs=None):
    st = load("tokens.json", {})
    st[token_key(t)] = time.time() + (secs or QUOTA_COOLDOWN)
    save("tokens.json", st)


def check_auth(text):
    low = (text or "").lower()
    if "401" in low or "unauthorized" in low or "invalid credentials" in low or "invalid token" in low or "expired" in low:
        raise BadToken(text[:200])


# ---------- offline on the phone: voices (Piper) and talking (Wav2Lip) ----------

PIPER_VOICES = {   # the planner's voice names -> free offline Piper voices
    "alloy": "en/en_US/lessac/medium/en_US-lessac-medium",
    "nova": "en/en_US/amy/medium/en_US-amy-medium",
    "shimmer": "en/en_US/kristin/medium/en_US-kristin-medium",
    "echo": "en/en_US/ryan/medium/en_US-ryan-medium",
    "onyx": "en/en_US/joe/medium/en_US-joe-medium",
    "fable": "en/en_GB/alan/medium/en_GB-alan-medium",
}
HF_FILES = "https://huggingface.co/{repo}/resolve/main/{path}"
_offline = {}


def fetch(url, dest, timeout=900):
    if os.path.exists(dest) and os.path.getsize(dest) > 1000:
        return True
    os.makedirs(os.path.dirname(dest), exist_ok=True)
    ok = run(["curl", "-sL", "--max-time", str(timeout), "-o", dest + ".part", url], timeout + 30)
    if ok and os.path.exists(dest + ".part") and os.path.getsize(dest + ".part") > 1000:
        os.replace(dest + ".part", dest)
        return True
    return False


def offline_kit():
    """Installs the offline tools once (about 400 MB). True when they work."""
    if "kit" in _offline:
        return _offline["kit"]
    ok = run(["python3", "-c", "import onnxruntime, cv2, piper"], 120)
    if not ok:
        say("Getting the offline voice and talking tools (one time, a few minutes)…")
        if not run(["python3", "-m", "pip", "--version"], 60):
            run(["sh", "-c", "apt-get update >/dev/null 2>&1; apt-get install -y python3-pip >/dev/null 2>&1"], 1800)
        ok = run(["python3", "-m", "pip", "install", "--break-system-packages", "-q", "onnxruntime", "opencv-python-headless",
                  "piper-tts"], 2400) \
            and run(["python3", "-c", "import onnxruntime, cv2, piper"], 120)
    if ok:
        ok = fetch(HF_FILES.format(repo="bluefoxcreation/Wav2lip-Onnx", path="wav2lip_gan.onnx"), f"{MODELS}/wav2lip_gan.onnx") \
            and fetch(HF_FILES.format(repo="opencv/face_detection_yunet", path="face_detection_yunet_2023mar.onnx"), f"{MODELS}/yunet.onnx")
        # A sharp mouth (GFPGAN redraws the face after lip-sync); without it the lip-sync still works.
        fetch(HF_FILES.format(repo="facefusion/models-3.0.0", path="gfpgan_1.4.onnx"), f"{MODELS}/gfpgan_1.4.onnx", 1800)
    if not ok:
        log("offline tools could not be set up")
    _offline["kit"] = ok
    return ok


def piper_voice(i, s, line):
    if not offline_kit():
        return False
    name = PIPER_VOICES.get(voice_for(s), PIPER_VOICES["alloy"])
    model = f"{MODELS}/{name.split('/')[-1]}.onnx"
    if not (fetch(HF_FILES.format(repo="rhasspy/piper-voices", path=name + ".onnx"), model)
            and fetch(HF_FILES.format(repo="rhasspy/piper-voices", path=name + ".onnx.json"), model + ".json")):
        return False
    try:
        subprocess.run(["python3", "-m", "piper", "-m", model, "-f", f"s{i}.wav"], input=line[:900].encode(),
                       capture_output=True, timeout=600)
    except Exception as e:
        log(f"shot {i}: offline voice failed: {e}")
        return False
    ok = run(["ffmpeg", "-y", "-i", f"s{i}.wav", "-c:a", "libmp3lame", "-ar", "44100", f"s{i}.mp3"], 120)
    p = probe(f"s{i}.mp3")
    return bool(ok and p and p[2] and p[0] > 0.3)


def offline_talk(i, source=None, where="center"):
    """Wav2Lip on the phone's CPU: the picture (or moving shot) speaks the voice. True with s{i}.talk.mp4."""
    if not offline_kit():
        return False
    ok = run(["python3", TALK_OFFLINE, MODELS, source or f"s{i}.jpg", f"s{i}.mp3", f"s{i}.talk.mp4", where], 3600)
    p = probe(f"s{i}.talk.mp4")
    return bool(ok and p and p[1] and p[0] > 0.5)


def space_base(space=None):
    # owner/name -> owner-name.hf.space
    return "https://" + re.sub(r"[^a-z0-9-]", "-", (space or SPACE).lower().replace("/", "-")) + ".hf.space"


def gpu_available():
    return bool(SPACE) and live_token() is not None


def mark_quota():
    save("gpu.json", {"quota_until": time.time() + QUOTA_COOLDOWN})


def get_motion(i, s, token):
    """Image-to-video on the Hugging Face Space. Returns True with s{i}.raw.mp4 on success."""
    base = space_base()
    auth = ["-H", f"Authorization: Bearer {token}"]
    up = out(["curl", "-s", "--max-time", "120"] + auth + ["-F", f"files=@s{i}.jpg", f"{base}/gradio_api/upload"], 150)
    try:
        remote = json.loads(up)[0]
    except Exception:
        raise RuntimeError(f"upload failed: {up[:200]}")
    payload = {"data": [
        {"path": remote, "meta": {"_type": "gradio.FileData"}},
        motion_prompt(s), 4, NEGATIVE, 5, 1, 1, shot_seed(i, s), False,
    ]}
    with open("payload.json", "w") as f:
        json.dump(payload, f)
    started = out(["curl", "-s", "--max-time", "60", "-X", "POST"] + auth +
                  ["-H", "Content-Type: application/json", "-d", "@payload.json",
                   f"{base}/gradio_api/call/{SPACE_API}"], 90)
    try:
        event_id = json.loads(started)["event_id"]
    except Exception:
        check_auth(started)
        raise RuntimeError(f"submit failed: {started[:200]}")
    say(f"Shot {i + 1}: waiting for free GPU…")
    stream = out(["curl", "-sN", "--max-time", "1500"] + auth +
                 [f"{base}/gradio_api/call/{SPACE_API}/{event_id}"], 1600)
    event, data = None, None
    for line in stream.splitlines():
        if line.startswith("event:"):
            event = line[6:].strip()
        elif line.startswith("data:") and event in ("complete", "error"):
            data = line[5:].strip()
            break
    if event != "complete":
        msg = (data or stream[-300:] or "no response").lower()
        if "quota" in msg or "exceeded" in msg or "gpu limit" in msg or "zerogpu" in msg:
            raise Quota(msg[:200])
        raise RuntimeError(f"space error: {msg[:200]}")
    result = json.loads(data)[0]
    video = result.get("video", result) if isinstance(result, dict) else None
    url = (video or {}).get("url") or f"{base}/gradio_api/file={(video or {}).get('path', '')}"
    run(["curl", "-sL", "--max-time", "300"] + auth + [url, "-o", f"s{i}.raw.mp4"], 320)
    p = probe(f"s{i}.raw.mp4")
    if not p or not p[1] or p[0] < 1:
        raise RuntimeError("downloaded clip is not valid video")
    return True


def talk_available():
    return bool(TALK and TALK_SPACE) and live_token() is not None


def talk_endpoint(base, auth):
    """The Space's endpoint that takes a picture and a voice (found once from its API description, then remembered)."""
    cached = load("talk_api.json", {})
    if cached.get("space") == TALK_SPACE and cached.get("name"):
        return cached["name"], cached["params"], cached.get("prefix", "/gradio_api")
    info, prefix, raw = None, "", ""
    # Gradio 5+ answers under /gradio_api, Gradio 4 at the root.
    for prefix in ("/gradio_api", ""):
        raw = out(["curl", "-s", "--max-time", "60"] + auth + [f"{base}{prefix}/info"], 90)
        try:
            info = json.loads(raw)
            if "named_endpoints" in info:
                break
        except Exception:
            pass
        info = None
    if info is None:
        check_auth(raw)
        raise RuntimeError(f"no API description: {raw[:200]}")
    best = None
    for name, ep in (info.get("named_endpoints") or {}).items():
        params = ep.get("parameters") or []
        comps = [(p.get("component") or "").lower() for p in params]
        if "image" in comps and "audio" in comps:
            score = 1 + (2 if re.search(r"generat|predict|infer|run|test|animat|talk|lip", name) else 0)
            if best is None or score > best[0]:
                best = (score, name, params)
    if not best:
        raise RuntimeError("this Space has no picture + voice endpoint")
    save("talk_api.json", {"space": TALK_SPACE, "name": best[1], "params": best[2], "prefix": prefix})
    return best[1], best[2], prefix


def get_talk(i, s, token):
    """The shot's character speaks its line: s{i}.talk.mp4 (lip-synced to s{i}.mp3). Raises Quota/BadToken/RuntimeError."""
    base = space_base(TALK_SPACE)
    auth = ["-H", f"Authorization: Bearer {token}"] if token else []
    name, params, prefix = talk_endpoint(base, auth)
    # The voice as plain WAV: every talking model reads that.
    run(["ffmpeg", "-y", "-i", f"s{i}.mp3", "-ar", "16000", "-ac", "1", f"s{i}.talk.wav"], 60)
    up = out(["curl", "-s", "--max-time", "180"] + auth +
             ["-F", f"files=@s{i}.jpg", "-F", f"files=@s{i}.talk.wav", f"{base}{prefix}/upload"], 200)
    try:
        img_remote, audio_remote = json.loads(up)[:2]
    except Exception:
        raise RuntimeError(f"upload failed: {up[:200]}")
    data = []
    for p in params:
        comp = (p.get("component") or "").lower()
        kind = json.dumps(p.get("type") or {})
        if comp == "image":
            data.append({"path": img_remote, "meta": {"_type": "gradio.FileData"}})
        elif comp == "audio":
            data.append({"path": audio_remote, "meta": {"_type": "gradio.FileData"}})
        elif '"full"' in kind:
            data.append("full")    # the whole picture talks, not just a cropped face
        elif p.get("parameter_has_default"):
            data.append(p.get("parameter_default"))
        else:
            data.append(None)
    with open("talk_payload.json", "w") as f:
        json.dump({"data": data}, f)
    api = name.lstrip("/")
    started = out(["curl", "-s", "--max-time", "60", "-X", "POST"] + auth +
                  ["-H", "Content-Type: application/json", "-d", "@talk_payload.json",
                   f"{base}{prefix}/call/{api}"], 90)
    try:
        event_id = json.loads(started)["event_id"]
    except Exception:
        check_auth(started)
        raise RuntimeError(f"submit failed: {started[:200]}")
    stream = out(["curl", "-sN", "--max-time", "1500"] + auth + [f"{base}{prefix}/call/{api}/{event_id}"], 1600)
    event, result = None, None
    for line in stream.splitlines():
        if line.startswith("event:"):
            event = line[6:].strip()
        elif line.startswith("data:") and event in ("complete", "error"):
            result = line[5:].strip()
            break
    if event != "complete":
        msg = (result or stream[-300:] or "no response").lower()
        if "quota" in msg or "exceeded" in msg or "gpu limit" in msg or "zerogpu" in msg:
            raise Quota(msg[:200])
        raise RuntimeError(f"space error: {msg[:200]}")

    def find_video(x):
        if isinstance(x, dict):
            if isinstance(x.get("video"), dict):
                return find_video(x["video"])
            p = x.get("url") or x.get("path") or ""
            if re.search(r"\.(mp4|webm|mov)(\?|$)", p):
                return x.get("url") or f"{base}{prefix}/file={x.get('path')}"
            for v in x.values():
                r = find_video(v)
                if r:
                    return r
        if isinstance(x, list):
            for v in x:
                r = find_video(v)
                if r:
                    return r
        return None

    url = find_video(json.loads(result))
    if not url:
        raise RuntimeError("the Space gave no video")
    run(["curl", "-sL", "--max-time", "300"] + auth + [url, "-o", f"s{i}.talk.mp4"], 320)
    p = probe(f"s{i}.talk.mp4")
    if not p or not p[1] or p[0] < 0.5:
        raise RuntimeError("downloaded talking clip is not valid video")
    return True


# ---------- per-shot clip assembly ----------

CAMERA_MOVES = {
    "push": "z='min(zoom+0.0012,1.18)':x='iw/2-(iw/zoom/2)':y='ih/2-(ih/zoom/2)'",
    "pull": "z='if(eq(on,0),1.18,max(zoom-0.0012,1.0))':x='iw/2-(iw/zoom/2)':y='ih/2-(ih/zoom/2)'",
    "left": "z=1.12:x='max(0,(iw-iw/zoom)*(1-on/{f}))':y='ih/2-(ih/zoom/2)'",
    "right": "z=1.12:x='(iw-iw/zoom)*on/{f}':y='ih/2-(ih/zoom/2)'",
    "up": "z=1.12:x='iw/2-(iw/zoom/2)':y='max(0,(ih-ih/zoom)*(1-on/{f}))'",
}


def move_for(s):
    cam = (s.get("camera") or "").lower()
    if any(k in cam for k in ("pull", "dolly out", "zoom out", "reveal")):
        return "pull"
    if "left" in cam:
        return "left"
    if any(k in cam for k in ("right", "track", "pan")):
        return "right"
    if any(k in cam for k in ("tilt", "crane", "rise", "boom")):
        return "up"
    return "push"


def build_clip(i, s, motion, src=None):
    audio = probe(f"s{i}.mp3")
    dur = max(2.5, audio[0] + 0.4 if audio else float(s.get("seconds") or 4))
    clip = f"s{i}.mp4"
    common = ["-t", f"{dur:.2f}", "-r", str(FPS), "-c:v", "libx264", "-preset", "veryfast", "-crf", "21",
              "-pix_fmt", "yuv420p", "-c:a", "aac", "-ar", "44100", "-ac", "2", clip]
    if motion or src:
        clip_in = src or f"s{i}.raw.mp4"
        raw = probe(clip_in)[0]
        # A talking clip keeps its own speed (its lips match the voice); real motion may be slowed a little.
        slow = 1.0 if src else min(max(dur / raw, 1.0), 1.6)   # never stretch more than 1.6x (avoids mushy motion)
        vf = (f"[0:v]scale={W}:{H}:force_original_aspect_ratio=increase,crop={W}:{H},fps={FPS},"
              f"setpts={slow:.3f}*PTS,tpad=stop_mode=clone:stop_duration={dur:.2f},format=yuv420p[v]")
        ok = run(["ffmpeg", "-y", "-i", clip_in, "-i", f"s{i}.mp3", "-filter_complex", vf,
                  "-map", "[v]", "-map", "1:a", "-af", "apad"] + common)
    else:
        frames = int(dur * FPS) + 1
        zp = CAMERA_MOVES[move_for(s)].replace("{f}", str(frames))
        vf = (f"[0:v]scale={W2}:{H2}:force_original_aspect_ratio=increase,crop={W2}:{H2},"
              f"zoompan={zp}:d={frames}:s={W}x{H}:fps={FPS},format=yuv420p[v]")
        ok = run(["ffmpeg", "-y", "-loop", "1", "-i", f"s{i}.jpg", "-i", f"s{i}.mp3", "-filter_complex", vf,
                  "-map", "[v]", "-map", "1:a", "-af", "apad"] + common)
    p = probe(clip)
    return ok and p and p[1] and p[2] and p[0] > 1.5


# ---------- Kaggle: the moving (and speaking) shots on free GPUs ----------

# Each Kaggle account works in its own thread: its name, key and last error are kept per thread.
_KT = threading.local()


# With many accounts (owner: "as many as he wants"), only a few Kaggle tools run at once on the phone: each is a
# whole Python program, and dozens together would run the phone out of memory.
_KSEM = threading.Semaphore(4)
_KFOLLOW = threading.Semaphore(8)   # live progress readers (each stays open for the whole run)


def _kuser():
    return getattr(_KT, "user", KAGGLE_USER)


def _kkey():
    return getattr(_KT, "key", KAGGLE_KEY)


def _kerr():
    return getattr(_KT, "err", "")


def _khome():
    # A home of its own per account, so one account's saved token is never read for another.
    h = os.path.join("/root/.kaggle-accounts", re.sub(r"[^A-Za-z0-9_-]", "_", _kuser()) or "default")
    os.makedirs(os.path.join(h, ".kaggle"), exist_ok=True)
    return h


def kaggle_env():
    # A new Kaggle API token, or an older username + 32-character key: both work.
    home = _khome()
    base = dict(os.environ, HOME=home, KAGGLE_CONFIG_DIR=os.path.join(home, ".kaggle"))
    if re.fullmatch(r"[0-9a-f]{32}", _kkey()):
        return dict(base, KAGGLE_USERNAME=_kuser(), KAGGLE_KEY=_kkey())
    return dict(base, KAGGLE_API_TOKEN=_kkey())


def kaggle_whoami():
    """The account's real Kaggle username (from its token): the name typed in Arin may be the display name."""
    code = ("from kaggle.api.kaggle_api_extended import KaggleApi\n"
            "a = KaggleApi(); a.authenticate(); print('USER=' + str(a.get_config_value('username')))")
    try:
        with _KSEM:
            r = subprocess.run(["python3", "-c", code], capture_output=True, text=True, timeout=120, env=kaggle_env())
        m = re.search(r"USER=(\S+)", r.stdout)
        if m and m.group(1) not in ("None", ""):
            return m.group(1)
        log("kaggle whoami: " + (r.stdout + r.stderr)[-300:].replace("\n", " | "))
    except Exception as e:
        log(f"kaggle whoami failed: {e}")
    return None


def kaggle(args, timeout=600):
    env = kaggle_env()
    # The token as a file too (the tool's other way to read it), in this account's own home.
    if not re.fullmatch(r"[0-9a-f]{32}", _kkey()):
        tok = os.path.join(env["KAGGLE_CONFIG_DIR"], "access_token")
        with open(tok, "w") as f:
            f.write(_kkey())
        os.chmod(tok, 0o600)
    try:
        with _KSEM:
            r = subprocess.run(["python3", "-m", "kaggle"] + args, capture_output=True, text=True, timeout=timeout, env=env)
        text = (r.stdout + r.stderr)
        log(f"kaggle ({_kuser()}) " + " ".join(args[:2]) + ": " + text[-400:].replace("\n", " | "))
        if r.returncode != 0:
            # The first line that says what went wrong (not Kaggle's long sign-in help).
            lines = [l.strip() for l in text.splitlines() if l.strip()]
            # The last matching line: for a Python crash that's the error itself, not a line of its trace.
            _KT.err = next((l for l in reversed(lines) if re.search(r"error|denied|invalid|forbidden|quota|40\d|not found", l, re.I)),
                           lines[-1] if lines else "")
        return r.returncode == 0, text
    except Exception as e:
        log(f"kaggle failed: {e}")
        return False, str(e)


def kaggle_gpu_left():
    """This account's free GPU time left this week, in hours, and when it refills (None when Kaggle doesn't say)."""
    code = ("from kaggle.api.kaggle_api_extended import KaggleApi\n"
            "a = KaggleApi(); a.authenticate(); r = a.quota_view(); q = r.gpu_quota\n"
            "left = (q.total_time_allowed - q.time_used - (q.time_reserved or q.time_used * 0)).total_seconds() / 3600\n"
            "print('LEFT=%.2f' % left); print('REFILL=' + str(r.quota_refresh_time))")
    try:
        with _KSEM:
            r = subprocess.run(["python3", "-c", code], capture_output=True, text=True, timeout=120, env=kaggle_env())
        m = re.search(r"LEFT=(-?[\d.]+)", r.stdout)
        if m:
            refill = re.search(r"REFILL=(.*)", r.stdout)
            return float(m.group(1)), (refill.group(1).strip() if refill else "")
        log(f"kaggle quota ({_kuser()}): " + (r.stdout + r.stderr)[-300:].replace("\n", " | "))
    except Exception as e:
        log(f"kaggle quota failed: {e}")
    return None, ""


def kaggle_with_gpu(accounts, rested):
    """Only the accounts that still have free GPU time this week (owner's request, 2026-12-07): one that ran out
    rests until Kaggle refills it, and the others take its shots."""
    found = {}

    def one(user, key):
        _KT.user, _KT.key = user, key
        found[user] = kaggle_gpu_left()
    threads = [threading.Thread(target=one, args=a, daemon=True) for a in accounts]   # all accounts checked together
    for t in threads:
        t.start()
    for t in threads:
        t.join()
    keep = []
    for user, key in accounts:
        left, refill = found.get(user, (None, ""))
        if left is not None and left < 0.5:
            rested[user] = time.time() + 24 * 3600
            save("kaggle_accounts.json", rested)
            say(f"Kaggle account {user}: no free GPU time left this week ({max(left, 0):.1f} h)"
                + (f", refills {refill[:16]}" if refill else "") + " — the other accounts take its shots.")
            continue
        if left is not None:
            log(f"kaggle ({user}): {left:.1f} h of GPU time left this week")
        keep.append((user, key))
    return keep


def kaggle_version():
    m = re.search(r"Version:\s*(\d+)\.(\d+)", out(["python3", "-m", "pip", "show", "kaggle"], 120) or "")
    return (int(m.group(1)), int(m.group(2))) if m else None


def kaggle_ready():
    # Installed, and new enough for Kaggle's API tokens (asked of pip: the kaggle command wants a sign-in even for --version)
    v = kaggle_version()
    if v is None or v < (1, 8):
        if not run(["python3", "-m", "pip", "--version"], 60):
            run(["sh", "-c", "apt-get update >/dev/null 2>&1; apt-get install -y python3-pip >/dev/null 2>&1"], 1800)
        run(["python3", "-m", "pip", "install", "--break-system-packages", "-q", "--upgrade", "kaggle"], 1200)
        v = kaggle_version()
        log(f"kaggle tool version: {v}")
    # The kaggle tool needs "six" for uploads but doesn't always bring it (owner's log, 2026-12-06).
    if v is not None and not run(["python3", "-c", "import six"], 60):
        run(["python3", "-m", "pip", "install", "--break-system-packages", "-q", "six"], 600)
    return v is not None


def kaggle_todo(state):
    todo = []
    for i, s in enumerate(SHOTS):
        rec = state.get(str(i), {})
        if rec.get("status") in ("motion", "talk") and (probe(f"s{i}.mp4") or (0, 0))[1]:
            continue
        if os.path.exists(f"s{i}.raw.mp4"):
            continue
        todo.append(i)
    return todo


def kaggle_prepare(todo):
    """Pictures and voices for the shots going to Kaggle, made once on the phone for all accounts."""
    say(f"Kaggle: getting {len(todo)} shot(s) ready (pictures and voices)…")
    jobs = []
    for i in todo:
        s = SHOTS[i]
        get_voice(i, s)
        job = {"i": i, "prompt": motion_prompt(s) if os.path.exists(f"s{i}.jpg") else shot_prompt(s),
               "vertical": FORMAT == "9:16"}
        if os.path.exists(f"s{i}.jpg") and image_ok(f"s{i}.jpg")[0]:
            fit_frame(f"s{i}.jpg")
            job["image"] = f"s{i}.jpg"
        elif PICTURES != "kaggle":
            continue   # a picture still to come from Perchance: this shot isn't sent yet
        sp = s.get("speaker", "")
        if TALK and (s.get("line") or "").strip() and sp in CHARS and sp in (s.get("characters") or []):
            job["audio"] = f"s{i}.mp3"
            where = ((s.get("positions") or {}).get(sp) or "center").lower()
            job["where"] = "left" if "left" in where else "right" if "right" in where else "center"
        jobs.append(job)
    return jobs


# Real progress of each account's Kaggle run, read live from its log: user -> [percent, number of shots, what it's doing]
_KPROG = {}
_KPROG_LOCK = threading.Lock()
_KPROG_SAID = [-1]


def kaggle_follow(kid, env, user, stop):
    """Reads the Kaggle run's live log (its ARIN_PROGRESS lines) until the run ends."""
    while not stop.is_set():
        if not _KFOLLOW.acquire(timeout=60):
            continue   # other accounts' readers are open: wait for a free one (this run's bar fills when it's back)
        try:
            p = subprocess.Popen(["python3", "-m", "kaggle", "kernels", "logs", kid, "-f"], stdout=subprocess.PIPE,
                                 stderr=subprocess.STDOUT, text=True, errors="replace", env=env)
            for line in p.stdout:
                if stop.is_set():
                    break
                m = re.search(r"ARIN_PROGRESS (\d+) (.*)", line)
                if m:
                    with _KPROG_LOCK:
                        if user in _KPROG:
                            _KPROG[user][0] = int(m.group(1))
                            _KPROG[user][2] = m.group(2).strip()
            p.kill()
        except Exception as e:
            log(f"kaggle ({user}) live log: {e}")
        finally:
            _KFOLLOW.release()
        stop.wait(20)   # the stream ended or dropped: read it again while the run goes on


def kaggle_progress_say(user):
    """One line with the real progress of all the accounts' runs together (weighted by their shots)."""
    with _KPROG_LOCK:
        if not _KPROG:
            return
        total = sum(v[1] for v in _KPROG.values()) or 1
        pct = int(sum(v[0] * v[1] for v in _KPROG.values()) / total)
        what = (_KPROG.get(user) or [0, 0, ""])[2]
        if pct == _KPROG_SAID[0]:
            return
        _KPROG_SAID[0] = pct
    say(f"Kaggle progress: {pct}%" + (f" — {what} · {user}" if what else ""))


# Kaggle runs still going when the film was stopped (owner's request, 2026-12-07): picked up again on Resume
# instead of being sent again. user -> {"kid": …, "jobs": […]}
_KRUNS_LOCK = threading.Lock()


def kaggle_run_saved(user, rec):
    with _KRUNS_LOCK:
        runs = load("kaggle_runs.json", {})
        if rec is None:
            runs.pop(user, None)
        else:
            runs[user] = rec
        save("kaggle_runs.json", runs)


def _kaggle_account(user, key, jobs, results, resume=None):
    """One account's share of the shots, in its own thread."""
    _KT.user, _KT.key, _KT.err = user, key, ""
    try:
        # Arin already checked the token and saved the real username; only a name that can't be one is looked up.
        if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_-]*", user):
            real = kaggle_whoami()
            if real:
                _KT.user = real
        results[user] = (kaggle_run(jobs, resume), _kerr())
    except Exception as e:
        log(f"kaggle ({user}) crashed: {e}")
        results[user] = ("fail", str(e))


def kaggle_pass(state):
    """The shots are split between all the Kaggle accounts that can work, and they all film at the same time.
    An account whose weekly GPU time is used up (or whose token is refused) rests; its shots go to the others."""
    if not KAGGLE or MODE == "motion":
        return
    if not kaggle_ready():
        say("Kaggle: couldn't set up its tools — the shots are made the other ways.")
        return
    rested = load("kaggle_accounts.json", {})
    # Runs that were still going on Kaggle when the film was stopped: waited for and brought back, not sent again.
    keys = dict(KAGGLE_ACCOUNTS)
    again = [(u, keys[u], r) for u, r in load("kaggle_runs.json", {}).items()
             if u in keys and any(not os.path.exists(f"s{j['i']}.raw.mp4") for j in r.get("jobs") or [])]
    if again:
        say(f"Kaggle: picking up {len(again)} run(s) that kept going on Kaggle while the film was stopped.")
        results, threads = {}, []
        with _KPROG_LOCK:
            _KPROG.clear()
            _KPROG_SAID[0] = -1
            for u, _, r in again:
                _KPROG[u] = [0, len(r["jobs"]), ""]
        for u, k, r in again:
            t = threading.Thread(target=_kaggle_account, args=(u, k, r["jobs"], results, r), daemon=True)
            t.start()
            threads.append(t)
        for t in threads:
            t.join()
    working = kaggle_with_gpu([(u, k) for u, k in KAGGLE_ACCOUNTS if time.time() >= rested.get(u, 0)], rested)
    if not working:
        say("Kaggle: no account has free GPU time left — the shots are made the other ways.")
    jobs = kaggle_prepare(kaggle_todo(state)) if working else []
    while jobs and working:
        n = min(len(working), len(jobs))
        share = [jobs[j::n] for j in range(n)]   # an even split: shot 1 to account 1, shot 2 to account 2…
        if n > 1:
            say(f"Kaggle: splitting {len(jobs)} shot(s) between {n} accounts — they film at the same time.")
        results, threads = {}, []
        with _KPROG_LOCK:
            _KPROG.clear()
            _KPROG_SAID[0] = -1
            for (user, _), part in zip(working[:n], share):
                _KPROG[user] = [0, len(part), ""]
        for (user, key), part in zip(working[:n], share):
            say(f"Kaggle ({user}): shots " + ", ".join(str(j["i"] + 1) for j in part))
            t = threading.Thread(target=_kaggle_account, args=(user, key, part, results), daemon=True)
            t.start()
            threads.append(t)
        for t in threads:
            t.join()
        before = len(jobs)
        jobs = [j for j in jobs if not os.path.exists(f"s{j['i']}.raw.mp4")]
        still = []
        for user, key in working:
            result, err = results.get(user, ("idle", ""))
            if result in ("quota", "auth"):
                rested[user] = time.time() + (7 * 24 * 3600 if result == "auth" else 24 * 3600)
                save("kaggle_accounts.json", rested)
                say(f"Kaggle account {user}: " + ("its token was refused" if result == "auth" else "its free GPU time is used up")
                    + (f" ({err[:160]})" if err else "")
                    + (" — its shots go to the other accounts." if jobs and len(working) > 1 else "."))
            elif result != "fail":
                still.append((user, key))   # this account worked: it can take more shots
        working = kaggle_with_gpu(still, rested) if jobs else still   # one that just ran out hands its shots on
        if len(jobs) == before:
            break   # nothing came back this round: the rest of the shots are made the other ways
    # Every account tried (or resting): the rest of the shots are made the other ways.


def kaggle_run(jobs, resume=None):
    """Sends this account's shots to Kaggle in one run and brings back their moving/speaking clips.
    Returns "nothing", "ok", "more" (some shots still to do), "quota", "auth" or "fail"."""
    if not jobs:
        return "nothing"
    user = _kuser()
    tag = re.sub(r"[^A-Za-z0-9_-]", "_", user)
    kid = f"{user}/arin-movie-job"
    if resume:
        say(f"Kaggle ({user}): picking up its run for shots " + ", ".join(str(j["i"] + 1) for j in jobs) + " — not sent again.")
        return kaggle_wait(jobs, kid, user, tag)
    inp = os.path.join(D, "kaggle_in", tag)
    os.makedirs(inp, exist_ok=True)
    for f in os.listdir(inp):
        os.remove(os.path.join(inp, f))
    for job in jobs:
        for k in ("image", "audio"):
            if job.get(k):
                subprocess.run(["cp", job[k], os.path.join(inp, job[k])])
    with open(os.path.join(inp, "jobs.json"), "w") as f:
        json.dump(jobs, f)
    subprocess.run(["cp", TALK_OFFLINE, os.path.join(inp, "talk_offline.py")])
    ds = f"{user}/arin-movie-input"
    with open(os.path.join(inp, "dataset-metadata.json"), "w") as f:
        json.dump({"title": "arin-movie-input", "id": ds, "licenses": [{"name": "CC0-1.0"}]}, f)
    say(f"Kaggle ({user}): uploading {len(jobs)} shot(s)…")
    ok, msg = kaggle(["datasets", "version", "-p", inp, "-m", "Arin movie shots", "-r", "skip"], 1800)
    if not ok:
        ok, msg = kaggle(["datasets", "create", "-p", inp, "-r", "skip"], 1800)
    if not ok:
        low = msg.lower()
        if "401" in low or "unauthenticated" in low or "authentication required" in low or "unauthorized" in low:
            return "auth"
        say(f"Kaggle ({user}): couldn't upload the shots (" + (_kerr() or msg.strip()[-120:])[:160] + ").")
        return "fail"
    for _ in range(60):   # the new files are processed before a notebook can read them
        ok, msg = kaggle(["datasets", "status", ds], 120)
        if "ready" in msg.lower():
            break
        time.sleep(20)
    kd = os.path.join(D, "kaggle_kernel", tag)
    os.makedirs(kd, exist_ok=True)
    subprocess.run(["cp", KAGGLE_JOB, os.path.join(kd, "job.py")])
    with open(os.path.join(kd, "kernel-metadata.json"), "w") as f:
        json.dump({"id": kid, "title": "arin-movie-job", "code_file": "job.py", "language": "python",
                   "kernel_type": "script", "is_private": True, "enable_gpu": True, "enable_internet": True,
                   "dataset_sources": [ds], "competition_sources": [], "kernel_sources": []}, f)
    say(f"Kaggle: making {len(jobs)} moving shot(s) · by Kaggle ({user}, Wan 2.2 on free T4 GPUs) — this takes a while…")
    ok, msg = kaggle(["kernels", "push", "-p", kd, "--accelerator", "NvidiaTeslaT4"], 600)
    if not ok:
        low = msg.lower()
        if "quota" in low or "exceed" in low:
            return "quota"
        if "401" in low or "unauthenticated" in low or "unauthorized" in low:
            return "auth"
        why = "phone verification is needed on kaggle.com for GPUs and internet" if "verif" in low or "phone" in low \
            else msg.strip()[-120:]
        say(f"Kaggle ({user}): couldn't start ({why}).")
        return "auth" if "verif" in low or "phone" in low else "fail"
    kaggle_run_saved(user, {"kid": kid, "jobs": jobs, "t": int(time.time())})
    return kaggle_wait(jobs, kid, user, tag)


def kaggle_wait(jobs, kid, user, tag):
    """Follows the account's Kaggle run until it ends, then brings its clips back into the film."""
    t0, status = time.time(), ""
    stop = threading.Event()
    threading.Thread(target=kaggle_follow, args=(kid, kaggle_env(), user, stop), daemon=True).start()
    try:
        while time.time() - t0 < 12 * 3600:
            for _ in range(6):   # the real progress every 15 s, Kaggle's status every 90 s
                time.sleep(15)
                kaggle_progress_say(user)
            ok, msg = kaggle(["kernels", "status", kid], 120)
            status = msg.lower()
            mins = int((time.time() - t0) / 60)
            say(f"Kaggle: working on {len(jobs)} shot(s) · by Kaggle ({user}) — {mins} min so far")
            if any(k in status for k in ("complete", "error", "cancel")):
                break
    finally:
        stop.set()
        with _KPROG_LOCK:
            if user in _KPROG:
                _KPROG[user][0] = 100   # this account's run is over
        kaggle_progress_say(user)
    out_dir = os.path.join(D, "kaggle_out", tag)
    os.makedirs(out_dir, exist_ok=True)
    kaggle(["kernels", "output", kid, "-p", out_dir, "-o"], 3600)
    kaggle_run_saved(user, None)   # brought back: nothing left to pick up
    rep_ = load(os.path.join(out_dir, "report.json"), {})
    got = 0
    for f in os.listdir(out_dir):
        if re.match(r"s\d+\.(raw|talk)\.mp4$", f) or (PICTURES == "kaggle" and re.match(r"s\d+\.jpg$", f)):
            os.replace(os.path.join(out_dir, f), os.path.join(D, f))
            got += 1
    for e in (rep_.get("errors") or [])[:20]:
        log(f"kaggle job ({user}): " + e)
    # What the Kaggle run itself printed (its log comes with the results): the error lines, shown plainly.
    job_log = ""
    for f in os.listdir(out_dir):
        if f.endswith(".log"):
            raw = open(os.path.join(out_dir, f), errors="replace").read()
            try:
                job_log = "".join(x.get("data", "") for x in json.loads(raw))
            except Exception:
                job_log = raw
    if job_log:
        with open(f"kaggle_job_{tag}.log", "w") as f:
            f.write(job_log[-200000:])
    say(f"Kaggle ({user}): {len(rep_.get('done') or [])} moving shot(s), {len(rep_.get('talk') or [])} speaking — back in Arin.")
    problems = list(rep_.get("errors") or [])
    if not rep_ and job_log:
        tail = [l.strip() for l in job_log.splitlines() if l.strip()]
        hit = [l for l in tail if re.search(r"error|exception|killed|out of memory|no module|not found", l, re.I)]
        problems = (hit or tail)[-3:]
    for e in problems[:3]:
        say(f"Kaggle job ({user}): " + e[:220])
    text = (" ".join(problems) + " " + status + " " + job_log[-3000:]).lower()
    if "quota" in text or "exceeded" in text or "gpu limit" in text or "no more gpu" in text:
        return "quota"   # the account's weekly free GPU time
    if not rep_.get("done"):
        return "fail"    # this account made nothing: its shots go to the others, or are made the other ways
    left = [j["i"] for j in jobs if not os.path.exists(f"s{j['i']}.raw.mp4")]
    return "more" if left else "ok"


# ---------- main ----------

def main():
    open("progress", "w").close()
    state = load("state.json", {})
    n = len(SHOTS)
    say(f"Production: {PROJECT.get('title', 'Untitled')} — {n} shots, {len(CHARS)} characters")
    if MODE == "motion" and not (TOKENS and SPACE):
        say("Add a Hugging Face token first to get real motion.")
    kaggle_pass(state)

    i = -1
    while True:
        i += 1
        reload_project()
        n = len(SHOTS)
        if i >= n:
            break
        s = SHOTS[i]
        key = str(i)
        # If the plan for this shot changed (steering), throw away its old picture/voice/clip.
        fp = hashlib.sha1(json.dumps(s, sort_keys=True).encode()).hexdigest()[:16]
        fp_file = f"s{i}.fp"
        old_fp = open(fp_file).read().strip() if os.path.exists(fp_file) else None
        if old_fp != fp:
            if old_fp is not None:
                for ext in ("jpg", "mp3", "mp4", "raw.mp4", "talk.mp4"):
                    if os.path.exists(f"s{i}.{ext}"):
                        os.remove(f"s{i}.{ext}")
                state.pop(key, None)
            with open(fp_file, "w") as f:
                f.write(fp)
        rec = state.get(key, {})
        done = rec.get("status") in ("motion", "still", "talk") and (probe(f"s{i}.mp4") or (0, 0))[1]
        if done and not (MODE == "motion" and rec["status"] == "still" and gpu_available()):
            continue

        say(f"Shot {i + 1}/{n}: picture · by " + ("Perchance" if PICTURES == "perchance" else
            "Kaggle (Wan 2.2)" if PICTURES == "kaggle" and os.path.exists(f"s{i}.raw.mp4") else
            "Perchance" if os.path.exists(f"s{i}.jpg") else "Pollinations"))
        if not get_image(i, s):
            state[key] = {"status": "failed", "reason": "image provider failed"}
            save("state.json", state)
            say(f"Shot {i + 1}/{n}: picture failed, will retry on Resume")
            continue
        say(f"Shot {i + 1}/{n}: voice")
        get_voice(i, s)
        if VOICE_BY.get(i):
            say(f"Shot {i + 1}/{n}: voice · by {VOICE_BY[i]}")

        # Made on Kaggle already: the moving shot (and maybe the speaking one) are here.
        motion = bool((probe(f"s{i}.raw.mp4") or (0, False))[1])
        if motion:
            say(f"Shot {i + 1}/{n}: real motion · by Kaggle (Wan 2.2) — made earlier")
        fails = 0
        while not motion and fails < MAX_MOTION_TRIES and gpu_available():
            tok = live_token()
            try:
                say(f"Shot {i + 1}/{n}: real motion · by Hugging Face ({SPACE}, token {TOKENS.index(tok) + 1})")
                motion = get_motion(i, s, tok)
            except Quota as e:
                log(f"shot {i}: a token's free GPU time is used up: {e}")
                rest_token(tok)
                if not live_token():
                    say("Free GPU time used up on every token for now — remaining shots use camera moves. "
                        "Tap Add motion later to upgrade them.")
            except BadToken as e:
                log(f"shot {i}: a token was refused (expired?): {e}")
                rest_token(tok, 7 * 24 * 3600)
            except Exception as e:
                log(f"shot {i}: motion failed: {e}")
                fails += 1
                backoff(fails)

        # The character speaks the line (lip-sync) — on its moving shot when there is one, else on the picture.
        sp = s.get("speaker", "")
        if (MODE != "motion" and TALK and (s.get("line") or "").strip() and sp in CHARS
                and sp in (s.get("characters") or []) and (probe(f"s{i}.mp3") or (0,))[0] > 0.3):
            talked = bool((probe(f"s{i}.talk.mp4") or (0, False))[1])   # spoken on Kaggle already
            if talked:
                say(f"Shot {i + 1}/{n}: {CHARS[sp].get('name', 'character')} speaking · by Kaggle (Wav2Lip + GFPGAN) — made earlier")
            who = CHARS[sp].get("name", "character")
            where = ((s.get("positions") or {}).get(sp) or "center").lower()
            where = "left" if "left" in where else "right" if "right" in where else "center"
            if motion and not talked:
                # A moving shot: the mouth is synced onto the movement, frame by frame, on the phone.
                say(f"Shot {i + 1}/{n}: {who} speaking · by the phone (Wav2Lip + GFPGAN, on the moving shot)")
                talked = offline_talk(i, f"s{i}.raw.mp4", where)
            # 1) The talking Space, with the first token that still has free GPU time (the next one when it runs out).
            fails = 0
            while not talked and fails < 2 and talk_available():
                tok = live_token()
                try:
                    say(f"Shot {i + 1}/{n}: {who} speaking · by Hugging Face ({TALK_SPACE}, token {TOKENS.index(tok) + 1})")
                    talked = get_talk(i, s, tok)
                except Quota as e:
                    log(f"shot {i}: a token's free GPU time is used up: {e}")
                    rest_token(tok)
                    say("One Hugging Face token's free time is used up — trying the next." if live_token()
                        else "All Hugging Face tokens are used up for now — talking continues offline on the phone.")
                except BadToken as e:
                    log(f"shot {i}: a token was refused (expired?): {e}")
                    rest_token(tok, 7 * 24 * 3600)
                except Exception as e:
                    log(f"shot {i}: talking failed: {e}")
                    fails += 1
                    backoff(fails)
            # 2) No token left (or the Space failed): offline on the phone.
            if not talked:
                say(f"Shot {i + 1}/{n}: {who} speaking · by the phone (Wav2Lip + GFPGAN)")
                talked = offline_talk(i, f"s{i}.jpg", where)
            if talked:
                say(f"Shot {i + 1}/{n}: editing")
                if build_clip(i, s, False, src=f"s{i}.talk.mp4") and (probe(f"s{i}.mp4") or (0, 0))[1]:
                    state[key] = {"status": "talk", "t": int(time.time())}
                    save("state.json", state)
                    continue
            log(f"shot {i}: {who} could not be made to speak — the line is heard over the shot")

        say(f"Shot {i + 1}/{n}: editing")
        if not build_clip(i, s, motion) and motion:
            motion = False
            build_clip(i, s, False)
        if (probe(f"s{i}.mp4") or (0, 0))[1]:
            state[key] = {"status": "motion" if motion else "still", "t": int(time.time())}
        else:
            state[key] = {"status": "failed", "reason": "clip assembly failed"}
        save("state.json", state)

    reload_project()
    n = len(SHOTS)
    state = {k: v for k, v in state.items() if k.isdigit() and int(k) < n}
    # ---- assemble the film ----
    say("Final cut: assembling · by the phone (ffmpeg)")
    clips = [i for i in range(n) if state.get(str(i), {}).get("status") in ("motion", "still", "talk")]
    if not clips:
        say("FAILED")
        return
    with open("list.txt", "w") as f:
        for i in clips:
            f.write(f"file 's{i}.mp4'\n")
    if not run(["ffmpeg", "-y", "-f", "concat", "-safe", "0", "-i", "list.txt", "-c", "copy", "joined.mp4"]):
        run(["ffmpeg", "-y", "-f", "concat", "-safe", "0", "-i", "list.txt", "-c:v", "libx264", "-preset",
             "veryfast", "-pix_fmt", "yuv420p", "-c:a", "aac", "joined.mp4"])

    # Subtitles from the actual clip timings.
    t = 0.0
    entries = []
    for i in clips:
        d = (probe(f"s{i}.mp4") or (0,))[0]
        line = (SHOTS[i].get("line") or "").strip()
        if line:
            entries.append((t, t + d - 0.2, line))
        t += d

    def ts(x):
        ms = int(round(x * 1000))
        return f"{ms // 3600000:02}:{ms // 60000 % 60:02}:{ms // 1000 % 60:02},{ms % 1000:03}"

    with open("movie.srt", "w") as f:
        for k, (a, b, line) in enumerate(entries, 1):
            f.write(f"{k}\n{ts(a)} --> {ts(b)}\n{line}\n\n")

    # Word-by-word subtitles: each word lights up as it's spoken (its time shared out by its length).
    def ass_ts(x):
        cs = int(round(x * 100))
        return f"{cs // 360000}:{cs // 6000 % 60:02}:{cs // 100 % 60:02}.{cs % 100:02}"

    size = int(H * 0.045)
    with open("movie.ass", "w") as f:
        f.write("[Script Info]\nScriptType: v4.00+\nPlayResX: %d\nPlayResY: %d\n\n" % (W, H))
        f.write("[V4+ Styles]\nFormat: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, "
                "Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, "
                "Alignment, MarginL, MarginR, MarginV, Encoding\n")
        f.write(f"Style: Default,Sans,{size},&H0000E5FF,&H00FFFFFF,&H00000000,&H64000000,1,0,0,0,100,100,0,0,1,"
                f"{max(2, size // 12)},1,2,40,40,{int(H * 0.07)},1\n\n")
        f.write("[Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n")
        for a, b, line in entries:
            words = line.split()
            if not words:
                continue
            speak = max(0.3, (b - a) - 0.15)
            total = sum(len(w) + 2 for w in words)
            parts = []
            for w in words:
                parts.append("{\\k%d}%s" % (max(1, int(speak * 100 * (len(w) + 2) / total)), w.replace("{", "(").replace("}", ")")))
            f.write(f"Dialogue: 0,{ass_ts(a)},{ass_ts(b)},Default,,0,0,0,,{{\\k15}}" + " ".join(parts) + "\n")

    burned = False
    if SUBS and entries:
        say("Final cut: subtitles")
        burned = run(["ffmpeg", "-y", "-i", "joined.mp4", "-vf", "subtitles=movie.ass",
                      "-c:v", "libx264", "-preset", "veryfast", "-crf", "21", "-pix_fmt", "yuv420p",
                      "-c:a", "copy", "movie.mp4"], 3600)
    if not burned:
        os.replace("joined.mp4", "movie.mp4")

    p = probe("movie.mp4")
    if not p or not p[1] or p[0] < 1:
        say("FAILED")
        return
    counts = {k: sum(1 for i in range(n) if state.get(str(i), {}).get("status") == k)
              for k in ("motion", "still", "talk", "failed")}
    missing = n - len(clips)
    save("summary.json", {"shots": n, "seconds": round(p[0], 1), "missing": missing, **counts})
    say(f"{counts['motion']} shots with real motion, {counts['talk']} with characters speaking, {counts['still']} with camera moves"
        + (f", {missing} missing" if missing else ""))
    say("DONE_PARTIAL" if missing else "DONE")


try:
    main()
except Exception as e:
    log(f"fatal: {e}")
    say("FAILED")
