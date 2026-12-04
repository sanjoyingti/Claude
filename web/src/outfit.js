// Repaints the model's clothes from an outfit description (colours + pattern per garment) that the AI
// read from a photo. The original texture's shading (folds, seams, pockets) is kept, only colour and
// pattern change. The cut of the clothes comes from the 3D model itself.
import * as THREE from 'three';

const GROUPS = {
  top: /top|shirt|blouse|jacket|outer|onepiece|one_piece|dress|coat|hood|sweater|kurta|tshirt|t-shirt|upper/i,
  bottom: /bottom|pant|skirt|short|jean|trouser|leg(?!s?_?skin)|lower|salwar/i,
  shoes: /shoe|boot|sock|sneaker|heel|sandal|foot/i,
  hair: /hair/i,
};

function groupOf(name) {
  if (/skin|face|eye|brow|mouth|body_00/i.test(name)) return null;
  for (const g of ['shoes', 'bottom', 'top', 'hair']) if (GROUPS[g].test(name)) return g;
  if (/cloth|accessory|acc/i.test(name)) return 'top';
  return null;
}

function imageOf(tex) { return tex?.image || tex?.source?.data || null; }

function drawPattern(ctx, w, h, g) {
  const c1 = g.color || '#ffffff', c2 = g.color2 || shade(c1, -0.35), c3 = g.color3 || shade(c1, 0.3);
  const u = Math.max(w, h) / 64 * (g.scale || 1);
  ctx.fillStyle = c1; ctx.fillRect(0, 0, w, h);
  switch (g.pattern) {
    case 'stripes': case 'vstripes':
      ctx.fillStyle = c2; for (let x = 0; x < w; x += u * 3) ctx.fillRect(x, 0, u * 1.2, h); break;
    case 'hstripes': case 'breton':
      ctx.fillStyle = c2; for (let y = 0; y < h; y += u * 3) ctx.fillRect(0, y, w, u * 1.2); break;
    case 'pinstripes':
      ctx.fillStyle = c2; for (let x = 0; x < w; x += u * 2) ctx.fillRect(x, 0, Math.max(1, u * 0.15), h); break;
    case 'checks': case 'plaid': case 'tartan': {
      ctx.globalAlpha = 0.55; ctx.fillStyle = c2;
      for (let x = 0; x < w; x += u * 4) ctx.fillRect(x, 0, u * 2, h);
      for (let y = 0; y < h; y += u * 4) ctx.fillRect(0, y, w, u * 2);
      ctx.globalAlpha = 0.8; ctx.fillStyle = c3;
      for (let x = u; x < w; x += u * 4) ctx.fillRect(x, 0, u * 0.2, h);
      for (let y = u; y < h; y += u * 4) ctx.fillRect(0, y, w, u * 0.2);
      ctx.globalAlpha = 1; break; }
    case 'gingham':
      ctx.globalAlpha = 0.5; ctx.fillStyle = c2;
      for (let x = 0; x < w; x += u * 2) ctx.fillRect(x, 0, u, h);
      for (let y = 0; y < h; y += u * 2) ctx.fillRect(0, y, w, u);
      ctx.globalAlpha = 1; break;
    case 'dots': case 'polka':
      ctx.fillStyle = c2;
      for (let y = 0; y < h; y += u * 3) for (let x = (y / (u * 3)) % 2 ? u * 1.5 : 0; x < w; x += u * 3) {
        ctx.beginPath(); ctx.arc(x, y, u * 0.6, 0, Math.PI * 2); ctx.fill(); }
      break;
    case 'floral': case 'flowers': {
      let seed = 7; const rnd = () => (seed = (seed * 16807) % 2147483647) / 2147483647;
      for (let i = 0; i < (w * h) / (u * u * 9); i++) {
        const x = rnd() * w, y = rnd() * h, r = u * (0.5 + rnd() * 0.7);
        ctx.fillStyle = rnd() < 0.5 ? c2 : c3;
        for (let k = 0; k < 5; k++) { const a = k / 5 * Math.PI * 2;
          ctx.beginPath(); ctx.ellipse(x + Math.cos(a) * r, y + Math.sin(a) * r, r * 0.75, r * 0.45, a, 0, Math.PI * 2); ctx.fill(); }
        ctx.fillStyle = g.color4 || '#f6d34a'; ctx.beginPath(); ctx.arc(x, y, r * 0.4, 0, Math.PI * 2); ctx.fill();
      }
      break; }
    case 'leopard': case 'animal': {
      let seed = 3; const rnd = () => (seed = (seed * 16807) % 2147483647) / 2147483647;
      for (let i = 0; i < (w * h) / (u * u * 6); i++) {
        const x = rnd() * w, y = rnd() * h, r = u * (0.4 + rnd() * 0.5);
        ctx.fillStyle = c2; ctx.beginPath(); ctx.ellipse(x, y, r, r * 0.7, rnd() * 3, 0, Math.PI * 2); ctx.fill();
        ctx.fillStyle = c3; ctx.beginPath(); ctx.ellipse(x, y, r * 0.5, r * 0.35, rnd() * 3, 0, Math.PI * 2); ctx.fill();
      }
      break; }
    case 'gradient': case 'ombre': {
      const gr = ctx.createLinearGradient(0, 0, 0, h); gr.addColorStop(0, c1); gr.addColorStop(1, c2);
      ctx.fillStyle = gr; ctx.fillRect(0, 0, w, h); break; }
    case 'denim': {
      ctx.fillStyle = c1; ctx.fillRect(0, 0, w, h);
      const id = ctx.getImageData(0, 0, w, h), d = id.data;
      for (let i = 0; i < d.length; i += 4) { const n = ((i / 4) % w + Math.floor(i / 4 / w)) % 3 === 0 ? 18 : -6;
        const r = (Math.random() - 0.5) * 16; d[i] += n + r; d[i + 1] += n + r; d[i + 2] += n + r; }
      ctx.putImageData(id, 0, 0); break; }
    case 'camo': {
      let seed = 11; const rnd = () => (seed = (seed * 16807) % 2147483647) / 2147483647;
      for (const col of [c2, c3, g.color4 || shade(c1, -0.6)]) for (let i = 0; i < (w * h) / (u * u * 20); i++) {
        ctx.fillStyle = col; ctx.beginPath(); ctx.ellipse(rnd() * w, rnd() * h, u * (1 + rnd() * 2), u * (0.6 + rnd()), rnd() * 3, 0, Math.PI * 2); ctx.fill(); }
      break; }
    default: break; // solid
  }
}

