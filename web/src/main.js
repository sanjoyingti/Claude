import { Body } from './body.js';
import { MOTION_NAMES } from './motions.js';
import { applyOutfit, resetOutfit, applyLook } from './outfit.js';
import { applyFigure, DEFAULT_FIGURE } from './figure.js';

const $ = (s) => document.querySelector(s);
const native = window.Android || {
  // browser preview (no phone): fake bridge
  getSettings: () => localStorage.getItem('meera.settings') || '{}',
  saveSettings: (j) => localStorage.setItem('meera.settings', j),
  send: (t) => setTimeout(() => { Meera.say('You said: ' + t); Meera.speaking(true); setTimeout(() => Meera.speaking(false), 2500); }, 300),
  micTap: () => Meera.toast('Mic works on the phone'), pickOutfit: () => Meera.toast('Photo picker opens on the phone'),
  pickModel: () => {}, resetModel: () => {}, test: () => {}, setWake: () => {}, setup: () => {}, ready: () => {},
  getModel: () => localStorage.getItem('meera.model') || '{}', saveModel: (j) => localStorage.setItem('meera.model', j), motionDone: () => {},
};

export const PRESETS = [
  { id: 'south_asian', name: 'Meera — South Asian', file: 'models/south_asian.glb', look: { skin: '#d7a47f' } },
  { id: 'east_asian', name: 'Meera — East Asian', file: 'models/east_asian.glb', look: {} },
  { id: 'southeast_asian', name: 'Meera — Southeast Asian', file: 'models/southeast_asian.glb', look: { skin: '#e7c3a0' } },
  { id: 'african', name: 'Meera — African', file: 'models/african.glb', look: {} },
  { id: 'european', name: 'Meera — European', file: 'models/european.glb', look: {} },
  { id: 'latina', name: 'Meera — Latina', file: 'models/latina.glb', look: { skin: '#ebc6a2' } },
];
const body = new Body($('#stage'));
window.meeraBody = body;
let bubbleTimer = 0;

const Meera = window.Meera = {
  say(text) {
    const b = $('#bubble');
    b.textContent = text; b.classList.add('show');
    clearTimeout(bubbleTimer);
    bubbleTimer = setTimeout(() => b.classList.remove('show'), Math.max(4000, text.length * 75));
  },
  userSaid(text) { const u = $('#heard'); u.textContent = '“' + text + '”'; u.classList.add('show');
    setTimeout(() => u.classList.remove('show'), 3500); },
  state(s) {
    const map = { idle: 'Say “Meera” or tap the mic', wake: 'Listening for “Meera”…', listening: 'Listening…',
      thinking: 'Thinking…', speaking: 'Speaking…', off: 'Tap the mic to talk', setup: 'Finish setup in ⚙︎' };
    $('#status').textContent = map[s] || s;
    document.body.dataset.state = s;
    if (s === 'listening') body.emote('relaxed', 2, 0.6);
    if (s === 'thinking' && !body.isDancing()) body.play('think');
  },
  motion(name, loop) { return body.play(name, { loop: !!loop }); },
  emote(name, sec) { body.emote(name, sec || 3); },
  mouth(level) { body.setMouth(level); },
  speaking(on) { body.setSpeaking(!!on); },
  beat(bpm, onBeat) { body.setBeat(bpm, onBeat); },
  music(on) { body.setMusic(!!on); },
  outfit(spec) {
    try { if (typeof spec === 'string') spec = JSON.parse(spec); } catch (e) { return 'bad'; }
    const done = applyOutfit(body.vrm, spec);
    return done.join(',');
  },
  resetOutfit() { resetOutfit(body.vrm); },
  figure(f) { try { if (typeof f === 'string') f = JSON.parse(f); } catch (e) { return; }
    figure = { ...DEFAULT_FIGURE, ...f }; applyFigure(body.vrm, figure); syncSliders(); },
  look(l) { try { if (typeof l === 'string') l = JSON.parse(l); } catch (e) { return; }
    look = { ...look, ...l }; applyLook(body.vrm, look); },
  getAppearance() { return JSON.stringify({ figure, look }); },
  async loadModel(url, kind) {
    $('#loading').classList.add('show');
    try {
      const r = await body.load(url, kind);
      if (!r.canMove) Meera.toast('Model loaded. It has no skeleton the app recognises, so it can only stand still.');
      else if (!r.face) Meera.toast('Model loaded. It has no face shapes, so her face won\'t move when she talks.');
      else Meera.toast('New model loaded');
    } catch (e) { Meera.toast('Could not load that model: ' + e.message); await loadCurrent(true); }
    $('#loading').classList.remove('show');
  },
  usePreset(id) { native.saveModel?.(JSON.stringify({ preset: id })); look = {}; saveAppearance(); loadCurrent(); },
  toast(msg) { const t = $('#toast'); t.textContent = msg; t.classList.add('show');
    clearTimeout(t._h); t._h = setTimeout(() => t.classList.remove('show'), 3800); },
  settingsChanged() { loadSettingsForm(); },
};

