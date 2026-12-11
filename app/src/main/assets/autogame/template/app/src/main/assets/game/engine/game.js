// The match: renderer, camera, the player, bots, shooting, loot, vehicles, the shrinking zone,
// the drop plane and parachutes, and the three modes (battle royale, deathmatch, zombies).
import * as THREE from "../lib/three.bundle.js";
import { World } from "./world.js";
import { Fighter } from "./actors.js";
import { initBrain, updateBot } from "./bots.js";
import { Sound } from "./audio.js";
import { Input } from "./input.js";
import { Hud } from "./hud.js";
import { rng, clamp, pickWeighted, angleDiff } from "./util.js";

const BOT_NAMES = ["Viper", "Ghost", "Raptor", "Nova", "Blaze", "Shadow", "Titan", "Falcon", "Storm", "Rogue", "Jinx", "Echo", "Onyx", "Kilo", "Zed", "Maverick", "Hawk", "Frost", "Rex", "Luna", "Ace", "Bolt", "Cobra", "Dash", "Fury", "Hex", "Ivy", "Jet", "Knox", "Lynx"];
const V = () => new THREE.Vector3();

export class Game {
  constructor(cfg, root, opts = {}) {
    this.cfg = cfg; this.root = root; this.opts = opts;
    this.rand = rng((cfg.map.seed || 1) + 99);
    this.quality = pickQuality(cfg.graphics?.quality || "auto");
    this.renderer = new THREE.WebGLRenderer({ antialias: this.quality.aa, powerPreference: "high-performance" });
    this.renderer.setPixelRatio(this.quality.ratio);
    this.renderer.setSize(innerWidth, innerHeight);
    this.renderer.shadowMap.enabled = this.quality.shadows;
    root.prepend(this.renderer.domElement);
    this.scene = new THREE.Scene();
    this.camera = new THREE.PerspectiveCamera(70, innerWidth / innerHeight, 0.1, 2000);
    this.baseFov = 70;
    addEventListener("resize", () => { this.camera.aspect = innerWidth / innerHeight; this.camera.updateProjectionMatrix(); this.renderer.setSize(innerWidth, innerHeight); });
    this.world = new World(this.scene, cfg, this.quality);
    this.sound = new Sound();
    this.input = new Input(root, cfg.player.lookSensitivity);
    this.hud = new Hud(this, root);
    this.fighters = []; this.loot = []; this.cars = []; this.tracers = [];
    this.time = 0; this.over = false; this.aiming = false; this.prevFire = false;
    this.stats = { frames: 0, shots: 0, hits: 0, kills: 0, deaths: 0 };
    this.weaponDefs = Object.fromEntries(cfg.weapons.map(w => [w.id, w]));
    this.custom = opts.custom || {};
    this.mode = cfg.mode;
    this.spawnLoot();
    this.spawnCars();
    this.setupMode();
    this.clock = new THREE.Clock();
    this.custom.onStart?.(this);
  }

  // ---------------- setup ----------------
  setupMode() {
    const m = this.cfg.match, auto = !!this.opts.autotest;
    const playerOpts = { id: 0, name: "You", team: 0, isPlayer: true, color: this.cfg.player.color, skin: this.cfg.player.skin, health: this.cfg.player.health, model: this.cfg.player.model };
    if (this.mode === "zombies") {
      this.player = this.addFighter(playerOpts, this.world.towns[0] ? new THREE.Vector3(this.world.towns[0].x, 0, this.world.towns[0].z) : this.world.randomLand());
      for (let i = 1; i < (m.teamSize || 1); i++) this.addBot(i, 0, this.player.pos.clone().add(new THREE.Vector3(i * 2, 0, 2)));
      this.wave = 0; this.waveTimer = 4;
      const start = this.weaponDefs[this.cfg.startWeapon || "ar"] || this.cfg.weapons[0];
      for (const f of this.fighters) { f.give(start); f.ammo[start.ammo] = 240; f.give(this.weaponDefs.pistol || start); f.ammo[(this.weaponDefs.pistol || start).ammo] = 90; f.current = start.slot; }
      if (auto) initBrain(this.player, this);
      return;
    }
    const total = clamp(m.players || 50, 2, 100);
    const ts = Math.max(1, m.teamSize || 1);
    const plane = this.mode === "battle_royale" && m.planeDrop !== false && (!auto || this.opts.plane);
    this.player = this.addFighter(playerOpts, plane ? V() : this.spawnPoint());
    for (let i = 1; i < total; i++) this.addBot(i, Math.floor(i / ts), plane ? V() : this.spawnPoint());
    if (this.mode === "deathmatch" || this.mode === "custom") {
      if (this.mode === "deathmatch") m.respawn = true;
      const start = this.mode === "custom" ? this.weaponDefs[this.cfg.startWeapon] : this.weaponDefs[this.cfg.startWeapon || "ar"] || this.cfg.weapons[0];
      if (start) for (const f of this.fighters) this.arm(f, start);
    }
    if (auto && !plane) { // automatic test: everyone starts armed on the ground, the player is driven by a bot brain
      for (const f of this.fighters) this.arm(f, this.cfg.weapons[Math.floor(this.rand() * this.cfg.weapons.length)]);
      initBrain(this.player, this);
    }
    if (auto && plane) initBrain(this.player, this);
    if (this.mode === "battle_royale") this.zone = new Zone(this);
    if (plane) this.startPlane();
  }

  arm(f, def) { f.give(def); f.ammo[def.ammo] = (f.ammo[def.ammo] || 0) + def.mag * 4; }