function shade(hex, amt) {
  const c = new THREE.Color(hex);
  const hsl = {}; c.getHSL(hsl);
  c.setHSL(hsl.h, hsl.s, Math.max(0, Math.min(1, hsl.l + amt)));
  return '#' + c.getHexString();
}

function repaint(material, g) {
  const tex = material.userData.meeraOrigMap ?? material.map;
  if (!material.userData.meeraOrigMap && material.map) {
    material.userData.meeraOrigMap = material.map;
    material.userData.meeraOrigShade = material.shadeColorFactor?.clone?.();
    material.userData.meeraOrigShadeTex = material.shadeMultiplyTexture ?? null;
  }
  const img = imageOf(tex);
  if (!img || !img.width) return false;
  const W = Math.min(img.width, 1024), H = Math.round(img.height * W / img.width);
  const src = document.createElement('canvas'); src.width = W; src.height = H;
  const sctx = src.getContext('2d', { willReadFrequently: true });
  sctx.drawImage(img, 0, 0, W, H);
  const sd = sctx.getImageData(0, 0, W, H);
  // luminance of the original, normalised so the garment's brightest parts become 1
  const lum = new Float32Array(W * H); const hist = new Uint32Array(256);
  for (let i = 0, p = 0; i < sd.data.length; i += 4, p++) {
    const l = (0.299 * sd.data[i] + 0.587 * sd.data[i + 1] + 0.114 * sd.data[i + 2]) / 255;
    lum[p] = l; if (l > 0.02) hist[Math.min(255, Math.floor(l * 255))]++;
  }
  let total = 0; for (const v of hist) total += v;
  let acc = 0, ref = 1;
  for (let i = 255; i >= 0; i--) { acc += hist[i]; if (acc > total * 0.05) { ref = Math.max(0.05, i / 255); break; } }
  const pat = document.createElement('canvas'); pat.width = W; pat.height = H;
  const pctx = pat.getContext('2d', { willReadFrequently: true });
  drawPattern(pctx, W, H, g);
  const pd = pctx.getImageData(0, 0, W, H);
  for (let i = 0, p = 0; i < pd.data.length; i += 4, p++) {
    const s = Math.min(1.08, lum[p] / ref);
    const k = 0.3 + 0.7 * s;
    pd.data[i] = Math.min(255, pd.data[i] * k);
    pd.data[i + 1] = Math.min(255, pd.data[i + 1] * k);
    pd.data[i + 2] = Math.min(255, pd.data[i + 2] * k);
    pd.data[i + 3] = sd.data[i + 3];
  }
  pctx.putImageData(pd, 0, 0);
  const t = new THREE.CanvasTexture(pat);
  t.flipY = tex.flipY; t.colorSpace = THREE.SRGBColorSpace; t.wrapS = tex.wrapS; t.wrapT = tex.wrapT;
  t.needsUpdate = true;
  material.map = t;
  if (material.shadeMultiplyTexture !== undefined) material.shadeMultiplyTexture = t;
  if (material.shadeColorFactor) material.shadeColorFactor.set(0.82, 0.8, 0.86);
  if (material.color) material.color.set(1, 1, 1);
  material.needsUpdate = true;
  return true;
}

