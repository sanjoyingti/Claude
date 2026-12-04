// Turns any rigged human model (GLB/glTF/FBX: MakeHuman, Mixamo, Unreal/Unity, Rigify, Auto-Rig Pro...)
// into the same shape as a VRM: a humanoid with normalized bones and an expression manager.
import * as THREE from 'three';
import { VRMHumanoid, VRMExpressionManager, VRMExpression, VRMExpressionMorphTargetBind } from '@pixiv/three-vrm';

const clean = (s) => s.toLowerCase()
  .replace(/^(mixamorig\d*[:_]?|def[-_]|org[-_]|bip0?1[_ ]?|cc_base_|rig[_:]|armature[_:|]|c_)/, '')
  .replace(/[.:\s-]+/g, '_');

function sideOf(n) {
  if (/(^|_)(l|left)(_|$)|^left|left$|_l\d*$/.test(n)) return 'left';
  if (/(^|_)(r|right)(_|$)|^right|right$|_r\d*$/.test(n)) return 'right';
  return '';
}
function coreOf(n) {
  return n.replace(/(^|_)(l|r|left|right)(?=_|$)/g, '').replace(/^left|^right|left$|right$/g, '')
    .replace(/_x$/, '').replace(/^_+|_+$/g, '').replace(/__+/g, '_');
}

const LIMB = [
  ['Shoulder', /^(clavicle|shoulder|collar)$/],
  ['UpperArm', /^(upperarm|upper_arm|arm|arm_stretch|uparm|upper_arm_fk)$/],
  ['LowerArm', /^(lowerarm|forearm|lower_arm|forearm_stretch|elbow)$/],
  ['Hand', /^(hand|wrist)$/],
  ['UpperLeg', /^(thigh|upleg|upperleg|upper_leg|thigh_stretch|up_leg)$/],
  ['LowerLeg', /^(calf|shin|leg|lowerleg|lower_leg|leg_stretch|knee)$/],
  ['Foot', /^(foot|ankle)$/],
  ['Toes', /^(toe|toes|ball|toebase|toe_base|toes_01)$/],
];
const FINGER = { thumb: 'Thumb', index: 'Index', middle: 'Middle', ring: 'Ring', pinky: 'Little', little: 'Little' };

export function findHumanBones(root) {
  const bones = [];
  root.traverse((o) => { if (o.isBone || o.type === 'Bone') bones.push(o); });
  if (!bones.length) return null;
  const depth = (o) => { let d = 0; while (o.parent) { d++; o = o.parent; } return d; };
  const map = {};
  const spines = [];
  for (const b of bones) {
    const n = clean(b.name);
    const side = sideOf(n);
    const core = coreOf(n);
    if (!side) {
      if (/^(hips?|pelvis)$/.test(core) && !map.hips) map.hips = b;
      else if (/^(spine|chest|torso|abdomen|upperchest|upper_chest)/.test(core)) spines.push(b);
      else if (/^neck/.test(core) && !map.neck) map.neck = b;
      else if (/^head$/.test(core) && !map.head) map.head = b;
      continue;
    }
    const fm = core.replace(/^hand_?(?=thumb|index|middle|ring|pinky)/, '').match(/^(thumb|index|middle|ring|pinky|little)(?:_?finger)?_?0*(\d)/);
    if (fm) {
      const seg = +fm[2];
      const f = FINGER[fm[1]];
      const names = f === 'Thumb' ? ['Metacarpal', 'Proximal', 'Distal'] : ['Proximal', 'Intermediate', 'Distal'];
      const nm = side + f + (names[seg - 1] || 'Distal');
      if (seg >= 1 && seg <= 3 && !map[nm]) map[nm] = b;
      continue;
    }
    for (const [name, re] of LIMB) {
      if (re.test(core) && !map[side + name]) { map[side + name] = b; break; }
    }
  }
  spines.sort((a, b) => depth(a) - depth(b));
  if (!map.hips && spines.length) map.hips = spines.shift();
  if (spines[0]) map.spine = spines[0];
  if (spines.length >= 3) { map.chest = spines[1]; map.upperChest = spines[spines.length - 1]; }
  else if (spines[1]) map.chest = spines[1];
  const need = ['hips', 'spine', 'head', 'leftUpperArm', 'rightUpperArm', 'leftLowerArm', 'rightLowerArm',
    'leftHand', 'rightHand', 'leftUpperLeg', 'rightUpperLeg', 'leftLowerLeg', 'rightLowerLeg'];
  const missing = need.filter((k) => !map[k]);
  return { map, missing };
}

