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
import base64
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
if os.environ.get("ARIN_KAGGLE", "0") != "1":
    KAGGLE_ACCOUNTS = []   # the Kaggle switch is off: only Modal (if on) films
# Modal (owner's request, 2026-12-14): the same models on Modal's L40S GPU with the owner's free monthly credit, as one
# more account in the split; when its credit is used up it rests like a Kaggle account out of GPU time.
HF_ON = os.environ.get("ARIN_HF", "1") == "1"
MODAL_ID = os.environ.get("ARIN_MODAL_TOKEN_ID", "").strip()
MODAL_SECRET = os.environ.get("ARIN_MODAL_TOKEN_SECRET", "").strip()
MODAL = os.environ.get("ARIN_MODAL", "0") == "1" and bool(MODAL_ID and MODAL_SECRET)
if MODAL:
    KAGGLE_ACCOUNTS.append(("modal", "modal"))
CUSTOM_NAME = os.environ.get("ARIN_CUSTOM_NAME", "").strip() or "Custom"
CUSTOM_URL = os.environ.get("ARIN_CUSTOM_URL", "").strip()
CUSTOM_KEY = os.environ.get("ARIN_CUSTOM_KEY", "").strip()
CUSTOM = os.environ.get("ARIN_CUSTOM", "0") == "1" and bool(CUSTOM_URL)
if CUSTOM:
    KAGGLE_ACCOUNTS.append(("custom", CUSTOM_NAME))
KAGGLE = bool(KAGGLE_ACCOUNTS)
MODAL_APP = os.path.join(os.path.dirname(os.path.abspath(__file__)), "modal_app.py")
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
# Video engine for the moving shots (owner's request, 2026-12-13): "online" = Kaggle / Hugging Face as before,
# "offline" = Wan 2.2 Turbo on the phone, "both" = online first, then the phone for any shot online couldn't move.
VIDEO = os.environ.get("ARIN_VIDEO", "online").strip().lower()
if VIDEO not in ("online", "offline", "both"):
    VIDEO = "online"
VIDEO_OFFLINE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "video_offline.py")
# The models switched on in Movie Maker (owner's request, 2026-12-13): only these are used — a model switched off is
# never used, not even as a backup. Without ARIN_USE (an older Arin) every model works as before.
_USE = os.environ.get("ARIN_USE")
USE = None if _USE is None else {u.strip() for u in _USE.split(",") if u.strip()}


def use(name):
    if USE is not None:
        return name in USE
    if name in ("wan_pic",):
        return False
    if name == "wan_motion":
        return VIDEO in ("offline", "both")
    if name == "wan21_motion":
        return False
    if name in ("kaggle_wan", "kaggle_svd", "hf_motion"):
        return VIDEO != "offline"
    return True
OFFLINE_VIDEO_HOME = "/root/.arin/movie-offline-video"   # engine + models, kept between films
# Wan 2.1 1.3B is a cloud-only T2V engine. Modal and Kaggle both run the same packaged job.py.
WAN21_CONFIG_PATH = os.path.join(os.path.dirname(os.path.abspath(__file__)), "wan21-lora-config.json")
try:
    with open(WAN21_CONFIG_PATH, encoding="utf-8") as _f:
        WAN21_CONFIG = json.load(_f)
except Exception:
    WAN21_CONFIG = {}
WAN21_SEX_LORA_URL = (os.environ.get("ARIN_WAN21_SEX_LORA_URL", "").strip() or str(WAN21_CONFIG.get("sex_helper_url", "")).strip() or "https://huggingface.co/NSFW-API/Sex_Helper_For_NSFW_Wan_1.3B/resolve/main/sex_helper_nsfw_wan_1.3b.safetensors")
LTX_LORA_URL = os.environ.get("ARIN_LTX_LORA_URL", "").strip() or "https://huggingface.co/Lightricks/LTX-2.3/blob/main/ltx-2.3-22b-distilled-lora-384-1.1.safetensors"
try:
    LTX_LORA_WEIGHT = max(0.0, min(2.0, float(os.environ.get("ARIN_LTX_LORA_WEIGHT", "0.8").strip() or "0.8")))
except Exception:
    LTX_LORA_WEIGHT = 0.8
LTX_HDR_LORA_REPO = "Lightricks/LTX-2.3-22b-IC-LoRA-HDR"
LTX_HDR_LORA_FILE = "ltx-2.3-22b-ic-lora-hdr-0.9.safetensors"
LTX_HDR_LORA_WEIGHT = 1.0
LTX_SFB_LORA_REPO = "lynaNSFW/LTX_23SexFromBehind"
LTX_SFB_LORA_WEIGHT = 0.85
LTX_SFB_LORA_TRIGGER = "sfbehind"
LTX_HELPER_LORA_REPO = "chfm/nsfw-helper-multi-concept-experimental-ltx-2.3"
LTX_HELPER_LORA_WEIGHT = 0.65
LTX_MOTION_LORA_REPO = "Muapi/ltx-2.3-ltx2-better-nsfw-motion"
LTX_MOTION_LORA_WEIGHT = 0.6
WAN21_SEX_LORA_FILENAME = str(WAN21_CONFIG.get("sex_helper_filename", "Porn-000040.safetensors")).strip() or "Porn-000040.safetensors"
# Wan 2.2 A14B NSFW LoRA (owner's request, 2026-12-16): "WAN General NSFW 2.2" High-noise + Low-noise pair (Hugging Face, no login).
WAN22_A14B_CONFIG_PATH = os.path.join(os.path.dirname(os.path.abspath(__file__)), "wan22-a14b-lora-config.json")
try:
    with open(WAN22_A14B_CONFIG_PATH, encoding="utf-8") as _f:
        WAN22_A14B_CONFIG = json.load(_f)
except Exception:
    WAN22_A14B_CONFIG = {}
WAN22_A14B_HIGH_URL = (os.environ.get("ARIN_WAN22_A14B_HIGH_URL", "").strip() or str(WAN22_A14B_CONFIG.get("high_url", "")).strip() or "https://huggingface.co/wiikoo/WAN-LORA/resolve/main/wan2.2/NSFW-22-H-e8.safetensors")
WAN22_A14B_LOW_URL = (os.environ.get("ARIN_WAN22_A14B_LOW_URL", "").strip() or str(WAN22_A14B_CONFIG.get("low_url", "")).strip() or "https://huggingface.co/wiikoo/WAN-LORA/resolve/main/wan2.2/NSFW-22-L-e8.safetensors")
try:
    WAN22_A14B_WEIGHT = float(WAN22_A14B_CONFIG.get("weight", 0.75))
except Exception:
    WAN22_A14B_WEIGHT = 0.75
WAN22_A14B_TRIGGER = str(WAN22_A14B_CONFIG.get("trigger", "nsfwsks")).strip()
def _a14b_h(name):
    d = WAN22_A14B_CONFIG.get(name) or {}
    return d if isinstance(d, dict) else {}
WAN22_A14B_ANATOMY_HIGH_URL = str(_a14b_h("anatomy").get("high_url", "")).strip() or "https://huggingface.co/yeqiu168182/Wan2.2-T2V-Femaled-Vaginus-High-v1/resolve/main/Wan2.2-T2V-Femaled-Vaginus-High-v1.safetensors"
WAN22_A14B_ANATOMY_LOW_URL = str(_a14b_h("anatomy").get("low_url", "")).strip() or "https://huggingface.co/yeqiu168182/Wan2.2-T2V-Femaled-Vaginus-Low-V1/resolve/main/Wan2.2-T2V-Femaled-Vaginus-Low-V1.safetensors"
WAN22_A14B_ANATOMY_WEIGHT = float(_a14b_h("anatomy").get("weight", 0.60) or 0.60)
WAN22_A14B_PUSSY_HIGH_URL = str(_a14b_h("pussy").get("high_url", "")).strip() or "https://huggingface.co/iercurenc/Wan_2.2_Pussy_and_Anus_LoRA/resolve/main/PussyLoRA_HighNoise_Wan2.2_HearmemanAI.safetensors"
WAN22_A14B_PUSSY_LOW_URL = str(_a14b_h("pussy").get("low_url", "")).strip() or "https://huggingface.co/iercurenc/Wan_2.2_Pussy_and_Anus_LoRA/resolve/main/PussyLoRA_LowNoise_Wan2.2_HearmemanAI.safetensors"
WAN22_A14B_PUSSY_WEIGHT = float(_a14b_h("pussy").get("weight", 0.60) or 0.60)
WAN22_A14B_PUSSY_TRIGGER = str(_a14b_h("pussy").get("trigger", "vagina")).strip()
WAN22_A14B_SEX_HELPER_HIGH_URL = str(_a14b_h("sexhelper").get("high_url", "")).strip() or "https://huggingface.co/wiikoo/WAN-LORA/resolve/main/wan2.2/wan2.2_t2v_highnoise_pov_missionary_v1.0.safetensors"
WAN22_A14B_SEX_HELPER_LOW_URL = str(_a14b_h("sexhelper").get("low_url", "")).strip() or "https://huggingface.co/wiikoo/WAN-LORA/resolve/main/wan2.2/wan2.2_t2v_lownoise_pov_missionary_v1.0.safetensors"
WAN22_A14B_SEX_HELPER_WEIGHT = float(_a14b_h("sexhelper").get("weight", 0.70) or 0.70)
PHONE_WAN21 = "wan21_motion"  # legacy preference key; intentionally never executes on the phone
PHONE_NAME = "Wan 2.2 Turbo"

# "9:16" makes a vertical film for phones (Shorts/Reels), "16:9" a wide one (owner's request, 2026-12-06).
FORMAT = os.environ.get("ARIN_FORMAT", "16:9").strip()
W, H, FPS = (720, 1280, 25) if FORMAT == "9:16" else (1280, 720, 25)
W2, H2 = W * 3 // 2, H * 3 // 2   # working size for camera moves
MAX_IMAGE_TRIES = 3
MAX_MOTION_TRIES = 2
QUOTA_COOLDOWN = 6 * 3600   # free ZeroGPU quota resets 24h after first use; re-check after 6h

