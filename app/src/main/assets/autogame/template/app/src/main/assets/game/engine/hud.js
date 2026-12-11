// Everything drawn over the 3D view: health, armour, weapons and ammo, players alive, kills, zone timer,
// minimap, big map, compass, kill feed, hit markers, damage numbers, hurt direction, scope, pause and end screens.
import * as THREE from "../lib/three.bundle.js";

export class Hud {
  constructor(game, root) {
    this.g = game; this.root = root; this.paused = false; this.acc = 0;
    const $ = id => root.querySelector("#" + id);
    this.el = {
      hp: $("hpFill"), hpText: $("hpText"), armor: $("armor"), alive: $("alive"), kills: $("kills"), zone: $("zoneTime"),
      weapons: $("weapons"), ammo: $("ammo"), heals: $("heals"), feed: $("feed"), toast: $("toast"), hit: $("hitmark"),
      hurt: $("hurt"), scope: $("scope"), cross: $("cross"), mini: $("minimap"), big: $("bigmap"), compass: $("compass"),
      pick: $("btnPick"), car: $("btnCar"), jump: $("btnJump"), pause: $("pause"), end: $("end"), heal: $("btnHeal"), status: $("status"),
    };
    this.mctx = this.el.mini.getContext("2d");
    this.bctx = this.el.big.getContext("2d");
    this.toastT = 0; this.hitT = 0; this.hurtT = 0;
    root.querySelector("#resume")?.addEventListener("click", () => this.togglePause());
    root.querySelector("#quit")?.addEventListener("click", () => location.reload());
    root.querySelector("#again")?.addEventListener("click", () => location.reload());
    root.querySelector("#btnPause")?.addEventListener("click", () => this.togglePause());
    this.el.big.addEventListener("click", () => this.toggleMap());
    this.el.big.addEventListener("touchend", e => { e.preventDefault(); this.toggleMap(); });
    const sens = root.querySelector("#sens"); if (sens) sens.oninput = () => (game.input.sens = +sens.value);
    const snd = root.querySelector("#sound"); if (snd) snd.onchange = () => (game.sound.on = snd.checked);
    const q = root.querySelector("#quality"); if (q) { q.value = localStorage.getItem("quality") || "auto"; q.onchange = () => { try { localStorage.setItem("quality", q.value); } catch {} location.reload(); }; }
    this.nums = [];
  }

  toast(text, secs = 2) { this.el.toast.textContent = text; this.el.toast.style.opacity = 1; this.toastT = secs; }
  feed(text, mine) {
    const d = document.createElement("div"); d.textContent = text; if (mine) d.className = "mine";
    this.el.feed.prepend(d); while (this.el.feed.children.length > 5) this.el.feed.lastChild.remove();
    setTimeout(() => d.remove(), 7000);
  }
  hitMarker(head, kill) { this.el.hit.className = "show" + (head ? " head" : "") + (kill ? " kill" : ""); this.hitT = 0.18; }
  hurtFrom(p) {
    const P = this.g.player; const a = Math.atan2(p.x - P.pos.x, p.z - P.pos.z) - Math.atan2(-Math.sin(P.yaw), -Math.cos(P.yaw));
    this.el.hurt.style.transform = `rotate(${-a}rad)`; this.el.hurt.style.opacity = 1; this.hurtT = 0.8;
  }
  damageNumber(point, n, head) {
    const d = document.createElement("div"); d.className = "dmg" + (head ? " head" : ""); d.textContent = n;
    this.root.appendChild(d); this.nums.push({ d, p: point.clone(), t: 0.8 });
  }
  togglePause() { this.paused = !this.paused; this.el.pause.style.display = this.paused ? "flex" : "none"; }
  toggleMap() { const s = this.el.big.style; s.display = s.display === "block" ? "none" : "block"; }

  end(result) {
    const g = this.g, c = g.cfg.ui;
    const title = result === "win" ? c.winText : c.loseText;
    const extra = g.mode === "battle_royale" ? `Rank #${g.rank()} of ${g.fighters.length}` : g.mode === "zombies" ? `Reached wave ${Math.min(g.wave, g.cfg.match.zombieWaves)}` : `Kills ${g.player.kills}`;
    this.el.end.querySelector("h1").textContent = title;
    this.el.end.querySelector("p").textContent = `${extra} · ${g.player.kills} kill${g.player.kills === 1 ? "" : "s"}`;
    this.el.end.className = result;
    this.el.end.style.display = "flex";
  }

