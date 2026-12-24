"""
Arin Movie Maker on Modal (owner's request, 2026-12-14): the same job Arin runs on Kaggle, on one L40S GPU paid from the
owner's free monthly Modal credit. Used only when the Modal switch is on and a Modal token is saved in Arin.

Arin runs:  modal run modal_app.py::main --inp <folder> --run <run id>
- The folder holds what Kaggle gets: jobs.json, the pictures and voices, talk_offline.py, and the job itself (job.py).
- The model downloads are kept in the Modal volume "arin-models" (downloaded once, not per film).
- Each finished clip is kept in the volume "arin-out" under the run id (saved every minute), so a run that stops
  half-way still has its finished shots; Arin brings them back with "modal volume get".
- The job's live lines (ARIN_PROGRESS, ARIN_PREVIEW) are printed as they come, for Arin's progress card.
"""
import os
import subprocess
import sys
import threading

import modal

app = modal.App("arin-movie")
image = (
    modal.Image.debian_slim(python_version="3.12")
    .apt_install("ffmpeg", "git", "libgl1", "libglib2.0-0", "espeak-ng", "curl")
    .pip_install("torch", "torchvision", "torchaudio", "diffusers>=0.35", "transformers", "accelerate", "bitsandbytes", "ftfy", "sentencepiece", "protobuf",
                 "imageio", "imageio-ffmpeg", "av", "scipy", "einops", "opencv-python-headless", "peft", "huggingface_hub", "safetensors", "requests", "numpy", "pillow",
                 "kokoro>=0.9.4", "soundfile")
)
models = modal.Volume.from_name("arin-models", create_if_missing=True)
outs = modal.Volume.from_name("arin-out", create_if_missing=True)


@app.function(image=image, gpu=["A100-80GB", "H100"], memory=131072, timeout=24 * 3600, volumes={"/models": models, "/out": outs})
def film(files: dict, run: str):
    inp = "/tmp/arin-in"
    os.makedirs(inp, exist_ok=True)
    for name, data in files.items():
        with open(os.path.join(inp, os.path.basename(name)), "wb") as f:
            f.write(data)
    out = f"/out/{run}"
    os.makedirs(out, exist_ok=True)
    env = dict(os.environ, ARIN_IN=inp, ARIN_OUT=out, ARIN_MODELS="/models/lipsync", HF_HOME="/models/hf",
               PYTHONUNBUFFERED="1")
    stop = threading.Event()

    def keep():   # finished clips and downloads saved every minute
        while not stop.wait(60):
            for v in (outs, models):
                try:
                    v.commit()
                except Exception as e:
                    print("volume save:", e, flush=True)

    threading.Thread(target=keep, daemon=True).start()
    p = subprocess.Popen([sys.executable, os.path.join(inp, "job.py")], env=env, stdout=subprocess.PIPE,
                         stderr=subprocess.STDOUT, text=True, errors="replace")
    for line in p.stdout:
        print(line, end="", flush=True)
    p.wait()
    stop.set()
    for v in (outs, models):
        try:
            v.commit()
        except Exception as e:
            print("volume save:", e, flush=True)
    if p.returncode != 0:
        raise RuntimeError(f"job.py exited with {p.returncode}")
    return p.returncode


@app.local_entrypoint()
def main(inp: str, run: str):
    files = {}
    for name in os.listdir(inp):
        path = os.path.join(inp, name)
        if os.path.isfile(path):
            with open(path, "rb") as f:
                files[name] = f.read()
    rc = film.remote(files, run)
    print(f"ARIN_MODAL_DONE {rc}", flush=True)