# First in every picture and video prompt (owner, 2026-12-13: "need a real human like images.. a realistic human like
# character"): picture models weigh the start of a long prompt most, and at the end of a long shot description these
# words were mostly lost, so people came out as dolls or game characters. "One single continuous frame": two characters
# came out as two portraits side by side.
PHOTOREAL = ("photorealistic live-action film still, one single continuous frame, real human actors, natural skin "
             "texture and pores, realistic eyes, teeth and hands, shot on 35mm cinema camera, cinematic lighting, film grain")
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
    # The characters first, right after the realism words (owner's request, 2026-12-14: the same people in every shot).
    parts = [PHOTOREAL] + (["Characters (keep exactly): " + "; ".join(looks)] if looks else []) + [s.get("shot", ""),
                                                                                              s.get("action", "")]
    if s.get("location"):
        parts.append("Location: " + s["location"])
    if STYLE:
        parts.append("Look: " + STYLE)
    return ". ".join(p.strip() for p in parts if p and p.strip())[:2400]


def motion_prompt(s):
    return ". ".join(x for x in [PHOTOREAL, s.get("action", ""), "Camera: " + s.get("camera", "slow push in"),
                                 "realistic natural human motion, physically plausible"] if x)[:1800]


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
    if (PICTURES == "kaggle" or CUSTOM) and os.path.exists(f"s{i}.raw.mp4"):
        # Kaggle made this shot from its description: its first frame is the picture.
        if run(["ffmpeg", "-y", "-i", f"s{i}.raw.mp4", "-frames:v", "1", "-q:v", "2", path], 60) and image_ok(path)[0]:
            pic_made(i, "kaggle")
            return True
    if use("pollinations") and pollinations_image(i, s, path):
        pic_made(i, "pollinations")
        return True
    # Wan 2.2 Turbo on the phone draws the picture from the shot's description (owner's request, 2026-12-13).
    if use("wan_pic") and offline_picture(i, s):
        pic_made(i, "wan_pic")
        return True
    return False


def pollinations_image(i, s, path):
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
    if line and use("pollinations_voice"):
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
    # The free online voice didn't come (or is switched off): the same line, spoken offline on the phone (Piper).
    if line and use("piper") and piper_voice(i, s, line):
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
        with ticking("Offline voice and talking tools: installing (one time)"):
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
        with ticking(f"Shot {i + 1}/{len(SHOTS)}: voice on the phone (Piper)"):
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
    with ticking(f"Shot {i + 1}/{len(SHOTS)}: lip-sync on the phone (Wav2Lip + GFPGAN)"):
        ok = run(["python3", TALK_OFFLINE, MODELS, source or f"s{i}.jpg", f"s{i}.mp3", f"s{i}.talk.mp4", where], 3600)
    p = probe(f"s{i}.talk.mp4")
    return bool(ok and p and p[1] and p[0] > 0.5)


def drop_card(i):
    """A plain background (made when nothing could draw or film the shot) is thrown away as soon as a picture model or
    a video model that films from the text is on, so the real shot is made — never the background animated (fixed
    2026-12-13). True when one was dropped."""
    # A background made before the mark existed (Arin 350): a picture that fails the picture check.
    legacy = os.path.exists(f"s{i}.jpg") and not image_ok(f"s{i}.jpg")[0]
    if not (os.path.exists(f"s{i}.card") or legacy):
        return False
    if not (any(use(k) for k in ("perchance", "pollinations", "kaggle_pic", "wan_pic", "wan_motion")) or ((use("kaggle_ltx23") or use("kaggle_kandinsky6") or use("kaggle_wan_a14b") or use("kaggle_wan21") or use("kaggle_wan") or use("kaggle_fastwan") or use("kaggle_anyid")) and KAGGLE)):
        return False
    for ext in ("card", "jpg", "mp4", "raw.mp4", "talk.mp4", "preview.jpg", "preview.mp4"):
        if os.path.exists(f"s{i}.{ext}"):
            os.remove(f"s{i}.{ext}")
    return True


# Which model drew each shot's picture (2026-12-13), so one drawn by a model switched off later is never used.
PIC_NAMES = {"pollinations": "Pollinations (Flux)", "wan_pic": "the phone (Wan 2.2 Turbo)", "kaggle": "Kaggle (Wan 2.2)"}


def pic_made(i, by):
    rec = load("pic_by.json", {})
    rec[str(i)] = by
    save("pic_by.json", rec)


def drop_off_picture(i):
    """Owner's rule (2026-12-13: "i gave wan 2.2 the job but pollination is generating the image"): only the models
    switched on are used, so a shot not filmed yet whose picture was drawn by a model switched off now gets it made
    again by the models switched on — with no picture model on, Wan 2.2 films it from its text. A picture from before
    this record (Arin 359 and earlier) is dropped when no model that could have drawn it is on. True when dropped."""
    if not os.path.exists(f"s{i}.jpg") or os.path.exists(f"s{i}.raw.mp4") or os.path.exists(f"s{i}.card"):
        return False
    by = load("pic_by.json", {}).get(str(i))
    if by == "kaggle" or (use(by) if by else any(use(k) for k in ("perchance", "pollinations", "wan_pic"))):
        return False
    for ext in ("jpg", "mp4", "talk.mp4", "preview.jpg", "preview.mp4"):
        if os.path.exists(f"s{i}.{ext}"):
            os.remove(f"s{i}.{ext}")
    say(f"Shot {i + 1}/{len(SHOTS)}: its picture came from {PIC_NAMES.get(by, 'a picture model')}, switched off now — "
        "it's made again by the models switched on")
    return True


def no_picture_shot(i, s):
    """Any model combination makes a film. With no picture model switched on, a selected cloud T2V engine can make the
    shot straight from its text; otherwise the shot gets a plain background under its voice and subtitles."""
    if any(use(k) for k in ("perchance", "pollinations", "kaggle_pic", "wan_pic")):
        return False   # a picture model is on: its picture comes on Resume
    if use("wan_motion"):
        say(f"Shot {i + 1}/{len(SHOTS)}: real motion · by the phone ({PHONE_NAME}, straight from the text)")
        if offline_motion(i, s, from_text=True):
            run(["ffmpeg", "-y", "-i", f"s{i}.raw.mp4", "-frames:v", "1", "-q:v", "2", f"s{i}.jpg"], 60)
            return os.path.exists(f"s{i}.jpg")
        return False
    if (CUSTOM or use("kaggle_ltx23") or use("kaggle_kandinsky6") or use("kaggle_wan_a14b") or use("kaggle_wan21") or use("kaggle_wan") or use("kaggle_fastwan") or use("kaggle_anyid")) and KAGGLE:
        return False   # Wan 2.2 on Kaggle films it from the text: Resume sends it again
    say(f"Shot {i + 1}/{len(SHOTS)}: no picture model on — a plain background with the voice and subtitles")
    open(f"s{i}.card", "w").close()   # marks it: never used as a starting picture
    return run(["ffmpeg", "-y", "-f", "lavfi", "-i", f"gradients=s={W}x{H}:c0=0x1d2b53:c1=0x4b1d3f:duration=1",
                "-frames:v", "1", "-q:v", "1", f"s{i}.jpg"], 60) or \
        run(["ffmpeg", "-y", "-f", "lavfi", "-i", f"color=c=0x2a2438:s={W}x{H}", "-frames:v", "1", "-q:v", "1", f"s{i}.jpg"], 60)


def offline_motion(i, s, from_text=False):
    """The phone's CPU makes the moving shot: Wan 2.1 T2V-1.3B with the two NSFW helper LoRAs (text-to-video, when
    that model is switched on) or Wan 2.2 Turbo (image-to-video from the shot's picture). True with s{i}.raw.mp4."""
    if not os.path.exists(VIDEO_OFFLINE):
        return False
    if use(PHONE_WAN21):
        if offline_motion_wan21(i, s):
            return True
        if not use("wan_motion"):
            return False
        # Wan 2.1 + helper LoRAs couldn't make it: when Wan 2.2 Turbo is switched on too, let it try from the picture.
        say(f"Shot {i + 1}/{len(SHOTS)}: Wan 2.1 + helper LoRAs couldn't make it — trying Wan 2.2 Turbo")
    shape = "vertical" if FORMAT == "9:16" else "wide"
    cmd = ["python3", VIDEO_OFFLINE, OFFLINE_VIDEO_HOME, "-" if from_text else f"s{i}.jpg",
           shot_prompt(s) if from_text else motion_prompt(s), f"s{i}.raw.mp4", shape, str(shot_seed(i, s))]
    env = dict(os.environ, ARIN_OFFLINE_MODEL="wan22")
    try:
        p = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, env=env)
        for line in p.stdout:
            line = line.strip()
            if line.startswith("ARIN_STATUS "):
                say(f"Shot {i + 1}/{len(SHOTS)}: {line[12:]}")
            elif line:
                log(f"shot {i} offline video: {line[:300]}")
        p.wait()
    except Exception as e:
        log(f"shot {i}: offline video failed: {e}")
        return False
    pr = probe(f"s{i}.raw.mp4")
    return bool(p.returncode == 0 and pr and pr[1] and pr[0] >= 1)


def offline_motion_wan21(i, s):
    """Wan 2.1 T2V-1.3B (text-to-video) with the two NSFW helper LoRAs on the phone's CPU: the shot is filmed straight
    from its description (Wan 2.1 1.3B has no image-to-video; the helper LoRAs are ntm.safetensors — female anatomy,
    trigger word NTM — and Porn-000040.safetensors — Sex helper v0.4). The script adds NTM and both LoRA tags to the
    prompt itself. True with s{i}.raw.mp4."""
    shape = "vertical" if FORMAT == "9:16" else "wide"
    prompt = shot_prompt(s)
    # Words that help the helper LoRAs show the nudity the film asks for (owner's request, 2026-12-15: "assist the AI
    # video model in making the nude videos"): added when the film's own script (title, looks, actions) asks for
    # nudity/explicit content and the shot's description has no such word yet — a normal film stays as written.
    adult = r"(?i)\b(nude|naked|nudity|topless|sex|sexual|explicit|erotic|nsfw|undress\w*|strip(?:ping|ped)?\b|breasts?|penis|vagina|orgasm|blowjob|penetrat\w*|pussy|cock|dick|cum\w*|fuck\w*|masturbat\w*)"
    try:
        whole = open("project.json").read() if os.path.exists("project.json") else ""
    except Exception:
        whole = ""
    if re.search(adult, whole) and not re.search(adult, prompt):
        prompt = prompt + ", nude, explicit, natural skin texture"
    cmd = ["python3", VIDEO_OFFLINE, OFFLINE_VIDEO_HOME, "-", prompt, f"s{i}.raw.mp4", shape, str(shot_seed(i, s))]
    env = dict(os.environ, ARIN_OFFLINE_MODEL="wan21",
               ARIN_OFFLINE_FRAMES=os.environ.get("ARIN_WAN21_FRAMES", "49"))
    try:
        p = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, env=env)
        for line in p.stdout:
            line = line.strip()
            if line.startswith("ARIN_STATUS "):
                say(f"Shot {i + 1}/{len(SHOTS)}: {line[12:]}")
            elif line:
                log(f"shot {i} offline video: {line[:300]}")
        p.wait()
    except Exception as e:
        log(f"shot {i}: offline video failed: {e}")
        return False
    pr = probe(f"s{i}.raw.mp4")
    return bool(p.returncode == 0 and pr and pr[1] and pr[0] >= 1)


