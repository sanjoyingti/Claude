// The world: island terrain, water, sky, towns with enterable buildings, trees, rocks,
// plus collision (push-out) and ray casts used by bullets, bots' eyes and cameras.
import * as THREE from "../lib/three.bundle.js";
import { makeNoise, rng, clamp, lerp } from "./util.js";

const CELL = 16;

export class World {
  constructor(scene, cfg, quality) {
    this.scene = scene;
    this.cfg = cfg;
    this.size = cfg.map.size;
    this.half = this.size / 2;
    this.rand = rng(cfg.map.seed || 1);
    this.noise = makeNoise(cfg.map.seed || 1);
    this.water = cfg.map.waterLevel || 0;
    this.grid = new Map();
    this.colliders = [];
    this.towns = [];
    this.buildings = [];
    this.spawnSpots = [];
    this.quality = quality;
    this.planTowns();
    this.buildSky();
    this.buildTerrain();
    this.buildWater();
    this.buildBuildings();
    this.buildTrees();
    this.buildRocks();
  }

  // ---------- height ----------
  rawHeight(x, z) {
    const d = Math.hypot(x, z) / this.half;
    const n = this.noise(x / 230 + 11, z / 230 - 7);
    const hills = Math.pow(clamp(n * 0.5 + 0.55, 0, 1), 1.6) * 48 * (this.cfg.map.hilliness ?? 1);
    const island = 1 - smooth(0.72, 1.0, d);
    return (3.5 + hills) * island - (1 - island) * 10;
  }

  height(x, z) {
    let h = this.rawHeight(x, z);
    for (const t of this.towns) {
      const d = Math.hypot(x - t.x, z - t.z);
      if (d < t.r + 18) h = lerp(t.y, h, smooth(t.r, t.r + 18, d));
    }
    return h;
  }

  normalAt(x, z) {
    const e = 1.5;
    const hx = this.height(x + e, z) - this.height(x - e, z);
    const hz = this.height(x, z + e) - this.height(x, z - e);
    return new THREE.Vector3(-hx, 2 * e, -hz).normalize();
  }

  randomLand(minH = 1.2, tries = 60) {
    for (let i = 0; i < tries; i++) {
      const x = (this.rand() - 0.5) * this.size * 0.85, z = (this.rand() - 0.5) * this.size * 0.85;
      if (this.height(x, z) > this.water + minH && !this.blocked(x, z, 1.2)) return new THREE.Vector3(x, this.height(x, z), z);
    }
    return new THREE.Vector3(0, this.height(0, 0), 0);
  }

  planTowns() {
    const n = this.cfg.map.towns ?? 6;
    for (let i = 0; i < n * 8 && this.towns.length < n; i++) {
      const a = this.rand() * Math.PI * 2, r = Math.sqrt(this.rand()) * this.half * 0.62;
      const x = Math.cos(a) * r, z = Math.sin(a) * r;
      if (this.rawHeight(x, z) < this.water + 3) continue;
      if (this.towns.some(t => Math.hypot(t.x - x, t.z - z) < 120)) continue;
      this.towns.push({ x, z, r: 34 + this.rand() * 18, y: this.rawHeight(x, z), name: TOWN_NAMES[this.towns.length % TOWN_NAMES.length] });
    }
  }

  // ---------- visuals ----------
  buildSky() {
    const c = this.cfg.map.colors;
    this.scene.background = new THREE.Color(c.sky);
    this.scene.fog = new THREE.Fog(c.fog, 60, this.cfg.map.fogFar || 420);
    const hemi = new THREE.HemisphereLight(0xdfefff, 0x5a5040, 1.15);
    this.scene.add(hemi);
    const sun = new THREE.DirectionalLight(0xfff2dd, 1.6);
    sun.position.set(120, 200, 60);
    if (this.quality.shadows) {
      sun.castShadow = true;
      sun.shadow.mapSize.set(1024, 1024);
      const s = 70; Object.assign(sun.shadow.camera, { left: -s, right: s, top: s, bottom: -s, near: 10, far: 500 });
    }
    this.scene.add(sun, sun.target);
    this.sun = sun;
  }