  spawnPoint() {
    const s = this.world.spawnSpots;
    return (s.length && this.rand() < 0.6 ? s[Math.floor(this.rand() * s.length)].clone() : this.world.randomLand());
  }

  addFighter(o, pos) {
    const f = new Fighter(this, o);
    f.pos.copy(pos); f.pos.y = this.world.height(pos.x, pos.z);
    f.yaw = this.rand() * Math.PI * 2;
    this.fighters.push(f);
    return f;
  }

  addBot(i, team, pos, zombie = false) {
    const z = this.cfg.zombies;
    const teamColor = team === 0 ? this.cfg.player.color : `hsl(${(team * 47) % 360},45%,38%)`;
    const b = this.addFighter({ id: i, name: zombie ? "Zombie" : BOT_NAMES[i % BOT_NAMES.length] + (i >= BOT_NAMES.length ? i : ""), team: zombie ? "z" : team,
      isZombie: zombie, color: zombie ? z.color : teamColor, skin: zombie ? "#9fb88a" : "#d9a77c", health: zombie ? z.health : 100 }, pos);
    initBrain(b, this);
    return b;
  }

  sameTeam(a, b) { return a.team === b.team && !(this.mode === "deathmatch" && (this.cfg.match.teamSize || 1) === 1); }

  spawnLoot() {
    const per = this.cfg.lootPerBuilding ?? 4;
    for (const b of this.world.buildings)
      for (let i = 0; i < per; i++) this.dropItem(this.rollItem(), new THREE.Vector3(b.x + (this.rand() - 0.5) * (b.w - 1.5), 0, b.z + (this.rand() - 0.5) * (b.d - 1.5)));
    for (let i = 0; i < 40; i++) this.dropItem(this.rollItem(), this.world.randomLand());
  }

  rollItem() {
    const t = pickWeighted(this.cfg.loot, this.rand);
    if (t.kind === "weapon") { const w = this.cfg.weapons[Math.floor(this.rand() * this.cfg.weapons.length)]; return { kind: "weapon", def: w, name: w.name, ammo: w.mag * 2 }; }
    if (t.kind === "ammo") { const w = this.cfg.weapons[Math.floor(this.rand() * this.cfg.weapons.length)]; return { kind: "ammo", ammoType: w.ammo, amount: t.amount || 30, name: `${w.ammo} ammo` }; }
    return { ...t, name: t.name || t.kind };
  }

  dropItem(item, pos) {
    const colors = { weapon: "#222", ammo: "#c8a400", heal: "#e8e8e8", armor: "#3a5f8a", helmet: "#4a6a3a" };
    const g = item.kind === "weapon" ? new THREE.BoxGeometry(0.15, 0.15, 0.9) : new THREE.BoxGeometry(0.4, 0.3, 0.4);
    const mesh = new THREE.Mesh(g, new THREE.MeshLambertMaterial({ color: colors[item.kind] || "#fff", emissive: item.kind === "heal" ? "#550000" : "#000" }));
    if (item.kind === "heal") { const cross = new THREE.Mesh(new THREE.BoxGeometry(0.42, 0.1, 0.1), new THREE.MeshBasicMaterial({ color: "#d00" })); cross.position.y = 0.16; mesh.add(cross); }
    pos.y = this.world.height(pos.x, pos.z) + 0.35;
    mesh.position.copy(pos);
    this.scene.add(mesh);
    item.mesh = mesh;
    this.loot.push(item);
    return item;
  }

  nearestLoot(p, r, kind) {
    let best = null, bd = r * r;
    for (const it of this.loot) { if (kind && it.kind !== kind) continue; const d = it.mesh.position.distanceToSquared(p); if (d < bd) { bd = d; best = it; } }
    return best;
  }

  /** Picks up what's at hand. For bots and auto-pickup: everything useful; for the player's button: the nearest item. */
  tryPickup(f, onlyAuto = false) {
    let got = false;
    for (const it of [...this.loot]) {
      if (it.mesh.position.distanceToSquared(f.pos) > 4.5) continue;
      if (onlyAuto && it.kind === "weapon") continue;
      if (!this.takeItem(f, it)) continue;
      got = true;
      if (f.isPlayer) { this.sound.pickup(); this.hud.toast(`Picked up ${it.name}`); }
      if (f.isPlayer && !onlyAuto) break;
    }
    return got;
  }

  takeItem(f, it) {
    switch (it.kind) {
      case "weapon": {
        if (Object.values(f.slots).some(w => w && w.def.id === it.def.id)) { f.ammo[it.def.ammo] = (f.ammo[it.def.ammo] || 0) + (it.ammo || 0); break; }
        const old = f.give(it.def);
        f.ammo[it.def.ammo] = (f.ammo[it.def.ammo] || 0) + (it.ammo || 0);
        if (old) this.dropItem({ kind: "weapon", def: old.def, name: old.def.name, ammo: old.mag }, f.pos.clone().add(new THREE.Vector3(1, 0, 0)));
        break;
      }
      case "ammo": f.ammo[it.ammoType] = (f.ammo[it.ammoType] || 0) + it.amount; break;
      case "heal": if (f.heals.length >= 8) return false; f.heals.push({ name: it.name, amount: it.amount, time: it.time }); break;
      case "armor": if (f.armor >= it.amount) return false; f.armor = it.amount; break;
      case "helmet": if (f.helmet >= it.amount) return false; f.helmet = it.amount; break;
      default: return false;
    }
    this.scene.remove(it.mesh);
    this.loot.splice(this.loot.indexOf(it), 1);
    return true;
  }

