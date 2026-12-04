// Meera's 3D body: loads a VRM model, lets you rotate her 360°, and drives
// expressions, lip sync, blinking, eye contact and procedural motions (dances, jump, wave...).
import * as THREE from 'three';
import { GLTFLoader } from 'three/examples/jsm/loaders/GLTFLoader.js';
import { OrbitControls } from 'three/examples/jsm/controls/OrbitControls.js';
import { VRMLoaderPlugin, VRMUtils } from '@pixiv/three-vrm';
import { FBXLoader } from 'three/examples/jsm/loaders/FBXLoader.js';
import { MeshoptDecoder } from 'three/examples/jsm/libs/meshopt_decoder.module.js';
import { RoomEnvironment } from 'three/examples/jsm/environments/RoomEnvironment.js';
import { unzipSync } from 'three/examples/jsm/libs/fflate.module.js';
import { makeHumanoidModel } from './generic.js';
import { MOTIONS, DANCES, restPose } from './motions.js';

const BONES = ['hips', 'spine', 'chest', 'upperChest', 'neck', 'head',
  'leftShoulder', 'leftUpperArm', 'leftLowerArm', 'leftHand',
  'rightShoulder', 'rightUpperArm', 'rightLowerArm', 'rightHand',
  'leftUpperLeg', 'leftLowerLeg', 'leftFoot', 'rightUpperLeg', 'rightLowerLeg', 'rightFoot'];
const FINGERS = ['Index', 'Middle', 'Ring', 'Little'];

export class Body {
  constructor(canvas) {
    this.renderer = new THREE.WebGLRenderer({ canvas, antialias: true, alpha: true, powerPreference: 'high-performance' });
    this.renderer.setPixelRatio(Math.min(window.devicePixelRatio || 1, 2));
    this.renderer.outputColorSpace = THREE.SRGBColorSpace;
    this.renderer.toneMapping = THREE.ACESFilmicToneMapping;
    this.renderer.toneMappingExposure = 0.9;
    this.scene = new THREE.Scene();
    this.scene.environment = new THREE.PMREMGenerator(this.renderer).fromScene(new RoomEnvironment(), 0.04).texture;
    this.scene.environmentIntensity = 0.6;
    this.camera = new THREE.PerspectiveCamera(30, 1, 0.1, 50);
    this.camera.position.set(0, 1.25, 3.6);
    this.controls = new OrbitControls(this.camera, canvas);
    this.controls.target.set(0, 0.95, 0);
    this.controls.enablePan = false;
    this.controls.enableDamping = true;
    this.controls.minDistance = 0.6;
    this.controls.maxDistance = 6;
    this.controls.minPolarAngle = 0.15;
    this.controls.maxPolarAngle = Math.PI * 0.62;
    this.controls.rotateSpeed = 0.8;

    const hemi = new THREE.HemisphereLight(0xfff4ee, 0x4a3a5a, 1.3);
    this.scene.add(hemi);
    const key = new THREE.DirectionalLight(0xffffff, 1.8);
    key.position.set(1.5, 3, 2.5);
    this.scene.add(key);
    const rim = new THREE.DirectionalLight(0xffc6e8, 0.9);
    rim.position.set(-2, 2, -2.5);
    this.scene.add(rim);

    // soft round shadow + stage disc
    const disc = new THREE.Mesh(new THREE.CircleGeometry(0.9, 64),
      new THREE.MeshBasicMaterial({ color: 0xffffff, transparent: true, opacity: 0.07 }));
    disc.rotation.x = -Math.PI / 2;
    this.scene.add(disc);
    const sh = document.createElement('canvas'); sh.width = sh.height = 128;
    const g = sh.getContext('2d'); const gr = g.createRadialGradient(64, 64, 4, 64, 64, 64);
    gr.addColorStop(0, 'rgba(0,0,0,0.45)'); gr.addColorStop(1, 'rgba(0,0,0,0)');
    g.fillStyle = gr; g.fillRect(0, 0, 128, 128);
    this.shadow = new THREE.Mesh(new THREE.PlaneGeometry(0.9, 0.9),
      new THREE.MeshBasicMaterial({ map: new THREE.CanvasTexture(sh), transparent: true, depthWrite: false }));
    this.shadow.rotation.x = -Math.PI / 2; this.shadow.position.y = 0.002;
    this.scene.add(this.shadow);

    this.clock = new THREE.Clock();
    this.vrm = null;
    this.t = 0;
    this.motion = { name: 'idle', start: 0, dur: Infinity };
    this.expr = { name: 'neutral', value: 0, until: 0 };
    this.exprValues = {};
    this.mouthLevel = 0; this.mouthTarget = 0; this.speaking = false; this.lastMouth = 0;
    this.blinkAt = 2; this.blinkT = -1;
    this.bpm = 112; this.beatOrigin = 0; this.musicOn = false;
    this.lookTarget = new THREE.Object3D(); this.scene.add(this.lookTarget);
    this.gazeShift = new THREE.Vector3(); this.nextGaze = 1;
    this.onReady = null;
    this.tmpQ = new THREE.Quaternion(); this.tmpE = new THREE.Euler();
    this.resize();
    window.addEventListener('resize', () => this.resize());
    this.renderer.setAnimationLoop(() => this.frame());
  }

