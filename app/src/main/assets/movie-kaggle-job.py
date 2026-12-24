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
# On Modal (owner's request, 2026-12-14) Arin gives the folders; on Kaggle these are its own.
OUT = os.environ.get("ARIN_OUT", "/kaggle/working")
MODELS = os.environ.get("ARIN_MODELS", "/kaggle/working/models")


def prog(pct, text):
    """Real progress for Arin's progress bar (Arin reads these lines from the live Kaggle log)."""
    print(f"ARIN_PROGRESS {int(max(0, min(100, pct)))} {text}", flush=True)


def sh(cmd):
    print("$", cmd, flush=True)
    return subprocess.run(cmd, shell=True).returncode == 0


def find_input():
    if os.environ.get("ARIN_IN"):
        return os.environ["ARIN_IN"]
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
    sh("pip install -q 'diffusers>=0.35' transformers accelerate 'bitsandbytes>=0.45.0' ftfy sentencepiece protobuf "
       "scipy einops torchaudio av imageio imageio-ffmpeg opencv-python-headless onnxruntime-gpu peft "
       "huggingface_hub safetensors requests")
import numpy as np  # noqa: E402
import torch  # noqa: E402
from PIL import Image  # noqa: E402

MID = "Wan-AI/Wan2.2-TI2V-5B-Diffusers"
# FastWan 2.2 (owner's request, 2026-12-14): the same 5B Wan 2.2 distilled to 3 steps without guidance (Apache-2.0).
FMID = "FastVideo/FastWan2.2-TI2V-5B-FullAttn-Diffusers"
# AnyID (owner's request, 2026-12-14, experimental): an add-on for this same Wan 2.2 that keeps a person's face from a
# reference picture (CC BY-NC-SA 4.0: non-commercial use).
ANYID = "JonneyWang/AnyID"
LTX23_MID = "diffusers/LTX-2.3-Distilled-Diffusers"
LTX23_FULL_MID = "diffusers/LTX-2.3-Diffusers"
LTX23_LORA_DEFAULT_URL = "https://huggingface.co/Lightricks/LTX-2.3/blob/main/ltx-2.3-22b-distilled-lora-384-1.1.safetensors"
LTX23_HDR_LORA_REPO = "Lightricks/LTX-2.3-22b-IC-LoRA-HDR"
LTX23_HDR_LORA_FILE = "ltx-2.3-22b-ic-lora-hdr-0.9.safetensors"
LTX23_SFB_LORA_REPO = "lynaNSFW/LTX_23SexFromBehind"
LTX23_HELPER_LORA_REPO = "chfm/nsfw-helper-multi-concept-experimental-ltx-2.3"
LTX23_MOTION_LORA_REPO = "Muapi/ltx-2.3-ltx2-better-nsfw-motion"
KANDINSKY6_MID = "kandinskylab/Kandinsky-6.0-Lite-distill-5s-Diffusers"
WAN_A14B_T2V_MID = "Wan-AI/Wan2.2-T2V-A14B-Diffusers"
WAN_A14B_I2V_MID = "Wan-AI/Wan2.2-I2V-A14B-Diffusers"
WAN21_MID = "Wan-AI/Wan2.1-T2V-1.3B-Diffusers"
WAN21_NTM_REPO = "SvetKochnev/wan2.1_1.3b_female_anatomy"
WAN21_NTM_FILE = "wan2.1_1.3b_female_anatomy_ntm.safetensors"
WAN21_SEX_REPO = "NSFW-API/Sex_Helper_For_NSFW_Wan_1.3B"
WAN21_SEX_FILE = "sex_helper_nsfw_wan_1.3b.safetensors"
WAN21_NTM_WEIGHT = 0.75
WAN21_SEX_WEIGHT = 0.85
# Wan 2.2 A14B NSFW LoRA (owner's request, 2026-12-16): "WAN General NSFW 2.2" (CubeyAI) High-noise + Low-noise pair.
# Wan 2.2 A14B is a two-expert MoE: the High LoRA goes on transformer (high-noise stage), the Low LoRA on
# transformer_2 (low-noise stage). Trained for 14B T2V (480p-720p) and 480p I2V; free, no login, Hugging Face mirror.
WAN_A14B_NSFW_REPO = "wiikoo/WAN-LORA"
WAN_A14B_NSFW_HIGH_FILE = "wan2.2/NSFW-22-H-e8.safetensors"
WAN_A14B_NSFW_LOW_FILE = "wan2.2/NSFW-22-L-e8.safetensors"
WAN_A14B_NSFW_HIGH_URL = "https://huggingface.co/wiikoo/WAN-LORA/resolve/main/wan2.2/NSFW-22-H-e8.safetensors"
WAN_A14B_NSFW_LOW_URL = "https://huggingface.co/wiikoo/WAN-LORA/resolve/main/wan2.2/NSFW-22-L-e8.safetensors"
WAN_A14B_NSFW_WEIGHT = 0.75
WAN_A14B_NSFW_TRIGGER = "nsfwsks"
# Wan 2.2 A14B body/anatomy helpers (owner's request, 2026-12-16): "Femaled-Vaginus - Female Body Enhancer" (the Wan 2.2
# counterpart of the Wan 2.1 NTM anatomy LoRA) and "Pussy and Anus LoRA" by HearmemanAI. Both are High+Low pairs.
WAN_A14B_ANATOMY_HIGH_URL = "https://huggingface.co/yeqiu168182/Wan2.2-T2V-Femaled-Vaginus-High-v1/resolve/main/Wan2.2-T2V-Femaled-Vaginus-High-v1.safetensors"
WAN_A14B_ANATOMY_LOW_URL = "https://huggingface.co/yeqiu168182/Wan2.2-T2V-Femaled-Vaginus-Low-V1/resolve/main/Wan2.2-T2V-Femaled-Vaginus-Low-V1.safetensors"
WAN_A14B_ANATOMY_WEIGHT = 0.60
WAN_A14B_PUSSY_HIGH_URL = "https://huggingface.co/iercurenc/Wan_2.2_Pussy_and_Anus_LoRA/resolve/main/PussyLoRA_HighNoise_Wan2.2_HearmemanAI.safetensors"
WAN_A14B_PUSSY_LOW_URL = "https://huggingface.co/iercurenc/Wan_2.2_Pussy_and_Anus_LoRA/resolve/main/PussyLoRA_LowNoise_Wan2.2_HearmemanAI.safetensors"
WAN_A14B_PUSSY_WEIGHT = 0.60
WAN_A14B_PUSSY_TRIGGER = "vagina"
# Wan 2.2 A14B Sex helper: explicit POV missionary motion, T2V High+Low pair (also expands onto the I2V model).
WAN_A14B_SEX_HELPER_HIGH_URL = "https://huggingface.co/wiikoo/WAN-LORA/resolve/main/wan2.2/wan2.2_t2v_highnoise_pov_missionary_v1.0.safetensors"
WAN_A14B_SEX_HELPER_LOW_URL = "https://huggingface.co/wiikoo/WAN-LORA/resolve/main/wan2.2/wan2.2_t2v_lownoise_pov_missionary_v1.0.safetensors"
WAN_A14B_SEX_HELPER_WEIGHT = 0.70
NEG = ("cartoon, anime, illustration, painting, 3d render, cgi, deformed, distorted face, extra fingers, extra limbs, "
       "blurry, static, frozen, low quality, text, watermark")
pipes = {}


def load(kind, mid=MID, anyid=False):
    """The Wan pipeline for 'i2v' (from a picture) or 't2v' (from a description), spread over the GPUs."""
    key = (kind if mid == MID else f"{kind}:{mid}") + (":anyid" if anyid else "")
    if key in pipes:
        return pipes[key]
    from diffusers import AutoencoderKLWan, WanImageToVideoPipeline, WanPipeline
    # The other kind of the same model is loaded: share its parts, no second load (2026-12-14: a scene's first shot is
    # from its text, the next ones continue from a picture).
    other = ("i2v" if kind == "t2v" else "t2v") + key[3:]
    if other in pipes:
        pipes[key] = (WanImageToVideoPipeline if kind == "i2v" else WanPipeline).from_pipe(pipes[other])
        return pipes[key]
    watch = download_watch(mid, ("transformer/", "text_encoder/", "vae/"), "FastWan 2.2" if mid == FMID else "Wan 2.2")
    for p in list(pipes):
        del pipes[p]
    torch.cuda.empty_cache()
    vae = AutoencoderKLWan.from_pretrained(mid, subfolder="vae", torch_dtype=torch.float32)
    cls = WanImageToVideoPipeline if kind == "i2v" else WanPipeline
    # T4 GPUs have no bfloat16: float16, the VAE in float32. Two GPUs: split the model over both; one: offload.
    try:
        if torch.cuda.device_count() > 1:
            pipe = cls.from_pretrained(mid, vae=vae, torch_dtype=torch.float16, device_map="balanced")
        else:
            raise RuntimeError("one GPU")
    except Exception as e:
        print("balanced placement not possible:", e, flush=True)
        pipe = cls.from_pretrained(mid, vae=vae, torch_dtype=torch.float16)
        # A big GPU (Modal's L40S, 48 GB): the whole model stays on it; a small one: parts wait in memory.
        if torch.cuda.get_device_properties(0).total_memory > 40 * 1024 ** 3:
            pipe.to("cuda")
        else:
            pipe.enable_model_cpu_offload()
    if anyid:
        pipe.load_lora_weights(ANYID)
    if mid == FMID:   # FastWan's few-step setting, as its demos run it
        from diffusers import UniPCMultistepScheduler
        pipe.scheduler = UniPCMultistepScheduler.from_config(pipe.scheduler.config, flow_shift=5.0)
    watch.set()
    report["model"] = ("FastWan2.2 TI2V-5B" if mid == FMID else "Wan2.2 TI2V-5B") + f" ({kind})"
    pipes[key] = pipe
    return pipe


def fetch_a14b_lora(url, filename, repo, repo_file):
    """Download one Wan 2.2 A14B LoRA (cached); returns the local .safetensors path."""
    import requests
    from urllib.parse import urlparse
    url = str(url or "").strip()
    if not url:
        from huggingface_hub import hf_hub_download
        return hf_hub_download(repo_id=repo, filename=repo_file)
    name = os.path.basename(urlparse(url).path) or filename
    if not name.lower().endswith(".safetensors"):
        name = filename
    local = os.path.join(MODELS, "loras", name)
    os.makedirs(os.path.dirname(local), exist_ok=True)
    if not os.path.isfile(local) or os.path.getsize(local) < 16 * 1024 * 1024:
        tmp = local + ".part"
        r = requests.get(url, stream=True, timeout=(30, 900), headers={"User-Agent": "Arin-MovieMaker/1.0"})
        r.raise_for_status()
        with open(tmp, "wb") as f:
            for chunk in r.iter_content(1024 * 1024):
                if chunk:
                    f.write(chunk)
        os.replace(tmp, local)
    return local


