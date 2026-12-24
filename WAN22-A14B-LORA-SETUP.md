# Wan LoRA helpers (cloud only) — which LoRA helps which Wan model

Movie Maker has **two separate cloud Wan model families**, and each family has its own LoRA helpers (they are **not** interchangeable):

## 1. LoRAs for **Wan 2.1 (T2V-1.3B)** (`Wan-AI/Wan2.1-T2V-1.3B-Diffusers`)

| Switch (tagged `LoRA → Wan 2.1`) | What it helps | Weight | Trigger |
|---|---|---|---|
| Wan 2.1 LoRA: Female anatomy (NTM) | Female anatomy for Wan 2.1 1.3B only | 0.75 | `NTM` (auto-added) |
| Wan 2.1 LoRA: Sex helper | Explicit motion for Wan 2.1 1.3B only | 0.85 | — |

The **Wan 2.1 (T2V-1.3B) Sex helper LoRA URL** field in Movie Maker settings applies **only** to Wan 2.1 (T2V-1.3B).

## 2. LoRAs for **Wan 2.2 (A14B MoE)** (`Wan-AI/Wan2.2-T2V-A14B-Diffusers` & `Wan-AI/Wan2.2-I2V-A14B-Diffusers`)

Wan 2.2 A14B is a 27B Mixture-of-Experts model with two denoisers: `transformer` (High-noise expert) and `transformer_2` (Low-noise expert). Every A14B helper below is a High-noise + Low-noise pair: High loads onto `transformer`, Low loads onto `transformer_2`. Requires a 40GB+ GPU (Modal L40S).

| Switch (tagged `LoRA → Wan 2.2 A14B`) | LoRA | What it helps | Weight | Trigger | Files (Hugging Face, free, no login) |
|---|---|---|---|---|---|
| Wan 2.2 A14B LoRA: General NSFW (High+Low) | WAN General NSFW 2.2 (CubeyAI, e8) | General nudity / explicit anatomy | 0.75 | `nsfwsks` (auto-added) | `wiikoo/WAN-LORA` — `wan2.2/NSFW-22-H-e8.safetensors` + `wan2.2/NSFW-22-L-e8.safetensors` |
| Wan 2.2 A14B LoRA: Female anatomy (High+Low) | Femaled-Vaginus — Female Body Enhancer (Wan 2.2 14B) | Female body, breasts, vagina | 0.60 | — | `yeqiu168182/Wan2.2-T2V-Femaled-Vaginus-High-v1` + `yeqiu168182/Wan2.2-T2V-Femaled-Vaginus-Low-V1` |
| Wan 2.2 A14B LoRA: Genitals anatomy (High+Low) | Wan 2.2 Pussy and Anus LoRA (HearmemanAI) | Explicit genitals | 0.60 | `vagina` (auto-added when missing) | `iercurenc/Wan_2.2_Pussy_and_Anus_LoRA` — `PussyLoRA_HighNoise_Wan2.2_HearmemanAI.safetensors` + `PussyLoRA_LowNoise_Wan2.2_HearmemanAI.safetensors` |
| Wan 2.2 A14B LoRA: POV missionary sex (High+Low) | POV Missionary (Wan 2.2 14B) | Explicit POV missionary motion | 0.70 | — | `wiikoo/WAN-LORA` — `wan2.2/wan2.2_t2v_highnoise_pov_missionary_v1.0.safetensors` + `wan2.2/wan2.2_t2v_lownoise_pov_missionary_v1.0.safetensors` |

### Notes
- On a fresh install, `Wan 2.2 (A14B MoE)` and its 4 LoRA switches all default **OFF** so they don't block Wan 2.1 or fast-model runs. Existing saved preferences are preserved. Turn on `Wan 2.2 (A14B MoE)` plus whichever A14B LoRAs you want (keep POV missionary OFF unless the film needs POV missionary motion).
- Each LoRA pair is downloaded and loaded inside its own error handler: if one LoRA fails to download or load, it is skipped and the remaining LoRAs and base model still run.
- URLs, weights, and triggers can be edited without rebuilding in `wan22-a14b-lora-config.json`.
- No model or LoRA files are downloaded to the phone; all downloads are cached on the cloud worker (`arin-models` Modal volume).