  spawnCars() {
    const n = this.cfg.vehicles?.count ?? 0;
    for (let i = 0; i < n; i++) {
      const t = this.world.towns[i % Math.max(1, this.world.towns.length)];
      let p = t ? new THREE.Vector3(t.x + (this.rand() - 0.5) * (t.r * 2 + 30), 0, t.z + (this.rand() - 0.5) * (t.r * 2 + 30)) : this.world.randomLand();
      if (this.world.height(p.x, p.z) < this.world.water + 1 || this.world.blocked(p.x, p.z, 2.5)) p = this.world.randomLand();
      this.cars.push(new Car(this, p));
    }
  }

  // ---------------- plane & parachutes ----------------
  startPlane() {
    const a = this.rand() * Math.PI * 2, h = this.world.half * 1.15, off = (this.rand() - 0.5) * this.world.half * 0.6;
    const nx = -Math.sin(a), nz = Math.cos(a);
    this.plane = {
      from: new THREE.Vector3(Math.cos(a) * h + nx * off, 320, Math.sin(a) * h + nz * off),
      to: new THREE.Vector3(-Math.cos(a) * h + nx * off, 320, -Math.sin(a) * h + nz * off),
      t: 0, dur: 42, mesh: makePlane(),
    };
    this.scene.add(this.plane.mesh);
    for (const f of this.fighters) { f.state = "plane"; f.jumpAt = 0.12 + this.rand() * 0.75; }
    this.hud.toast("Tap JUMP to leave the plane", 4);
  }

  updatePlane(dt) {
    const p = this.plane; if (!p) return;
    p.t += dt / p.dur;
    const pos = V().lerpVectors(p.from, p.to, Math.min(1, p.t));
    p.mesh.position.copy(pos);
    p.mesh.lookAt(p.to);
    for (const f of this.fighters) {
      if (f.state !== "plane") continue;
      f.pos.copy(pos);
      if (p.t >= 1 || ((!f.isPlayer || this.opts.autotest) && p.t >= f.jumpAt)) this.jumpOut(f);
    }
    if (p.t >= 1.2) { this.scene.remove(p.mesh); this.plane = null; }
  }

  jumpOut(f) {
    f.state = "fall"; f.chuteOpen = false;
    if (f.isPlayer) f.pitch = -0.75; // look down at the island while falling
    f.pos.y -= 4;
    f.vel.set(0, 0, 0);
    if (!f.isPlayer || this.opts.autotest) {
      const s = this.world.spawnSpots;
      f.landAt = s.length ? s[Math.floor(this.rand() * s.length)].clone() : this.world.randomLand();
    }
  }

  updateFall(f, dt, inp) {
    const ground = this.world.height(f.pos.x, f.pos.z);
    const above = f.pos.y - ground;
    if (!f.chuteOpen && above < 110) f.chuteOpen = true;
    let dir = V();
    if (f.isPlayer && inp) {
      f.yaw -= inp.look.x; f.pitch = clamp(f.pitch - inp.look.y, -1.3, 0.6);
      const fx = -Math.sin(f.yaw), fz = -Math.cos(f.yaw);
      dir.set(fx * -inp.move.y + Math.cos(f.yaw) * inp.move.x, 0, fz * -inp.move.y - Math.sin(f.yaw) * inp.move.x);
    } else if (f.landAt) {
      dir.subVectors(f.landAt, f.pos).setY(0);
      const d = dir.length(); dir.normalize().multiplyScalar(Math.min(1, d / 30));
      f.yaw = Math.atan2(-dir.x, -dir.z) || f.yaw;
    }
    const hs = f.chuteOpen ? 11 : 32, vs = f.chuteOpen ? -7 : -48;
    f.vel.x += (dir.x * hs - f.vel.x) * Math.min(1, dt * 2);
    f.vel.z += (dir.z * hs - f.vel.z) * Math.min(1, dt * 2);
    f.vel.y = vs;
    f.pos.addScaledVector(f.vel, dt);
    if (f.pos.y <= ground + 0.05) {
      f.pos.y = ground; f.state = "ground"; f.vel.set(0, 0, 0); f.chuteOpen = false;
      this.world.resolve(f.pos, f.radius);
      if (f.isPlayer) this.hud.toast("Landed! Find weapons inside buildings", 3);
    }
  }

