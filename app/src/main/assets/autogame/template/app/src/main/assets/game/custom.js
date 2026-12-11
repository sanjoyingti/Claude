// Game-specific logic Arin's Auto Game Maker adds for each game (new rules, events, missions, power-ups…).
// The engine calls these if they exist. `game` gives access to everything: game.player, game.fighters,
// game.world, game.loot, game.cars, game.zone, game.hud.toast(text), game.dropItem(item, pos), game.addBot(...).
export function onStart(game) {}
export function onUpdate(game, dt) {}
export function onKill(victim, killer, game) {}
export function onEnd(game, result) {}
