// Fighters (the player, bots, zombies): body, low-poly soldier model, health/armour, weapons and ammo.
import * as THREE from "../lib/three.bundle.js";
import { clamp } from "./util.js";

let modelCache = null;

export class Fighter {
  constructor(game, opts) {
    this.game = game;
    this.id = opts.id;
    this.name = opts.name;
    this.team = opts.team;
    this.isPlayer = !!opts.isPlayer;
    this.isZombie = !!opts.isZombie;
    this.pos = new THREE.Vector3();
    this.vel = new THREE.Vector3();
    this.yaw = 0; this.pitch = 0;
    this.maxHealth = opts.health ?? 100;
    this.health = this.maxHealth;
    this.armor = 0; this.helmet = 0;
    this.alive = true;
    this.kills = 0;
    this.radius = 0.4;
    this.crouch = false;
    this.onGround = false;
    this.slots = {};            // slot -> weapon state
    this.current = 0;           // slot in hand (0 = fists)
    this.ammo = {};             // ammo type -> rounds
    this.heals = [];            // { name, amount, time }
    this.cooldown = 0; this.reloading = 0; this.healing = 0; this.healItem = null;
    this.recoil = 0;
    this.vehicle = null;
    this.state = opts.state || "ground"; // plane | fall | ground
    this.lastHitBy = null;
    this.walkPhase = Math.random() * 6;
    this.mesh = makeSoldier(opts.color, opts.skin, this.isZombie);
    game.scene.add(this.mesh);
    if (opts.model) this.loadModel(opts.model);
  }

  get weapon() { return this.slots[this.current] || null; }
  eye(out = new THREE.Vector3()) { return out.set(this.pos.x, this.pos.y + (this.crouch ? 1.15 : 1.6), this.pos.z); }
  aimDir(out = new THREE.Vector3()) {
    const cp = Math.cos(this.pitch);
    return out.set(-Math.sin(this.yaw) * cp, Math.sin(this.pitch), -Math.cos(this.yaw) * cp);
  }

  give(def) {
    const w = { def, mag: def.mag };
    const slot = this.slots[def.slot] && def.slot === 1 && !this.slots[3] ? 3 : def.slot;
    const old = this.slots[slot];
    this.slots[slot] = w;
    this.current = slot;
    return old;
  }

  bestSlot() {
    let best = 0, score = -1;
    for (const [s, w] of Object.entries(this.slots)) {
      if (!w) continue;
      const has = w.mag > 0 || (this.ammo[w.def.ammo] || 0) > 0;
      const sc = (has ? 1000 : 0) + w.def.damage * w.def.rpm / 60 * Math.min(1, w.def.range / 120);
      if (sc > score) { score = sc; best = +s; }
    }
    return best;
  }

  reload() {
    const w = this.weapon; if (!w || this.reloading > 0 || w.mag >= w.def.mag) return false;
    if ((this.ammo[w.def.ammo] || 0) <= 0) return false;
    this.reloading = w.def.reload;
    return true;
  }

  finishReload() {
    const w = this.weapon; if (!w) return;
    const need = w.def.mag - w.mag, have = this.ammo[w.def.ammo] || 0, n = Math.min(need, have);
    w.mag += n; this.ammo[w.def.ammo] = have - n;
  }

  startHeal() {
    if (this.healing > 0 || !this.heals.length || this.health >= this.maxHealth) return false;
    this.heals.sort((a, b) => (this.maxHealth - this.health > 30 ? b.amount - a.amount : a.amount - b.amount));
    this.healItem = this.heals.shift();
    this.healing = this.healItem.time || 2;
    return true;
  }

  damage(amount, from, headshot) {
    if (!this.alive) return 0;
    let dmg = amount * (headshot ? 2.1 : 1);
    if (headshot && this.helmet > 0) { const a = Math.min(this.helmet, dmg * 0.4); this.helmet -= a; dmg -= a; }
    else if (!headshot && this.armor > 0) { const a = Math.min(this.armor, dmg * 0.45); this.armor -= a; dmg -= a; }
    this.health -= dmg;
    this.healing = 0;
    if (from) { this.lastHitBy = from; this.lastHitAt = this.game.time; }
    if (this.health <= 0) { this.health = 0; this.die(from); }
    return dmg;
  }

  die(by) {
    this.alive = false;
    if (by && by !== this) by.kills++;
    this.game.onDeath(this, by);
  }

  hitTest(o, d, max) {
    // Head (sphere) first, then the body (vertical cylinder).
    const hy = this.pos.y + (this.crouch ? 1.2 : 1.68), hr = 0.2;
    const ox = o.x - this.pos.x, oy = o.y - hy, oz = o.z - this.pos.z;
    const b = ox * d.x + oy * d.y + oz * d.z, c = ox * ox + oy * oy + oz * oz - hr * hr, disc = b * b - c;
    if (disc >= 0) { const t = -b - Math.sqrt(disc); if (t > 0 && t < max) return { t, head: true }; }
    const A = d.x * d.x + d.z * d.z; if (A < 1e-9) return null;
    const r = 0.36, B = 2 * (ox * d.x + oz * d.z), C = ox * ox + oz * oz - r * r, D = B * B - 4 * A * C;
    if (D < 0) return null;
    const t = (-B - Math.sqrt(D)) / (2 * A);
    if (t < 0 || t > max) return null;
    const y = o.y + d.y * t - this.pos.y;
    return y >= 0 && y <= (this.crouch ? 1.05 : 1.5) ? { t, head: false } : null;
  }

