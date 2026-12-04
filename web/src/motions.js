// Procedural motions on the VRM normalized humanoid (T-pose rest, model faces +Z).
// Conventions (radians): left arm points +X in rest, right arm -X.
//  upperArm z: left -1.25 / right +1.25 = arms down at the sides; left +z / right -z raises them.
//  upperArm y: left -a / right +a swings the arm forward.
//  lowerArm y: left -a / right +a bends the elbow forward.
//  upperLeg x: negative = leg forward; lowerLeg x positive = knee bends.
//  spine/chest x positive = lean forward; head x positive = nod down; head y = turn; z = tilt.

const S = Math.sin, C = Math.cos, PI = Math.PI;
const clamp01 = (x) => Math.max(0, Math.min(1, x));
const ease = (x) => { x = clamp01(x); return x * x * (3 - 2 * x); };
// envelope: fades a one-shot motion in and out
const env = (lt, dur, fin = 0.25, fout = 0.35) => Math.min(ease(lt / fin), ease((dur - lt) / fout));
const add = (p, bone, x = 0, y = 0, z = 0) => {
  const b = p.bones[bone] || (p.bones[bone] = [0, 0, 0]);
  b[0] += x; b[1] += y; b[2] += z;
};
const set = (p, bone, x = 0, y = 0, z = 0) => { p.bones[bone] = [x, y, z]; };

// relaxed standing pose with breathing and gentle weight shift
export function restPose(ctx) {
  const t = ctx.t;
  const breathe = S(t * 1.6);
  const sway = S(t * 0.45);
  const p = { bones: {}, hips: [sway * 0.012, 0, 0], fingers: { left: 0.3, right: 0.3 } };
  set(p, 'leftUpperArm', 0, -0.08, -1.22 + breathe * 0.015);
  set(p, 'rightUpperArm', 0, 0.08, 1.22 - breathe * 0.015);
  set(p, 'leftLowerArm', 0, -0.22, 0);
  set(p, 'rightLowerArm', 0, 0.22, 0);
  set(p, 'leftHand', 0, 0, -0.08);
  set(p, 'rightHand', 0, 0, 0.08);
  set(p, 'spine', 0.02 + breathe * 0.01, 0, sway * 0.015);
  set(p, 'chest', breathe * 0.015, 0, 0);
  set(p, 'neck', 0, 0, -sway * 0.01);
  set(p, 'head', 0.03, S(t * 0.3) * 0.04, S(t * 0.37) * 0.03);
  set(p, 'leftUpperLeg', 0, 0, 0.02 - sway * 0.012);
  set(p, 'rightUpperLeg', 0, 0, -0.02 - sway * 0.012);
  set(p, 'leftShoulder', 0, 0, 0); set(p, 'rightShoulder', 0, 0, 0);
  if (ctx.talking) { // small hand gestures and head nods while speaking
    add(p, 'rightLowerArm', 0, 0.35 + S(t * 2.1) * 0.25, 0);
    add(p, 'rightUpperArm', 0, 0.1, -0.08);
    add(p, 'leftLowerArm', 0, -0.2 - S(t * 1.7 + 1) * 0.15, 0);
    add(p, 'head', S(t * 3.1) * 0.03, S(t * 1.3) * 0.05, S(t * 0.9) * 0.04);
    p.fingers.right = 0.15;
  }
  return p;
}

const M = {};

M.idle = { pose() {} };

M.wave = { dur: 3, expr: 'happy', pose(p, c) {
  const e = env(c.lt, 3), w = S(c.lt * 9);
  add(p, 'rightUpperArm', 0, 0.25 * e, -1.45 * e);
  add(p, 'rightLowerArm', 0, -0.22 * e, (-1.35 + w * 0.35) * e);
  add(p, 'rightHand', 0, 0, w * 0.2 * e);
  add(p, 'head', 0, -0.05 * e, 0.1 * e);
  p.fingers.right = 0.05;
} };