  followSun(p) {
    this.sun.position.set(p.x + 120, p.y + 200, p.z + 60);
    this.sun.target.position.copy(p);
  }

  buildTerrain() {
    const c = this.cfg.map.colors;
    const seg = this.quality.terrainSeg;
    const ext = this.size * 1.4;
    const g = new THREE.PlaneGeometry(ext, ext, seg, seg);
    g.rotateX(-Math.PI / 2);
    const pos = g.attributes.position;
    const col = new Float32Array(pos.count * 3);
    const grass = new THREE.Color(c.grass), sand = new THREE.Color(c.sand), rock = new THREE.Color(c.rock), tmp = new THREE.Color();
    for (let i = 0; i < pos.count; i++) {
      const x = pos.getX(i), z = pos.getZ(i), h = this.height(x, z);
      pos.setY(i, h);
      const v = this.noise(x / 18, z / 18) * 0.08;
      if (h < this.water + 1.6) tmp.copy(sand);
      else if (h > 34) tmp.copy(rock);
      else tmp.copy(grass).lerp(rock, clamp((h - 22) / 14, 0, 1));
      tmp.offsetHSL(0, 0, v);
      col.set([tmp.r, tmp.g, tmp.b], i * 3);
    }
    g.setAttribute("color", new THREE.BufferAttribute(col, 3));
    g.computeVertexNormals();
    const m = new THREE.Mesh(g, new THREE.MeshLambertMaterial({ vertexColors: true }));
    m.receiveShadow = this.quality.shadows;
    this.scene.add(m);
    this.terrain = m;
  }

  buildWater() {
    const g = new THREE.PlaneGeometry(this.size * 6, this.size * 6);
    g.rotateX(-Math.PI / 2);
    const m = new THREE.Mesh(g, new THREE.MeshLambertMaterial({ color: this.cfg.map.colors.water, transparent: true, opacity: 0.86 }));
    m.position.y = this.water;
    this.scene.add(m);
  }

