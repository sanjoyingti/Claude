#!/usr/bin/env python3
"""
Arin Movie Maker — a character speaks its line, offline on the phone (owner's request, 2026-12-06):
picture + voice -> lip-synced clip with Wav2Lip (ONNX, CPU only), faces found with YuNet. No GPU, no token, no limit.

    python3 movie-talk-offline.py <models_dir> <picture or video> <voice> <out.mp4> [left|center|right]

The last argument picks the speaker when several people are in the frame. A video (a shot with real motion) is
lip-synced frame by frame, the face found again every few frames as the person moves.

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

_det = {}


def find_face(img, models, where="center"):
    h, w = img.shape[:2]
    det = _det.get((w, h))
    if det is None:
        det = _det[(w, h)] = cv2.FaceDetectorYN.create(os.path.join(models, "yunet.onnx"), "", (w, h), 0.6, 0.3, 5000)
    n, faces = det.detect(img)
    if faces is None or len(faces) == 0:
        # A character far away (a small face): looked for again in the picture enlarged 2x and 3x.
        for up in (2, 3):
            big_img = cv2.resize(img, (w * up, h * up), interpolation=cv2.INTER_CUBIC)
            d2 = _det.get((w * up, h * up))
            if d2 is None:
                d2 = _det[(w * up, h * up)] = cv2.FaceDetectorYN.create(
                    os.path.join(models, "yunet.onnx"), "", (w * up, h * up), 0.5, 0.3, 5000)
            n, faces = d2.detect(big_img)
            if faces is not None and len(faces) > 0:
                faces = faces.copy()
                faces[:, :14] /= up
                break
        if faces is None or len(faces) == 0:
            return None
    # Big enough faces only (people in the background don't count), then the speaker by place in the frame.
    big = [f for f in faces if f[2] * f[3] >= 0.25 * max(g[2] * g[3] for g in faces)]
    big.sort(key=lambda f: f[0])
    if len(big) == 1 or where not in ("left", "right"):
        pick = big[len(big) // 2] if where == "center" and len(big) > 2 else max(big, key=lambda f: f[2] * f[3])
    else:
        pick = big[0] if where == "left" else big[-1]
    x, y, fw, fh = pick[:4]
    marks = np.array(pick[4:14], dtype=np.float32).reshape(5, 2)
    # Wav2Lip's crop: the face box, a little more below the chin.
    x1, y1 = max(0, int(x)), max(0, int(y))
    x2, y2 = min(w, int(x + fw)), min(h, int(y + fh + 0.1 * fh))
    if x2 - x1 < 10 or y2 - y1 < 10:
        return None
    return x1, y1, x2, y2, marks


# ---------- a sharp face (GFPGAN): Wav2Lip draws the mouth small, this redraws it at full sharpness ----------

FFHQ = np.array([[192.98138, 239.94708], [318.90277, 240.1936], [256.63416, 314.01935],
                 [201.26117, 371.41043], [313.08905, 371.15118]], dtype=np.float32)
_gfp = {}


def gfpgan(models):
    if "s" not in _gfp:
        path = os.path.join(models, "gfpgan_1.4.onnx")
        if not os.path.exists(path) or os.environ.get("ARIN_SHARP", "1") != "1":
            _gfp["s"] = None
        else:
            prov = [p for p in ("CUDAExecutionProvider", "CPUExecutionProvider") if p in ort.get_available_providers()]
            _gfp["s"] = ort.InferenceSession(path, providers=prov)
    return _gfp["s"]


def sharpen(frame, marks, sess):
    """Redraws the face sharp (eyes, nose and mouth lined up with GFPGAN's face template), blended in softly."""
    eyes = sorted(marks[:2].tolist(), key=lambda p: p[0])
    mouth = sorted(marks[3:5].tolist(), key=lambda p: p[0])
    src = np.array([eyes[0], eyes[1], marks[2].tolist(), mouth[0], mouth[1]], dtype=np.float32)
    m, _ = cv2.estimateAffinePartial2D(src, FFHQ, method=cv2.LMEDS)
    if m is None:
        return frame
    face = cv2.warpAffine(frame, m, (512, 512), flags=cv2.INTER_LINEAR, borderMode=cv2.BORDER_REPLICATE)
    x = (cv2.cvtColor(face, cv2.COLOR_BGR2RGB).astype(np.float32) / 255.0 - 0.5) / 0.5
    y = sess.run(None, {sess.get_inputs()[0].name: x.transpose(2, 0, 1)[None]})[0][0]
    y = ((y.transpose(1, 2, 0).clip(-1, 1) + 1) / 2 * 255).astype(np.uint8)
    y = cv2.cvtColor(y, cv2.COLOR_RGB2BGR)
    inv = cv2.invertAffineTransform(m)
    h, w = frame.shape[:2]
    back = cv2.warpAffine(y, inv, (w, h), flags=cv2.INTER_LINEAR)
    mask = np.zeros((512, 512), np.float32)
    cv2.ellipse(mask, (256, 280), (170, 215), 0, 0, 360, 1.0, -1)
    mask = cv2.GaussianBlur(mask, (0, 0), 18)
    mask = cv2.warpAffine(mask, inv, (w, h))[:, :, None]
    return (back.astype(np.float32) * mask + frame.astype(np.float32) * (1 - mask)).astype(np.uint8)


def read_frames(path):
    """A picture -> one frame; a video -> its frames (at most 30 s)."""
    img = cv2.imread(path)
    if img is not None:
        return [img], False
    cap = cv2.VideoCapture(path)
    frames = []
    while len(frames) < 30 * FPS:
        ok, f = cap.read()
        if not ok:
            break
        frames.append(f)
    cap.release()
    return frames, True


def fit(img):
    # Work at most 1280 px on the long side: faster, same result on screen.
    m = max(img.shape[:2])
    if m > 1280:
        s = 1280 / m
        img = cv2.resize(img, (int(img.shape[1] * s), int(img.shape[0] * s)))
    return img[: img.shape[0] // 2 * 2, : img.shape[1] // 2 * 2]


def main():
    models, source, voice, out = sys.argv[1:5]
    where = sys.argv[5] if len(sys.argv) > 5 else "center"
    frames, is_video = read_frames(source)
    if not frames:
        print("no picture"); return 1
    frames = [fit(f) for f in frames]

    wav = load_wav(voice)
    mel = melspectrogram(wav)
    if np.isnan(mel).any() or mel.shape[1] < MEL_STEP:
        print("voice too short"); return 1
    n_frames = max(1, int(len(wav) / SR * FPS))
    chunks = mel_chunks(mel, n_frames)
    # A moving shot shorter than the line plays forward and back again (no jump) until the line is spoken.
    if is_video and len(frames) > 1:
        loop = frames + frames[-2:0:-1]
        frames = [loop[k % len(loop)] for k in range(n_frames)]
    else:
        frames = [frames[0]] * n_frames

    # The speaker's face, found again every 5 frames as the person moves (kept where it was if not found).
    boxes, last = [], None
    for k, f in enumerate(frames):
        if k % 5 == 0 or last is None:
            b = find_face(f, models, where)
            last = b or last
        boxes.append(last)
    if all(b is None for b in boxes):
        print("no face in the picture"); return 1
    first = next(b for b in boxes if b)
    boxes = [b or first for b in boxes]
    sharp = gfpgan(models)

    opts = ort.SessionOptions()
    opts.intra_op_num_threads = max(1, (os.cpu_count() or 4) - 1)
    sess = ort.InferenceSession(os.path.join(models, "wav2lip_gan.onnx"), opts, providers=["CPUExecutionProvider"])

    h, w = frames[0].shape[:2]
    enc = subprocess.Popen(
        ["ffmpeg", "-y", "-v", "error", "-f", "rawvideo", "-pix_fmt", "bgr24", "-s", f"{w}x{h}", "-r", str(FPS),
         "-i", "-", "-i", voice, "-map", "0:v", "-map", "1:a", "-c:v", "libx264", "-preset", "veryfast", "-crf", "20",
         "-pix_fmt", "yuv420p", "-c:a", "aac", "-shortest", out],
        stdin=subprocess.PIPE)
    try:
        for b in range(0, n_frames, BATCH):
            idx = list(range(b, min(b + BATCH, n_frames)))
            refs = []
            for k in idx:
                x1, y1, x2, y2, _ = boxes[k]
                face = cv2.resize(frames[k][y1:y2, x1:x2], (96, 96))
                masked = face.copy()
                masked[96 // 2:] = 0
                refs.append(np.concatenate([masked, face], axis=2).transpose(2, 0, 1))
            mel_b = np.stack([chunks[k] for k in idx])[:, None, :, :].astype(np.float32)   # (B, 1, 80, 16)
            vid_b = (np.stack(refs).astype(np.float32) / 255.0)                             # (B, 6, 96, 96)
            gen = sess.run(None, {"mel": mel_b, "vid": vid_b})[0]                           # (B, 3, 96, 96)
            for k, g in zip(idx, gen):
                x1, y1, x2, y2, marks = boxes[k]
                bh, bw = y2 - y1, x2 - x1
                # Only the lower face changes, blended in softly: the eyes and the rest keep the picture's sharpness.
                ys = np.clip((np.arange(bh) / bh - 0.45) / 0.2, 0, 1)
                xs = np.clip(np.minimum(np.arange(bw), bw - 1 - np.arange(bw)) / (0.12 * bw), 0, 1)
                blend = (ys[:, None] * xs[None, :])[:, :, None].astype(np.float32)
                mouth = (g.transpose(1, 2, 0) * 255.0).clip(0, 255).astype(np.float32)
                frame = frames[k].copy()
                patch = cv2.resize(mouth, (bw, bh))
                region = frame[y1:y2, x1:x2].astype(np.float32)
                frame[y1:y2, x1:x2] = (patch * blend + region * (1 - blend)).astype(np.uint8)
                if sharp is not None and (x2 - x1) >= 48:   # a far-away face is too small to redraw
                    try:
                        frame = sharpen(frame, marks, sharp)
                    except Exception as e:
                        print(f"sharpen skipped: {e}")
                        sharp = None
                enc.stdin.write(frame.tobytes())
            print(f"frames {idx[-1] + 1}/{n_frames}", flush=True)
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