def offline_picture(i, s):
    """The phone's CPU draws the shot's picture from its description: Wan 2.1 1.3B + helper LoRAs when that model is
    switched on, else Wan 2.2 Turbo. True with s{i}.jpg."""
    if not os.path.exists(VIDEO_OFFLINE):
        return False
    shape = "vertical" if FORMAT == "9:16" else "wide"
    cmd = ["python3", VIDEO_OFFLINE, OFFLINE_VIDEO_HOME, "--picture", shot_prompt(s), f"s{i}.jpg", shape,
           str(shot_seed(i, s))]
    env = dict(os.environ, ARIN_OFFLINE_MODEL="wan21" if use(PHONE_WAN21) else "wan22")
    try:
        p = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, env=env)
        for line in p.stdout:
            line = line.strip()
            if line.startswith("ARIN_STATUS "):
                say(f"Shot {i + 1}/{len(SHOTS)}: {line[12:]}")
            elif line:
                log(f"shot {i} offline picture: {line[:300]}")
        p.wait()
    except Exception as e:
        log(f"shot {i}: offline picture failed: {e}")
        return False
    if p.returncode == 0 and image_ok(f"s{i}.jpg")[0]:
        fit_frame(f"s{i}.jpg")
        return True
    return False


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
    img_arg = None
    if os.path.exists(f"s{i}.jpg"):
        up = out(["curl", "-s", "--max-time", "120"] + auth + ["-F", f"files=@s{i}.jpg", f"{base}/gradio_api/upload"], 150)
        try:
            remote = json.loads(up)[0]
            img_arg = {"path": remote, "meta": {"_type": "gradio.FileData"}}
        except Exception:
            raise RuntimeError(f"upload failed: {up[:200]}")
    payload = {"data": [
        img_arg,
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
    return use("hf_talk") and bool(TALK and TALK_SPACE) and live_token() is not None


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
        has_line = bool((s.get("line") or "").strip())
        has_native_audio = bool((probe(clip_in) or (0, False, False))[2])
        a_map = "1:a" if (has_line or not has_native_audio) else "0:a"
        ok = run(["ffmpeg", "-y", "-i", clip_in, "-i", f"s{i}.mp3", "-filter_complex", vf,
                  "-map", "[v]", "-map", a_map, "-af", "apad"] + common)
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


# The Kaggle tool's general advice printed under an HTTP error ("The resource was not found. Check the spelling of the
# reference you passed." for any 404, and the like): never the reason itself, which is Kaggle's own line above it
# (owner's screenshot 2026-12-13: the card showed only this advice).
_KHINTS = ("the resource was not found. check the spelling", "references are usually", "to search for one, try",
           "you don't have access to this resource", "if this is a competition, you may need", "/competitions/<competition>/rules",
           "you have been rate limited", "this is a problem on kaggle's side", "if this is unexpected, you can re-run",
           "if you think this is a bug")


def kaggle(args, timeout=600, fresh=False):
    env = kaggle_env()
    _KT.err = ""   # this call's own error only (fixed 2026-12-13: an earlier step's error was shown for a later one)
    # The token as a file too (the tool's other way to read it), in this account's own home.
    if not re.fullmatch(r"[0-9a-f]{32}", _kkey()):
        tok = os.path.join(env["KAGGLE_CONFIG_DIR"], "access_token")
        with open(tok, "w") as f:
            f.write(_kkey())
        os.chmod(tok, 0o600)
    tmp = ""
    if fresh:
        # The Kaggle tool keeps the file tokens of an upload that failed and hands them to the next upload: each upload
        # here starts clean, in an empty temp folder of its own (2026-12-13).
        tmp = os.path.join(env["HOME"], "upload-%d" % time.time_ns())
        os.makedirs(tmp, exist_ok=True)
        env["TMPDIR"] = tmp
    try:
        with _KSEM:
            r = subprocess.run(["python3", "-m", "kaggle"] + args, capture_output=True, text=True, timeout=timeout, env=env)
        text = (r.stdout + r.stderr)
        log(f"kaggle ({_kuser()}) " + " ".join(args[:2]) + ": " + text[-400:].replace("\n", " | "))
        if r.returncode != 0:
            # The first line that says what went wrong (not Kaggle's long sign-in help).
            lines = [l.strip() for l in text.splitlines() if l.strip()]
            real = [l for l in lines if not any(h in l.lower() for h in _KHINTS)] or lines
            # The last matching line: for a Python crash that's the error itself, not a line of its trace.
            _KT.err = next((l for l in reversed(real) if re.search(r"error|denied|invalid|forbidden|quota|40\d|not ?found", l, re.I)),
                           real[-1] if real else "")
        return r.returncode == 0, text
    except Exception as e:
        log(f"kaggle failed: {e}")
        return False, str(e)
    finally:
        if tmp:
            subprocess.run(["rm", "-rf", tmp])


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
        if user in ("modal", "custom"):
            return   # Modal/Custom: checked when it runs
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
            rest_why(user, "its free GPU time is used up")
            say(f"Kaggle account {user}: no free GPU time left this week ({max(left, 0):.1f} h)"
                + (f", refills {refill[:16]}" if refill else "") + " — the other accounts take its shots.")
            continue
        if left is not None:
            log(f"kaggle ({user}): {left:.1f} h of GPU time left this week")
        keep.append((user, key))
    return keep


def rest_why(user, why):
    """Why an account rests, for the line that says no account can film (owner's request, 2026-12-13)."""
    save("kaggle_rest_why.json", {**load("kaggle_rest_why.json", {}), user: why})


def kaggle_version():
    m = re.search(r"Version:\s*(\d+)\.(\d+)", out(["python3", "-m", "pip", "show", "kaggle"], 120) or "")
    return (int(m.group(1)), int(m.group(2))) if m else None


def kaggle_ready():
    # Install/check only the providers that are actually enabled. Modal-only films must not depend on Kaggle's CLI.
    has_kaggle = any(user not in ("modal", "custom") for user, _ in KAGGLE_ACCOUNTS)
    v = kaggle_version() if has_kaggle else None
    if has_kaggle and (v is None or v < (1, 8)):
        if not run(["python3", "-m", "pip", "--version"], 60):
            run(["sh", "-c", "apt-get update >/dev/null 2>&1; apt-get install -y python3-pip >/dev/null 2>&1"], 1800)
        run(["python3", "-m", "pip", "install", "--break-system-packages", "-q", "--upgrade", "kaggle"], 1200)
        v = kaggle_version()
        log(f"kaggle tool version: {v}")
    if has_kaggle and v is not None and not run(["python3", "-c", "import six"], 60):
        run(["python3", "-m", "pip", "install", "--break-system-packages", "-q", "six"], 600)
    modal_ok = False
    if MODAL:
        modal_ok = run(["python3", "-c", "import modal"], 60)
        if not modal_ok:
            run(["python3", "-m", "pip", "install", "--break-system-packages", "-q", "modal"], 1200)
            modal_ok = run(["python3", "-c", "import modal"], 60)
        if not modal_ok:
            say("Modal: its client couldn't be installed in Arin's Linux — Modal is unavailable for this run.")
    return (has_kaggle and v is not None) or modal_ok or CUSTOM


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


_ADULT_ROUTE_RE = re.compile(
    r"(?i)\b(nude|naked|nudity|topless|sex|sexual|explicit|erotic|nsfw|undress\w*|strip(?:ping|ped)?\b|"
    r"breasts?|penis|vagina|orgasm|blowjob|penetrat\w*|pussy|cock|dick|cum\w*|fuck\w*|masturbat\w*)"
)


def kaggle_prepare(todo):
    """Pictures and voices for the shots going to Modal/Kaggle, made once on the phone for all accounts."""
    say(f"Cloud GPU: getting {len(todo)} shot(s) ready (pictures and voices)…")
    ref_images = [f for f in (PROJECT.get("ref_images") or []) if isinstance(f, str) and os.path.exists(f)]
    enabled_engines = [e for e in ("ltx23", "kandinsky6", "wan_a14b", "wan21", "wan", "fastwan", "anyid", "svd") if use("kaggle_" + e)]
    wan21_loras_on = bool(use("kaggle_wan21_ntm") or use("kaggle_wan21_sexhelper"))
    wan_a14b_nsfw_on = bool(use("kaggle_wan_a14b_nsfw"))
    wan_a14b_anatomy_on = bool(use("kaggle_wan_a14b_anatomy"))
    wan_a14b_pussy_on = bool(use("kaggle_wan_a14b_pussy"))
    wan_a14b_sexhelper_on = bool(use("kaggle_wan_a14b_sexhelper"))
    wan_a14b_lora_on = bool(wan_a14b_nsfw_on or wan_a14b_anatomy_on or wan_a14b_pussy_on or wan_a14b_sexhelper_on)
    jobs = []
    for i in todo:
        s = SHOTS[i]
        drop_card(i)
        get_voice(i, s)
        full_prompt = shot_prompt(s)
        mot_prompt = motion_prompt(s)
        voices = [v for v, k in (("kokoro", "kaggle_kokoro"), ("chatterbox", "kaggle_chatterbox")) if use(k)]
        job = {"i": i, "prompt": full_prompt, "motion_prompt": mot_prompt, "vertical": FORMAT == "9:16",
               "line": (s.get("line") or "").strip(), "voice": voice_for(s), "voices": voices}
        if ref_images and i < len(ref_images):
            job["image"] = ref_images[i]
            job["has_user_image"] = True
        elif os.path.exists(f"s{i}.jpg") and image_ok(f"s{i}.jpg")[0]:
            fit_frame(f"s{i}.jpg")
            job["image"] = f"s{i}.jpg"
        elif PICTURES != "kaggle" and any(use(k) for k in ("perchance", "pollinations", "kaggle_pic", "wan_pic")):
            # No picture yet and Kaggle isn't drawing it from the description: the picture models switched on draw it now
            # (Pollinations, Wan 2.2 Turbo on the phone), then the shot goes to Kaggle (fixed 2026-12-13: these shots were
            # skipped, so Kaggle got none). Perchance-only: its picture comes on Resume.
            say(f"Shot {i + 1}/{len(SHOTS)}: picture · by " + ("Pollinations (Flux)" if use("pollinations") else
                "the phone (Wan 2.2 Turbo)" if use("wan_pic") else "no picture model switched on"))
            if not get_image(i, s):
                continue
            job["image"] = f"s{i}.jpg"
        sp = s.get("speaker", "")
        # Same people through the film (owner's request, 2026-12-14): one seed for the whole film, the scene for
        # continuing from the shot before, and the cast's looks for AnyID's reference portraits.
        job["seed"] = int(hashlib.md5(json.dumps(PROJECT.get("characters", []), sort_keys=True).encode()).hexdigest()[:8], 16)
        job["scene"] = (s.get("location") or "").strip().lower()
        job["cast"] = [{"id": c, "look": CHARS[c]["look"]} for c in s.get("characters", []) if c in CHARS]
        shot_nsfw = bool(_ADULT_ROUTE_RE.search(full_prompt) or _ADULT_ROUTE_RE.search(s.get("action", "")) or _ADULT_ROUTE_RE.search(PROJECT.get("title", "")))
        job["nsfw"] = shot_nsfw
        # Smart per-shot routing using ONLY the models the user activated:
        # 1) Uploaded character/reference image -> image-capable models only (never T2V-only Wan 2.1)
        # 2) Explicit/NSFW text shot with Wan 2.1 + NSFW helper LoRAs on -> Wan 2.1 first, fast models as fallback
        # 3) General text-to-video or picture-first shot -> fastest enabled video model first
        if job.get("has_user_image"):
            if shot_nsfw and "wan_a14b" in enabled_engines and wan_a14b_lora_on:
                pref = ("wan_a14b", "ltx23", "kandinsky6", "anyid", "fastwan", "wan", "svd")
            else:
                pref = ("ltx23", "kandinsky6", "wan_a14b", "anyid", "fastwan", "wan", "svd")
            shot_engines = [e for e in pref if e in enabled_engines]
        elif shot_nsfw and "wan_a14b" in enabled_engines and wan_a14b_lora_on:
            pref = ("wan_a14b", "wan21", "ltx23", "kandinsky6", "fastwan", "wan", "anyid", "svd")
            shot_engines = [e for e in pref if e in enabled_engines]
        elif shot_nsfw and "wan21" in enabled_engines and wan21_loras_on:
            pref = ("wan21", "ltx23", "kandinsky6", "wan_a14b", "fastwan", "wan", "anyid", "svd")
            shot_engines = [e for e in pref if e in enabled_engines]
        elif not job.get("image"):
            pref = ("ltx23", "kandinsky6", "wan_a14b", "fastwan", "wan", "anyid", "wan21")
            shot_engines = [e for e in pref if e in enabled_engines]
        else:
            pref = ("ltx23", "kandinsky6", "wan_a14b", "fastwan", "wan", "anyid", "svd", "wan21")
            shot_engines = [e for e in pref if e in enabled_engines]
        job["engines"] = shot_engines
        job["wan21_ntm"] = bool(use("kaggle_wan21_ntm"))
        job["wan21_sexhelper"] = bool(use("kaggle_wan21_sexhelper"))
        job["wan_a14b_nsfw"] = wan_a14b_nsfw_on
        job["wan_a14b_anatomy"] = wan_a14b_anatomy_on
        job["wan_a14b_pussy"] = wan_a14b_pussy_on
        job["wan_a14b_sexhelper"] = wan_a14b_sexhelper_on
        if wan_a14b_nsfw_on:
            job["wan_a14b_lora_high_url"] = WAN22_A14B_HIGH_URL
            job["wan_a14b_lora_low_url"] = WAN22_A14B_LOW_URL
            job["wan_a14b_lora_weight"] = WAN22_A14B_WEIGHT
            job["wan_a14b_lora_trigger"] = WAN22_A14B_TRIGGER
        if wan_a14b_anatomy_on:
            job["wan_a14b_anatomy_high_url"] = WAN22_A14B_ANATOMY_HIGH_URL
            job["wan_a14b_anatomy_low_url"] = WAN22_A14B_ANATOMY_LOW_URL
            job["wan_a14b_anatomy_weight"] = WAN22_A14B_ANATOMY_WEIGHT
        if wan_a14b_pussy_on:
            job["wan_a14b_pussy_high_url"] = WAN22_A14B_PUSSY_HIGH_URL
            job["wan_a14b_pussy_low_url"] = WAN22_A14B_PUSSY_LOW_URL
            job["wan_a14b_pussy_weight"] = WAN22_A14B_PUSSY_WEIGHT
            job["wan_a14b_pussy_trigger"] = WAN22_A14B_PUSSY_TRIGGER
        if wan_a14b_sexhelper_on:
            job["wan_a14b_sexhelper_high_url"] = WAN22_A14B_SEX_HELPER_HIGH_URL
            job["wan_a14b_sexhelper_low_url"] = WAN22_A14B_SEX_HELPER_LOW_URL
            job["wan_a14b_sexhelper_weight"] = WAN22_A14B_SEX_HELPER_WEIGHT
        if WAN21_SEX_LORA_URL:
            job["wan21_sex_lora_url"] = WAN21_SEX_LORA_URL
        job["wan21_sex_lora_filename"] = WAN21_SEX_LORA_FILENAME
        job["ltx23_lora"] = bool(use("kaggle_ltx23_lora"))
        if job["ltx23_lora"]:
            job["ltx23_lora_url"] = LTX_LORA_URL
            job["ltx23_lora_weight"] = LTX_LORA_WEIGHT
        job["ltx23_hdr"] = bool(use("kaggle_ltx23_hdr"))
        if job["ltx23_hdr"]:
            job["ltx23_hdr_repo"] = LTX_HDR_LORA_REPO
            job["ltx23_hdr_file"] = LTX_HDR_LORA_FILE
            job["ltx23_hdr_weight"] = LTX_HDR_LORA_WEIGHT
        job["ltx23_sfb"] = bool(use("kaggle_ltx23_sfb"))
        if job["ltx23_sfb"]:
            job["ltx23_sfb_repo"] = LTX_SFB_LORA_REPO
            job["ltx23_sfb_weight"] = LTX_SFB_LORA_WEIGHT
            job["ltx23_sfb_trigger"] = LTX_SFB_LORA_TRIGGER
        job["ltx23_helper"] = bool(use("kaggle_ltx23_helper"))
        if job["ltx23_helper"]:
            job["ltx23_helper_repo"] = LTX_HELPER_LORA_REPO
            job["ltx23_helper_weight"] = LTX_HELPER_LORA_WEIGHT
        job["ltx23_motion"] = bool(use("kaggle_ltx23_motion"))
        if job["ltx23_motion"]:
            job["ltx23_motion_repo"] = LTX_MOTION_LORA_REPO
            job["ltx23_motion_weight"] = LTX_MOTION_LORA_WEIGHT
        if HF_TOKEN:
            job["hf_token"] = HF_TOKEN
        talkers = [n for n, k in (("latentsync", "kaggle_latentsync"), ("musetalk", "kaggle_musetalk"), ("wav2lip", "kaggle_talk"))
                   if use(k)]
        if TALK and talkers and (s.get("line") or "").strip() and sp in CHARS and sp in (s.get("characters") or []):
            job["talkers"] = talkers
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
                # A finished shot's live preview (owner's request, 2026-12-13): kept apart from the real results.
                pm = re.search(r"ARIN_PREVIEW(PIC)? (\d+) ([A-Za-z0-9+/=]+)", line)
                if pm:
                    try:
                        with open(f"s{pm.group(2)}.preview.{'jpg' if pm.group(1) else 'mp4'}", "wb") as f:
                            f.write(base64.b64decode(pm.group(3)))
                    except Exception as e:
                        log(f"kaggle ({user}) preview: {e}")
                    continue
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


def kaggle_find_runs(keys):
    """A run Arin lost track of is found again (owner's request, 2026-12-14: Arin gave up on a run that kept going on
    Kaggle and forgot it). For an account with no saved run: the shots it last uploaded for this film (their prompts
    still match the film's shots), when its arin-movie-job on Kaggle is running or has finished, are picked up — the
    clips are brought back instead of filming those shots again."""
    runs = load("kaggle_runs.json", {})
    for u, k in keys.items():
        if u in runs or u in ("modal", "custom"):
            continue
        tag = re.sub(r"[^A-Za-z0-9_-]", "_", u)
        # Only an upload Kaggle started a run from (fixed 2026-12-14: an upload whose run Kaggle refused made an older
        # run of another film look like this film's).
        if not os.path.exists(os.path.join(D, "kaggle_in", tag, "pushed")):
            continue
        jobs = load(os.path.join(D, "kaggle_in", tag, "jobs.json"), [])
        jobs = jobs if isinstance(jobs, list) else jobs.get("jobs", []) if isinstance(jobs, dict) else []
        ok_jobs = [j for j in jobs if isinstance(j, dict) and isinstance(j.get("i"), int) and j["i"] < len(SHOTS)
                   and j.get("prompt") in (shot_prompt(SHOTS[j["i"]]), motion_prompt(SHOTS[j["i"]]))]
        if not ok_jobs or len(ok_jobs) != len(jobs) or all(os.path.exists(f"s{j['i']}.raw.mp4") for j in jobs):
            continue
        _KT.user, _KT.key, _KT.err = u, k, ""
        ok, msg = kaggle(["kernels", "status", f"{u}/arin-movie-job"], 120)
        m = re.search(r'has status "([^"]+)"', msg) if ok else None
        if m and any(w in m.group(1).lower() for w in ("running", "queued", "complete")):
            kaggle_run_saved(u, {"kid": f"{u}/arin-movie-job", "jobs": jobs, "t": int(time.time())})
            say(f"Kaggle ({u}): found its run for shots " + ", ".join(str(j["i"] + 1) for j in jobs)
                + f" on Kaggle ({m.group(1).split('.')[-1].lower()}) — picking it up instead of filming them again")


def modal_env():
    return {**os.environ, "MODAL_TOKEN_ID": MODAL_ID, "MODAL_TOKEN_SECRET": MODAL_SECRET, "PYTHONUNBUFFERED": "1"}


def modal_fetch(run):
    """The clips the Modal run kept (volume arin-out, folder <run>), brought into the film. Returns how many."""
    out_dir = os.path.join(D, "modal_out", run)
    subprocess.run(["rm", "-rf", out_dir])
    os.makedirs(out_dir, exist_ok=True)
    r = subprocess.run(["python3", "-m", "modal", "volume", "get", "--force", "arin-out", run, out_dir],
                       capture_output=True, text=True, errors="replace", env=modal_env(), timeout=3600)
    log("modal volume get: " + (r.stdout + r.stderr)[-400:].replace("\n", " | "))
    got, rep_ = 0, {}
    for root, _, files in os.walk(out_dir):
        for f in files:
            if f == "report.json":
                rep_ = load(os.path.join(root, f), {})
            elif re.match(r"s\d+\.tts\.mp3$", f):
                os.replace(os.path.join(root, f), os.path.join(D, f.replace(".tts.mp3", ".mp3")))
            elif re.match(r"s\d+\.(raw|talk)\.mp4$", f) or (PICTURES == "kaggle" and re.match(r"s\d+\.jpg$", f)):
                os.replace(os.path.join(root, f), os.path.join(D, f))
                got += f.endswith(".mp4")
    if rep_.get("motion_by"):
        save("kaggle_motion_by.json", {**load("kaggle_motion_by.json", {}),
                                       **{k: v + " · Modal" for k, v in rep_["motion_by"].items()}})
    if rep_.get("talk_by"):
        save("kaggle_talk_by.json", {**load("kaggle_talk_by.json", {}), **rep_["talk_by"]})
    return got


def _active_model_label(jobs):
    """Returns a concise label of the actual video model(s) and LoRAs enabled for this batch."""
    names = {
        "ltx23": "LTX-2.3",
        "kandinsky6": "Kandinsky 6.0",
        "wan_a14b": "Wan 2.2 A14B",
        "wan21": "Wan 2.1 (1.3B)",
        "wan": "Wan 2.2",
        "fastwan": "FastWan 2.2",
        "anyid": "AnyID",
        "svd": "SVD",
    }
    engs = []
    for j in (jobs or []):
        for e in (j.get("engines") or []):
            if e not in engs:
                engs.append(e)
    if not engs:
        engs = [e for e in ("ltx23", "kandinsky6", "wan_a14b", "wan21", "wan", "fastwan", "anyid", "svd") if use("kaggle_" + e)]
    base = " / ".join(names.get(e, e) for e in engs) if engs else "Video model"
    loras = []
    if any(j.get("ltx23_lora") for j in (jobs or [])):
        loras.append("LTX Rora")
    if any(j.get("ltx23_hdr") for j in (jobs or [])):
        loras.append("IC-LoRA HDR")
    if any(j.get("ltx23_sfb") for j in (jobs or [])):
        loras.append("SFB LoRA")
    if any(j.get("ltx23_helper") for j in (jobs or [])):
        loras.append("Helper LoRA")
    if any(j.get("ltx23_motion") for j in (jobs or [])):
        loras.append("Motion LoRA")
    if any(j.get("wan21_ntm") or j.get("wan21_sexhelper") for j in (jobs or [])):
        loras.append("Wan 2.1 LoRA")
    if any(j.get("wan_a14b_nsfw") or j.get("wan_a14b_anatomy") or j.get("wan_a14b_pussy") or j.get("wan_a14b_sexhelper") for j in (jobs or [])):
        loras.append("Wan A14B LoRA")
    return f"{base} + {' + '.join(loras)}" if loras else base


def modal_run(jobs, resume=None):
    """Modal's share of the shots (owner's request, 2026-12-14): the Kaggle job on one L40S GPU. Same live progress and
    previews. A run that was stopped: its finished clips are brought back and the rest is filmed again."""
    user = "modal"
    if resume:
        got = modal_fetch(resume.get("run", "")) if resume.get("run") else 0
        kaggle_run_saved(user, None)
        say(f"Modal: {got} clip(s) from the run that was stopped brought back — the rest is filmed again.")
        return "more" if any(not os.path.exists(f"s{j['i']}.raw.mp4") for j in jobs) else "ok"
    inp = os.path.join(D, "modal_in")
    subprocess.run(["rm", "-rf", inp])
    os.makedirs(inp, exist_ok=True)
    for job in jobs:
        for k in ("image", "audio"):
            if job.get(k) and os.path.exists(job[k]):
                subprocess.run(["cp", job[k], os.path.join(inp, job[k])])
    with open(os.path.join(inp, "jobs.json"), "w") as f:
        json.dump(jobs, f)
    subprocess.run(["cp", TALK_OFFLINE, os.path.join(inp, "talk_offline.py")])
    subprocess.run(["cp", KAGGLE_JOB, os.path.join(inp, "job.py")])
    run = f"r{int(time.time())}"
    kaggle_run_saved(user, {"kid": f"modal:{run}", "run": run, "jobs": jobs, "t": int(time.time())})
    say(f"Modal: making {len(jobs)} moving shot(s) · by Modal ({_active_model_label(jobs)} on A100-80GB / H100) — shots " + ", ".join(str(j["i"] + 1) for j in jobs))
    with _KPROG_LOCK:
        _KPROG[user] = [0, len(jobs), ""]
    t0, last, tail = time.time(), 0.0, []
    p = subprocess.Popen(["python3", "-m", "modal", "run", MODAL_APP + "::main", "--inp", inp, "--run", run],
                         stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, errors="replace", env=modal_env(),
                         cwd=os.path.dirname(MODAL_APP))
    for line in p.stdout:
        tail = (tail + [line])[-60:]
        pm = re.search(r"ARIN_PREVIEW(PIC)? (\d+) ([A-Za-z0-9+/=]+)", line)
        if pm:
            try:
                with open(f"s{pm.group(2)}.preview.{'jpg' if pm.group(1) else 'mp4'}", "wb") as f:
                    f.write(base64.b64decode(pm.group(3)))
            except Exception as e:
                log(f"modal preview: {e}")
            continue
        m = re.search(r"ARIN_PROGRESS (\d+) (.*)", line)
        if m:
            with _KPROG_LOCK:
                _KPROG[user][0] = int(m.group(1))
                _KPROG[user][2] = m.group(2).strip()
            kaggle_progress_say(user)
        elif line.strip():
            log("modal: " + line.strip()[:300])
        if time.time() - last > 90:
            last = time.time()
            say(f"Modal: working on {len(jobs)} shot(s) · by Modal (A100-80GB / H100) — {int((time.time() - t0) / 60)} min so far")
    p.wait()
    with _KPROG_LOCK:
        _KPROG[user][0] = 100
    kaggle_progress_say(user)
    got = modal_fetch(run)
    kaggle_run_saved(user, None)
    say(f"Modal: {got} clip(s) back in Arin.")
    if got:
        return "more" if any(not os.path.exists(f"s{j['i']}.raw.mp4") for j in jobs) else "ok"
    text = "".join(tail).lower()
    for l in [l.strip() for l in tail if re.search(r"error|exception|credit|billing|limit|denied|token|unauthori", l, re.I)][-3:]:
        say("Modal: " + l[:220])
    if re.search(r"credit|billing|spend|payment|quota|limit reached|insufficient", text):
        return "quota"   # the free monthly credit is used up: rests, the other accounts take its shots
    # Ignore Hugging Face's harmless HF_TOKEN / unauthenticated warning when checking Modal auth.
    modal_err_text = re.sub(r".*hf[_ ]token.*|.*unauthenticated requests to the hf hub.*", "", text)
    if re.search(r"modal.*(token|unauthori|authenticat|not logged in)|invalid token|expired token|token.*(invalid|expired|refused|missing)", modal_err_text):
        return "auth"
    return "fail"


def custom_run(jobs):
    """Films shots via a user-configured Custom HTTP / RunPod / Yeta / OpenAI-compatible /v1/videos endpoint."""
    import base64, urllib.error, urllib.request
    from urllib.parse import parse_qs, urlparse, urlunparse
    user = "custom"
    label = CUSTOM_NAME or "Custom"
    hdrs = {
        "Content-Type": "application/json",
        "User-Agent": "Arin/1.94 (compatible; curl/8.0)",
    }
    if CUSTOM_KEY:
        hdrs["Authorization"] = f"Bearer {CUSTOM_KEY}"

    class _SafeRedirect(urllib.request.HTTPRedirectHandler):
        def redirect_request(self, req, fp, code, msg, headers, newurl):
            r = super().redirect_request(req, fp, code, msg, headers, newurl)
            if r is not None and urlparse(req.full_url).netloc.lower() != urlparse(newurl).netloc.lower():
                for k in list(r.headers.keys()):
                    if k.lower() == "authorization":
                        r.headers.pop(k, None)
                for k in list(r.unredirected_hdrs.keys()):
                    if k.lower() == "authorization":
                        r.unredirected_hdrs.pop(k, None)
            return r

    opener = urllib.request.build_opener(_SafeRedirect())
    parsed_url = urlparse(CUSTOM_URL)
    qparams = parse_qs(parsed_url.query)
    clean_path = parsed_url.path.rstrip("/")
    is_yeta_host = "yeta.ai" in parsed_url.netloc.lower()
    if is_yeta_host and not clean_path.lower().endswith("/videos"):
        clean_path = "/v1/videos" if clean_path in ("", "/v1") else (clean_path + "/videos")
    clean_url = urlunparse(parsed_url._replace(path=clean_path, query="", fragment="")).rstrip("/")
    is_runpod = "runpod.ai" in CUSTOM_URL.lower()
    is_v1_videos = is_yeta_host or clean_path.lower().endswith("/v1/videos")
    v_model = (qparams.get("model", ["seedance-2.0-fast"])[0] or "seedance-2.0-fast").strip()
    m_low = v_model.lower()
    req_res = (qparams.get("resolution", ["720p"])[0] or "720p").strip().lower()
    if any(k in m_low for k in ("seedance-2.0-mini", "seedance-2.0-fast", "seedance-2.5-flash")):
        v_res = req_res if req_res in ("480p", "720p") else "720p"
    elif any(k in m_low for k in ("happywan", "koray", "seahorse", "wan-")):
        v_res = req_res if req_res in ("480p", "720p", "1080p") else "720p"
    else:
        v_res = req_res if req_res in ("480p", "720p", "1080p", "4k") else "720p"
    try:
        raw_secs = int(qparams.get("seconds", ["5"])[0])
    except Exception:
        raw_secs = 5
    if "seedance-2.0" in m_low:
        v_secs = max(4, min(15, raw_secs))
    elif "seedance-2.5" in m_low:
        v_secs = max(4, min(30, raw_secs))
    else:
        v_secs = max(2, min(30, raw_secs))

    say(f"{label}: making {len(jobs)} moving shot(s) ({v_model if is_v1_videos else _active_model_label(jobs)}) via {clean_url}")
    with _KPROG_LOCK:
        _KPROG[user] = [0, len(jobs), ""]
    got = 0

    def _extract_vurl(obj):
        if not isinstance(obj, dict):
            return None
        for k in ("video_url", "url", "download_url"):
            val = obj.get(k)
            if isinstance(val, str) and val.startswith(("http://", "https://")):
                return val
        for nest in ("output", "data", "video", "result"):
            sub = obj.get(nest)
            if isinstance(sub, dict):
                found = _extract_vurl(sub)
                if found:
                    return found
        return None

    for idx, j in enumerate(jobs):
        shot_i = j["i"]
        out_mp4 = f"s{shot_i}.raw.mp4"
        say(f"{label}: filming shot {shot_i + 1} ({idx + 1}/{len(jobs)})…")
        if is_v1_videos:
            full_prompt = " ".join(p for p in [j.get("prompt", "").strip(), j.get("motion_prompt", "").strip()] if p)
            body = {
                "model": v_model,
                "prompt": full_prompt,
                "seconds": v_secs,
                "resolution": v_res,
                "metadata": {"ratio": "9:16" if j.get("vertical") else "16:9"},
            }
            try:
                try:
                    req_obj = urllib.request.Request(clean_url, data=json.dumps(body).encode("utf-8"), headers=hdrs, method="POST")
                    with opener.open(req_obj, timeout=180) as resp:
                        data = json.loads(resp.read().decode("utf-8", errors="replace"))
                except urllib.error.HTTPError as he:
                    err_txt = ""
                    try:
                        err_txt = he.read().decode("utf-8", errors="replace")
                    except Exception:
                        pass
                    if he.code == 400 and any(k in err_txt.lower() for k in ("metadata", "unknown field", "unexpected", "ratio")):
                        fallback_body = {"model": v_model, "prompt": full_prompt, "seconds": v_secs, "resolution": v_res}
                        req_obj = urllib.request.Request(clean_url, data=json.dumps(fallback_body).encode("utf-8"), headers=hdrs, method="POST")
                        with opener.open(req_obj, timeout=180) as resp:
                            data = json.loads(resp.read().decode("utf-8", errors="replace"))
                    else:
                        say(f"{label}: shot {shot_i + 1} failed — HTTP {he.code} {err_txt[:200] or he.reason}")
                        data = None
                if isinstance(data, dict):
                    task_id = data.get("id") or (data.get("data", {}) if isinstance(data.get("data"), dict) else {}).get("id")
                    if not task_id:
                        say(f"{label}: shot {shot_i + 1} returned no task id — {str(data)[:180]}")
                    else:
                        status_url = f"{clean_url}/{task_id}"
                        status = str(data.get("status") or "").lower()
                        for _ in range(180):
                            if status in ("completed", "succeeded", "done", "failed", "error", "cancelled", "canceled", "expired"):
                                break
                            time.sleep(6)
                            sreq = urllib.request.Request(status_url, headers=hdrs, method="GET")
                            with opener.open(sreq, timeout=60) as sresp:
                                data = json.loads(sresp.read().decode("utf-8", errors="replace"))
                            status = str(data.get("status") or "").lower()
                        if status in ("completed", "succeeded", "done"):
                            dl_url = _extract_vurl(data) or f"{status_url}/content"
                            dl_hdrs = hdrs if (CUSTOM_KEY and urlparse(clean_url).netloc.lower() == urlparse(dl_url).netloc.lower()) else {"User-Agent": hdrs["User-Agent"]}
                            vreq = urllib.request.Request(dl_url, headers=dl_hdrs, method="GET")
                            with opener.open(vreq, timeout=600) as vresp:
                                with open(out_mp4, "wb") as f:
                                    f.write(vresp.read())
                            if (probe(out_mp4) or (0, False))[1]:
                                got += 1
                                by = load("kaggle_motion_by.json", {})
                                by[str(shot_i)] = label
                                save("kaggle_motion_by.json", by)
                            else:
                                say(f"{label}: shot {shot_i + 1} returned no playable video")
                        else:
                            say(f"{label}: shot {shot_i + 1} {status or 'failed'} — {str(data)[:180]}")
            except urllib.error.HTTPError as e:
                err_txt = ""
                try:
                    err_txt = e.read().decode("utf-8", errors="replace")[:200]
                except Exception:
                    pass
                say(f"{label}: shot {shot_i + 1} failed — HTTP {e.code} {err_txt or e.reason}")
            except Exception as e:
                say(f"{label}: shot {shot_i + 1} failed — {str(e)[:180]}")
            finally:
                with _KPROG_LOCK:
                    _KPROG[user][0] = int(((idx + 1) * 100) / max(1, len(jobs)))
                kaggle_progress_say(user)
            continue
        payload = {
            "prompt": j.get("prompt", ""),
            "motion_prompt": j.get("motion_prompt", ""),
            "vertical": bool(j.get("vertical")),
            "width": 512 if j.get("vertical") else 832,
            "height": 832 if j.get("vertical") else 512,
            "seed": j.get("seed"),
            "engines": j.get("engines", []),
            "ltx23_lora": bool(j.get("ltx23_lora")),
            "ltx23_lora_url": j.get("ltx23_lora_url", ""),
            "ltx23_lora_weight": j.get("ltx23_lora_weight", 0.8),
            "ltx23_hdr": bool(j.get("ltx23_hdr")),
            "ltx23_sfb": bool(j.get("ltx23_sfb")),
            "ltx23_helper": bool(j.get("ltx23_helper")),
            "ltx23_motion": bool(j.get("ltx23_motion")),
        }
        img_path = j.get("image")
        if img_path and os.path.exists(img_path):
            with open(img_path, "rb") as imf:
                payload["image_base64"] = base64.b64encode(imf.read()).decode("ascii")
        body = {"input": payload} if is_runpod else payload
        try:
            req_obj = urllib.request.Request(CUSTOM_URL, data=json.dumps(body).encode("utf-8"), headers=hdrs, method="POST")
            with urllib.request.urlopen(req_obj, timeout=900) as resp:
                ctype = (resp.headers.get("Content-Type") or "").lower()
                raw_body = resp.read()
            saved = False
            if "video/" in ctype or (raw_body[:16].find(b"ftyp") != -1):
                with open(out_mp4, "wb") as f:
                    f.write(raw_body)
                saved = True
            else:
                data = json.loads(raw_body.decode("utf-8", errors="replace"))
                # Support RunPod async /run polling via /status/<id>
                if isinstance(data, dict) and data.get("id") and data.get("status") in ("IN_QUEUE", "IN_PROGRESS") and is_runpod:
                    status_url = re.sub(r"/run(sync)?/?$", "", CUSTOM_URL.rstrip("/")) + f"/status/{data['id']}"
                    for _ in range(180):
                        time.sleep(5)
                        sreq = urllib.request.Request(status_url, headers=hdrs, method="GET")
                        with urllib.request.urlopen(sreq, timeout=60) as sresp:
                            data = json.loads(sresp.read().decode("utf-8", errors="replace"))
                        if data.get("status") in ("COMPLETED", "FAILED", "CANCELLED", "TIMED_OUT"):
                            break
                out_obj = data.get("output") if isinstance(data, dict) and isinstance(data.get("output"), dict) else data
                v_url = None
                v_b64 = None
                if isinstance(out_obj, dict):
                    v_url = out_obj.get("video_url") or out_obj.get("url")
                    v_b64 = out_obj.get("video_base64") or out_obj.get("video")
                elif isinstance(out_obj, str) and out_obj.startswith(("http://", "https://")):
                    v_url = out_obj
                if v_url:
                    vhdrs = hdrs if (CUSTOM_KEY and CUSTOM_URL.split("/")[2] in v_url) else {}
                    vreq = urllib.request.Request(v_url, headers=vhdrs, method="GET")
                    with urllib.request.urlopen(vreq, timeout=600) as vresp:
                        with open(out_mp4, "wb") as f:
                            f.write(vresp.read())
                    saved = True
                elif v_b64:
                    raw = base64.b64decode(v_b64.split(",", 1)[-1])
                    with open(out_mp4, "wb") as f:
                        f.write(raw)
                    saved = True
            if saved and (probe(out_mp4) or (0, False))[1]:
                got += 1
                by = load("kaggle_motion_by.json", {})
                by[str(shot_i)] = label
                save("kaggle_motion_by.json", by)
            else:
                say(f"{label}: shot {shot_i + 1} returned no playable video")
        except Exception as e:
            say(f"{label}: shot {shot_i + 1} failed — {str(e)[:180]}")
        with _KPROG_LOCK:
            _KPROG[user][0] = int(((idx + 1) * 100) / max(1, len(jobs)))
        kaggle_progress_say(user)
    say(f"{label}: {got} clip(s) back in Arin.")
    if got:
        return "more" if any(not os.path.exists(f"s{j['i']}.raw.mp4") for j in jobs) else "ok"
    return "fail"


def _kaggle_account(user, key, jobs, results, resume=None):
    """One account's share of the shots, in its own thread."""
    _KT.user, _KT.key, _KT.err = user, key, ""
    if user == "modal":
        try:
            results[user] = (modal_run(jobs, resume), "")
        except Exception as e:
            log(f"modal crashed: {e}")
            say(f"Modal: something went wrong in Arin's Modal step — {str(e)[:200]}")
            results[user] = ("fail", str(e))
        return
    if user == "custom":
        try:
            results[user] = (custom_run(jobs), "")
        except Exception as e:
            log(f"custom service crashed: {e}")
            say(f"{CUSTOM_NAME}: something went wrong — {str(e)[:200]}")
            results[user] = ("fail", str(e))
        return
    try:
        # Arin already checked the token and saved the real username; only a name that can't be one is looked up.
        if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_-]*", user):
            real = kaggle_whoami()
            if real:
                _KT.user = real
        results[user] = (kaggle_run(jobs, resume), _kerr())
    except Exception as e:
        log(f"kaggle ({user}) crashed: {e}")
        say(f"Kaggle ({user}): something went wrong in Arin's Kaggle step — {str(e)[:200]}")   # shown, not only logged
        results[user] = ("fail", str(e))


def kaggle_pass(state):
    """The shots are split between all the Modal/Kaggle accounts that can work, and they all film at the same time.
    An account whose weekly GPU time is used up (or whose token is refused) rests; its shots go to the others."""
    if not KAGGLE:
        return
    if not kaggle_ready():
        say("Kaggle: couldn't set up its tools — the shots are made the other ways.")
        return
    rested = load("kaggle_accounts.json", {})
    # Runs that were still going on Kaggle when the film was stopped: waited for and brought back, not sent again.
    keys = dict(KAGGLE_ACCOUNTS)
    # A run filming pictures that were just thrown away (drawn by a model switched off now) isn't picked up: its clips
    # would bring those pictures back (owner's rule, 2026-12-13). Its shots are made again.
    for u, r in list(load("kaggle_runs.json", {}).items()):
        gone = [j["i"] + 1 for j in r.get("jobs") or [] if j.get("image") and not os.path.exists(j["image"])]
        if gone:
            kaggle_run_saved(u, None)
            say(f"Kaggle ({u}): not picking up its run — it was filming the old picture(s) of shot(s) "
                + ", ".join(map(str, gone)) + "; they're made again")
    kaggle_find_runs(keys)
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
        # The real reason for each account (owner's request, 2026-12-13), not only "no free GPU time".
        whys = load("kaggle_rest_why.json", {})
        resting = [f"{u} rests {max(1, round((rested[u] - time.time()) / 3600))} h more"
                   + (f" ({whys[u]})" if whys.get(u) else "") for u, _ in KAGGLE_ACCOUNTS if time.time() < rested.get(u, 0)]
        say("Kaggle: no account can film now — " + ("; ".join(resting) if resting else "no free GPU time left this week")
            + " — the shots are made the other ways.")
    jobs = kaggle_prepare(kaggle_todo(state)) if working else []
    waited = 0
    while jobs and working:
        n = min(len(working), len(jobs))
        # Whole scenes to one account (owner's request, 2026-12-14: each shot continues from the one before in its
        # scene), the scenes spread evenly over the accounts.
        scenes = []
        for j in jobs:
            if scenes and scenes[-1][-1].get("scene") == j.get("scene") and scenes[-1][-1]["i"] + 1 == j["i"]:
                scenes[-1].append(j)
            else:
                scenes.append([j])
        share = [[] for _ in range(n)]
        for sc in scenes:
            min(share, key=len).extend(sc)
        share = [sorted(p, key=lambda j: j["i"]) for p in share]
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
        still, busy = [], []
        for user, key in working:
            result, err = results.get(user, ("idle", ""))
            if result in ("quota", "auth", "new"):   # "new": too new for Kaggle to run notebooks — rests a day like quota
                rested[user] = time.time() + (7 * 24 * 3600 if result == "auth" else 24 * 3600)
                save("kaggle_accounts.json", rested)
                rest_why(user, "its token was refused" if result == "auth" else
                         "Kaggle says it's too new to run notebooks" if result == "new" else "its free GPU time is used up")
                say(f"Kaggle account {user}: " + ("its token was refused" if result == "auth" else
                    "Kaggle says it's too new to run notebooks yet — it rests for a day" if result == "new" else
                    "its free GPU time is used up")
                    + (f" ({err[:160]})" if err else "")
                    + (" — its shots go to the other accounts." if jobs and len(working) > 1 else "."))
            elif result == "busy":
                busy.append((user, key))    # its 2 GPU slots are taken by earlier runs: its shots go to the others
            elif result != "fail":
                still.append((user, key))   # this account worked: it can take more shots
        working = kaggle_with_gpu(still, rested) if jobs else still   # one that just ran out hands its shots on
        if jobs and not working and busy:
            # Every account left is busy (owner's request, 2026-12-13): wait for a free slot and try again.
            waited += 300
            if waited > 12 * 3600:
                break
            say(f"Kaggle: {', '.join(u for u, _ in busy)} — both GPU slots are busy with earlier runs. Trying again in "
                "5 min (cancel the old runs on kaggle.com to start sooner).")
            time.sleep(300)
            working = kaggle_with_gpu(busy, rested)
            continue
        if len(jobs) == before:
            break   # nothing came back this round: the rest of the shots are made the other ways
    # Every account tried (or resting): the rest of the shots are made the other ways.


class ticking:
    """While a slow step runs, a line every 20 s with the time so far (owner's request, 2026-12-13): never a silent wait."""
    def __init__(self, what):
        self.what, self.stop = what, threading.Event()

    def __enter__(self):
        t0 = time.time()

        def tick():
            while not self.stop.wait(20):
                sec = int(time.time() - t0)
                say(f"{self.what} — {sec // 60} min {sec % 60:02d} s so far")
        threading.Thread(target=tick, daemon=True).start()
        return self

    def __exit__(self, *a):
        self.stop.set()


def kaggle_dataset(ref=None):
    """This account's upload dataset, remembered in the account's own folder for the next films. Owner's screenshot
    2026-12-13: Kaggle said the name "arin-movie-input" was already taken by a dataset of the account that it couldn't
    find to add to, so the shots go up under the next free name (arin-movie-input-2…), kept from then on."""
    f = os.path.join(_khome(), "dataset")
    if ref:
        with open(f, "w") as fh:
            fh.write(ref)
        return ref
    try:
        r = open(f).read().strip()
        if r.startswith(_kuser() + "/"):
            return r
    except Exception:
        pass
    return f"{_kuser()}/arin-movie-input"


def kaggle_upload(inp, ds):
    """Puts the shots on Kaggle in this account's dataset. Returns (worked, why not, everything the tool said, dataset).
    Fixed 2026-12-13 (owner's screenshot: "couldn't upload the shots (The resource was not found…)"): a new version was
    always tried first, even of a dataset that wasn't there yet, and the new dataset tried after it was handed that failed
    try's file tokens. Now Kaggle is asked first whether the dataset is there, each try uploads afresh, and the reason
    shown is Kaggle's own answer for each try. A name Kaggle says is already taken: the next free name (at most 3 a run)."""
    user = ds.split("/", 1)[0]
    names = list(dict.fromkeys([ds] + [f"{user}/arin-movie-input-{k}" for k in range(2, 6)]))[:3]
    why, said = [], []
    for ref in names:
        with open(os.path.join(inp, "dataset-metadata.json"), "w") as f:
            json.dump({"title": ref.split("/", 1)[1], "id": ref, "licenses": [{"name": "CC0-1.0"}]}, f)
        there, _ = kaggle(["datasets", "status", ref], 120)
        taken = False
        for step in (["version", "create"] if there else ["create"]):
            args = (["datasets", "version", "-p", inp, "-m", "Arin movie shots", "-r", "skip"] if step == "version"
                    else ["datasets", "create", "-p", inp, "-r", "skip"])
            ok, msg = kaggle(args, 1800, fresh=True)
            said.append(msg)
            lines = [l.strip() for l in msg.splitlines() if l.strip()]
            # The tool prints "Dataset version creation error" / "Dataset creation error" but still exits 0.
            bad = next((l for l in lines if "error" in l.lower()), "") if ok else ""
            if ok and not bad:
                # The name as Kaggle keeps it: the address it answers with.
                m = re.search(r"kaggle\.com/(?:datasets/)?([A-Za-z0-9_-]+/[A-Za-z0-9_-]+)", msg)
                real = m.group(1) if m and m.group(1).split("/")[0] == user else ref
                if real != ds:
                    say(f"Kaggle ({user}): the name {ds.split('/', 1)[1]} is taken on Kaggle — the shots went up as "
                        f"{real.split('/', 1)[1]}, kept for the next films")
                return True, "", msg, kaggle_dataset(real)
            reason = bad or _kerr() or (lines[-1] if lines else "no answer from Kaggle")
            why.append(ref.split("/", 1)[1] + (", new version: " if step == "version" else ", new dataset: ") + reason[:150])
            low = (reason + " " + msg).lower()
            taken = "already in use" in low
            # A new dataset only when the one Kaggle reported isn't found after all.
            if step == "version" and not re.search(r"not ?found|\b404\b", low):
                break
        if not taken:
            break   # not a name Kaggle says is taken: another name wouldn't help
    return False, "; ".join(why), "\n".join(said), ds


def kaggle_run(jobs, resume=None):
    """Sends this account's shots to Kaggle in one run and brings back their moving/speaking clips.
    Returns "nothing", "ok", "more" (some shots still to do), "quota", "auth", "new" (account too new), "busy" or "fail"."""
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
    ds = kaggle_dataset()   # this account's upload dataset; its metadata is written for each name tried
    say(f"Kaggle ({user}): uploading {len(jobs)} shot(s)…")
    with ticking(f"Kaggle ({user}): uploading {len(jobs)} shot(s)"):
        ok, why, msg, ds = kaggle_upload(inp, ds)
    if not ok:
        low = msg.lower()
        if "401" in low or "unauthenticated" in low or "authentication required" in low or "unauthorized" in low:
            return "auth"
        say(f"Kaggle ({user}): couldn't upload the shots ({why}).")
        return "fail"
    t1 = time.time()
    refused = 0
    for _ in range(60):   # the new files are processed before a notebook can read them
        ok, msg = kaggle(["datasets", "status", ds], 120)
        if "ready" in msg.lower():
            break
        # Kaggle can refuse to report the status (403 Forbidden / "You don't have access", owner's log 2026-12-13)
        # although the upload worked: then a minute for Kaggle to process it, and the run starts anyway.
        if any(k in msg.lower() for k in ("403", "forbidden", "don't have access", "404", "not found")):
            refused += 1
            if refused >= 2:
                say(f"Kaggle ({user}): Kaggle won't report the upload's status ({(msg.strip().splitlines() or ['403'])[-1][:60]}) — "
                    "giving it a minute to process, then starting")
                time.sleep(60)
                break
        sec = int(time.time() - t1)
        say(f"Kaggle ({user}): waiting for Kaggle to get the upload ready — {sec // 60} min {sec % 60:02d} s so far "
            f"(Kaggle says: {(msg.strip().splitlines() or ['nothing'])[-1][:80]})")
        time.sleep(20)
    kd = os.path.join(D, "kaggle_kernel", tag)
    os.makedirs(kd, exist_ok=True)
    subprocess.run(["cp", KAGGLE_JOB, os.path.join(kd, "job.py")])
    ds_sources = [ds]
    if use("kaggle_ltx23"):
        _cache_ds = f"{user}/arin-ltx23-cache"
        _cok, _cmsg = kaggle(["datasets", "status", _cache_ds], 30)
        if _cok and "ready" in _cmsg.lower():
            ds_sources.append(_cache_ds)
            say(f"Kaggle ({user}): attaching saved LTX-2.3 cache dataset ({_cache_ds}) — skipping model download")
    with open(os.path.join(kd, "kernel-metadata.json"), "w") as f:
        json.dump({"id": kid, "title": "arin-movie-job", "code_file": "job.py", "language": "python",
                   "kernel_type": "script", "is_private": True, "enable_gpu": True, "enable_internet": True,
                   "dataset_sources": ds_sources, "competition_sources": [], "kernel_sources": []}, f)
    say(f"Kaggle: making {len(jobs)} moving shot(s) · by Kaggle ({user}, {_active_model_label(jobs)} on free T4 GPUs) — this takes a while…")
    with ticking(f"Kaggle ({user}): starting the run on Kaggle's GPU"):
        ok, msg = kaggle(["kernels", "push", "-p", kd, "--accelerator", "NvidiaTeslaT4"], 600)
    if ok and "not valid dataset sources" in msg.lower():   # the run would start with nothing to read
        ok = False
        say(f"Kaggle ({user}): the upload isn't on Kaggle, so the run would have nothing to read — not started")
    if ok and "push error" in msg.lower():   # printed, but the tool still exits 0
        ok = False
        say(f"Kaggle ({user}): Kaggle refused to start the run — {(msg.strip().splitlines() or [''])[-1][:200]}")
    if not ok:
        low = msg.lower()
        if "quota" in low or "exceed" in low:
            return "quota"
        if "401" in low or "unauthenticated" in low or "unauthorized" in low:
            return "auth"
        if "session count" in low:
            return "busy"   # "Maximum batch GPU session count of 2 reached": earlier runs hold both slots (2026-12-13)
        if "too new" in low:
            return "new"   # Kaggle doesn't let a brand-new account run notebooks yet (owner's screenshot, 2026-12-13)
        why = "phone verification is needed on kaggle.com for GPUs and internet" if "verif" in low or "phone" in low \
            else msg.strip()[-120:]
        say(f"Kaggle ({user}): couldn't start ({why}).")
        return "auth" if "verif" in low or "phone" in low else "fail"
    kaggle_run_saved(user, {"kid": kid, "jobs": jobs, "t": int(time.time())})
    # Kaggle started a run from this upload (2026-12-14): only then can a lost run be picked up again.
    with open(os.path.join(inp, "pushed"), "w") as f:
        f.write(str(int(time.time())))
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
            # Only Kaggle's own answer ends the wait (fixed 2026-12-14, owner's screenshot: a status check that failed
            # once, e.g. the phone's network dropping, has "error" in it and ended a run still going on Kaggle).
            m = re.search(r'has status "([^"]+)"', msg) if ok else None
            if m:
                status = msg.lower()
            mins = int((time.time() - t0) / 60)
            if m and "queued" in m.group(1).lower():   # Kaggle hasn't given it a GPU yet (owner's request, 2026-12-14)
                say(f"Kaggle: {len(jobs)} shot(s) queued on Kaggle ({user}), waiting for a free GPU — {mins} min so far")
            else:
                say(f"Kaggle: working on {len(jobs)} shot(s) · by Kaggle ({user}) — {mins} min so far")
            if m and any(k in m.group(1).lower() for k in ("complete", "error", "cancel")):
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
    say(f"Kaggle ({user}): the run ended (Kaggle says: {(status.strip().splitlines() or ['no status'])[-1][:120]})")
    rep_ = load(os.path.join(out_dir, "report.json"), {})
    if rep_.get("motion_by"):
        save("kaggle_motion_by.json", {**load("kaggle_motion_by.json", {}), **rep_["motion_by"]})
    if rep_.get("talk_by"):
        save("kaggle_talk_by.json", {**load("kaggle_talk_by.json", {}), **rep_["talk_by"]})
    got = 0
    for f in os.listdir(out_dir):
        if re.match(r"s\d+\.tts\.mp3$", f):
            os.replace(os.path.join(out_dir, f), os.path.join(D, f.replace(".tts.mp3", ".mp3")))
        elif re.match(r"s\d+\.(raw|talk)\.mp4$", f) or (PICTURES == "kaggle" and re.match(r"s\d+\.jpg$", f)):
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
    if MODE == "motion" and not (TOKENS and SPACE and use("hf_motion")) and not (use("wan_motion")):
        say("Add a Hugging Face token first to get real motion.")
    # A picture drawn by a model switched off now is made again (owner's rule, 2026-12-13); filmed shots keep theirs.
    for k in range(n):
        rec = state.get(str(k), {})
        if rec.get("status") in ("motion", "talk") and (probe(f"s{k}.mp4") or (0, 0))[1]:
            continue
        if drop_off_picture(k):
            state.pop(str(k), None)
    save("state.json", state)
    if CUSTOM or use("kaggle_ltx23") or use("kaggle_kandinsky6") or use("kaggle_wan_a14b") or use("kaggle_wan21") or use("kaggle_wan") or use("kaggle_fastwan") or use("kaggle_anyid") or use("kaggle_svd"):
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
        if drop_card(i):
            state.pop(key, None)
        rec = state.get(key, {})
        done = rec.get("status") in ("motion", "still", "talk") and (probe(f"s{i}.mp4") or (0, 0))[1]
        if rec.get("status") == "still" and (CUSTOM or any(use(k) for k in ("kaggle_ltx23", "kaggle_kandinsky6", "kaggle_wan_a14b", "kaggle_wan21", "kaggle_wan", "kaggle_fastwan", "kaggle_anyid", "kaggle_svd", "hf_motion", "wan_motion"))):
            done = False   # real motion only (owner's rule, 2026-12-13): an earlier still shot is made to move now
        if done and not (MODE == "motion" and rec["status"] == "still" and (CUSTOM or (use("hf_motion") and gpu_available()) or use("wan_motion") or use("kaggle_ltx23") or use("kaggle_kandinsky6") or use("kaggle_wan_a14b") or use("kaggle_wan21"))):
            continue

        say(f"Shot {i + 1}/{n}: picture · by " + ("Perchance" if PICTURES == "perchance" else
            "Kaggle (Wan 2.2)" if PICTURES == "kaggle" and os.path.exists(f"s{i}.raw.mp4") else
            # who really drew a picture made earlier (it said "Perchance" for every one, 2026-12-13)
            PIC_NAMES.get(load("pic_by.json", {}).get(str(i)), "an earlier run") if os.path.exists(f"s{i}.jpg") else
            "Pollinations (Flux)" if use("pollinations") else
            "the phone (Wan 2.2 Turbo)" if use("wan_pic") else "no picture model switched on"))
        if not get_image(i, s) and not no_picture_shot(i, s):
            # The real reason (2026-12-13): filmed from the text on Kaggle, a missing shot means Kaggle sent no clip back.
            cloud_lbl = CUSTOM_NAME if (CUSTOM and KAGGLE_ACCOUNTS == [("custom", CUSTOM_NAME)]) else "Modal" if (MODAL and KAGGLE_ACCOUNTS == [("modal", "modal")]) else "Kaggle"
            state[key] = {"status": "failed", "reason": f"{cloud_lbl} sent back no clip (see the {cloud_lbl} lines above)"
                          if PICTURES == "kaggle" else "image provider failed"}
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
            kby = load('kaggle_motion_by.json', {}).get(str(i))
            say(f"Shot {i + 1}/{n}: real motion · by " + ((kby if kby == CUSTOM_NAME else f"Kaggle ({kby})") if kby else "Kaggle (Wan 2.1/2.2)" if KAGGLE and not (use("wan_motion"))
                else f"the phone ({PHONE_NAME})") + " — made earlier")
        fails = 0
        hf_video_ok = HF_ON and (use("hf_motion") or any(use(k) for k in ("kaggle_ltx23", "kaggle_kandinsky6", "kaggle_wan_a14b", "kaggle_wan21", "kaggle_wan", "kaggle_fastwan", "kaggle_anyid", "kaggle_svd")))
        while not motion and fails < MAX_MOTION_TRIES and hf_video_ok and gpu_available():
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

        # Offline (or Both, when online couldn't): the phone makes the moving shot itself (Wan 2.1 1.3B + helper LoRAs
        # when on, else Wan 2.2 Turbo).
        if not motion and use("wan_motion"):
            say(f"Shot {i + 1}/{n}: real motion · by the phone (Wan 2.2 Turbo, offline)")
            motion = offline_motion(i, s)
            if not motion:
                say(f"Shot {i + 1}/{n}: the phone couldn't make it move — it gets a camera move over the picture")

        # Real motion only (owner's rule, 2026-12-13): with a video model switched on, a shot no video model could move yet
        # is never put in the film as a still picture — it's kept for Resume, which tries the video models again.
        if not motion and MODE != "motion" and (CUSTOM or any(use(k) for k in ("kaggle_ltx23", "kaggle_kandinsky6", "kaggle_wan_a14b", "kaggle_wan21", "kaggle_wan", "kaggle_fastwan", "kaggle_anyid", "kaggle_svd", "hf_motion", "wan_motion"))):
            state[key] = {"status": "failed", "reason": "no real motion yet"}
            save("state.json", state)
            say(f"Shot {i + 1}/{n}: no real motion yet — kept out of the film (never as a still picture); Resume tries the video models again")
            continue

        # The character speaks the line (lip-sync) — on its moving shot when there is one, else on the picture.
        sp = s.get("speaker", "")
        if (MODE != "motion" and TALK and (s.get("line") or "").strip() and sp in CHARS
                and sp in (s.get("characters") or []) and (probe(f"s{i}.mp3") or (0,))[0] > 0.3):
            talked = bool((probe(f"s{i}.talk.mp4") or (0, False))[1])   # spoken on Kaggle already
            if talked:
                say(f"Shot {i + 1}/{n}: {CHARS[sp].get('name', 'character')} speaking · by Kaggle "
                    f"({load('kaggle_talk_by.json', {}).get(str(i), 'Wav2Lip + GFPGAN')}) — made earlier")
            who = CHARS[sp].get("name", "character")
            where = ((s.get("positions") or {}).get(sp) or "center").lower()
            where = "left" if "left" in where else "right" if "right" in where else "center"
            if motion and not talked and use("wav2lip"):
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
            if not talked and use("wav2lip"):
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
        # Why no shot finished, plainly (owner's request, 2026-12-13), instead of a guess about the connection.
        why = {}
        for i in range(n):
            r = state.get(str(i), {}).get("reason") or "not made"
            why[r] = why.get(r, 0) + 1
        say("No finished shot: " + ", ".join(f"{r} ({c} shot{'s' if c > 1 else ''})" for r, c in why.items()) +
            ("" if any(use(k) for k in ("perchance", "pollinations", "kaggle_pic", "wan_pic", "kaggle_ltx23", "kaggle_kandinsky6", "kaggle_wan_a14b", "kaggle_wan21", "kaggle_wan", "kaggle_fastwan", "kaggle_anyid")) else
             " — no picture model switched on"))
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