  // ---------- buildings (walls are real colliders, one door each) ----------
  buildBuildings() {
    const c = this.cfg.map.colors;
    const walls = [], roofs = [];
    const per = this.cfg.map.buildingsPerTown ?? 9;
    for (const t of this.towns) {
      for (let i = 0, tries = 0; i < per && tries < per * 10; tries++) {
        const a = this.rand() * Math.PI * 2, r = 6 + this.rand() * (t.r - 6);
        const x = t.x + Math.cos(a) * r, z = t.z + Math.sin(a) * r;
        const w = 8 + this.rand() * 7, d = 7 + this.rand() * 6, h = this.rand() < 0.3 ? 6.5 : 3.6;
        if (this.buildings.some(b => Math.abs(b.x - x) < (b.w + w) / 2 + 4 && Math.abs(b.z - z) < (b.d + d) / 2 + 4)) continue;
        const y = this.height(x, z) - 0.2;
        const door = Math.floor(this.rand() * 4);
        const b = { x, z, w, d, h, y, door, town: t };
        this.buildings.push(b);
        i++;
        const T = 0.3, gap = 1.8;
        b.wallsStart = walls.length;
        const side = (cx, cz, sx, sz, hasDoor, alongX) => {
          if (!hasDoor) { walls.push([cx, cz, sx, sz]); return; }
          const len = alongX ? sx : sz, part = (len - gap) / 2, o = (len - part) / 2;
          if (alongX) { walls.push([cx - o, cz, part, sz]); walls.push([cx + o, cz, part, sz]); }
          else { walls.push([cx, cz - o, sx, part]); walls.push([cx, cz + o, sx, part]); }
          walls.push([cx, cz, alongX ? gap : sx, alongX ? sz : gap, 2.4]); // lintel above the door (no collider)
        };
        side(x, z - d / 2, w, T, door === 0, true);
        side(x, z + d / 2, w, T, door === 1, true);
        side(x - w / 2, z, T, d, door === 2, false);
        side(x + w / 2, z, T, d, door === 3, false);
        b.wallsEnd = walls.length;
        roofs.push([x, z, w + 0.6, d + 0.6, y + h]);
        for (let k = 0; k < 4; k++) this.spawnSpots.push(new THREE.Vector3(x + (this.rand() - 0.5) * (w - 2), y + 0.2, z + (this.rand() - 0.5) * (d - 2)));
        for (let k = b.wallsStart; k < b.wallsEnd; k++) {
          const [cx, cz, sx, sz, lintel] = walls[k];
          if (lintel !== undefined) continue;
          this.addBox(cx - sx / 2, cx + sx / 2, y - 1, y + h, cz - sz / 2, cz + sz / 2, "wall");
        }
      }
    }
    // draw
    const box = new THREE.BoxGeometry(1, 1, 1);
    const wallMesh = new THREE.InstancedMesh(box, new THREE.MeshLambertMaterial({ color: c.wall }), Math.max(1, walls.length));
    const roofMesh = new THREE.InstancedMesh(box, new THREE.MeshLambertMaterial({ color: c.roof }), Math.max(1, roofs.length));
    const m = new THREE.Matrix4(), q = new THREE.Quaternion(), s = new THREE.Vector3(), p = new THREE.Vector3();
    let wi = 0, bi = 0;
    for (const b of this.buildings) {
      for (let k = b.wallsStart; k < b.wallsEnd; k++) {
        const [cx, cz, sx, sz, lintel] = walls[k];
        if (lintel !== undefined) { p.set(cx, b.y + lintel + (b.h - lintel) / 2, cz); s.set(sx, Math.max(0.1, b.h - lintel), sz); }
        else { p.set(cx, b.y - 1 + (b.h + 1) / 2, cz); s.set(sx, b.h + 1, sz); }
        m.compose(p, q, s); wallMesh.setMatrixAt(wi++, m);
      }
      const r = roofs[bi++];
      p.set(r[0], r[4] + 0.2, r[1]); s.set(r[2], 0.4, r[3]);
      m.compose(p, q, s); roofMesh.setMatrixAt(bi - 1, m);
    }
    wallMesh.count = wi;
    for (const im of [wallMesh, roofMesh]) { im.castShadow = this.quality.shadows; im.receiveShadow = this.quality.shadows; this.scene.add(im); }
  }

  buildTrees() {
    const c = this.cfg.map.colors;
    const n = Math.round((this.cfg.map.trees ?? 1200) * this.quality.density);
    const trunkG = new THREE.CylinderGeometry(0.25, 0.35, 1, 6); trunkG.translate(0, 0.5, 0);
    const crownG = new THREE.ConeGeometry(1, 1, 7); crownG.translate(0, 0.5, 0);
    const trunks = new THREE.InstancedMesh(trunkG, new THREE.MeshLambertMaterial({ color: c.trunk }), n);
    const crowns = new THREE.InstancedMesh(crownG, new THREE.MeshLambertMaterial({ color: c.leaves }), n);
    const m = new THREE.Matrix4(), q = new THREE.Quaternion(), s = new THREE.Vector3(), p = new THREE.Vector3();
    let k = 0;
    for (let i = 0; i < n * 3 && k < n; i++) {
      const x = (this.rand() - 0.5) * this.size * 0.95, z = (this.rand() - 0.5) * this.size * 0.95;
      const y = this.height(x, z);
      if (y < this.water + 1.8 || y > 38) continue;
      if (this.towns.some(t => Math.hypot(t.x - x, t.z - z) < t.r + 4)) continue;
      const h = 5 + this.rand() * 6;
      p.set(x, y - 0.3, z); s.set(1, h * 0.45, 1); m.compose(p, q, s); trunks.setMatrixAt(k, m);
      p.set(x, y + h * 0.3, z); s.set(1.8 + this.rand(), h * 0.8, 1.8 + this.rand()); m.compose(p, q, s); crowns.setMatrixAt(k, m);
      this.addCircle(x, z, 0.45, y - 1, y + h, "tree");
      k++;
    }
    trunks.count = crowns.count = k;
    for (const im of [trunks, crowns]) { im.castShadow = this.quality.shadows; this.scene.add(im); }
  }

