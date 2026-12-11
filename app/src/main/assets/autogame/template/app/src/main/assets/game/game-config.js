// ============================================================================
// GAME CONFIG — the part of the game Arin's Auto Game Maker writes for each game.
// The engine (engine/*.js) reads everything from here. Change values, add weapons,
// items, colours, modes; add your own logic in custom.js.
// ============================================================================
export default {
  title: "Island Royale",
  subtitle: "Last one standing wins",
  // "battle_royale" | "deathmatch" | "zombies"
  mode: "battle_royale",
  // "third" (over the shoulder) | "first"
  camera: "third",

  map: {
    size: 900,            // metres, square island
    seed: 1337,
    hilliness: 1.0,       // 0 = flat, 2 = mountains
    waterLevel: 0,
    towns: 6,             // clusters of buildings
    buildingsPerTown: 9,
    trees: 1400,
    rocks: 260,
    colors: { grass: "#5f8f3e", sand: "#d8c78f", rock: "#7d7468", water: "#2f74a8", sky: "#9fc9ef", fog: "#b9d4ea", wall: "#c9b79c", roof: "#8a4b3a", trunk: "#6b4a2b", leaves: "#3f6f2e" },
    fogFar: 420,
  },

  match: {
    players: 50,          // total fighters including you (bots fill the rest), max 100
    teamSize: 1,          // 1 = solo, 2 = duo, 4 = squad (bots fill your team)
    botDifficulty: 0.55,  // 0..1 (aim, reaction)
    planeDrop: true,      // battle royale: start in a plane and jump
    killsToWin: 30,       // deathmatch
    respawn: false,       // deathmatch sets true
    zombieWaves: 10,      // zombies mode
  },

  zone: {                 // battle royale shrinking safe zone (seconds, fraction of map, damage per second)
    phases: [
      { wait: 60, shrink: 45, radius: 0.36, dps: 1 },
      { wait: 45, shrink: 40, radius: 0.20, dps: 2 },
      { wait: 40, shrink: 35, radius: 0.10, dps: 4 },
      { wait: 30, shrink: 30, radius: 0.04, dps: 7 },
      { wait: 20, shrink: 25, radius: 0.012, dps: 12 },
    ],
  },

  player: {
    health: 100, speed: 6.2, sprint: 9.5, crouchSpeed: 3, jump: 6.5,
    lookSensitivity: 1.0, autoPickup: true, autoFireOnAim: false,
    color: "#2f6fd6", skin: "#e0b088",
    model: "",           // optional .glb URL (assets/models/...) — leave "" for the built-in low-poly soldier
  },

  // Weapons: damage per bullet, rpm, mag, reload s, spread (deg), range m, pellets, zoom (fov multiplier)
  weapons: [
    { id: "pistol", name: "P92 Pistol", slot: 2, damage: 22, rpm: 300, mag: 15, reload: 1.4, spread: 1.6, range: 70,  pellets: 1, zoom: 1.2, ammo: "9mm",   auto: false, color: "#333" },
    { id: "smg",    name: "UMP Vector", slot: 1, damage: 17, rpm: 800, mag: 30, reload: 1.9, spread: 2.4, range: 90,  pellets: 1, zoom: 1.3, ammo: "9mm",   auto: true,  color: "#444" },
    { id: "ar",     name: "M7 Rifle",   slot: 1, damage: 26, rpm: 650, mag: 30, reload: 2.2, spread: 1.4, range: 220, pellets: 1, zoom: 1.6, ammo: "5.56",  auto: true,  color: "#2b2b2b" },
    { id: "dmr",    name: "SLR Marksman", slot: 1, damage: 52, rpm: 180, mag: 10, reload: 2.6, spread: 0.4, range: 380, pellets: 1, zoom: 3.0, ammo: "7.62", auto: false, color: "#3a3a2a" },
    { id: "sniper", name: "K98 Sniper", slot: 1, damage: 95, rpm: 45,  mag: 5,  reload: 3.2, spread: 0.1, range: 600, pellets: 1, zoom: 6.0, ammo: "7.62",  auto: false, color: "#4a3a2a" },
    { id: "shotgun",name: "S12 Shotgun",slot: 1, damage: 14, rpm: 90,  mag: 5,  reload: 2.8, spread: 7.0, range: 35,  pellets: 9, zoom: 1.2, ammo: "12g",   auto: false, color: "#5a3a1a" },
  ],
  startWeapon: "",        // "" = start empty (battle royale); deathmatch/zombies use "ar"

  // Loot: kind = weapon | ammo | heal | armor | helmet ; weight = how common
  loot: [
    { kind: "weapon", weight: 10 },
    { kind: "ammo",   weight: 12, amount: 30 },
    { kind: "heal",   weight: 7,  amount: 40, name: "First Aid Kit", time: 3 },
    { kind: "heal",   weight: 9,  amount: 15, name: "Bandage", time: 1.5 },
    { kind: "armor",  weight: 5,  amount: 50, name: "Vest" },
    { kind: "helmet", weight: 5,  amount: 30, name: "Helmet" },
  ],
  lootPerBuilding: 4,

  vehicles: { count: 14, speed: 26, color: "#c23b22" },

  zombies: { health: 60, speed: 4.2, damage: 12, perWave: 8, color: "#6d8f4e" },

  ui: {
    accent: "#ffb000",
    winText: "VICTORY — LAST ONE STANDING!",
    loseText: "YOU WERE ELIMINATED",
    language: "en",
  },

  graphics: { quality: "auto" }, // auto | low | medium | high
};