// expression name -> list of [morph-name patterns, weight]
const EXPR = {
  blink: [['fu_eye_left_closure', 1], ['fu_eye_right_closure', 1], ['eyeblinkleft', 1], ['eyeblinkright', 1], ['blink', 1], ['eyes_closed', 1]],
  blinkLeft: [['fu_eye_left_closure', 1], ['eyeblinkleft', 1]],
  blinkRight: [['fu_eye_right_closure', 1], ['eyeblinkright', 1]],
  happy: [['fu_mouth_corner_puller', 0.9], ['fu_eye_left_slit', 0.35], ['fu_eye_right_slit', 0.35],
    ['mouthsmileleft', 0.9], ['mouthsmileright', 0.9], ['cheeksquintleft', 0.5], ['cheeksquintright', 0.5],
    ['eyesquintleft', 0.3], ['eyesquintright', 0.3], ['mouthsmile', 0.9], ['smile', 0.9], ['joy', 1], ['happy', 1]],
  relaxed: [['fu_mouth_corner_puller', 0.35], ['fu_eye_left_slit', 0.15], ['fu_eye_right_slit', 0.15],
    ['mouthsmileleft', 0.3], ['mouthsmileright', 0.3], ['relaxed', 1]],
  angry: [['fu_eyebrows_left_down', 1], ['fu_eyebrows_right_down', 1], ['fu_mouth_compression', 0.5], ['fu_nose_compression', 0.3],
    ['browdownleft', 1], ['browdownright', 1], ['mouthfrownleft', 0.4], ['mouthfrownright', 0.4], ['nosesneerleft', 0.3], ['nosesneerright', 0.3], ['angry', 1]],
  sad: [['fu_eyebrows_left_inner_up', 1], ['fu_eyebrows_right_inner_up', 1], ['fu_mouth_depression', 0.6],
    ['browinnerup', 1], ['mouthfrownleft', 0.7], ['mouthfrownright', 0.7], ['sorrow', 1], ['sad', 1]],
  surprised: [['fu_eyebrows_left_up', 1], ['fu_eyebrows_right_up', 1], ['fu_eye_left_opened_up', 0.8], ['fu_eye_right_opened_up', 0.8], ['fu_mouth_open', 0.45],
    ['browinnerup', 0.8], ['browouterupleft', 0.8], ['browouterupright', 0.8], ['eyewideleft', 0.8], ['eyewideright', 0.8], ['jawopen', 0.35], ['surprised', 1]],
  aa: [['fu_mouth_open', 1], ['jawopen', 0.75], ['viseme_aa', 1], ['mouth_a', 1], ['vrc_v_aa', 1], ['^a$', 1]],
  ih: [['fu_mouth_open', 0.35], ['fu_mouth_retraction', 0.4], ['jawopen', 0.25], ['mouthstretchleft', 0.4], ['mouthstretchright', 0.4], ['viseme_i', 1], ['mouth_i', 1], ['vrc_v_ih', 1]],
  ou: [['fu_mouth_pursing', 0.8], ['fu_mouth_protusion', 0.5], ['fu_mouth_open', 0.2], ['mouthpucker', 0.9], ['jawopen', 0.15], ['viseme_u', 1], ['mouth_u', 1], ['vrc_v_ou', 1]],
  ee: [['fu_mouth_retraction', 0.7], ['fu_mouth_open', 0.2], ['mouthstretchleft', 0.6], ['mouthstretchright', 0.6], ['jawopen', 0.2], ['viseme_e', 1], ['mouth_e', 1], ['vrc_v_e', 1]],
  oh: [['fu_mouth_open', 0.6], ['fu_mouth_pursing', 0.4], ['jawopen', 0.5], ['mouthfunnel', 0.6], ['viseme_o', 1], ['mouth_o', 1], ['vrc_v_oh', 1]],
};
const norm = (s) => s.toLowerCase().replace(/^.*\./, '').replace(/[^a-z0-9]+/g, '_').replace(/^_|_$/g, '');

