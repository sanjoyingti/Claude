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


def save_report():
    json.dump(report, open(os.path.join(OUT, "report.json"), "w"))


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
        pipe = StableVideoDiffusionPipeline.from_pretrained(
            "stabilityai/stable-video-diffusion-img2vid-xt", torch_dtype=torch.float16, variant="fp16")
        pipe.enable_model_cpu_offload()
        pipes["svd"] = pipe
    return pipes["svd"]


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


def make_clip(job):
    from diffusers.utils import export_to_video
    i = job["i"]
    w, h = (480, 832) if job.get("vertical") else (832, 480)
    frames_n = 81    # about 3.4 s at 24 fps
    image = None
    if job.get("image"):
        image = Image.open(os.path.join(IN, job["image"])).convert("RGB").resize((w, h))
    frames = None
    try:
        pipe = load("i2v" if image is not None else "t2v")
        kw = dict(prompt=job["prompt"], negative_prompt=NEG, height=h, width=w, num_frames=frames_n,
                  guidance_scale=5.0, num_inference_steps=30)
        if image is not None:
            kw["image"] = image
        frames = pipe(**kw).frames[0]
        if not good(frames):
            raise RuntimeError("the clip came out black (float16 trouble)")
    except Exception as e:
        report["errors"].append(f"shot {i}: Wan: {str(e)[:300]}")
        print(traceback.format_exc(), flush=True)
        frames = None
        if image is not None:
            try:
                size = (576, 1024) if job.get("vertical") else (1024, 576)
                frames = svd()(image.resize(size), decode_chunk_size=4, motion_bucket_id=120,
                               noise_aug_strength=0.02).frames[0]
            except Exception as e2:
                report["errors"].append(f"shot {i}: SVD: {str(e2)[:300]}")
                frames = None
    if frames is None:
        return False
    export_to_video(frames, os.path.join(OUT, f"s{i}.raw.mp4"), fps=24)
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


def main():
    talk_models()
    for job in JOBS:
        if time.time() - START > LIMIT:
            report["errors"].append("stopped: the Kaggle session's time was nearly used up")
            break
        i = job["i"]
        print(f"=== shot {i}", flush=True)
        try:
            if make_clip(job):
                report["done"].append(i)
            save_report()
            if job.get("audio") and os.path.exists(os.path.join(OUT, f"s{i}.raw.mp4")):
                ok = sh(f"python3 {os.path.join(IN, 'talk_offline.py')} {MODELS} {OUT}/s{i}.raw.mp4 "
                        f"{os.path.join(IN, job['audio'])} {OUT}/s{i}.talk.mp4 {job.get('where', 'center')}")
                if ok:
                    report["talk"].append(i)
        except Exception as e:
            report["errors"].append(f"shot {i}: {str(e)[:300]}")
        save_report()
        torch.cuda.empty_cache()
    sh(f"rm -rf {MODELS}")   # only the results are downloaded
    save_report()


main()
