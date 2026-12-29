// Run with Node, playwright-core and Chrome. On Windows the device-to-device part is skipped: syncr has none there.
// node tools/dashboard_smoke.cjs syncr-cli/build/install/syncr/bin/syncr
const assert = require('node:assert/strict');
const { execFileSync } = require('node:child_process');
const fs = require('node:fs');
const net = require('node:net');
const os = require('node:os');
const path = require('node:path');
const { setTimeout: delay } = require('node:timers/promises');
const { chromium } = require('playwright-core');

const windows = process.platform === 'win32';
const binary = fs.realpathSync(process.argv[2]);
const base = fs.realpathSync.native(fs.mkdtempSync(path.join(windows ? os.tmpdir() : '/tmp', 'syncr-web-')));
const pass = 'temporary dashboard passphrase';
const profiles = [];
const errors = [];
const button = (parent, name) => parent.getByRole('button', { name, exact: true });
const folder = name => fs.mkdtempSync(path.join(base, name + ' '));
const file = root => path.join(root, 'sample.txt');
const main = page => page.locator('#main');
const details = page => page.locator('#details');
const dialog = page => page.locator('#dialog');
const nav = (page, name) => page.locator('#nav').getByRole('button', { name }).click();
const row = (page, root) => main(page).locator('.row.sync').filter({ hasText: root });
const toast = (page, text) => page.locator('#toast').filter({ hasText: text }).waitFor();
const passphrase = page => main(page).getByLabel('Passphrase', { exact: true });

// The native clients consume these same opaque status keys, never provider messages.
async function notice(page, kind) {
  await page.waitForFunction(async kind => {
    const response = await fetch('/api/status', { headers: { 'X-Syncr-Session': sessionStorage.getItem('syncr-session') } });
    const keys = (await response.json()).notices;
    return keys.every(k => /^[a-z0-9-]+$/.test(k)) && keys.some(k => k === kind || k.startsWith(kind + '-'));
  }, kind, { polling: 500, timeout: 10000 });
}

async function expectBytes(root, bytes) {
  for (let i = 0; i < 240; i++) {
    if (fs.existsSync(file(root)) && fs.readFileSync(file(root), 'utf8') === bytes) return;
    await delay(250);
  }
  assert.fail('Did not receive expected bytes in ' + root);
}

async function device(browser, name) {
  const home = folder(name);
  // An installDist launcher reads XDG_CONFIG_HOME, a release one SYNCR_CONFIG: both must name the same place.
  const config = path.join(home, 'syncr');
  const env = { PATH: process.env.PATH, HOME: home, JAVA_HOME: process.env.JAVA_HOME,
    SYNCR_CONFIG: config, XDG_CONFIG_HOME: home, LANG: 'en_US.UTF-8' };
  if (windows) for (const k of ['SystemRoot', 'ComSpec', 'PATHEXT', 'TEMP', 'TMP', 'USERPROFILE', 'LOCALAPPDATA', 'APPDATA']) env[k] = process.env[k];
  // The detached daemon inherits piped output on Windows, and waiting for that pipe would never end.
  const daemon = op => windows
    ? execFileSync(process.env.ComSpec, ['/d', '/c', binary, 'daemon', op], { cwd: home, env, timeout: 60000, stdio: 'ignore' })
    : execFileSync(binary, ['daemon', op], { cwd: home, env, timeout: 30000, stdio: 'pipe' });
  const page = await (await browser.newContext()).newPage();
  profiles.push({ daemon, config, page });
  page.setDefaultTimeout(45000);
  page.on('pageerror', e => errors.push(e.message));
  daemon('start');
  async function signIn() {
    const launch = windows
      ? execFileSync(process.env.ComSpec, ['/d', '/c', binary, 'ui'], { cwd: home, env, timeout: 30000 })
      : execFileSync(binary, ['ui'], { cwd: home, env, timeout: 30000 });
    const link = launch.toString().split(/\r?\n/)[0];
    try {
      await page.goto(link);
      assert.equal((await page.request.get(link)).status(), 403);
    } catch { throw Error('Could not sign in with a single-use link'); }
    await page.getByRole('heading', { name: 'Welcome to Syncr' }).waitFor();
    assert.ok(!page.url().includes('?'));
    assert.ok(!(await page.context().cookies()).some(c => c.name.startsWith('syncr_')));
  }
  await signIn();
  await page.reload();
  await page.getByRole('heading', { name: 'Welcome to Syncr' }).waitFor();
  if (name === 'alpha') {
    const other = await page.context().newPage();
    await other.goto(fs.readFileSync(path.join(config, 'ui.url'), 'utf8').trim());
    await other.getByText('You are signed out').waitFor();
    await other.close();
    await nav(page, 'Settings');
    await button(page, 'Sign out').click();
    await page.getByText('You are signed out').waitFor();
    assert.ok(!await page.evaluate(() => sessionStorage.getItem('syncr-session')));
    await signIn();
    console.log('Passed single-use login, reload, tab isolation and sign-out');
  }
  return page;
}