M.jump = { dur: 1.6, expr: 'happy', pose(p, c) {
  const lt = c.lt;
  // crouch (0-0.35) -> air (0.35-0.95) -> land (0.95-1.6)
  let crouch = 0, air = 0;
  if (lt < 0.35) crouch = ease(lt / 0.35);
  else if (lt < 0.95) { air = S((lt - 0.35) / 0.6 * PI); crouch = 1 - ease((lt - 0.35) / 0.12); }
  else crouch = S(clamp01((lt - 0.95) / 0.65) * PI) * 0.8;
  p.hips[1] += -0.12 * crouch + 0.42 * air;
  add(p, 'leftUpperLeg', -0.6 * crouch - 0.3 * air); add(p, 'rightUpperLeg', -0.6 * crouch - 0.3 * air);
  add(p, 'leftLowerLeg', 1.1 * crouch + 0.6 * air); add(p, 'rightLowerLeg', 1.1 * crouch + 0.6 * air);
  add(p, 'leftFoot', -0.5 * crouch); add(p, 'rightFoot', -0.5 * crouch);
  add(p, 'spine', 0.3 * crouch);
  add(p, 'leftUpperArm', 0, -0.4 * crouch, 2.3 * air); add(p, 'rightUpperArm', 0, 0.4 * crouch, -2.3 * air);
  p.posStiff = 30; p.stiff = 18;
} };

M.bow = { dur: 2.6, pose(p, c) { // namaste bow
  const e = env(c.lt, 2.6, 0.4, 0.5);
  add(p, 'leftUpperArm', 0, -0.9 * e, 0.35 * e); add(p, 'rightUpperArm', 0, 0.9 * e, -0.35 * e);
  add(p, 'leftLowerArm', 0, -1.55 * e, 0); add(p, 'rightLowerArm', 0, 1.55 * e, 0);
  add(p, 'leftHand', 0, 0, 0.3 * e); add(p, 'rightHand', 0, 0, -0.3 * e);
  add(p, 'spine', 0.35 * e); add(p, 'neck', 0.15 * e); add(p, 'head', 0.25 * e);
  p.fingers.left = p.fingers.right = 0.02;
} };

M.namaste = M.bow;

M.clap = { dur: 3, expr: 'happy', pose(p, c) {
  const e = env(c.lt, 3);
  const k = S(c.lt * 14) * 0.5 + 0.5;
  add(p, 'leftUpperArm', 0, -0.9 * e, 0.4 * e); add(p, 'rightUpperArm', 0, 0.9 * e, -0.4 * e);
  add(p, 'leftLowerArm', 0, (-1.1 - 0.35 * k) * e, 0); add(p, 'rightLowerArm', 0, (1.1 + 0.35 * k) * e, 0);
  p.fingers.left = p.fingers.right = 0.05;
} };

M.laugh = { dur: 3, expr: 'happy', pose(p, c) {
  const e = env(c.lt, 3, 0.15, 0.6);
  const shake = S(c.lt * 18) * e;
  add(p, 'spine', 0.08 * e + shake * 0.03); add(p, 'chest', shake * 0.04);
  add(p, 'head', -0.18 * e + shake * 0.05, 0, 0.12 * e);
  add(p, 'leftShoulder', 0, 0, shake * 0.06); add(p, 'rightShoulder', 0, 0, -shake * 0.06);
  // one hand to the mouth/chest
  add(p, 'rightUpperArm', 0, 0.8 * e, -0.35 * e); add(p, 'rightLowerArm', 0, 1.9 * e, 0);
  p.hips[1] += -Math.abs(shake) * 0.01;
} };

M.giggle = { dur: 2, expr: 'happy', pose(p, c) {
  const e = env(c.lt, 2, 0.1, 0.5);
  add(p, 'head', 0.1 * e, 0.15 * e, 0.12 * e + S(c.lt * 16) * 0.03 * e);
  add(p, 'leftShoulder', 0, 0, 0.12 * e); add(p, 'rightShoulder', 0, 0, -0.12 * e);
} };

