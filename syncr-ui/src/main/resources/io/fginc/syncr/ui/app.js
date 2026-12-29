'use strict';

// The pages. One page asks one question; a row offers one action; what is rarely needed sits one level down.
// Everything is drawn from `status` (polled every two seconds), `cache` (what the current page asked for) and
// `route` (where the user is, kept in the address so that Back and reload work).

let status = null;
let misses = 0;             // polls in a row that never reached the daemon
let signedOut = false;
let route = readRoute();
let wizard = null;          // the folder being added
let turns = 0;              // forms drawn so far; two never share a number
const cache = new Map();    // key -> { data } or { error }
const syncing = new Set();  // folders a sync was asked for and has not finished
const shown = { group: 'all', root: '', text: '', limit: 200 }; // which part of the log

// --- where the user is ------------------------------------------------------------------------------------

function readRoute() {
  const [page, sub, root, path, sel] = location.hash.slice(1).split('/').map(part => { try { return decodeURIComponent(part); } catch (e) { return ''; } });
  const known = ['files', 'syncs', 'needs', 'devices', 'log', 'settings', 'add'];
  return { page: known.includes(page) ? page : 'files', sub: sub || '', root: root || '', path: path || '', sel: sel || '' };
}

const address = r => '#' + [r.page, r.sub, r.root, r.path, r.sel].map(encodeURIComponent).join('/').replace(/\/+$/, '');

function go(page, rest) {
  route = { page, sub: '', root: '', path: '', sel: '', ...rest };
  if (page !== 'add') wizard = null;
  history.pushState(null, '', address(route));
  arrive();
  const h = $('main').querySelector('h1');
  if (h) h.focus({ preventScroll: true });
}

/** Opens or closes the details of something on the page the user is already on. */
function select(sel) {
  route = { ...route, sel: route.sel === sel ? '' : sel };
  history.replaceState(null, '', address(route));
  draw();
  pull();
}

/** Answers that outlive a page: they do not depend on which one is open. */
const lasting = key => key.startsWith('conflicts ') || key === 'peer' || key === 'backends';

function arrive() {
  for (const key of [...cache.keys()]) if (!lasting(key)) cache.delete(key);
  $('toast').hidden = true;
  draw();
  $('main').scrollTop = 0;
  pull();
}

addEventListener('popstate', () => {
  route = readRoute();
  if (route.page !== 'add') wizard = null;
  arrive();
});

// --- what the daemon knows --------------------------------------------------------------------------------

const local = () => !status.ui.published;
const folders = () => [...status.roots, ...status.unopened.map(u => ({ ...u, closed: true }))]
  .sort((a, b) => nameOf(a.root).localeCompare(nameOf(b.root)));
const folderAt = root => folders().find(f => f.root === root);

/** A folder's short name, with its parent when two folders share it. */
function nameOf(root) {
  const name = baseName(root);
  const all = [...status.roots, ...status.unopened];
  if (all.filter(f => baseName(f.root) === name).length < 2) return name;
  return name + ' (' + baseName(root.slice(0, root.length - name.length)) + ')';
}

const PLACES = { filesystem: 'Drive', sftp: 'SFTP server', webdav: 'WebDAV server', ftp: 'FTP server', dropbox: 'Dropbox', s3: 'Amazon S3', gdrive: 'Google Drive' };
const placeOf = f => f.closed ? '' : f.peerHosted ? (f.backend ? 'Device and storage' : 'Another device') : PLACES[f.provider] || f.provider;

/** What stops a folder from reaching its copy, if anything does. */
const failure = f => f.remoteError || f.peer?.error || (f.remoteFailures > 0 ? 'The last ' + count(f.remoteFailures, 'attempt') + ' failed.' : '');
/** A repository that moved to a new passphrase waits for an answer; it is not an outage. */
const fenced = f => !f.remoteFailures && !!f.remoteError;
const moving = f => f.pendingSignals > 0 || f.unstable > 0 || f.peer?.pendingTransfers > 0 || f.peer?.applicationPending > 0 || f.backend?.pending > 0;

/** [tone, words] for a folder. */
function folderState(f) {
  if (f.lowSpace) return ['bad', 'Low space'];
  if (f.closed) return ['bad', "Can't open"];
  if (cache.get('reviews')?.data?.batches?.some(b => b.root === f.root)) return ['bad', 'Review changes'];
  if (f.conflicts > 0) return ['bad', 'Needs a choice'];
  if (failure(f)) return ['bad', fenced(f) ? 'Needs its new passphrase' : f.peerHosted ? "Can't reach the device" : "Can't reach the copy"];
  if (f.paused) return ['off', 'Paused'];
  if (f.policy?.open === false) return ['off', 'Scheduled'];
  if (f.progress?.length) return ['busy', f.progress.at(-1).phase + '…'];
  const copies = f.destinations || [];
  if (copies.some(d => ['FAILED', 'NEEDS_ATTENTION'].includes(d.state))) return ['bad', 'Needs attention'];
  if (copies.some(d => d.state === 'OFFLINE')) return ['off', 'Offline'];
  if (copies.some(d => d.state === 'UNKNOWN')) return ['off', 'Not verified'];
  if (copies.some(d => d.state === 'PENDING')) return ['busy', 'Pending'];
  if (copies.some(d => d.state === 'ACTIVE') || syncing.has(f.root) || moving(f)) return ['busy', 'Syncing…'];
  if (f.peer && f.peer.connection !== 'connected') return ['off', 'Waiting for the device'];
  if (f.peerHosted && !f.peer) return ['off', 'No other device yet'];
  if (!f.peerHosted && !f.polls) return ['busy', 'Starting…'];
  return ['ok', 'Up to date'];
}

const LINKS = { connected: 'Connected', connecting: 'Connecting', 'waiting-for-peer': 'Waiting for it', backoff: 'Trying again soon', disabled: 'Turned off' };
const linkOf = peer => LINKS[peer.connection] || peer.connection;

const FILE_STATES = {
  SYNCED: ['ok', 'Up to date'], MODIFIED: ['busy', 'Sending'], LOCAL_ONLY: ['busy', 'Waiting to be sent'],
  PENDING: ['busy', 'Arriving'], CONFLICT: ['bad', 'Needs a choice']
};

function fileState(e, folder) {
  if (e.state === 'CONFLICT') return FILE_STATES.CONFLICT;
  if (folder.paused) return ['off', 'Paused'];
  if (e.state === 'SYNCED' && !e.local) return ['off', 'Not on this computer'];
  return FILE_STATES[e.state] || ['off', e.state.toLowerCase()];
}

const badge = ([tone, words]) => el('span', { class: 'status small ' + (tone === 'ok' || tone === 'off' ? 'muted' : tone) }, el('i', { class: 'dot ' + tone }), words);

function conflictsOf(root) {
  const c = cache.get('conflicts ' + root);
  return c && c.data && c.data.roots[0] ? c.data.roots[0].conflicts : [];
}

const places = conflict => conflict.sides.length > 2 ? conflict.sides.length + ' places' : 'two places';

/** Everything that waits for an answer. */
function needs() {
  const list = [];
  for (const batch of cache.get('reviews')?.data?.batches || []) {
    list.push({ key: 'review ' + batch.id, icon: 'files', title: nameOf(batch.root) + ' · ' + (batch.approved ? 'Awaiting next sync' : 'Changes on hold'),
      help: batch.direction.toLowerCase() + ' · ' + batch.reason, verb: 'Review', run: () => reviewBatch(batch) });
  }
  for (const d of cache.get('peer')?.data?.pending || []) {
    const f = status.roots.find(r => r.repository === d.repo);
    list.push({ key: 'device ' + d.device, icon: 'devices', title: 'A device wants to join ' + (f ? nameOf(f.root) : 'a folder'), help: 'Check that it is really yours', verb: 'Check', run: () => approve(d, f) });
  }
  for (const f of folders()) {
    const name = nameOf(f.root);
    if (f.closed) {
      list.push({ key: 'closed ' + f.root, icon: 'files', title: "Syncr can't open " + name, help: f.reason, verb: 'Fix', run: () => go('syncs', { sel: f.root }) });
      continue;
    }
    if (f.lowSpace) list.push({ key: 'space ' + f.root, icon: 'syncs', title: name + ' is low on space',
      help: 'Less than 512 MB available. Check the drive before syncing.', verb: 'Check space',
      run: () => local() ? go('syncs', { root: f.root, sub: 'capacity' }) : go('syncs', { sel: f.root }) });
    if (f.accessIssue && !fenced(f)) list.push({ key: 'access ' + f.root, icon: 'syncs', title: name + ' needs sign-in',
      help: 'Check storage credentials and reconnect the account.', verb: 'Details', run: () => go('syncs', { sel: f.root }) });
    if (!failure(f) && !f.conflicts && !f.accessIssue && f.destinations?.some(d => ['OFFLINE', 'FAILED', 'NEEDS_ATTENTION'].includes(d.state))) {
      list.push({ key: 'delivery ' + f.root, icon: 'syncs', title: name + ' needs a connection check', help: 'Review the affected destination.',
        verb: 'Details', run: () => go('syncs', { sel: f.root }) });
    }
    if (f.conflicts > 0) {
      const known = conflictsOf(f.root);
      for (const c of known) list.push({ key: 'file ' + f.root + '/' + c.path, icon: 'file', title: baseName(c.path) + ' was changed in ' + places(c), help: name + ' · choose the version to keep', verb: 'Choose', run: () => openFile(f.root, c.path) });
      if (!known.length) list.push({ key: 'files ' + f.root, icon: 'file', title: count(f.conflicts, 'file needs', 'files need') + ' a choice', help: name, verb: 'Open', run: () => go('files', { root: f.root }) });
    }
    if (failure(f) && (!f.accessIssue || fenced(f))) {
      const passphrase = fenced(f) && local() && !f.peerHosted;
      list.push({
        key: 'copy ' + f.root, icon: 'syncs', help: failure(f), verb: passphrase ? 'Enter it' : 'Try again',
        title: fenced(f) ? name + ' needs its new passphrase' : f.peerHosted ? "Syncr can't reach the other device of " + name : "Syncr can't reach the copy of " + name,
        run: () => passphrase ? changePassphrase(f) : syncNow(f.root)
      });
    }
  }
  const priority = key => ({ review: 0, space: 1, access: 2, closed: 3, device: 4, file: 5, files: 5 }[key.split(' ')[0]] ?? 6);
  return list.sort((a, b) => priority(a.key) - priority(b.key));
}

// --- refreshing -------------------------------------------------------------------------------------------

/** What the page on screen needs: [key, how to get it, asked once per visit?]. */
function wanted() {
  const w = [['peer', () => get('/api/peer')]];
  if (local()) w.push(['reviews', () => get('/api/local/reviews')]);
  for (const f of status.roots) if (f.conflicts > 0) w.push(['conflicts ' + f.root, () => get('/api/conflicts', { root: f.root })]);
  const { page, sub, root, path, sel } = route;
  const f = root && status.roots.find(r => r.root === root);
  if (page === 'files' && f) {
    w.push(['browse ' + path, () => get('/api/browse', { root, path })]);
    if (sel) w.push(['history ' + sel, () => get('/api/history', { root, path: sel })]);
    if (sel && local()) w.push(['members ' + root, () => admin(f, 'members'), true]);
  }
  if (page === 'syncs' && f) {
    if (sub === 'capacity' && local()) w.push(['capacity ' + root, () => post('/api/local/capacity', { root }), true]);
    if (sub === 'rules') w.push(['rules', () => get('/api/roots/ignore', { root }), true]);
    if (sub === 'share' && !f.peerHosted && local()) w.push(['invite', () => admin(f, 'invite'), true]);
    if (sub === 'share' && f.peerHosted) w.push(['invite', () => get('/api/peer/invite', { folder: root }), true], ['offers', () => get('/api/peer/offers')]);
    if (sub === 'advanced' && f.peer && local()) w.push(['relay', () => admin(f, 'relay'), true]);
  }
  if (page === 'devices' && !sub && local()) for (const r of status.roots) w.push(['members ' + r.root, () => admin(r, 'members'), true]);
  if (page === 'settings' && !sub && local()) w.push(['startup', () => get('/api/startup'), true]);
  if (page === 'settings') w.push(['config', () => get('/api/config'), true]);
  if (page === 'log') w.push([logKey(), () => get('/api/log', shown)], ['events', () => get('/api/events')]);
  if (page === 'add') w.push(['backends', () => get('/api/backends'), true]);
  return w;
}

const asking = new Set();
const retry = new Map();    // key -> when to ask again for something that failed and is asked once per visit

async function load(key, fetcher) {
  const from = address(route), request = from + ' ' + key;
  if (asking.has(request)) return;
  asking.add(request);
  let value;
  try { value = { data: await fetcher() }; }
  catch (e) {
    if (e instanceof Unreachable) return;
    value = { error: e.message };
  } finally { asking.delete(request); }
  if (from !== address(route) && !lasting(key)) return; // the user moved on meanwhile
  if (value.error) retry.set(key, Date.now() + 10000); else retry.delete(key);
  if (JSON.stringify(value) === JSON.stringify(cache.get(key))) return;
  cache.set(key, value);
  draw();
}

async function pull() {
  if (status) await Promise.all(wanted().filter(([key, , once]) => !once || !cache.has(key) || cache.get(key).error && Date.now() > (retry.get(key) || 0)).map(([key, fetcher]) => load(key, fetcher)));
}

let polling = false;

