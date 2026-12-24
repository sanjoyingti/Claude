#!/usr/bin/env python3
"""
Arin Movie Maker — a shot's picture becomes a moving clip OFFLINE on the phone (owner's request, 2026-12-13):
Wan 2.2 TI2V 5B Turbo (image+text-to-video from the shot's picture, distilled to 4 steps) and Wan 2.1 T2V-1.3B with two
NSFW helper LoRAs (wan2.1 1.3b female anatomy, trigger word NTM, and Sex helper for NSFW Wan 1.3b v0.4), run by
stable-diffusion.cpp on the phone's CPU, in Arin's Linux. No GPU, no token, no internet after the one-time setup.

    python3 movie-video-offline.py <home> <picture> <prompt> <out.mp4> <wide|vertical> [seed]
    python3 movie-video-offline.py <home> --picture <prompt> <out.jpg> <wide|vertical> [seed]   (a picture from text)
    python3 movie-video-offline.py <home> --download [all|wan22]   (one-time setup: engine + models, progress)
    python3 movie-video-offline.py <home> --check [all|wan22]      (prints ARIN_READY when everything is there)

Wan 2.1 1.3B and its helper LoRAs are cloud-only in this build. The phone offline downloader offers Wan 2.2 Turbo only.

<home> keeps the engine and the models (built/downloaded once, about 11 GB in all):
  - stable-diffusion.cpp at a fixed version (git, cmake, g++ are installed if missing)
  - Wan2.2-TI2V-5B-Turbo Q4_K_M (hum-ma/Wan2.2-TI2V-5B-Turbo-GGUF, Apache-2.0)
  - UMT5-XXL text encoder Q4_K_M (city96/umt5-xxl-encoder-gguf, Apache-2.0) — shared by both
  - Wan 2.2 VAE (Comfy-Org/Wan_2.2_ComfyUI_Repackaged)
Models are memory-mapped, so the phone reads them from storage as needed instead of holding all of them in memory.

Settings (environment, all optional): ARIN_OFFLINE_FRAMES (49), ARIN_OFFLINE_THREADS (all cores),

Lines starting with "ARIN_STATUS " say what it's doing; "ARIN_PROGRESS <step> <done> <total> <name>" give the real
progress of the setup (step = build or download; bytes for downloads, percent for the build). Exit code 0 on success, else 1.
"""
import os
import re
import shutil
import subprocess
import sys
import time

SDCPP_REPO = "https://github.com/leejet/stable-diffusion.cpp"
SDCPP_COMMIT = "da52b0f"   # the version this script was tested with
# The same engine version, built ready for phones (Linux ARM64): compiling it on the phone ran out of RAM (2026-12-13).
PREBUILT = "https://github.com/sanjoyingti/Claude/raw/arin-engine/sd-cli-linux-arm64-" + SDCPP_COMMIT
HF = "https://huggingface.co/{}/resolve/main/{}"
# Two offline moving-shot models, each its own file set in <home>/models (umt5.gguf is shared).
MODELS = {   # "wan22": Wan 2.2 Turbo (image+text-to-video from the shot's picture)
    "turbo.gguf": HF.format("hum-ma/Wan2.2-TI2V-5B-Turbo-GGUF", "Wan2_2-TI2V-5B-Turbo-Q4_K_M.gguf"),
    "umt5.gguf": HF.format("city96/umt5-xxl-encoder-gguf", "umt5-xxl-encoder-Q4_K_M.gguf"),
    "wan2.2_vae.safetensors": HF.format("Comfy-Org/Wan_2.2_ComfyUI_Repackaged", "split_files/vae/wan2.2_vae.safetensors"),
}
MODEL_SETS = {"wan22": MODELS}
MIN_SIZES = {
    "turbo.gguf": 3_400_000_000, "umt5.gguf": 3_400_000_000, "wan2.2_vae.safetensors": 1_300_000_000,
}
# Wan 2.1 helper LoRAs: trigger word NTM first in every prompt; strengths from the LoRA authors (anatomy 0.75, sex 0.85).
WAN21_TRIGGER = "NTM"
WAN21_ANATOMY = "ntm.safetensors"
WAN21_SEX = "Porn-000040.safetensors"
NEGATIVE = ("blurry, low quality, distorted face, deformed hands, extra fingers, static, frozen, watermark, text, "
            "subtitles, jpeg artifacts, ugly, disfigured")