M.nod = { dur: 1.6, pose(p, c) { add(p, 'head', S(c.lt * 9) * 0.18 * env(c.lt, 1.6, 0.1, 0.3)); } };
M.no = { dur: 1.6, pose(p, c) { add(p, 'head', 0, S(c.lt * 9) * 0.3 * env(c.lt, 1.6, 0.1, 0.3)); } };

M.think = { dur: 3.5, expr: 'relaxed', pose(p, c) {
  const e = env(c.lt, 3.5);
  add(p, 'rightUpperArm', 0, 0.75 * e, -0.15 * e); add(p, 'rightLowerArm', 0, 2.1 * e, 0);
  add(p, 'rightHand', 0, 0, -0.3 * e);
  add(p, 'leftUpperArm', 0, -0.5 * e, 0); add(p, 'leftLowerArm', 0, -1.4 * e, 0);
  add(p, 'head', -0.1 * e, 0.2 * e, 0.15 * e); p.lookAway = [0.6, 0.4, 0];
} };

M.shy = { dur: 3, expr: 'relaxed', pose(p, c) {
  const e = env(c.lt, 3);
  add(p, 'head', 0.25 * e, -0.25 * e, -0.1 * e);
  add(p, 'leftUpperArm', 0, -0.4 * e, 0.1 * e); add(p, 'rightUpperArm', 0, 0.4 * e, -0.1 * e);
  add(p, 'leftLowerArm', 0, -0.9 * e, 0); add(p, 'rightLowerArm', 0, 0.9 * e, 0);
  add(p, 'leftUpperLeg', 0, 0.12 * e, -0.05 * e);
  p.lookAway = [-0.5, -0.5, 0];
} };

M.heart = { dur: 3, expr: 'happy', pose(p, c) { // heart shape with both hands above the head
  const e = env(c.lt, 3);
  add(p, 'leftUpperArm', 0, -0.2 * e, 2.2 * e); add(p, 'rightUpperArm', 0, 0.2 * e, -2.2 * e);
  add(p, 'leftLowerArm', 0, -1.4 * e, 0); add(p, 'rightLowerArm', 0, 1.4 * e, 0);
  add(p, 'head', 0, 0, 0.12 * e);
} };

M.surprised = { dur: 2, expr: 'surprised', pose(p, c) {
  const e = env(c.lt, 2, 0.08, 0.6);
  add(p, 'spine', -0.08 * e); add(p, 'head', -0.12 * e);
  add(p, 'leftUpperArm', 0, -0.6 * e, 0.6 * e); add(p, 'rightUpperArm', 0, 0.6 * e, -0.6 * e);
  add(p, 'leftLowerArm', 0, -1.2 * e, 0); add(p, 'rightLowerArm', 0, 1.2 * e, 0);
  p.fingers.left = p.fingers.right = 0;
} };

M.sad = { dur: 3.5, expr: 'sad', pose(p, c) {
  const e = env(c.lt, 3.5);
  add(p, 'spine', 0.12 * e); add(p, 'head', 0.3 * e);
  add(p, 'leftShoulder', 0, 0, -0.08 * e); add(p, 'rightShoulder', 0, 0, 0.08 * e);
} };

M.angry = { dur: 3, expr: 'angry', pose(p, c) { // hands on hips
  const e = env(c.lt, 3);
  add(p, 'leftUpperArm', 0, 0.3 * e, 0.7 * e); add(p, 'rightUpperArm', 0, -0.3 * e, -0.7 * e);
  add(p, 'leftLowerArm', 0, 1.6 * e, 0); add(p, 'rightLowerArm', 0, -1.6 * e, 0);
  add(p, 'head', -0.05 * e, 0, 0.08 * e);
} };

M.spin = { dur: 2.2, expr: 'happy', pose(p, c) {
  const k = ease(c.lt / 2.0);
  p.rootY = k * PI * 2;
  const e = env(c.lt, 2.2);
  add(p, 'leftUpperArm', 0, 0, 0.9 * e); add(p, 'rightUpperArm', 0, 0, -0.9 * e);
  p.hips[1] += S(c.lt * PI / 2.2) * 0.04;
} };