  buildRocks() {
    const n = Math.round((this.cfg.map.rocks ?? 200) * this.quality.density);
    const g = new THREE.DodecahedronGeometry(1, 0);
    const im = new THREE.InstancedMesh(g, new THREE.MeshLambertMaterial({ color: this.cfg.map.colors.rock }), n);
    const m = new THREE.Matrix4(), q = new THREE.Quaternion(), s = new THREE.Vector3(), p = new THREE.Vector3(), e = new THREE.Euler();
    let k = 0;
    for (let i = 0; i < n * 3 && k < n; i++) {
      const x = (this.rand() - 0.5) * this.size * 0.95, z = (this.rand() - 0.5) * this.size * 0.95;
      const y = this.height(x, z);
      if (y < this.water + 0.5 || this.towns.some(t => Math.hypot(t.x - x, t.z - z) < t.r + 3)) continue;
      const r = 0.8 + this.rand() * 2.2;
      e.set(this.rand() * 3, this.rand() * 3, this.rand() * 3); q.setFromEuler(e);
      p.set(x, y + r * 0.2, z); s.set(r, r * 0.8, r); m.compose(p, q, s); im.setMatrixAt(k++, m);
      this.addCircle(x, z, r * 0.85, y - 1, y + r, "rock");
    }
    im.count = k;
    im.castShadow = this.quality.shadows;
    this.scene.add(im);
  }

  // ---------- collision ----------
  key(cx, cz) { return cx * 73856093 ^ cz * 19349663; }
  cellsFor(minX, maxX, minZ, maxZ, fn) {
    for (let cx = Math.floor(minX / CELL); cx <= Math.floor(maxX / CELL); cx++)
      for (let cz = Math.floor(minZ / CELL); cz <= Math.floor(maxZ / CELL); cz++) fn(this.key(cx, cz));
  }
  insert(c, minX, maxX, minZ, maxZ) {
    this.colliders.push(c);
    this.cellsFor(minX, maxX, minZ, maxZ, k => { let a = this.grid.get(k); if (!a) this.grid.set(k, a = []); a.push(c); });
  }
  addBox(minX, maxX, minY, maxY, minZ, maxZ, type) { this.insert({ box: true, minX, maxX, minY, maxY, minZ, maxZ, type }, minX, maxX, minZ, maxZ); }
  addCircle(x, z, r, minY, maxY, type) { this.insert({ box: false, x, z, r, minY, maxY, type }, x - r, x + r, z - r, z + r); }

  near(x, z, r, out) {
    out.length = 0;
    const seen = this._seen || (this._seen = new Set()); seen.clear();
    this.cellsFor(x - r, x + r, z - r, z + r, k => { const a = this.grid.get(k); if (a) for (const c of a) if (!seen.has(c)) { seen.add(c); out.push(c); } });
    return out;
  }

  blocked(x, z, r) {
    for (const c of this.near(x, z, r, this._tmp || (this._tmp = []))) {
      if (c.box) { const px = clamp(x, c.minX, c.maxX), pz = clamp(z, c.minZ, c.maxZ); if ((x - px) ** 2 + (z - pz) ** 2 < r * r) return true; }
      else if ((x - c.x) ** 2 + (z - c.z) ** 2 < (r + c.r) ** 2) return true;
    }
    return false;
  }

  /** Pushes a body (feet at p.y, height h) out of walls, trees and rocks. Returns true when it hit something. */
  resolve(p, r, h = 1.8) {
    let hit = false;
    for (const c of this.near(p.x, p.z, r + 1, this._tmp2 || (this._tmp2 = []))) {
      if (p.y > c.maxY || p.y + h < c.minY) continue;
      if (c.box) {
        const px = clamp(p.x, c.minX, c.maxX), pz = clamp(p.z, c.minZ, c.maxZ);
        let dx = p.x - px, dz = p.z - pz; const d2 = dx * dx + dz * dz;
        if (d2 >= r * r) continue;
        hit = true;
        if (d2 > 1e-6) { const d = Math.sqrt(d2); p.x = px + dx / d * r; p.z = pz + dz / d * r; }
        else {
          const l = p.x - c.minX, rr = c.maxX - p.x, t = p.z - c.minZ, b = c.maxZ - p.z, m = Math.min(l, rr, t, b);
          if (m === l) p.x = c.minX - r; else if (m === rr) p.x = c.maxX + r; else if (m === t) p.z = c.minZ - r; else p.z = c.maxZ + r;
        }
      } else {
        const dx = p.x - c.x, dz = p.z - c.z, d = Math.hypot(dx, dz), m = r + c.r;
        if (d >= m) continue;
        hit = true;
        if (d > 1e-6) { p.x = c.x + dx / d * m; p.z = c.z + dz / d * m; } else p.x += m;
      }
    }
    const lim = this.size * 0.6;
    p.x = clamp(p.x, -lim, lim); p.z = clamp(p.z, -lim, lim);
    return hit;
  }

