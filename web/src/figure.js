// Body-shape control: reshapes the model by scaling bones across their length (girth) and along it (height).
// Each bone's scale is undone on its child bones so only that body part changes.
import * as THREE from 'three';

// bone -> which local axes are "across" the bone (girth). Arms run along X, everything else along Y.
const ACROSS = {
  hips: 'xz', spine: 'xz', chest: 'xz', upperChest: 'xz', neck: 'xz',
  leftUpperArm: 'yz', rightUpperArm: 'yz', leftLowerArm: 'yz', rightLowerArm: 'yz',
  leftUpperLeg: 'xz', rightUpperLeg: 'xz', leftLowerLeg: 'xz', rightLowerLeg: 'xz',
};

export const DEFAULT_FIGURE = { height: 0.5, weight: 0.5, curves: 0.5, shoulders: 0.5, bust: 0.5, legs: 0.5 };

// sliders 0..1 (0.5 = model as made) -> per-bone [across, along] scale factors
function factors(f) {
  const w = (f.weight - 0.5) * 2;       // -1 slim .. +1 heavy
  const cu = (f.curves - 0.5) * 2;      // hip/thigh curves
  const sh = (f.shoulders - 0.5) * 2;
  const bu = (f.bust - 0.5) * 2;
  const lg = (f.legs - 0.5) * 2;        // leg length
  const g = (k) => 1 + w * k;
  return {
    hips: [g(0.28) + cu * 0.14, 1],
    spine: [g(0.38) + Math.max(0, w) * 0.12, 1],      // belly
    chest: [g(0.22) + bu * 0.08, 1],
    upperChest: [g(0.16) + sh * 0.12 + bu * 0.06, 1],
    neck: [g(0.18), 1],
    leftUpperArm: [g(0.35), 1], rightUpperArm: [g(0.35), 1],
    leftLowerArm: [g(0.22), 1], rightLowerArm: [g(0.22), 1],
    leftUpperLeg: [g(0.38) + cu * 0.12, 1 + lg * 0.08], rightUpperLeg: [g(0.38) + cu * 0.12, 1 + lg * 0.08],
    leftLowerLeg: [g(0.25) + cu * 0.04, 1 + lg * 0.08], rightLowerLeg: [g(0.25) + cu * 0.04, 1 + lg * 0.08],
  };
}

function setMorphs(vrm, f) {
  const pos = (x) => Math.max(0, Math.min(1, x));
  const w = { fig_heavy: pos((f.weight - 0.5) * 2), fig_slim: pos((0.5 - f.weight) * 2), fig_curvy: pos((f.curves - 0.5) * 2) * 1.2,
    fig_bust: pos((f.bust - 0.5) * 2), fig_shoulders: pos((f.shoulders - 0.5) * 2) };
  for (const m of vrm.figureMorphs) for (const [k, v] of Object.entries(w)) {
    const i = m.morphTargetDictionary[k];
    if (i !== undefined) m.morphTargetInfluences[i] = v;
  }
}

export function applyFigure(vrm, figure) {
  if (!vrm) return;
  const f = { ...DEFAULT_FIGURE, ...(figure || {}) };
  if (vrm.figureMorphs && vrm.figureMorphs.length) {
    // the model has real body-shape morphs (MakeHuman Meeras): use them for weight, curves, bust, shoulders
    setMorphs(vrm, f);
    f.weight = 0.5; f.curves = 0.5; f.bust = 0.5; f.shoulders = 0.5;
  }
  if (!vrm.humanoid) return;
  const fac = factors(f);
  const h = vrm.humanoid;
  const raw = (n) => h.getRawBoneNode(n);
  // remember the model's own scales once
  const store = vrm.userData = vrm.userData || {};
  if (!store.meeraBase) {
    store.meeraBase = new Map();
    vrm.scene.traverse((o) => { if (o.isBone || o.type === 'Bone' || o.isObject3D) store.meeraBase.set(o, o.scale.clone()); });
  }
  for (const [o, s] of store.meeraBase) o.scale.copy(s);
  const scaleOf = new Map();
  for (const [name, [across, along]] of Object.entries(fac)) {
    const node = raw(name);
    if (!node) continue;
    const axes = ACROSS[name];
    const v = new THREE.Vector3(1, 1, 1);
    for (const a of 'xyz') v[a] = axes.includes(a) ? across : along;
    // arms: "along" is X
    if (axes === 'yz') v.x = along;
    node.scale.multiply(v);
    scaleOf.set(node, v);
  }
  // undo each scaled bone's scale on its direct child bones (so a wide spine doesn't make a giant head)
  for (const [node, v] of scaleOf) {
    for (const child of node.children) {
      if (!(child.isBone || child.type === 'Bone')) continue;
      const own = scaleOf.get(child) || new THREE.Vector3(1, 1, 1);
      child.scale.set(own.x / v.x * (store.meeraBase.get(child)?.x ?? 1), own.y / v.y * (store.meeraBase.get(child)?.y ?? 1), own.z / v.z * (store.meeraBase.get(child)?.z ?? 1));
      // keep the child's joint position along the bone in proportion with the "along" scale
    }
  }
  const height = 0.88 + f.height * 0.24; // 0.88x .. 1.12x
  vrm.scene.scale.setScalar(height);
  store.meeraFigure = f;
}
