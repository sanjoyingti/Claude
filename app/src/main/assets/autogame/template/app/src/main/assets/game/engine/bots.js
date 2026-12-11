// Bot brains: look for enemies they can actually see, loot, stay in the safe zone, fight with
// reaction time and aim error that depend on difficulty, heal, reload, get unstuck. Zombies just hunt.
import * as THREE from "../lib/three.bundle.js";
import { angleDiff, clamp } from "./util.js";

const tmpA = new THREE.Vector3(), tmpB = new THREE.Vector3();

export function initBrain(bot, game) {
  bot.ai = { target: null, goal: null, think: Math.random() * 0.5, react: 0, strafe: Math.random() < 0.5 ? -1 : 1, strafeT: 0,
    stuck: 0, last: bot.pos.clone(), skill: clamp(game.cfg.match.botDifficulty + (Math.random() - 0.5) * 0.3, 0.05, 1) };
}

export function updateBot(game, bot, dt) {
  const ai = bot.ai, cfg = game.cfg;
  ai.think -= dt;
  // Far from the player: think less often (keeps 100 fighters cheap on phones).
  const far = game.player ? bot.pos.distanceTo(game.player.pos) > 220 : false;
  if (ai.think <= 0) {
    ai.think = (far ? 0.9 : 0.3) + Math.random() * 0.2;
    think(game, bot);
  }
  let speed = bot.isZombie ? cfg.zombies.speed : cfg.player.speed * 0.92;
  let move = tmpA.set(0, 0, 0);
  const t = ai.target;
  if (t && t.alive) {
    tmpB.subVectors(t.pos, bot.pos);
    const d = tmpB.length();
    const wantYaw = Math.atan2(-tmpB.x, -tmpB.z);
    // Turn towards the target; once nearly on it, track it with a small aim error that depends on skill.
    const off = angleDiff(bot.yaw, wantYaw);
    if (Math.abs(off) > 0.15) bot.yaw += off * Math.min(1, dt * (5 + ai.skill * 8));
    else { if (!ai.aimOff || Math.random() < dt * 2) ai.aimOff = (Math.random() - 0.5) * (1 - ai.skill) * 0.05; bot.yaw = wantYaw + ai.aimOff; }
    const eye = bot.eye(tmpA.clone()), te = t.eye(new THREE.Vector3());
    bot.pitch = Math.atan2(te.y - 0.3 - eye.y, Math.hypot(te.x - eye.x, te.z - eye.z));
    if (bot.isZombie) {
      move.copy(tmpB).setY(0).normalize();
      if (d < 1.6) { ai.react -= dt; if (ai.react <= 0) { ai.react = 0.9; t.damage(cfg.zombies.damage, bot, false); game.onHit?.(t, bot); } }
    } else {
      const w = bot.weapon;
      const range = w ? w.def.range * 0.8 : 2;
      ai.strafeT -= dt; if (ai.strafeT <= 0) { ai.strafeT = 0.6 + Math.random() * 1.4; ai.strafe = -ai.strafe; bot.crouch = Math.random() < 0.25 * ai.skill; }
      const side = new THREE.Vector3(-tmpB.z, 0, tmpB.x).normalize().multiplyScalar(ai.strafe);
      if (d > range) move.copy(tmpB).setY(0).normalize();
      else move.copy(side).multiplyScalar(0.7).addScaledVector(tmpB.setY(0).normalize(), d < 8 ? -0.4 : 0);
      ai.react -= dt;
      if (w && ai.visible && ai.react <= 0 && d < w.def.range && Math.abs(angleDiff(bot.yaw, wantYaw)) < 0.05 + 0.4 / Math.max(2, d)) {
        if (w.mag <= 0) { if (!bot.reload()) bot.current = bot.bestSlot(); }
        else {
          const errDeg = (1 - ai.skill) * 0.9 + d * 0.002;
          if (game.fire(bot, errDeg)) {
            ai.burst = (ai.burst || 0) + 1;
            if (!w.def.auto) ai.react = 60 / w.def.rpm + 0.25 + (1 - ai.skill) * 0.5;
            else if (ai.burst >= 3 + Math.floor(ai.skill * 5)) { ai.burst = 0; ai.react = 0.3 + Math.random() * 0.3; }
          }
        }
      }
    }
  } else if (ai.goal) {
    const way = waypoint(game, bot, ai.goal);
    tmpB.subVectors(way, bot.pos).setY(0);
    const d = way === ai.goal ? tmpB.length() : 99;
    // No progress towards the goal for a while: give it up.
    const gd = Math.hypot(ai.goal.x - bot.pos.x, ai.goal.z - bot.pos.z);
    if (ai.best === undefined || gd < ai.best - 0.5) { ai.best = gd; ai.since = 0; } else if ((ai.since += dt) > 6) { ai.goal = null; ai.best = undefined; }
    if (!ai.goal) {}
    else if (d < 1.5) { ai.goal = null; ai.best = undefined; if (game.tryPickup(bot)) ai.think = 0; }
    else {
      move.copy(tmpB).normalize();
      const wantYaw = Math.atan2(-move.x, -move.z);
      bot.yaw += angleDiff(bot.yaw, wantYaw) * Math.min(1, dt * 5);
      bot.pitch *= 0.9;
      if (!bot.isZombie && d > 40) speed = cfg.player.sprint * 0.9;
    }
    bot.crouch = false;
  }
  if (!t && bot.health < bot.maxHealth * 0.6 && bot.heals.length) bot.startHeal();
  if (bot.healing > 0) speed *= 0.3;
  if (bot.crouch) speed = Math.min(speed, cfg.player.crouchSpeed);
  bot.vel.x = move.x * speed; bot.vel.z = move.z * speed;
  // Stuck against a wall: pick a way round.
  ai.stuck = bot.pos.distanceToSquared(ai.last) < (speed * dt * 0.2) ** 2 && move.lengthSq() > 0 ? ai.stuck + dt : 0;
  ai.last.copy(bot.pos);
  if (ai.stuck > 0.8) {
    ai.stuck = 0;
    const a = Math.random() * Math.PI * 2;
    ai.goal = bot.pos.clone().add(new THREE.Vector3(Math.cos(a) * 8, 0, Math.sin(a) * 8));
    if (bot.onGround && !bot.isZombie) bot.vel.y = game.cfg.player.jump;
  }
}