  // ---------------- shooting ----------------
  fire(f, extraDeg = 0) {
    if (!f.alive || f.cooldown > 0 || f.reloading > 0 || f.state !== "ground" || f.vehicle) return false;
    const w = f.weapon;
    if (f.healing > 0) f.healing = 0;
    const o = f.eye(V()), dir = f.aimDir(V());
    if (!w) { // fists
      f.cooldown = 0.5;
      const hit = this.findHit(f, o, dir, 1.9);
      if (hit?.fighter) this.applyHit(f, hit.fighter, 14, false, hit.point);
      return true;
    }
    if (w.mag <= 0) { if (!f.reload()) { f.current = f.bestSlot() || f.current; } else if (f.isPlayer) this.sound.reload(); return false; }
    w.mag--; f.cooldown = 60 / w.def.rpm; f.recoil = Math.min(1, f.recoil + 0.35);
    this.stats.shots++;
    if (f.isPlayer && this.cfg.camera !== "first" && !this.scoped()) {
      // Third person: the bullet goes where the crosshair points (from the camera), starting at the gun.
      const cd = this.camera.getWorldDirection(V());
      const camO = this.camera.position.clone();
      const along = Math.max(0, V().subVectors(o, camO).dot(cd));
      o.copy(camO).addScaledVector(cd, along + 0.3); dir.copy(cd);
    }
    const moving = Math.hypot(f.vel.x, f.vel.z) > 1;
    const deg = w.def.spread * (f.isPlayer ? (this.aiming ? 0.45 : 1) * (moving ? 1.6 : 1) : 0.5) * (f.crouch ? 0.7 : 1) + extraDeg + f.recoil * (w.def.auto ? (f.isPlayer ? 1.2 : 0.4) : 0);
    const dist = this.player ? f.pos.distanceTo(this.player.pos) : 0;
    this.sound.shot(w.def.id, f.isPlayer ? 0 : dist);
    f.heardAt = this.time; // bots hear gunfire; the minimap shows shots within 70 m of the player
    for (let i = 0; i < (w.def.pellets || 1); i++) {
      const d = spreadDir(dir, deg, this.rand);
      const hit = this.findHit(f, o, d, w.def.range);
      const end = hit ? hit.point : o.clone().addScaledVector(d, w.def.range);
      if (dist < 250 || f.isPlayer) this.tracer(f.eye(V()).addScaledVector(f.aimDir(V()), 0.6), end);
      if (hit?.fighter) {
        const fall = hit.t > w.def.range * 0.6 ? 0.65 : 1;
        this.applyHit(f, hit.fighter, w.def.damage * fall, hit.head, hit.point);
      }
    }
    if (w.mag === 0) f.reload();
    return true;
  }

  findHit(f, o, d, range) {
    const wd = this.world.raycast(o, d, range);
    let best = null, bt = Math.min(range, wd);
    for (const g of this.fighters) {
      if (g === f || !g.alive || g.state !== "ground") continue;
      if (g.pos.distanceToSquared(o) > (bt + 2) ** 2) continue;
      const h = g.hitTest(o, d, bt);
      if (h && h.t < bt) { bt = h.t; best = { fighter: g, head: h.head, t: h.t }; }
    }
    for (const c of this.cars) {
      const h = c.hitTest(o, d, bt); if (h >= 0 && h < bt) { bt = h; best = null; }
    }
    if (!best && bt >= range) return null;
    return { ...(best || {}), t: bt, point: o.clone().addScaledVector(d, bt) };
  }

  applyHit(from, to, dmg, head, point) {
    if (this.sameTeam(from, to) && from !== to) return;
    const dealt = to.damage(dmg, from, head);
    this.stats.hits++;
    if (from.isPlayer) { this.hud.hitMarker(head, !to.alive); this.sound.hit(); this.hud.damageNumber(point, Math.round(dealt), head); }
    if (to.isPlayer) { this.sound.hurt(); this.hud.hurtFrom(from.pos); }
    to.lastHitBy = from; to.lastHitAt = this.time;
  }

  onHit(target, from) { if (target.isPlayer) { this.sound.hurt(); this.hud.hurtFrom(from.pos); } }

  tracer(a, b) {
    let t = this.tracers.find(t => !t.line.visible);
    if (!t) {
      const g = new THREE.BufferGeometry().setFromPoints([V(), V()]);
      const line = new THREE.Line(g, new THREE.LineBasicMaterial({ color: 0xffe9a0, transparent: true }));
      this.scene.add(line); t = { line, life: 0 }; this.tracers.push(t);
    }
    const p = t.line.geometry.attributes.position;
    p.setXYZ(0, a.x, a.y, a.z); p.setXYZ(1, b.x, b.y, b.z); p.needsUpdate = true;
    t.line.geometry.computeBoundingSphere();
    t.line.visible = true; t.life = 0.07;
  }

  onDeath(f, by) {
    this.stats.kills += by ? 1 : 0;
    const how = by ? (by.weapon?.def.name || "fists") : (this.zone ? "the zone" : "");
    this.hud.feed(`${by ? by.name : ""} ${by ? "⟶" : "💀"} ${f.name}${how ? " (" + how + ")" : ""}`, by?.isPlayer || f.isPlayer);
    if (by?.isPlayer) { this.sound.kill(); this.hud.toast(`You eliminated ${f.name}`, 1.6); }
    // Drop the loot box: guns, ammo, heals.
    if (!f.isZombie) {
      for (const w of Object.values(f.slots)) if (w) this.dropItem({ kind: "weapon", def: w.def, name: w.def.name, ammo: w.mag }, f.pos.clone().add(new THREE.Vector3(this.rand() - 0.5, 0, this.rand() - 0.5)));
      for (const [type, n] of Object.entries(f.ammo)) if (n > 0) this.dropItem({ kind: "ammo", ammoType: type, amount: n, name: `${type} ammo` }, f.pos.clone().add(new THREE.Vector3(this.rand() - 0.5, 0, this.rand() - 0.5)));
      for (const h of f.heals) this.dropItem({ kind: "heal", ...h }, f.pos.clone().add(new THREE.Vector3(this.rand() - 0.5, 0, this.rand() - 0.5)));
    }
    this.custom.onKill?.(f, by, this);
    if (f.isPlayer) this.stats.deaths++;
    if (this.cfg.match.respawn && this.mode === "deathmatch") setTimeout(() => this.respawn(f), 3000);
    if (f.isZombie) setTimeout(() => { f.remove(); this.fighters.splice(this.fighters.indexOf(f), 1); }, 4000);
    if (f.vehicle) f.vehicle.exit(f);
  }