async function refresh() {
  if (polling) return;
  polling = true;
  try {
    status = await get('/api/status');
    misses = 0;
    signedOut = false;
    for (const key of [...cache.keys()]) if (key.startsWith('conflicts ') && !status.roots.some(f => f.conflicts > 0 && key === 'conflicts ' + f.root)) cache.delete(key);
    draw();
    pull(); // not awaited: one slow answer must not stop the status from being read
  } catch (e) {
    if (e instanceof Unreachable) misses++;
    else if (e.status === 401 || e.status === 403) signedOut = true;
    else say(e.message, true);
    draw();
  } finally { polling = false; }
}

/** Runs something the user asked for, says how it went, and shows the result. */
async function act(run, done) {
  try {
    const said = await run();
    if (typeof said === 'string') say(said); else if (done) say(done);
  } catch (e) { say(e.message, true); }
  refresh();
}

/** The operations that only the computer running Syncr may ask for. */
async function admin(folder, action, params) {
  const repository = folder.repository || (await post('/api/local/admin', { action: 'identify', root: folder.root })).repository;
  return post('/api/local/admin', { action, root: folder.root, repository, ...params });
}

const report = async (folder, action, params) => (await admin(folder, action, params)).report;

// --- pieces shared by the pages ---------------------------------------------------------------------------

const heading = text => el('h1', { tabindex: '-1' }, text);
const head = (title, ...right) => el('div', { class: 'head' }, el('div', { class: 'trail' }, heading(title)), right);

/** Breadcrumbs: [name, action] pairs, the last one being the page itself. */
function trail(steps, ...right) {
  const parts = steps.flatMap(([name, open], i) => i === steps.length - 1 ? [heading(name)] : [el('button', { type: 'button', onclick: open }, name), el('span', { class: 'muted' }, '/')]);
  return el('div', { class: 'head' }, el('div', { class: 'trail' }, parts), right);
}

const option = (title, help, control, glyph, key) => el('div', { class: 'option', 'data-key': key }, glyph ? icon(glyph) : '',
  el('div', {}, el('p', { class: 'strong' }, title), help ? el('p', { class: 'small muted' }, help) : ''), control);
const choice = (title, help, run, glyph) => el('button', { type: 'button', class: 'option', onclick: run }, icon(glyph),
  el('div', {}, el('p', { class: 'strong' }, title), el('p', { class: 'small muted' }, help)), el('span', { class: 'muted' }, '›'));
const section = text => el('p', { class: 'section' }, text);
const facts = pairs => el('div', { class: 'facts small' }, pairs.filter(p => p[1]).flatMap(([k, v]) => [el('span', { class: 'muted' }, k), v instanceof Node ? v : el('span', {}, v)]));
const more = (title, ...inside) => el('details', {}, el('summary', {}, title), el('div', { class: 'stack' }, inside));

function toggle(on, label, run) {
  return el('button', { type: 'button', class: 'switch', role: 'switch', 'aria-checked': String(!!on), 'aria-label': label, onclick: run });
}

function copyable(text) {
  return el('div', { class: 'copy' }, el('code', {}, text), button('Copy', async () => {
    try { await navigator.clipboard.writeText(text); say('Copied'); } catch (e) { say('This browser refused to copy. Select the text instead.', true); }
  }));
}

/** The cached answer drawn, or what to show instead of it. */
function answer(key, show) {
  const c = cache.get(key);
  if (!c) return el('p', { class: 'muted' }, 'Loading…');
  return c.error ? el('p', { class: 'error' }, c.error) : show(c.data);
}

const PAGES = {};

// --- Files ------------------------------------------------------------------------------------------------

function openFile(root, path) {
  const cut = path.lastIndexOf('/');
  go('files', { root, path: cut < 0 ? '' : path.slice(0, cut), sel: path });
}

const addButton = () => button('Add a folder', () => go('add'), 'primary');
const columns = (...names) => names.map(n => el('span', {}, n));
const fileRow = (key, attrs, name, state, last) => el('button', { type: 'button', 'data-key': key, ...attrs }, name, state, el('span', { class: 'small muted' }, last));

function transferRows(f) {
  return (f.progress || []).map(p => {
    const target = { local: 'This computer', backend: 'Storage', peer: 'Peer' }[p.destination];
    const label = target + ' · ' + p.phase;
    const values = [label];
    if (p.remaining != null) values.push(p.remaining + ' ' + p.unit + ' left');
    if (p.bytes != null) values.push(size(p.bytes) + ' left');
    if (p.rate != null) values.push(size(p.rate) + '/s');
    if (p.eta != null && p.eta > 0) values.push('About ' + (p.eta < 60 ? p.eta + ' s' : Math.ceil(p.eta / 60) + ' min'));
    return el('div', { class: 'transfer small' }, el('span', {}, values.join(' · ')),
      el('progress', { 'aria-label': label, max: p.total || 1, value: p.total ? p.total - p.remaining : null }));
  });
}

function lastCheck(f) {
  const checks = (f.destinations || []).map(d => d.lastVerified).filter(Boolean);
  return checks.length ? ago(checks.sort((a, b) => Date.parse(b) - Date.parse(a))[0]) : 'Not verified yet';
}

function overview() {
  const all = folders();
  const connected = new Set(status.roots.filter(f => f.peer?.connection === 'connected').map(f => f.peer.device));
  const healthy = all.filter(f => folderState(f)[0] === 'ok').length;
  const paused = all.filter(f => f.paused).length;
  const offline = all.filter(f => f.closed || f.destinations?.some(d => d.state === 'OFFLINE')).length;
  const first = needs()[0];
  const metric = (value, label, page) => el('button', { type: 'button', onclick: () => go(page) },
    el('b', {}, String(value)), el('span', { class: 'small muted' }, label));
  return el('section', { class: 'overview', 'aria-label': 'Sync health' },
    first ? el('div', { class: 'attention' }, option(first.title, first.help, button(first.verb, first.run), 'needs')) : '',
    el('div', { class: 'metrics' }, metric(healthy + ' / ' + all.length, 'Up to date', 'syncs'), metric(paused, 'Paused', 'syncs'),
      metric(offline, 'Offline or closed', 'syncs'), metric(status.connectedDevices ?? connected.size, 'Connected devices', 'devices')),
    status.roots.filter(f => f.progress?.length).map(f => el('div', { class: 'work', 'data-key': f.root },
      link(nameOf(f.root), () => go('syncs', { sel: f.root })), transferRows(f))),
    status.notices?.some(n => n.startsWith('restored-')) ? link('Restore completed · View log', () => go('log')) : '');
}

function deliverySummary(f) {
  if (f.closed) return 'Unavailable';
  const lines = (f.destinations || []).map(d => (d.name === 'peer' ? 'Peer' : 'Storage') + ' · ' +
    d.state.toLowerCase().replaceAll('_', ' ') + (d.pending ? ' (' + d.pending + ' pending)' : ''));
  if (f.policy?.direction && f.policy.direction !== 'BOTH') lines.push(f.policy.direction.replace('_', ' ').toLowerCase());
  if (f.policy?.open === false) lines.push('Next window ' + f.policy.next);
  return el('div', { class: 'small muted' }, lines.map(text => el('p', {}, text)), el('p', {}, 'Last success · ' + lastCheck(f)),
    f.freeBytes == null ? '' : el('p', {}, size(f.freeBytes) + ' free locally'),
    f.backendFreeBytes == null ? '' : el('p', {}, size(f.backendFreeBytes) + ' free on storage'));
}

// The path prompt also works for files absent from the listing because the scanner leaves them out.
async function diagnose(root, path) {
  let result;
  const lookup = async value => {
    path = value;
    result = await post('/api/local/diagnose', { root, path });
  };
  if (path) {
    try { await lookup(path); } catch (e) { say(e.message, true); return; }
  } else if (!await ask({
    title: 'Find a missing file', ok: 'Check',
    fields: field('Relative path', input('path', { required: true, spellcheck: 'false' }), 'From the top of this folder, for example notes/draft.txt'),
    run: v => lookup(v.path)
  })) return;
  const reasons = {
    EXCLUDED: 'The scanner leaves this path out on this computer.',
    PERMISSION: 'Check read access to the file and write access to its folder.',
    INVALID_RULES: 'Check the permissions and patterns in .syncrignore.',
    CONFLICT: 'Another version competes with this one. Review the versions before choosing.',
    ABSENT: 'This path is missing from this computer. Check the spelling and the latest changes.',
    UNSAFE_PATH: 'Reserved paths, symbolic links and special files cannot sync here.',
    UNSUPPORTED_NAME: 'Use a portable name and a relative path with / separators. Avoid reserved names, trailing dots and spaces.',
    NO_LOCAL_BLOCKER: 'No local blocker detected. A folder check alone cannot confirm delivery of this file.'
  };
  const hints = { OFFLINE: 'Check the connection and that the other device or storage is available.',
    QUOTA: 'Check the available storage and provider quota.', ACCESS: 'Check storage access and sign-in.', NONE: '' };
  let ok = 'Folder status', run = () => go('syncs', { sel: root });
  if (['EXCLUDED', 'INVALID_RULES'].includes(result.cause)) {
    ok = 'Review rules'; run = () => go('syncs', { sub: 'rules', root });
  } else if (result.cause === 'CONFLICT') {
    ok = 'Review versions'; run = () => openFile(root, path);
  } else if (result.routes.some(d => d.blocker === 'QUOTA')) {
    ok = 'Storage and growth'; run = () => go('syncs', { sub: 'capacity', root });
  }
  // Export only categories, never an address, provider message, filename or local rule.
  const share = [result.cause, ...result.routes.map(d => [d.destination, d.state, d.blocker].join(' · '))];
  if (await ask({ title: 'File diagnosis', ok, cancel: 'Close', body: [
    el('code', {}, path), el('p', {}, reasons[result.cause]), result.pattern && el('code', {}, result.pattern),
    section('Folder destinations'), result.routes.map(d => el('div', { class: 'info' },
      el('p', {}, d.destination + ' · ' + d.state.toLowerCase().replaceAll('_', ' ')),
      el('p', { class: 'small' }, hints[d.blocker]), el('p', { class: 'small muted' }, 'Last verified ' + (d.verified ? ago(d.verified) : 'unknown')))),
    more('Share a redacted diagnosis', copyable(share.join(' / ')))
  ] })) run();
}

PAGES.files = () => {
  const { root, path, sel } = route;
  if (!root) {
    return [head('Files', addButton()), overview(), el('div', { class: 'row header' }, columns('Name', 'Status', 'Delivery')),
      folders().map(f => fileRow(f.root, { class: 'row', onclick: () => f.closed ? go('syncs', { sel: f.root }) : go('files', { root: f.root }) },
        el('span', { class: 'name' }, icon('files', 'folder'), el('span', {}, nameOf(f.root))), badge(folderState(f)), deliverySummary(f)))];
  }
  const f = folderAt(root);
  const parts = path ? path.split('/') : [];
  const steps = [['Files', () => go('files')], [f ? nameOf(root) : baseName(root), () => go('files', { root })],
    ...parts.map((p, i) => [p, () => go('files', { root, path: parts.slice(0, i + 1).join('/') })])];
  if (!f) return [trail(steps), el('p', { class: 'muted' }, 'This folder does not sync here.')];
  const manage = path ? '' : button('Manage', () => go('syncs', { sel: root }));
  if (f.closed) return [trail(steps, manage), el('p', { class: 'error' }, f.reason)];
  return [trail(steps, local() ? button('Find a missing file', () => diagnose(root)) : '', manage), answer('browse ' + path, data => {
    if (!data.entries.length) return el('p', { class: 'muted' }, data.localDirectory ? 'This folder is empty. Files you put in it appear here.' : 'This folder is not on this computer.');
    return el('div', {}, el('div', { class: 'row header' }, columns('Name', 'Status', 'Modified')), data.entries.map(e => {
      if (e.kind === 'DIRECTORY') {
        const waits = conflictsOf(root).some(c => c.path.startsWith(e.path + '/'));
        return fileRow(e.path, { class: 'row', onclick: () => go('files', { root, path: e.path }) },
          el('span', { class: 'name' }, icon('files', 'folder'), el('span', { title: e.name }, e.name)), waits ? badge(FILE_STATES.CONFLICT) : el('span'), '');
      }
      return fileRow(e.path, { class: 'row' + (sel === e.path ? ' chosen' : ''), 'aria-expanded': String(sel === e.path), onclick: () => select(e.path) },
        el('span', { class: 'name' }, icon('file'), el('span', { title: e.name }, e.name)), badge(fileState(e, f)), when(e.mtime));
    }));
  })];
};

/** The devices of a folder, read from the report the terminal prints too. */
const members = root => (cache.get('members ' + root)?.data?.report || '').split('\n').map(line => /^\s*(\S+)\s+(this device|member|retired)/.exec(line)).filter(Boolean)
  .map(m => ({ id: m[1], self: m[2] === 'this device', retired: m[2] === 'retired' }));

function who(root, actor) {
  const self = members(root).find(m => m.self);
  return self && self.id === actor ? 'This computer' : (self ? 'Another device' : 'Device') + ' (' + actor.slice(0, 6) + ')';
}

const panelHead = (glyph, name) => el('div', { class: 'name' }, icon(glyph, glyph === 'files' ? 'folder' : ''), el('h2', {}, name),
  el('button', { type: 'button', class: 'close', 'aria-label': 'Close details', onclick: () => select(route.sel) }, '×'));

