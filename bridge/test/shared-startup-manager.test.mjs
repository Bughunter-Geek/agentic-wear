import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtemp, chmod, rm, symlink, readFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { EventEmitter } from 'node:events';
import { spawn } from 'node:child_process';
import { WebSocketServer, default as WebSocket } from 'ws';
import { createServer } from 'node:http';
import { connectHealth, ensureDesktopEnvironment, mayStartServer, prepareAlias, serverArguments,
  supervise, validateConfig, writeStatus } from '../scripts/shared-startup-manager.mjs';

async function fixture(t) {
  const root = await mkdtemp(join(tmpdir(), 'aw-startup-test-')); await chmod(root, 0o700);
  t.after(() => rm(root, { recursive: true, force: true }));
  return { version: 1, uid: process.getuid(), alias: join(root, 'alias/server.sock'), socket: join(root, 'server.sock'),
    cli: '/fixture/codex', node: '/fixture/node', wsModule: '/fixture/ws.js', app: '/Applications/ChatGPT.app', statusPath: join(root, 'status.json') };
}
const absent = () => Object.assign(Error('Socket absent'), { code: 'ENOENT' });
function child() { const c = new EventEmitter(); return Object.assign(c, { pid: 42, exitCode: null, signalCode: null, kills: 0,
  kill() { c.kills++; c.signalCode = 'SIGTERM'; } }); }

