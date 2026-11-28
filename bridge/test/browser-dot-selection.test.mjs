import { readFileSync } from 'node:fs';
import { JSDOM } from 'jsdom';
import { test } from 'node:test';
import assert from 'node:assert/strict';
const content = readFileSync(new URL('../../browser-receiver/extension/content.js', import.meta.url), 'utf8');
const popup = readFileSync(new URL('../../browser-receiver/extension/popup.js', import.meta.url), 'utf8');
const url = 'https://chatgpt.com/dots/home', namespace = '1'.repeat(32);
const selection = { namespace, profileLabel: 'Fixture’s profile' };
const row = ns => `<article class="message-row" data-message-id="${ns}~${ns}~CalpicoMessage~Sentinel_${'a'.repeat(32)}"><div class="message-body">Private reply<button data-action="reply">Reply</button></div></article>`;
const body = `<main><button data-orbit-profile-trigger="true" aria-label="Open Fixture’s profile"></button>${row(namespace)}<div class="ProseMirror" contenteditable="true" aria-label="Message"></div></main>`;
const flush = () => new Promise(resolve => setImmediate(resolve));
async function observe(saved, href=url) {
  const dom = new JSDOM(body, { url:href, runScripts: 'outside-only' }), seen = [];
  let changed;
  dom.window.chrome = {
    runtime: { id: 'fixture', sendMessage: value => { seen.push(JSON.parse(JSON.stringify(value))); return Promise.resolve(); } },
    storage: { local: { get: async () => ({ dotSelection: saved }) }, onChanged: { addListener: fn => { changed = fn; }, removeListener() {} } },
  };
  Object.defineProperty(dom.window.HTMLElement.prototype, 'innerText', { get() { return this.textContent; } });
  dom.window.eval(content); await flush();
  return { dom, seen, change: value => changed({ dotSelection: { newValue: value } }, 'local') };
}
test('unset, malformed and foreign Dot selections expose no history or input', async () => {
  for (const saved of [undefined, { namespace: 'invalid', profileLabel: selection.profileLabel }, { ...selection, namespace: '2'.repeat(32) }]) {
    const f = await observe(saved);
    try { assert.equal(f.seen.at(-1).blocked, true); assert.equal(f.seen.at(-1).inputReady, false); assert.deepEqual(f.seen.at(-1).turns, []); assert.equal(f.seen.at(-1).nativeVoice, false); }
    finally { f.dom.window.close(); }
  }
});
test('explicit matching selection enables history and removing it fails closed', async () => {
  const f = await observe(selection);
  try {
    assert.equal(f.seen.at(-1).blocked, false); assert.equal(f.seen.at(-1).turns.length, 1);
    f.change(undefined); await flush();
    assert.equal(f.seen.at(-1).blocked, true); assert.deepEqual(f.seen.at(-1).turns, []);
    assert.equal(f.seen.at(-1).identity, undefined);
  } finally { f.dom.window.close(); }
});
async function choose(pageBody = body, href = url) {
  const page = new JSDOM(pageBody, { url: href, runScripts: 'outside-only' });
  const dom = new JSDOM('<button id="connect"></button><button id="disconnect"></button><p id="status"></p>', { runScripts: 'outside-only' });
  const writes = []; let saved;
  dom.window.chrome = {
    tabs: { query: async () => [{ id: 1, url: href }] },
    scripting: { executeScript: async ({ func }) => [{ result: page.window.eval(`(${func.toString()})()`) }] },
    storage: { local: { get: async () => ({ dotSelection: saved }), set: async value => { saved = value.dotSelection; writes.push(value); }, remove: async () => { saved = undefined; } } },
  };
  dom.window.eval(popup); await flush();
  assert.equal(writes.length, 0, 'opening the popup must never select an account');
  dom.window.document.getElementById('connect').click(); await flush();
  return { dom, page, writes, saved: () => saved };
}
test('user selection stores only the current verified Dot locally', async () => {
  const f = await choose();
  try {
    assert.equal(f.writes.length, 1); assert.deepEqual(JSON.parse(JSON.stringify(f.saved())), selection);
    assert.equal(f.dom.window.document.getElementById('connect').hidden, true);
    assert.equal(f.dom.window.document.body.textContent.includes(namespace), false);
    f.dom.window.document.getElementById('disconnect').click(); await flush(); assert.equal(f.saved(), undefined);
  } finally { f.dom.window.close(); f.page.window.close(); }
});
test('selection refuses an active call, mixed accounts and another page without changing configuration', async () => {
  for (const [html, href] of [[body + '<button aria-label="Hang up"></button>', url], [body.replace('</main>', row('2'.repeat(32)) + '</main>'), url], [body, 'https://chatgpt.com/local/00000000-0000-4000-8000-000000000001']]) {
    const f = await choose(html, href);
    try { assert.equal(f.writes.length, 0); }
    finally { f.dom.window.close(); f.page.window.close(); }
  }
});

