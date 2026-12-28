'use strict';

// What the pages are built with: requests to the daemon, elements, in-place updates, and the one dialog.

const HEADERS = { 'X-Syncr': '1' };
if (location.hostname === '127.0.0.1') {
  const meta = document.querySelector('meta[name="syncr-session"]');
  if (meta) {
    history.replaceState(null, '', ['#needs', '#log'].includes(location.hash) ? '/' + location.hash : '/');
    sessionStorage.setItem('syncr-session', meta.content);
    meta.remove();
  }
  const session = sessionStorage.getItem('syncr-session');
  if (session) HEADERS['X-Syncr-Session'] = session;
}

/** A request that never reached the daemon, as opposed to one it refused. */
class Unreachable extends Error {}

async function request(url, options) {
  let reply;
  try { reply = await fetch(url, { credentials: 'same-origin', mode: 'same-origin', redirect: 'error', ...options }); }
  catch (e) { throw new Unreachable('syncr does not answer. It may be stopped.'); }
  let data;
  try { data = await reply.json(); }
  catch (e) { throw new Error(reply.statusText || 'Unexpected reply'); }
  if (!reply.ok) throw Object.assign(new Error(data.error || reply.statusText), { status: reply.status });
  return data;
}

function get(url, params) {
  return request(params ? url + '?' + new URLSearchParams(params) : url, { headers: HEADERS });
}

function post(url, params) {
  return request(url, {
    method: 'POST',
    headers: { ...HEADERS, 'Content-Type': 'application/x-www-form-urlencoded' },
    body: new URLSearchParams(params || {})
  });
}

/** Some verbs answer 200 and say in the body that they refused; both are failures here. */
function must(reply) {
  const failed = (reply.roots || []).filter(r => r.result && r.result.startsWith('failed:'));
  if (failed.length) throw new Error(failed.map(r => baseName(r.root) + ': ' + r.result.slice(8)).join(', '));
  if (reply.ok === false) throw new Error(reply.error || (reply.lines || []).join(' ') || 'syncr refused');
  return reply;
}

const $ = id => document.getElementById(id);

/** Handlers are set as properties, not added as listeners, so that morph can hand a live node its new one. */
const HANDLERS = ['onclick', 'onchange', 'oninput', 'onsubmit', 'onkeydown'];

function el(tag, attrs, ...children) {
  const e = document.createElement(tag);
  for (const [k, v] of Object.entries(attrs || {})) {
    if (k === 'class') e.className = v;
    else if (k.startsWith('on')) e[k] = v;
    else if (v !== null && v !== undefined && v !== false) e.setAttribute(k, v === true ? '' : v);
  }
  for (const c of children.flat(Infinity)) if (c !== '' && c !== null && c !== undefined && c !== false) e.append(c instanceof Node ? c : String(c));
  return e;
}

const ICONS = {
  files: '<path d="M3 6.500A1.500 1.500 0 0 1 4.500 5H9l2 2.500h8.500A1.500 1.500 0 0 1 21 9v8.500a1.500 1.500 0 0 1-1.500 1.500h-15A1.500 1.500 0 0 1 3 17.500z"/>',
  syncs: '<path d="M5 10a7.500 7.500 0 0 1 13-3l2 2M20 4v5h-5M19 14a7.500 7.500 0 0 1-13 3l-2-2M4 20v-5h5"/>',
  needs: '<circle cx="12" cy="12" r="9"/><path d="M12 7.500v5.500M12 16.300v.1"/>',
  devices: '<rect x="4" y="5" width="16" height="11" rx="1.500"/><path d="M2 19h20"/>',
  log: '<path d="M9 6h11M9 12h11M9 18h11M4.500 6v.1M4.500 12v.1M4.500 18v.1"/>',
  settings: '<path d="M4 7h9M17 7h3M4 17h3M11 17h9"/><circle cx="15" cy="7" r="2"/><circle cx="9" cy="17" r="2"/>',
  file: '<path d="M6 3h8l4 4v14H6zM14 3v4h4"/>',
  plus: '<path d="M12 5v14M5 12h14"/>',
  back: '<path d="M4 12a8 8 0 1 0 3-6.200L4 8M4 3v5h5"/>'
};

function icon(name, cls) {
  const t = document.createElement('template');
  t.innerHTML = '<svg viewBox="0 0 24 24" aria-hidden="true"' + (cls ? ' class="' + cls + '"' : '') + '>' + ICONS[name] + '</svg>';
  return t.content.firstChild;
}

const button = (text, onclick, cls = '') => el('button', { type: 'button', class: ('btn ' + cls).trim(), onclick }, text);
const link = (text, onclick) => el('button', { type: 'button', class: 'link', onclick }, text);

let fieldIds = 0;

/** One field: a label tied to its control, then what the control means. */
function field(label, control, help) {
  const input = control.matches('input, select, textarea') ? control : control.querySelector('input');
  if (!input.id) input.id = 'field-' + (++fieldIds);
  return el('div', { class: 'field' }, el('label', { for: input.id }, label), control, help ? el('span', { class: 'small muted' }, help) : '');
}

const input = (name, attrs) => el('input', { name, type: 'text', autocomplete: 'off', ...attrs });

/* In-place update: a refresh builds the new tree and morphs the live one into it, so only what changed is
   touched, and focus, scrolling and selection survive. Elements with data-keep hold something the user is
   filling in and are left alone for as long as their data-key stays the same. */