  respawn(f) {
    if (this.over) return;
    f.alive = true; f.health = f.maxHealth; f.armor = 0; f.helmet = 0; f.slots = {}; f.ammo = {}; f.heals = [];
    this.arm(f, this.weaponDefs[this.cfg.startWeapon || "ar"] || this.cfg.weapons[0]);
    f.pos.copy(this.spawnPoint()); f.pos.y = this.world.height(f.pos.x, f.pos.z); f.state = "ground";
    if (f.ai) f.ai.target = null;
  }

  scoped() { const w = this.player.weapon; return this.aiming && w && w.def.zoom >= 3; }

  // ---------------- every frame ----------------
  update(dt) {
    this.time += dt;
    this.stats.frames++;
    const inp = this.input.read();
    this.frameActions = inp.actions; // buttons pressed this frame (custom.js can read its own: game.frameActions.has("x"))
    if (inp.actions.has("pause")) this.hud.togglePause();
    if (this.hud.paused) return;
    this.updatePlane(dt);
    const P = this.player;
    if (P.alive && !this.opts.autotest) this.updatePlayer(P, dt, inp);
    for (const f of this.fighters) {
      f.cooldown = Math.max(0, f.cooldown - dt);
      f.recoil = Math.max(0, f.recoil - dt * 2.5);
      if (f.reloading > 0) { f.reloading -= dt; if (f.reloading <= 0) { f.reloading = 0; f.finishReload(); } }
      if (f.healing > 0) { f.healing -= dt; if (f.healing <= 0 && f.healItem) { f.health = Math.min(f.maxHealth, f.health + f.healItem.amount); f.healItem = null; } }
      if (!f.alive) { f.updateMesh(dt); continue; }
      if (f.state === "plane") continue;
      if (f.state === "fall") { this.updateFall(f, dt, f.isPlayer && !this.opts.autotest ? inp : null); f.updateMesh(dt); continue; }
      if (f.ai && (!f.isPlayer || this.opts.autotest)) { updateBot(this, f, dt); this.physics(f, dt); if (!f.isZombie && f.ai.think > 0.25) this.tryPickup(f); }
      if (this.zone) this.zone.hurt(f, dt);
      const far = f.pos.distanceToSquared(P.pos) > (this.cfg.map.fogFar || 420) ** 2;
      f.mesh.visible = !far;
      if (!far) f.updateMesh(dt);
    }
    for (const c of this.cars) c.update(dt, c.driver === P ? inp : null);
    for (const it of this.loot) { it.mesh.rotation.y += dt * 1.5; }
    for (const t of this.tracers) if (t.line.visible) { t.life -= dt; t.line.material.opacity = Math.max(0, t.life / 0.07); if (t.life <= 0) t.line.visible = false; }
    if (this.zone) this.zone.update(dt);
    if (this.mode === "zombies") this.updateWaves(dt);
    this.updateCamera(dt);
    this.world.followSun(P.pos);
    this.custom.onUpdate?.(this, dt);
    this.checkEnd();
    this.hud.update(dt);
  }

  updatePlayer(P, dt, inp) {
    const a = inp.actions;
    if (P.state === "plane") { if (a.has("jump") || a.has("pick")) this.jumpOut(P); this.lookOnly(P, inp); return; }
    if (P.state === "fall") return;
    if (a.has("map")) this.hud.toggleMap();
    if (a.has("car")) {
      if (P.vehicle) P.vehicle.exit(P);
      else { const c = this.cars.find(c => !c.driver && c.pos.distanceTo(P.pos) < 4); if (c) c.enter(P); }
    }
    if (P.vehicle) { this.lookOnly(P, inp); return; }
    this.lookOnly(P, inp);
    if (a.has("aim")) this.aiming = !this.aiming;
    if (a.has("crouch")) P.crouch = !P.crouch;
    if (a.has("reload") && P.reload()) this.sound.reload();
    if (a.has("heal") && P.startHeal()) this.hud.toast(`Using ${P.healItem.name}…`, P.healItem.time);
    for (const s of [1, 2, 3]) if (a.has("slot" + s) && P.slots[s]) { P.current = P.current === s ? 0 : s; P.reloading = 0; this.aiming = false; }
    if (a.has("pick")) this.tryPickup(P);
    if (this.cfg.player.autoPickup) this.tryPickup(P, true);
    if (a.has("jump") && P.onGround) { P.vel.y = this.cfg.player.jump; P.crouch = false; }
    const c = this.cfg.player;
    let speed = inp.sprint && !this.aiming ? c.sprint : c.speed;
    if (P.crouch) speed = c.crouchSpeed;
    if (this.aiming) speed *= 0.6;
    if (P.healing > 0) speed *= 0.35;
    const mx = inp.move.x, my = inp.move.y, ml = Math.min(1, Math.hypot(mx, my));
    const sin = Math.sin(P.yaw), cos = Math.cos(P.yaw);
    const fx = -sin * -my + cos * mx, fz = -cos * -my - sin * mx;
    const n = Math.hypot(fx, fz) || 1;
    P.vel.x = fx / n * speed * ml; P.vel.z = fz / n * speed * ml;
    this.physics(P, dt);
    const w = P.weapon;
    if (inp.fire && (!w || w.def.auto || !this.prevFire)) this.fire(P);
    if (this.cfg.player.autoFireOnAim && this.aiming) this.fire(P);
    this.prevFire = inp.fire;
  }

  lookOnly(P, inp) {
    const zoom = this.aiming && P.weapon ? P.weapon.def.zoom : 1;
    P.yaw -= inp.look.x / zoom; P.pitch = clamp(P.pitch - inp.look.y / zoom, -1.25, 1.25);
  }