// The local daemon only sends verified UTF-8 files of at most 16 KiB and 256 lines.
// Keep line endings in the comparison. Render file contents as text nodes only.
function lineDiff(before, after) {
  const lines = text => text.match(/[^\r\n]*(?:\r\n|\r|\n)|[^\r\n]+$/g) || [];
  const a = lines(before), b = lines(after);
  const lengths = Array.from({ length: a.length + 1 }, () => new Uint16Array(b.length + 1));
  for (let i = a.length - 1; i >= 0; i--) {
    for (let j = b.length - 1; j >= 0; j--) {
      lengths[i][j] = a[i] === b[j] ? 1 + lengths[i + 1][j + 1] : Math.max(lengths[i + 1][j], lengths[i][j + 1]);
    }
  }
  const rows = [];
  const add = (prefix, cls, text) => rows.push(el('span', { class: cls }, prefix + ' ' + text.replace(/\r/g, '␍').replace(/\n/g, '↵') + '\n'));
  let i = 0, j = 0;
  while (i < a.length || j < b.length) {
    if (a[i] === b[j]) { add(' ', 'muted', a[i++]); j++; }
    else if (j === b.length || i < a.length && lengths[i + 1][j] >= lengths[i][j + 1]) add('−', 'bad', a[i++]);
    else add('+', 'ok', b[j++]);
  }
  return el('pre', { class: 'log mono', 'aria-label': 'Line comparison' }, rows);
}

async function reviewConflict(root, path, keep) {
  const request = { root, path, keep };
  let preview;
  try { preview = await post('/api/conflicts/preview', request); }
  catch (e) { say(e.message, true); refresh(); return; }
  if (route.root !== root || route.sel !== path || $('dialog').open) return;
  const { sides, copy, revision } = preview;
  const chosen = sides.find(s => s.version === preview.keep);
  const compare = sides.length === 2 && sides.every(s => s.text !== null);
  const effect = copy ? 'Keep the current file at ' + path + ' and sync the other version separately as ' + copy + '.'
    : chosen.size === null ? 'Delete ' + path + ' on every device. The previous versions stay in history.'
    : 'Keep the selected version at ' + path + ' on every device. Other copies will disappear from the folder and stay in history.';
  const confirmed = await ask({
    title: copy ? 'Keep both versions?' : 'Review your choice', ok: 'Confirm choice', danger: !copy,
    body: [el('p', {}, effect), sides.map((s, i) => el('div', {},
      el('strong', {}, (compare ? (i ? '+ ' : '− ') : '') + (s === chosen ? 'Selected' : copy ? 'Separate file' : 'History only')),
      el('p', { class: 'small muted' }, [who(root, s.actor), s.mtime === null ? 'Time unknown' : new Date(s.mtime).toLocaleString(),
        s.size === null ? 'Deleted' : size(s.size)].join(' · ')))),
      compare ? lineDiff(sides[0].text, sides[1].text) : el('p', { class: 'small muted' },
        local() ? 'No line comparison for binary, large, deleted or multiple alternatives. Inspect the copies in your folder.' : 'Open the local dashboard to compare text.')],
    run: async () => { must(await post('/api/conflicts/resolve', { ...request, revision })); }
  });
  if (confirmed) { say(copy ? 'Both versions kept' : 'Choice saved'); refresh(); }
}

function fileDetails() {
  const { root, sel } = route;
  const f = folderAt(root);
  if (!f || f.closed) return null;
  const entry = (cache.get('browse ' + route.path)?.data?.entries || []).find(e => e.path === sel);
  const versions = (cache.get('history ' + sel)?.data?.versions || []).slice().reverse();
  const conflict = conflictsOf(root).find(c => c.path === sel);
  const what = v => (v.kind === 'TOMBSTONE' ? 'Deleted' : v.kind === 'DIRECTORY' ? 'Folder' : size(v.size)) + ' · ' + who(root, v.actor);
  const keep = side => reviewConflict(root, sel, side.version);
  const restore = v => ask({
    title: 'Restore this version?', ok: 'Restore',
    body: el('p', {}, baseName(sel) + ' goes back to ' + (v.mtime ? 'the version of ' + when(v.mtime) : 'this version') + '. The current one stays in the versions.'),
    run: async () => { must(await post('/api/history/restore', { root, path: sel, version: v.version })); say('Version restored'); refresh(); }
  });
  return [panelHead('file', baseName(sel)),
    conflict ? el('div', { class: 'choice' },
      el('div', {}, el('p', { class: 'strong' }, 'Changed in ' + places(conflict)), el('p', { class: 'small muted' }, 'Choose an option to preview it before confirming.')),
      conflict.sides.map(s => {
        const v = versions.find(x => x.version === s.version);
        return el('button', { type: 'button', class: 'btn', 'data-key': s.version, onclick: () => keep(s) },
          el('span', {}, s.kind === 'TOMBSTONE' ? 'Keep it deleted' : s.atPath ? 'Keep the one in the folder' : 'Keep the other one'),
          el('span', { class: 'small muted' }, v ? [when(v.mtime), what(v)].filter(Boolean).join(' · ') : s.description));
      }), conflict.sides.length === 2 && conflict.sides.every(s => s.kind === 'FILE') ? button('Keep both', () => reviewConflict(root, sel, 'both')) : '') : entry ? badge(fileState(entry, f)) : '',
    local() ? link('Why is this file not syncing?', () => diagnose(root, sel)) : '',
    entry ? facts([['Size', size(entry.size)], ['Modified', when(entry.mtime)]]) : '',
    el('div', { class: 'stack tight' }, el('h2', {}, 'Versions'), answer('history ' + sel, () => versions.length ? el('div', {}, versions.map(v => el('div', { class: 'version', 'data-key': v.version },
      el('div', {}, el('p', {}, v.atPath ? 'Current version' : when(v.mtime) || 'Earlier version'), el('p', { class: 'small muted' }, (v.atPath && v.mtime ? when(v.mtime) + ' · ' : '') + what(v))),
      v.kind === 'FILE' && !v.atPath ? link('Restore', () => restore(v)) : ''))) : el('p', { class: 'muted small' }, 'No version yet.')))];
}

// --- Syncs ------------------------------------------------------------------------------------------------

async function syncNow(root) {
  const chosen = root ? [root] : status.roots.map(f => f.root);
  chosen.forEach(r => syncing.add(r));
  draw();
  await act(async () => { must(await post('/api/roots/sync', root ? { root } : {})); return root ? nameOf(root) + ' is synced' : 'Every folder is synced'; });
  chosen.forEach(r => syncing.delete(r));
  draw();
}

const pause = (paused, root) => act(async () => { must(await post(paused ? '/api/roots/pause' : '/api/roots/resume', root ? { root } : {})); });

PAGES.syncs = () => {
  if (route.sub) {
    const f = status.roots.find(r => r.root === route.root);
    const page = f && FOLDER_PAGES[route.sub];
    if (!page) return [trail([['Syncs', () => go('syncs')], [baseName(route.root)]]), el('p', { class: 'muted' }, 'This folder is not open.')];
    return [trail([['Syncs', () => go('syncs')], [nameOf(f.root), () => go('syncs', { sel: f.root })], [page.title]]), page.draw(f)];
  }
  const all = folders(), on = status.roots.filter(f => !f.paused).length;
  return [el('div', { class: 'head' }, el('div', { class: 'trail' }, heading('Syncs'), el('span', { class: 'muted' }, on + ' of ' + all.length + ' on')),
    status.roots.length ? button(on ? 'Pause all' : 'Resume all', () => pause(on > 0)) : '', addButton()),
  overview(), el('div', { class: 'row sync header' }, columns('Folder', 'Copy on', 'Status', 'On')),
  all.map(f => el('div', { class: 'row sync' + (route.sel === f.root ? ' chosen' : ''), 'data-key': f.root },
    el('button', { type: 'button', class: 'name', 'aria-expanded': String(route.sel === f.root), onclick: () => select(f.root) }, icon('files', 'folder'),
      el('div', {}, el('p', { class: 'strong' }, nameOf(f.root)), el('p', { class: 'small muted', title: f.root }, f.root))),
    el('span', { class: 'small muted' }, placeOf(f)), badge(folderState(f)),
    f.closed ? el('span') : toggle(!f.paused, 'Sync ' + nameOf(f.root), () => pause(!f.paused, f.root))))];
};

function changePassphrase(f, action = 'passphrase') {
  const moved = action === 'switch';
  return ask({
    title: moved ? 'Follow the move of ' + nameOf(f.root) : 'Update the passphrase of ' + nameOf(f.root), ok: moved ? 'Switch' : 'Update', fields: twice(),
    body: el('p', {}, moved ? 'Another device moved this folder to a new repository. Enter the passphrase chosen there.' : 'Use this after the passphrase was changed on another device. Syncr checks it before keeping it.'),
    run: async v => { const said = await report(f, action, { passphrase: v.passphrase }); refresh(); return said; }
  });
}

function saveKit(f) {
  return ask({
    title: 'Save a recovery kit', ok: 'Save the file',
    body: [el('p', {}, 'With this file and the passphrase, you can get ' + nameOf(f.root) + ' back on a new computer.'),
      el('p', { class: 'muted' }, 'The passphrase, the sign-in to the storage and your leave-out rules are not in it. Save it outside this folder. Store those three items separately and keep an independent backup of your files. The kit contains no file data.')],
    run: async () => {
      const bytes = Uint8Array.from(atob((await admin(f, 'kit')).kit), c => c.charCodeAt(0));
      const href = URL.createObjectURL(new Blob([bytes], { type: 'application/octet-stream' }));
      el('a', { href, download: f.repository + '.syncr-kit' }).click();
      setTimeout(() => URL.revokeObjectURL(href), 30000);
      say('Kit checked. Open the downloaded file in Recover a folder to test it.');
    }
  });
}

function stopSyncing(f) {
  const name = nameOf(f.root);
  return ask({
    title: 'Stop syncing ' + name + '?', ok: 'Stop syncing', danger: true,
    body: el('p', {}, 'Your files stay on this computer, and the existing copy is kept. New changes are no longer sent or received.'),
    run: async () => { must(await post('/api/roots/remove', { root: f.root })); go('syncs'); say(name + ' no longer syncs'); refresh(); }
  });
}

function syncDetails() {
  const f = folderAt(route.sel);
  if (!f) return null;
  const item = (text, run, cls = '') => el('button', { type: 'button', class: ('item ' + cls).trim(), onclick: run }, text);
  const page = (text, sub) => item(text, () => go('syncs', { sub, root: f.root }));
  const stop = item('Stop syncing…', () => stopSyncing(f), 'bad');
  const top = [panelHead('files', nameOf(f.root)), badge(folderState(f))];
  if (f.closed) {
    const retry = () => act(async () => { must(await post('/api/local/admin', { root: f.root, action: 'retry' })); return nameOf(f.root) + ' is open'; });
    return [top, el('p', { class: 'error small' }, f.reason), local() ? button('Try again', retry, 'primary') : '', facts([['Folder', f.root]]),
      el('div', {}, local() ? [item('Update the passphrase', () => changePassphrase(f)), item('Follow a move made elsewhere', () => changePassphrase(f, 'switch'))] : '', stop)];
  }
  return [top, transferRows(f), deliverySummary(f), failure(f) ? el('p', { class: 'error small' }, failure(f)) : '',
    f.conflicts ? button('Choose a version', () => go('needs'), 'primary') : fenced(f) && local() && !f.peerHosted ? button('Enter the new passphrase', () => changePassphrase(f), 'primary') : '',
    el('div', { class: 'pair' }, f.paused ? button('Resume', () => pause(false, f.root)) : button(failure(f) ? 'Try again' : 'Sync now', () => syncNow(f.root)), button('Open files', () => go('files', { root: f.root }))),
    f.paused ? '' : el('div', { class: 'pair' }, [['15m', 'Pause 15 min'], ['1h', 'Pause 1 hour'], ['tomorrow', 'Pause until tomorrow']].map(([period, label]) =>
      button(label, () => act(async () => { must(await post('/api/roots/pause', { root: f.root, for: period })); })))),
    facts([['Folder', f.root], ['Copy on', placeOf(f)], ['Last check', f.paused ? 'Paused' : ago(f.peerHosted ? f.lastScan : f.lastPoll)],
      ...(f.destinations || []).map(d => [d.name === 'peer' ? 'Peer delivery' : 'Storage delivery',
        d.state.replaceAll('_', ' ').toLowerCase() + ' · ' + d.pending + ' pending · last verified ' +
        (d.lastVerified ? ago(d.lastVerified) : 'unknown') + (d.detail ? ' · ' + d.detail : '')]),
      ['Other device', f.peer && (linkOf(f.peer) + (f.peer.route ? ', ' + f.peer.route : ''))],
      ['Note', f.watch !== 'WATCHING' && 'Changes are found by looking at the folder from time to time, not at once.']]),
    el('div', {}, page('Choose what to leave out', 'rules'),
      local() ? page('Storage and growth', 'capacity') : '',
      local() || f.peerHosted ? page('Share with another device', 'share') : '',
      local() && !f.peerHosted ? [item('Save a recovery kit', () => saveKit(f)), item('Update the passphrase', () => changePassphrase(f))] : '',
      page('Advanced', 'advanced'), stop),
    local() ? '' : el('p', { class: 'small muted' }, 'Some options are only on the computer that runs Syncr.')];
}

// --- the pages of one folder ------------------------------------------------------------------------------

