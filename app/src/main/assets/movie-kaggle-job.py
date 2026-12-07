#!/usr/bin/env python3
"""
Arin Movie Maker on Kaggle's free GPUs (owner's request, 2026-12-06).

Runs as a Kaggle notebook (script) with the GPU on. Its input dataset holds jobs.json and, per shot, the picture
(Perchance) and the voice. For each shot it makes a moving clip with Wan 2.2 (TI2V-5B: from the picture, or from the
description alone when there's no picture), and when a character speaks, lip-syncs it (Wav2Lip, faces made sharp
with GFPGAN). Everything goes to /kaggle/working, which Arin downloads:
    s{i}.raw.mp4   the moving shot          s{i}.jpg   its first frame (when made from the description)
    s{i}.talk.mp4  the speaking shot        report.json  what was done and what failed
"""
import glob
import json
import os
import subprocess
import sys
import time
import traceback

START = time.time()
LIMIT = 10.5 * 3600          # Kaggle stops a session at 12 h: no new shot is started after this
OUT = "/kaggle/working"
MODELS = "/kaggle/working/models"


def prog(pct, text):
    """Real progress for Arin's progress bar (Arin reads these lines from the live Kaggle log)."""
    print(f"ARIN_PROGRESS {int(max(0, min(100, pct)))} {text}", flush=True)


def sh(cmd):
    print("$", cmd, flush=True)
    return subprocess.run(cmd, shell=True).returncode == 0


def find_input():
    hits = glob.glob("/kaggle/input/**/jobs.json", recursive=True)
    if not hits:
        raise SystemExit("no jobs.json in the input")
    return os.path.dirname(hits[0])


IN = find_input()
JOBS = json.load(open(os.path.join(IN, "jobs.json")))
report = {"done": [], "talk": [], "errors": [], "model": ""}
os.environ.setdefault("HF_HOME", "/tmp/hf")   # the big model downloads stay out of the 20 GB output folder


def save_report():
    json.dump(report, open(os.path.join(OUT, "report.json"), "w"))


if not (len(sys.argv) > 2 and sys.argv[1] == "worker"):
    prog(1, "installing the video tools")
    sh("pip install -q 'diffusers>=0.35' transformers accelerate ftfy sentencepiece imageio imageio-ffmpeg "
       "opencv-python-headless onnxruntime-gpu")
import numpy as np  # noqa: E402
import torch  # noqa: E402
from PIL import Image  # noqa: E402

MID = "Wan-AI/Wan2.2-TI2V-5B-Diffusers"
NEG = ("cartoon, anime, illustration, painting, 3d render, cgi, deformed, distorted face, extra fingers, extra limbs, "
       "blurry, static, frozen, low quality, text, watermark")
pipes = {}


def load(kind):
    """The Wan pipeline for 'i2v' (from a picture) or 't2v' (from a description), spread over the GPUs."""
    if kind in pipes:
        return pipes[kind]
    from diffusers import AutoencoderKLWan, WanImageToVideoPipeline, WanPipeline
    watch = download_watch(MID, ("transformer/", "text_encoder/", "vae/"), "Wan 2.2")
    for p in list(pipes):
        del pipes[p]
    torch.cuda.empty_cache()
    vae = AutoencoderKLWan.from_pretrained(MID, subfolder="vae", torch_dtype=torch.float32)
    cls = WanImageToVideoPipeline if kind == "i2v" else WanPipeline
    # T4 GPUs have no bfloat16: float16, the VAE in float32. Two GPUs: split the model over both; one: offload.
    try:
        if torch.cuda.device_count() > 1:
            pipe = cls.from_pretrained(MID, vae=vae, torch_dtype=torch.float16, device_map="balanced")
        else:
            raise RuntimeError("one GPU")
    except Exception as e:
        print("balanced placement not possible:", e, flush=True)
        pipe = cls.from_pretrained(MID, vae=vae, torch_dtype=torch.float16)
        pipe.enable_model_cpu_offload()
    watch.set()
    report["model"] = f"Wan2.2 TI2V-5B ({kind})"
    pipes[kind] = pipe
    return pipe