/** Opens a folder's details in Syncs, whatever page is on screen. */
async function open(page, root) {
  await nav(page, 'Syncs');
  await row(page, root).locator('button.name').click();
  await button(details(page), 'Open files').waitFor();
  return details(page);
}

async function syncNow(page, root, expected = 'is synced') {
  await button(await open(page, root), 'Sync now').click();
  await toast(page, expected);
}

/** Starts adding a folder, from the welcome page or from the button. */
async function start(page, choice) {
  await nav(page, 'Files');
  const add = button(main(page), 'Add a folder');
  const offer = main(page).getByRole('button', { name: new RegExp('^' + choice) });
  await add.or(offer).first().waitFor();
  if (await add.isVisible()) await add.click();
  await offer.click();
}

const next = page => button(main(page), 'Continue').click();

async function choose(page, root) {
  await main(page).getByLabel('Folder', { exact: true }).fill(root);
  await next(page);
}

async function twice(scope, value) {
  await scope.locator('[name=passphrase]').fill(value);
  await scope.locator('[name=again]').fill(value);
}

async function finish(page) {
  await button(main(page), 'Start syncing').click();
  await page.getByRole('heading', { name: /is syncing$/ }).waitFor();
}

/** Runs one Advanced operation and checks what it says. */
async function advanced(page, root, title, { fill, confirm, expected }) {
  await button(await open(page, root), 'Advanced').click();
  await main(page).locator('.option').filter({ has: page.getByText(title, { exact: true }) }).getByRole('button').first().click();
  if (fill) await fill(dialog(page));
  if (confirm) {
    await button(dialog(page), confirm).click();
    await dialog(page).locator('.log').filter({ hasText: expected }).waitFor();
    await button(dialog(page), 'Close').click();
  } else await toast(page, expected);
  console.log('Passed ' + title.toLowerCase());
}

async function peer(a, b) {
  const source = folder('peer A');
  const dest = folder('peer B');
  const listener = net.createServer();
  await new Promise((resolve, reject) => listener.on('error', reject).listen(0, '127.0.0.1', resolve));
  const address = '127.0.0.1:' + listener.address().port;
  await new Promise(resolve => listener.close(resolve));
  await start(a, 'Sync a new folder');
  await choose(a, source);
  await main(a).locator('[name=place][value=peer]').check({ force: true });
  await main(a).getByText('More options').click();
  await main(a).getByLabel('Address of this computer').fill(address);
  await next(a);
  await twice(main(a), pass);
  await finish(a);
  await button(main(a), 'Share').click();
  const invite = await main(a).locator('.copy code').innerText();
  await button(main(a), 'Wait for the device').click();
  const pairing = await main(a).locator('code.pairing').innerText();
  await start(b, 'Join a folder');
  await main(b).getByLabel('Invite', { exact: true }).fill(invite);
  await main(b).getByLabel('Pairing address').fill(pairing);
  await next(b);
  await choose(b, dest);
  await passphrase(b).fill(pass);
  await button(main(b), 'Start syncing').click();
  const fingerprint = await main(b).locator('.fingerprint').innerText();
  await nav(a, 'Needs you');
  await notice(a, 'pairing');
  await button(main(a), 'Check').click();
  assert.ok(fingerprint && fingerprint === await dialog(a).locator('.fingerprint').innerText());
  await button(dialog(a), 'It is the same, let it in').click();
  // A newly approved peer may still be listed as offline until it finishes joining.
  await button(main(a), 'Check').waitFor({ state: 'hidden' });
  await button(main(b), 'It is done, join').click();
  await b.getByRole('heading', { name: /is syncing$/ }).waitFor();
  fs.writeFileSync(file(source), 'first peer transfer');
  // A peer may acknowledge after the bounded sync window. Check delivery below.
  await syncNow(a, source, /is synced|PARTIAL (?:LOCAL_COMMITTED|NOTHING_TO_PUBLISH), peer: PENDING/);
  await expectBytes(dest, 'first peer transfer');
  fs.writeFileSync(file(dest), 'reply from B');
  await expectBytes(source, 'reply from B');
  console.log('Passed device invitation, approval, join and transfer');
  const backend = folder('hybrid');
  await button(await open(a, source), 'Advanced').click();
  await main(a).getByText('Off. Used only when the devices cannot reach each other directly.').waitFor();
  await advanced(a, source, 'Add a storage', { fill: box => box.locator('[name="f.root"]').fill(backend), confirm: 'Add', expected: 'now publishes to filesystem' });
  // Attaching storage restarts the peer connection. Require a second delivery.
  await syncNow(a, source, /is synced|PARTIAL (?:LOCAL_COMMITTED|NOTHING_TO_PUBLISH), peer: (?:PENDING|OFFLINE)/);
  fs.writeFileSync(file(source), 'second peer transfer');
  await expectBytes(dest, 'second peer transfer');
  assert.ok(fs.readdirSync(backend).length);
  console.log('Passed relay status, hybrid attach and transfer after reattachment');
}