function capacityView(d) {
  const change = n => n == null ? 'Insufficient history' : (n < 0 ? '−' : n > 0 ? '+' : '') + size(Math.abs(n));
  return el('div', { class: 'stack column' },
    facts([['Applied files', size(d.logical)], ['Current data objects', size(d.current)], ['History-only data', size(d.history)],
      ['Object size', size(d.objectBytes)]]),
    el('p', { class: 'small muted' }, 'Logical file sizes differ from storage use. Shared objects count once, toward current data. Other bytes include metadata and objects outside this index.'),
    d.destinations.map(r => el('div', { class: 'info' },
      el('p', { class: 'strong' }, r.name + ' · ' + size(r.used)),
      r.warning ? el('p', { class: 'error' }, 'Low capacity. Check the quota or move to a larger store. Keep the existing history.') : '',
      facts([['Other bytes', r.overhead == null ? 'Unknown' : size(r.overhead)],
        ['Available space', r.free == null ? 'Provider quota unknown' : size(r.free)],
        ['7-day change', change(r.week)], ['30-day change', change(r.month)],
        ['Time to fill', r.days == null ? 'No reliable estimate' : count(r.days, 'day')]]))),
    el('p', { class: 'small muted' }, 'Opening this view records a daily sample. Estimates use 30 days of growth or 7 when available. Listings may be incomplete. Available disk space can differ from provider quota.'),
    el('p', {}, 'One small file committed separately can add ' + size(3 * d.objectBytes) + ' per copy across three writes. Grouping changes can save space.'));
}

const FOLDER_PAGES = {
  capacity: { title: 'Storage and growth', draw: f => answer('capacity ' + f.root, capacityView) },
  rules: { title: 'Leave out', draw: f => answer('rules', data => rulesForm(f, data)) },
  share: { title: 'Share', draw: f => f.peerHosted ? sharePeer(f) : shareStorage(f) },
  advanced: { title: 'Advanced', draw: f => advanced(f) }
};

function rulesForm(f, data) {
  const area = el('textarea', { rows: 12, spellcheck: 'false' });
  area.value = data.text;
  const effect = el('div', { class: 'info', 'aria-live': 'polite' });
  const show = (d, preview) => effect.replaceChildren(
    el('p', {}, el('span', { class: 'strong' }, (preview ? 'With these rules, ' : '') + count(d.files, 'file') + ' (' + size(d.bytes) + ') will sync.'), ' ', d.excluded ? 'Left out:' : 'Nothing is left out.'),
    ...d.named.map(p => el('p', {}, el('code', {}, p))), ...(d.truncated ? [el('p', { class: 'muted' }, 'and more')] : []),
    ...(preview ? [el('p', { class: 'strong' }, d.added + ' newly included · ' + d.removed + ' newly excluded'),
      ...[...d.includedPaths, ...d.excludedPaths].map(line => el('p', {}, el('code', {}, line))),
      el('p', { class: 'small muted' }, 'A directory represents its tree. Up to 50 paths per list. Counts cover local entries that could be inspected.')] : []),
    ...(d.unreadable ? [el('p', { class: 'error' }, count(d.unreadable, 'inaccessible entry', 'inaccessible entries') + ' skipped.')] : []));
  show(data);
  // Reading the effect walks the folder, so it is asked for with a button and not at every key.
  let reviewed;
  const save = el('button', { class: 'btn primary', disabled: true }, 'Save');
  area.oninput = () => { save.disabled = true; reviewed = undefined; effect.textContent = 'Preview the changes before saving.'; };
  const preview = () => act(async () => {
    const text = area.value;
    save.disabled = true;
    reviewed = undefined;
    const d = await post('/api/roots/ignore/preview', { root: f.root, text });
    if (text !== area.value) return;
    show(d, true);
    reviewed = text;
    save.disabled = false;
  });
  const back = () => go('syncs', { sel: f.root });
  return el('form', { class: 'stack column', 'data-key': 'rules ' + f.root, 'data-keep': '', onsubmit: ev => {
    ev.preventDefault();
    if (save.disabled || reviewed !== area.value) return;
    act(async () => { await post('/api/roots/ignore', { root: f.root, text: area.value }); back(); return 'Rules saved'; });
  } },
  el('p', {}, 'These rules only affect this computer. Excluding a path leaves its history and other copies intact. Re-including it can apply changes from elsewhere or publish local edits and deletions. Back up the rules separately from the recovery kit.'),
  field('Rules, one per line', area, el('span', {}, el('code', {}, '*.tmp'), ' leaves out a kind of file, ', el('code', {}, 'cache/'), ' a folder.')), effect,
  el('div', { class: 'actions' }, save, button('Preview', preview),
    data.defaults ? '' : button('Use the suggested rules', () => { area.value = data.defaultsText; preview(); }), button('Cancel', back)));
}

const shareSteps = steps => el('div', { class: 'stack column' }, steps.map(([title, ...body], i) => el('div', { class: 'stack tight' }, el('h2', {}, (i + 1) + '. ' + title), body)));
const joinStep = () => ['On the other device', el('p', {}, 'Open Syncr, choose ', el('b', {}, 'Add a folder'), ', then ', el('b', {}, 'Join a folder from another device'), '.')];
const passphraseStep = () => ['Send the passphrase another way', el('p', { class: 'muted' }, 'For example by phone. Anyone with both the invite and the passphrase can read this folder.')];

function shareStorage(f) {
  return shareSteps([joinStep(), ['Send it this invite', answer('invite', d => copyable(d.report))], passphraseStep(),
    ['Give it access to the copy', el('p', { class: 'muted' }, 'The other device signs in to the storage itself, or opens the same drive. The invite carries no password.')]]);
}

function sharePeer(f) {
  const pairing = cache.get('peer')?.data?.pairing;
  const wait = () => act(async () => { must(await post('/api/peer/accept', { seconds: '120' })); });
  return shareSteps([joinStep(),
    ['Send it this invite', answer('invite', d => d.error ? el('p', { class: 'error' }, d.error) : el('div', { class: 'stack' }, copyable(d.invite), qr(d.svg)))], passphraseStep(),
    ['Let it in', el('p', { class: 'muted' }, 'Both devices must be on at the same time. When the other one arrives, it shows up in Needs you.'),
      pairing ? el('div', { class: 'info' }, el('p', {}, 'Waiting for the other device. Give it this pairing address:'), el('code', { class: 'pairing' }, pairing)) : el('div', {}, button('Wait for the device', wait, 'primary'))],
    ['Or offer it nearby', answer('offers', o => nearbyOffer(f, o))]]);
}

function qr(svg) {
  const box = el('div', { class: 'qr', 'data-key': 'qr', 'data-keep': '' });
  box.innerHTML = svg;
  return box;
}

function nearbyOffer(f, offers) {
  const armed = offers.offers.find(o => o.root === f.root);
  const discover = () => act(async () => { must(await post('/api/peer/discover', { mode: offers.answering ? 'off' : 'on' })); });
  const visible = option('Let devices nearby see this computer', 'They see its name and what it offers, never your files.', toggle(offers.answering, 'Visible nearby', discover));
  if (armed) {
    return el('div', { class: 'group' }, visible, option('Offered as ' + armed.label, armed.seconds >= 120 ? 'For ' + Math.round(armed.seconds / 60) + ' more minutes' : 'For ' + armed.seconds + ' more seconds',
      button('Stop', () => act(async () => { must(await post('/api/peer/revoke', { root: f.root })); }, 'No longer offered'))));
  }
  const offer = () => ask({
    title: 'Offer ' + nameOf(f.root) + ' nearby', ok: 'Offer it',
    fields: [field('Name', input('label', { value: baseName(f.root), required: true }), 'Anyone on this network can read it.'),
      field('For', el('select', { name: 'seconds' }, [['300', '5 minutes'], ['900', '15 minutes'], ['3600', '1 hour']].map(([value, text]) => el('option', { value }, text)))),
      field('Passphrase', input('passphrase', { type: 'password' }), 'Leave it empty to use the one Syncr already has.')],
    run: async v => {
      must(await post('/api/peer/offer', { root: f.root, label: v.label.trim(), seconds: v.seconds, ...(v.passphrase ? { passphrase: v.passphrase } : {}) }));
      refresh();
    }
  });
  return el('div', { class: 'group' }, visible, offers.answering ? option('Offer this folder', 'Devices on this network can ask to join it for a while.', button('Offer…', offer)) : '');
}

/** Compares the records, or every byte, and lists what does not match. */
async function check(full, root) {
  say(full ? 'Downloading the copy to compare it. You can keep working.' : 'Checking…');
  clearTimeout(say.timer);
  try {
    const roots = (await post(full ? '/api/roots/verify-full' : '/api/roots/verify', root ? { root } : {})).roots;
    const wrong = roots.filter(r => !r.ok || r.problems.length);
    if (!wrong.length) say(roots.map(r => nameOf(r.root) + ': ' + (full ? count(r.objects, 'object') : count(r.files, 'file')) + ' checked, no problem').join('. ') || 'Nothing to check');
    else {
      $('toast').hidden = true;
      ask({ title: 'Problems found', ok: 'Close', cancel: '', body: el('div', { class: 'log mono' }, wrong.map(r => [nameOf(r.root), ...r.problems].join('\n')).join('\n\n')) });
    }
  } catch (e) { say(e.message, true); }
  refresh();
}

function repair(f) {
  return ask({
    title: 'Repair the copy?', ok: 'Repair',
    body: el('p', {}, 'Syncr sends again, from this computer, the current files that are missing or damaged in the copy. Older damaged versions stay as they are.'),
    run: async () => {
      const reply = await post('/api/roots/repair', { root: f.root });
      refresh();
      return reply.roots.map(r => [count(r.repaired, 'file') + ' sent again, ' + r.skipped + ' skipped, ' + r.failed + ' failed', ...r.notes].join('\n')).join('\n');
    }
  });
}

async function snapshotCopy(f) {
  let selection, preview;
  const proceed = await ask({
    title: 'Copy a past version', ok: 'Preview',
    body: el('p', {}, 'Choose a time in the history already known to this computer. Your files stay as they are.'),
    fields: [field('Local date and time', input('at', { type: 'datetime-local', required: true, step: '1' })),
      field('Separate empty folder', input('into', { required: true }), 'Write the full path on this computer.')],
    run: async v => {
      selection = { root: f.root, at: new Date(v.at).toISOString(), into: v.into.trim() };
      preview = await post('/api/local/snapshot/preview', selection);
    }
  });
  if (!proceed || !preview) return;
  await ask({
    title: 'Review the past version', ok: 'Verify and copy',
    body: el('pre', { class: 'log mono' }, preview.report),
    run: async () => (await post('/api/local/snapshot/restore', { ...selection, revision: preview.revision })).report
  });
}

const directionLabels = { BOTH: 'Two-way', SEND_ONLY: 'Send only', RECEIVE_ONLY: 'Receive only' };

async function editSyncPolicy(f) {
  let proposed, preview;
  const proceed = await ask({
    title: 'Sync direction and hours', ok: 'Preview',
    body: el('div', { class: 'stack' },
      el('p', {}, 'Send only keeps incoming changes in history. Receive only keeps your edits and deletions here. Both modes can still share existing history.'),
      el('p', {}, 'Sync now overrides the hours and a pause once. It always respects direction. Missed windows wait until the next opening.')),
    fields: [field('Direction on this computer', el('select', { name: 'direction' },
      Object.entries(directionLabels).map(([value, label]) => el('option', { value, selected: value === f.policy.direction }, label)))),
      field('Daily hours in ' + f.policy.zone, input('windows', { value: f.policy.windows, placeholder: '09:00-17:00, 21:00-01:00' }),
        'Use 24-hour times. Leave blank for all day. A pause keeps automatic sync off even during these hours.')],
    run: async v => {
      proposed = { root: f.root, direction: v.direction, windows: v.windows };
      preview = await post('/api/local/policy/preview', proposed);
    }
  });
  if (!proceed || !preview) return;
  await ask({
    title: 'Review sync changes', ok: 'Confirm and save', danger: proposed.direction !== f.policy.direction,
    body: el('pre', { class: 'log mono' }, preview.report),
    run: async () => {
      await post('/api/local/policy/confirm', { ...proposed, revision: preview.revision });
      say('Sync settings saved');
      refresh();
    }
  });
}

function advanced(f) {
  const op = (title, help, verb, run) => option(title, help, button(verb, run));
  const tell = (title, action) => ask({ title, ok: 'Show', body: el('p', {}, 'Syncr reads the history of this folder. It changes nothing.'), run: () => report(f, action) });
  const list = [section('Check'), op('Quick check', 'Compares your files with what the copy says it holds.', 'Check', () => check(false, f.root)),
    op('Full check', 'Downloads the copy and compares every byte. It can take long.', 'Check', () => check(true, f.root)),
    op('Repair the copy', 'Sends again what is missing or damaged.', 'Repair…', () => repair(f)),
    section('History'), op('Find a deleted file', 'Shows its versions, so that you can restore one.', 'Find…', () => ask({
      title: 'Find a deleted file', ok: 'Show its versions', fields: field('Where it was in the folder', input('path', { required: true, placeholder: 'docs/notes.txt' })),
      run: async v => {
        const path = v.path.trim().replace(/\\/g, '/');
        if (!(await get('/api/history', { root: f.root, path })).versions.length) throw new Error('Syncr knows no file with this name.');
        openFile(f.root, path);
      }
    }))];
  if (!local()) return el('div', { class: 'column' }, list, el('p', { class: 'small muted' }, 'The other options are only on the computer that runs Syncr.'));
  const absolute = 'Write the full path, on the computer that runs Syncr.';
  list.push(
    op('Copy a past version', 'Preview changes before copying into an empty folder.', 'Choose time…', () => snapshotCopy(f)),
    op('Copy everything to an empty folder', 'This folder and its history stay as they are.', 'Copy…', () => ask({
      title: 'Copy to an empty folder', ok: 'Copy',
      fields: [field('Empty folder', input('into', { required: true }), absolute),
        field('If changes are missing', el('select', { name: 'allowIncomplete' }, [['false', 'Stop and say which'], ['true', 'Copy an older state without them']].map(([value, text]) => el('option', { value }, text))))],
      run: v => report(f, 'restore', { into: v.into.trim(), allowIncomplete: v.allowIncomplete })
    })),
    op('Save points', 'They let a new device start faster.', 'Show…', () => tell('Save points', 'checkpoints')),
    op('Create a save point', '', 'Create', () => act(() => report(f, 'checkpoint'))),
    op('Unused space', 'Estimates possible savings from unreferenced objects. Deletes nothing.', 'Show…', () => tell('Unused space', 'gc')));
  if (f.policy) list.push(section('Automatic sync'), op('Sync direction and hours',
    directionLabels[f.policy.direction] + ' · ' + (f.policy.windows || 'All day') + ' · ' +
      (f.paused ? 'Paused. ' : '') + 'Next eligible time: ' + f.policy.next + ' (' + f.policy.zone + ')',
    'Change settings…', () => editSyncPolicy(f)));
  if (f.peerHosted) list.push(connection(f, op, absolute));
  else {
    list.push(section('Move'), op('Move to a new repository', 'Copies all the history, then switches this folder. The old one is kept.', 'Move…', () => move(f)),
      op('Follow a move made elsewhere', 'Use it after another device moved this folder.', 'Switch…', () => changePassphrase(f, 'switch')));
  }
  return el('div', { class: 'column' }, list);
}