test('disconnect/reconnect accepts the generic toolbar plus one named Dot profile', async () => {
  const f = await choose(body.replace('<main>', '<main><button data-orbit-profile-trigger="true" aria-label="Toggle profile"></button>'));
  try {
    assert.equal(f.writes.length, 1);
    f.dom.window.document.getElementById('disconnect').click(); await flush();
    assert.equal(f.saved(), undefined);
    assert.equal(f.dom.window.document.getElementById('connect').hidden, false);
    f.dom.window.document.getElementById('connect').click(); await flush();
    assert.equal(f.writes.length, 2);
    assert.deepEqual(JSON.parse(JSON.stringify(f.saved())), selection);
  } finally { f.dom.window.close(); f.page.window.close(); }
});
test('generic toolbar does not authorize missing or ambiguous named profiles', async () => {
  for (const html of [body.replace('Open Fixture’s profile', 'Toggle profile'), body.replace('</main>', '<button data-orbit-profile-trigger="true" aria-label="Open Foreign’s profile"></button></main>')]) {
    const f = await choose(html);
    try { assert.equal(f.writes.length, 0); }
    finally { f.dom.window.close(); f.page.window.close(); }
  }
});

const direct='https://chatgpt.com/dots/00000000-0000-4000-8000-000000000001~'+'2'.repeat(32);
test('direct Dot route uses stored row/profile identity, never URL identifiers',async()=>{
 for(const saved of [selection,{...selection,namespace:'2'.repeat(32)}]){
  const f=await observe(saved,direct);
  try{assert.equal(f.seen.at(-1).blocked,saved.namespace!==namespace);assert.equal(f.seen.at(-1).url,direct);}
  finally{f.dom.window.close();}
 }
 const f=await choose(body,direct);try{assert.deepEqual(JSON.parse(JSON.stringify(f.saved())),selection);}finally{f.dom.window.close();f.page.window.close();}
});
test('direct route rejects query strings, suffixes and malformed IDs before history access',async()=>{
 for(const href of [direct+'?x=1',direct+'/extra',direct.replace('/dots/','/dots/other/')]){
  const f=await observe(selection,href);try{assert.equal(f.seen.length,0);}finally{f.dom.window.close();}
 }
});

