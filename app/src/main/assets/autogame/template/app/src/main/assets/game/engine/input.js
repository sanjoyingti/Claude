// Controls: on phones a left-side joystick, drag anywhere on the right to look, and on-screen buttons
// (fire, aim, jump, crouch, reload, pick up, car, heal, weapon slots). On computers: WASD, mouse, keys.
export class Input {
  constructor(root, sens = 1) {
    this.root = root;
    this.move = { x: 0, y: 0 };
    this.look = { x: 0, y: 0 };
    this.fire = false;
    this.sprint = false;
    this.actions = new Set();
    this.sens = sens;
    this.stick = null; this.lookTouch = null;
    this.keys = new Set();
    this.joy = root.querySelector("#joy"); this.knob = root.querySelector("#knob");
    root.addEventListener("touchstart", e => this.touchStart(e), { passive: false });
    root.addEventListener("touchmove", e => this.touchMove(e), { passive: false });
    root.addEventListener("touchend", e => this.touchEnd(e), { passive: false });
    root.addEventListener("touchcancel", e => this.touchEnd(e), { passive: false });
    for (const b of root.querySelectorAll("[data-act]")) {
      const act = b.dataset.act;
      const down = e => { e.preventDefault(); e.stopPropagation(); if (act === "fire") this.fire = true; else if (act === "sprint") this.sprint = !this.sprint; else this.actions.add(act); b.classList.add("down"); };
      const up = e => { e.preventDefault(); e.stopPropagation(); if (act === "fire") this.fire = false; b.classList.remove("down"); };
      b.addEventListener("touchstart", down, { passive: false }); b.addEventListener("touchend", up, { passive: false });
      b.addEventListener("mousedown", down); b.addEventListener("mouseup", up);
      b.addEventListener("touchmove", e => { if (act === "fire") { this.dragFireLook(e); } }, { passive: false });
    }
    addEventListener("keydown", e => {
      this.keys.add(e.code); this.kb = true;
      const map = { Space: "jump", KeyC: "crouch", KeyR: "reload", KeyE: "pick", KeyF: "car", KeyH: "heal", Digit1: "slot1", Digit2: "slot2", Digit3: "slot3", KeyQ: "aim", KeyM: "map", Escape: "pause" };
      if (map[e.code]) this.actions.add(map[e.code]);
    });
    addEventListener("keyup", e => this.keys.delete(e.code));
    const canvas = root.querySelector("canvas") || root;
    root.addEventListener("mousedown", e => {
      if (e.target.closest("[data-act],.panel,button")) return;
      if (document.pointerLockElement !== root) root.requestPointerLock?.();
      if (e.button === 0) this.fire = true; if (e.button === 2) this.actions.add("aim");
    });
    addEventListener("mouseup", e => { if (e.button === 0) this.fire = false; });
    addEventListener("mousemove", e => { if (document.pointerLockElement === root) { this.look.x += e.movementX * 0.0022 * this.sens; this.look.y += e.movementY * 0.0022 * this.sens; } });
    root.addEventListener("contextmenu", e => e.preventDefault());
    this.lastFireTouch = null;
  }

  touchStart(e) {
    if (e.target.closest(".panel,button:not([data-act])")) return;
    e.preventDefault();
    for (const t of e.changedTouches) {
      if (t.target.closest?.("[data-act]")) continue;
      if (t.clientX < innerWidth * 0.42 && !this.stick) {
        this.stick = { id: t.identifier, x: t.clientX, y: t.clientY };
        Object.assign(this.joy.style, { left: t.clientX - 60 + "px", top: t.clientY - 60 + "px", opacity: 1 });
        this.knob.style.transform = "translate(0px,0px)";
      } else if (!this.lookTouch) this.lookTouch = { id: t.identifier, x: t.clientX, y: t.clientY };
    }
  }
  touchMove(e) {
    e.preventDefault();
    for (const t of e.changedTouches) {
      if (this.stick && t.identifier === this.stick.id) {
        let dx = t.clientX - this.stick.x, dy = t.clientY - this.stick.y; const d = Math.hypot(dx, dy), m = 55;
        if (d > m) { dx *= m / d; dy *= m / d; }
        this.move.x = dx / m; this.move.y = dy / m;
        this.sprint = d > m * 1.6 ? true : this.sprint && d > m * 0.9;
        this.knob.style.transform = `translate(${dx}px,${dy}px)`;
      } else if (this.lookTouch && t.identifier === this.lookTouch.id) {
        this.look.x += (t.clientX - this.lookTouch.x) * 0.006 * this.sens;
        this.look.y += (t.clientY - this.lookTouch.y) * 0.006 * this.sens;
        this.lookTouch.x = t.clientX; this.lookTouch.y = t.clientY;
      }
    }
  }
  touchEnd(e) {
    for (const t of e.changedTouches) {
      if (this.stick && t.identifier === this.stick.id) { this.stick = null; this.move.x = this.move.y = 0; this.joy.style.opacity = 0.35; this.knob.style.transform = "translate(0,0)"; this.sprint = false; }
      if (this.lookTouch && t.identifier === this.lookTouch.id) this.lookTouch = null;
      if (this.lastFireTouch && t.identifier === this.lastFireTouch.id) this.lastFireTouch = null;
    }
  }
  // Dragging on the fire button also turns the view (like mobile shooters).
  dragFireLook(e) {
    e.preventDefault();
    const t = e.changedTouches[0];
    if (!this.lastFireTouch || this.lastFireTouch.id !== t.identifier) { this.lastFireTouch = { id: t.identifier, x: t.clientX, y: t.clientY }; return; }
    this.look.x += (t.clientX - this.lastFireTouch.x) * 0.006 * this.sens;
    this.look.y += (t.clientY - this.lastFireTouch.y) * 0.006 * this.sens;
    this.lastFireTouch.x = t.clientX; this.lastFireTouch.y = t.clientY;
  }

  read() {
    if (this.kb && !this.stick) {
      const k = this.keys;
      this.move.x = (k.has("KeyD") ? 1 : 0) - (k.has("KeyA") ? 1 : 0);
      this.move.y = (k.has("KeyS") ? 1 : 0) - (k.has("KeyW") ? 1 : 0);
      this.sprint = k.has("ShiftLeft");
    }
    const look = { x: this.look.x, y: this.look.y }; this.look.x = this.look.y = 0;
    const actions = new Set(this.actions); this.actions.clear();
    return { move: this.move, look, fire: this.fire, sprint: this.sprint, actions };
  }
}