// ------------- UI -------------
$('#send').onclick = sendTyped;
$('#text').addEventListener('keydown', (e) => { if (e.key === 'Enter') sendTyped(); });
function sendTyped() {
  const v = $('#text').value.trim();
  if (!v) return;
  $('#text').value = '';
  native.send(v);
}
$('#mic').onclick = () => native.micTap();
$('#outfitBtn').onclick = () => native.pickOutfit();
$('#gear').onclick = () => { loadSettingsForm(); $('#settings').classList.add('show'); };
$('#closeSettings').onclick = () => $('#settings').classList.remove('show');
$('#movesBtn').onclick = () => $('#moves').classList.toggle('show');

const MOVE_LABELS = { dance: '💃 Dance', dance_bollywood: 'Bollywood', dance_bhangra: 'Bhangra', dance_hiphop: 'Hip-hop',
  dance_pop: 'Pop', dance_disco: 'Disco', dance_sway: 'Slow sway', jump: 'Jump', wave: 'Wave', namaste: 'Namaste',
  laugh: 'Laugh', clap: 'Clap', spin: 'Spin', heart: 'Heart', kick: 'Kick', walk: 'Walk', stretch: 'Stretch',
  thumbsup: 'Thumbs up', salute: 'Salute', shy: 'Shy', think: 'Think', surprised: 'Surprised', sad: 'Sad',
  angry: 'Angry', flykiss: 'Flying kiss', nod: 'Nod', no: 'Shake head', idle: '⏹ Stop' };
for (const [k, label] of Object.entries(MOVE_LABELS)) {
  if (k !== 'dance' && !MOTION_NAMES.includes(k)) continue;
  const b = document.createElement('button'); b.textContent = label;
  b.onclick = () => body.play(k, { loop: k.startsWith('dance') });
  $('#moves').appendChild(b);
}

// ------------- settings -------------
const PROVIDERS = {
  gemini: { label: 'Google Gemini', model: 'gemini-flash-latest' },
  openai: { label: 'OpenAI (ChatGPT)', model: 'gpt-4.1-mini' },
  anthropic: { label: 'Anthropic (Claude)', model: 'claude-haiku-4-5' },
  openrouter: { label: 'OpenRouter', model: 'openrouter/auto' },
  groq: { label: 'Groq', model: 'llama-3.3-70b-versatile' },
  custom: { label: 'Custom API', model: '' },
};
const VOICES = {
  gemini: 'Gemini voice (same key as the brain)', openai: 'OpenAI voice', elevenlabs: 'ElevenLabs',
  custom: 'Custom voice API', android: 'Phone voice (offline, more robotic)',
};
function fillSelect(sel, obj) { sel.innerHTML = ''; for (const [k, v] of Object.entries(obj)) {
  const o = document.createElement('option'); o.value = k; o.textContent = typeof v === 'string' ? v : v.label; sel.appendChild(o); } }
fillSelect($('#brainProvider'), PROVIDERS);
fillSelect($('#voiceProvider'), VOICES);