  resize() {
    const w = window.innerWidth, h = window.innerHeight;
    this.renderer.setSize(w, h, false);
    this.camera.aspect = w / h;
    this.camera.fov = w < h ? 34 : 26;
    this.camera.updateProjectionMatrix();
  }

  // url: model address; kind: 'vrm' | 'glb' | 'gltf' | 'fbx' | 'zip' (guessed from the url when missing)
  async load(url, kind) {
    kind = (kind || url.split('?')[0].split('.').pop() || 'glb').toLowerCase();
    let root, vrm;
    let manager = new THREE.LoadingManager();
    let mainUrl = url;
    const blobs = [];
    if (kind === 'zip') {
      const buf = new Uint8Array(await (await fetch(url)).arrayBuffer());
      const files = unzipSync(buf);
      const byName = {};
      for (const [path, data] of Object.entries(files)) {
        if (!data.length) continue;
        const b = URL.createObjectURL(new Blob([data])); blobs.push(b);
        byName[path.split('/').pop().toLowerCase()] = b;
        byName[path.toLowerCase()] = b;
      }
      const model = Object.keys(files).find((p) => /\.(vrm)$/i.test(p)) || Object.keys(files).find((p) => /\.(glb|gltf)$/i.test(p))
        || Object.keys(files).find((p) => /\.fbx$/i.test(p));
      if (!model) throw new Error('No .vrm, .glb, .gltf or .fbx inside the zip');
      kind = model.split('.').pop().toLowerCase();
      mainUrl = byName[model.toLowerCase()];
      manager.setURLModifier((u) => {
        if (u.startsWith('blob:') || u.startsWith('data:')) return u;
        const base = decodeURIComponent(u.split(/[\\/]/).pop().split('?')[0]).toLowerCase();
        return byName[base] || byName[base.replace(/\.(tga|tif|tiff|psd)$/, '.png')] || u;
      });
    }
    if (kind === 'fbx') {
      root = await new FBXLoader(manager).loadAsync(mainUrl);
      // FBX files are often in centimetres
      const box = new THREE.Box3().setFromObject(root); const h = box.max.y - box.min.y;
      if (h > 10) root.scale.multiplyScalar(1.7 / h);
      vrm = makeHumanoidModel(root);
    } else {
      const loader = new GLTFLoader(manager);
      loader.setMeshoptDecoder(MeshoptDecoder);
      loader.register((p) => new VRMLoaderPlugin(p));
      const gltf = await loader.loadAsync(mainUrl);
      if (gltf.userData.vrm) {
        vrm = gltf.userData.vrm;
        VRMUtils.removeUnnecessaryVertices?.(gltf.scene);
        VRMUtils.combineSkeletons?.(gltf.scene);
        VRMUtils.rotateVRM0(vrm); // older (VRM 0.x) models face the other way
        vrm.scene.traverse((o) => { o.frustumCulled = false; });
      } else {
        vrm = makeHumanoidModel(gltf.scene);
      }
    }
    blobs.forEach((b) => setTimeout(() => URL.revokeObjectURL(b), 30000));
    if (this.vrm) { this.scene.remove(this.vrm.scene); try { VRMUtils.deepDispose(this.vrm.scene); } catch (e) {} }
    this.vrm = vrm;
    this.scene.add(vrm.scene);
    // put her feet on the floor, centred
    vrm.scene.updateMatrixWorld(true);
    const box = new THREE.Box3().setFromObject(vrm.scene);
    vrm.scene.position.y -= box.min.y;
    vrm.scene.position.x -= (box.min.x + box.max.x) / 2;
    vrm.scene.updateMatrixWorld(true);
    if (vrm.lookAt) vrm.lookAt.target = this.lookTarget;
    this.canMove = !!vrm.humanoid;
    let headY = box.max.y - box.min.y;
    if (vrm.humanoid) {
      vrm.humanoid.update?.();
      const hips = vrm.humanoid.getNormalizedBoneNode('hips');
      this.hipsBase = hips.position.clone();
      const head = vrm.humanoid.getRawBoneNode('head');
      const hp = new THREE.Vector3(); head.getWorldPosition(hp);
      if (hp.y > (box.max.y - box.min.y) * 0.6) headY = hp.y;
      else headY = (box.max.y - box.min.y) * 0.93;
    }
    this.headHeight = headY || 1.4;
    this.controls.target.set(0, this.headHeight * 0.62, 0);
    this.camera.position.set(0, this.headHeight * 0.8, this.headHeight * 2.7);
    this.controls.update();
    this.onReady?.();
    return { canMove: this.canMove, face: !!vrm.expressionManager, missing: vrm.missing || [] };
  }

