#!/bin/bash
# A 2:30 video: JFK's sentence (11 s, public domain) at normal volume, very quiet, over a hum, alone as a short
# clip after a long silence, and across the borders of the one-minute pieces.
set -e
OUT="$1"
curl -sSL -o jfk.wav https://github.com/ggml-org/whisper.cpp/raw/master/samples/jfk.wav
ffmpeg -v error -y -i jfk.wav -i jfk.wav -i jfk.wav -i jfk.wav -i jfk.wav -i jfk.wav \
  -f lavfi -t 150 -i "sine=frequency=110:sample_rate=16000" \
  -filter_complex "\
[0]adelay=2000[a];\
[1]volume=0.03,adelay=25000[b];\
[2]adelay=54000[c];\
[3]atrim=3.2:5.0,asetpts=PTS-STARTPTS,adelay=85000[d];\
[4]adelay=100000[e];\
[5]volume=0.5,adelay=130000[f];\
[6]volume=0.02,atrim=95:150,asetpts=PTS-STARTPTS,adelay=95000[g];\
[a][b][c][d][e][f][g]amix=inputs=7:normalize=0,apad,atrim=0:150[out]" \
  -map "[out]" -ar 44100 -ac 2 track.wav
ffmpeg -v error -y -f lavfi -t 150 -i "testsrc=size=640x360:rate=25" -i track.wav \
  -c:v libx264 -preset ultrafast -pix_fmt yuv420p -c:a aac -b:a 128k -shortest "$OUT"

# Second video: a Japanese sentence, a hiss, an English sentence, a knock-like bang. For the fast engine, the sound
# captions and the offline translation.
curl -sSL -f -o ja.wav https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/main/test_wavs/ja.wav
ffmpeg -v error -y -i ja.wav -f lavfi -t 3 -i "anoisesrc=color=violet:amplitude=0.3:sample_rate=16000" -i jfk.wav -i ja.wav \
  -filter_complex "[0]adelay=2000[a];[1]adelay=12000[b];[2]adelay=18000[c];[3]adelay=33000[d];[a][b][c][d]amix=inputs=4:normalize=0,apad,atrim=0:45[out]" \
  -map "[out]" -ar 44100 -ac 2 track2.wav
ffmpeg -v error -y -f lavfi -t 45 -i "testsrc=size=640x360:rate=25" -i track2.wav \
  -c:v libx264 -preset ultrafast -pix_fmt yuv420p -c:a aac -b:a 128k -shortest scene.mp4