  update(dt) {
    const g = this.g, P = g.player, e = this.el;
    if (this.toastT > 0) { this.toastT -= dt; if (this.toastT <= 0) e.toast.style.opacity = 0; }
    if (this.hitT > 0) { this.hitT -= dt; if (this.hitT <= 0) e.hit.className = ""; }
    if (this.hurtT > 0) { this.hurtT -= dt; e.hurt.style.opacity = Math.max(0, this.hurtT); }
    for (const n of [...this.nums]) {
      n.t -= dt; n.p.y += dt * 1.2;
      const v = n.p.clone().project(g.camera);
      if (n.t <= 0 || v.z > 1) { n.d.remove(); this.nums.splice(this.nums.indexOf(n), 1); continue; }
      n.d.style.left = (v.x * 0.5 + 0.5) * innerWidth + "px"; n.d.style.top = (-v.y * 0.5 + 0.5) * innerHeight + "px"; n.d.style.opacity = n.t / 0.8;
    }
    const scoped = g.scoped();
    e.scope.style.display = scoped ? "block" : "none";
    e.cross.style.display = scoped || P.state !== "ground" ? "none" : "block";
    const w = P.weapon;
    e.cross.style.setProperty("--gap", `${6 + (w ? w.def.spread * (g.aiming ? 2 : 5) : 2) + P.recoil * 10}px`);
    // Buttons that appear only when they can be used.
    e.jump.textContent = P.state === "plane" ? "JUMP" : "⤒";
    e.jump.classList.toggle("big", P.state === "plane");
    const nearItem = P.state === "ground" && !P.vehicle && g.nearestLoot(P.pos, 2.1);
    e.pick.style.display = nearItem ? "flex" : "none";
    if (nearItem) e.pick.textContent = (nearItem.kind === "weapon" ? "🔫 " : "✋ ") + nearItem.name;
    const nearCar = P.vehicle || (P.state === "ground" && g.cars.some(c => !c.driver && c.pos.distanceTo(P.pos) < 4));
    e.car.style.display = nearCar ? "flex" : "none";
    e.car.textContent = P.vehicle ? "EXIT" : "DRIVE";
    // Slow parts: 10 times a second.
    this.acc += dt; if (this.acc < 0.1) return; this.acc = 0;
    e.hp.style.width = `${(P.health / P.maxHealth) * 100}%`;
    e.hp.className = P.health < 30 ? "low" : "";
    e.hpText.textContent = Math.ceil(P.health);
    e.armor.textContent = `🦺 ${Math.round(P.armor)}  ⛑ ${Math.round(P.helmet)}`;
    const alive = g.fighters.filter(f => f.alive && !f.isZombie).length;
    e.alive.textContent = g.mode === "zombies" ? `Wave ${Math.max(1, g.wave)}/${g.cfg.match.zombieWaves} · 🧟 ${g.fighters.filter(f => f.isZombie && f.alive).length}` : g.mode === "deathmatch" ? `First to ${g.cfg.match.killsToWin}` : `👤 ${alive} alive`;
    e.kills.textContent = `☠ ${P.kills}`;
    e.zone.textContent = g.zone ? g.zone.timeText() + (g.zone.outside(P.pos) ? " · OUTSIDE ZONE!" : "") : "";
    e.zone.classList.toggle("warn", !!g.zone && g.zone.outside(P.pos));
    e.weapons.innerHTML = [1, 3, 2].filter(s => P.slots[s]).map(s => `<button data-slot="${s}" class="${P.current === s ? "on" : ""}">${P.slots[s].def.name}</button>`).join("") || "<span>Fists</span>";
    for (const b of e.weapons.querySelectorAll("button")) b.onclick = b.ontouchend = ev => { ev.preventDefault(); g.input.actions.add("slot" + b.dataset.slot); };
    e.ammo.textContent = w ? (P.reloading > 0 ? "Reloading…" : `${w.mag} / ${P.ammo[w.def.ammo] || 0}`) : "";
    e.heals.textContent = P.heals.length ? `✚ ${P.heals.length}` : "";
    e.heal.style.display = P.heals.length ? "flex" : "none";
    e.status.textContent = P.healing > 0 ? `Healing ${P.healing.toFixed(1)}s` : P.state === "fall" ? `${Math.round(P.pos.y - g.world.height(P.pos.x, P.pos.z))} m` : "";
    this.drawCompass();
    this.drawMinimap();
    if (e.big.style.display === "block") this.drawBigMap();
  }

  drawCompass() {
    const deg = ((-this.g.player.yaw * 180 / Math.PI) % 360 + 360) % 360;
    const names = { 0: "N", 45: "NE", 90: "E", 135: "SE", 180: "S", 225: "SW", 270: "W", 315: "NW" };
    let s = "";
    for (let d = -60; d <= 60; d += 15) { const a = (Math.round((deg + d) / 15) * 15 + 360) % 360; s += `<span class="${d === 0 ? "c" : ""}">${names[a] || a}</span>`; }
    this.el.compass.innerHTML = s;
  }