  // ---------- control API ----------
  play(name, opts = {}) {
    if (name === 'dance') name = DANCES[Math.floor(Math.random() * DANCES.length)];
    if (name === 'stop') name = 'idle';
    const m = MOTIONS[name];
    if (!m) return false;
    this.motion = { name, start: this.t, dur: opts.loop ? Infinity : (m.dur ?? Infinity) };
    if (m.expr) this.emote(m.expr, Math.min(m.dur ?? 4, 6));
    return true;
  }
  emote(name, seconds = 3, value = 1) {
    this.expr = { name, value, until: this.t + seconds };
  }
  setMouth(level) { this.mouthTarget = Math.max(0, Math.min(1, level)); this.lastMouth = this.t; }
  setSpeaking(on) { this.speaking = on; if (!on) this.mouthTarget = 0; }
  setBeat(bpm, onBeatNow) {
    if (bpm && bpm > 50 && bpm < 200) this.bpm = bpm;
    if (onBeatNow) {
      // nudge the phase toward the real beat
      const ph = this.beatPhase();
      const off = ph - Math.round(ph);
      this.beatOrigin += off * 60 / this.bpm * 0.5;
    }
  }
  setMusic(on) { this.musicOn = on; }
  beatPhase() { return (this.t - this.beatOrigin) * this.bpm / 60; }
  isDancing() { return DANCES.includes(this.motion.name); }

  // ---------- per-frame ----------
  frame() {
    const dt = Math.min(this.clock.getDelta(), 0.1);
    this.t += dt;
    this.controls.update();
    const vrm = this.vrm;
    if (vrm && !vrm.humanoid) { this.updateFace(dt); vrm.update?.(dt); }
    if (vrm && vrm.humanoid) {
      const m = this.motion;
      let lt = this.t - m.start;
      if (lt > m.dur) { this.motion = { name: 'idle', start: this.t, dur: Infinity }; lt = 0; }
      const ctx = { t: this.t, lt, beat: this.beatPhase(), talking: this.speaking, dur: m.dur };
      const pose = restPose(ctx);
      MOTIONS[this.motion.name].pose(pose, ctx);
      this.applyPose(pose, dt);
      this.updateFace(dt);
      this.updateGaze(dt, pose);
      vrm.update(dt);
      const lift = Math.max(0, this.lastHipsLift || 0);
      const s = Math.max(0.45, 1 - lift * 1.6);
      this.shadow.scale.set(s, s, s);
    }
    this.renderer.render(this.scene, this.camera);
  }

