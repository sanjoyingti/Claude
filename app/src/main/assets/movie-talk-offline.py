#!/usr/bin/env python3
"""
Arin Movie Maker — a character speaks its line, offline on the phone (owner's request, 2026-12-06):
picture + voice -> lip-synced clip with Wav2Lip (ONNX, CPU only), faces found with YuNet. No GPU, no token, no limit.

    python3 movie-talk-offline.py <models_dir> <picture> <voice> <out.mp4>

Exit code 0 with <out.mp4> written, else 1 (the shot then keeps its picture with the voice over it).
"""
import os
import subprocess
import sys

import cv2
import numpy as np
import onnxruntime as ort

FPS = 25
SR = 16000
N_FFT, HOP, WIN, N_MELS, FMIN, FMAX = 800, 200, 800, 80, 55, 7600
MEL_STEP = 16
BATCH = 16


# ---------- audio: Wav2Lip's melspectrogram, in numpy (librosa-compatible) ----------

def hz_to_mel(f):
    f = np.asanyarray(f, dtype=np.float64)
    f_sp = 200.0 / 3
    mels = f / f_sp
    min_log_hz = 1000.0
    min_log_mel = min_log_hz / f_sp
    logstep = np.log(6.4) / 27.0
    return np.where(f >= min_log_hz, min_log_mel + np.log(np.maximum(f, 1e-10) / min_log_hz) / logstep, mels)


def mel_to_hz(m):
    m = np.asanyarray(m, dtype=np.float64)
    f_sp = 200.0 / 3
    freqs = f_sp * m
    min_log_hz = 1000.0
    min_log_mel = min_log_hz / f_sp
    logstep = np.log(6.4) / 27.0
    return np.where(m >= min_log_mel, min_log_hz * np.exp(logstep * (m - min_log_mel)), freqs)


