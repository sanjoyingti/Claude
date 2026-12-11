# Game-dev skills in Arin

Source: https://github.com/gamedev-skills/awesome-gamedev-agent-skills (commit 38c4a0267b7fc7e454a53186992ba30d209f04ac, 2026-12-07), Apache License 2.0 —
see LICENSE and NOTICE in this folder. Copyright the awesome-gamedev-agent-skills contributors.

Changes made by Arin, so the skills work for building games on a phone with no desktop:
- Every SKILL.md has an "On Arin (phone only, no desktop)" block inserted after its front matter, between
  `<!-- ARIN-MOBILE: ... -->` and `<!-- /ARIN-MOBILE -->`. It says how the skill applies when Arin builds the game as an
  Android APK or a Windows .zip (HTML5 with Phaser / three.js / PixiJS, or native Kotlin on Android), and which steps
  (desktop editors, engine command-line tools, export templates) don't apply. The skill's own text is unchanged below it.
- index.json lists every skill (name, category, description) for Arin's Games tab.
- arin/notes/*.md hold the inserted notes; Arin uses them again when it downloads a newer copy of the skills.
- Only `router/`, `skills/`, LICENSE and NOTICE are included (docs, evals, tests and the website are left out).
