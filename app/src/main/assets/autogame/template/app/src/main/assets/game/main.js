// Starts the game: menu, then the match. ?autotest=1 runs a hands-free match (used by Arin's checks).
import cfg from "./game-config.js";
import * as custom from "./custom.js";
import { Game } from "./engine/game.js";

const root = document.getElementById("root");
const params = new URLSearchParams(location.search);
const autotest = params.has("autotest");
try { const q = localStorage.getItem("quality"); if (q) cfg.graphics.quality = q; } catch {}
if (autotest) {
  cfg.match.players = Math.min(cfg.match.players, 24); cfg.graphics.quality = "low";
  if (params.get("mode")) cfg.mode = params.get("mode");
  if (params.has("fast")) for (const p of cfg.zone.phases) { p.wait *= 0.1; p.shrink *= 0.15; p.dps *= 6; }
}
document.title = cfg.title;
document.documentElement.style.setProperty("--accent", cfg.ui.accent || "#ffb000");
document.getElementById("title").textContent = cfg.title;
document.getElementById("subtitle").textContent = cfg.subtitle || "";
document.getElementById("loading").style.display = "none";

function begin() {
  document.getElementById("menu").style.display = "none";
  document.getElementById("loading").style.display = "flex";
  // Let the loading text paint, then build the world.
  setTimeout(() => {
    const game = new Game(cfg, root, { autotest, plane: params.has("plane"), custom });
    window.__game = game;
    document.getElementById("loading").style.display = "none";
    game.sound.unlock();
    game.start();
  }, 30);
}

if (autotest) begin();
else {
  document.getElementById("menu").style.display = "flex";
  document.getElementById("play").addEventListener("click", begin);
}