  applyPose(pose, dt) {
    const h = this.vrm.humanoid;
    const k = 1 - Math.exp(-(pose.stiff ?? 12) * dt);
    for (const b of BONES) {
      const node = h.getNormalizedBoneNode(b);
      if (!node) continue;
      const r = pose.bones[b] || [0, 0, 0];
      this.tmpE.set(r[0], r[1], r[2], 'XYZ');
      this.tmpQ.setFromEuler(this.tmpE);
      const fix = this.vrm.restFix?.[b];
      if (fix) this.tmpQ.multiply(fix);
      node.quaternion.slerp(this.tmpQ, k);
    }
    // fingers: relaxed curl, or fist/open from the pose (VRM models only: other rigs keep their own hand pose)
    for (const side of (this.vrm.generic ? [] : ['left', 'right'])) {
      const curl = pose.fingers?.[side] ?? 0.25;
      const sgn = side === 'left' ? -1 : 1;
      for (const f of FINGERS) for (const seg of ['Proximal', 'Intermediate', 'Distal']) {
        const node = h.getNormalizedBoneNode(side + f + seg);
        if (!node) continue;
        this.tmpE.set(0, 0, sgn * curl * (seg === 'Proximal' ? 0.9 : 1.1), 'XYZ');
        this.tmpQ.setFromEuler(this.tmpE);
        node.quaternion.slerp(this.tmpQ, k);
      }
    }
    const hips = h.getNormalizedBoneNode('hips');
    const p = pose.hips || [0, 0, 0];
    const target = new THREE.Vector3(this.hipsBase.x + p[0], this.hipsBase.y + p[1], this.hipsBase.z + p[2]);
    hips.position.lerp(target, 1 - Math.exp(-(pose.posStiff ?? 18) * dt));
    this.vrm.scene.rotation.y += ((pose.rootY ?? 0) - this.vrm.scene.rotation.y) * (1 - Math.exp(-10 * dt));
    this.lastHipsLift = hips.position.y - this.hipsBase.y;
  }

  updateFace(dt) {
    const em = this.vrm.expressionManager;
    if (!em) return;
    const want = {};
    const live = this.t < this.expr.until;
    if (live && this.expr.name !== 'neutral') want[this.expr.name] = this.expr.value;
    else if (this.speaking) want.relaxed = 0.25; // pleasant face while talking
    else want.relaxed = 0.15;
    // blinking (natural random intervals, sometimes double blink)
    if (this.blinkT < 0 && this.t > this.blinkAt) this.blinkT = 0;
    let blink = 0;
    if (this.blinkT >= 0) {
      this.blinkT += dt;
      blink = Math.sin(Math.min(1, this.blinkT / 0.16) * Math.PI);
      if (this.blinkT > 0.16) { this.blinkT = -1; this.blinkAt = this.t + (Math.random() < 0.15 ? 0.25 : 2 + Math.random() * 3.5); }
    }
    if (want.happy) blink = Math.max(blink * 0.4, 0); // happy already squints
    want.blink = blink;
    // lip sync
    if (this.speaking && this.t - this.lastMouth > 0.25) {
      // no level from the phone: speak with a natural random syllable rhythm
      this.mouthTarget = 0.25 + 0.6 * Math.abs(Math.sin(this.t * 11) * Math.sin(this.t * 4.3 + 1));
    }
    this.mouthLevel += (this.mouthTarget - this.mouthLevel) * (1 - Math.exp(-25 * dt));
    const mo = this.mouthLevel;
    const vowel = Math.floor(this.t * 7) % 5;
    const shapes = ['aa', 'oh', 'ee', 'aa', 'ih'];
    for (const s of ['aa', 'ih', 'ou', 'ee', 'oh']) want[s] = 0;
    if (mo > 0.03) { want[shapes[vowel]] = mo * 0.9; want.aa = Math.max(want.aa, mo * 0.5); }
    if (want.happy) for (const s of ['aa', 'oh', 'ee', 'ih']) want[s] *= 0.7;
    const names = new Set([...Object.keys(this.exprValues), ...Object.keys(want)]);
    for (const n of names) {
      const cur = this.exprValues[n] || 0;
      const tgt = want[n] || 0;
      const speed = n === 'blink' || ['aa', 'ih', 'ou', 'ee', 'oh'].includes(n) ? 40 : 6;
      const v = cur + (tgt - cur) * (1 - Math.exp(-speed * dt));
      this.exprValues[n] = v;
      try { em.setValue(n, v); } catch (e) { /* model without this expression */ }
    }
  }

  updateGaze(dt, pose) {
    // look at the viewer, with small natural glances away
    if (this.t > this.nextGaze) {
      const away = Math.random() < 0.35;
      this.gazeShift.set(away ? (Math.random() - 0.5) * 0.8 : 0, away ? (Math.random() - 0.4) * 0.3 : 0, 0);
      this.nextGaze = this.t + (away ? 0.7 + Math.random() : 2 + Math.random() * 3);
    }
    const p = this.camera.position.clone().add(this.gazeShift);
    if (pose.lookAway) p.add(new THREE.Vector3(...pose.lookAway));
    this.lookTarget.position.lerp(p, 1 - Math.exp(-6 * dt));
  }
}