  physics(f, dt) {
    f.vel.y -= 18 * dt;
    f.pos.addScaledVector(f.vel, dt);
    const g = this.world.height(f.pos.x, f.pos.z);
    const water = this.world.water - 1.1;
    if (g < water) { // swimming
      f.pos.y = Math.max(f.pos.y, water); f.vel.y = Math.max(0, f.vel.y); f.onGround = true;
      f.vel.x *= 0.55; f.vel.z *= 0.55;
    } else if (f.pos.y <= g) { f.pos.y = g; f.vel.y = Math.max(0, f.vel.y); f.onGround = true; }
    else f.onGround = f.pos.y - g < 0.05;
    this.world.resolve(f.pos, f.radius);
  }

  updateCamera(dt) {
    const P = this.player, cam = this.camera;
    // High up (plane, parachute) the fog moves away so the whole island can be seen to pick a landing spot.
    const fog = this.scene.fog, far = this.cfg.map.fogFar || 420;
    const alt = Math.max(0, cam.position.y - Math.max(this.world.water, this.world.height(cam.position.x, cam.position.z)) - 20);
    fog.far = far + alt * 3; fog.near = 60 + alt * 1.2;
    const car = P.vehicle;
    const scoped = this.scoped();
    const fov = this.baseFov / (this.aiming && P.weapon ? Math.min(P.weapon.def.zoom, scoped ? P.weapon.def.zoom : 1.5) : 1);
    if (Math.abs(cam.fov - fov) > 0.1) { cam.fov += (fov - cam.fov) * Math.min(1, dt * 12); cam.updateProjectionMatrix(); }
    if (this.plane && P.state === "plane") {
      const p = this.plane.mesh.position;
      cam.position.set(p.x - Math.sin(P.yaw) * -40, p.y + 14, p.z - Math.cos(P.yaw) * -40);
      cam.lookAt(p.x, p.y - 70, p.z); return;
    }
    const eye = P.eye(V());
    if (car) eye.copy(car.pos).setY(car.pos.y + 2);
    const first = (this.cfg.camera === "first" || scoped) && !car;
    let back = car ? 9 : this.aiming ? 1.5 : P.state === "fall" ? 7 : 3.0;
    let side = car || P.state === "fall" ? 0 : this.aiming ? 0.55 : 0.7;
    const look = P.aimDir(V());
    if (first) { cam.position.copy(eye); cam.lookAt(eye.clone().add(look)); P.mesh.visible = false; return; }
    const right = V().set(Math.cos(P.yaw), 0, -Math.sin(P.yaw));
    const want = eye.clone().addScaledVector(look, -back).addScaledVector(right, side).add(V().set(0, car ? 1.5 : 0.35, 0));
    const d = V().subVectors(want, eye); const len = d.length(); d.normalize();
    const hit = this.world.raycast(eye, d, len);
    if (hit !== Infinity) want.copy(eye).addScaledVector(d, Math.max(0.3, hit - 0.25));
    const gy = this.world.height(want.x, want.z) + 0.3; if (want.y < gy) want.y = gy;
    cam.position.lerp(want, Math.min(1, dt * 18));
    cam.lookAt(eye.clone().addScaledVector(right, side).addScaledVector(look, 20));
  }

  updateWaves(dt) {
    const alive = this.fighters.filter(f => f.isZombie && f.alive).length;
    if (alive > 0) return;
    this.waveTimer -= dt;
    if (this.waveTimer > 0) return;
    this.wave++;
    if (this.wave > this.cfg.match.zombieWaves) return;
    this.waveTimer = 6;
    this.hud.toast(`Wave ${this.wave}`, 2.5); this.sound.alarm();
    const n = this.cfg.zombies.perWave + (this.wave - 1) * 4;
    for (let i = 0; i < n; i++) {
      const a = this.rand() * Math.PI * 2, r = 45 + this.rand() * 35;
      const p = this.player.pos.clone().add(new THREE.Vector3(Math.cos(a) * r, 0, Math.sin(a) * r));
      const z = this.addBot(1000 + this.wave * 100 + i, "z", p, true);
      z.maxHealth = z.health = this.cfg.zombies.health * (1 + this.wave * 0.12);
    }
  }

  aliveTeams() {
    const t = new Set(); for (const f of this.fighters) if (f.alive && !f.isZombie) t.add(f.team); return t;
  }

  checkEnd() {
    if (this.over) return;
    const P = this.player;
    let result = null;
    if (this.mode === "battle_royale") {
      if (!P.alive && !this.fighters.some(f => f.alive && f.team === P.team)) result = "lose";
      else if (this.aliveTeams().size === 1 && this.fighters.some(f => f.alive && f.state === "ground")) result = P.alive || this.fighters.some(f => f.alive && f.team === P.team) ? "win" : "lose";
    } else if (this.mode === "deathmatch") {
      const top = this.fighters.reduce((a, b) => (b.kills > a.kills ? b : a));
      if (top.kills >= this.cfg.match.killsToWin) result = top === P || this.sameTeam(top, P) ? "win" : "lose";
    } else if (this.mode === "zombies") {
      if (!this.fighters.some(f => f.alive && !f.isZombie)) result = "lose";
      else if (this.wave > this.cfg.match.zombieWaves) result = "win";
    }
    if (result) this.finish(result);
  }

  /** Ends the match: "win" or "lose" (custom.js may call this, e.g. for its own goals in mode "custom"). */
  finish(result) {
    if (this.over) return;
    this.over = true; this.result = result; this.hud.end(result); this.custom.onEnd?.(this, result);
  }