/** What only a folder that syncs from device to device has. */
function connection(f, op, absolute) {
  const relay = cache.get('relay')?.data?.report || '';
  const set = relay && relay !== 'No relay configured', on = relay.endsWith(' enabled');
  const relayDo = async (action, params) => {
    const said = await report(f, action, params);
    cache.delete('relay');
    refresh();
    return said;
  };
  const relayControls = set ? [button(on ? 'Turn off' : 'Turn on', () => act(() => relayDo(on ? 'relay-disable' : 'relay-enable'))),
    button('Remove…', () => ask({ title: 'Remove the relay?', ok: 'Remove', danger: true, body: el('p', {}, 'This also deletes its saved credential.'), run: () => relayDo('relay-remove') }))]
    : button('Set up…', () => ask({
      title: 'Set up a relay', ok: 'Add', body: el('p', {}, 'Direct connections are always tried first. A relay cannot read your files.'),
      fields: [field('Address', input('address', { required: true, placeholder: 'relay.example:443' })), field('Credential file', input('credential', { required: true }), absolute),
        field('Public key of the issuer', input('issuer', { required: true }))],
      run: v => relayDo('relay-add', v)
    }));
  return [section('Connection'),
    f.backend ? '' : op('Add a storage', 'Keeps a copy even when no other device is on.', 'Add…', () => addStorage(f)),
    f.peer ? option('Relay', set ? relay : 'Off. Used only when the devices cannot reach each other directly.', el('div', { class: 'actions' }, relayControls)) : '',
    op('Listening address', 'Where other devices reach this computer, for every folder.', 'Change…', () => ask({
      title: 'Change the listening address', ok: 'Change', body: el('p', {}, 'This applies to every folder. Send new invites afterwards.'),
      fields: field('Address', input('address', { required: true, value: status.peerListener || '', placeholder: '192.168.1.20:41730' })), run: v => report(f, 'listen', { address: v.address.trim() })
    })),
    f.peer ? op('Disconnect the other device', 'It keeps its files but no longer gets changes.', 'Disconnect…', () => ask({
      title: 'Disconnect the other device?', ok: 'Disconnect', danger: true, body: el('p', {}, 'It keeps the files it already has. It must be let in again to come back.'),
      run: async () => { const said = await report(f, 'forget'); refresh(); return said; }
    })) : ''];
}

async function move(f) {
  let plan;
  say('Looking at the history…');
  try { plan = await report(f, 'preview'); } catch (e) { say(e.message, true); return; }
  $('toast').hidden = true;
  ask({
    title: 'Move ' + nameOf(f.root) + ' to a new repository?', ok: 'Move', fields: twice(),
    body: [el('div', { class: 'log mono' }, plan), el('p', {}, 'Stop edits on all devices first. The new copy will be verified before switching. The original stays on storage and stops accepting new work. Follow the move on every other device with this new passphrase. Cancel now to leave the repository unchanged.')],
    run: async v => { const said = await report(f, 'recreate', { passphrase: v.passphrase }); refresh(); return said; }
  });
}

async function addStorage(f) {
  let list;
  try { list = (await get('/api/backends')).backends; } catch (e) { say(e.message, true); return; }
  const kind = el('select', { name: 'backend' }, list.map(b => el('option', { value: b.id, selected: b.id === 'filesystem' }, b.label)));
  const rest = el('div', { class: 'stack' });
  kind.onchange = () => rest.replaceChildren(...list.find(b => b.id === kind.value).fields.filter(x => !x.secret).map(x => providerField(x)));
  kind.onchange();
  ask({
    title: 'Add a storage', ok: 'Add', fields: [field('Where', kind), rest, field('Credentials file', input('credentials'), 'Only if the storage needs a password. The file is on the computer that runs Syncr.')],
    run: async v => { const said = await report(f, 'backend', v); refresh(); return said; }
  });
}

// --- Needs you --------------------------------------------------------------------------------------------

PAGES.needs = () => {
  const list = needs();
  return [head('Needs you'), list.length ? list.map(n => option(n.title, n.help, button(n.verb, n.run), n.icon, n.key))
    : el('p', { class: 'muted' }, 'Nothing to do. Syncr tells you here when it needs an answer.')];
};

function reviewBatch({ root, id, direction }) {
  return act(async () => {
    const [batch] = (await get('/api/local/reviews', { root, id })).batches;
    if (!batch) throw new Error('The batch changed. Review it again.');
    const approved = await ask({
      title: 'Review ' + direction.toLowerCase() + ' changes in ' + nameOf(root),
      body: [el('p', {}, batch.reason), el('p', { class: 'muted' }, 'Check the paths before allowing this batch. If you did not make these changes, keep them on hold and check your devices.'),
        el('div', { class: 'log mono' }, batch.paths.map(p => /[\r\n]/.test(p) ? JSON.stringify(p) : p).join('\n'))],
      danger: true, ok: 'Allow this batch once', cancel: 'Keep on hold'
    });
    must(await post('/api/local/reviews', { root, id, direction, decision: approved ? 'approve' : 'keep' }));
    if (approved) return 'Approved for the next sync. Changed batches need another review.';
    return 'Changes remain on hold.';
  });
}

function approve(d, f) {
  return ask({
    title: 'Let this device in?', ok: 'It is the same, let it in', cancel: 'Not now',
    body: [el('p', {}, 'Look at the other device. It must show exactly this:'), el('div', { class: 'info mono fingerprint' }, d.device),
      el('p', { class: 'muted' }, 'It will be able to read and change the files in ' + (f ? nameOf(f.root) : 'this folder') + '.')],
    run: async () => { must(await post('/api/peer/confirm', { device: d.device })); say('The device is in'); refresh(); }
  });
}

// --- Devices ----------------------------------------------------------------------------------------------

PAGES.devices = () => {
  if (route.sub === 'add') {
    const open = folders().filter(f => !f.closed && (local() || f.peerHosted));
    return [trail([['Devices', () => go('devices')], ['Add a device']]), el('div', { class: 'stack column' },
      open.length ? [el('p', {}, 'Which folder should the other device get?'), el('div', { class: 'group' }, open.map(f => choice(nameOf(f.root), 'Copy on: ' + placeOf(f), () => go('syncs', { sub: 'share', root: f.root }), 'files')))]
        : el('p', {}, 'No folder can be shared from here.'),
      el('p', { class: 'muted' }, 'Want a folder that is on the other device? ', link('Join it from here', () => startWizard('join'))))];
  }
  const name = (text, help) => [el('span', { class: 'name' }, icon('devices'), el('span', {}, text)), el('span', { class: 'small muted' }, help)];
  return [head('Devices', button('Add a device', () => go('devices', { sub: 'add' }), 'primary')),
    local() ? folders().filter(f => !f.closed).map(f => el('div', { 'data-key': f.root }, section(nameOf(f.root)), answer('members ' + f.root, () => el('div', {}, members(f.root).filter(m => !m.retired).map(m => {
      if (m.self) return el('div', { class: 'row', 'data-key': m.id }, name('This computer', ''), el('span', { class: 'small ok' }, 'Now'));
      const sel = f.root + '\n' + m.id;
      return el('button', { type: 'button', class: 'row' + (route.sel === sel ? ' chosen' : ''), 'data-key': m.id, 'aria-expanded': String(route.sel === sel), onclick: () => select(sel) },
        name('Another device', 'Id ' + m.id.slice(0, 6)), f.peer ? badge([f.peer.connection === 'connected' ? 'ok' : 'off', linkOf(f.peer)]) : el('span'));
    })))))
      : el('p', { class: 'muted' }, 'The list of devices is only on the computer that runs Syncr.')];
};

function deviceDetails() {
  const [root, id] = route.sel.split('\n');
  const f = status.roots.find(r => r.root === root);
  if (!f || !id) return null;
  const remove = () => ask({
    title: 'Remove this device?', ok: 'Remove the device', danger: true, fields: twice(),
    body: [el('p', {}, 'Device ', el('code', {}, id), ' no longer gets the changes of ' + nameOf(root) + '. The files it already has stay on it.'),
      el('p', {}, el('b', {}, 'This cannot be undone.'), ' You choose a new passphrase, and every other device will ask for it.')],
    run: async v => { const said = await report(f, 'retire', { actor: id, passphrase: v.passphrase }); go('devices'); return said; }
  });
  return [panelHead('devices', 'Another device'), facts([['Folder', nameOf(root)], ['Id', el('code', {}, id)]]),
    f.peerHosted ? el('p', { class: 'small muted' }, 'To disconnect it, open Advanced in this folder.') : el('div', {}, el('button', { type: 'button', class: 'item bad', onclick: remove }, 'Remove this device…'))];
}

// --- Settings ---------------------------------------------------------------------------------------------

PAGES.settings = () => {
  if (route.sub === 'access') return [trail([['Settings', () => go('settings')], ['Open from another device']]), answer('config', accessForm)];
  const published = cache.get('config')?.data?.saved.origins.join(', '), build = status.ui.build;
  const built = build.commit && 'Commit ' + build.commit + (build.committed ? ', ' + new Date(build.committed).toLocaleDateString([], { day: 'numeric', month: 'short', year: 'numeric' }) : '');
  const stop = () => ask({
    title: 'Stop Syncr?', ok: 'Stop Syncr', danger: true, body: el('p', {}, 'Nothing syncs until you start it again. Your files stay where they are.'),
    run: async () => { await post('/api/stop'); misses = 2; draw(); }
  });
  return [head('Settings'), section('This computer'),
    local() ? option('Start when I sign in', 'It takes effect the next time you sign in.', answer('startup', startup))
      : option('Signed in from another device', 'Syncr keeps running when you sign out.', el('form', { method: 'post', action: '/logout' }, el('button', { class: 'btn' }, 'Sign out'))),
    ...(local() ? [option('This browser tab', 'Signing out leaves Syncr running.', button('Sign out', () => act(async () => {
      await post('/logout');
      sessionStorage.removeItem('syncr-session');
      location.replace('/');
    })))] : []),
    option('Open Syncr from another device', published ? 'At ' + published : 'Off. Only this computer can open this page.', button(published ? 'Change' : 'Set up', () => go('settings', { sub: 'access' }))),
    section('All folders'),
    option('Sync everything now', '', button('Sync', () => syncNow())),
    option('Check every copy', 'Compares your files with what each copy says it holds.', button('Check', () => check(false))),
    section('Syncr'), option('Version ' + build.version, built),
    option('Stop Syncr', 'Nothing syncs until you start it again.', button('Stop…', stop))];
};

function startup(current) {
  const modes = [['off', 'No'], ['background', 'In the background'], ...(current.desktop || current.mode === 'desktop' ? [['desktop', 'With an icon']] : [])];
  const list = el('select', { 'aria-label': 'Start when I sign in', 'data-key': 'startup', 'data-keep': '' }, modes.map(([value, text]) => el('option', { value, selected: value === current.mode }, text)));
  list.onchange = async () => {
    list.disabled = true;
    try { current = await post('/api/startup', { mode: list.value }); say('Saved for the next time you sign in'); }
    catch (e) { say(e.message, true); }
    list.value = current.mode;
    list.disabled = false;
  };
  return list;
}

function accessForm({ saved, running }) {
  const restart = (saved.port !== running.port && saved.port !== 0) || JSON.stringify(saved.origins) !== JSON.stringify(running.origins);
  const error = el('p', { class: 'error', role: 'alert' });
  const origins = el('textarea', { name: 'origins', rows: 2, placeholder: 'https://this-computer.your-tailnet.ts.net' });
  origins.value = saved.origins.join('\n');
  const file = input('passwordFile', { placeholder: 'None', value: saved.passwordFile || '' });
  const password = input('password', { type: 'password', autocomplete: 'new-password', placeholder: running.password || saved.passwordFile ? 'Already set. Type to replace it.' : 'At least 8 characters' });
  return el('form', { class: 'stack column', 'data-key': 'access', 'data-keep': '', onsubmit: async ev => {
    ev.preventDefault();
    const v = Object.fromEntries(new FormData(ev.target));
    error.textContent = '';
    try {
      if (v.password) {
        file.value = v.passwordFile = (await post('/api/config/password', { password: v.password })).passwordFile;
        password.value = '';
      }
      const reply = await post('/api/config', { port: v.port, origins: v.origins, passwordFile: v.passwordFile });
      go('settings');
      say(reply.restart ? 'Saved. It takes effect the next time Syncr starts.' : 'Saved');
    } catch (e) { error.textContent = e.message; }
  } },
  restart ? el('div', { class: 'info' }, 'A saved change takes effect the next time Syncr starts.') : '',
  field('Address', origins, 'The address your proxy or Tailscale gives this computer, one per line. Leave it empty to turn this off.'),
  field('Password', password, 'Asked on the other device. It is not the passphrase of your folders. A new one works at once and signs the other devices out.'),
  more('More options', field('Port on this computer', input('port', { type: 'number', min: 0, max: 65535, value: saved.port }), '0 picks a free one. Now running on ' + running.port + '.'), field('Password file', file)),
  error, el('div', { class: 'actions' }, el('button', { class: 'btn primary' }, 'Save'), button('Cancel', () => go('settings'))));
}