def status(msg):
    print("ARIN_STATUS " + msg, flush=True)


def progress(step, done, total, name):
    print(f"ARIN_PROGRESS {step} {int(done)} {int(total)} {name}", flush=True)


def sh(cmd, timeout=None, cwd=None):
    try:
        return subprocess.run(cmd, shell=isinstance(cmd, str), cwd=cwd, timeout=timeout,
                              stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    except subprocess.TimeoutExpired:
        return None


def run_engine(cmd, what, timeout):
    """The engine, its own progress passed on every 20 s with the time so far (owner's request, 2026-12-13): never
    just "this takes a while"."""
    import re
    import threading
    t0, tail, st = time.time(), [], {"stage": "reading the text", "step": ""}
    try:
        p = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    except Exception as e:
        return subprocess.CompletedProcess(cmd, 1, str(e))
    done = threading.Event()

    def tick():   # every 20 s, whether the engine printed anything or not
        while not done.wait(20):
            sec = int(time.time() - t0)
            status(f"{what}: {st['stage']}{st['step']} — {sec // 60} min {sec % 60:02d} s so far")
            if sec > timeout:
                p.kill()
    threading.Thread(target=tick, daemon=True).start()
    buf = b""
    while True:
        chunk = p.stdout.read1(4096)
        if not chunk:
            break
        buf += chunk
        parts = re.split(rb"[\r\n]", buf)
        buf = parts.pop()
        for raw in parts:
            seg = raw.decode("utf-8", "replace")
            if not seg.strip():
                continue
            tail = (tail + [seg])[-40:]
            if "encode_prompt completed" in seg:
                st["stage"], st["step"] = "making the motion", ""
            elif "sample completed" in seg:
                st["stage"], st["step"] = "turning it into frames", ""
            m = re.search(r"\|\s*(\d+)/(\d+)\s*-\s*[\d.]+\s*(s/it|it/s)", seg)   # steps only, not file loading
            if m:
                st["step"] = f" {m.group(1)}/{m.group(2)}"
    p.wait()
    done.set()
    return subprocess.CompletedProcess(cmd, p.returncode, "".join(t + "\n" for t in tail))


def free_gb(path):
    try:
        return shutil.disk_usage(path).free / 1e9
    except Exception:
        return 0.0


def ensure_build_tools():
    if all(shutil.which(t) for t in ("git", "cmake", "g++", "make")):
        return True
    status("Installing the build tools (git, cmake, g++) — one time")
    sh("apt-get update >/dev/null 2>&1; apt-get install -y git cmake g++ make >/dev/null 2>&1", 3600)
    return all(shutil.which(t) for t in ("git", "cmake", "g++", "make"))


def prebuilt_engine(cli):
    """Downloads the ready-made engine for phones and checks it runs. True when it's in place."""
    os.makedirs(os.path.dirname(cli), exist_ok=True)
    part = cli + ".part"
    status("Downloading the offline video engine (ready-made for phones) — one time")
    total = remote_size(PREBUILT)
    p = subprocess.Popen(["curl", "-sL", "--retry", "5", "--max-time", "3600", "-o", part, PREBUILT],
                         stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    while p.poll() is None:
        progress("engine", os.path.getsize(part) if os.path.exists(part) else 0, total, "sd-cli")
        time.sleep(2)
    if not (os.path.exists(part) and os.path.getsize(part) > 1_000_000 and (not total or os.path.getsize(part) == total)):
        return False
    progress("engine", total, total, "sd-cli")
    os.chmod(part, 0o755)
    r = sh([part, "--help"], 120)
    if not (r and r.returncode == 0 and "usage" in (r.stdout or "").lower()):
        print((r.stdout if r else "no answer")[-1500:], flush=True)
        status("The ready-made engine didn't run on this phone — building it here instead")
        return False
    os.replace(part, cli)
    return True


def ensure_engine(home):
    cli = os.path.join(home, "sdcpp", "build", "bin", "sd-cli")
    if os.path.isfile(cli) and os.access(cli, os.X_OK):
        return cli
    if os.uname().machine in ("aarch64", "arm64") and prebuilt_engine(cli):
        return cli
    if not ensure_build_tools():
        status("Couldn't install git/cmake/g++")
        return None
    src = os.path.join(home, "sdcpp")
    if not os.path.isdir(os.path.join(src, ".git")):
        shutil.rmtree(src, ignore_errors=True)
        status("Downloading the offline video engine (stable-diffusion.cpp) — one time")
        r = sh(["git", "clone", "-q", SDCPP_REPO, src], 3600)
        if not r or r.returncode != 0:
            status("Couldn't download stable-diffusion.cpp")
            return None
    sh(["git", "checkout", "-q", SDCPP_COMMIT], 600, cwd=src)
    sh(["git", "submodule", "update", "--init", "--recursive", "--depth", "1"], 3600, cwd=src)
    status("Building the offline video engine on the phone — one time, about 10–30 minutes")
    jobs = str(max(1, (os.cpu_count() or 4)))
    r = sh(["cmake", "-B", "build", "-DCMAKE_BUILD_TYPE=Release", "-DSD_BUILD_SHARED_LIBS=OFF"], 1800, cwd=src)
    if r and r.returncode == 0:
        r = build_with_progress(["cmake", "--build", "build", "-j", jobs, "--target", "sd-cli"], src)
    if not (r and r.returncode == 0 and os.path.isfile(cli)):
        print((r.stdout if r else "build timed out")[-3000:], flush=True)
        status("Building the offline video engine failed")
        return None
    return cli


def build_with_progress(cmd, cwd):
    """The engine build, its "[ 45%]" lines passed on as progress."""
    import re
    tail = []
    try:
        p = subprocess.Popen(cmd, cwd=cwd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, errors="replace")
        started = time.time()
        for line in p.stdout:
            tail = (tail + [line])[-60:]
            m = re.match(r"\s*\[\s*(\d+)%\]", line)
            if m:
                progress("build", int(m.group(1)), 100, "engine")
            if time.time() - started > 4 * 3600:
                p.kill()
                break
        p.wait()
    except Exception as e:
        return subprocess.CompletedProcess(cmd, 1, str(e))
    return subprocess.CompletedProcess(cmd, p.returncode, "".join(tail))


def remote_size(url):
    r = sh(["curl", "-sIL", "--max-time", "60", url], 90)
    sizes = [int(x.split(":", 1)[1].strip()) for x in (r.stdout if r else "").splitlines()
             if x.lower().startswith("content-length:") and x.split(":", 1)[1].strip().isdigit()]
    return sizes[-1] if sizes else 0


def fetch(url, dest):
    os.makedirs(os.path.dirname(dest), exist_ok=True)
    if os.path.exists(dest) and os.path.getsize(dest) >= MIN_SIZES.get(os.path.basename(dest), 1000):
        return True
    status(f"Downloading {os.path.basename(dest)} — one time")
    part = dest + ".part"
    total = remote_size(url) or MIN_SIZES.get(os.path.basename(dest), 0)
    for attempt in range(3):
        # -C - resumes a half-finished download; its size is read every 2 seconds for the progress bar.
        p = subprocess.Popen(["curl", "-sL", "-C", "-", "--retry", "5", "--max-time", "21600", "-o", part, url],
                             stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        while p.poll() is None:
            progress("download", os.path.getsize(part) if os.path.exists(part) else 0, total, os.path.basename(dest))
            time.sleep(2)
        progress("download", os.path.getsize(part) if os.path.exists(part) else 0, total, os.path.basename(dest))
        if os.path.exists(part) and os.path.getsize(part) >= MIN_SIZES.get(os.path.basename(dest), 1000):
            os.replace(part, dest)
            return True
        time.sleep(10 * (attempt + 1))
    return False


def sets_for(spec):
    """Which model sets 'all', 'wan22', 'wan21' or 'wan22,wan21' means."""
    spec = (spec or "all").strip().lower()
    if spec in ("", "all"):
        return ["wan22", "wan21"]
    out = [x for x in spec.replace("+", ",").split(",") if x in MODEL_SETS]
    return out or ["wan22", "wan21"]


def models_for_sets(sets):
    m = {}
    for name in sets:
        m.update(MODEL_SETS[name])
    return m


def ensure_models(home, models):
    """Downloads the files of these model sets (umt5.gguf once). Returns the models dir path or None."""
    d = os.path.join(home, "models")
    os.makedirs(d, exist_ok=True)
    missing = sum(MIN_SIZES[os.path.basename(n)] for n in models
                  if not (os.path.exists(os.path.join(d, n)) and os.path.getsize(os.path.join(d, n)) >= MIN_SIZES[os.path.basename(n)]))
    if missing and free_gb(d) < missing / 1e9 + 2:
        status(f"Not enough free storage for the offline video models: about {missing / 1e9 + 2:.0f} GB needed")
        return None
    for name, url in models.items():
        if not fetch(url, os.path.join(d, name)):
            status(f"Couldn't download {name}")
            return None
    return d


def setup_only(home, check, spec="all"):
    """--download: the one-time setup alone (engine + models). --check: ARIN_READY if it's all there already."""
    os.makedirs(home, exist_ok=True)
    sets = sets_for(spec)
    models = models_for_sets(sets)
    d = os.path.join(home, "models")
    cli = os.path.join(home, "sdcpp", "build", "bin", "sd-cli")
    have = os.path.isfile(cli) and all(os.path.exists(os.path.join(d, n)) and os.path.getsize(os.path.join(d, n)) >= MIN_SIZES[os.path.basename(n)]
                                       for n in models)
    if check:
        print("ARIN_READY" if have else "ARIN_MISSING", flush=True)
        return 0
    if not ensure_engine(home):
        return 1
    for n in models:   # files already here count as done in the overall progress
        f = os.path.join(d, n)
        if os.path.exists(f) and os.path.getsize(f) >= MIN_SIZES[os.path.basename(n)]:
            progress("download", os.path.getsize(f), os.path.getsize(f), os.path.basename(n))
    if not ensure_models(home, models):
        return 1
    status("The offline video model is ready")
    print("ARIN_READY", flush=True)
    return 0


def wan21_prompt(prompt):
    """The NTM trigger word first, then the two LoRA tags (the engine loads them from --lora-model-dir and strips the
    tags from the text). Strengths: anatomy 0.75, sex helper 0.85 (the LoRA authors' defaults)."""
    p = prompt.strip()
    if not re.match(r"(?i)^ntm\b", p):
        p = WAN21_TRIGGER + ", " + p
    anat = os.environ.get("ARIN_WAN21_LORA_ANATOMY", "0.75")
    sex = os.environ.get("ARIN_WAN21_LORA_SEX", "0.85")
    return f"<lora:{WAN21_ANATOMY}:{anat}><lora:{WAN21_SEX}:{sex}>" + p


def wan21_command(cli, models, prompt, w, h, frames, seed, threads, steps, out):
    """Wan 2.1 T2V-1.3B (text-to-video) with both helper LoRAs — no init image (T2V is text-to-video)."""
    cfg = os.environ.get("ARIN_WAN21_CFG", "5.0")
    shift = os.environ.get("ARIN_WAN21_SHIFT", "8.0")
    return [cli, "-M", "vid_gen",
            "--diffusion-model", os.path.join(models, "Wan2.1-T2V-1.3B-Q4_K_M.gguf"),
            "--vae", os.path.join(models, "wan_2.1_vae.safetensors"),
            "--t5xxl", os.path.join(models, "umt5.gguf"),
            "--lora-model-dir", os.path.join(models, "loras"),
            "-p", wan21_prompt(prompt), "-n", NEGATIVE,
            "--sampling-method", "euler", "--steps", str(steps), "--cfg-scale", cfg, "--flow-shift", shift,
            "-W", str(w), "-H", str(h), "--video-frames", str(frames), "--fps", "16",
            "--vae-tiling", "--vae-tile-size", "256x256", "--temporal-tiling", "--attn-type", "flash", "--mmap", "-t", threads,
            "-s", str(seed), "-o", out]


def make_picture(home, prompt, out, shape, seed):
    """--picture: Wan 2.2 Turbo (or Wan 2.1 1.3B with ARIN_OFFLINE_MODEL=wan21) draws one picture from the description
    (a one-frame clip, saved as a JPEG)."""
    cli = ensure_engine(home)
    if not cli:
        return 1
    which = os.environ.get("ARIN_OFFLINE_MODEL", "wan22").strip().lower()
    if which not in MODEL_SETS:
        which = "wan22"
    models = ensure_models(home, models_for_sets([which]))
    if not models:
        return 1
    threads = os.environ.get("ARIN_OFFLINE_THREADS", str(os.cpu_count() or 4))
    steps21 = os.environ.get("ARIN_WAN21_STEPS", "10")
    sizes = [(832, 480), (640, 384)] if shape != "vertical" else [(480, 832), (384, 640)]
    work = out + ".work"
    os.makedirs(work, exist_ok=True)
    try:
        for w, h in sizes:
            png = os.path.join(work, "pic.png")   # one frame: the engine saves a picture, not a video
            if os.path.exists(png):
                os.remove(png)
            if which == "wan21":
                status(f"Drawing the picture on the phone (Wan 2.1 1.3B + LoRAs, {w}×{h})")
                cmd = wan21_command(cli, models, prompt, w, h, 1, seed, threads, steps21, png)
            else:
                status(f"Drawing the picture on the phone (Wan 2.2 Turbo, {w}×{h})")
                cmd = [cli, "-M", "vid_gen",
                    "--diffusion-model", os.path.join(models, "turbo.gguf"),
                    "--vae", os.path.join(models, "wan2.2_vae.safetensors"),
                    "--t5xxl", os.path.join(models, "umt5.gguf"),
                    "-p", prompt, "-n", NEGATIVE, "--sampling-method", "euler", "--steps", "10", "--cfg-scale", "1",
                    "-W", str(w), "-H", str(h), "--video-frames", "1", "--fps", "16",
                    "--vae-tiling", "--vae-tile-size", "256x256", "--attn-type", "flash", "--mmap", "-t", threads,
                    "-s", str(seed), "-o", png]
            r = run_engine(cmd, "Drawing the picture on the phone", 3 * 3600)
            if r and r.returncode == 0 and os.path.exists(png):
                r2 = sh(["ffmpeg", "-y", "-loglevel", "error", "-i", png, "-frames:v", "1", "-q:v", "2", out], 300)
                if r2 and r2.returncode == 0 and os.path.exists(out) and os.path.getsize(out) > 10_000:
                    return 0
            print(((r.stdout if r else "") or "timed out")[-2500:], flush=True)
            status(f"The phone couldn't draw it at {w}×{h}" + (" — trying smaller" if (w, h) != sizes[-1] else ""))
        return 1
    finally:
        shutil.rmtree(work, ignore_errors=True)


def main():
    if len(sys.argv) >= 3 and sys.argv[2] in ("--download", "--check"):
        return setup_only(sys.argv[1], sys.argv[2] == "--check", sys.argv[3] if len(sys.argv) > 3 else "all")
    if len(sys.argv) >= 6 and sys.argv[2] == "--picture":
        return make_picture(sys.argv[1], sys.argv[3], sys.argv[4], sys.argv[5], sys.argv[6] if len(sys.argv) > 6 else "42")
    if len(sys.argv) < 6:
        print(__doc__)
        return 1
    home, picture, prompt, out, shape = sys.argv[1:6]
    seed = sys.argv[6] if len(sys.argv) > 6 else "42"
    os.makedirs(home, exist_ok=True)
    cli = ensure_engine(home)
    if not cli:
        return 1
    which = os.environ.get("ARIN_OFFLINE_MODEL", "wan22").strip().lower()
    if which not in MODEL_SETS:
        which = "wan22"
    models = ensure_models(home, models_for_sets([which]))
    if not models:
        return 1
    frames = int(os.environ.get("ARIN_OFFLINE_FRAMES", "49"))
    threads = os.environ.get("ARIN_OFFLINE_THREADS", str(os.cpu_count() or 4))
    steps21 = os.environ.get("ARIN_WAN21_STEPS", "10")
    # Wan's own sizes; a smaller try if the phone runs short of memory.
    sizes = [(832, 480), (640, 384)] if shape != "vertical" else [(480, 832), (384, 640)]
    work = out + ".work"
    os.makedirs(work, exist_ok=True)
    try:
        for w, h in sizes:
            first = os.path.join(work, f"first_{w}x{h}.png")
            # The picture, cropped and sized exactly to the video (the engine doesn't resize it). "-" = no picture:
            # the clip is made straight from the text (owner's request, 2026-12-13). Wan 2.1 1.3B is text-to-video:
            # its clips are always made from the text (no picture).
            if which != "wan21" and picture != "-":
                r = sh(["ffmpeg", "-y", "-loglevel", "error", "-i", picture, "-vf",
                        f"scale={w}:{h}:force_original_aspect_ratio=increase,crop={w}:{h}", "-frames:v", "1", first], 120)
                if not (r and r.returncode == 0 and os.path.exists(first)):
                    status("The picture couldn't be read")
                    return 1
            avi = os.path.join(work, "clip.avi")
            if os.path.exists(avi):
                os.remove(avi)
            if which == "wan21":
                status(f"Making the moving shot on the phone (Wan 2.1 1.3B + NTM + Sex helper LoRAs, {w}×{h}, {frames} frames) — this takes a while")
                cmd = wan21_command(cli, models, prompt, w, h, frames, seed, threads, steps21, avi)
            else:
                status(f"Making the moving shot on the phone (Wan 2.2 Turbo, {w}×{h}, {frames} frames) — this takes a while")
                cmd = [cli, "-M", "vid_gen",
                       "--diffusion-model", os.path.join(models, "turbo.gguf"),
                       "--vae", os.path.join(models, "wan2.2_vae.safetensors"),
                       "--t5xxl", os.path.join(models, "umt5.gguf"),
                       *([] if picture == "-" else ["-i", first]), "-p", prompt, "-n", NEGATIVE,
                       "--sampling-method", "euler", "--steps", "4", "--cfg-scale", "1",
                       "-W", str(w), "-H", str(h), "--video-frames", str(frames), "--fps", "16",
                       "--vae-tiling", "--vae-tile-size", "256x256", "--temporal-tiling", "--attn-type", "flash", "--mmap", "-t", threads,
                       "-s", str(seed), "-o", avi]
            started = time.time()
            r = run_engine(cmd, f"Moving shot ({w}×{h}, {frames} frames)", 6 * 3600)
            took = time.time() - started
            if r and r.returncode == 0 and os.path.exists(avi) and os.path.getsize(avi) > 10_000:
                r2 = sh(["ffmpeg", "-y", "-loglevel", "error", "-i", avi, "-c:v", "libx264", "-preset", "veryfast",
                         "-crf", "18", "-pix_fmt", "yuv420p", "-an", out], 1800)
                if r2 and r2.returncode == 0 and os.path.exists(out) and os.path.getsize(out) > 10_000:
                    status(f"Moving shot made on the phone in {took / 60:.1f} min")
                    return 0
            print(((r.stdout if r else "") or "timed out")[-2500:], flush=True)
            status(f"The phone couldn't make it at {w}×{h}" + (" — trying smaller" if (w, h) != sizes[-1] else ""))
        return 1
    finally:
        shutil.rmtree(work, ignore_errors=True)


if __name__ == "__main__":
    sys.exit(main())