M.stretch = { dur: 4, expr: 'relaxed', pose(p, c) {
  const e = env(c.lt, 4, 0.8, 0.8);
  add(p, 'leftUpperArm', 0, 0, 2.4 * e); add(p, 'rightUpperArm', 0, 0, -2.4 * e);
  add(p, 'spine', -0.12 * e, 0, S(c.lt * 1.5) * 0.15 * e); add(p, 'head', -0.25 * e);
} };

M.walk = { dur: 6, pose(p, c) { // walking on the spot
  const e = env(c.lt, 6, 0.5, 0.5), w = c.lt * 5.5;
  add(p, 'leftUpperLeg', -S(w) * 0.45 * e); add(p, 'rightUpperLeg', S(w) * 0.45 * e);
  add(p, 'leftLowerLeg', Math.max(0, S(w + 1.2)) * 0.8 * e); add(p, 'rightLowerLeg', Math.max(0, -S(w + 1.2)) * 0.8 * e);
  add(p, 'leftUpperArm', 0, S(w) * 0.35 * e, 0); add(p, 'rightUpperArm', 0, S(w) * 0.35 * e, 0);
  p.hips[1] += Math.abs(C(w)) * 0.025 * e;
  add(p, 'hips', 0, S(w) * 0.08 * e, 0);
} };

M.kick = { dur: 1.6, expr: 'happy', pose(p, c) {
  const k = S(clamp01(c.lt / 1.4) * PI);
  add(p, 'rightUpperLeg', -1.3 * k); add(p, 'rightLowerLeg', 0.3 * (1 - k));
  add(p, 'leftUpperArm', 0, -0.4 * k, 0.6 * k); add(p, 'rightUpperArm', 0, 0.4 * k, -0.6 * k);
  add(p, 'spine', -0.15 * k);
} };

M.salute = { dur: 2.5, pose(p, c) {
  const e = env(c.lt, 2.5);
  add(p, 'rightUpperArm', 0, 0.3 * e, -1.5 * e); add(p, 'rightLowerArm', 0, 2.2 * e, 0);
  add(p, 'rightHand', 0, 0, 0.2 * e); p.fingers.right = 0;
} };

M.thumbsup = { dur: 2.5, expr: 'happy', pose(p, c) {
  const e = env(c.lt, 2.5);
  add(p, 'rightUpperArm', 0, 0.7 * e, -0.5 * e); add(p, 'rightLowerArm', 0, 1.5 * e, 0);
  p.fingers.right = 1.2 * e;
} };

M.flykiss = { dur: 2.4, expr: 'happy', pose(p, c) { // a friendly flying kiss / goodbye
  const e = env(c.lt, 2.4);
  const out = clamp01((c.lt - 1.0) / 0.5);
  add(p, 'rightUpperArm', 0, (0.8 + out * 0.3) * e, (-0.4 - out * 0.6) * e);
  add(p, 'rightLowerArm', 0, (2.2 - out * 1.5) * e, 0);
  add(p, 'head', 0, 0, 0.1 * e);
} };

// ---------------- dances (loop until stopped; follow the beat) ----------------
const beatEnv = (c) => ease(c.lt / 0.6);