def svd():
    """Stable Video Diffusion: the backup for moving a picture when Wan fails on this GPU."""
    if "svd" not in pipes:
        from diffusers import StableVideoDiffusionPipeline
        for p in list(pipes):
            del pipes[p]
        torch.cuda.empty_cache()
        watch = download_watch("stabilityai/stable-video-diffusion-img2vid-xt", ("unet/", "vae/", "image_encoder/"),
                               "Stable Video Diffusion")
        pipe = StableVideoDiffusionPipeline.from_pretrained(
            "stabilityai/stable-video-diffusion-img2vid-xt", torch_dtype=torch.float16, variant="fp16")
        watch.set()
        pipe.enable_model_cpu_offload()
        pipes["svd"] = pipe
    return pipes["svd"]


def download_watch(repo, folders, name):
    """While a model downloads: its real progress (bytes on disk against the model's size), 5% to 20% of the job."""
    import threading
    stop = threading.Event()

    def size_on_disk():
        total = 0
        for root, _, files in os.walk(os.environ["HF_HOME"]):
            for f in files:
                try:
                    total += os.path.getsize(os.path.join(root, f))
                except OSError:
                    pass
        return total

    def run():
        try:
            from huggingface_hub import HfApi
            info = HfApi().model_info(repo, files_metadata=True)
            need = sum((x.size or 0) for x in info.siblings if x.rfilename.startswith(folders))
        except Exception:
            need = 0
        start = size_on_disk()
        while not stop.wait(20):
            if need:
                got = size_on_disk() - start
                prog(5 + 15 * min(1.0, got / need), f"downloading {name} ({got / 1e9:.1f} of {need / 1e9:.1f} GB)")
    threading.Thread(target=run, daemon=True).start()
    return stop


def film_progress(k, n, engine):
    """Each sampling step of shot k (of n): 20% to 92% of the job."""
    def cb(pipe, step, timestep, kw):
        steps = getattr(pipe, "_num_timesteps", None) or 30
        prog(20 + 72 * (k + (step + 1) / steps) / n, f"filming shot {k + 1} of {n} (step {step + 1}/{steps}, {engine})")
        return kw
    return cb


def as_uint8(frame):
    a = np.asarray(frame).astype(np.float32)
    if a.size and np.nanmax(a) <= 1.0:
        a = a * 255.0
    return np.nan_to_num(a).clip(0, 255).astype(np.uint8)