function morph(live, fresh) {
  if (live.nodeType !== fresh.nodeType || live.nodeName !== fresh.nodeName) {
    live.replaceWith(fresh);
    return fresh;
  }
  if (live.nodeType === Node.TEXT_NODE) {
    if (live.data !== fresh.data) live.data = fresh.data;
    return live;
  }
  if (live.dataset.keep !== undefined && live.dataset.key === fresh.dataset.key) return live;
  for (const a of Array.from(live.attributes)) if (!fresh.hasAttribute(a.name)) live.removeAttribute(a.name);
  for (const a of Array.from(fresh.attributes)) if (live.getAttribute(a.name) !== a.value) live.setAttribute(a.name, a.value);
  for (const h of HANDLERS) live[h] = fresh[h];
  const key = n => n.nodeType === Node.ELEMENT_NODE ? n.dataset.key : undefined;
  let cursor = live.firstChild;
  for (const n of Array.from(fresh.childNodes)) {
    let match = null;
    if (key(n) !== undefined) {
      for (let c = cursor; c; c = c.nextSibling) if (key(c) === key(n)) { match = c; break; }
      if (match && match !== cursor) live.insertBefore(match, cursor);
    } else if (cursor && key(cursor) === undefined) match = cursor;
    if (match) cursor = morph(match, n).nextSibling;
    else live.insertBefore(n, cursor);
  }
  while (cursor) { const next = cursor.nextSibling; cursor.remove(); cursor = next; }
  return live;
}

function say(text, bad) {
  const t = $('toast');
  t.textContent = text;
  t.hidden = false;
  clearTimeout(say.timer);
  say.timer = setTimeout(() => { t.hidden = true; }, bad ? 9000 : 3500);
}

/**
 * The only dialog: a question, the fields it needs, and one verb. run() does the work while the dialog
 * waits; what it throws is shown here, next to what was typed, and text it returns replaces the question.
 */
function ask({ title, body = [], fields = [], ok = 'OK', danger, cancel = 'Cancel', run }) {
  const dialog = $('dialog');
  return new Promise(resolve => {
    const error = el('p', { class: 'error small', role: 'alert', hidden: true });
    const submit = el('button', { class: 'btn ' + (danger ? 'danger' : 'primary') }, ok);
    const no = cancel ? button(cancel, () => done(false)) : '';
    let working = false;
    const done = answer => { dialog.close(); dialog.replaceChildren(); resolve(answer); };
    const form = el('form', { class: 'stack', onsubmit: async ev => {
      ev.preventDefault();
      if (working) return;
      const values = Object.fromEntries(new FormData(form));
      error.hidden = true;
      if ('again' in values && values.again !== values.passphrase) {
        error.textContent = 'The two passphrases are different.';
        error.hidden = false;
        return;
      }
      if (!run) { done(true); return; }
      working = submit.disabled = true;
      if (no) no.disabled = true;
      submit.textContent = 'Working…';
      try {
        const report = await run(values);
        if (report) {
          dialog.replaceChildren(el('div', { class: 'stack' }, el('h1', {}, title), el('div', { class: 'log mono' }, report),
            el('div', { class: 'actions' }, button('Close', () => done(true), 'primary'))));
          dialog.querySelector('button').focus();
        } else done(true);
      } catch (e) {
        error.textContent = e.message;
        error.hidden = false;
      } finally {
        working = submit.disabled = false;
        if (no) no.disabled = false;
        submit.textContent = ok;
      }
    } }, el('h1', {}, title), body, fields, error, el('div', { class: 'actions' }, submit, no));
    dialog.oncancel = ev => { ev.preventDefault(); if (!working) done(false); };
    dialog.replaceChildren(form);
    if (!dialog.open) dialog.showModal();
  });
}

const twice = label => [
  field(label || 'New passphrase', input('passphrase', { type: 'password', required: true })),
  field('Same passphrase again', input('again', { type: 'password', required: true }))
];

/** "1 file", "2 files": a count never reads "1 files". */
function count(n, one, many = one + 's') { return n + ' ' + (n === 1 ? one : many); }

/** The last name of a path, whichever separator this computer uses. */
function baseName(path) { return path.split(/[\\/]/).filter(Boolean).pop() || path; }

function size(n) {
  if (n < 1024) return n + ' B';
  for (const unit of ['KB', 'MB', 'GB']) {
    n /= 1024;
    if (n < 1024 || unit === 'GB') return n.toFixed(1) + ' ' + unit;
  }
}

function when(time) {
  if (!time) return '';
  const d = new Date(time), today = new Date().setHours(0, 0, 0, 0), day = new Date(d).setHours(0, 0, 0, 0);
  const clock = d.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' });
  if (day === today) return 'Today, ' + clock;
  if (Math.round((today - day) / 86400000) === 1) return 'Yesterday, ' + clock;
  return d.toLocaleDateString([], { day: 'numeric', month: 'short', year: 'numeric' });
}

function ago(iso) {
  if (!iso || iso.startsWith('1970')) return 'Not yet';
  const minutes = Math.round((Date.now() - Date.parse(iso)) / 60000);
  return minutes < 1 ? 'Just now' : minutes < 60 ? count(minutes, 'minute') + ' ago' : when(iso);
}