M.dance_pop = { pose(p, c) {
  const e = beatEnv(c), b = c.beat * PI;
  const bounce = Math.abs(S(b));
  p.hips[1] += -0.04 * bounce * e; p.hips[0] += S(b) * 0.05 * e;
  add(p, 'leftUpperLeg', -0.15 * bounce * e); add(p, 'rightUpperLeg', -0.15 * bounce * e);
  add(p, 'leftLowerLeg', 0.3 * bounce * e); add(p, 'rightLowerLeg', 0.3 * bounce * e);
  add(p, 'spine', 0, S(b) * 0.15 * e, S(b) * 0.08 * e);
  add(p, 'head', 0, -S(b) * 0.12 * e, -S(b) * 0.1 * e);
  const sw = S(b * 0.5);
  add(p, 'leftUpperArm', 0, -0.5 * e, (0.5 + sw * 0.6) * e); add(p, 'rightUpperArm', 0, 0.5 * e, (-0.5 + sw * 0.6) * e);
  add(p, 'leftLowerArm', 0, -1.0 * e + sw * 0.4 * e, 0); add(p, 'rightLowerArm', 0, 1.0 * e + sw * 0.4 * e, 0);
  p.fingers.left = p.fingers.right = 0.6;
} };

M.dance_hiphop = { pose(p, c) {
  const e = beatEnv(c), b = c.beat * PI;
  const hit = Math.pow(Math.abs(S(b)), 0.5);
  p.hips[1] += -0.07 * hit * e;
  add(p, 'leftUpperLeg', -0.25 * hit * e, 0, 0.08 * e); add(p, 'rightUpperLeg', -0.25 * hit * e, 0, -0.08 * e);
  add(p, 'leftLowerLeg', 0.5 * hit * e); add(p, 'rightLowerLeg', 0.5 * hit * e);
  add(p, 'spine', 0.15 * hit * e, S(b * 0.5) * 0.25 * e, 0);
  add(p, 'chest', -0.1 * hit * e);
  add(p, 'head', 0.2 * hit * e - 0.1 * e, 0, 0);
  const side = S(b * 0.5) > 0 ? 1 : -1;
  add(p, 'leftUpperArm', 0, -0.9 * e, (side > 0 ? 1.2 : 0.2) * e);
  add(p, 'rightUpperArm', 0, 0.9 * e, (side < 0 ? -1.2 : -0.2) * e);
  add(p, 'leftLowerArm', 0, -1.3 * e, 0); add(p, 'rightLowerArm', 0, 1.3 * e, 0);
  p.fingers.left = p.fingers.right = 1.0; p.rootY = S(c.beat * PI / 4) * 0.35 * e;
} };

M.dance_bollywood = { pose(p, c) { // hand twirls, hip sway, head tilt
  const e = beatEnv(c), b = c.beat * PI;
  const s2 = S(b * 0.5);
  p.hips[0] += s2 * 0.07 * e; p.hips[1] += -Math.abs(S(b)) * 0.03 * e;
  add(p, 'hips', 0, 0, -s2 * 0.08 * e);
  add(p, 'spine', 0, 0, s2 * 0.12 * e); add(p, 'chest', 0, s2 * 0.15 * e, 0);
  add(p, 'head', 0, 0, -s2 * 0.18 * e);
  const up = s2 > 0 ? 1 : 0; const k1 = ease(Math.abs(s2));
  // one arm rises with the wrist turning while the other arm curves in front, then they swap
  add(p, 'leftUpperArm', 0, -0.25 * e, (1.0 + 1.0 * k1 * up + 0.2) * e); add(p, 'leftLowerArm', 0, -0.5 * (1 - up) * e, (0.9 * k1 * up) * e);
  add(p, 'rightUpperArm', 0, 0.25 * e, -(1.0 + 1.0 * k1 * (1 - up) + 0.2) * e); add(p, 'rightLowerArm', 0, 0.5 * up * e, -(0.9 * k1 * (1 - up)) * e);
  add(p, 'leftHand', S(b * 2) * 0.6 * e, C(b * 2) * 0.5 * e, 0); add(p, 'rightHand', C(b * 2) * 0.6 * e, S(b * 2) * 0.5 * e, 0);
  add(p, 'leftUpperLeg', 0, 0, -Math.max(0, s2) * 0.15 * e); add(p, 'rightUpperLeg', 0, 0, -Math.max(0, -s2) * 0.15 * e);
  add(p, 'leftLowerLeg', Math.max(0, -s2) * 0.35 * e); add(p, 'rightLowerLeg', Math.max(0, s2) * 0.35 * e);
  p.fingers.left = p.fingers.right = 0.05;
} };