// --- Log --------------------------------------------------------------------------------------------------

const logKey = () => 'log ' + JSON.stringify(shown);

/** type -> [icon, what happened], where the words may depend on the event; "needs" marks what went wrong. */
const EVENTS = {
  STARTED: ['settings', () => 'Syncr started'],
  STOPPED: ['settings', () => 'Syncr stopped'],
  SYNC_ADDED: ['syncs', e => nameOf(e.root) + ' started syncing'],
  SYNC_REMOVED: ['syncs', e => nameOf(e.root) + ' no longer syncs here'],
  PAUSED: ['syncs', e => nameOf(e.root) + ' was paused'],
  RESUMED: ['syncs', e => nameOf(e.root) + ' was resumed'],
  UNREACHABLE: ['needs', e => 'The copy of ' + nameOf(e.root) + ' could not be reached'],
  REACHABLE: ['syncs', e => nameOf(e.root) + ' syncs again'],
  PROBLEM: ['needs', e => nameOf(e.root) + ' has a problem'],
  DEVICE_ADDED: ['devices', e => 'A device joined' + (e.root ? ' ' + nameOf(e.root) : '')],
  DEVICE_REMOVED: ['devices', e => 'A device was removed from ' + nameOf(e.root)],
  SETTING: ['settings', e => 'The settings of ' + nameOf(e.root) + ' changed'],
  CHECKED: ['syncs', e => nameOf(e.root) + ' was checked'],
  REPAIRED: ['syncs', e => nameOf(e.root) + ' was repaired'],
  FILE_ADDED: ['file', () => 'added'],
  FILE_CHANGED: ['file', () => 'changed'],
  FILE_DELETED: ['file', () => 'deleted'],
  FOLDER_ADDED: ['files', () => 'added'],
  MORE_FILES: ['files', e => 'and ' + count(+e.detail, 'more file')],
  CONFLICT: ['needs', () => 'changed in two places'],
  RESOLVED: ['file', () => 'has one version again'],
  RESTORED: ['file', () => 'restore completed']
};

function logRow(e) {
  const [glyph, words] = EVENTS[e.type] || ['log', () => e.type];
  const inside = e.path.split('/').slice(0, -1);
  const where = e.path || e.type === 'MORE_FILES' ? [e.root ? nameOf(e.root) : '', ...inside].join(' / ') + (e.remote ? ', from another device' : '') : e.detail;
  const said = e.path ? [el('b', {}, baseName(e.path)), ' ' + words(e)] : words(e);
  const cells = [el('span', { class: 'name' }, icon(glyph, glyph === 'files' ? 'folder' : ''),
    el('div', { title: e.path || e.detail || null }, el('p', {}, said), where ? el('p', { class: 'small muted' }, where) : '')),
  el('span', { class: 'small muted' }, when(e.at))];
  const opens = ['FILE_ADDED', 'FILE_CHANGED', 'CONFLICT', 'RESOLVED', 'RESTORED'].includes(e.type) && status.roots.some(f => f.root === e.root);
  return opens ? el('button', { type: 'button', class: 'row event' + (glyph === 'needs' ? ' bad' : ''), 'data-key': e.id, onclick: () => openFile(e.root, e.path) }, cells) : el('div', { class: 'row event' + (glyph === 'needs' ? ' bad' : ''), 'data-key': e.id }, cells);
}

let typing = 0;

/** Another part of the log: drawn at once, then filled. */
function showLog(change) {
  Object.assign(shown, { limit: 200 }, change);
  draw();
  pull();
}

PAGES.log = () => {
  const list = (label, key, value, choices) => el('select', { 'aria-label': label, 'data-key': key, 'data-keep': '', onchange: ev => showLog({ [key]: ev.target.value }) },
    choices.map(([v, name]) => el('option', { value: v, selected: v === value }, name)));
  const gone = shown.root && !folderAt(shown.root) ? [[shown.root, baseName(shown.root)]] : [];
  return [head('Log'),
    el('div', { class: 'filters' },
      el('input', { type: 'search', placeholder: 'Find a file or a folder', 'aria-label': 'Find', 'data-key': 'text', 'data-keep': '', value: shown.text,
        oninput: ev => { clearTimeout(typing); const text = ev.target.value.trim(); typing = setTimeout(() => showLog({ text }), 250); } }),
      list('Show', 'group', shown.group, [['all', 'Everything'], ['files', 'Files'], ['syncs', 'Syncs and devices'], ['problems', 'Problems']]),
      list('Folder', 'root', shown.root, [['', 'All folders'], ...folders().map(f => [f.root, nameOf(f.root)]), ...gone])),
    answer(logKey(), log => el('div', {}, log.events.length ? log.events.map(logRow) : el('p', { class: 'muted' }, shown.text || shown.root || shown.group !== 'all' ? 'Nothing matches.' : 'Nothing yet.'),
      log.more ? el('p', { class: 'more' }, shown.limit < 2000 ? button('Show older', () => showLog({ limit: shown.limit + 300 })) : 'For something older, search for its name.') : '')),
    el('details', { 'data-key': 'log', 'data-keep': '' }, el('summary', {}, 'Technical log'), el('pre', { class: 'log mono', id: 'events' }))];
};

/** The log sits in a kept element so that it can stay open; its text still follows the events. */
function fillLog() {
  const pre = $('events'), events = cache.get('events')?.data;
  if (!pre || !events) return;
  const text = events.join('\n') || 'Nothing yet';
  if (pre.textContent === text) return;
  const end = pre.scrollTop + pre.clientHeight >= pre.scrollHeight - 4;
  pre.textContent = text;
  if (end) pre.scrollTop = pre.scrollHeight;
}

// --- Adding a folder: one question per page ---------------------------------------------------------------

const START = {
  new: { title: 'New folder', offer: 'Sync a new folder', help: 'Choose a folder and where its copy goes.', icon: 'plus' },
  join: { title: 'Join a folder', offer: 'Join a folder from another device', help: 'You have an invite, or the device is nearby.', icon: 'devices' },
  kit: { title: 'Recover a folder', offer: 'Recover a folder', help: 'You have a recovery kit.', icon: 'back' },
  watch: { title: 'Folder already set up', offer: 'Use a folder already set up', help: 'Use this after an interruption if the folder already has Syncr settings.', icon: 'files' }
};

const startChoices = () => el('div', { class: 'group' }, Object.entries(START).filter(([kind]) => kind !== 'kit' || local()).map(([kind, s]) => choice(s.offer, s.help, () => startWizard(kind), s.icon)));

function startWizard(kind) {
  go('add');
  wizard = { kind, step: 0, turn: ++turns, v: {} };
  redraw();
}

/** The form is kept across refreshes, so that typing is never lost; a new turn is what replaces it. */
function redraw() {
  if (wizard) wizard.turn = ++turns;
  draw();
  const first = $('main').querySelector('form input:not([type=radio])');
  if (first) first.focus();
}

const stepsOf = w => ({
  new: ['folder', 'where', 'passphrase'], join: ['invite', 'folder', ...(w.peer ? [] : ['where']), 'passphrase'],
  kit: ['kit', 'folder', 'where', 'passphrase'], watch: ['folder', 'passphrase']
})[w.kind];

const backends = () => cache.get('backends').data.backends;
const SERVERS = ['sftp', 'webdav', 'ftp'];

/** The backend the answers so far point at; undefined when the folder syncs from device to device. */
function backendOf(w) {
  const place = w.imported ? w.imported.backend : w.watched ? w.watched.providerId : w.v.place || 'filesystem';
  return backends().find(b => b.id === (place === 'server' ? w.v.server || 'sftp' : place));
}

/** Remembers what was typed on this step. */
function collect(form) {
  // Unchecked boxes are absent from FormData. Never retain an earlier opt-in.
  for (const box of form.querySelectorAll('input[type=checkbox][name^="f."]')) if (!box.checked) delete wizard.v[box.name];
  for (const [name, value] of new FormData(form)) if (typeof value === 'string') wizard.v[name] = value;
}

const own = (name, attrs) => input(name, { value: wizard.v[name] || null, ...attrs });

function clearBackendFields(w) {
  for (const name of Object.keys(w.v)) if (name.startsWith('f.')) delete w.v[name];
}

/** The folder wizard and hybrid attachment use the same provider controls. */
function providerField(f, value = '', required = f.required) {
  const name = 'f.' + f.key;
  if (f.control === 'select') {
    return field(f.label, el('select', { name, required }, f.choices.map(v => el('option', { value: v, selected: v === value }, v))));
  }
  if (f.control === 'checkbox') {
    return field(f.label, input(name, { type: 'checkbox', value: 'true', checked: value === 'true', required }), f.hint);
  }
  const type = f.control === 'https_url' ? 'url' : ['path', 'directory'].includes(f.control) ? 'text' : f.control || (f.secret ? 'password' : 'text');
  const limits = type === 'number' ? { min: 1, max: f.max, step: 1 } : {};
  const control = input(name, { type, required, value: value || null, placeholder: f.hint,
    pattern: f.pattern || null, title: f.hint || null, ...limits });
  if (f.control === 'directory') {
    const browse = button('Browse folders', event => event.currentTarget.replaceWith(folderPicker(control)));
    return field(f.label, el('div', { class: 'stack' }, control, browse));
  }
  return field(f.label, control, f.control === 'path' ? 'Path on the computer running Syncr' : '');
}

/** The questions of one backend; what it can do without waits behind "More options". */
function backendFields(b, secretsOnly) {
  const dropbox = b.id === 'dropbox' && local();
  const fields = b.fields.filter(f => !secretsOnly || f.secret);
  const one = f => providerField(f, wizard.v['f.' + f.key], f.required && !dropbox);
  const main = f => !dropbox && (f.required || f.control === 'select' || f.control === 'checkbox' || f.key === 'user' || f.key === 'password');
  const rest = fields.filter(f => !main(f));
  return [dropbox ? dropboxSignIn(wizard) : [el('p', { class: 'small muted' }, b.note), ...fields.filter(main).map(one)],
    rest.length ? more('More options', rest.map(one)) : ''];
}

/** What says which Dropbox app a sign-in is for: the key typed, or the one a folder was set up with. */
const dropboxAsk = w => w.watched ? { mode: 'watch', folder: w.v.folder.trim() } : { 'f.appKey': (w.v['f.appKey'] || '').trim() };

function dropboxSignIn(w) {
  const at = w.dropbox, connect = text => button(text, ev => connectDropbox(ev.target.closest('form')), 'primary');
  if (at?.state === 'connected') {
    return [el('p', { class: 'ok' }, 'Connected to Dropbox'), el('div', {}, link('Use another account', ev => connectDropbox(ev.target.closest('form'))))];
  }
  if (at?.state === 'waiting') {
    return el('div', { class: 'info stack' }, el('p', { role: 'status' }, 'Allow access in the Dropbox tab, then come back here. Dropbox calls Syncr “YourSyncr”.'),
      el('div', { class: 'actions' }, button('Open Dropbox again', () => window.open(at.url, '_blank', 'noopener,noreferrer')), button('Cancel', () => dropDropbox(w))));
  }
  return [el('p', { class: 'muted' }, w.kind === 'new' ? 'Syncr keeps the encrypted copy in a folder of its own, inside the Apps folder. It cannot see the rest of your Dropbox.'
    : 'Sign in to the same Dropbox account as the other device. Syncr only sees its own folder there.'),
    at?.error ? el('p', { class: 'error', role: 'alert' }, at.error) : '', el('div', {}, connect('Connect to Dropbox'))];
}

/** Shows the sign-in as it is now, with what was typed meanwhile. */
function showDropbox(w, now) {
  if (wizard !== w) return;
  w.dropbox = now;
  const form = $('main').querySelector('form');
  if (form) collect(form);
  w.turn = ++turns;
  draw();
}

function dropDropbox(w) {
  const at = w.dropbox;
  if (at?.id) post('/api/local/dropbox/cancel', { login: at.id }).catch(() => {}); // it also ends by itself
  showDropbox(w, null);
}