function buildExpressions(root) {
  const meshes = [];
  root.traverse((o) => { if (o.isMesh && o.morphTargetDictionary) meshes.push(o); });
  const mgr = new VRMExpressionManager();
  let any = false;
  for (const [name, list] of Object.entries(EXPR)) {
    const ex = new VRMExpression(name);
    if (name.startsWith('blink')) ex.overrideMouth = 'none';
    let added = 0;
    for (const mesh of meshes) {
      const used = new Set();
      for (const [key, idx] of Object.entries(mesh.morphTargetDictionary)) {
        const k = norm(key);
        for (const [pat, w] of list) {
          const hit = pat.startsWith('^') ? new RegExp(pat).test(k) : (k === pat || k.endsWith('_' + pat) || k.endsWith(pat));
          if (hit && !used.has(idx)) {
            // the same morph on every mesh that has it (body, brows, lashes)
            ex.addBind(new VRMExpressionMorphTargetBind({ primitives: [mesh], index: idx, weight: w }));
            used.add(idx); added++; break;
          }
        }
      }
    }
    if (added) { mgr.registerExpression(ex); root.add(ex); any = true; }
  }
  return any ? mgr : null;
}

// Material fixes for models exported from Blender/other tools (hair cards etc.)
function fixMaterials(root) {
  root.traverse((o) => {
    if (!o.isMesh) return;
    o.frustumCulled = false;
    const mats = Array.isArray(o.material) ? o.material : [o.material];
    for (const m of mats) {
      if (!m) continue;
      const n = (m.name + ' ' + o.name).toLowerCase();
      if (/hair|long0|bob0|braid|ponytail|afro|short0|eyebrow|brow|lash/.test(n)) {
        m.transparent = true; m.alphaTest = 0.05; m.depthWrite = false; m.side = THREE.DoubleSide; o.renderOrder = 3;
        m.polygonOffset = true; m.polygonOffsetFactor = -2; m.polygonOffsetUnits = -8;
      } else if (/cornea|eye_?wet|tearline|occlusion/.test(n)) {
        m.transparent = true; m.depthWrite = false; m.opacity = Math.min(m.opacity, 0.3); o.renderOrder = 2;
      } else {
        m.transparent = false; m.alphaTest = m.alphaTest || 0.5; m.depthWrite = true;
        if (/skin|body/.test(n)) { m.roughness = 0.62; m.metalness = 0; }
      }
      if (m.clearcoat !== undefined) m.clearcoat = 0;
      m.needsUpdate = true;
    }
  });
}

export function makeHumanoidModel(root) {
  const found = findHumanBones(root);
  fixMaterials(root);
  // face the camera (+Z) like VRM 1.0 models
  const expressionManager = buildExpressions(root);
  const out = { scene: root, humanoid: null, expressionManager, lookAt: null, generic: true, missing: found?.missing || ['skeleton'] };
  if (found && found.missing.length === 0) {
    const humanBones = {};
    for (const [k, node] of Object.entries(found.map)) humanBones[k] = { node };
    root.updateMatrixWorld(true);
    out.humanoid = new VRMHumanoid(humanBones, { autoUpdateHumanBones: true });
    root.add(out.humanoid.normalizedHumanBonesRoot);
    // rest-pose fix: our motions assume a T-pose; models made in A-pose get the difference undone
    out.restFix = {};
    const tmpA = new THREE.Vector3(), tmpB = new THREE.Vector3();
    for (const side of ['left', 'right']) {
      const up = found.map[side + 'UpperArm'], lo = found.map[side + 'LowerArm'];
      up.getWorldPosition(tmpA); lo.getWorldPosition(tmpB);
      const rest = tmpB.sub(tmpA).normalize();
      const t = new THREE.Vector3(rest.x >= 0 ? 1 : -1, 0, 0);
      const q = new THREE.Quaternion().setFromUnitVectors(t, rest);
      out.restFix[side + 'UpperArm'] = q.invert();
    }
  }
  out.update = (dt) => { out.humanoid?.update(); out.expressionManager?.update(); };
  out.figureMorphs = [];
  root.traverse((o) => {
    if (o.isMesh && o.morphTargetDictionary && Object.keys(o.morphTargetDictionary).some((k) => k.startsWith('fig_'))) out.figureMorphs.push(o);
  });
  return out;
}
