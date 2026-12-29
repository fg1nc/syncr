// Writes every icon file from the SVGs beside this script:
//
//   npm install --prefix <directory> playwright-core@1.66.1
//   NODE_PATH=<directory>/node_modules node icons/render.cjs
//
// Needs a Mac, for iconutil, and Chrome. SYNCR_BROWSER names another Chromium executable.
// Commit the files it writes: no build runs it.
'use strict';
const { chromium } = require('playwright-core');
const { execFileSync } = require('child_process');
const fs = require('fs');
const os = require('os');
const path = require('path');

const repo = path.join(__dirname, '..');
const read = name => fs.readFileSync(path.join(__dirname, name), 'utf8');
const states = directory => fs.readdirSync(path.join(__dirname, directory)).filter(f => f.endsWith('.svg')).map(f => path.basename(f, '.svg'));
function write(file, bytes) {
  const target = path.join(repo, file);
  fs.mkdirSync(path.dirname(target), { recursive: true });
  fs.writeFileSync(target, bytes);
}

/** A Windows icon holding one PNG per size. */
function ico(images) {
  const head = Buffer.alloc(6 + 16 * images.length);
  head.writeUInt16LE(1, 2);
  head.writeUInt16LE(images.length, 4);
  let at = head.length;
  images.forEach(({ size, png }, i) => {
    const entry = 6 + 16 * i;
    head.writeUInt8(size % 256, entry);
    head.writeUInt8(size % 256, entry + 1);
    head.writeUInt16LE(1, entry + 4);
    head.writeUInt16LE(32, entry + 6);
    head.writeUInt32LE(png.length, entry + 8);
    head.writeUInt32LE(at, entry + 12);
    at += png.length;
  });
  return Buffer.concat([head, ...images.map(image => image.png)]);
}

(async () => {
  const executablePath = process.env.SYNCR_BROWSER;
  const browser = await chromium.launch(executablePath ? { executablePath } : { channel: 'chrome' });
  const page = await browser.newPage();
  const png = async (svg, width, height = width) => {
    await page.setViewportSize({ width, height });
    await page.setContent(`<style>body{margin:0}svg{display:block;width:${width}px;height:${height}px}</style>${svg}`);
    return page.screenshot({ omitBackground: true });
  };

  const app = read('app.svg');
  const small = read('app-16.svg');
  const tray = Object.fromEntries(states('tray').map(state => [state, read(`tray/${state}.svg`)]));

  // Only the smallest macOS size needs its own drawing: the others have the pixels for the full one.
  const temporary = fs.mkdtempSync(path.join(os.tmpdir(), 'syncr-icons-'));
  const iconset = path.join(temporary, 'Syncr.iconset');
  fs.mkdirSync(iconset);
  for (const size of [16, 32, 128, 256, 512]) {
    fs.writeFileSync(path.join(iconset, `icon_${size}x${size}.png`), await png(size === 16 ? small : app, size));
    fs.writeFileSync(path.join(iconset, `icon_${size}x${size}@2x.png`), await png(app, 2 * size));
  }
  const icns = path.join(temporary, 'Syncr.icns');
  execFileSync('iconutil', ['--convert', 'icns', '--output', icns, iconset]);
  write('macos/SyncrMenuBar/Resources/Syncr.icns', fs.readFileSync(icns));
  fs.rmSync(temporary, { recursive: true });

  for (const state of states('menu')) {
    const svg = read(`menu/${state}.svg`);
    write(`macos/SyncrMenuBar/Resources/menu-${state}.png`, await png(svg, 21, 18));
    write(`macos/SyncrMenuBar/Resources/menu-${state}@2x.png`, await png(svg, 42, 36));
  }

  // Windows and Linux icons fill their square, so the margin and the shadow of the macOS grid go.
  const square = app.replace('viewBox="0 0 1024 1024"', 'viewBox="100 100 824 824"').replace(' filter="url(#shadow)"', '');
  const images = async (sizes, drawing) => {
    const result = [];
    for (const size of sizes) result.push({ size, png: await png(drawing(size), size) });
    return result;
  };
  write('windows/SyncrTray/SyncrTray.ico', ico(await images([16, 20, 24, 32, 48, 64, 256], size => size < 32 ? tray.watching : square)));
  write('packaging/syncr.png', await png(square, 256));
  for (const [state, svg] of Object.entries(tray)) {
    // One image for each Windows display scale from 100% to 300%.
    write(`windows/SyncrTray/tray-${state}.ico`, ico(await images([16, 20, 24, 28, 32, 40, 48], () => svg)));
    for (const { size, png: bytes } of await images([16, 24, 32, 48], () => svg))
      write(`syncr-cli/src/main/resources/io/fginc/syncr/cli/tray-${state}-${size}.png`, bytes);
  }
  await browser.close();
})().catch(error => { console.error(error); process.exit(1); });