def good(frames):
    a = np.asarray(frames[len(frames) // 2]).astype(np.float32)
    if not np.isfinite(a).all():
        return False
    return as_uint8(frames[len(frames) // 2]).mean() > 8


def make_clip(job, engine, k=0, n=1):
    from diffusers.utils import export_to_video
    i = job["i"]
    w, h = (480, 832) if job.get("vertical") else (832, 480)
    image = None
    if job.get("image"):
        image = Image.open(os.path.join(IN, job["image"])).convert("RGB")
    frames = None
    if engine == "wan":
        pipe = load("i2v" if image is not None else "t2v")
        kw = dict(prompt=job["prompt"], negative_prompt=NEG, height=h, width=w, num_frames=81,
                  guidance_scale=5.0, num_inference_steps=30, callback_on_step_end=film_progress(k, n, "Wan 2.2"))
        if image is not None:
            kw["image"] = image.resize((w, h))
        frames = pipe(**kw).frames[0]
        if not good(frames):
            raise RuntimeError("the clip came out black (float16 trouble)")
        fps = 24
    else:
        if image is None:
            return False   # SVD needs a picture
        size = (576, 1024) if job.get("vertical") else (1024, 576)
        frames = svd()(image.resize(size), decode_chunk_size=4, motion_bucket_id=120, noise_aug_strength=0.02,
                       callback_on_step_end=film_progress(k, n, "Stable Video Diffusion")).frames[0]
        fps = 7
    export_to_video(frames, os.path.join(OUT, f"s{i}.raw.mp4"), fps=fps)
    if image is None:
        # Made from the description: its first frame is the shot's picture (for the subtitles, resumes and fallbacks).
        Image.fromarray(as_uint8(frames[0])).save(os.path.join(OUT, f"s{i}.jpg"), quality=95)
    return True


def talk_models():
    os.makedirs(MODELS, exist_ok=True)
    base = "https://huggingface.co"
    for url, name in ((f"{base}/bluefoxcreation/Wav2lip-Onnx/resolve/main/wav2lip_gan.onnx", "wav2lip_gan.onnx"),
                      (f"{base}/opencv/face_detection_yunet/resolve/main/face_detection_yunet_2023mar.onnx", "yunet.onnx"),
                      (f"{base}/facefusion/models-3.0.0/resolve/main/gfpgan_1.4.onnx", "gfpgan_1.4.onnx")):
        if not os.path.exists(os.path.join(MODELS, name)):
            sh(f"curl -sL -o {MODELS}/{name} {url}")


def worker(engine):
    """Runs in its own process: if the GPU or memory gives out, only this process dies — the job goes on."""
    done = []
    for k, job in enumerate(JOBS):
        if time.time() - START > LIMIT:
            break
        i = job["i"]
        if os.path.exists(os.path.join(OUT, f"s{i}.raw.mp4")):
            continue
        print(f"=== {engine}: shot {i}", flush=True)
        try:
            if make_clip(job, engine, k, len(JOBS)):
                done.append(i)
                json.dump(done, open(os.path.join(OUT, f"done_{engine}.json"), "w"))
        except Exception as e:
            print(traceback.format_exc(), flush=True)
            json.dump({"shot": i, "error": f"{type(e).__name__}: {str(e)[:300]}"},
                      open(os.path.join(OUT, f"error_{engine}.json"), "w"))
            if engine == "wan":
                break   # Wan doesn't work on this GPU: the rest go to the backup
        torch.cuda.empty_cache()


def run_worker(engine):
    left = LIMIT - (time.time() - START)
    if left < 600:
        return
    logf = os.path.join(OUT, f"worker_{engine}.log")
    # The worker's own log goes to its file; its progress lines also go to the main log (Arin reads them live).
    with open(logf, "w") as lf:
        r = subprocess.Popen([sys.executable, "-u", __file__, "worker", engine], stdout=subprocess.PIPE,
                             stderr=subprocess.STDOUT, text=True, errors="replace")
        for line in r.stdout:
            lf.write(line)
            if line.startswith("ARIN_PROGRESS"):
                print(line, end="", flush=True)
            if time.time() - START > LIMIT + 1800:
                r.kill()
                break
        r.wait()
    if r.returncode != 0:
        tail = open(logf, errors="replace").read().strip().splitlines()[-1:] or [""]
        why = "killed — out of memory?" if r.returncode in (-9, 137) else f"exit {r.returncode}"
        report["errors"].append(f"{engine} stopped ({why}): {tail[0][:200]}")
    err = os.path.join(OUT, f"error_{engine}.json")
    if os.path.exists(err):
        e = json.load(open(err))
        report["errors"].append(f"{engine}, shot {e.get('shot')}: {e.get('error')}")
        os.remove(err)


def main():
    print("GPUs:", torch.cuda.device_count(), [torch.cuda.get_device_name(k) for k in range(torch.cuda.device_count())], flush=True)
    if torch.cuda.device_count() == 0:
        report["errors"].append("no GPU in this Kaggle session (turn on phone verification on kaggle.com, or the weekly GPU quota is used up)")
        save_report()
        return
    prog(4, "getting the lip-sync models")
    talk_models()
    prog(5, "loading the video model")
    # 1) Wan 2.2 for every shot; 2) Stable Video Diffusion for pictures Wan couldn't move (in their own processes).
    run_worker("wan")
    report["model"] = "Wan2.2 TI2V-5B"
    if any(j.get("image") and not os.path.exists(os.path.join(OUT, f"s{j['i']}.raw.mp4")) for j in JOBS):
        run_worker("svd")
        report["model"] += " + Stable Video Diffusion"
    for k, job in enumerate(JOBS):
        i = job["i"]
        if os.path.exists(os.path.join(OUT, f"s{i}.raw.mp4")):
            report["done"].append(i)
            if job.get("audio") and time.time() - START < LIMIT + 1800:
                prog(92 + 7 * k / len(JOBS), f"lip-syncing shot {k + 1} of {len(JOBS)}")
                ok = sh(f"python3 {os.path.join(IN, 'talk_offline.py')} {MODELS} {OUT}/s{i}.raw.mp4 "
                        f"{os.path.join(IN, job['audio'])} {OUT}/s{i}.talk.mp4 {job.get('where', 'center')}")
                if ok:
                    report["talk"].append(i)
        save_report()
    sh(f"rm -rf {MODELS}")   # only the results are downloaded
    save_report()
    prog(100, "done — sending the shots back")


if len(sys.argv) > 2 and sys.argv[1] == "worker":
    worker(sys.argv[2])
else:
    try:
        main()
    except Exception as e:
        report["errors"].append(f"{type(e).__name__}: {str(e)[:300]}")
        print(traceback.format_exc(), flush=True)
        save_report()