// Exercise provider metadata before submitting the form to local storage.
async function providerControls(page) {
  const box = main(page);
  const control = key => box.locator('[name="f.' + key + '"]');
  const place = id => box.locator('[name=place][value="' + id + '"]').check();
  await place('server');
  await box.locator('[name=server]').selectOption('ftp');
  assert.equal(await control('protocol').inputValue(), 'ftps');
  assert.equal(await control('allowInsecure').isChecked(), false);
  assert.equal(await control('password').getAttribute('type'), 'password');
  assert.equal(await control('port').getAttribute('type'), 'number');
  assert.equal(await control('port').getAttribute('max'), '65535');
  assert.equal(await control('port').evaluate(input => { input.value = '65536'; return input.checkValidity(); }), false);
  await box.locator('[name=server]').selectOption('webdav');
  assert.equal(await control('url').getAttribute('type'), 'url');
  await place('s3');
  assert.equal(await control('region').getAttribute('type'), 'text');
  assert.equal(await control('secretAccessKey').getAttribute('type'), 'password');
  await place('gdrive');
  assert.equal(await control('refreshToken').getAttribute('type'), 'password');
  assert.equal(await control('root').evaluate(input => { input.value = 'not a folder ID'; return input.checkValidity(); }), false);
  await place('filesystem');
  await button(box, 'Browse folders').click();
  await box.locator('.picker').waitFor();
  console.log('Passed provider controls and field validation');
}

