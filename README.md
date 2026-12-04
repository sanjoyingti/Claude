# Meera

A talking 3D companion and phone assistant for Android.

## Install

Every push to the `meera` branch builds an APK on GitHub Actions:

- Newest APK: `releases/download/latest-meera/Meera-latest.apk`
- Matching source: `releases/download/latest-meera/Meera-source.zip`

## What she does

- **3D body:** realistic adult women made with MakeHuman (CC0). Choose South Asian, East Asian, Southeast Asian, African, European or Latina. Rotate her 360° and pinch to zoom.
- **Moves:** 6 beat-following dances (Bollywood, Bhangra, hip-hop, pop, disco, slow sway), plus jump, wave, namaste, laugh, clap, spin, heart, kick, walk, stretch and more. She blinks, keeps eye contact and has facial expressions.
- **Voice:** natural AI voices (Gemini TTS, OpenAI, ElevenLabs or a custom API), with lip sync. The phone's own voice is the offline backup.
- **Brain:** Gemini, OpenAI, Claude, OpenRouter, Groq or any **Custom API** (OpenAI, Anthropic or Gemini format). Keys are stored encrypted on the phone.
- **Always listening for "Meera":** an offline wake word (Vosk) with echo cancelling, so it works while music plays. She turns the music down while she listens.
- **Phone control:** plays or changes songs on YouTube or YouTube Music, and handles play/pause/next, volume, brightness, flashlight, alarms, timers, calls, SMS, WhatsApp, opening apps, maps, web search, Do Not Disturb, ringer and rotation. She opens the Wi-Fi, Bluetooth, data, hotspot and location switches, and taps them if the optional Accessibility helper is on. With that helper she can also go home, go back, lock the screen and take screenshots.
- **Outfit from a photo:** her clothes are repainted with the photo's colours and pattern.
- **Figure from a photo:** her body shape changes to match. Faces are never copied.
- **Load your own model:** .glb, .gltf, .vrm or .fbx, or a .zip with its textures. Common skeletons (Mixamo, Unreal/Unity, Rigify, Auto-Rig Pro, VRM) can dance. ARKit or VRM face shapes can talk and smile.

## Code layout

```
app/src/main/java/com/meera/app/
  Core.kt          App, encrypted settings, event bus to the 3D page, HTTP helper
  Llm.kt           AI providers and Custom API
  Brain.kt         Conversation, persona, actions, outfit/figure from photos
  Voice.kt         Voice providers, playback, lip sync
  Ears.kt          Wake word (Vosk) + speech recognizer
  PhoneActions.kt  Phone control, YouTube search
  Services.kt      Listening service, accessibility helper, beat tracker
  MainActivity.kt  WebView host, permissions, file pickers
app/src/main/assets/www/   The built 3D page (index.html, meera.js, models/)
web/                       Source of the 3D page (three.js + three-vrm)
tools/makehuman/           Script that generates the built-in Meeras with MPFB (Blender)
```

Rebuild the 3D page:

```
cd web && npm i three @pixiv/three-vrm esbuild
npx esbuild src/main.js --bundle --minify --format=iife --outfile=../app/src/main/assets/www/meera.js
```

Built-in characters: MakeHuman / MPFB assets (CC0). Wake word: Vosk small English model (Apache 2.0).
