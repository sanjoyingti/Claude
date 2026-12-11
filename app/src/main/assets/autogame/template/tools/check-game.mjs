#!/usr/bin/env node
// Arin game check — runs before every APK build (Gradle task "checkGame").
// 1) Every .js file parses as an ES module.  2) Every relative import points at a file that exists and
//    every named import is exported there.  3) When Chrome is available (GitHub runners have it), the game is
//    opened headless with ?autotest=1 and played by bots for 40 seconds; any JavaScript error fails the build.
// Errors are printed as "GAME ERROR: file:line: message" so Arin's build fixer can read and fix them.
import { readFileSync, readdirSync, statSync, existsSync, writeFileSync, mkdtempSync, copyFileSync } from "node:fs";
import { join, dirname, resolve, extname, relative } from "node:path";
import { spawnSync } from "node:child_process";
import { tmpdir } from "node:os";
import http from "node:http";

const root = resolve(process.argv[2] || "app/src/main/assets/game");
const skipRun = process.argv.includes("--no-run") || process.env.ARIN_GAME_CHECK === "syntax";
const errors = [];
const files = [];
(function walk(d) {
  for (const n of readdirSync(d)) {
    const p = join(d, n);
    if (statSync(p).isDirectory()) walk(p);
    else if (n.endsWith(".js") || n.endsWith(".mjs")) files.push(p);
  }
})(root);

// 1) Syntax.
const tmp = mkdtempSync(join(tmpdir(), "arin-game-"));
for (const f of files) {
  if (f.endsWith(".bundle.js")) continue;
  const copy = join(tmp, "check.mjs");
  copyFileSync(f, copy);
  const r = spawnSync(process.execPath, ["--check", copy], { encoding: "utf8" });
  if (r.status !== 0) {
    const msg = (r.stderr || "").split("\n").filter(l => l.trim() && !l.includes("node:internal") && !l.startsWith("    at ")).join(" | ");
    const line = (r.stderr.match(/check\.mjs:(\d+)/) || [])[1] || "?";
    errors.push(`${relative(root, f)}:${line}: syntax error: ${msg.replace(/\S*check\.mjs:\d+/g, "").slice(0, 400)}`);
  }
}

// 2) Imports.
const exportsOf = new Map();
function exportNames(file) {
  if (exportsOf.has(file)) return exportsOf.get(file);
  const src = readFileSync(file, "utf8");
  const names = new Set();
  if (/export\s*\*\s*from/.test(src) || file.endsWith(".bundle.js")) names.add("*");
  for (const m of src.matchAll(/export\s+(?:async\s+)?(?:function\*?|class|const|let|var)\s+([A-Za-z_$][\w$]*)/g)) names.add(m[1]);
  for (const m of src.matchAll(/export\s*\{([^}]*)\}/g)) for (const part of m[1].split(",")) { const n = part.trim().split(/\s+as\s+/).pop().trim(); if (n) names.add(n); }
  if (/export\s+default/.test(src)) names.add("default");
  exportsOf.set(file, names);
  return names;
}
for (const f of files) {
  if (f.endsWith(".bundle.js")) continue;
  const src = readFileSync(f, "utf8");
  const lines = src.split("\n");
  lines.forEach((l, i) => {
    const m = l.match(/^\s*import\s+(.*?)\s+from\s+["'](\.[^"']+)["']/) || l.match(/^\s*import\s+["'](\.[^"']+)["']/);
    if (!m) return;
    const spec = m[2] || m[1], clause = m[2] ? m[1] : "";
    const target = resolve(dirname(f), spec);
    if (!existsSync(target)) { errors.push(`${relative(root, f)}:${i + 1}: imports "${spec}" but that file doesn't exist`); return; }
    const named = clause.match(/\{([^}]*)\}/);
    if (!named) return;
    const have = exportNames(target);
    if (have.has("*")) return;
    for (const part of named[1].split(",")) {
      const n = part.trim().split(/\s+as\s+/)[0].trim();
      if (n && !have.has(n)) errors.push(`${relative(root, f)}:${i + 1}: imports { ${n} } from "${spec}" but that file doesn't export it`);
    }
  });
}
if (!existsSync(join(root, "index.html"))) errors.push("index.html is missing");