  rank() { return this.fighters.filter(f => f.alive && !f.isZombie).length + (this.player.alive ? 0 : 1); }

  start() {
    const loop = () => {
      const dt = Math.min(0.05, this.clock.getDelta());
      try { this.update(dt); this.renderer.render(this.scene, this.camera); }
      catch (e) { window.__arinError?.(e); throw e; }
      this.raf = requestAnimationFrame(loop);
    };
    loop();
  }
}

// ---------------- the safe zone ----------------
class Zone {
  constructor(game) {
    this.game = game;
    const r = game.world.half * 0.98;
    this.cur = { x: 0, z: 0, r }; this.next = { x: 0, z: 0, r }; this.from = { ...this.cur };
    this.phase = -1; this.timer = 0; this.shrinking = false; this.active = false; this.dps = 0.5;
    const g = new THREE.CylinderGeometry(1, 1, 1, 96, 1, true);
    this.wall = new THREE.Mesh(g, new THREE.MeshBasicMaterial({ color: 0x3aa0ff, transparent: true, opacity: 0.22, side: THREE.DoubleSide, depthWrite: false }));
    this.wall.scale.set(r, 600, r); this.wall.position.y = 100;
    game.scene.add(this.wall);
    this.nextPhase();
  }
  nextPhase() {
    const ph = this.game.cfg.zone.phases;
    this.phase++;
    if (this.phase >= ph.length) { this.active = true; return; }
    const p = ph[this.phase];
    const nr = this.game.world.half * p.radius;
    const maxOff = Math.max(0, this.cur.r - nr) * 0.9, a = this.game.rand() * Math.PI * 2, o = Math.sqrt(this.game.rand()) * maxOff;
    this.next = { x: this.cur.x + Math.cos(a) * o, z: this.cur.z + Math.sin(a) * o, r: nr };
    this.timer = p.wait; this.shrinking = false; this.active = true;
    this.game.hud.toast(`Safe zone ${this.phase + 1} marked — ${Math.round(p.wait)}s until it closes`, 3);
  }
  update(dt) {
    const ph = this.game.cfg.zone.phases; if (this.phase >= ph.length) return;
    // The first zone waits until everyone is on the ground.
    if (this.phase === 0 && !this.shrinking && (this.game.plane || this.game.fighters.some(f => f.alive && f.state !== "ground"))) return;
    const p = ph[this.phase];
    this.timer -= dt;
    if (!this.shrinking && this.timer <= 0) { this.shrinking = true; this.timer = p.shrink; this.from = { ...this.cur }; this.dps = p.dps; this.game.sound.alarm(); this.game.hud.toast("The zone is closing!", 2.5); }
    if (this.shrinking) {
      const k = 1 - Math.max(0, this.timer) / p.shrink;
      this.cur.x = this.from.x + (this.next.x - this.from.x) * k; this.cur.z = this.from.z + (this.next.z - this.from.z) * k; this.cur.r = this.from.r + (this.next.r - this.from.r) * k;
      if (this.timer <= 0) this.nextPhase();
    }
    this.wall.position.set(this.cur.x, 100, this.cur.z); this.wall.scale.set(Math.max(0.5, this.cur.r), 600, Math.max(0.5, this.cur.r));
  }
  outside(p) { return Math.hypot(p.x - this.cur.x, p.z - this.cur.z) > this.cur.r; }
  hurt(f, dt) {
    if (!f.alive || f.state !== "ground" || !this.outside(f.pos)) return;
    f.zoneAcc = (f.zoneAcc || 0) + this.dps * dt;
    if (f.zoneAcc >= 1) { const n = Math.floor(f.zoneAcc); f.zoneAcc -= n; f.health -= n; if (f.health <= 0) { f.health = 0; f.die(null); } }
  }
  timeText() { return `${this.shrinking ? "Closing" : "Next zone"} ${Math.max(0, Math.ceil(this.timer))}s`; }
}