  /** Distance along the ray to the first wall, tree, rock or the ground (Infinity when nothing within max). */
  raycast(o, d, max) {
    let best = max;
    const seen = this._rs || (this._rs = new Set()); seen.clear();
    const step = CELL * 0.5;
    for (let t = 0; t <= max + step && t < best + step; t += step) {
      const x = o.x + d.x * t, z = o.z + d.z * t;
      const a = this.grid.get(this.key(Math.floor(x / CELL), Math.floor(z / CELL)));
      if (!a) continue;
      for (const c of a) {
        if (seen.has(c)) continue; seen.add(c);
        const hit = c.box ? rayBox(o, d, c) : rayCyl(o, d, c);
        if (hit >= 0 && hit < best) best = hit;
      }
    }
    // the ground
    const gstep = 1.5;
    for (let t = 0; t < best; t += gstep) {
      const y = o.y + d.y * t, x = o.x + d.x * t, z = o.z + d.z * t;
      if (y < this.height(x, z)) { best = Math.max(0, t - gstep * 0.5); break; }
    }
    return best >= max ? Infinity : best;
  }

  canSee(a, b) {
    const d = new THREE.Vector3().subVectors(b, a); const len = d.length(); if (len < 0.01) return true;
    d.divideScalar(len);
    return this.raycast(a, d, len - 0.4) === Infinity;
  }

  inBuilding(p) {
    for (const b of this.buildings) if (Math.abs(p.x - b.x) < b.w / 2 && Math.abs(p.z - b.z) < b.d / 2) return b;
    return null;
  }
}

function smooth(a, b, x) { const t = clamp((x - a) / (b - a), 0, 1); return t * t * (3 - 2 * t); }
function rayBox(o, d, c) {
  let tmin = -Infinity, tmax = Infinity;
  for (const [oo, dd, mn, mx] of [[o.x, d.x, c.minX, c.maxX], [o.y, d.y, c.minY, c.maxY], [o.z, d.z, c.minZ, c.maxZ]]) {
    if (Math.abs(dd) < 1e-9) { if (oo < mn || oo > mx) return -1; continue; }
    let t1 = (mn - oo) / dd, t2 = (mx - oo) / dd; if (t1 > t2) [t1, t2] = [t2, t1];
    tmin = Math.max(tmin, t1); tmax = Math.min(tmax, t2); if (tmin > tmax) return -1;
  }
  return tmax < 0 ? -1 : Math.max(0, tmin);
}
function rayCyl(o, d, c) {
  const ox = o.x - c.x, oz = o.z - c.z;
  const A = d.x * d.x + d.z * d.z; if (A < 1e-9) return -1;
  const B = 2 * (ox * d.x + oz * d.z), C = ox * ox + oz * oz - c.r * c.r;
  const disc = B * B - 4 * A * C; if (disc < 0) return -1;
  const t = (-B - Math.sqrt(disc)) / (2 * A); if (t < 0) return C < 0 ? 0 : -1;
  const y = o.y + d.y * t; return y >= c.minY && y <= c.maxY ? t : -1;
}

const TOWN_NAMES = ["Harbor", "Old Mill", "Red Ridge", "Pine Hollow", "Stonegate", "Lakeside", "Sunfield", "Crow Point", "Iron Yard", "Fisher Bay"];