def load_wan21(job):
    """Wan 2.1 T2V-1.3B with optional NTM and Sex-helper LoRAs; cloud GPU only."""
    key = ("wan21", bool(job.get("wan21_ntm")), bool(job.get("wan21_sexhelper")), job.get("wan21_sex_lora_url", ""))
    if key in pipes:
        return pipes[key]
    from diffusers import AutoencoderKLWan, WanPipeline
    from huggingface_hub import hf_hub_download
    for old in list(pipes):
        del pipes[old]
    torch.cuda.empty_cache()
    watch = download_watch(WAN21_MID, ("transformer/", "text_encoder/", "vae/"), "Wan 2.1 T2V-1.3B")
    vae = AutoencoderKLWan.from_pretrained(WAN21_MID, subfolder="vae", torch_dtype=torch.float32)
    pipe = WanPipeline.from_pretrained(WAN21_MID, vae=vae, torch_dtype=torch.float16)
    adapter_names = []
    adapter_weights = []
    if job.get("wan21_ntm"):
        try:
            ntm_path = hf_hub_download(repo_id=WAN21_NTM_REPO, filename=WAN21_NTM_FILE)
            pipe.load_lora_weights(os.path.dirname(ntm_path), weight_name=os.path.basename(ntm_path), adapter_name="ntm_female_anatomy")
            adapter_names.append("ntm_female_anatomy")
            adapter_weights.append(WAN21_NTM_WEIGHT)
        except Exception as e:
            print(f"Wan 2.1 LoRA 'ntm_female_anatomy' skipped: {e}", flush=True)
    if job.get("wan21_sexhelper"):
        try:
            # Prefer the user's direct URL when supplied; otherwise use the HF checkpoint
            # already referenced by this project's Wan 2.1 offline setup.
            url = str(job.get("wan21_sex_lora_url", "")).strip()
            if url:
                import requests
                from urllib.parse import urlparse
                filename = os.path.basename(urlparse(url).path)
                if not filename.lower().endswith(".safetensors"):
                    filename = str(job.get("wan21_sex_lora_filename") or "Porn-000040.safetensors")
                local = os.path.join(MODELS, filename)
                os.makedirs(MODELS, exist_ok=True)
                if not os.path.isfile(local) or os.path.getsize(local) < 1024 * 1024:
                    response = requests.get(url, stream=True, timeout=(30, 600), headers={"User-Agent": "Arin-MovieMaker/1.0"})
                    response.raise_for_status()
                    tmp = local + ".part"
                    with open(tmp, "wb") as f:
                        for chunk in response.iter_content(1024 * 1024):
                            if chunk: f.write(chunk)
                    os.replace(tmp, local)
            else:
                local = hf_hub_download(repo_id=WAN21_SEX_REPO, filename=WAN21_SEX_FILE)
            pipe.load_lora_weights(os.path.dirname(local), weight_name=os.path.basename(local), adapter_name="sex_helper")
            adapter_names.append("sex_helper")
            adapter_weights.append(WAN21_SEX_WEIGHT)
        except Exception as e:
            print(f"Wan 2.1 LoRA 'sex_helper' skipped: {e}", flush=True)
    if adapter_names:
        try:
            pipe.set_adapters(adapter_names, adapter_weights=adapter_weights)
        except TypeError:
            pipe.transformer.set_adapters(adapter_names, weights=adapter_weights)
    if torch.cuda.get_device_properties(0).total_memory > 12 * 1024 ** 3:
        pipe.to("cuda")
    else:
        pipe.enable_model_cpu_offload()
    watch.set()
    report["model"] = "Wan 2.1 T2V-1.3B" + (" + " + " + ".join(adapter_names) if adapter_names else "")
    pipes[key] = pipe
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
    if a.size and np.nanmin(a) < -0.05 and np.nanmax(a) <= 1.05:
        a = (a + 1.0) * 127.5
    elif a.size and np.nanmax(a) <= 1.0:
        a = a * 255.0
    return np.nan_to_num(a).clip(0, 255).astype(np.uint8)


