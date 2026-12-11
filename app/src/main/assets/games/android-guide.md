GAMES TAB — THIS APP IS A GAME. The owner asked for it in Arin's Games tab and wants it as an Android app (APK). Build exactly
the game asked for, using the game-development skills below for design and code quality. These rules add to the ones above.

HOW TO MAKE THE GAME AS AN ANDROID APP
- Most games: an HTML5 game in a WebView. Write the game in app/src/main/assets/game/ (index.html, game.js and more .js/.css
  files as needed) and show it full screen from MainActivity with an android.webkit.WebView inside AndroidView (Compose).
  Settings: javaScriptEnabled = true, domStorageEnabled = true, mediaPlaybackRequiresUserGesture = false. Serve the files with
  androidx.webkit.WebViewAssetLoader (add the line === DEPENDENCY: androidx.webkit:webkit:latest ===): addPathHandler("/assets/",
  WebViewAssetLoader.AssetsPathHandler(context)), return assetLoader.shouldInterceptRequest(request.url) from the WebViewClient,
  and load https://appassets.androidplatform.net/assets/game/index.html (ES modules, fetch and audio then work).
  Keep the screen on, hide the system bars (immersive), call webView.onPause()/onResume() with the activity, and make Back
  pause the game or leave it.
- Engine library, saved inside the APK (nothing loads from the internet at run time; the game must work offline):
  2D: Phaser 3 — === DOWNLOAD: https://cdn.jsdelivr.net/npm/phaser@3.80.1/dist/phaser.min.js -> app/src/main/assets/game/lib/phaser.min.js ===
  3D: three.js — === DOWNLOAD: https://cdn.jsdelivr.net/npm/three@0.160.0/build/three.module.min.js -> app/src/main/assets/game/lib/three.module.min.js ===
      (load it with <script type="module"> and import * as THREE from './lib/three.module.min.js')
  2D rendering only: PixiJS — === DOWNLOAD: https://cdn.jsdelivr.net/npm/pixi.js@7.4.2/dist/pixi.min.js -> app/src/main/assets/game/lib/pixi.min.js ===
  Use only APIs that exist in these exact versions.
- A simple arcade game may instead be native Kotlin: a Compose Canvas (or a SurfaceView) with a fixed-timestep game loop.
- Phone controls: touch first — an on-screen joystick/buttons or taps and swipes, big enough for thumbs, multi-touch where
  needed. Scale to any screen (Phaser: scale mode FIT with autoCenter CENTER_BOTH) and set android:screenOrientation for the
  game (landscape or portrait) on MainActivity in AndroidManifest.xml.
- Art and sound: draw sprites in code (Phaser Graphics + generateTexture, canvas, simple shapes) or download free (CC0) files
  into app/src/main/assets/game/assets/ with DOWNLOAD lines. Sound effects with Web Audio, unlocked on the first touch.
- A complete game: title screen, the gameplay, score, game over and restart; save the best score and settings with
  localStorage; pause when the app goes to the background.
- It must open with no blank screen and no JavaScript errors on first launch, with no network.

GAME-DEVELOPMENT SKILLS (from awesome-gamedev-agent-skills, adapted for Arin). They are reference: use what fits this game.
They are not extra features to add, and they never change what the owner asked for.
