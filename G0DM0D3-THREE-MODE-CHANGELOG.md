# Arin + G0DM0D3 three-mode source update

## Included

- Added persistent Arin / G0DM0D3 Standalone / Hybrid mode selection to the existing Chat screen.
- All modes reuse the same ChatScreen and therefore retain its existing chat history, composer, attachments, camera, voice, tools/MCP, projects, drawer and chat menus.
- DeepSeek is required as the main-model gateway in these modes.
- G0DM0D3 is the exclusive manager for middle/helper model communication.
- Added a last-mile privacy filter before worker stage prompts; raw conversation lists and original attachment objects are not sent to middle/helper models.
- Routed normal worker tasks, helper menu requests, TeamWork tasks and BuildAgent worker/error-review tasks through G0DM0D3.
- Added query classification, AutoTune token budgets, ULTRAPLINIAN-style scoring, independent TASTEMAKER review, synthesis and stage progress.
- No dedicated G0DM0D3 model is required. It uses configured middle/helper models, or two or more downloaded local GGUF models as an offline fallback.
- Retained the upstream G0DM0D3 source and AGPL-3.0 licence.

## Important operating requirements

1. Select a DeepSeek model as Arin's main model.
2. In Settings → Worker Mode, enable the middle-model pool and configure at least one middle model; configure a helper as the independent reviewer. Alternatively, download at least two local GGUF models.
3. Configured hosted model providers may have their own usage charges. For offline operation, configure local models only.
4. The models run sequentially, not as the original website's parallel multi-provider race. Performance and quality depend on the selected models and phone memory.

## Verification

- ZIP integrity is checked after packaging.
- Full Android Gradle compilation and APK installation were not completed in this environment: the project requires Gradle 8.14.3, which was not cached, and the Gradle distribution host was unreachable.
- The supplied archive did not contain a `ContentGate.kt` file; no such file was added or modified.
- Do not treat the source update as a verified APK until it is built and exercised on the target phone.

## Update: any main model + main-model check loop

- Any model can be Arin's main model. The DeepSeek-only checks in chat, the mode picker, Helper Talk and Build mode were removed.
- G0DM0D3's own code (`GodmodeMiddle.kt`, `GodmodeMode.kt`) works exactly as before; the only change there is wording: "DeepSeek Main" now means the main model you select in Settings.
- The main model checks every G0DM0D3 result against the request. If something is wrong it sends `<ask_worker>CORRECTION: …</ask_worker>`;
  Arin attaches the rejected result so G0DM0D3's team can fix it. Up to 3 corrections; then the main model fixes the rest itself.
- Only the main model adds the approved result to the source code or files.
- Build mode: the main model may send the work back to G0DM0D3 up to 3 times. If it still isn't approved, the build stops and
  nothing is added to the source.