async function connectDropbox(form) {
  collect(form);
  // Opened by the click itself: a browser blocks a tab that opens after the answer of the server.
  const w = wizard, wanted = dropboxAsk(w), tab = window.open('', '_blank');
  let login;
  try { login = await post('/api/local/dropbox', wanted); }
  catch (e) { if (tab) tab.close(); showDropbox(w, { error: e.message }); return; }
  if (tab) { tab.opener = null; tab.location.href = login.url; }
  const at = { id: login.id, url: login.url, app: JSON.stringify(wanted), state: 'waiting' };
  if (login.paste) {
    const connected = await ask({
      title: 'Connect to Dropbox', ok: 'Connect',
      body: el('p', {}, 'Allow access in the Dropbox tab, then paste the code it gives you. ', el('a', { href: login.url, target: '_blank', rel: 'noopener noreferrer' }, 'Open Dropbox again'), '.'),
      fields: field('Code from Dropbox', input('code', { type: 'password', required: true })),
      run: async v => { await post('/api/local/dropbox/code', { login: login.id, code: v.code.trim() }); }
    });
    if (connected) showDropbox(w, { ...at, state: 'connected' });
    else post('/api/local/dropbox/cancel', { login: login.id }).catch(() => {});
    return;
  }
  showDropbox(w, at);
  while (wizard === w && w.dropbox === at) {
    await new Promise(next => setTimeout(next, 1000));
    if (wizard !== w || w.dropbox !== at) break;
    let now;
    try { now = await post('/api/local/dropbox/state', { login: at.id }); }
    catch (e) { if (e instanceof Unreachable) continue; now = { state: 'failed', error: e.message }; }
    if (w.dropbox !== at || now.state === 'waiting') continue;
    showDropbox(w, now.state === 'connected' ? { ...at, state: 'connected' } : { error: now.error });
  }
  if (wizard !== w) post('/api/local/dropbox/cancel', { login: at.id }).catch(() => {});
}

/** The connected sign-in, or null when a token was given by hand. Refuses to go on with neither. */
function dropboxLogin(w) {
  if (w.v['f.refreshToken']) return null;
  if (w.dropbox?.id && w.dropbox.app !== JSON.stringify(dropboxAsk(w))) {
    const why = 'That sign-in was for another app key. Connect to Dropbox again.';
    showDropbox(w, { error: why });
    throw new Error(why);
  }
  if (w.dropbox?.state !== 'connected') throw new Error('Connect to Dropbox first.');
  return w.dropbox.id;
}

const unavailablePeer = 'Direct and hybrid sync require POSIX storage on both devices. Use a storage invite on this computer.';

async function setupPreview(w) {
  if (!local()) return;
  const b = w.peer ? null : backendOf(w);
  return post('/api/local/setup', { folder: w.v.folder.trim(), backend: b ? b.id : 'peer',
    mode: w.kind === 'new' ? 'init' : 'connect', repository: (w.v.repository || '').trim(),
    invite: w.peer?.invite || '', store: b?.id === 'filesystem' ? w.v['f.root'] : '', identity: b?.id === 'sftp' ? (w.v['f.identity'] || '') : '' });
}

function setupSummary(w) {
  const d = w.review;
  if (!d) return '';
  return el('div', { class: 'info' },
    el('p', { class: 'strong' }, count(d.files, 'local file') + ' · ' + size(d.bytes) + ' · ' + d.excluded + ' left out'),
    el('p', {}, d.existing ? 'Using your .syncrignore.' : d.defaults ? 'Suggested local exclusions apply, including build folders and version control data.' : 'No local exclusions configured.'),
    d.excluded ? more('Review exclusions', d.named.map(name => el('code', {}, name)), d.excluded > d.named.length ? 'More paths omitted.' : '') : '',
    el('p', { class: 'small muted' }, 'Cancel to adjust .syncrignore before setup. Storage access and credentials are checked when you start.'),
    el('p', { class: 'small muted' }, 'Keep the passphrase, storage credentials and local rules separate from any recovery kit. Keep an independent backup.'));
}

const STEPS = {
  folder: w => {
    const target = own('folder', { required: true, placeholder: /^Win/.test(navigator.platform) ? 'C:\\Users\\me\\Documents\\notes' : '/Users/me/Documents/notes' });
    const empty = w.kind === 'join' || w.kind === 'kit';
    return [w.kind === 'kit' ? el('p', { class: 'info' }, 'Kit readable · ' + w.v.repository + '. Check the storage address before entering credentials.') : '', el('h2', {}, w.kind === 'new' ? 'Which folder do you want to sync?' : w.kind === 'watch' ? 'Where is it?' : 'Where should it go?'),
      field('Folder', target, empty ? 'Choose an empty folder, or add a new name at the end. You can put your saved .syncrignore there first.' : 'On the computer that runs Syncr.'), folderPicker(target)];
  },
  invite: w => {
    const pairing = field('Pairing address', own('pairing', { placeholder: '192.168.1.20:41731' }), 'The other device shows it after “Wait for the device”.');
    const invite = own('invite', { placeholder: 'syncr1:…', spellcheck: 'false' });
    invite.oninput = () => { pairing.hidden = !status.ui.peerAvailable || !invite.value.trim().startsWith('syncrp1:'); };
    invite.oninput();
    return [el('h2', {}, 'Paste the invite'), field('Invite', invite, 'On the other device: Syncs, then the folder, then Share.'), pairing,
      status.ui.peerAvailable ? el('div', { class: 'stack tight' }, el('h2', {}, 'Or pick a device nearby'), nearby(w)) : el('p', { class: 'muted' }, unavailablePeer),
      more('I only have the repository id', field('Repository id', own('repository')))];
  },
  kit: w => [el('h2', {}, 'Open your recovery kit'),
    el('p', {}, 'Choose a saved kit to check its format and storage address. You can cancel after this step without contacting storage.'),
    more('Which recovery do I need?',
      el('p', {}, 'New computer or lost local state. Keep your old folder untouched. Restore into an empty folder, then compare with your independent backup.'),
      el('p', {}, 'Lost settings only. If the hidden .syncr folder is intact, cancel and choose Use a folder already set up. Enter your credentials again.'),
      el('p', {}, 'Lost device. Revoke its storage access, then remove it under Devices on a trusted computer. Change the passphrase and update the remaining devices.'),
      el('p', {}, 'One missing file. In the original folder open Advanced, then Find a deleted file. Select its version and restore a copy.'),
      el('p', {}, 'Peer folder. Request enrollment from a surviving device. A storage kit cannot replace a peer identity.')),
    field('Kit file', el('input', { type: 'file', name: 'kit', required: !w.imported }),
    w.imported ? 'The kit is read. Choose a file only to replace it.' : 'Its name ends with .syncr-kit. You also need the passphrase, which is not in the kit.')],
  where: w => {
    const b = backendOf(w);
    if (w.imported) {
      return [el('h2', {}, 'Is the copy still there?'), el('p', { class: 'muted' }, 'This comes from the ' + (w.kind === 'kit' ? 'kit' : 'invite') + '. Change what is different on this computer, and add your own sign-in.'),
        el('p', { class: 'strong' }, b.label), backendFields(b)];
    }
    const ids = backends().map(x => x.id), servers = backends().filter(x => SERVERS.includes(x.id));
    const cards = [ids.includes('filesystem') && ['filesystem', 'A drive', 'USB or network'], servers.length && ['server', 'A server', 'SFTP, WebDAV or FTPS'], ids.includes('dropbox') && ['dropbox', 'Dropbox', 'Your own account'],
      ...[['s3', 'Bucket and optional prefix'], ['gdrive', 'Your Drive folder']].filter(([id]) => ids.includes(id)).map(([id, help]) => [id, backends().find(x => x.id === id).label, help]),
      w.kind === 'new' && status.ui.peerAvailable && ['peer', 'Another device', 'No storage in between'], ...backends().filter(b => !PLACES[b.id]).map(b => [b.id, b.label, b.note])].filter(Boolean);
    const place = w.v.place || 'filesystem';
    const change = ev => {
      const { name, value, form } = ev.target;
      collect(form);
      clearBackendFields(w);
      w.turn = ++turns;
      draw();
      const again = $('main').querySelector(name === 'place' ? '[name=place][value="' + CSS.escape(value) + '"]' : '[name=server]');
      if (again) again.focus();
    };
    return [el('h2', {}, w.kind === 'new' ? 'Where should the copy go?' : 'Where is the copy?'),
      el('p', { class: 'muted' }, 'Storage lets devices sync at different times. ' + (status.ui.peerAvailable ? 'Direct sync needs both devices online. For hybrid sync start with another device, then add storage in Advanced.' : unavailablePeer)),
      el('div', { class: 'cards' }, cards.map(([id, title, help]) => el('label', { class: id === place ? 'chosen' : '' },
        el('input', { type: 'radio', name: 'place', value: id, checked: id === place, onchange: change }), title, el('p', { class: 'small muted' }, help)))),
      place === 'server' ? field('Kind of server', el('select', { name: 'server', onchange: change }, servers.map(x => el('option', { value: x.id, selected: x.id === b.id }, x.label)))) : '',
      b ? backendFields(b) : [el('div', { class: 'info' }, 'Both devices must be on at the same time to sync, and both need macOS or Linux. You invite the other one at the end.'),
        status.peerListener ? '' : more('More options', field('Address of this computer', own('address', { placeholder: 'host:port' }), 'Leave it empty to let Syncr choose.'))]];
  },
  passphrase: w => {
    if (w.watched) {
      const b = w.watched.hasCredentials ? null : backendOf(w);
      return [w.watched.hasPassphrase ? el('p', {}, 'Syncr still has the passphrase of this folder.') : [el('h2', {}, 'What is its passphrase?'), field('Passphrase', input('passphrase', { type: 'password', required: true }))],
        b && b.fields.some(f => f.secret) ? [el('h2', {}, 'Sign in to the storage'), backendFields(b, true)] : ''];
    }
    if (w.kind === 'new') return [el('h2', {}, 'Choose a passphrase'), el('p', { class: 'muted' }, 'It locks your files before they leave this computer. Nobody can recover it for you, so write it down.'), twice('Passphrase')];
    return [el('h2', {}, 'What is its passphrase?'), field('Passphrase', own('passphrase', { type: 'password', required: true }), 'The one used on the other device.')];
  }
};

/** Folder names on the computer that runs Syncr. Opening one also chooses it. */
function folderPicker(target) {
  const list = el('div', { class: 'picker', role: 'group', 'aria-label': 'Folders' });
  const show = async (path, chosen) => {
    try {
      const at = await get('/api/folders', path ? { path } : null);
      if (chosen) target.value = at.path;
      list.replaceChildren(...(at.parent ? [el('button', { type: 'button', onclick: () => show(at.parent, true) }, icon('back'), 'Up to ' + baseName(at.parent))] : []),
        ...at.entries.map(e => el('button', { type: 'button', onclick: () => show(e.path, true) }, icon('files'), e.name)),
        ...(at.entries.length ? [] : [el('p', { class: 'muted' }, 'No folder in here')]));
      list.scrollTop = 0;
    } catch (e) { list.replaceChildren(el('p', { class: 'error' }, e.message)); }
  };
  show(target.value.trim());
  return list;
}

function nearby(w) {
  const again = () => {
    const form = $('main').querySelector('form');
    if (wizard !== w || stepsOf(w)[w.step] !== 'invite' || !form) return;
    collect(form);
    w.turn = ++turns;
    draw();
  };
  const look = async () => {
    w.nearby = 'looking';
    again();
    try { w.nearby = await get('/api/peer/nearby', { seconds: '3' }); } catch (e) { w.nearby = { error: e.message }; }
    again();
  };
  if (w.nearby === 'looking') return el('p', { class: 'muted' }, 'Looking for devices…');
  const search = el('div', {}, button(w.nearby ? 'Look again' : 'Look for devices', look));
  if (!w.nearby) return search;
  if (w.nearby.error) return [el('p', { class: 'error' }, w.nearby.error), search];
  if (!w.nearby.configured) return el('p', { class: 'muted' }, 'This computer has not synced directly with another device yet. Use an invite the first time.');
  const offers = w.nearby.devices.flatMap(d => d.offers.map(o => [d, o]));
  return [offers.length ? el('div', { class: 'group' }, offers.map(([d, o]) => option(o.label, 'From ' + (d.label || 'a device') + ' at ' + d.address, button('Join', () => openOffer(w, d, o)), 'devices')))
    : el('p', { class: 'muted' }, 'No folder is offered nearby. On the other device, open Share and offer the folder.'), search];
}

async function openOffer(w, device, offer) {
  const opened = await ask({
    title: 'Join ' + offer.label, ok: 'Continue', body: el('p', {}, 'The passphrase of this folder opens the offer.'), fields: field('Passphrase', input('passphrase', { type: 'password', required: true })),
    run: async v => {
      const seen = (await post('/api/peer/nearby', { seconds: '3', passphrase: v.passphrase })).devices.find(d => d.device === device.device);
      if (!seen) throw new Error('This device does not answer any more.');
      const open = seen.offers.find(o => o.label === offer.label && o.invite);
      if (!open) throw new Error('This passphrase does not open the offer.');
      if (!seen.pairing) throw new Error('This device no longer waits for others. Offer the folder again there.');
      w.peer = { invite: open.invite, pairing: seen.pairing };
      w.imported = null;
      w.v.passphrase = v.passphrase;
    }
  });
  if (opened && wizard === w) { w.step = 1; redraw(); }
}