def good(frames):
    a = np.asarray(frames[len(frames) // 2]).astype(np.float32)
    if not np.isfinite(a).all():
        return False
    return as_uint8(frames[len(frames) // 2]).mean() > 8


def is_blown_up(frames):
    """Detects neon/rainbow latent blow-up frames caused by stacked LoRA + CFG overflow."""
    u = as_uint8(frames[len(frames) // 2])
    if u.ndim != 3 or u.shape[-1] < 3:
        return False
    rgb = u[..., :3].astype(np.float32)
    chroma = rgb.max(axis=-1) - rgb.min(axis=-1)
    neon_ratio = float((chroma > 150).mean())
    extreme_ratio = float(((rgb >= 225).any(axis=-1) & (rgb <= 30).any(axis=-1)).mean())
    return neon_ratio > 0.25 and extreme_ratio > 0.04


def scene_start(job):
    """The last frame of the shot just before, when it is in the same scene and was filmed in this run (owner's request,
    2026-12-14: the same people carry on through a scene)."""
    prev = next((j for j in JOBS if j["i"] == job["i"] - 1), None)
    raw = os.path.join(OUT, f"s{job['i'] - 1}.raw.mp4")
    if not prev or not job.get("scene") or prev.get("scene") != job.get("scene") or not os.path.exists(raw):
        return None
    last = f"/tmp/last_{job['i'] - 1}.png"
    subprocess.run(["ffmpeg", "-y", "-loglevel", "error", "-sseof", "-0.2", "-i", raw, "-frames:v", "1", "-update", "1",
                    last], timeout=60)
    if not os.path.exists(last):
        return None
    img = Image.open(last).convert("RGB")
    if is_blown_up([img]):
        print(f"shot {job['i'] + 1}: skipping corrupted previous frame", flush=True)
        return None
    print(f"shot {job['i'] + 1}: continuing from the last frame of shot {job['i']}", flush=True)
    return img


def portrait(job, w, h):
    """AnyID's reference: one realistic portrait of the shot's first character, made once by Wan 2.2 and kept."""
    cast = job.get("cast") or []
    if not cast:
        return None
    c = cast[0]
    path = os.path.join(OUT, f"portrait_{c['id']}.png")
    if not os.path.exists(path):
        pipe = load("t2v")
        kw = dict(prompt="photorealistic portrait photo of a real person, face clearly visible, plain background, soft "
                         "light. " + c["look"], negative_prompt=NEG, height=h, width=w, num_frames=5,
                  guidance_scale=5.0, num_inference_steps=30)
        if job.get("seed") is not None:
            kw["generator"] = torch.Generator("cpu").manual_seed(int(job["seed"]))
        frames = pipe(**kw).frames[0]
        Image.fromarray(as_uint8(frames[0])).save(path)
    return Image.open(path).convert("RGB")


def make_clip(job, engine, k=0, n=1):
    from diffusers.utils import export_to_video
    i = job["i"]
    w, h = (480, 832) if job.get("vertical") else (832, 480)
    image = None
    if job.get("image"):
        image = Image.open(os.path.join(IN, job["image"])).convert("RGB")
    frames = None
    if engine == "wan21":
        prompt = job["prompt"]
        if job.get("wan21_ntm") and "ntm" not in prompt.lower():
            prompt = "NTM, " + prompt
        pipe = load_wan21(job)
        kw = dict(prompt=prompt, height=h, width=w, num_frames=81, guidance_scale=5.0,
                  num_inference_steps=30, callback_on_step_end=film_progress(k, n, "Wan 2.1 T2V-1.3B"))
        if job.get("seed") is not None:
            kw["generator"] = torch.Generator("cpu").manual_seed(int(job["seed"]))
        kw["negative_prompt"] = NEG
        frames = pipe(**kw).frames[0]
        if not good(frames):
            raise RuntimeError("Wan 2.1 generated a black clip")
        fps = 15
        image = None
    elif engine == "ltx23":
        import gc, inspect, re as _re
        w, h = (512, 832) if job.get("vertical") else (832, 512)
        if image is None:
            image = scene_start(job)
        use_prompt = (job.get("motion_prompt") or job["prompt"]) if image is not None else job["prompt"]
        from diffusers import LTX2Pipeline, LTX2ImageToVideoPipeline
        from diffusers.pipelines.ltx2.utils import DISTILLED_SIGMA_VALUES
        ltx_lora_on = bool(job.get("ltx23_lora"))
        ltx_lora_url = str(job.get("ltx23_lora_url") or LTX23_LORA_DEFAULT_URL).strip()
        try:
            ltx_lora_weight = max(0.0, min(2.0, float(job.get("ltx23_lora_weight", 0.8))))
        except Exception:
            ltx_lora_weight = 0.8
        if ltx_lora_weight <= 0.0:
            ltx_lora_on = False
        ltx_hdr_on = bool(job.get("ltx23_hdr"))
        ltx_hdr_repo = str(job.get("ltx23_hdr_repo") or LTX23_HDR_LORA_REPO).strip()
        ltx_hdr_file = str(job.get("ltx23_hdr_file") or LTX23_HDR_LORA_FILE).strip()
        try:
            ltx_hdr_weight = max(0.0, min(2.0, float(job.get("ltx23_hdr_weight", 1.0))))
        except Exception:
            ltx_hdr_weight = 1.0
        if ltx_hdr_weight <= 0.0:
            ltx_hdr_on = False
        ltx_sfb_on = bool(job.get("ltx23_sfb"))
        ltx_sfb_repo = str(job.get("ltx23_sfb_repo") or LTX23_SFB_LORA_REPO).strip()
        ltx_sfb_trigger = str(job.get("ltx23_sfb_trigger") or "sfbehind").strip()
        try:
            ltx_sfb_weight = max(0.0, min(2.0, float(job.get("ltx23_sfb_weight", 0.85))))
        except Exception:
            ltx_sfb_weight = 0.85
        if ltx_sfb_weight <= 0.0:
            ltx_sfb_on = False
        ltx_helper_on = bool(job.get("ltx23_helper"))
        ltx_helper_repo = str(job.get("ltx23_helper_repo") or LTX23_HELPER_LORA_REPO).strip()
        try:
            ltx_helper_weight = max(0.0, min(2.0, float(job.get("ltx23_helper_weight", 0.65))))
        except Exception:
            ltx_helper_weight = 0.65
        if ltx_helper_weight <= 0.0:
            ltx_helper_on = False
        ltx_motion_on = bool(job.get("ltx23_motion"))
        ltx_motion_repo = str(job.get("ltx23_motion_repo") or LTX23_MOTION_LORA_REPO).strip()
        try:
            ltx_motion_weight = max(0.0, min(2.0, float(job.get("ltx23_motion_weight", 0.6))))
        except Exception:
            ltx_motion_weight = 0.6
        if ltx_motion_weight <= 0.0:
            ltx_motion_on = False
        if ltx_sfb_on and not (ltx_helper_on or ltx_motion_on) and ltx_sfb_trigger and ltx_sfb_trigger.lower() not in use_prompt.lower():
            use_prompt = f"{ltx_sfb_trigger}, {use_prompt}"
        hf_tok = str(job.get("hf_token") or os.environ.get("HF_TOKEN") or os.environ.get("HUGGING_FACE_HUB_TOKEN") or "").strip() or None
        if hf_tok and not os.environ.get("HF_TOKEN"):
            os.environ["HF_TOKEN"] = hf_tok
        is_distilled_lora = ltx_lora_on and ("distilled" in ltx_lora_url.lower())
        base_mid = LTX23_FULL_MID if is_distilled_lora else LTX23_MID
        lora_sig = (
            ltx_lora_url if ltx_lora_on else "",
            round(ltx_lora_weight, 2) if ltx_lora_on else 0.0,
            ltx_hdr_repo if ltx_hdr_on else "",
            round(ltx_hdr_weight, 2) if ltx_hdr_on else 0.0,
            ltx_sfb_repo if ltx_sfb_on else "",
            round(ltx_sfb_weight, 2) if ltx_sfb_on else 0.0,
            ltx_helper_repo if ltx_helper_on else "",
            round(ltx_helper_weight, 2) if ltx_helper_on else 0.0,
            ltx_motion_repo if ltx_motion_on else "",
            round(ltx_motion_weight, 2) if ltx_motion_on else 0.0,
        )
        lora_tag = f":{abs(hash(lora_sig)) % 100000}" if (ltx_lora_on or ltx_hdr_on or ltx_sfb_on or ltx_helper_on or ltx_motion_on) else ""
        key = ("ltx23:i2v" if image is not None else "ltx23:t2v") + lora_tag
        if key not in pipes:
            cls = LTX2ImageToVideoPipeline if image is not None else LTX2Pipeline
            other = ("ltx23:t2v" if image is not None else "ltx23:i2v") + lora_tag
            if other in pipes:
                pipes[key] = cls.from_pipe(pipes[other])
                pipes[key]._arin_ltx_adapters = getattr(pipes[other], "_arin_ltx_adapters", ([], []))
                pipes[key]._arin_ltx_distilled = getattr(pipes[other], "_arin_ltx_distilled", True)
                pipes[key]._arin_ltx_embeds = getattr(pipes[other], "_arin_ltx_embeds", None)
                pipes[key]._arin_ltx_low_vram = getattr(pipes[other], "_arin_ltx_low_vram", False)
            else:
                watch = download_watch(base_mid, ("transformer/", "text_encoder/", "vae/", "connectors/", "audio_vae/", "vocoder/"), "LTX-2.3")
                for p in list(pipes):
                    del pipes[p]
                gc.collect()
                torch.cuda.empty_cache()
                _local_ltx = None
                if base_mid == LTX23_FULL_MID:
                    for _cand_dir in ("/kaggle/input/arin-ltx23-cache", "/kaggle/input/datasets/arin-ltx23-cache"):
                        if os.path.isfile(os.path.join(_cand_dir, "model_index.json")):
                            _local_ltx = _cand_dir
                            break
                    if _local_ltx is None:
                        _hits = glob.glob("/kaggle/input/**/arin-ltx23-cache/model_index.json", recursive=True)
                        if _hits:
                            _local_ltx = os.path.dirname(_hits[0])
                load_src = _local_ltx or base_mid
                if _local_ltx:
                    print(f"LTX-2.3: using mounted Kaggle cache at {_local_ltx} (0 download, 0 GB /tmp)", flush=True)
                dt = torch.bfloat16 if torch.cuda.is_bf16_supported() else torch.float16
                n_gpus = torch.cuda.device_count() if torch.cuda.is_available() else 0
                gpu_vram_gb = (torch.cuda.get_device_properties(0).total_memory / (1024 ** 3)) if n_gpus else 0.0
                low_vram = (gpu_vram_gb > 0) and (gpu_vram_gb < 36.0)
                pre_embeds = None
                used_device_map = False
                if low_vram:
                    # Kaggle T4x2 / low-VRAM fast path:
                    # Phase 1: load 4-bit Gemma-3 once, pre-encode all LTX prompts, then completely unload Gemma-3.
                    # Phase 2: load 4-bit NF4 transformer split across both T4s (all LoRAs + VAE + audio stay full fp16).
                    from diffusers import PipelineQuantizationConfig
                    bnb_kwargs = {
                        "load_in_4bit": True,
                        "bnb_4bit_quant_type": "nf4",
                        "bnb_4bit_use_double_quant": True,
                        "bnb_4bit_compute_dtype": dt,
                    }
                    # Collect every unique prompt this LTX batch will use (with SFB trigger if enabled).
                    batch_prompts = []
                    for _j in JOBS:
                        for _cand in (_j.get("prompt"), _j.get("motion_prompt")):
                            if not _cand:
                                continue
                            _cp = str(_cand)
                            if ltx_sfb_on and not (ltx_helper_on or ltx_motion_on) and ltx_sfb_trigger and ltx_sfb_trigger.lower() not in _cp.lower():
                                _cp = f"{ltx_sfb_trigger}, {_cp}"
                            if _cp not in batch_prompts:
                                batch_prompts.append(_cp)
                    try:
                        prog(8, f"LTX-2.3 T4 mode: encoding {len(batch_prompts)} prompt(s) with 4-bit Gemma-3")
                        te_qcfg = PipelineQuantizationConfig(
                            quant_backend="bitsandbytes_4bit",
                            quant_kwargs=bnb_kwargs,
                            components_to_quantize=["text_encoder"],
                        )
                        te_pipe = LTX2Pipeline.from_pretrained(
                            load_src,
                            transformer=None,
                            vae=None,
                            audio_vae=None,
                            vocoder=None,
                            quantization_config=te_qcfg,
                            torch_dtype=dt,
                            device_map="balanced" if n_gpus >= 2 else "cuda",
                            token=hf_tok,
                        )
                        pre_embeds = {}
                        with torch.no_grad():
                            for _cp in batch_prompts:
                                _ep = te_pipe.encode_prompt(
                                    prompt=_cp,
                                    do_classifier_free_guidance=(base_mid == LTX23_FULL_MID),
                                    device=torch.device("cuda:0"),
                                    dtype=dt,
                                )
                                pre_embeds[_cp] = tuple(t.detach().to("cpu") if isinstance(t, torch.Tensor) else t for t in _ep)
                        del te_pipe
                        gc.collect()
                        torch.cuda.empty_cache()
                        print(f"LTX-2.3 Phase 1 done: pre-encoded {len(pre_embeds)} prompt(s) and unloaded Gemma-3", flush=True)
                        # Free ~24 GB of cached text_encoder safetensors on ephemeral /tmp scratch disks (never touches Modal /models/hf)
                        _hf_home = os.environ.get("HF_HOME", "/tmp/hf")
                        if _hf_home.startswith("/tmp") and not _local_ltx:
                            import shutil as _shutil
                            _free_before = _shutil.disk_usage("/tmp").free / (1024 ** 3)
                            _repo_dir = os.path.join(_hf_home, "hub", "models--" + base_mid.replace("/", "--"))
                            _freed = 0
                            if os.path.isdir(_repo_dir):
                                for _sf in glob.glob(os.path.join(_repo_dir, "snapshots", "*", "text_encoder", "*.safetensors")):
                                    try:
                                        _real = os.path.realpath(_sf)
                                        if os.path.isfile(_real) and _real.startswith(_repo_dir):
                                            _freed += os.path.getsize(_real)
                                            os.remove(_real)
                                        if os.path.lexists(_sf):
                                            os.remove(_sf)
                                    except Exception:
                                        pass
                            _free_after = _shutil.disk_usage("/tmp").free / (1024 ** 3)
                            print(f"LTX-2.3 /tmp cache cleanup: freed {_freed / (1024 ** 3):.1f} GB (free /tmp: {_free_before:.1f} -> {_free_after:.1f} GB)", flush=True)
                    except Exception as _e:
                        print(f"LTX-2.3 Phase 1 pre-encode fallback ({_e})", flush=True)
                        pre_embeds = None
                        gc.collect()
                        torch.cuda.empty_cache()
                    tr_qcfg = PipelineQuantizationConfig(
                        quant_backend="bitsandbytes_4bit",
                        quant_kwargs=bnb_kwargs,
                        components_to_quantize=["transformer"] if pre_embeds is not None else ["transformer", "text_encoder"],
                    )
                    load_kw = dict(quantization_config=tr_qcfg, torch_dtype=dt, token=hf_tok)
                    if pre_embeds is not None:
                        load_kw["text_encoder"] = None
                        load_kw["tokenizer"] = None
                    if n_gpus >= 2 and pre_embeds is not None:
                        try:
                            max_mem = {gi: f"{max(10, int(gpu_vram_gb - 2))}GiB" for gi in range(n_gpus)}
                            max_mem["cpu"] = "24GiB"
                            pipe = cls.from_pretrained(load_src, device_map="balanced", max_memory=max_mem, **load_kw)
                            used_device_map = True
                            print(f"LTX-2.3 Phase 2: 4-bit NF4 split across {n_gpus} GPUs (full-fp16 LoRAs + VAE)", flush=True)
                        except Exception as _dm_err:
                            print(f"LTX-2.3 dual-GPU device_map fallback ({_dm_err}) — using offload", flush=True)
                            pipe = cls.from_pretrained(load_src, **load_kw)
                    else:
                        pipe = cls.from_pretrained(load_src, **load_kw)
                else:
                    pipe = cls.from_pretrained(load_src, torch_dtype=dt, token=hf_tok)
                ad_names, ad_weights, ad_labels = [], [], []
                if ltx_lora_on and ltx_lora_url:
                    try:
                        # Parse HF blob/resolve URL, owner/repo/file, or direct URL (never uses curl).
                        clean_u = _re.sub(r"[?#].*$", "", ltx_lora_url)
                        lp = None
                        loaded_rora = None
                        if os.path.exists(clean_u):
                            lp = clean_u
                        elif "huggingface.co/" in clean_u:
                            tail = clean_u.split("huggingface.co/", 1)[1].strip("/")
                            parts = [x for x in tail.split("/") if x]
                            if len(parts) >= 5 and parts[2] in ("blob", "resolve"):
                                from huggingface_hub import hf_hub_download
                                lp = hf_hub_download(repo_id="/".join(parts[:2]), filename="/".join(parts[4:]), token=hf_tok)
                            elif len(parts) > 2:
                                from huggingface_hub import hf_hub_download
                                lp = hf_hub_download(repo_id="/".join(parts[:2]), filename="/".join(parts[2:]), token=hf_tok)
                            elif len(parts) == 2:
                                pipe.load_lora_weights("/".join(parts[:2]), adapter_name="ltx_rora", token=hf_tok)
                                loaded_rora = "/".join(parts[:2])
                        elif clean_u.startswith("http://") or clean_u.startswith("https://"):
                            import requests
                            cache_dir = os.path.join(os.environ.get("HF_HOME", "/tmp"), "ltx_rora")
                            os.makedirs(cache_dir, exist_ok=True)
                            fname = os.path.basename(clean_u) or f"ltx_rora_{abs(hash(clean_u)) % 100000}.safetensors"
                            lp = os.path.join(cache_dir, fname)
                            if not (os.path.exists(lp) and os.path.getsize(lp) > 100_000):
                                hdrs = {"Authorization": f"Bearer {hf_tok}"} if (hf_tok and "huggingface.co" in ltx_lora_url) else {}
                                with requests.get(ltx_lora_url, headers=hdrs, stream=True, timeout=600) as r:
                                    r.raise_for_status()
                                    with open(lp + ".part", "wb") as f:
                                        for chunk in r.iter_content(chunk_size=1024 * 1024):
                                            if chunk:
                                                f.write(chunk)
                                os.replace(lp + ".part", lp)
                        else:
                            parts = [x for x in clean_u.split("/") if x]
                            if len(parts) > 2:
                                from huggingface_hub import hf_hub_download
                                lp = hf_hub_download(repo_id="/".join(parts[:2]), filename="/".join(parts[2:]), token=hf_tok)
                            elif len(parts) == 2:
                                pipe.load_lora_weights(clean_u, adapter_name="ltx_rora", token=hf_tok)
                                loaded_rora = clean_u
                        if lp is not None:
                            pipe.load_lora_weights(os.path.dirname(lp), weight_name=os.path.basename(lp), adapter_name="ltx_rora")
                            loaded_rora = os.path.basename(lp)
                        if loaded_rora:
                            ad_names.append("ltx_rora")
                            ad_weights.append(ltx_lora_weight)
                            ad_labels.append(f"LTX Rora ({loaded_rora})")
                            print(f"LTX Rora loaded: {loaded_rora} (strength={ltx_lora_weight}, base={base_mid})", flush=True)
                    except Exception as e:
                        print(f"LTX Rora skipped ({ltx_lora_url}): {e}", flush=True)
                        report["errors"].append(f"LTX Rora couldn't be loaded ({str(e)[:120]}) — running LTX-2.3 without it")
                if ltx_hdr_on:
                    try:
                        from huggingface_hub import hf_hub_download
                        hp = hf_hub_download(repo_id=ltx_hdr_repo, filename=ltx_hdr_file, token=hf_tok)
                        pipe.load_lora_weights(os.path.dirname(hp), weight_name=os.path.basename(hp), adapter_name="ltx_hdr")
                        ad_names.append("ltx_hdr")
                        ad_weights.append(ltx_hdr_weight)
                        ad_labels.append("IC-LoRA HDR")
                        print(f"LTX-2.3 IC-LoRA HDR loaded: {ltx_hdr_file} (strength={ltx_hdr_weight}, base={base_mid})", flush=True)
                    except Exception as e:
                        msg = str(e)
                        if any(x in msg.lower() for x in ("401", "403", "gated", "unauthorized", "access")):
                            hint = "IC-LoRA HDR is gated on Hugging Face — accept its license on HF and save your HF token in Movie Maker"
                        else:
                            hint = f"IC-LoRA HDR couldn't be loaded ({msg[:110]})"
                        print(f"LTX-2.3 IC-LoRA HDR skipped: {msg}", flush=True)
                        report["errors"].append(hint)
                if ltx_sfb_on:
                    try:
                        from huggingface_hub import hf_hub_download, list_repo_files
                        sf_file = None
                        try:
                            files = [f for f in list_repo_files(ltx_sfb_repo, token=hf_tok) if f.lower().endswith(".safetensors")]
                            root_sf = [f for f in files if "/" not in f]
                            sf_file = sorted(root_sf or files)[0] if (root_sf or files) else None
                        except Exception:
                            sf_file = None
                        if sf_file:
                            sp = hf_hub_download(repo_id=ltx_sfb_repo, filename=sf_file, token=hf_tok)
                            pipe.load_lora_weights(os.path.dirname(sp), weight_name=os.path.basename(sp), adapter_name="ltx_sfb")
                        else:
                            pipe.load_lora_weights(ltx_sfb_repo, adapter_name="ltx_sfb", token=hf_tok)
                        # Author recommends keeping Distilled LoRA around 0.6 when stacked with LTX_23SexFromBehind (0.85).
                        if is_distilled_lora and "ltx_rora" in ad_names:
                            idx = ad_names.index("ltx_rora")
                            ad_weights[idx] = min(ad_weights[idx], 0.65)
                        ad_names.append("ltx_sfb")
                        ad_weights.append(ltx_sfb_weight)
                        ad_labels.append("Sex From Behind")
                        print(f"LTX-2.3 Sex From Behind LoRA loaded: {sf_file or ltx_sfb_repo} (strength={ltx_sfb_weight}, base={base_mid})", flush=True)
                    except Exception as e:
                        print(f"LTX-2.3 Sex From Behind LoRA skipped: {e}", flush=True)
                        report["errors"].append(f"LTX-2.3 Sex From Behind LoRA couldn't be loaded ({str(e)[:110]})")
                for _on, _repo, _wt, _ad, _lbl in (
                    (ltx_helper_on, ltx_helper_repo, ltx_helper_weight, "ltx_helper", "Multi-Concept Helper"),
                    (ltx_motion_on, ltx_motion_repo, ltx_motion_weight, "ltx_motion", "Better Motion"),
                ):
                    if not _on:
                        continue
                    try:
                        from huggingface_hub import hf_hub_download, list_repo_files
                        _sf = None
                        try:
                            _files = [f for f in list_repo_files(_repo, token=hf_tok) if f.lower().endswith(".safetensors")]
                            _root = [f for f in _files if "/" not in f]
                            _sf = sorted(_root or _files)[0] if (_root or _files) else None
                        except Exception:
                            _sf = None
                        if _sf:
                            _sp = hf_hub_download(repo_id=_repo, filename=_sf, token=hf_tok)
                            pipe.load_lora_weights(os.path.dirname(_sp), weight_name=os.path.basename(_sp), adapter_name=_ad)
                        else:
                            pipe.load_lora_weights(_repo, adapter_name=_ad, token=hf_tok)
                        ad_names.append(_ad)
                        ad_weights.append(_wt)
                        ad_labels.append(_lbl)
                        print(f"LTX-2.3 {_lbl} LoRA loaded: {_sf or _repo} (strength={_wt}, base={base_mid})", flush=True)
                    except Exception as e:
                        print(f"LTX-2.3 {_lbl} LoRA skipped: {e}", flush=True)
                        report["errors"].append(f"LTX-2.3 {_lbl} LoRA couldn't be loaded ({str(e)[:110]})")
                # Auto-balance when 2+ content LoRAs are stacked together so total weight stays stable.
                _content_idx = [i for i, n in enumerate(ad_names) if n in ("ltx_sfb", "ltx_helper", "ltx_motion")]
                if len(_content_idx) >= 2:
                    for _ci in _content_idx:
                        ad_weights[_ci] = min(ad_weights[_ci], 0.5)
                if not ad_names and (ltx_lora_on or ltx_hdr_on or ltx_sfb_on or ltx_helper_on or ltx_motion_on):
                    print("LTX-2.3 LoRA status: running base model only (requested LoRA(s) failed to load)", flush=True)
                if ad_names:
                    print(f"LTX-2.3 active LoRAs: {', '.join(ad_labels)} (weights={ad_weights})", flush=True)
                    try:
                        pipe.set_adapters(ad_names, adapter_weights=ad_weights)
                    except TypeError:
                        pipe.transformer.set_adapters(ad_names, weights=ad_weights)
                    if used_device_map and hasattr(pipe, "transformer") and pipe.transformer is not None:
                        for _m in pipe.transformer.modules():
                            _bl = getattr(_m, "base_layer", None)
                            if _bl is not None and hasattr(_bl, "weight") and getattr(_bl.weight, "device", None) is not None:
                                _target_dev = _bl.weight.device
                                for _attr in ("lora_A", "lora_B", "lora_embedding_A", "lora_embedding_B"):
                                    _d = getattr(_m, _attr, None)
                                    if _d is not None and hasattr(_d, "values"):
                                        for _sub in _d.values():
                                            try:
                                                _sub.to(_target_dev)
                                            except Exception:
                                                pass
                if not used_device_map:
                    if low_vram and pre_embeds is None and hasattr(pipe, "enable_sequential_cpu_offload"):
                        pipe.enable_sequential_cpu_offload()
                    else:
                        pipe.enable_model_cpu_offload()
                if low_vram and hasattr(pipe, "vae") and pipe.vae is not None:
                    for _fn in ("enable_tiling", "enable_slicing"):
                        if hasattr(pipe.vae, _fn):
                            try:
                                getattr(pipe.vae, _fn)()
                            except Exception:
                                pass
                watch.set()
                pipe._arin_ltx_adapters = (ad_names, ad_weights)
                pipe._arin_ltx_distilled = (base_mid == LTX23_MID) or (is_distilled_lora and ("ltx_rora" in ad_names))
                pipe._arin_ltx_embeds = pre_embeds
                pipe._arin_ltx_low_vram = low_vram
                report["model"] = "LTX-2.3 (Video+Audio)" + (f" + {' + '.join(ad_labels)}" if ad_labels else "")
                prog(20, f"{report['model']} ready — starting shot {k + 1} of {n}")
                pipes[key] = pipe
        pipe = pipes[key]
        sig_params = inspect.signature(pipe.__call__).parameters
        use_distilled = getattr(pipe, "_arin_ltx_distilled", True)
        kw = dict(height=h, width=w, num_frames=81, frame_rate=24.0,
                  num_inference_steps=8 if use_distilled else 25,
                  guidance_scale=1.0 if use_distilled else 3.0,
                  output_type="pil", return_dict=False,
                  callback_on_step_end=film_progress(k, n, "LTX-2.3"))
        _pre_map = getattr(pipe, "_arin_ltx_embeds", None)
        if _pre_map and use_prompt in _pre_map:
            _ep = _pre_map[use_prompt]
            _exec = getattr(pipe, "_execution_device", None)
            _dev = _exec if (_exec is not None and getattr(_exec, "type", "") == "cuda") else (torch.device("cuda:0") if torch.cuda.is_available() else torch.device("cpu"))
            _dt = getattr(pipe, "dtype", None) or (torch.bfloat16 if torch.cuda.is_bf16_supported() else torch.float16)
            kw["prompt_embeds"] = _ep[0].to(device=_dev, dtype=_dt)
            if len(_ep) > 1 and _ep[1] is not None:
                kw["prompt_attention_mask"] = _ep[1].to(device=_dev)
            if not use_distilled:
                if len(_ep) > 2 and _ep[2] is not None:
                    kw["negative_prompt_embeds"] = _ep[2].to(device=_dev, dtype=_dt)
                    if len(_ep) > 3 and _ep[3] is not None:
                        kw["negative_prompt_attention_mask"] = _ep[3].to(device=_dev)
                else:
                    kw["guidance_scale"] = 1.0
        else:
            kw["prompt"] = use_prompt
        if use_distilled:
            kw["sigmas"] = DISTILLED_SIGMA_VALUES
        if "use_cross_timestep" in sig_params:
            kw["use_cross_timestep"] = True
        if job.get("seed") is not None:
            kw["generator"] = torch.Generator("cpu").manual_seed(int(job["seed"]))
        if image is not None:
            kw["image"] = image.resize((w, h))
        out_res = pipe(**kw)
        video_out, audio_out = (out_res[0], out_res[1]) if isinstance(out_res, tuple) and len(out_res) > 1 else (out_res[0] if isinstance(out_res, tuple) else out_res, None)
        frames = video_out[0]
        if (not good(frames) or is_blown_up(frames)) and getattr(pipe, "_arin_ltx_adapters", ([], []))[0]:
            ad_names, ad_weights = pipe._arin_ltx_adapters
            print(f"LTX-2.3 shot {k + 1} blew up — retrying with softer LTX LoRA weights", flush=True)
            softer = [round(w * 0.72, 3) for w in ad_weights]
            try:
                pipe.set_adapters(ad_names, adapter_weights=softer)
            except Exception:
                try:
                    pipe.transformer.set_adapters(ad_names, weights=softer)
                except Exception:
                    pass
            if job.get("seed") is not None:
                kw["generator"] = torch.Generator("cpu").manual_seed(int(job["seed"]) + 101)
            try:
                out_res = pipe(**kw)
                video_out, audio_out = (out_res[0], out_res[1]) if isinstance(out_res, tuple) and len(out_res) > 1 else (out_res[0] if isinstance(out_res, tuple) else out_res, None)
                frames = video_out[0]
            finally:
                try:
                    pipe.set_adapters(ad_names, adapter_weights=ad_weights)
                except Exception:
                    try:
                        pipe.transformer.set_adapters(ad_names, weights=ad_weights)
                    except Exception:
                        pass
        if not good(frames):
            raise RuntimeError("LTX-2.3 generated a black clip")
        fps = 24
        if audio_out is not None and hasattr(pipe, "vocoder"):
            try:
                import wave
                v_tmp = f"/tmp/ltx_v_{i}.mp4"
                a_tmp = f"/tmp/ltx_a_{i}.wav"
                export_to_video(frames, v_tmp, fps=fps)
                _aud0 = audio_out[0]
                aud = _aud0.float().cpu().numpy() if hasattr(_aud0, "cpu") else np.asarray(_aud0, dtype=np.float32)
                if aud.ndim == 2 and aud.shape[0] <= 2 and aud.shape[1] > 2:
                    aud = aud.T
                ch = 1 if aud.ndim == 1 else aud.shape[1]
                pcm = np.clip(aud, -1.0, 1.0)
                pcm = (pcm * 32767.0).astype(np.int16)
                sr = int(getattr(pipe.vocoder.config, "output_sampling_rate", 24000))
                with wave.open(a_tmp, "wb") as wf:
                    wf.setnchannels(ch)
                    wf.setsampwidth(2)
                    wf.setframerate(sr)
                    wf.writeframes(pcm.tobytes())
                out_mp4 = os.path.join(OUT, f"s{i}.raw.mp4")
                if sh(f"ffmpeg -y -loglevel error -i {v_tmp} -i {a_tmp} -c:v copy -c:a aac -shortest {out_mp4}"):
                    if image is None:
                        (frames[0] if isinstance(frames[0], Image.Image) else Image.fromarray(as_uint8(frames[0]))).save(os.path.join(OUT, f"s{i}.jpg"), quality=95)
                    return True
            except Exception as e:
                print("LTX-2.3 audio mux fallback:", e, flush=True)
    elif engine == "kandinsky6":
        w, h = (480, 864) if job.get("vertical") else (864, 480)
        if image is None:
            image = scene_start(job)
        use_prompt = (job.get("motion_prompt") or job["prompt"]) if image is not None else job["prompt"]
        from diffusers import Kandinsky6TI2VAPipeline
        if "kandinsky6" not in pipes:
            watch = download_watch(KANDINSKY6_MID, ("transformer/", "text_encoder/", "vae/"), "Kandinsky 6.0")
            for p in list(pipes):
                del pipes[p]
            torch.cuda.empty_cache()
            dt = torch.bfloat16 if torch.cuda.is_bf16_supported() else torch.float16
            pipe = Kandinsky6TI2VAPipeline.from_pretrained(KANDINSKY6_MID, torch_dtype=dt)
            pipe.enable_model_cpu_offload()
            watch.set()
            pipes["kandinsky6"] = pipe
        pipe = pipes["kandinsky6"]
        kw = dict(prompt=use_prompt, height=h, width=w, num_frames=121,
                  num_inference_steps=10, guidance_scale=1.0,
                  callback_on_step_end=film_progress(k, n, "Kandinsky 6.0"))
        if job.get("seed") is not None:
            kw["generator"] = torch.Generator("cpu").manual_seed(int(job["seed"]))
        if image is not None:
            kw["image"] = image.resize((w, h))
        out = pipe(**kw)
        frames = out.frames[0]
        fps = 24
        audio_out = getattr(out, "audio", None)
        if audio_out is not None:
            try:
                import wave
                v_tmp = f"/tmp/k6_v_{i}.mp4"
                a_tmp = f"/tmp/k6_a_{i}.wav"
                export_to_video(frames, v_tmp, fps=fps)
                _aud0 = audio_out[0]
                aud = _aud0.float().cpu().numpy() if hasattr(_aud0, "cpu") else np.asarray(_aud0, dtype=np.float32)
                if aud.ndim == 2 and aud.shape[0] <= 2 and aud.shape[1] > 2:
                    aud = aud.T
                ch = 1 if aud.ndim == 1 else aud.shape[1]
                pcm = (np.clip(aud, -1.0, 1.0) * 32767.0).astype(np.int16)
                sr = int(getattr(pipe, "audio_sample_rate", 44100))
                with wave.open(a_tmp, "wb") as wf:
                    wf.setnchannels(ch)
                    wf.setsampwidth(2)
                    wf.setframerate(sr)
                    wf.writeframes(pcm.tobytes())
                out_mp4 = os.path.join(OUT, f"s{i}.raw.mp4")
                if sh(f"ffmpeg -y -loglevel error -i {v_tmp} -i {a_tmp} -c:v copy -c:a aac -shortest {out_mp4}"):
                    if image is None:
                        (frames[0] if isinstance(frames[0], Image.Image) else Image.fromarray(as_uint8(frames[0]))).save(os.path.join(OUT, f"s{i}.jpg"), quality=95)
                    return True
            except Exception as e:
                print("Kandinsky 6.0 audio mux fallback:", e, flush=True)
    elif engine == "wan_a14b":
        if image is None:
            image = scene_start(job)
        is_i2v = image is not None
        mid = WAN_A14B_I2V_MID if is_i2v else WAN_A14B_T2V_MID
        lora_on = any(bool(job.get(k)) for k in ("wan_a14b_nsfw", "wan_a14b_anatomy", "wan_a14b_pussy", "wan_a14b_sexhelper"))
        lora_key = "+".join(k for k in ("nsfw", "anatomy", "pussy", "sexhelper") if job.get("wan_a14b_" + k))
        key = ("wan_a14b:i2v" if is_i2v else "wan_a14b:t2v") + ((":" + lora_key) if lora_on else "")
        if key not in pipes:
            import gc
            from diffusers import AutoencoderKLWan, WanPipeline, WanImageToVideoPipeline
            cls = WanImageToVideoPipeline if is_i2v else WanPipeline
            watch = download_watch(mid, ("transformer/", "transformer_2/", "text_encoder/", "vae/"), "Wan 2.2 A14B")
            for p in list(pipes):
                del pipes[p]
            gc.collect()
            torch.cuda.empty_cache()
            dt = torch.bfloat16 if torch.cuda.is_bf16_supported() else torch.float16
            vae = AutoencoderKLWan.from_pretrained(mid, subfolder="vae", torch_dtype=torch.float32)
            pipe = cls.from_pretrained(mid, vae=vae, torch_dtype=dt)
            high_names, high_weights, low_names, low_weights, loaded_tags = [], [], [], [], []
            if lora_on:
                # Each enabled helper is a High-noise + Low-noise LoRA pair: High on transformer (high-noise stage),
                # Low on transformer_2 (low-noise stage). Load LoRAs before enable_model_cpu_offload() so offload hooks
                # cover the injected PEFT layers cleanly.
                pairs = (
                    ("nsfw", job.get("wan_a14b_lora_high_url") or WAN_A14B_NSFW_HIGH_URL,
                     job.get("wan_a14b_lora_low_url") or WAN_A14B_NSFW_LOW_URL,
                     "NSFW-22-H-e8.safetensors", "NSFW-22-L-e8.safetensors",
                     WAN_A14B_NSFW_REPO, WAN_A14B_NSFW_HIGH_FILE, WAN_A14B_NSFW_LOW_FILE,
                     float(job.get("wan_a14b_lora_weight") or WAN_A14B_NSFW_WEIGHT)),
                    ("anatomy_ntm", job.get("wan_a14b_anatomy_high_url") or WAN_A14B_ANATOMY_HIGH_URL,
                     job.get("wan_a14b_anatomy_low_url") or WAN_A14B_ANATOMY_LOW_URL,
                     "Wan2.2-T2V-Femaled-Vaginus-High-v1.safetensors",
                     "Wan2.2-T2V-Femaled-Vaginus-Low-V1.safetensors", None, None, None,
                     float(job.get("wan_a14b_anatomy_weight") or WAN_A14B_ANATOMY_WEIGHT)),
                    ("pussy_anus", job.get("wan_a14b_pussy_high_url") or WAN_A14B_PUSSY_HIGH_URL,
                     job.get("wan_a14b_pussy_low_url") or WAN_A14B_PUSSY_LOW_URL,
                     "PussyLoRA_HighNoise_Wan2.2_HearmemanAI.safetensors",
                     "PussyLoRA_LowNoise_Wan2.2_HearmemanAI.safetensors", None, None, None,
                     float(job.get("wan_a14b_pussy_weight") or WAN_A14B_PUSSY_WEIGHT)),
                    ("sex_helper", job.get("wan_a14b_sexhelper_high_url") or WAN_A14B_SEX_HELPER_HIGH_URL,
                     job.get("wan_a14b_sexhelper_low_url") or WAN_A14B_SEX_HELPER_LOW_URL,
                     "wan2.2_t2v_highnoise_pov_missionary_v1.0.safetensors",
                     "wan2.2_t2v_lownoise_pov_missionary_v1.0.safetensors", None, None, None,
                     float(job.get("wan_a14b_sexhelper_weight") or WAN_A14B_SEX_HELPER_WEIGHT)),
                )
                enabled_pair = {
                    "nsfw": bool(job.get("wan_a14b_nsfw")),
                    "anatomy_ntm": bool(job.get("wan_a14b_anatomy")),
                    "pussy_anus": bool(job.get("wan_a14b_pussy")),
                    "sex_helper": bool(job.get("wan_a14b_sexhelper")),
                }
                for tag, uh, ul, fh, fl, repo, rf_h, rf_l, weight in pairs:
                    if not enabled_pair.get(tag):
                        continue
                    hn, ln = f"a14b_{tag}_high", f"a14b_{tag}_low"
                    high_loaded = False
                    try:
                        hp = fetch_a14b_lora(uh, fh, repo, rf_h)
                        lp = fetch_a14b_lora(ul, fl, repo, rf_l)
                        pipe.load_lora_weights(os.path.dirname(hp), weight_name=os.path.basename(hp), adapter_name=hn)
                        high_loaded = True
                        pipe.load_lora_weights(os.path.dirname(lp), weight_name=os.path.basename(lp), adapter_name=ln, load_into_transformer_2=True)
                        high_names.append(hn); high_weights.append(weight)
                        low_names.append(ln); low_weights.append(weight)
                        loaded_tags.append(tag)
                    except Exception as e:
                        if high_loaded:
                            try:
                                pipe.transformer.delete_adapters([hn])
                            except Exception:
                                pass
                        print(f"Wan 2.2 A14B LoRA '{tag}' skipped: {e}", flush=True)
                if high_names:
                    max_total = 0.85 if is_i2v else 1.25
                    s_h = sum(high_weights)
                    if s_h > max_total:
                        scale = max_total / s_h
                        high_weights = [round(x * scale, 3) for x in high_weights]
                        low_weights = [round(x * scale, 3) for x in low_weights]
                    pipe.transformer.set_adapters(high_names, weights=high_weights)
                    if getattr(pipe, "transformer_2", None) is not None and low_names:
                        pipe.transformer_2.set_adapters(low_names, weights=low_weights)
                    print(f"Wan 2.2 A14B adapters ({'I2V' if is_i2v else 'T2V'}): {dict(zip(loaded_tags, high_weights))}", flush=True)
            pipe.enable_model_cpu_offload()
            watch.set()
            pipe._arin_loaded_a14b_loras = tuple(loaded_tags)
            pipe._arin_a14b_adapters = (high_names, high_weights, low_names, low_weights)
            report["model"] = f"Wan 2.2 A14B ({'I2V' if is_i2v else 'T2V'})" + (" + " + ", ".join(loaded_tags) if loaded_tags else "")
            prog(20, f"{report['model']} ready — starting shot {k + 1} of {n}")
            pipes[key] = pipe
        pipe = pipes[key]
        loaded_a14b = getattr(pipe, "_arin_loaded_a14b_loras", ())
        use_prompt = (job.get("motion_prompt") or job["prompt"]) if is_i2v else job["prompt"]
        if "nsfw" in loaded_a14b and job.get("wan_a14b_nsfw"):
            trig = str(job.get("wan_a14b_lora_trigger") or WAN_A14B_NSFW_TRIGGER).strip()
            if trig and trig.lower() not in use_prompt.lower():
                use_prompt = trig + ", " + use_prompt
        if "pussy_anus" in loaded_a14b and job.get("wan_a14b_pussy"):
            ptrig = str(job.get("wan_a14b_pussy_trigger") or WAN_A14B_PUSSY_TRIGGER).strip()
            if ptrig and ptrig.lower() not in use_prompt.lower():
                use_prompt = use_prompt + ", " + ptrig
        import inspect
        kw = dict(prompt=use_prompt, negative_prompt=NEG, height=h, width=w, num_frames=81,
                  guidance_scale=3.5 if is_i2v else 4.0, num_inference_steps=40,
                  callback_on_step_end=film_progress(k, n, "Wan 2.2 A14B"))
        if "guidance_scale_2" in inspect.signature(pipe.__call__).parameters:
            kw["guidance_scale_2"] = 3.5 if is_i2v else 3.0
        if job.get("seed") is not None:
            kw["generator"] = torch.Generator("cpu").manual_seed(int(job["seed"]))
        if is_i2v:
            kw["image"] = image.resize((w, h))
        frames = pipe(**kw).frames[0]
        if not good(frames) or is_blown_up(frames):
            print(f"Wan 2.2 A14B shot {k + 1} blew up — retrying with calmer CFG & softer LoRA weights", flush=True)
            ad = getattr(pipe, "_arin_a14b_adapters", ([], [], [], []))
            if ad[0]:
                pipe.transformer.set_adapters(ad[0], weights=[round(x * 0.72, 3) for x in ad[1]])
                if getattr(pipe, "transformer_2", None) is not None and ad[2]:
                    pipe.transformer_2.set_adapters(ad[2], weights=[round(x * 0.72, 3) for x in ad[3]])
            kw["guidance_scale"] = 2.5
            if "guidance_scale_2" in kw:
                kw["guidance_scale_2"] = 2.0
            if job.get("seed") is not None:
                kw["generator"] = torch.Generator("cpu").manual_seed(int(job["seed"]) + 101)
            try:
                frames = pipe(**kw).frames[0]
            finally:
                if ad[0]:
                    pipe.transformer.set_adapters(ad[0], weights=ad[1])
                    if getattr(pipe, "transformer_2", None) is not None and ad[2]:
                        pipe.transformer_2.set_adapters(ad[2], weights=ad[3])
            if not good(frames):
                raise RuntimeError("Wan 2.2 A14B generated a black clip")
        fps = 16
    elif engine in ("wan", "fastwan", "anyid"):
        fast = engine == "fastwan"   # 3 steps, no guidance (so no negative prompt)
        # AnyID: the portrait is no longer the opening frame of every shot (owner's request, 2026-12-15).
        if image is None:
            image = scene_start(job)      # continue from the last frame of the shot before in this scene
        name = {"wan": "Wan 2.2", "fastwan": "FastWan 2.2", "anyid": "AnyID"}[engine]
        pipe = load("i2v" if image is not None else "t2v", FMID if fast else MID, engine == "anyid")
        use_prompt = (job.get("motion_prompt") or job["prompt"]) if image is not None else job["prompt"]
        kw = dict(prompt=use_prompt, height=h, width=w, num_frames=81,
                  guidance_scale=1.0 if fast else 5.0, num_inference_steps=3 if fast else 30,
                  callback_on_step_end=film_progress(k, n, name))
        if job.get("seed") is not None:   # one seed for the whole film
            kw["generator"] = torch.Generator("cpu").manual_seed(int(job["seed"]))
        if not fast:
            kw["negative_prompt"] = NEG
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
    import requests
    for url, name in ((f"{base}/bluefoxcreation/Wav2lip-Onnx/resolve/main/wav2lip_gan.onnx", "wav2lip_gan.onnx"),
                      (f"{base}/opencv/face_detection_yunet/resolve/main/face_detection_yunet_2023mar.onnx", "yunet.onnx"),
                      (f"{base}/facefusion/models-3.0.0/resolve/main/gfpgan_1.4.onnx", "gfpgan_1.4.onnx")):
        dst = os.path.join(MODELS, name)
        if not os.path.exists(dst):
            try:
                r = requests.get(url, stream=True, timeout=(30, 300), headers={"User-Agent": "Arin-MovieMaker/1.0"})
                r.raise_for_status()
                tmp = dst + ".part"
                with open(tmp, "wb") as f:
                    for chunk in r.iter_content(1024 * 1024):
                        if chunk:
                            f.write(chunk)
                os.replace(tmp, dst)
            except Exception as e:
                print(f"talk_models {name}: {e}", flush=True)


# Lip-sync on Kaggle with the talking models switched on in Arin (owner's request, 2026-12-13), best first:
# LatentSync 1.5 (ByteDance), MuseTalk 1.5 (Tencent), Wav2Lip + GFPGAN. LatentSync and MuseTalk each get their own
# Python environment, so their pinned libraries can't break the video tools. A model that can't be set up, or fails on
# a shot, hands that shot to the next one switched on. Older Arin sends no list = Wav2Lip, as before.
TALKERS = {"latentsync": "LatentSync 1.5", "musetalk": "MuseTalk 1.5", "wav2lip": "Wav2Lip + GFPGAN"}
_TALK_READY = {}


def latentsync_ready():
    if "latentsync" not in _TALK_READY:
        d, env = "/tmp/latentsync", "/tmp/env_latentsync"
        py = f"{env}/bin/python"
        ok = (os.path.isdir(d) or sh(f"git clone -q --depth 1 https://github.com/bytedance/LatentSync {d}")) \
            and sh(f"{sys.executable} -m venv --system-site-packages {env}") \
            and sh(f"grep -vE '^(torch|torchvision|gradio)==|extra-index-url' {d}/requirements.txt > /tmp/ls_req.txt && "
                   f"{py} -m pip install -q -r /tmp/ls_req.txt") \
            and sh(f"cd {d} && {py} -c \"from huggingface_hub import hf_hub_download as g; "
                   f"g('ByteDance/LatentSync-1.5', 'latentsync_unet.pt', local_dir='checkpoints'); "
                   f"g('ByteDance/LatentSync-1.5', 'whisper/tiny.pt', local_dir='checkpoints')\"")
        _TALK_READY["latentsync"] = bool(ok)
        if not ok:
            report["errors"].append("LatentSync 1.5 couldn't be set up on Kaggle")
    return _TALK_READY["latentsync"]


def musetalk_ready():
    if "musetalk" not in _TALK_READY:
        d, env = "/tmp/musetalk", "/tmp/env_musetalk"
        py = f"{env}/bin/python"
        hf = "https://huggingface.co"
        ok = (os.path.isdir(d) or sh(f"git clone -q --depth 1 https://github.com/TMElyralab/MuseTalk {d}")) \
            and sh(f"{sys.executable} -m venv {env}") \
            and sh(f"{py} -m pip install -q torch==2.0.1 torchvision==0.15.2 torchaudio==2.0.2 "
                   f"--index-url https://download.pytorch.org/whl/cu118") \
            and sh(f"grep -vE '^(tensorflow|tensorboard|gradio)' {d}/requirements.txt > /tmp/mt_req.txt && "
                   f"{py} -m pip install -q -r /tmp/mt_req.txt openmim") \
            and sh(f"{py} -m mim install -q mmengine 'mmcv==2.0.1' 'mmdet==3.1.0' 'mmpose==1.1.0'") \
            and sh(f"cd {d} && mkdir -p models/musetalkV15 models/sd-vae models/whisper models/dwpose models/face-parse-bisent && "
                   f"curl -sL -o models/musetalkV15/musetalk.json {hf}/TMElyralab/MuseTalk/resolve/main/musetalkV15/musetalk.json && "
                   f"curl -sL -o models/musetalkV15/unet.pth {hf}/TMElyralab/MuseTalk/resolve/main/musetalkV15/unet.pth && "
                   f"curl -sL -o models/sd-vae/config.json {hf}/stabilityai/sd-vae-ft-mse/resolve/main/config.json && "
                   f"curl -sL -o models/sd-vae/diffusion_pytorch_model.bin {hf}/stabilityai/sd-vae-ft-mse/resolve/main/diffusion_pytorch_model.bin && "
                   f"for f in config.json pytorch_model.bin preprocessor_config.json; do "
                   f"curl -sL -o models/whisper/$f {hf}/openai/whisper-tiny/resolve/main/$f; done && "
                   f"curl -sL -o models/dwpose/dw-ll_ucoco_384.pth {hf}/yzd-v/DWPose/resolve/main/dw-ll_ucoco_384.pth && "
                   f"curl -sL -o models/face-parse-bisent/79999_iter.pth {hf}/ManyOtherFunctions/face-parse-bisent/resolve/main/79999_iter.pth && "
                   f"curl -sL -o models/face-parse-bisent/resnet18-5c106cde.pth https://download.pytorch.org/models/resnet18-5c106cde.pth")
        _TALK_READY["musetalk"] = bool(ok)
        if not ok:
            report["errors"].append("MuseTalk 1.5 couldn't be set up on Kaggle")
    return _TALK_READY["musetalk"]


def lipsync(job, name):
    """One shot's moving clip speaks its voice with one talking model. True with s{i}.talk.mp4."""
    i = job["i"]
    video, audio, out = os.path.join(OUT, f"s{i}.raw.mp4"), os.path.join(IN, job["audio"]), os.path.join(OUT, f"s{i}.talk.mp4")
    if os.path.exists(out):
        os.remove(out)
    if name == "wav2lip":
        sh(f"python3 {os.path.join(IN, 'talk_offline.py')} {MODELS} {video} {audio} {out} {job.get('where', 'center')}")
    elif name == "latentsync" and latentsync_ready():
        sh(f"cd /tmp/latentsync && /tmp/env_latentsync/bin/python -m scripts.inference "
           f"--unet_config_path configs/unet/stage2.yaml --inference_ckpt_path checkpoints/latentsync_unet.pt "
           f"--inference_steps 20 --guidance_scale 1.5 --enable_deepcache --video_path {video} --audio_path {audio} "
           f"--video_out_path {out} --temp_dir /tmp/ls_temp")
    elif name == "musetalk" and musetalk_ready():
        cfg = f"/tmp/mt_{i}.yaml"
        with open(cfg, "w") as f:
            f.write(f'task_0:\n  video_path: "{video}"\n  audio_path: "{audio}"\n  result_name: "s{i}.mp4"\n')
        if sh(f"cd /tmp/musetalk && /tmp/env_musetalk/bin/python -m scripts.inference --inference_config {cfg} "
              f"--result_dir /tmp/mt_results --unet_model_path models/musetalkV15/unet.pth "
              f"--unet_config models/musetalkV15/musetalk.json --version v15 --ffmpeg_path /usr/bin/"):
            got = f"/tmp/mt_results/v15/s{i}.mp4"
            if os.path.exists(got):
                os.replace(got, out)
    return os.path.exists(out) and os.path.getsize(out) > 10_000


def live_preview(i):
    """A tiny moving preview of the finished shot (and its first frame) in the live log, so Arin shows it while the run
    goes on (owner's request, 2026-12-13); the full clip comes when the run ends."""
    import base64
    raw, prev, pic = os.path.join(OUT, f"s{i}.raw.mp4"), f"/tmp/prev_{i}.mp4", f"/tmp/prev_{i}.jpg"
    try:
        subprocess.run(["ffmpeg", "-y", "-loglevel", "error", "-i", raw, "-t", "3", "-an", "-vf",
                        "scale=144:-2,fps=8", "-c:v", "libx264", "-preset", "veryfast", "-crf", "36",
                        "-pix_fmt", "yuv420p", prev], timeout=120)
        subprocess.run(["ffmpeg", "-y", "-loglevel", "error", "-i", raw, "-frames:v", "1", "-vf", "scale=240:-2",
                        "-q:v", "6", pic], timeout=60)
        if os.path.exists(prev) and os.path.getsize(prev) < 120_000:
            print(f"ARIN_PREVIEW {i} " + base64.b64encode(open(prev, "rb").read()).decode(), flush=True)
        if os.path.exists(pic) and os.path.getsize(pic) < 60_000:
            print(f"ARIN_PREVIEWPIC {i} " + base64.b64encode(open(pic, "rb").read()).decode(), flush=True)
    except Exception as e:
        print(f"preview of shot {i}: {e}", flush=True)


def worker(engine, mode="all"):
    """Runs in its own process: if the GPU or memory gives out, only this process dies — the job goes on."""
    done_path = os.path.join(OUT, f"done_{engine}.json")
    done = json.load(open(done_path)) if os.path.exists(done_path) else []
    for k, job in enumerate(JOBS):
        if time.time() - START > LIMIT:
            break
        i = job["i"]
        if os.path.exists(os.path.join(OUT, f"s{i}.raw.mp4")):
            continue
        job_engines = job.get("engines") or ["wan", "svd"]
        if mode == "primary":
            if not job_engines or job_engines[0] != engine:
                continue
        elif mode == "fallback":
            if engine not in job_engines[1:]:
                continue
        else:
            if engine not in job_engines:
                continue
        print(f"=== {engine} ({mode}): shot {i}", flush=True)
        # Each shot's start and end in the live log (owner's request, 2026-12-14): the per-step lines didn't reach it.
        name = {"ltx23": "LTX-2.3", "kandinsky6": "Kandinsky 6.0", "wan_a14b": "Wan 2.2 A14B", "wan21": "Wan 2.1 T2V-1.3B", "wan": "Wan 2.2", "fastwan": "FastWan 2.2", "anyid": "AnyID", "svd": "Stable Video Diffusion"}.get(engine, engine)
        prog(20 + 72 * k / len(JOBS), f"filming shot {i + 1} ({k + 1} of {len(JOBS)}, {name})")
        try:
            if make_clip(job, engine, k, len(JOBS)):
                prog(20 + 72 * (k + 1) / len(JOBS), f"shot {i + 1} done ({k + 1} of {len(JOBS)}, {name})")
                live_preview(i)
                done.append(i)
                json.dump(done, open(os.path.join(OUT, f"done_{engine}.json"), "w"))
        except Exception as e:
            print(traceback.format_exc(), flush=True)
            json.dump({"shot": i, "error": f"{type(e).__name__}: {str(e)[:300]}"},
                      open(os.path.join(OUT, f"error_{engine}.json"), "w"))
            if engine in ("ltx23", "kandinsky6", "wan_a14b", "wan21", "wan", "fastwan", "anyid"):
                break   # Wan doesn't work on this GPU: the rest go to the backup
        torch.cuda.empty_cache()


def run_worker(engine, mode="all"):
    left = LIMIT - (time.time() - START)
    if left < 600:
        return
    logf = os.path.join(OUT, f"worker_{engine}_{mode}.log")
    # The worker's own log goes to its file; its progress lines also go to the main log (Arin reads them live).
    with open(logf, "w") as lf:
        r = subprocess.Popen([sys.executable, "-u", __file__, "worker", engine, mode], stdout=subprocess.PIPE,
                             stderr=subprocess.STDOUT, text=True, errors="replace")
        for line in r.stdout:
            lf.write(line)
            if line.startswith(("ARIN_PROGRESS", "ARIN_PREVIEW")):
                print(line, end="", flush=True)
            if time.time() - START > LIMIT + 1800:
                r.kill()
                break
        r.wait()
    if r.returncode != 0:
        tail = open(logf, errors="replace").read().strip().splitlines()[-1:] or [""]
        why = "killed — out of memory?" if r.returncode in (-9, 137) else f"exit {r.returncode}"
        msg = f"{engine} stopped ({why}): {tail[0][:200]}"
        print("ARIN_ERROR:", msg, flush=True)
        report["errors"].append(msg)
    err = os.path.join(OUT, f"error_{engine}.json")
    if os.path.exists(err):
        e = json.load(open(err))
        msg = f"{engine}, shot {e.get('shot')}: {e.get('error')}"
        print("ARIN_ERROR:", msg, flush=True)
        report["errors"].append(msg)
        os.remove(err)



def run_tts():
    """Generate online voice-overs on Modal/Kaggle using Kokoro-82M and/or Chatterbox when enabled."""
    todo = [j for j in JOBS if j.get("line") and j.get("voices")]
    if not todo:
        return
    need_kokoro = any("kokoro" in (j.get("voices") or []) for j in todo)
    need_chatter = any("chatterbox" in (j.get("voices") or []) for j in todo)
    kokoro_pipe = None
    chatter_model = None
    if need_kokoro:
        try:
            sh("which espeak-ng >/dev/null 2>&1 || (apt-get update -qq && apt-get install -y -qq espeak-ng) || true")
            sh("pip install -q 'kokoro>=0.9.4' soundfile")
            from kokoro import KPipeline
            kokoro_pipe = KPipeline(lang_code="a")
        except Exception as e:
            report["errors"].append(f"Kokoro-82M setup: {type(e).__name__}: {str(e)[:200]}")
    if need_chatter:
        try:
            sh("pip install -q torchaudio && pip install -q --no-deps chatterbox-tts && pip install -q resemble-perth conformer s3tokenizer omegaconf librosa")
            from chatterbox.tts import ChatterboxTTS
            chatter_model = ChatterboxTTS.from_pretrained(device="cuda" if torch.cuda.is_available() else "cpu")
        except Exception as e:
            report["errors"].append(f"Chatterbox setup: {type(e).__name__}: {str(e)[:200]}")
    if not kokoro_pipe and not chatter_model:
        return
    for k, job in enumerate(todo):
        i = job["i"]
        out_mp3 = os.path.join(OUT, f"s{i}.tts.mp3")
        if os.path.exists(out_mp3):
            continue
        text = job["line"]
        v_hint = (job.get("voice") or "").lower()
        k_map = {"onyx": "am_michael", "echo": "am_adam", "fable": "am_adam", "ash": "am_adam",
                 "nova": "af_heart", "shimmer": "af_bella", "coral": "af_nicole", "alloy": "af_sarah", "sage": "af_sky"}
        k_voice = k_map.get(v_hint, "af_heart")
        wav_tmp = f"/tmp/tts_{i}.wav"
        made = None
        for eng in job.get("voices") or []:
            try:
                if eng == "kokoro" and kokoro_pipe is not None:
                    chunks = [audio for _, _, audio in kokoro_pipe(text, voice=k_voice, speed=1.0)]
                    if chunks:
                        import soundfile as sf
                        sf.write(wav_tmp, np.concatenate(chunks), 24000)
                        made = "Kokoro-82M"
                elif eng == "chatterbox" and chatter_model is not None:
                    wav = chatter_model.generate(text)
                    import torchaudio
                    torchaudio.save(wav_tmp, wav.cpu(), chatter_model.sr)
                    made = "Chatterbox"
                if made and os.path.exists(wav_tmp):
                    if sh(f"ffmpeg -y -loglevel error -i {wav_tmp} -c:a libmp3lame -q:a 2 {out_mp3}"):
                        in_mp3 = os.path.join(IN, f"s{i}.tts.mp3")
                        sh(f"cp {out_mp3} {in_mp3}")
                        job["audio"] = f"s{i}.tts.mp3"
                        report.setdefault("voice_by", {})[str(i)] = made
                        break
            except Exception as e:
                report["errors"].append(f"{eng} shot {i}: {type(e).__name__}: {str(e)[:200]}")
    del kokoro_pipe, chatter_model
    if torch.cuda.is_available():
        torch.cuda.empty_cache()

def main():
    print("GPUs:", torch.cuda.device_count(), [torch.cuda.get_device_name(k) for k in range(torch.cuda.device_count())], flush=True)
    if torch.cuda.device_count() == 0:
        report["errors"].append("no GPU in this Kaggle session (turn on phone verification on kaggle.com, or the weekly GPU quota is used up)")
        save_report()
        return
    prog(3, "generating cloud voice-overs")
    run_tts()
    prog(4, "getting the lip-sync models")
    if any("wav2lip" in (j.get("talkers") or ["wav2lip"]) for j in JOBS if j.get("audio")):
        talk_models()   # Wav2Lip's models, only when Wav2Lip is switched on
    prog(5, "loading the video model")
    # 1) Wan 2.2 for every shot; 2) Stable Video Diffusion for pictures Wan couldn't move (in their own processes).
    # Only the Kaggle models switched on in Arin (owner's request, 2026-12-13); older Arin sends no list = both.
    # Per-shot smart routing: run each shot's primary chosen engine first (batched by engine so weights load once),
    # then run fallback engines only for shots that are still missing s{i}.raw.mp4.
    order = ("ltx23", "kandinsky6", "wan_a14b", "fastwan", "wan21", "wan", "anyid", "svd")
    labels = {"ltx23": "LTX-2.3 (Video+Audio)", "kandinsky6": "Kandinsky 6.0 (Video+Audio)", "wan_a14b": "Wan 2.2 A14B", "wan21": "Wan 2.1 T2V-1.3B", "wan": "Wan2.2 TI2V-5B", "anyid": "AnyID", "fastwan": "FastWan2.2 TI2V-5B", "svd": "Stable Video Diffusion"}
    used_models = []
    primary_needed = [e for e in order if any((j.get("engines") or ["wan", "svd"])[:1] == [e] for j in JOBS)]
    if "ltx23" in primary_needed or any("ltx23" in (j.get("engines") or []) for j in JOBS):
        _ltx_chk = (f"{sys.executable} -c \"from diffusers import LTX2Pipeline, LTX2ImageToVideoPipeline; "
                    "from diffusers.pipelines.ltx2.utils import DISTILLED_SIGMA_VALUES\"")
        if not sh(_ltx_chk):
            sh("pip install -q -U 'diffusers>=0.37.0'")
            if not sh(_ltx_chk):
                sh("pip install -q -U git+https://github.com/huggingface/diffusers.git")
    if "kandinsky6" in primary_needed or any("kandinsky6" in (j.get("engines") or []) for j in JOBS):
        _k6_chk = f"{sys.executable} -c \"from diffusers import Kandinsky6TI2VAPipeline\""
        if not sh(_k6_chk):
            sh("pip install -q -U 'diffusers>=0.42.1' transformers")
            if not sh(_k6_chk):
                sh("pip install -q -U git+https://github.com/huggingface/diffusers.git")
    for eng in primary_needed:
        if eng == "svd" and not any(j.get("image") and not os.path.exists(os.path.join(OUT, f"s{j['i']}.raw.mp4")) for j in JOBS):
            continue
        run_worker(eng, "primary")
        used_models.append(labels[eng])
    fallback_needed = [e for e in order if any(e in (j.get("engines") or ["wan", "svd"])[1:] and not os.path.exists(os.path.join(OUT, f"s{j['i']}.raw.mp4")) for j in JOBS)]
    for eng in fallback_needed:
        if eng == "svd" and not any(j.get("image") and not os.path.exists(os.path.join(OUT, f"s{j['i']}.raw.mp4")) for j in JOBS):
            continue
        run_worker(eng, "fallback")
        if labels[eng] not in used_models:
            used_models.append(labels[eng])
    report["model"] = " + ".join(used_models)
    for k, job in enumerate(JOBS):
        i = job["i"]
        if os.path.exists(os.path.join(OUT, f"s{i}.raw.mp4")):
            report["done"].append(i)
            made_by_wan21 = os.path.exists(os.path.join(OUT, "done_wan21.json")) and i in json.load(open(os.path.join(OUT, "done_wan21.json")))
            made_by_wan = os.path.exists(os.path.join(OUT, "done_wan.json")) and i in json.load(open(os.path.join(OUT, "done_wan.json")))
            made_by_fast = os.path.exists(os.path.join(OUT, "done_fastwan.json")) and i in json.load(open(os.path.join(OUT, "done_fastwan.json")))
            made_by_anyid = os.path.exists(os.path.join(OUT, "done_anyid.json")) and i in json.load(open(os.path.join(OUT, "done_anyid.json")))
            made_by_ltx23 = os.path.exists(os.path.join(OUT, "done_ltx23.json")) and i in json.load(open(os.path.join(OUT, "done_ltx23.json")))
            made_by_k6 = os.path.exists(os.path.join(OUT, "done_kandinsky6.json")) and i in json.load(open(os.path.join(OUT, "done_kandinsky6.json")))
            made_by_a14b = os.path.exists(os.path.join(OUT, "done_wan_a14b.json")) and i in json.load(open(os.path.join(OUT, "done_wan_a14b.json")))
            report.setdefault("motion_by", {})[str(i)] = ("LTX-2.3" if made_by_ltx23 else "Kandinsky 6.0" if made_by_k6 else "Wan 2.2 A14B" if made_by_a14b else "Wan 2.1 T2V-1.3B" if made_by_wan21 else "Wan 2.2" if made_by_wan else "AnyID" if made_by_anyid
                                                          else "FastWan 2.2" if made_by_fast else "Stable Video Diffusion")
            if job.get("audio") and time.time() - START < LIMIT + 1800:
                for name in job.get("talkers") or ["wav2lip"]:
                    if name not in TALKERS:
                        continue
                    prog(92 + 7 * k / len(JOBS), f"lip-syncing shot {k + 1} of {len(JOBS)} · {TALKERS[name]}")
                    if lipsync(job, name):
                        report["talk"].append(i)
                        report.setdefault("talk_by", {})[str(i)] = TALKERS[name]
                        break
        save_report()
    sh(f"rm -rf {MODELS}")   # only the results are downloaded
    for _e in report.get("errors") or []:
        print("ARIN_ERROR:", _e, flush=True)
    save_report()
    prog(100, "done — sending the shots back")


if len(sys.argv) > 2 and sys.argv[1] == "worker":
    worker(sys.argv[2], sys.argv[3] if len(sys.argv) > 3 else "all")
else:
    try:
        main()
    except Exception as e:
        report["errors"].append(f"{type(e).__name__}: {str(e)[:300]}")
        print(traceback.format_exc(), flush=True)
        save_report()