async function storage(a, b) {
  const source = folder('storage A');
  const dest = folder('storage B');
  const store = folder('store');
  fs.writeFileSync(file(source), 'common');
  await start(a, 'Sync a new folder');
  await choose(a, source);
  await providerControls(a);
  await main(a).locator('[name="f.root"]').fill(store);
  await next(a);
  await twice(main(a), pass);
  await main(a).locator('[name=again]').fill('something else');
  await button(main(a), 'Start syncing').click();
  await main(a).getByText('The two passphrases are different.').waitFor();
  await twice(main(a), pass);
  await finish(a);
  await button(main(a), 'Save').click();
  const downloading = a.waitForEvent('download');
  await button(dialog(a), 'Save the file').click();
  const kit = await (await downloading).path();
  await syncNow(a, source);

  const kitFile = main(b).getByLabel('Kit file');
  const root = main(b).locator('[name="f.root"]');
  await start(b, 'Recover a folder');
  await kitFile.setInputFiles(kit);
  await next(b);
  await nav(b, 'Files');
  await start(b, 'Recover a folder');
  assert.equal(await kitFile.evaluate(input => input.files.length), 0);
  await kitFile.setInputFiles(kit);
  await next(b);
  await choose(b, dest);
  assert.equal(await root.inputValue(), store);
  await button(main(b), 'Back').click();
  await main(b).getByLabel('Folder', { exact: true }).waitFor();
  await button(main(b), 'Back').click();
  // A damaged kit after a good one must leave nothing of the first behind.
  await kitFile.setInputFiles({ name: 'bad.syncr-kit', mimeType: 'application/octet-stream', buffer: Buffer.from('broken') });
  await next(b);
  await main(b).getByText(/This kit cannot be read/).waitFor();
  assert.ok(await kitFile.evaluate(input => input.required && !input.files.length));
  await kitFile.setInputFiles(kit);
  await next(b);
  assert.equal(await main(b).getByLabel('Folder', { exact: true }).inputValue(), dest);
  await next(b);
  assert.equal(await root.inputValue(), store);
  await next(b);
  await passphrase(b).fill(pass);
  await finish(b);
  await syncNow(b, dest);
  await expectBytes(dest, 'common');
  console.log('Passed storage creation and recovery to a fresh folder');

  const both = [[a, source], [b, dest]];
  for (const [page, at] of both) {
    await nav(page, 'Syncs');
    await row(page, at).getByRole('switch').click();
    await row(page, at).getByText('Paused').waitFor();
  }
  fs.writeFileSync(file(source), 'edited by A');
  fs.writeFileSync(file(dest), 'changed by B');
  for (const [page, at] of both) {
    await row(page, at).getByRole('switch').click();
    await row(page, at).getByRole('switch', { checked: true }).waitFor();
    await syncNow(page, at);
  }
  await syncNow(a, source);
  await nav(a, 'Needs you');
  await main(a).locator('.option').filter({ hasText: 'sample.txt was changed in two places' }).getByRole('button').click();
  const keep = details(a).getByRole('button', { name: /^Keep the one in the folder/ });
  await keep.waitFor();
  await notice(a, 'conflict');
  await button(details(a), 'Why is this file not syncing?').click();
  await dialog(a).getByText(/Another version competes/).waitFor();
  await button(dialog(a), 'Close').click();
  await button(details(a), 'Keep both').click();
  await dialog(a).getByText(/syncr-copy-/).waitFor();
  await button(dialog(a), 'Cancel').click();
  const chosen = fs.readFileSync(file(source), 'utf8');
  assert.ok(['edited by A', 'changed by B'].includes(chosen));
  await keep.click();
  const diff = dialog(a).locator('.log');
  await diff.filter({ hasText: 'edited by A' }).waitFor();
  await diff.filter({ hasText: 'changed by B' }).waitFor();
  await button(dialog(a), 'Confirm choice').click();
  await keep.waitFor({ state: 'hidden' });
  await syncNow(b, dest);
  await expectBytes(dest, chosen);
  await expectBytes(source, chosen);
  console.log('Passed conflict resolution');

  await button(await open(a, source), 'Open files').click();
  await main(a).getByRole('button', { name: /^sample\.txt/ }).click();
  const restore = button(details(a), 'Restore').last();
  await restore.click();
  await button(dialog(a), 'Cancel').click();
  assert.equal(fs.readFileSync(file(source), 'utf8'), chosen);
  await restore.click();
  await button(dialog(a), 'Restore').click();
  await notice(a, 'restored');
  await expectBytes(source, 'common');
  await syncNow(b, dest);
  await expectBytes(dest, 'common');
  console.log('Passed files, versions, cancellation and restore on both devices');

  fs.writeFileSync(path.join(source, 'draft.tmp'), 'left out');
  await button(await open(a, source), 'Choose what to leave out').click();
  await main(a).getByLabel('Rules, one per line').fill('*.tmp\n');
  await button(main(a), 'Preview').click();
  await main(a).locator('.info').filter({ hasText: 'draft.tmp' }).waitFor();
  await button(main(a), 'Save').click();
  await toast(a, 'Rules saved');
  assert.equal(fs.readFileSync(path.join(source, '.syncrignore'), 'utf8'), '*.tmp\n');
  await button(await open(a, source), 'Open files').click();
  await button(main(a), 'Find a missing file').click();
  await dialog(a).getByLabel('Relative path').fill('draft.tmp');
  await button(dialog(a), 'Check').click();
  await dialog(a).getByText('*.tmp', { exact: true }).waitFor();
  await button(dialog(a), 'Close').click();
  console.log('Passed leave-out rules and file diagnosis');

  // Only the two disposable test devices can be members of this repository.
  const section = main(a).locator('[data-key]').filter({ has: a.locator('.section', { hasText: path.basename(source) }) }).last();
  const other = section.getByRole('button', { name: /^Another device/ });
  await nav(a, 'Devices');
  await other.click();
  const member = await details(a).locator('code').innerText();
  const remove = button(details(a), 'Remove this device…');
  await remove.click();
  await twice(dialog(a), 'new disposable passphrase');
  await button(dialog(a), 'Cancel').click();
  await remove.click();
  assert.ok((await dialog(a).innerText()).includes(member));
  await twice(dialog(a), 'new disposable passphrase');
  await button(dialog(a), 'Remove the device').click();
  await dialog(a).locator('.log').filter({ hasText: 'Moved to epoch' }).waitFor();
  await button(dialog(a), 'Close').click();
  await section.getByText('This computer').waitFor();
  assert.equal(await other.count(), 0);
  await expectBytes(source, 'common');
  console.log('Passed removal cancellation, rotation and device list');

  await button(await open(a, source), 'Advanced').click();
  await button(main(a), 'Change settings…').click();
  await dialog(a).locator('[name=direction]').selectOption('RECEIVE_ONLY');
  await dialog(a).locator('[name=windows]').fill('09:00-17:00');
  await button(dialog(a), 'Preview').click();
  await button(dialog(a), 'Confirm and save').waitFor();
  await button(dialog(a), 'Cancel').click();
  await button(main(a), 'Change settings…').click();
  assert.equal(await dialog(a).locator('[name=direction]').inputValue(), 'BOTH');
  assert.equal(await dialog(a).locator('[name=windows]').inputValue(), '');
  await button(dialog(a), 'Cancel').click();
  console.log('Passed direction and schedule preview cancellation');

  await advanced(a, source, 'Quick check', { expected: 'no problem' });
  await advanced(a, source, 'Full check', { expected: 'no problem' });
  await advanced(a, source, 'Repair the copy', { confirm: 'Repair', expected: '0 failed' });
  await advanced(a, source, 'Create a save point', { expected: 'wrote checkpoint' });
  await advanced(a, source, 'Save points', { confirm: 'Show', expected: 'commits covered' });
  await advanced(a, source, 'Unused space', { confirm: 'Show', expected: 'report only' });
  const snapshot = folder('snapshot');
  for (const action of ['Cancel', 'Verify and copy']) {
    await button(await open(a, source), 'Advanced').click();
    await button(main(a), 'Choose time…').click();
    const box = dialog(a);
    const localTime = await a.evaluate(() => {
      const now = new Date();
      return new Date(now.getTime() - now.getTimezoneOffset() * 60000).toISOString().slice(0, 19).replace(/:00$/, '');
    });
    await box.locator('[name=at]').fill(localTime);
    await box.locator('[name=into]').fill(snapshot);
    await button(box, 'Preview').click();
    await box.locator('.log').filter({ hasText: 'Preview' }).waitFor();
    await button(box, action).click();
    if (action === 'Cancel') assert.deepEqual(fs.readdirSync(snapshot), []);
    else {
      await box.locator('.log').filter({ hasText: 'Verified copy' }).waitFor();
      await button(box, 'Close').click();
      await expectBytes(snapshot, 'common');
    }
    await expectBytes(source, 'common');
  }
  console.log('Passed dated preview, cancellation and verified snapshot');
  const into = folder('restored');
  await advanced(a, source, 'Copy everything to an empty folder', { fill: box => box.locator('[name=into]').fill(into), confirm: 'Copy', expected: 'restored' });
  await expectBytes(into, 'common');
  await advanced(a, source, 'Move to a new repository', { fill: async box => {
    await box.getByText('Would export').waitFor();
    await twice(box, 'disposable migration passphrase');
  }, confirm: 'Move', expected: 'Switched' });
  await expectBytes(source, 'common');
  await expectBytes(into, 'common');
  console.log('Passed migration and previous copies intact');

  await button(await open(a, source), 'Stop syncing…').click();
  await button(dialog(a), 'Stop syncing').click();
  await toast(a, 'no longer syncs');
  await expectBytes(source, 'common');
  await start(a, 'Use a folder already set up');
  await choose(a, source);
  const last = main(a).getByText('Step 2 of 2');
  await last.waitFor();
  if (await passphrase(a).isVisible()) await passphrase(a).fill('disposable migration passphrase');
  await finish(a);
  console.log('Passed stopping and using the folder again');
}