/** Checks one answer before the next question. */
const LEAVE = {
  folder: async w => {
    if (w.kind !== 'watch') { if (w.peer) w.review = await setupPreview(w); return; }
    const info = await get('/api/roots/inspect', { folder: w.v.folder.trim() });
    if (!info.syncr) throw new Error('Syncr never synced this folder. Go back and choose “Sync a new folder”.');
    w.watched = info;
  },
  invite: async w => {
    const invite = (w.v.invite || '').trim();
    if (w.imported) clearBackendFields(w);
    w.imported = w.peer = null;
    if (invite.startsWith('syncrp1:')) {
      if (!status.ui.peerAvailable) throw new Error(unavailablePeer);
      if (!(w.v.pairing || '').trim()) throw new Error('This invite also needs the pairing address.');
      w.peer = { invite, pairing: w.v.pairing.trim() };
    } else if (invite) await importInto(w, { invite });
    else if (!(w.v.repository || '').trim()) throw new Error('Paste an invite, or pick a device nearby.');
  },
  kit: async (w, form) => {
    const file = form.elements.kit.files[0];
    if (!file) return;
    w.imported = null; // a refused second kit must not leave the first one's answers behind
    clearBackendFields(w);
    delete w.v.repository;
    if (file.size > 40000) throw new Error('This file is too large to be a recovery kit.');
    const kit = btoa(String.fromCharCode(...new Uint8Array(await file.arrayBuffer())));
    try { await importInto(w, { kit }); say('Kit readable. Storage access and passphrase still need checking.'); }
    catch (e) {
      form.elements.kit.value = '';
      form.elements.kit.required = true;
      throw e instanceof Unreachable ? e : new Error('This kit cannot be read: ' + e.message);
    }
  },
  where: async w => {
    const b = backendOf(w);
    if (b && b.id === 'dropbox' && local()) {
      dropboxLogin(w);
      const root = (w.v['f.root'] || '').trim() || b.fields.find(f => f.key === 'root').hint;
      if (!root.startsWith('/')) throw new Error('The folder in Dropbox starts with /, such as /repositories.');
      w.v['f.root'] = root;
    }
    w.review = await setupPreview(w);
  }
};

async function importInto(w, what) {
  const info = await post('/api/local/admin', { action: 'import', ...what });
  if (!backends().some(b => b.id === info.backend)) throw new Error('This Syncr cannot use the storage “' + info.backend + '”.');
  w.imported = info;
  w.v.repository = info.repository;
  for (const [key, value] of Object.entries(info.fields)) w.v['f.' + key] = value;
}

/**
 * An SSH server Syncr has never seen is refused before a password is sent, because the password goes to
 * whoever answers. The refusal is a question: this shows the key on offer and waits for a person. True when
 * it was trusted just now, so the action that failed is worth repeating.
 */
async function trustServer(query) {
  let offer;
  try { offer = await post('/api/trust/probe', query); } catch (notThisProblem) { return false; }
  if (offer.status === 'TRUSTED') return false;
  const server = offer.host + ':' + offer.port;
  if (offer.status === 'CONFLICT') {
    throw new Error(server + ' shows ' + offer.keyType + ' ' + offer.fingerprint + ', but ' + offer.store + ' already records ' + offer.alreadyTrusted.join(', ')
      + '. Either the server changed its key or this is another server. Ask whoever runs it, then edit that file by hand.');
  }
  return ask({
    title: 'Is this your server?', ok: 'Yes, continue',
    body: [el('p', {}, 'Syncr connects to ', el('b', {}, server), ' for the first time. It shows this key:'), el('div', { class: 'info mono' }, offer.keyType + ' ' + offer.fingerprint),
      offer.alreadyTrusted.length ? el('p', { class: 'error' }, 'Another kind of key is already recorded for it: ' + offer.alreadyTrusted.join(', ')) : '',
      el('p', { class: 'muted' }, 'Compare it with the one from the person who runs the server. If it is different, cancel: your password would go to whoever answers. A trusted key is written to ' + offer.store + '.')],
    run: async () => { await post('/api/trust/accept', { ...query, fingerprint: offer.fingerprint }); }
  });
}

/** Posts, and if an unknown server was the only thing in the way, posts again once. */
async function postTrusting(url, params, b) {
  try { return must(await post(url, params)); }
  catch (failed) {
    if (!b || !b.trust) throw failed;
    const secret = new Set(b.fields.filter(f => f.secret).map(f => 'f.' + f.key));
    const plain = Object.entries(params).filter(([k, v]) => k.startsWith('f.') && v && !secret.has(k));
    if (!await trustServer(params.backend ? { backend: b.id, ...Object.fromEntries(plain) } : { folder: params.folder })) throw failed;
    return must(await post(url, params));
  }
}

async function finish(w) {
  const folder = w.v.folder.trim(), passphrase = w.v.passphrase || '';
  if (w.review && JSON.stringify(w.review) !== JSON.stringify(await setupPreview(w))) {
    throw new Error('The local folder changed. Go back and review it again.');
  }
  if (w !== wizard) return;
  if (w.peer) { w.waiting = await post('/api/peer/adopt', { folder, passphrase, ...w.peer }); return; }
  const b = backendOf(w);
  if (!b && !w.watched) { w.done = must(await post('/api/peer/init', { folder, passphrase, address: (w.v.address || '').trim() })).root; return; }
  const params = { folder };
  if (passphrase) params.passphrase = passphrase;
  for (const f of b ? b.fields : []) if (w.v['f.' + f.key]) params['f.' + f.key] = w.v['f.' + f.key];
  const login = b && b.id === 'dropbox' && local() ? dropboxLogin(w) : null;
  if (login && w.watched) { w.done = must(await post('/api/local/dropbox/add', { ...params, mode: 'watch', login })).root; return; }
  if (w.watched) { w.done = (await postTrusting('/api/roots/watch', params, b)).root; return; }
  params.backend = b.id;
  params.mode = w.kind === 'new' ? 'init' : 'connect';
  if (w.kind !== 'new') params.repository = w.v.repository.trim();
  if (login) {
    try { w.done = must(await post('/api/local/dropbox/add', { ...params, login })).root; }
    catch (e) {
      // The sign-in may have expired while the questions were answered: then it has to be done again.
      await post('/api/local/dropbox/state', { login }).catch(gone => { if (!(gone instanceof Unreachable)) w.dropbox = null; });
      throw w.dropbox ? e : new Error('The Dropbox sign-in expired. Go back and connect to Dropbox again.');
    }
    return;
  }
  w.done = (await postTrusting('/api/roots/add', params, b)).root;
}

PAGES.add = () => {
  const w = wizard, cancel = button('Cancel', () => go('files'));
  if (!w) return [head('Add a folder', cancel), el('div', { class: 'column' }, startChoices())];
  if (w.done) return addDone(w);
  if (w.waiting) return [head(START[w.kind].title, cancel), addWaiting(w)];
  return [head(START[w.kind].title, cancel), answer('backends', () => stepForm(w))];
};

function stepForm(w) {
  const all = stepsOf(w), step = all[w.step], last = w.step === all.length - 1, verb = last ? 'Start syncing' : 'Continue';
  const error = el('p', { class: 'error', role: 'alert' });
  const next = el('button', { class: 'btn primary' }, verb);
  const attrs = { class: 'stack column', 'data-key': 'step ' + w.turn, 'data-keep': '' };
  // The daemon is asked for folder names while a step is built, so a step on screen is not built again.
  if ($('main').querySelector('form[data-key="' + attrs['data-key'] + '"]')) return el('form', attrs);
  const submit = async form => {
    collect(form);
    error.textContent = '';
    if ('again' in form.elements && w.v.again !== w.v.passphrase) { error.textContent = 'The two passphrases are different.'; return; }
    next.disabled = true;
    if (last) next.textContent = 'Working…';
    try {
      if (LEAVE[step]) await LEAVE[step](w, form);
      if (w !== wizard) return;
      if (last) {
        await finish(w);
        delete w.v.passphrase;
        delete w.v.again;
        refresh();
      } else w.step++;
      if (wizard === w) redraw();
    } catch (e) { error.textContent = e.message; }
    finally {
      next.disabled = false;
      next.textContent = verb;
    }
  };
  const back = ev => {
    collect(ev.target.closest('form'));
    if (w.step) w.step--; else wizard = null;
    redraw();
  };
  return el('form', { ...attrs, onsubmit: ev => { ev.preventDefault(); if (!next.disabled) submit(ev.target); } },
    el('p', { class: 'small muted' }, 'Step ' + (w.step + 1) + ' of ' + all.length), STEPS[step](w), last ? setupSummary(w) : '', error, el('div', { class: 'actions' }, next, button('Back', back)));
}

function addDone(w) {
  const f = folderAt(w.done);
  if (!f) return [head(baseName(w.done) + ' is added'), el('p', { class: 'muted' }, 'Opening it…')];
  return [head(nameOf(w.done) + ' is syncing'), el('div', { class: 'stack column' }, el('p', {}, 'You can close this page. Syncr keeps working.'),
    el('p', { class: 'info' }, 'Confirm both directions. Add a small test file here and wait for it on the other device. Edit it there and check that the edit arrives here.'),
    w.kind === 'kit' ? el('div', { class: 'group' },
      option('Check recovered files', 'Wait for sync to finish, then download and compare. Check important files against a separate backup before relying on them.', button('Full check', () => check(true, f.root))),
      option('Restore your exclusions', 'Check your saved .syncrignore rules before adding files or editing this folder.', button('Open folder settings', () => go('syncs', { sub: 'rules', root: w.done }))),
      option('Missing a device?', 'Remove the lost device and rotate the passphrase. Revoke storage access separately.', button('Devices', () => go('devices')))) : '',
    local() || f.peerHosted ? el('div', { class: 'group' },
      local() && !f.peerHosted ? option('Save a recovery kit', 'It helps you get this folder back if you lose this computer. Keep it somewhere else.', button('Save', () => saveKit(f), 'primary')) : '',
      option('Share it with another device', '', button('Share', () => go('syncs', { sub: 'share', root: w.done })))) : '',
    el('div', {}, button('See my folders', () => go('syncs'))))];
}

/** This computer introduced itself, and nothing more: only the other device can let it in. */
function addWaiting(w) {
  const { outcome, detail, device, folder } = w.waiting;
  const again = button('Start over', () => { w.waiting = null; w.step = 0; redraw(); });
  if (outcome !== 'waiting') {
    return el('div', { class: 'stack column' }, el('h2', {}, outcome === 'offline' ? 'The other device does not answer' : 'The other device refused'), el('p', { class: 'error' }, detail), el('p', {}, 'Ask for a fresh pairing address. Retry with the same invitation and folder to keep your fingerprint.'), el('div', {}, again));
  }
  const join = () => act(async () => { must(await post('/api/peer/join', { folder, invite: w.peer.invite })); w.done = folder; });
  return el('div', { class: 'stack column' }, el('h2', {}, 'Now, on the other device'), el('p', {}, 'Open Needs you there. It must show exactly this:'), el('div', { class: 'info mono fingerprint' }, device),
    el('p', {}, 'If it is the same, let this computer in there, then come back here.'), el('div', { class: 'actions' }, button('It is done, join', join, 'primary'), again));
}

// --- drawing ----------------------------------------------------------------------------------------------

const alone = (title, intro, ...body) => el('div', { class: 'alone', 'data-key': title }, el('div', { class: 'stack tight' }, heading(title), el('p', { class: 'muted' }, intro)), body);

/** What replaces every page, when there is nothing to show yet or any more. */
function wholePage() {
  if (signedOut) return location.hostname === '127.0.0.1'
    ? alone('You are signed out', 'Open Syncr from its icon or run:', copyable('syncr ui --open'))
    : alone('You are signed out', 'Reload this page to sign in.', button('Reload', () => location.reload(), 'primary'));
  if (misses > 1) return alone('Syncr is stopped', 'Nothing syncs for now. Your files are safe on this computer. Start Syncr again from its icon, or run:', copyable('syncr daemon start'));
  return status ? null : el('p', { class: 'muted' }, 'Loading…');
}

const DETAILS = { files: () => route.root ? fileDetails() : null, syncs: () => route.sub ? null : syncDetails(), devices: () => route.sub ? null : deviceDetails() };

function draw() {
  let page = wholePage(), panel = null;
  $('app').classList.toggle('alone-app', !!page);
  if (!page) {
    const empty = !status.roots.length && !status.unopened.length;
    if (empty && status.opening) page = el('p', { class: 'muted' }, 'Opening your folders…');
    else if (empty && !['add', 'log', 'settings'].includes(route.page)) page = alone('Welcome to Syncr', 'Your folders, the same on all your devices. Encrypted before they leave this computer.', startChoices());
    else {
      page = el('div', { 'data-key': address({ ...route, sel: '' }) }, PAGES[route.page]());
      const inside = route.sel && DETAILS[route.page] ? DETAILS[route.page]() : null;
      if (inside) panel = el('div', { class: 'stack', 'data-key': route.sel }, inside);
    }
    drawFrame(empty);
  }
  morph($('main'), el('main', { id: 'main' }, page));
  morph($('details'), el('section', { id: 'details', 'aria-label': 'Details', hidden: !panel }, panel));
  $('app').classList.toggle('with-details', !!panel);
  fillLog();
}

function drawFrame(empty) {
  const waiting = needs().length, states = status.roots.map(folderState);
  const entries = [['files', 'Files'], ['syncs', 'Syncs'], ['needs', 'Needs you'], ['devices', 'Devices'], ['log', 'Log'], ['settings', 'Settings']];
  morph($('nav'), el('nav', { id: 'nav', 'aria-label': 'Main' }, entries.map(([page, name]) => el('button', { type: 'button', class: 'nav', 'data-key': page, 'aria-current': route.page === page ? 'page' : null, onclick: () => go(page) },
    icon(page), name, page === 'needs' && waiting ? el('b', {}, waiting) : ''))));
  const overall = waiting ? ['bad', waiting === 1 ? '1 thing needs you' : waiting + ' things need you'] : empty ? ['off', 'No folder yet'] : status.roots.every(f => f.paused) ? ['off', 'Paused']
    : states.some(s => s[0] === 'busy') ? ['busy', 'Syncing…'] : states.some(s => s[0] !== 'ok') ? ['off', 'Some folders are waiting'] : ['ok', 'Up to date'];
  morph($('state'), el('div', { id: 'state', class: 'small muted' }, badge(overall), el('p', {}, 'Syncr ' + status.ui.build.version)));
}

document.addEventListener('keydown', ev => { if (ev.key === 'Escape' && route.sel && !$('dialog').open) select(route.sel); });
draw();
refresh();
setInterval(refresh, 2000);