  updateMesh(dt) {
    const m = this.mesh;
    m.visible = this.state !== "plane" && !this.vehicle;
    m.position.copy(this.pos);
    if (!this.alive) {
      m.rotation.set(-Math.PI / 2, this.yaw, 0, "YXZ");
      m.position.y += 0.25;
      return;
    }
    m.rotation.set(0, this.yaw, 0);
    const speed = Math.hypot(this.vel.x, this.vel.z);
    const u = m.userData;
    if (u.gltf) { u.mixerUpdate?.(dt, speed); return; }
    this.walkPhase += dt * speed * 1.6;
    const swing = this.onGround ? Math.sin(this.walkPhase) * clamp(speed / 6, 0, 1) * 0.8 : 0.3;
    u.legL.rotation.x = swing; u.legR.rotation.x = -swing;
    const aiming = this.current && this.weapon;
    if (this.isZombie) { u.armL.rotation.x = u.armR.rotation.x = -1.4; }
    else if (aiming) { u.armR.rotation.x = -1.45 + this.recoil * 0.3; u.armL.rotation.x = -1.3; u.armL.rotation.z = 0.5; }
    else { u.armL.rotation.x = -swing * 0.8; u.armR.rotation.x = swing * 0.8; u.armL.rotation.z = 0; }
    u.gun.visible = !!aiming;
    if (aiming) u.gun.material.color.set(this.weapon.def.color || "#333");
    u.body.position.y = this.crouch ? -0.45 : 0;
    u.legL.scale.y = u.legR.scale.y = this.crouch ? 0.5 : 1;
    if (this.state === "fall") { u.legL.rotation.x = 0.6; u.legR.rotation.x = 0.2; u.armL.rotation.z = 1.2; u.armR.rotation.z = -1.2; }
    else u.armR.rotation.z = 0;
    u.chute.visible = this.state === "fall" && this.chuteOpen;
  }

  async loadModel(url) {
    try {
      const T = await import("../lib/three.bundle.js");
      if (!modelCache) modelCache = {};
      if (!modelCache[url]) modelCache[url] = new T.GLTFLoader().loadAsync(url);
      const gltf = await modelCache[url];
      const obj = T.SkeletonUtils.clone(gltf.scene);
      const box = new T.Box3().setFromObject(obj); const h = box.max.y - box.min.y || 1;
      obj.scale.setScalar(1.8 / h); obj.position.y = -box.min.y * (1.8 / h);
      const u = this.mesh.userData;
      u.body.visible = u.legL.visible = u.legR.visible = false;
      this.mesh.add(obj);
      u.gltf = obj;
      if (gltf.animations?.length) {
        const mixer = new T.AnimationMixer(obj);
        const find = re => gltf.animations.find(a => re.test(a.name)) || gltf.animations[0];
        const idle = mixer.clipAction(find(/idle/i)), run = mixer.clipAction(find(/run|walk/i));
        idle.play(); run.play();
        u.mixerUpdate = (dt, speed) => { const k = clamp(speed / 6, 0, 1); run.weight = k; idle.weight = 1 - k; mixer.update(dt); };
      }
    } catch (e) { console.warn("Model failed, using the built-in soldier:", url, e?.message); }
  }

  remove() { this.game.scene.remove(this.mesh); }
}

function makeSoldier(color, skin, zombie) {
  const g = new THREE.Group();
  const cloth = new THREE.MeshLambertMaterial({ color: color || "#556b2f" });
  const skinM = new THREE.MeshLambertMaterial({ color: skin || "#e0b088" });
  const dark = new THREE.MeshLambertMaterial({ color: "#2a2a2a" });
  const box = (w, h, d, m) => new THREE.Mesh(new THREE.BoxGeometry(w, h, d), m);
  const body = new THREE.Group(); g.add(body);
  const torso = box(0.55, 0.62, 0.3, cloth); torso.position.y = 1.2; body.add(torso);
  const vest = box(0.58, 0.4, 0.34, dark); vest.position.y = 1.25; vest.visible = !zombie; body.add(vest);
  const head = box(0.3, 0.3, 0.3, skinM); head.position.y = 1.68; body.add(head);
  const helmet = box(0.34, 0.14, 0.34, dark); helmet.position.y = 1.86; helmet.visible = !zombie; body.add(helmet);
  const limb = (x, y, w, h, m) => { const p = new THREE.Group(); p.position.set(x, y, 0); const b = box(w, h, w, m); b.position.y = -h / 2; p.add(b); return p; };
  const armL = limb(-0.36, 1.48, 0.17, 0.6, cloth), armR = limb(0.36, 1.48, 0.17, 0.6, cloth);
  body.add(armL, armR);
  const legL = limb(-0.14, 0.9, 0.2, 0.9, cloth), legR = limb(0.14, 0.9, 0.2, 0.9, cloth);
  g.add(legL, legR);
  const gun = box(0.08, 0.1, 0.7, new THREE.MeshLambertMaterial({ color: "#333" })); gun.position.set(0, -0.55, -0.25); armR.add(gun);
  const chute = new THREE.Mesh(new THREE.SphereGeometry(2.4, 10, 6, 0, Math.PI * 2, 0, Math.PI / 2.6), new THREE.MeshLambertMaterial({ color: "#e8622c", side: THREE.DoubleSide }));
  chute.position.y = 4.4; chute.visible = false; g.add(chute);
  g.traverse(o => { if (o.isMesh) o.castShadow = true; });
  g.userData = { body, armL, armR, legL, legR, gun, chute };
  return g;
}