// Intercept only this form's provider calls. No network credentials or SFTP server needed.
async function credentials(page) {
  const root = folder('watch');
  const inspect = '**/api/roots/inspect?*';
  const watch = '**/api/roots/watch';
  await page.route(inspect, route => route.fulfill({ json: {
    syncr: true, providerId: 'sftp', hasPassphrase: false, hasCredentials: false
  } }));
  let submitted;
  await page.route(watch, route => {
    submitted = new URLSearchParams(route.request().postData());
    return route.fulfill({ json: { root } });
  });
  await start(page, 'Use a folder already set up');
  await choose(page, base);
  await button(main(page), 'Back').click();
  await main(page).locator('.picker').getByRole('button', { name: path.basename(root) }).click();
  await page.waitForFunction(expected => document.querySelector('[name=folder]').value === expected, root);
  await next(page);
  await main(page).locator('[name="f.password"]').fill('temporary password');
  await passphrase(page).fill(pass);
  await delay(5000); // a refresh every two seconds must not take away what is being typed
  assert.equal(await main(page).locator('[name="f.password"]').inputValue(), 'temporary password');
  assert.equal(submitted, undefined);
  await button(main(page), 'Start syncing').click();
  await page.getByRole('heading', { name: /is added$/ }).waitFor();
  assert.equal(submitted.get('folder'), root);
  assert.equal(submitted.get('passphrase'), pass);
  assert.equal(submitted.get('f.password'), 'temporary password');
  await page.unroute(inspect);
  await page.unroute(watch);
  console.log('Passed folder picker and SFTP credential submission with simulated provider');
}