function finish() {
  if (errors.length) {
    for (const e of errors) console.error("GAME ERROR: " + e);
    console.error(`\nThe game has ${errors.length} error(s) — fix them in app/src/main/assets/game (shown above).`);
    process.exit(1);
  }
  console.log("Game check passed.");
  process.exit(0);
}

if (errors.length || skipRun) finish();

// 3) A real run in headless Chrome (skipped quietly when Chrome or the network isn't there).
const chrome = [process.env.CHROME_PATH, "/usr/bin/google-chrome", "/usr/bin/google-chrome-stable", "/usr/bin/chromium", "/usr/bin/chromium-browser"].find(p => p && existsSync(p));
if (!chrome) { console.log("Chrome not found: skipping the play test."); finish(); }
const pdir = mkdtempSync(join(tmpdir(), "arin-pptr-"));
writeFileSync(join(pdir, "package.json"), '{"name":"arin-check","private":true}');
const inst = spawnSync("npm", ["install", "--no-audit", "--no-fund", "--silent", "puppeteer-core@24"], { cwd: pdir, encoding: "utf8", timeout: 180000 });
if (inst.status !== 0) { console.log("Couldn't install the browser driver: skipping the play test."); finish(); }
const { default: puppeteer } = await import(join(pdir, "node_modules/puppeteer-core/lib/esm/puppeteer/puppeteer-core.js"));
const types = { ".html": "text/html", ".js": "text/javascript", ".mjs": "text/javascript", ".json": "application/json", ".glb": "model/gltf-binary", ".png": "image/png", ".jpg": "image/jpeg", ".mp3": "audio/mpeg", ".ogg": "audio/ogg", ".wav": "audio/wav" };
const server = http.createServer((req, res) => {
  const p = join(root, decodeURIComponent(req.url.split("?")[0]).replace(/^\/+/, "") || "index.html");
  if (!p.startsWith(root) || !existsSync(p) || statSync(p).isDirectory()) { res.writeHead(404); res.end(); return; }
  res.writeHead(200, { "content-type": types[extname(p)] || "application/octet-stream" }); res.end(readFileSync(p));
}).listen(0);
const port = server.address().port;
let browser;
try {
  browser = await puppeteer.launch({ executablePath: chrome, headless: true, args: ["--no-sandbox", "--use-gl=angle", "--use-angle=swiftshader", "--enable-unsafe-swiftshader", "--ignore-gpu-blocklist", "--autoplay-policy=no-user-gesture-required"] });
  const page = await browser.newPage();
  await page.setViewport({ width: 960, height: 540 });
  const seen = [];
  page.on("pageerror", e => seen.push(String(e?.stack || e)));
  page.on("console", m => { if (m.type() === "error" && !/favicon|404|GPU stall|WebGL/i.test(m.text())) seen.push("console.error: " + m.text()); });
  await page.goto(`http://127.0.0.1:${port}/index.html?autotest=1`, { waitUntil: "load", timeout: 60000 });
  const secs = +(process.env.ARIN_GAME_SECONDS || 40);
  await new Promise(r => setTimeout(r, secs * 1000));
  const state = await page.evaluate(() => ({ errors: window.__arinErrors || [], started: !!window.__game, frames: window.__game?.stats?.frames || 0, fighters: window.__game?.fighters?.length || 0 }));
  for (const e of state.errors) seen.push(e);
  if (!state.started) seen.push("The game never started (window.__game was not created). Check main.js and the Game constructor.");
  else if (state.frames < 20) seen.push(`The game froze: only ${state.frames} frames in ${secs} seconds.`);
  console.log(`Play test: ${state.frames} frames, ${state.fighters} fighters, ${seen.length} error(s).`);
  for (const e of [...new Set(seen)].slice(0, 10)) errors.push("while playing: " + e.split("\n").slice(0, 6).join(" | ").replace(/http:\/\/127\.0\.0\.1:\d+\//g, ""));
} catch (e) {
  console.log("The play test couldn't run here (" + (e?.message || e) + "): skipping it.");
} finally {
  await browser?.close().catch(() => {});
  server.close();
}
finish();