export function applyOutfit(vrm, spec) {
  const done = [];
  if (!vrm || !spec) return done;
  const seen = new Set();
  vrm.scene.traverse((o) => {
    if (!o.isMesh) return;
    for (const m of Array.isArray(o.material) ? o.material : [o.material]) {
      if (!m || seen.has(m)) continue; seen.add(m);
      const name = (m.name || '').replace(/\s*\(Outline\)/i, '');
      const grp = groupOf(name);
      if (!grp) continue;
      let g = spec[grp];
      if (grp === 'hair') { if (!spec.hair) continue; g = { color: spec.hair, pattern: 'solid' }; }
      if (!g || !g.color) continue;
      if (repaint(m, g)) done.push(grp);
    }
  });
  return [...new Set(done)];
}

export function resetOutfit(vrm) {
  vrm?.scene.traverse((o) => {
    if (!o.isMesh) return;
    for (const m of Array.isArray(o.material) ? o.material : [o.material]) {
      if (m?.userData?.meeraOrigMap) {
        m.map = m.userData.meeraOrigMap;
        if (m.shadeMultiplyTexture !== undefined) m.shadeMultiplyTexture = m.userData.meeraOrigShadeTex ?? null;
        if (m.userData.meeraOrigShade && m.shadeColorFactor) m.shadeColorFactor.copy(m.userData.meeraOrigShade);
        delete m.userData.meeraOrigMap; m.needsUpdate = true;
      }
    }
  });
}

// Meera's own look (not copied from anyone): skin tone, hair and eye colour.
export function applyLook(vrm, look) {
  if (!vrm || !look) return [];
  const done = [];
  const seen = new Set();
  vrm.scene.traverse((o) => {
    if (!o.isMesh) return;
    for (const m of Array.isArray(o.material) ? o.material : [o.material]) {
      if (!m || seen.has(m)) continue; seen.add(m);
      const n = m.name || '';
      let color = null;
      if (/skin/i.test(n) && look.skin) color = look.skin;
      else if (/hair/i.test(n) && look.hair) color = look.hair;
      else if (/iris/i.test(n) && look.eyes) color = look.eyes;
      if (color && repaint(m, { color, pattern: 'solid' })) done.push(n);
    }
  });
  return done;
}
