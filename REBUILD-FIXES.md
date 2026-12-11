# Update → edit → rebuild fixes (v1.32.3)

Found by reading the rebuild flow end to end. Nothing in `PROTECTED_RULES.md` was removed or weakened
(the protected-rule baseline is byte-identical); the blockers were bugs, not rules.

1. **Rebuild was refused after a shell-made fix** (`terminal/RetryGuard.kt`, `chat/ChatViewModel.kt`) — the "same failed
   command twice" guard only noticed Write/Edit tool calls as a change. Fixing a smali/XML file with `sed -i`, `python`,
   `cp`… left the corrected rebuild blocked ("Not run again: …"). A successful file-changing shell command now counts.
2. **Rebuild stopped with "install the Android tools first"** (`builder/ApkRebuild.kt`) — it now installs the tools itself
   and refreshes the helper script before every rebuild (so this fix reaches phones that already have the tools).
3. **Tool install could stop before APKEditor** (`assets/android-tools-setup.sh`, new) — apktool/APKEditor/signer were
   looked up through GitHub's rate-limited API with no fallback, and an optional JADX download ran first. Now: page
   fallback, then a pinned URL; rebuild tools first; JADX last and optional.
4. **Only APKEditor folders could be rebuilt** (`assets/rebuild-sign.sh`, new) — an `apktool d` folder, split bundles
   (`.apks/.xapk/.apkm`), `.aab` and plain `.apk` are now all handled. Java heap sized to the phone (no out-of-memory),
   signing key recreated if missing, temp folders cleaned, one output name per app, clear `ERROR:` line on failure.
5. **"Rebuild & install" only found `/root/files/rea/*`** — it now also finds decoded apps anywhere under `/root/files`,
   and picks the newest by what was actually edited (not the folder's own timestamp).
6. **A slow phone test held back the finished APK** — the APK (Install / Share) now appears right after the rebuild; the
   phone test result follows. "Signed with a different key" is reported as such instead of as an app crash.
7. Model instructions for decoding (`-f`, split bundles) updated. Version bumped 281 → 282 so it installs over the current Arin.