function think(game, bot) {
  const ai = bot.ai;
  // 1) Enemies in sight.
  let best = null, bestD = bot.isZombie ? 400 : 60 + ai.skill * 90;
  const eye = bot.eye(new THREE.Vector3());
  for (const f of game.fighters) {
    if (!f.alive || f === bot || f.state !== "ground" || game.sameTeam(f, bot)) continue;
    if (bot.isZombie && f.isZombie) continue;
    const d = f.pos.distanceTo(bot.pos);
    if (d >= bestD) continue;
    if (bot.isZombie || game.world.canSee(eye, f.eye(new THREE.Vector3()))) { best = f; bestD = d; }
  }
  // Remember who shot us, even out of sight for a moment.
  ai.visible = !!best;
  const z0 = game.zone, inDanger = z0 && z0.active && z0.outside(bot.pos);
  // Who shot us is chased for a few seconds even out of sight — unless the zone is hurting us.
  if (!best && !inDanger && bot.lastHitBy?.alive && game.time - (bot.lastHitAt || 0) < 4 && bot.lastHitBy.pos.distanceTo(bot.pos) < 120) best = bot.lastHitBy;
  if (best && best !== ai.target) ai.react = 0.25 + (1 - ai.skill) * 0.9 + Math.random() * 0.3;
  ai.target = best;
  if (bot.isZombie) { if (!best) ai.goal = game.player?.pos.clone() || null; return; }
  if (best) return;
  // 2) No usable gun: loot.  3) Outside the next safe zone: run in.  4) Otherwise roam between buildings.
  const armed = Object.values(bot.slots).some(w => w && (w.mag > 0 || (bot.ammo[w.def.ammo] || 0) > 0));
  if (bot.weapon && bot.weapon.mag === 0) bot.reload();
  const z = game.zone;
  const urgent = z && z.active && (z.outside(bot.pos) || (z.shrinking && Math.hypot(bot.pos.x - z.next.x, bot.pos.z - z.next.z) > z.next.r));
  if (!armed && !urgent) {
    const gun = game.nearestLoot(bot.pos, 90, "weapon");
    if (gun) { ai.goal = gun.mesh.position.clone(); return; }
  }
  if (z && z.active) {
    const dz = Math.hypot(bot.pos.x - z.next.x, bot.pos.z - z.next.z);
    if (dz > z.next.r * 0.85) {
      const a = Math.atan2(bot.pos.z - z.next.z, bot.pos.x - z.next.x), r = z.next.r * 0.5 * Math.random();
      ai.goal = new THREE.Vector3(z.next.x + Math.cos(a) * r, 0, z.next.z + Math.sin(a) * r);
      return;
    }
  }
  // Late game (small zone or few left) or gunfire heard close by: go after the nearest enemy.
  const few = game.fighters.filter(f => f.alive && !f.isZombie).length <= 6;
  if (armed && ((z && z.active && z.cur.r < 120) || few || Math.random() < 0.15)) {
    let prey = null, pd = few || (z && z.cur.r < 120) ? 400 : 70;
    for (const f of game.fighters) {
      if (!f.alive || f === bot || f.state !== "ground" || game.sameTeam(f, bot)) continue;
      const heard = f.heardAt && game.time - f.heardAt < 3;
      if (!(few || (z && z.cur.r < 120) || heard)) continue;
      const d = f.pos.distanceTo(bot.pos);
      if (d < pd) { pd = d; prey = f; }
    }
    if (prey) { ai.goal = prey.pos.clone(); return; }
  }
  if (!ai.goal) {
    const item = game.nearestLoot(bot.pos, armed ? 25 : 90, armed ? null : "weapon");
    if (item) ai.goal = item.mesh.position.clone();
    else {
      const spots = game.world.spawnSpots;
      const s = spots.length && Math.random() < 0.7 ? spots[Math.floor(Math.random() * spots.length)] : game.world.randomLand();
      if (!z || !z.active || Math.hypot(s.x - z.next.x, s.z - z.next.z) < z.next.r) ai.goal = s.clone();
      else ai.goal = new THREE.Vector3(z.next.x, 0, z.next.z);
    }
  }
}

// Goals inside a building are reached through its door: outside the door, then just inside, then the goal.
const way1 = new THREE.Vector3();
function waypoint(game, bot, goal) {
  const b = game.world.inBuilding(goal);
  if (!b || game.world.inBuilding(bot.pos) === b) return goal;
  const n = [[0, -1], [0, 1], [-1, 0], [1, 0]][b.door];
  const dx = b.x + n[0] * b.w / 2, dz = b.z + n[1] * b.d / 2;
  const outX = dx + n[0] * 2.2, outZ = dz + n[1] * 2.2;
  if (Math.hypot(bot.pos.x - outX, bot.pos.z - outZ) > 1.2 && !nearDoor(bot, dx, dz, n)) return way1.set(outX, 0, outZ);
  return way1.set(dx - n[0] * 1.5, 0, dz - n[1] * 1.5);
}
function nearDoor(bot, dx, dz, n) {
  // In front of the door (on the outside, lined up with it).
  const ox = bot.pos.x - dx, oz = bot.pos.z - dz, out = ox * n[0] + oz * n[1], side = Math.abs(ox * n[1] - oz * n[0]);
  return out > -0.2 && out < 3 && side < 0.8;
}