let S = {};
function loadSettingsForm() {
  try { S = JSON.parse(native.getSettings() || '{}'); } catch (e) { S = {}; }
  S.brain ??= { provider: 'gemini', keys: {}, models: {} };
  S.brain.keys ??= {}; S.brain.models ??= {}; S.brain.custom ??= { baseUrl: '', key: '', model: '', format: 'openai' };
  S.voice ??= { provider: 'gemini' };
  S.listen ??= { wake: true, lang: 'en-IN' };
  S.persona ??= { userName: '', extra: '' };
  $('#brainProvider').value = S.brain.provider;
  showBrain();
  $('#voiceProvider').value = S.voice.provider;
  showVoice();
  $('#wake').checked = S.listen.wake !== false;
  $('#lang').value = S.listen.lang || 'en-IN';
  $('#userName').value = S.persona.userName || '';
  $('#extra').value = S.persona.extra || '';
}
function showBrain() {
  const p = $('#brainProvider').value;
  const custom = p === 'custom';
  $('#brainCustom').style.display = custom ? 'block' : 'none';
  $('#brainStd').style.display = custom ? 'none' : 'block';
  $('#brainKey').value = S.brain.keys[p] || '';
  $('#brainModel').value = S.brain.models[p] || PROVIDERS[p].model;
  $('#cBase').value = S.brain.custom.baseUrl || '';
  $('#cKey').value = S.brain.custom.key || '';
  $('#cModel').value = S.brain.custom.model || '';
  $('#cFormat').value = S.brain.custom.format || 'openai';
  $('#keyHelp').innerHTML = p === 'gemini' ? 'Free key: aistudio.google.com → Get API key' : '';
}
function showVoice() {
  const v = $('#voiceProvider').value;
  const vs = S.voice[v] || {};
  for (const id of ['vKey', 'vBase', 'vModel', 'vVoice']) $('#' + id).parentElement.style.display = 'none';
  const show = (id, val, ph) => { $('#' + id).parentElement.style.display = 'block'; $('#' + id).value = val || ''; $('#' + id).placeholder = ph || ''; };
  if (v === 'gemini') { show('vModel', vs.model, 'gemini-2.5-flash-preview-tts'); show('vVoice', vs.voice, 'Aoede'); }
  if (v === 'openai') { show('vKey', vs.key, 'sk-…'); show('vModel', vs.model, 'gpt-4o-mini-tts'); show('vVoice', vs.voice, 'shimmer'); }
  if (v === 'elevenlabs') { show('vKey', vs.key, 'ElevenLabs key'); show('vModel', vs.model, 'eleven_multilingual_v2'); show('vVoice', vs.voice, 'voice ID'); }
  if (v === 'custom') { show('vBase', vs.baseUrl, 'https://…/v1  (OpenAI-style /audio/speech)'); show('vKey', vs.key, 'key'); show('vModel', vs.model, 'model'); show('vVoice', vs.voice, 'voice'); }
}
function stashBrain(prev) {
  if (prev === 'custom') S.brain.custom = { baseUrl: $('#cBase').value.trim(), key: $('#cKey').value.trim(), model: $('#cModel').value.trim(), format: $('#cFormat').value };
  else { S.brain.keys[prev] = $('#brainKey').value.trim(); S.brain.models[prev] = $('#brainModel').value.trim(); }
}
function stashVoice(prev) {
  S.voice[prev] = { key: $('#vKey').value.trim(), baseUrl: $('#vBase').value.trim(), model: $('#vModel').value.trim(), voice: $('#vVoice').value.trim() };
}
let curBrain = null, curVoice = null;
$('#brainProvider').onfocus = () => { curBrain = $('#brainProvider').value; };
$('#brainProvider').onchange = () => { stashBrain(curBrain || S.brain.provider); S.brain.provider = $('#brainProvider').value; curBrain = S.brain.provider; showBrain(); };
$('#voiceProvider').onfocus = () => { curVoice = $('#voiceProvider').value; };
$('#voiceProvider').onchange = () => { stashVoice(curVoice || S.voice.provider); S.voice.provider = $('#voiceProvider').value; curVoice = S.voice.provider; showVoice(); };
function collect() {
  stashBrain($('#brainProvider').value); S.brain.provider = $('#brainProvider').value;
  stashVoice($('#voiceProvider').value); S.voice.provider = $('#voiceProvider').value;
  S.listen = { wake: $('#wake').checked, lang: $('#lang').value };
  S.persona = { userName: $('#userName').value.trim(), extra: $('#extra').value.trim() };
  return JSON.stringify(S);
}
$('#save').onclick = () => { native.saveSettings(collect()); Meera.toast('Saved'); $('#settings').classList.remove('show'); };
$('#testBrain').onclick = () => { native.saveSettings(collect()); native.test('brain'); };
$('#testVoice').onclick = () => { native.saveSettings(collect()); native.test('voice'); };
$('#perms').onclick = () => native.setup();
$('#modelPick').onclick = () => native.pickModel();
$('#modelReset').onclick = () => Meera.usePreset(PRESETS[0].id);
$('#outfitReset').onclick = () => { Meera.resetOutfit(); native.outfitReset?.(); };

