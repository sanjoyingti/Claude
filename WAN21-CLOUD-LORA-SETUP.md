# Wan 2.1 T2V-1.3B cloud integration

Wan 2.1 1.3B is a cloud-only text-to-video engine in this project. The Android app remains the control panel only; Modal or Kaggle performs the GPU inference and model downloads. The same packaged `movie-kaggle-job.py` runs on either provider.

## Base model and helpers

- Base: `Wan-AI/Wan2.1-T2V-1.3B-Diffusers` (text-to-video).
- Female-anatomy NTM LoRA: `SvetKochnev/wan2.1_1.3b_female_anatomy`, file `wan2.1_1.3b_female_anatomy_ntm.safetensors`. The worker adds the exact trigger `NTM` when it is not already in the prompt. Default adapter weight: 0.75.
- Sex helper: `NSFW-API/Sex_Helper_For_NSFW_Wan_1.3B`, file `sex_helper_nsfw_wan_1.3b.safetensors` (saved in the UI as `Porn-000040.safetensors`). Default adapter weight: 0.85. The worker downloads it automatically from the supplied Hugging Face direct URL. The URL is preconfigured in the app and can still be changed in Movie Maker settings.

Both LoRAs are loaded as adapters on the Wan 2.1 1.3B pipeline. Activating the Wan 2.1 base switch and either helper switch causes the selected cloud worker to download the base checkpoint and enabled LoRAs automatically; no Wan 2.1 model or helper files are downloaded to the Android phone. They are not Wan 2.2 adapters. Wan 2.1 runs T2V; reference-picture input is not passed into this pipeline. Other existing video engines and project files are retained.

## Cloud provider setup

- Modal: enable the Modal service and save a Modal token ID and secret in Movie Maker. The app's existing Modal runner uses an L40S GPU and Modal volumes.
- Kaggle: enable the Kaggle service and configure Kaggle API credentials in the existing app settings.
- The Wan 2.1, NTM, and Sex helper switches default on for a fresh install. Existing saved preferences are preserved; if upgrading an existing install, open Movie Maker's model switches and turn on all three.
- Cloud GPU availability, provider quotas, account limits, and billing/credits are controlled by Modal or Kaggle. This source code does not make either service unlimited or guarantee free GPU time.