def mel_basis():
    fftfreqs = np.linspace(0, SR / 2, 1 + N_FFT // 2)
    mel_f = mel_to_hz(np.linspace(hz_to_mel(FMIN), hz_to_mel(FMAX), N_MELS + 2))
    fdiff = np.diff(mel_f)
    ramps = np.subtract.outer(mel_f, fftfreqs)
    weights = np.zeros((N_MELS, len(fftfreqs)))
    for i in range(N_MELS):
        lower = -ramps[i] / fdiff[i]
        upper = ramps[i + 2] / fdiff[i + 1]
        weights[i] = np.maximum(0, np.minimum(lower, upper))
    enorm = 2.0 / (mel_f[2:N_MELS + 2] - mel_f[:N_MELS])
    return weights * enorm[:, None]


def stft_mag(y):
    y = np.pad(y, N_FFT // 2, mode="reflect")
    window = 0.5 - 0.5 * np.cos(2 * np.pi * np.arange(WIN) / WIN)   # periodic Hann
    n = 1 + (len(y) - N_FFT) // HOP
    frames = np.lib.stride_tricks.as_strided(y, shape=(n, N_FFT), strides=(y.strides[0] * HOP, y.strides[0]))
    return np.abs(np.fft.rfft(frames * window, axis=1)).T


def melspectrogram(wav):
    wav = np.append(wav[0], wav[1:] - 0.97 * wav[:-1])   # pre-emphasis
    s = np.dot(mel_basis(), stft_mag(wav))
    s = 20 * np.log10(np.maximum(1e-5, s)) - 20          # amp -> dB, ref_level_db 20
    return np.clip((2 * 4.0) * ((s + 100) / 100) - 4.0, -4.0, 4.0)   # symmetric, max 4, min_level_db -100


def load_wav(path):
    raw = subprocess.run(["ffmpeg", "-v", "error", "-i", path, "-f", "s16le", "-ac", "1", "-ar", str(SR), "-"],
                         capture_output=True, check=True).stdout
    return np.frombuffer(raw, dtype=np.int16).astype(np.float32) / 32768.0


def mel_chunks(mel, n_frames):
    mult = 80.0 / FPS
    chunks = []
    for i in range(n_frames):
        start = int(i * mult)
        if start + MEL_STEP > mel.shape[1]:
            chunks.append(mel[:, mel.shape[1] - MEL_STEP:])
        else:
            chunks.append(mel[:, start:start + MEL_STEP])
    return chunks


# ---------- picture ----------

def find_face(img, models):
    h, w = img.shape[:2]
    det = cv2.FaceDetectorYN.create(os.path.join(models, "yunet.onnx"), "", (w, h), 0.6, 0.3, 5000)
    n, faces = det.detect(img)
    if faces is None or len(faces) == 0:
        return None
    x, y, fw, fh = max(faces, key=lambda f: f[2] * f[3])[:4]
    # Wav2Lip's crop: the face box, a little more below the chin.
    x1, y1 = max(0, int(x)), max(0, int(y))
    x2, y2 = min(w, int(x + fw)), min(h, int(y + fh + 0.1 * fh))
    if x2 - x1 < 40 or y2 - y1 < 40:
        return None
    return x1, y1, x2, y2


def main():
    models, picture, voice, out = sys.argv[1:5]
    img = cv2.imread(picture)
    if img is None:
        print("no picture"); return 1
    # Work at most 1280 px wide (the film is 1280x720): faster, same result on screen.
    if img.shape[1] > 1280:
        s = 1280 / img.shape[1]
        img = cv2.resize(img, (1280, int(img.shape[0] * s)))
    img = img[: img.shape[0] // 2 * 2, : img.shape[1] // 2 * 2]
    box = find_face(img, models)
    if box is None:
        print("no face in the picture"); return 1
    x1, y1, x2, y2 = box

    wav = load_wav(voice)
    mel = melspectrogram(wav)
    if np.isnan(mel).any() or mel.shape[1] < MEL_STEP:
        print("voice too short"); return 1
    n_frames = max(1, int(len(wav) / SR * FPS))
    chunks = mel_chunks(mel, n_frames)

    face = cv2.resize(img[y1:y2, x1:x2], (96, 96))
    masked = face.copy()
    masked[96 // 2:] = 0
    ref = np.concatenate([masked, face], axis=2).astype(np.float32) / 255.0   # (96, 96, 6)
    ref = ref.transpose(2, 0, 1)

    opts = ort.SessionOptions()
    opts.intra_op_num_threads = max(1, (os.cpu_count() or 4) - 1)
    sess = ort.InferenceSession(os.path.join(models, "wav2lip_gan.onnx"), opts, providers=["CPUExecutionProvider"])

    # Blend mask: nothing above the middle of the face, fully the new mouth from 65% down, soft sides.
    bh, bw = y2 - y1, x2 - x1
    ys = np.clip((np.arange(bh) / bh - 0.45) / 0.2, 0, 1)
    xs = np.clip(np.minimum(np.arange(bw), bw - 1 - np.arange(bw)) / (0.12 * bw), 0, 1)
    blend = (ys[:, None] * xs[None, :])[:, :, None].astype(np.float32)

    h, w = img.shape[:2]
    enc = subprocess.Popen(
        ["ffmpeg", "-y", "-v", "error", "-f", "rawvideo", "-pix_fmt", "bgr24", "-s", f"{w}x{h}", "-r", str(FPS),
         "-i", "-", "-i", voice, "-map", "0:v", "-map", "1:a", "-c:v", "libx264", "-preset", "veryfast", "-crf", "20",
         "-pix_fmt", "yuv420p", "-c:a", "aac", "-shortest", out],
        stdin=subprocess.PIPE)
    try:
        for b in range(0, n_frames, BATCH):
            part = chunks[b:b + BATCH]
            mel_b = np.stack(part)[:, None, :, :].astype(np.float32)               # (B, 1, 80, 16)
            vid_b = np.repeat(ref[None], len(part), axis=0).astype(np.float32)    # (B, 6, 96, 96)
            gen = sess.run(None, {"mel": mel_b, "vid": vid_b})[0]                 # (B, 3, 96, 96)
            for g in gen:
                mouth = (g.transpose(1, 2, 0) * 255.0).clip(0, 255).astype(np.float32)
                frame = img.copy()
                # Only the lower face changes, blended in softly: the eyes and the rest keep the picture's sharpness.
                patch = cv2.resize(mouth, (x2 - x1, y2 - y1))
                region = frame[y1:y2, x1:x2].astype(np.float32)
                frame[y1:y2, x1:x2] = (patch * blend + region * (1 - blend)).astype(np.uint8)
                enc.stdin.write(frame.tobytes())
            print(f"frames {min(b + BATCH, n_frames)}/{n_frames}", flush=True)
    finally:
        enc.stdin.close()
        enc.wait()
    ok = enc.returncode == 0 and os.path.exists(out) and os.path.getsize(out) > 1000
    return 0 if ok else 1


if __name__ == "__main__":
    try:
        sys.exit(main())
    except Exception as e:
        print(f"offline talking failed: {e}")
        sys.exit(1)