// ---------------- vehicles ----------------
class Car {
  constructor(game, p) {
    this.game = game; this.pos = p.clone(); this.pos.y = game.world.height(p.x, p.z);
    this.yaw = game.rand() * Math.PI * 2; this.speed = 0; this.driver = null; this.health = 300;
    const g = new THREE.Group();
    const body = new THREE.Mesh(new THREE.BoxGeometry(2, 0.8, 4.2), new THREE.MeshLambertMaterial({ color: game.cfg.vehicles.color }));
    body.position.y = 0.8; g.add(body);
    const cab = new THREE.Mesh(new THREE.BoxGeometry(1.8, 0.7, 2), new THREE.MeshLambertMaterial({ color: "#2b3a4a" }));
    cab.position.set(0, 1.5, 0.2); g.add(cab);
    this.wheels = [];
    for (const [x, z] of [[-1, 1.4], [1, 1.4], [-1, -1.4], [1, -1.4]]) {
      const w = new THREE.Mesh(new THREE.CylinderGeometry(0.42, 0.42, 0.3, 10), new THREE.MeshLambertMaterial({ color: "#111" }));
      w.rotation.z = Math.PI / 2; w.position.set(x, 0.42, z); g.add(w); this.wheels.push(w);
    }
    g.traverse(o => { if (o.isMesh) o.castShadow = game.quality.shadows; });
    game.scene.add(g); this.mesh = g;
  }
  enter(f) { this.driver = f; f.vehicle = this; this.game.hud.toast("Driving — joystick to steer, CAR to get out", 2.5); }
  exit(f) {
    this.driver = null; f.vehicle = null;
    const side = new THREE.Vector3(Math.cos(this.yaw), 0, -Math.sin(this.yaw)).multiplyScalar(2.4);
    f.pos.copy(this.pos).add(side); f.pos.y = this.game.world.height(f.pos.x, f.pos.z);
    this.game.world.resolve(f.pos, f.radius);
  }
  hitTest(o, d, max) {
    const ox = o.x - this.pos.x, oz = o.z - this.pos.z, A = d.x * d.x + d.z * d.z; if (A < 1e-9) return -1;
    const B = 2 * (ox * d.x + oz * d.z), C = ox * ox + oz * oz - 1.8 * 1.8, D = B * B - 4 * A * C; if (D < 0) return -1;
    const t = (-B - Math.sqrt(D)) / (2 * A); if (t < 0 || t > max) return -1;
    const y = o.y + d.y * t - this.pos.y; return y > 0 && y < 2 ? t : -1;
  }
  update(dt, inp) {
    const max = this.game.cfg.vehicles.speed;
    if (inp) {
      const throttle = -inp.move.y, steer = inp.move.x;
      this.speed += throttle * (throttle * this.speed < 0 ? 30 : 14) * dt;
      this.yaw -= steer * dt * 1.8 * clamp(this.speed / 8, -1, 1);
      if (inp.actions.has("car")) this.exit(this.driver);
    }
    this.speed *= 1 - dt * (inp ? 0.25 : 1.5);
    this.speed = clamp(this.speed, -max * 0.35, max);
    const fx = -Math.sin(this.yaw), fz = -Math.cos(this.yaw);
    this.pos.x += fx * this.speed * dt; this.pos.z += fz * this.speed * dt;
    const before = this.pos.clone();
    if (this.game.world.resolve(this.pos, 1.5, 2) && Math.abs(this.speed) > 3) { this.speed *= -0.3; if (this.driver) this.driver.damage(Math.abs(this.speed) * 0.4, null, false); }
    const h = this.game.world.height(this.pos.x, this.pos.z);
    if (h < this.game.world.water - 1) { this.pos.copy(before); this.speed = 0; }
    this.pos.y = h;
    // Run over anyone in front at speed.
    if (Math.abs(this.speed) > 7) for (const f of this.game.fighters) {
      if (!f.alive || f === this.driver || f.state !== "ground" || f.vehicle) continue;
      if (f.pos.distanceToSquared(this.pos) < 5.5) { this.game.applyHit(this.driver || f, f, Math.abs(this.speed) * 4, false, f.pos.clone()); f.pos.addScaledVector(new THREE.Vector3(fx, 0, fz), 2); }
    }
    const n = this.game.world.normalAt(this.pos.x, this.pos.z);
    this.mesh.position.copy(this.pos);
    this.mesh.quaternion.setFromUnitVectors(new THREE.Vector3(0, 1, 0), n).multiply(new THREE.Quaternion().setFromAxisAngle(new THREE.Vector3(0, 1, 0), this.yaw));
    for (const w of this.wheels) w.rotation.x += this.speed * dt / 0.42;
    if (this.driver) { this.driver.pos.copy(this.pos); this.driver.yaw += angleDiff(this.driver.yaw, this.yaw) * Math.min(1, dt * 3); }
  }
}

function makePlane() {
  const g = new THREE.Group(), m = new THREE.MeshLambertMaterial({ color: "#d8d8d8" });
  const body = new THREE.Mesh(new THREE.CylinderGeometry(2.2, 1.6, 26, 10), m); body.rotation.x = Math.PI / 2; g.add(body);
  const wing = new THREE.Mesh(new THREE.BoxGeometry(36, 0.4, 5), m); wing.position.z = -1; g.add(wing);
  const tail = new THREE.Mesh(new THREE.BoxGeometry(0.4, 6, 4), m); tail.position.set(0, 3, -11); g.add(tail);
  // lookAt points +Z at the target, so the nose is +Z.
  body.position.z = 0; tail.position.z = -11;
  return g;
}

function spreadDir(dir, deg, r) {
  if (deg <= 0) return dir.clone();
  const a = (deg * Math.PI / 180) * Math.sqrt(r()), t = r() * Math.PI * 2;
  const up = Math.abs(dir.y) > 0.9 ? new THREE.Vector3(1, 0, 0) : new THREE.Vector3(0, 1, 0);
  const u = new THREE.Vector3().crossVectors(dir, up).normalize(), v = new THREE.Vector3().crossVectors(dir, u);
  return dir.clone().multiplyScalar(Math.cos(a)).addScaledVector(u, Math.sin(a) * Math.cos(t)).addScaledVector(v, Math.sin(a) * Math.sin(t)).normalize();
}

function pickQuality(q) {
  const mobile = matchMedia("(pointer: coarse)").matches;
  if (q === "auto") q = mobile ? "medium" : "high";
  const dpr = devicePixelRatio || 1;
  return {
    low:    { name: "low", ratio: Math.min(dpr, 0.85), shadows: false, aa: false, terrainSeg: 96, density: 0.45 },
    medium: { name: "medium", ratio: Math.min(dpr, 1.25), shadows: false, aa: false, terrainSeg: 140, density: 0.75 },
    high:   { name: "high", ratio: Math.min(dpr, 2), shadows: true, aa: true, terrainSeg: 200, density: 1 },
  }[q] || { name: "medium", ratio: 1, shadows: false, aa: false, terrainSeg: 140, density: 0.75 };
}