// Feed a mixed status to the real page, then simulate losing the daemon.
async function health(page) {
  const pattern = '**/api/status';
  const baseFolder = { provider: 'filesystem', polls: 1, paused: false, conflicts: 0, pendingSignals: 0,
    freeBytes: 2 ** 30, destinations: [{ name: 'backend', state: 'SYNCED', pending: 0, lastVerified: new Date().toISOString() }] };
  const roots = ['ready', 'off', 'paused', 'conflicting', 'busy'].map(name => ({ ...baseFolder, root: '/fixture/' + name }));
  roots[0].peer = { device: 'sample', connection: 'connected' };
  roots[1].destinations = [{ name: 'peer', state: 'OFFLINE', pending: 1 }];
  roots[2].paused = true;
  roots[3].conflicts = 1;
  roots[4].progress = [{ destination: 'backend', phase: 'Uploading', total: 3, remaining: 2, unit: 'objects', bytes: 200, rate: 50, eta: 4 },
    { destination: 'local', phase: 'Scanning' }];
  await page.route('**/api/conflicts?*', route => route.fulfill({ json: { roots: [] } }));
  await page.route(pattern, route => route.fulfill({ json: { ui: { published: false, build: { version: 'test' } }, roots, unopened: [] } }));
  await page.reload();
  const metrics = main(page).locator('.metrics');
  await metrics.getByText('1 / 5').waitFor();
  for (const label of ['Paused', 'Offline or closed', 'Connected devices']) {
    assert.equal(await metrics.getByRole('button', { name: new RegExp(label) }).locator('b').innerText(), '1');
  }
  await main(page).getByText(/2 objects left.*50 B\/s.*4 s/).waitFor();
  assert.equal(await main(page).locator('progress:not([value])').count(), 1);
  await main(page).locator('.attention').getByText(/needs a choice/).waitFor();
  await page.unroute(pattern);
  await page.route(pattern, route => route.abort());
  await page.getByText('Syncr is stopped', { exact: true }).waitFor();
  assert.equal(await metrics.count(), 0);
  await page.unroute(pattern);
  await page.unroute('**/api/conflicts?*');
  await page.reload();
  await page.getByRole('heading', { name: 'Welcome to Syncr' }).waitFor();
  console.log('Passed mixed health, priority, progress and stopped daemon');
}

async function run() {
  let browser;
  try {
    browser = await chromium.launch({ channel: 'chrome' });
    const a = await device(browser, 'alpha');
    const b = await device(browser, 'beta');

    await health(a);
    await credentials(a);
    if (windows) console.log('Skipped device to device: not available on Windows');
    else await peer(a, b);
    await storage(a, b);
    assert.deepEqual(errors, []);
  } catch (e) {
    for (const { page } of profiles) {
      console.error(page.url().split('?')[0], await page.locator('h1, .error, #toast').allInnerTexts());
    }
    if (process.env.SMOKE_SHOTS) for (const [i, p] of profiles.entries()) await p.page.screenshot({ path: path.join(process.env.SMOKE_SHOTS, 'fail' + i + '.png'), fullPage: true });
    throw e;
  } finally {
    if (browser) await browser.close();
    for (const { daemon } of profiles) {
      try { daemon('stop'); } catch { process.exitCode = 1; }
    }
    if (profiles.every(p => !fs.existsSync(path.join(p.config, 'daemon.pid')))) {
      fs.rmSync(base, { recursive: true, maxRetries: 10, retryDelay: 500 });
    }
  }
}

run().catch(e => { console.error(e.stack); process.exitCode = 1; });