M.dance_bhangra = { pose(p, c) { // arms up, shoulder bounce, knee lifts
  const e = beatEnv(c), b = c.beat * PI;
  const bounce = Math.abs(S(b));
  const leg = S(b * 0.5);
  p.hips[1] += -0.05 * bounce * e + 0.02 * e;
  add(p, 'leftUpperArm', 0, 0, (2.1 + bounce * 0.25) * e); add(p, 'rightUpperArm', 0, 0, (-2.1 - bounce * 0.25) * e);
  add(p, 'leftLowerArm', 0, -0.35 * e, 0); add(p, 'rightLowerArm', 0, 0.35 * e, 0);
  add(p, 'leftShoulder', 0, 0, bounce * 0.15 * e); add(p, 'rightShoulder', 0, 0, -bounce * 0.15 * e);
  add(p, 'leftUpperLeg', -Math.max(0, leg) * 0.9 * e); add(p, 'leftLowerLeg', Math.max(0, leg) * 1.2 * e);
  add(p, 'rightUpperLeg', -Math.max(0, -leg) * 0.9 * e); add(p, 'rightLowerLeg', Math.max(0, -leg) * 1.2 * e);
  add(p, 'head', -0.1 * e + bounce * 0.08 * e, S(b * 0.5) * 0.15 * e, 0);
  p.fingers.left = p.fingers.right = 0.9; p.posStiff = 25;
} };

M.dance_sway = { pose(p, c) { // slow romantic-song sway
  const e = beatEnv(c), b = c.beat * PI * 0.5;
  p.hips[0] += S(b) * 0.06 * e;
  add(p, 'hips', 0, S(b) * 0.1 * e, -S(b) * 0.05 * e);
  add(p, 'spine', 0, 0, S(b) * 0.08 * e); add(p, 'head', 0.05 * e, 0, -S(b) * 0.15 * e);
  add(p, 'leftUpperArm', 0, -0.4 * e, (0.25 + S(b) * 0.25) * e); add(p, 'rightUpperArm', 0, 0.4 * e, (-0.25 + S(b) * 0.25) * e);
  add(p, 'leftLowerArm', 0, -0.6 * e, 0); add(p, 'rightLowerArm', 0, 0.6 * e, 0);
  add(p, 'leftLowerLeg', Math.max(0, -S(b)) * 0.25 * e); add(p, 'rightLowerLeg', Math.max(0, S(b)) * 0.25 * e);
} };

M.dance_disco = { pose(p, c) { // point up / point down
  const e = beatEnv(c), b = c.beat * PI;
  const up = S(b * 0.5) > 0;
  p.hips[1] += -Math.abs(S(b)) * 0.04 * e; p.hips[0] += S(b * 0.5) * 0.05 * e;
  if (up) { add(p, 'rightUpperArm', 0, 0.3 * e, -2.5 * e); add(p, 'rightLowerArm', 0, 0.1 * e, 0); }
  else { add(p, 'rightUpperArm', 0, 0.5 * e, 0.5 * e); add(p, 'rightLowerArm', 0, 0.2 * e, 0); }
  add(p, 'leftUpperArm', 0, -0.6 * e, 0.5 * e); add(p, 'leftLowerArm', 0, -1.7 * e, 0);
  add(p, 'spine', 0, 0, (up ? -0.12 : 0.12) * e); add(p, 'head', 0, 0, (up ? -0.12 : 0.12) * e);
  add(p, 'leftLowerLeg', (up ? 0.35 : 0) * e); add(p, 'rightLowerLeg', (up ? 0 : 0.35) * e);
  p.fingers.right = 0.9; p.fingers.left = 0.5;
} };

export const DANCES = ['dance_pop', 'dance_hiphop', 'dance_bollywood', 'dance_bhangra', 'dance_sway', 'dance_disco'];
export const MOTIONS = M;
export const MOTION_NAMES = Object.keys(M);