// ---- popup status: which Dot is selected, and is this tab that Dot? ----
async function openPopup(saved, pageBody = body, href = url) {
  const page = new JSDOM(pageBody, { url: href, runScripts: 'outside-only' });
  const dom = new JSDOM('<button id="connect"></button><button id="disconnect"></button><p id="status"></p>', { runScripts: 'outside-only' });
  dom.window.chrome = {
    tabs: { query: async () => [{ id: 1, url: href }] },
    scripting: { executeScript: async ({ func }) => [{ result: page.window.eval(`(${func.toString()})()`) }] },
    storage: { local: { get: async () => ({ dotSelection: saved }), set: async () => { throw new Error('opening the popup must not write'); }, remove: async () => { throw new Error('opening the popup must not write'); } } },
  };
  dom.window.eval(popup); await flush(); await flush();
  const text = dom.window.document.getElementById('status').textContent;
  const sameDot = saved?.namespace === namespace && pageBody === body && href === url;
  assert.equal(dom.window.document.getElementById('connect').hidden, sameDot, 'Connect is hidden only for the already selected Dot');
  dom.window.close(); page.window.close();
  return text;
}
const otherBody = body.replaceAll('1'.repeat(32), '2'.repeat(32)).replace('Open Fixture’s profile', 'Open Other’s profile');
test('popup names the selected Dot and confirms the open tab is that Dot', async () => {
  const text = await openPopup(selection);
  assert.match(text, /Selected: Fixture’s profile\./); assert.match(text, /This tab is that Dot ✓/);
  assert.equal(text.includes(namespace), false);
});
test('popup says when the open tab is a different Dot, naming both, without any identifier', async () => {
  const text = await openPopup(selection, otherBody);
  assert.match(text, /Selected: Fixture’s profile\./); assert.match(text, /different Dot \(Other’s profile\)/);
  assert.match(text, /Connect this Dot/);
  for (const ns of [namespace, '2'.repeat(32)]) assert.equal(text.includes(ns), false);
});
test('popup handles a non-Dot tab, an unreadable Dot page and no selection', async () => {
  assert.match(await openPopup(selection, body, 'https://example.com/'), /Selected: Fixture’s profile\.\nThis tab isn't a Dot page\./);
  assert.match(await openPopup(selection, '<main></main>'), /can't tell which Dot/);
  const none = await openPopup(undefined);
  assert.match(none, /No Dot selected\. Dot access is disabled\./); assert.match(none, /press “Connect this Dot”/);
  assert.equal((await openPopup(undefined, body, 'https://example.com/')).includes('press'), false);
});
test('Dot content script waits for dotSelection to load before sending its first observation', async () => {
  const dom = new JSDOM(body, { url, runScripts: 'outside-only' });
  const seen = []; let resolveStorage;
  dom.window.chrome = {
    runtime: { id: 'fixture', sendMessage: value => { seen.push(JSON.parse(JSON.stringify(value))); return Promise.resolve(); } },
    storage: { local: { get: () => new Promise(resolve => { resolveStorage = resolve; }) }, onChanged: { addListener() {}, removeListener() {} } },
  };
  Object.defineProperty(dom.window.HTMLElement.prototype, 'innerText', { get() { return this.textContent; } });
  dom.window.eval(content); await flush();
  assert.equal(seen.length, 0, 'must not emit Missing Dot identity before storage resolves');
  resolveStorage({ dotSelection: selection }); await flush(); await flush();
  assert.equal(seen.length, 1); assert.equal(seen[0].identity, namespace); assert.equal(seen[0].blocked, false);
  dom.window.close();
});
test('popup renders live connection status and wires Open / Reconnect Dot without writing storage', async () => {
  const page = new JSDOM(body, { url, runScripts: 'outside-only' });
  const dom = new JSDOM('<button id="connect"></button><button id="disconnect"></button><button id="open-dot"></button><p id="status"></p><p id="live-status"></p>', { runScripts: 'outside-only' });
  const messages = [];
  dom.window.chrome = {
    tabs: { query: async () => [{ id: 1, url }] },
    scripting: { executeScript: async ({ func }) => [{ result: page.window.eval(`(${func.toString()})()`) }] },
    runtime: { sendMessage: async msg => { messages.push(msg); return msg.kind === 'popup-status' ? { nativeConnected: true, hostStatus: 'ready', dotLinked: true, dotOpen: true, dotTextReady: true, dotVoiceReady: true, dotBlocked: false, vpn: 'on' } : { action: 'focused' }; } },
    storage: { local: { get: async () => ({ dotSelection: selection }), set: async () => { throw new Error('must not write'); }, remove: async () => { throw new Error('must not write'); } } },
  };
  dom.window.eval(popup); await flush(); await flush();
  assert.match(dom.window.document.getElementById('live-status').textContent, /ready for Watch voice calls/);
  dom.window.document.getElementById('open-dot').click(); await flush(); await flush();
  assert.ok(messages.some(m => m.kind === 'popup-open-dot'));
  assert.match(dom.window.document.getElementById('live-status').textContent, /Brought your Dot tab to the front/);
  dom.window.close(); page.window.close();
});
test('popup renders stale voice handler refresh banner and copies privacy-safe status without storage writes', async () => {
  const page = new JSDOM(body, { url, runScripts: 'outside-only' });
  const dom = new JSDOM('<button id="connect"></button><button id="disconnect"></button><button id="open-dot"></button><p id="status"></p><p id="live-status"></p><div id="refresh-banner" hidden><p id="refresh-text"></p><button id="refresh-dot"></button></div><button id="copy-status"></button><p id="copy-feedback"></p>', { runScripts: 'outside-only' });
  const messages = []; let copied = '';
  Object.defineProperty(dom.window.navigator, 'clipboard', { value: { writeText: async text => { copied = text; } }, configurable: true });
  dom.window.chrome = {
    runtime: {
      getManifest: () => ({ version: '0.3.90' }),
      sendMessage: async msg => {
        messages.push(msg);
        if (msg.kind === 'popup-status') return { nativeConnected: true, hostStatus: 'ready', dotLinked: true, dotOpen: true, dotTextReady: true, dotVoiceReady: true, dotBlocked: false, vpn: 'on', extensionVersion: '0.3.90', voiceHookVersion: '0.3.89', needsTabRefresh: true, recentVoiceDrops: [{ at: 100, code: 'abandoned-after-create-no-answer', elapsedMs: 3600, allocationMode: 'instant' }] };
        if (msg.kind === 'popup-refresh-dot') return { action: 'refreshed' };
        return { action: 'focused' };
      },
    },
    tabs: { query: async () => [{ id: 1, url }] },
    scripting: { executeScript: async ({ func }) => [{ result: page.window.eval(`(${func.toString()})()`) }] },
    storage: { local: { get: async () => ({ dotSelection: selection }), set: async () => { throw new Error('must not write'); }, remove: async () => { throw new Error('must not write'); } } },
  };
  dom.window.eval(popup); await flush(); await flush();
  assert.equal(dom.window.document.getElementById('refresh-banner').hidden, false);
  dom.window.document.getElementById('refresh-dot').click(); await flush(); await flush();
  assert.ok(messages.some(m => m.kind === 'popup-refresh-dot'));
  dom.window.document.getElementById('copy-status').click(); await flush(); await flush();
  assert.match(copied, /Agentic Wear Receiver: 0\.3\.90/);
  assert.match(copied, /abandoned-after-create-no-answer:instant@3600ms/);
  assert.equal(copied.includes(namespace), false);
  assert.equal(copied.includes(selection.profileLabel), false);
  dom.window.close(); page.window.close();
});
test('popup safe auto-refresh toggle defaults ON without storage write on open, persists user toggles, and offers a refresh with VPN off', async () => {
  const page = new JSDOM(body, { url, runScripts: 'outside-only' });
  const dom = new JSDOM('<button id="connect"></button><button id="disconnect"></button><button id="open-dot"></button><p id="status"></p><p id="live-status"></p><div id="refresh-banner" hidden><p id="refresh-text"></p><button id="refresh-dot"></button></div><input id="auto-refresh-toggle" type="checkbox"><small id="auto-refresh-hint"></small><button id="copy-status"></button><p id="copy-feedback"></p>', { runScripts: 'outside-only' });
  const writes = []; let copied = ''; const saved = { dotSelection: selection };
  Object.defineProperty(dom.window.navigator, 'clipboard', { value: { writeText: async text => { copied = text; } }, configurable: true });
  dom.window.chrome = {
    runtime: {
      getManifest: () => ({ version: '0.3.91' }),
      sendMessage: async msg => {
        if (msg.kind === 'popup-status') return { nativeConnected: true, hostStatus: 'ready', dotLinked: true, dotOpen: true, dotTextReady: true, dotVoiceReady: true, dotBlocked: false, vpn: 'off', extensionVersion: '0.3.91', voiceHookVersion: '0.3.90', needsTabRefresh: true, autoRefreshOnUpdate: saved.autoRefreshDotOnUpdate !== false, recentVoiceDrops: [] };
        if (msg.kind === 'popup-refresh-dot') return { action: 'refreshed' };
        return { action: 'focused' };
      },
    },
    tabs: { query: async () => [{ id: 1, url }] },
    scripting: { executeScript: async ({ func }) => [{ result: page.window.eval(`(${func.toString()})()`) }] },
    storage: { local: { get: async () => ({ ...saved }), set: async val => { writes.push(val); Object.assign(saved, val); }, remove: async () => { throw new Error('must not remove'); } } },
  };
  dom.window.eval(popup); await flush(); await flush();
  const toggle = dom.window.document.getElementById('auto-refresh-toggle');
  const hint = dom.window.document.getElementById('auto-refresh-hint');
  assert.equal(writes.length, 0, 'opening popup must not write storage');
  assert.equal(toggle.checked, true);
  assert.match(hint.textContent, /chatgpt\.com\/dots\//);
  assert.match(dom.window.document.getElementById('refresh-text').textContent, /older voice handler/);
  toggle.checked = false;
  toggle.dispatchEvent(new dom.window.Event('change'));
  await flush(); await flush();
  assert.deepEqual(JSON.parse(JSON.stringify(writes)), [{ autoRefreshDotOnUpdate: false }]);
  assert.match(hint.textContent, /Manual refresh required/);
  dom.window.document.getElementById('refresh-dot').click(); await flush(); await flush();
  assert.match(dom.window.document.getElementById('refresh-text').textContent, /Refreshing your Dot tab/);
  dom.window.document.getElementById('copy-status').click(); await flush(); await flush();
  assert.match(copied, /Auto-refresh on updates: manual/);
  assert.equal(copied.includes(namespace), false);
  toggle.checked = true;
  toggle.dispatchEvent(new dom.window.Event('change'));
  await flush(); await flush();
  assert.deepEqual(JSON.parse(JSON.stringify(writes.at(-1))), { autoRefreshDotOnUpdate: true });
  dom.window.close(); page.window.close();
});
test('popup follows Dot page readiness across Chrome proxy changes', async () => {
  const page = new JSDOM(body, { url, runScripts: 'outside-only' });
  const dom = new JSDOM('<button id="connect"></button><button id="disconnect"></button><button id="open-dot"></button><p id="status"></p><p id="live-status"></p>', { runScripts: 'outside-only' });
  let vpn = 'off', dotBlocked = false;
  const proxyListeners = [];
  dom.window.chrome = {
    tabs: { query: async () => [{ id: 1, url }] },
    scripting: { executeScript: async ({ func }) => [{ result: page.window.eval(`(${func.toString()})()`) }] },
    proxy: { settings: { onChange: { addListener: fn => proxyListeners.push(fn) } } },
    runtime: {
      sendMessage: async msg => msg.kind === 'popup-status'
        ? { nativeConnected: true, hostStatus: 'ready', dotLinked: true, dotOpen: true, dotTextReady: true, dotVoiceReady: true, dotBlocked, vpn }
        : { action: 'focused' },
    },
    storage: { local: { get: async () => ({ dotSelection: selection }), set: async () => { throw new Error('must not write'); }, remove: async () => { throw new Error('must not write'); } } },
  };
  dom.window.eval(popup); await flush(); await flush();
  const live = dom.window.document.getElementById('live-status');
  assert.equal(live.dataset.tone, 'ok');
  assert.match(live.textContent, /ready for Watch voice calls/);
  vpn = 'on';
  for (const fn of proxyListeners) fn();
  await flush(); await flush();
  assert.equal(live.dataset.tone, 'ok');
  assert.match(live.textContent, /ready for Watch voice calls/);
  vpn = 'off'; dotBlocked = true;
  for (const fn of proxyListeners) fn();
  await flush(); await flush();
  assert.equal(live.dataset.tone, 'warn');
  assert.match(live.textContent, /still loading or unavailable/);
  dom.window.close(); page.window.close();
});
test('popup warns on connecting hostStatus and includes privacy-safe proxySummary in safe status', async () => {
  const page = new JSDOM(body, { url, runScripts: 'outside-only' });
  const dom = new JSDOM('<button id="connect"></button><button id="disconnect"></button><button id="open-dot"></button><p id="status"></p><p id="live-status"></p><button id="copy-status"></button><p id="copy-feedback"></p>', { runScripts: 'outside-only' });
  let copied = '';
  Object.defineProperty(dom.window.navigator, 'clipboard', { value: { writeText: async text => { copied = text; } }, configurable: true });
  dom.window.chrome = {
    tabs: { query: async () => [{ id: 1, url }] },
    scripting: { executeScript: async ({ func }) => [{ result: page.window.eval(`(${func.toString()})()`) }] },
    runtime: {
      getManifest: () => ({ version: '0.3.93' }),
      sendMessage: async msg => msg.kind === 'popup-status'
        ? { nativeConnected: true, hostStatus: 'connecting', dotLinked: true, dotOpen: true, dotTextReady: true, dotVoiceReady: true, dotBlocked: false, vpn: 'unknown', proxySummary: 'controllable_by_this_extension/system' }
        : { action: 'focused' },
    },
    storage: { local: { get: async () => ({ dotSelection: selection }), set: async () => { throw new Error('must not write'); }, remove: async () => { throw new Error('must not write'); } } },
  };
  dom.window.eval(popup); await flush(); await flush();
  const live = dom.window.document.getElementById('live-status');
  assert.equal(live.dataset.tone, 'warn');
  assert.match(live.textContent, /Connecting to the Mac helper/);
  dom.window.document.getElementById('copy-status').click(); await flush(); await flush();
  assert.match(copied, /VPN in Chrome: unknown \(controllable_by_this_extension\/system\)/);
  assert.equal(copied.includes(namespace), false);
  dom.window.close(); page.window.close();
});

test('popup Leave Feedback panel validates input, opens a text draft on GitHub without uploading or clearing the note', async () => {
  const page = new JSDOM(body, { url, runScripts: 'outside-only' });
  const dom = new JSDOM(`
    <button id="connect"></button><button id="disconnect"></button><button id="open-dot"></button>
    <p id="status"></p><p id="live-status"></p>
    <button id="copy-status"></button><p id="copy-feedback"></p>
    <button id="toggle-feedback"></button><button id="open-github-issues"></button>
    <section id="feedback-panel" hidden>
      <textarea id="feedback-note"></textarea>
      <input id="feedback-include-status" type="checkbox" checked>
      <input id="feedback-file" type="file">
      <button id="review-feedback"></button>
      <button id="cancel-feedback"></button>
      <p id="feedback-status"></p>
    </section>
  `, { runScripts: 'outside-only' });
  const createdTabs = [];
  const fetchCalls = [];
  dom.window.fetch = async (target, init) => {
    fetchCalls.push({ target, init });
    return {
      ok: true,
      status: 201,
      json: async () => ({ ok: true, issueNumber: 123, issueUrl: 'https://github.com/Bughunter-Geek/agentic-wear/issues/123' }),
    };
  };
  dom.window.chrome = {
    runtime: {
      getManifest: () => ({ version: '0.3.98' }),
      sendMessage: async msg => msg.kind === 'popup-status'
        ? { nativeConnected: true, hostStatus: 'ready', dotLinked: true, dotOpen: true, dotTextReady: true, dotVoiceReady: true, dotBlocked: false, vpn: 'on', extensionVersion: '0.3.98', voiceHookVersion: '0.3.98' }
        : { action: 'focused' },
    },
    tabs: { query: async () => [{ id: 1, url }], create: async opts => { createdTabs.push(opts.url); } },
    scripting: { executeScript: async ({ func }) => [{ result: page.window.eval(`(${func.toString()})()`) }] },
    storage: { local: { get: async () => ({ dotSelection: selection }), set: async () => { throw new Error('must not write'); }, remove: async () => { throw new Error('must not write'); } } },
  };
  dom.window.eval(popup); await flush(); await flush();
  const panel = dom.window.document.getElementById('feedback-panel');
  const noteEl = dom.window.document.getElementById('feedback-note');
  const statusEl = dom.window.document.getElementById('feedback-status');
  dom.window.document.getElementById('toggle-feedback').click();
  assert.equal(panel.hidden, false);
  dom.window.document.getElementById('review-feedback').click(); await flush();
  assert.equal(statusEl.dataset.tone, 'warn');

  dom.window.document.getElementById('feedback-include-status').checked = false;
  noteEl.value = 'The agent answered on the Mac but my Watch still shows sending.';
  dom.window.document.getElementById('review-feedback').click(); await flush(); await flush();
  const draft = new URL(createdTabs[0]);
  assert.equal(draft.origin + draft.pathname, 'https://github.com/Bughunter-Geek/agentic-wear/issues/new');
  assert.match(draft.searchParams.get('title'), /2.0 Beta 1/);
  assert.equal(draft.searchParams.get('body'), noteEl.value);
  assert.equal(fetchCalls.length, 0);
  dom.window.document.getElementById('feedback-include-status').checked = true;
  dom.window.document.getElementById('review-feedback').click(); await flush(); await flush();
  assert.match(new URL(createdTabs[1]).searchParams.get('body'), /Diagnostics/);
  assert.equal(createdTabs[1].includes(namespace), false);
  assert.equal(fetchCalls.length, 0);
  dom.window.close(); page.window.close();
});

test('popup Leave Feedback panel validates input, opens GitHub fallback when unconfigured, and posts FormData without secrets when configured', async () => {
  const page = new JSDOM(body, { url, runScripts: 'outside-only' });
  const dom = new JSDOM(`
    <button id="connect"></button><button id="disconnect"></button><button id="open-dot"></button>
    <p id="status"></p><p id="live-status"></p>
    <button id="copy-status"></button><p id="copy-feedback"></p>
    <button id="toggle-feedback"></button><button id="open-github-issues"></button>
    <section id="feedback-panel" hidden>
      <textarea id="feedback-note"></textarea>
      <input id="feedback-include-status" type="checkbox" checked>
      <input id="feedback-file" type="file">
      <button id="submit-feedback"></button>
      <button id="cancel-feedback"></button>
      <p id="feedback-status"></p>
    </section>
  `, { runScripts: 'outside-only' });
  const createdTabs = [];
  const fetchCalls = [];
  dom.window.fetch = async (target, init) => {
    fetchCalls.push({ target, init });
    return {
      ok: true,
      status: 201,
      json: async () => ({ ok: true, issueNumber: 123, issueUrl: 'https://github.com/Bughunter-Geek/agentic-wear/issues/123' }),
    };
  };
  dom.window.chrome = {
    runtime: {
      getManifest: () => ({ version: '0.3.98' }),
      sendMessage: async msg => msg.kind === 'popup-status'
        ? { nativeConnected: true, hostStatus: 'ready', dotLinked: true, dotOpen: true, dotTextReady: true, dotVoiceReady: true, dotBlocked: false, vpn: 'on', extensionVersion: '0.3.98', voiceHookVersion: '0.3.98' }
        : { action: 'focused' },
    },
    tabs: { query: async () => [{ id: 1, url }], create: async opts => { createdTabs.push(opts.url); } },
    scripting: { executeScript: async ({ func }) => [{ result: page.window.eval(`(${func.toString()})()`) }] },
    storage: { local: { get: async () => ({ dotSelection: selection }), set: async () => { throw new Error('must not write'); }, remove: async () => { throw new Error('must not write'); } } },
  };
  dom.window.eval(popup); await flush(); await flush();
  const panel = dom.window.document.getElementById('feedback-panel');
  const noteEl = dom.window.document.getElementById('feedback-note');
  const statusEl = dom.window.document.getElementById('feedback-status');
  dom.window.document.getElementById('toggle-feedback').click();
  assert.equal(panel.hidden, false);
  dom.window.document.getElementById('submit-feedback').click(); await flush();
  assert.equal(statusEl.dataset.tone, 'warn');

  noteEl.value = 'Posted to default configured feedback endpoint';
  dom.window.document.getElementById('submit-feedback').click(); await flush(); await flush();
  assert.equal(fetchCalls.length, 1);
  assert.equal(fetchCalls[0].target, 'https://agentic-wear-feedback.cleanuxlabs.workers.dev/v1/feedback');
  const defaultPayload = JSON.parse(fetchCalls[0].init.body.get('payload'));
  assert.equal(defaultPayload.source, 'chrome');
  assert.equal(defaultPayload.metadata.extensionVersion, '0.3.98');
  assert.equal(JSON.stringify(defaultPayload).includes(namespace), false);
  assert.match(statusEl.textContent, /#123/);

  dom.window.__AGENTIC_WEAR_FEEDBACK_URL = '';
  noteEl.value = 'Voice connect button clipped on Chrome popup';
  dom.window.document.getElementById('submit-feedback').click(); await flush(); await flush();
  assert.equal(createdTabs.length, 1);
  assert.match(createdTabs[0], /^https:\/\/github\.com\/Bughunter-Geek\/agentic-wear\/issues\/new/);
  assert.equal(createdTabs[0].includes(namespace), false);

  dom.window.__AGENTIC_WEAR_FEEDBACK_URL = 'https://feedback.example.workers.dev/';
  noteEl.value = 'Posted directly to feedback endpoint';
  dom.window.document.getElementById('submit-feedback').click(); await flush(); await flush();
  assert.equal(fetchCalls.length, 2);
  assert.equal(fetchCalls[1].target, 'https://feedback.example.workers.dev/v1/feedback');
  const parsedPayload = JSON.parse(fetchCalls[1].init.body.get('payload'));
  assert.equal(parsedPayload.source, 'chrome');
  assert.equal(parsedPayload.metadata.extensionVersion, '0.3.98');
  assert.equal(JSON.stringify(parsedPayload).includes(namespace), false);
  const fileInput = dom.window.document.getElementById('feedback-file');
  Object.defineProperty(fileInput, 'files', { value: [new dom.window.File(['png'], 'screen.png', { type: 'image/png' })] });
  const sentBefore = fetchCalls.length;
  dom.window.fetch = async (target) => { fetchCalls.push({ target }); return { ok: false }; };
  dom.window.document.getElementById('submit-feedback').click(); await flush(); await flush();
  assert.equal(fetchCalls.length, sentBefore + 1);
  assert.match(fetchCalls.at(-1).target, /\/v1\/media-status$/);
  assert.match(statusEl.textContent, /attachments are unavailable/);
  assert.equal(fileInput.files.length, 1);
  dom.window.close(); page.window.close();
});
