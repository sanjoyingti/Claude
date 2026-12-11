// Sound made on the fly with Web Audio (no sound files needed): gunshots, hits, footsteps, engine, zone.
export class Sound {
  constructor() { this.ctx = null; this.on = true; this.volume = 0.7; }
  unlock() {
    if (this.ctx) { if (this.ctx.state === "suspended") this.ctx.resume(); return; }
    try { this.ctx = new (window.AudioContext || window.webkitAudioContext)(); this.noiseBuf = this.makeNoise(); } catch { this.ctx = null; }
  }
  makeNoise() {
    const b = this.ctx.createBuffer(1, this.ctx.sampleRate * 0.5, this.ctx.sampleRate), d = b.getChannelData(0);
    for (let i = 0; i < d.length; i++) d[i] = Math.random() * 2 - 1;
    return b;
  }
  shot(weaponId, distance = 0) {
    if (!this.ctx || !this.on) return;
    const v = this.volume * Math.max(0, 1 - distance / 400); if (v < 0.02) return;
    const t = this.ctx.currentTime, src = this.ctx.createBufferSource(), f = this.ctx.createBiquadFilter(), g = this.ctx.createGain();
    src.buffer = this.noiseBuf;
    const heavy = weaponId === "sniper" || weaponId === "dmr" || weaponId === "shotgun";
    f.type = "lowpass"; f.frequency.value = (heavy ? 1400 : 2600) * (1 - Math.min(0.7, distance / 300));
    g.gain.setValueAtTime(v * (heavy ? 1 : 0.7), t); g.gain.exponentialRampToValueAtTime(0.001, t + (heavy ? 0.45 : 0.18));
    src.connect(f).connect(g).connect(this.ctx.destination); src.start(t); src.stop(t + 0.5);
  }
  tone(freq, dur, type = "sine", vol = 0.3) {
    if (!this.ctx || !this.on) return;
    const t = this.ctx.currentTime, o = this.ctx.createOscillator(), g = this.ctx.createGain();
    o.type = type; o.frequency.value = freq;
    g.gain.setValueAtTime(vol * this.volume, t); g.gain.exponentialRampToValueAtTime(0.001, t + dur);
    o.connect(g).connect(this.ctx.destination); o.start(t); o.stop(t + dur);
  }
  hit() { this.tone(1200, 0.06, "square", 0.15); }
  hurt() { this.tone(140, 0.2, "sawtooth", 0.25); }
  pickup() { this.tone(660, 0.08); setTimeout(() => this.tone(990, 0.08), 70); }
  reload() { this.tone(300, 0.05, "square", 0.2); setTimeout(() => this.tone(500, 0.05, "square", 0.2), 250); }
  kill() { this.tone(880, 0.12, "triangle", 0.3); setTimeout(() => this.tone(1320, 0.18, "triangle", 0.3), 110); }
  alarm() { this.tone(520, 0.3, "sine", 0.25); setTimeout(() => this.tone(390, 0.4, "sine", 0.25), 320); }
}
