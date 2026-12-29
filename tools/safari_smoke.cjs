// Checks that a page opened from a single-use link can post in Safari's engine.
// Run with Node, playwright-core and its WebKit (npx playwright-core install webkit).
// node tools/safari_smoke.cjs syncr-cli/build/install/syncr/bin/syncr
const assert = require('node:assert/strict');
const { execFileSync } = require('node:child_process');
const fs = require('node:fs');
const path = require('node:path');
const { webkit } = require('playwright-core');

const binary = fs.realpathSync(process.argv[2]);
const home = fs.realpathSync(fs.mkdtempSync('/tmp/syncr-safari-'));
const env = { PATH: process.env.PATH, HOME: home, JAVA_HOME: process.env.JAVA_HOME,
  SYNCR_CONFIG: path.join(home, 'syncr'), XDG_CONFIG_HOME: home, LANG: 'en_US.UTF-8' };
const syncr = (...args) => execFileSync(binary, args, { cwd: home, env, timeout: 30000, stdio: 'pipe' }).toString();

(async () => {
  let browser;
  syncr('daemon', 'start');
  try {
    browser = await webkit.launch();
    const page = await browser.newPage();
    await page.goto(syncr('ui').split(/\r?\n/)[0]);
    await page.getByRole('heading', { name: 'Welcome to Syncr' }).waitFor();
    // The page's own helper, before any reload: a reload would drop the link's referrer policy.
    // An unknown sign-in is refused by the handler, so reaching that refusal proves the post got in.
    const status = await page.evaluate(() => post('/api/local/dropbox/state', { login: 'none' }).then(() => 200, e => e.status));
    assert.equal(status, 400);
    console.log('Passed posting from a single-use link in WebKit');
  } finally {
    if (browser) await browser.close();
    syncr('daemon', 'stop');
    fs.rmSync(home, { recursive: true, force: true });
  }
})().catch(e => { console.error(e); process.exitCode = 1; });