test('recreates the lost temporary alias directory without a recorded PID', async t => {
  const c = await fixture(t); await prepareAlias(c); await symlink(c.socket, c.alias); await prepareAlias(c);
  await rm(join(c.alias, '..'), { recursive: true }); await prepareAlias(c);
  assert.equal(validateConfig(c), c);
  assert.deepEqual(serverArguments(c), ['app-server', '--listen', `unix://${c.alias}`, '-c', 'features.code_mode_host=true',
    '-c', 'plugins.codex-app-tools@openai-bundled.mcp_servers.codex_app.enabled=true', '-c', 'plugins.code-review@openai-bundled.mcp_servers.code-review.enabled=true']);
});
test('rejects substituted aliases and writable endpoint directories', async t => {
  const c = await fixture(t); await prepareAlias(c); await symlink('/other/socket', c.alias);
  await assert.rejects(prepareAlias(c), /approved endpoint/); await rm(c.alias); await chmod(join(c.alias, '..'), 0o777);
  await assert.rejects(prepareAlias(c), /Unsafe/);
});
test('only definite absence/refusal can start a replacement; timeouts never kill a server', () => {
  for (const code of ['ENOENT', 'ECONNREFUSED']) assert.equal(mayStartServer({ code }, false), true);
  for (const code of ['EPERM', 'EACCES', 'ETIMEDOUT', 'EIO']) assert.equal(mayStartServer({ code }, false), false);
  assert.equal(mayStartServer(absent(), true), false);
});
test('sets only the existing desktop transport selector and refuses conflicting overrides', async t => {
  const c = await fixture(t), calls = [];
  const run = async (cmd, args) => { calls.push([cmd, args]); return { stdout: '' }; };
  await ensureDesktopEnvironment(c, run);
  assert.deepEqual(calls.at(-1), ['/bin/launchctl', ['setenv', 'CODEX_APP_SERVER_WS_URL', `ws+unix://localhost${c.socket}:/rpc`]]);
  for (const conflict of ['other-url', 'force-cli']) {
    await assert.rejects(ensureDesktopEnvironment(c, async (_, args) => ({ stdout:
      args[1] === 'CODEX_APP_SERVER_WS_URL' ? (conflict === 'other-url' ? 'different' : '') : '1' })), /override/);
  }
});
test('adopts an existing server and never starts or stops it on manager shutdown', async t => {
  const c = await fixture(t), ac = new AbortController(); let starts = 0;
  await supervise(c, { signal: ac.signal, probe: async () => ({ identity: 'fixture', closed: Promise.resolve(), close() {} }),
    start() { starts++; return child(); }, publish: async s => { assert.equal(s.server, 'adopted'); ac.abort(); }, delay: async () => {} });
  assert.equal(starts, 0);
});
test('restarts only its exited child and reports a new ready incarnation', async t => {
  const c = await fixture(t), ac = new AbortController(), children = [], states = []; let probes = 0;
  await supervise(c, { signal: ac.signal, probe: async () => {
    probes++; if (probes === 1 || probes === 3) throw absent();
    return { identity: `incarnation-${probes}`, closed: Promise.resolve(), close() {} };
  }, start() { const v = child(); children.push(v); return v; }, publish: async s => {
    states.push(s); if (s.phase === 'ready' && children.length === 1) children[0].exitCode = 1;
    if (s.phase === 'ready' && children.length === 2) ac.abort();
  }, delay: async () => {} });
  assert.equal(children.length, 2); assert.equal(children[0].kills, 0); assert.equal(children[1].kills, 1);
  assert.deepEqual(states.filter(s => s.phase === 'ready').map(s => s.socketIdentity), ['incarnation-2', 'incarnation-4']);
});
test('does not create duplicates while a child is starting and retries failed spawn', async t => {
  for (const spawnFailed of [false, true]) {
    const c = await fixture(t), ac = new AbortController(); let starts = 0, rounds = 0;
    await supervise(c, { signal: ac.signal, probe: async () => { throw absent(); },
      start() { starts++; const v = child(); if (spawnFailed) v.pid = undefined; return v; },
      publish: async () => { if (++rounds === 2) ac.abort(); }, delay: async () => {} });
    assert.equal(starts, spawnFailed ? 2 : 1);
  }
});
test('bounded health check uses WebSocket ping only and reconnects to a replaced fixture socket', async t => {
  const c = await fixture(t); const messages = [];
  async function listen() {
    const server = createServer(), wss = new WebSocketServer({ server });
    wss.on('connection', ws => ws.on('message', x => messages.push(x.toString())));
    await new Promise(resolve => server.listen(c.socket, resolve)); await chmod(c.socket, 0o600);
    return async () => { for (const ws of wss.clients) ws.terminate(); await new Promise(resolve => wss.close(resolve)); await new Promise(resolve => server.close(resolve)); };
  }
  let close = await listen(); const first = await connectHealth(c, WebSocket, 500); await close(); await first.closed;
  close = await listen(); const second = await connectHealth(c, WebSocket, 500);
  assert.notEqual(first.identity, second.identity); second.close(); await second.closed; await close(); assert.deepEqual(messages, []);
});
test('records health without credentials or grants', async t => {
  const c = await fixture(t); await writeStatus(c, { phase: 'ready', server: 'adopted' });
  const s = JSON.parse(await readFile(c.statusPath, 'utf8')); assert.equal(s.phase, 'ready'); assert.equal(s.server, 'adopted');
});
test('recovers a real terminated fixture child without a PID file or permission RPC', async t => {
  const c = await fixture(t), ac = new AbortController(), children = [], ready = [];
  const timer = setTimeout(() => ac.abort(), 5000);
  t.after(() => { clearTimeout(timer); for (const p of children) if (p.exitCode === null && p.signalCode === null) p.kill('SIGTERM'); });
  const script = `import {createServer} from 'node:http'; import {chmodSync,unlinkSync} from 'node:fs';
    import {WebSocketServer} from ${JSON.stringify(import.meta.resolve('ws'))};
    const s=createServer(); const w=new WebSocketServer({server:s});
    w.on('connection', p => p.on('message', () => process.exit(99)));
    try { unlinkSync(process.argv[1]); } catch(e) { if(e.code!=='ENOENT') throw e; }
    s.listen(process.argv[1],()=>chmodSync(process.argv[1],0o600));`;
  await supervise(c, { signal: ac.signal, probe: () => connectHealth(c, WebSocket, 500),
    start: () => { const p = spawn(process.execPath, ['--input-type=module', '-e', script, c.socket], { stdio: 'ignore' }); children.push(p); return p; },
    publish: async s => { if (s.phase !== 'ready') return; ready.push(s); if (ready.length === 1) children[0].kill('SIGTERM'); else ac.abort(); },
    delay: () => new Promise(resolve => setTimeout(resolve, 15)) });
  clearTimeout(timer);
  assert.equal(ready.length, 2); assert.equal(children.length, 2); assert.notEqual(children[0].pid, children[1].pid);
  assert.notEqual(ready[0].socketIdentity, ready[1].socketIdentity);
});