// ------------- appearance (figure sliders + look) -------------
let figure = { ...DEFAULT_FIGURE }, look = {};
try { const a = JSON.parse(native.getAppearance?.() || '{}'); if (a.figure) figure = { ...figure, ...a.figure }; if (a.look) look = a.look; } catch (e) {}
const SLIDERS = { height: 'Height', weight: 'Slim ↔ Heavy', curves: 'Hips & curves', shoulders: 'Shoulders', bust: 'Chest', legs: 'Leg length' };
for (const [k, label] of Object.entries(SLIDERS)) {
  const row = document.createElement('label'); row.className = 'slider';
  row.innerHTML = `<span>${label}</span><input type="range" min="0" max="1" step="0.01" data-k="${k}">`;
  row.querySelector('input').oninput = (e) => { figure[k] = +e.target.value; applyFigure(body.vrm, figure); };
  row.querySelector('input').onchange = saveAppearance;
  $('#figureSliders').appendChild(row);
}
function syncSliders() { document.querySelectorAll('#figureSliders input').forEach((i) => { i.value = figure[i.dataset.k]; }); }
function saveAppearance() { native.saveAppearance?.(JSON.stringify({ figure, look })); }
for (const id of ['skin', 'hair', 'eyes']) {
  $('#look_' + id).oninput = (e) => { look[id] = e.target.value; applyLook(body.vrm, { [id]: e.target.value }); };
  $('#look_' + id).onchange = saveAppearance;
}
$('#figureReset').onclick = () => { figure = { ...DEFAULT_FIGURE }; look = {}; applyFigure(body.vrm, figure); syncSliders(); saveAppearance();
  loadCurrent(); };
$('#figurePhoto').onclick = () => native.pickFigure?.();
$('#lookBtn').onclick = () => { syncSliders(); $('#appearance').classList.add('show'); };
$('#closeAppearance').onclick = () => $('#appearance').classList.remove('show');

// ------------- start -------------
function currentModel() {
  let m = {}; try { m = JSON.parse(native.getModel?.() || '{}'); } catch (e) {}
  if (m.url) return m;
  const p = PRESETS.find((x) => x.id === m.preset) || PRESETS[0];
  return { url: p.file, kind: 'glb', preset: p.id };
}
async function loadCurrent(fallback) {
  const m = fallback ? { url: PRESETS[0].file, kind: 'glb', preset: PRESETS[0].id } : currentModel();
  try { await body.load(m.url, m.kind); }
  catch (e) { Meera.toast('Model failed: ' + e.message); if (!fallback) return loadCurrent(true); }
}
const sel = $('#presetSel');
for (const p of PRESETS) { const o = document.createElement('option'); o.value = p.id; o.textContent = p.name; sel.appendChild(o); }
sel.value = currentModel().preset || '';
sel.onchange = () => Meera.usePreset(sel.value);
body.onReady = () => {
  $('#loading').classList.remove('show');
  const m = currentModel();
  const preset = PRESETS.find((x) => x.id === m.preset);
  const lk = Object.keys(look).length ? look : (preset?.look || {});
  applyFigure(body.vrm, figure);
  if (Object.keys(lk).length) applyLook(body.vrm, lk);
  syncSliders();
  try { const o = native.getOutfit?.(); if (o) applyOutfit(body.vrm, JSON.parse(o)); } catch (e) {}
  if (body.canMove) body.play('wave');
};
loadCurrent();
native.ready();
