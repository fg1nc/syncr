// One action in a disposable browser. The driver supplies the fixture on stdin.
// Avoid printing URLs, credentials, invitations or Playwright input traces.
const fs = require('node:fs');
const path = require('node:path');
const crypto = require('node:crypto');
const { chromium } = require('playwright-core');

const input = JSON.parse(fs.readFileSync(0, 'utf8'));
const { root, config, link, action, settings, host } = input;
const button = (parent, name) => parent.getByRole('button', { name, exact: true });
let step = 'launch browser';
let page;

async function setup(main) {
  const { invite, password, phrase, port, hosts } = settings;
  const next = () => button(main, 'Continue').click();
  const field = key => main.locator('[name="f.' + key + '"]');
  step = 'welcome';
  await page.getByRole('heading', { name: 'Welcome to syncr' }).waitFor();
  await main.getByRole('button', { name: invite ? /^Join a folder/ : /^Sync a new folder/ }).click();
  if (invite) {
    step = 'import invite';
    await main.getByLabel('Invite', { exact: true }).fill(invite);
    await next();
  }
  step = 'choose folder';
  await main.getByLabel('Folder', { exact: true }).fill(root);
  await next();
  step = 'select SFTP';
  if (!invite) {
    await main.locator('[name=place][value=server]').check({ force: true });
    await main.locator('[name=server]').selectOption('sftp');
  }
  await main.getByText('More options', { exact: true }).click();
  step = 'verify server details';
  for (const [key, value] of Object.entries({ host, port: String(port), root: '/small/test', user: 'syncr' })) {
    if (invite && key !== 'user') {
      if (await field(key).inputValue() !== value) throw Error('Wrong server in invite');
    } else await field(key).fill(value);
  }
  await field('knownHosts').fill(path.join(path.dirname(config), 'known_hosts'));
  await field('password').fill(password);
  await next();
  step = 'start syncing';
  await main.locator('[name=passphrase]').fill(phrase);
  if (!invite) await main.locator('[name=again]').fill(phrase);
  await button(main, 'Start syncing').click();
  step = 'verify SSH host fingerprint';
  const dialog = page.locator('#dialog');
  const offered = await dialog.locator('.info.mono').innerText();
  const matches = hosts.split('\n').some(line => {
    const [, type, key] = line.split(' ');
    const hash = crypto.createHash('sha256').update(Buffer.from(key, 'base64')).digest('base64').replace(/=+$/, '');
    return offered === type + ' SHA256:' + hash;
  });
  if (!matches) throw Error('Unexpected SSH host key');
  await button(dialog, 'Yes, continue').click();
  step = 'open registered folder';
  await page.getByRole('heading', { name: /is syncing$/ }).waitFor();
  if (invite) return;
  step = 'share';
  await button(main, 'Share').click();
  const text = await main.locator('.copy code').innerText();
  if (!text.startsWith('syncr1:') || text.includes(password) || text.includes(phrase)) throw Error('Invalid invite');
  return text;
}

async function act() {
  const main = page.locator('#main');
  if (action === 'setup') return setup(main);
  const nav = page.locator('#nav');
  if (action === 'resolve') {
    step = 'find conflict in Needs you';
    await nav.getByRole('button', { name: /Needs you/ }).click();
    await main.locator('.option').filter({ hasText: 'budget.txt was changed in two places' }).getByRole('button').click();
    step = 'resolve both versions';
    const details = page.locator('#details');
    await details.getByRole('button', { name: /^Keep the other one/ }).waitFor();
    const keep = details.getByRole('button', { name: /^Keep the one in the folder/ });
    await keep.waitFor();
    const choice = fs.readFileSync(path.join(root, 'budget.txt'), 'utf8');
    await keep.click();
    await button(page.locator('#dialog'), 'Confirm choice').click();
    await page.locator('#toast').filter({ hasText: 'Choice saved' }).waitFor();
    await keep.waitFor({ state: 'hidden' });
    return choice;
  }
  step = 'open Syncs';
  await nav.getByRole('button', { name: /Syncs/ }).click();
  const row = main.locator('.row.sync').filter({ hasText: root });
  if (action === 'waiting') {
    step = 'show unopened folder';
    await row.getByText("Can't open").waitFor();
    await row.locator('button.name').click();
    await page.locator('#details').getByText(/Retrying/).waitFor();
  } else if (action === 'offline') {
    step = 'show unavailable copy';
    await row.getByText("Can't reach the copy").waitFor();
  } else {
    step = 'retry sync';
    await row.locator('button.name').click();
    await page.locator('#details').getByRole('button', { name: /^(Sync now|Try again)$/ }).click();
    await page.locator('#toast').filter({ hasText: 'is synced' }).waitFor();
  }
}

async function run() {
  const browser = await chromium.launch({ channel: process.platform === 'win32' ? 'msedge' : 'chrome' });
  try {
    page = await browser.newPage();
    page.setDefaultTimeout(25000);
    const url = new URL(link);
    if (url.protocol !== 'http:' || url.hostname !== '127.0.0.1') throw Error('Expected local UI');
    step = 'open dashboard';
    await page.goto(url.href);
    const value = await act();
    process.stdout.write(JSON.stringify({ value }));
  } finally {
    await browser.close();
  }
}

run().catch(() => {
  console.error('Dashboard check failed at ' + step);
  process.exitCode = 1;
});
