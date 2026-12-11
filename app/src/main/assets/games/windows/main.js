// Arin's Windows shell for this game (Electron): opens game/index.html in a window. F11 switches fullscreen.
// --arin-smoke (used on GitHub before packaging): opens the game for 10 seconds and fails on any JavaScript error.
const { app, BrowserWindow, protocol, net, Menu } = require('electron');
const path = require('path');
const { pathToFileURL } = require('url');

const SMOKE = process.argv.includes('--arin-smoke');
const GAME = path.join(__dirname, 'game');

// app://game/... behaves like a normal https site: ES modules, fetch of the game's own files, audio and storage all work.
protocol.registerSchemesAsPrivileged([
  { scheme: 'app', privileges: { standard: true, secure: true, supportFetchAPI: true, stream: true, corsEnabled: true } }
]);

function serveGame() {
  protocol.handle('app', (request) => {
    let rel = decodeURIComponent(new URL(request.url).pathname).replace(/^\/+/, '');
    if (!rel) rel = 'index.html';
    const file = path.normalize(path.join(GAME, rel));
    if (file !== GAME && !file.startsWith(GAME + path.sep)) return new Response('Not found', { status: 404 });
    return net.fetch(pathToFileURL(file).toString());
  });
}

function smokeTest(win) {
  const problems = [];
  const warnings = [];
  let done = false;
  win.webContents.on('console-message', (event, level, message, line, sourceId) => {
    const where = sourceId ? ' (' + String(sourceId).replace('app://game/', 'game/') + ':' + line + ')' : '';
    if (level >= 3) problems.push(message + where);
    else if (level === 2) warnings.push(message + where);
  });
  win.webContents.on('render-process-gone', (event, details) => {
    problems.push('The game page crashed (' + details.reason + ')');
    finish('{}');
  });
  win.webContents.on('did-fail-load', (event, code, desc, url) => {
    if (code !== -3) problems.push("Couldn't load " + url + ': ' + desc);
  });
  function finish(info) {
    if (done) return;
    done = true;
    // GitHub's machines have no graphics card: a WebGL warning there isn't an error in the game.
    const real = problems.filter((p) => !/webgl|gpu process|context lost|swiftshader/i.test(p));
    console.log('ARIN-SMOKE page: ' + info);
    warnings.slice(0, 20).forEach((w) => console.log('warning: ' + w));
    if (real.length) {
      real.slice(0, 40).forEach((p) => console.log('error: ' + p));
      console.log('ARIN-SMOKE: FAILED');
      app.exit(1);
    } else {
      console.log('ARIN-SMOKE: OK');
      app.exit(0);
    }
  }
  setTimeout(async () => {
    let info = '{}';
    try {
      info = await win.webContents.executeJavaScript(
        'JSON.stringify({title: document.title, canvases: document.querySelectorAll("canvas").length, ' +
        'text: ((document.body && document.body.innerText) || "").trim().slice(0, 120)})');
      const p = JSON.parse(info);
      if (!p.canvases && !p.text) problems.push('The game shows nothing: no canvas and no text on the page after 10 seconds.');
    } catch (e) {
      problems.push('Could not look at the game page: ' + e.message);
    }
    finish(info);
  }, 10000);
}

function createWindow() {
  Menu.setApplicationMenu(null);
  const win = new BrowserWindow({
    width: 1280,
    height: 720,
    backgroundColor: '#000000',
    autoHideMenuBar: true,
    webPreferences: { contextIsolation: true, sandbox: true, backgroundThrottling: !SMOKE }
  });
  win.webContents.on('before-input-event', (event, input) => {
    if (input.type === 'keyDown' && input.key === 'F11') {
      win.setFullScreen(!win.isFullScreen());
      event.preventDefault();
    }
  });
  if (SMOKE) smokeTest(win);
  win.loadURL('app://game/index.html');
}

app.whenReady().then(() => {
  serveGame();
  createWindow();
});
app.on('window-all-closed', () => app.quit());