  drawMinimap() {
    const g = this.g, P = g.player, c = this.mctx, W = c.canvas.width, R = 150, sc = W / (R * 2);
    c.clearRect(0, 0, W, W);
    c.save(); c.beginPath(); c.arc(W / 2, W / 2, W / 2, 0, Math.PI * 2); c.clip();
    c.fillStyle = "rgba(40,70,40,0.75)"; c.fillRect(0, 0, W, W);
    const tx = x => W / 2 + (x - P.pos.x) * sc, tz = z => W / 2 + (z - P.pos.z) * sc;
    c.fillStyle = "rgba(200,180,150,0.9)";
    for (const b of g.world.buildings) if (Math.abs(b.x - P.pos.x) < R + 10 && Math.abs(b.z - P.pos.z) < R + 10) c.fillRect(tx(b.x - b.w / 2), tz(b.z - b.d / 2), b.w * sc, b.d * sc);
    if (g.zone) {
      c.strokeStyle = "#fff"; c.lineWidth = 1.5; c.beginPath(); c.arc(tx(g.zone.next.x), tz(g.zone.next.z), g.zone.next.r * sc, 0, Math.PI * 2); c.stroke();
      c.strokeStyle = "#3aa0ff"; c.lineWidth = 2.5; c.beginPath(); c.arc(tx(g.zone.cur.x), tz(g.zone.cur.z), g.zone.cur.r * sc, 0, Math.PI * 2); c.stroke();
    }
    for (const car of g.cars) { c.fillStyle = "#ff8"; c.fillRect(tx(car.pos.x) - 2, tz(car.pos.z) - 2, 4, 4); }
    for (const f of g.fighters) {
      if (!f.alive || f === P) continue;
      const mate = g.sameTeam(f, P);
      const heard = f.heardAt && g.time - f.heardAt < 2 && f.pos.distanceTo(P.pos) < 70;
      if (!mate && !heard && !(f.isZombie && f.pos.distanceTo(P.pos) < 40)) continue;
      c.fillStyle = mate ? "#4cf" : "#f44"; c.beginPath(); c.arc(tx(f.pos.x), tz(f.pos.z), 3, 0, Math.PI * 2); c.fill();
    }
    c.restore();
    c.save(); c.translate(W / 2, W / 2); c.rotate(-P.yaw); c.fillStyle = "#fff";
    c.beginPath(); c.moveTo(0, -8); c.lineTo(5, 6); c.lineTo(-5, 6); c.closePath(); c.fill(); c.restore();
  }

  drawBigMap() {
    const g = this.g, c = this.bctx, W = c.canvas.width, sz = g.world.size * 1.1, sc = W / sz;
    const tx = x => W / 2 + x * sc;
    c.fillStyle = g.cfg.map.colors.water; c.fillRect(0, 0, W, W);
    const step = 8;
    for (let y = 0; y < W; y += step) for (let x = 0; x < W; x += step) {
      const h = g.world.height((x - W / 2) / sc, (y - W / 2) / sc);
      if (h < g.world.water) continue;
      c.fillStyle = h < 1.6 ? g.cfg.map.colors.sand : h > 34 ? g.cfg.map.colors.rock : g.cfg.map.colors.grass; c.fillRect(x, y, step, step);
    }
    c.font = "bold 13px sans-serif"; c.fillStyle = "#fff"; c.textAlign = "center";
    for (const t of g.world.towns) c.fillText(t.name, tx(t.x), tx(t.z));
    if (g.zone) {
      c.strokeStyle = "#fff"; c.lineWidth = 2; c.beginPath(); c.arc(tx(g.zone.next.x), tx(g.zone.next.z), g.zone.next.r * sc, 0, Math.PI * 2); c.stroke();
      c.strokeStyle = "#3aa0ff"; c.lineWidth = 3; c.beginPath(); c.arc(tx(g.zone.cur.x), tx(g.zone.cur.z), g.zone.cur.r * sc, 0, Math.PI * 2); c.stroke();
    }
    if (g.plane) { c.strokeStyle = "#ff0"; c.setLineDash([6, 6]); c.beginPath(); c.moveTo(tx(g.plane.from.x), tx(g.plane.from.z)); c.lineTo(tx(g.plane.to.x), tx(g.plane.to.z)); c.stroke(); c.setLineDash([]); }
    const P = g.player; c.fillStyle = "#ffb000"; c.beginPath(); c.arc(tx(P.pos.x), tx(P.pos.z), 5, 0, Math.PI * 2); c.fill();
  }
}

export const _three = THREE;
