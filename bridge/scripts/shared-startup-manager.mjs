// Keeps the already-approved shared App Server available. Never answers a tool
// request, migrates a turn, changes credentials, or stops an adopted server.
import { spawn, execFile } from 'node:child_process';
import { promisify } from 'node:util';
import { lstat, mkdir, readFile, readlink, writeFile, rename } from 'node:fs/promises';
import { dirname, isAbsolute } from 'node:path';
import { pathToFileURL } from 'node:url';
import { createHash } from 'node:crypto';

const exec = promisify(execFile);
export const OVERRIDES = ['features.code_mode_host=true',
  'plugins.codex-app-tools@openai-bundled.mcp_servers.codex_app.enabled=true',
  'plugins.code-review@openai-bundled.mcp_servers.code-review.enabled=true'];
export function serverArguments(config) {
  return ['app-server', '--listen', `unix://${config.alias}`, ...OVERRIDES.flatMap(x => ['-c', x])];
}
export function validateConfig(c) {
  for (const k of ['alias', 'socket', 'cli', 'node', 'wsModule', 'statusPath', 'app'])
    if (typeof c[k] !== 'string' || !isAbsolute(c[k]) || /[\r\n?#]/u.test(c[k])) throw Error(`Invalid ${k} path`);
  if (/[:\s]/u.test(c.socket) || /[:\r\n]/u.test(c.alias)) throw Error('Invalid socket endpoint');
  if (c.version !== 1 || c.uid !== process.getuid()) throw Error('Unexpected startup configuration owner/version');
  return c;
}
async function privateEntry(path, type) {
  const s = await lstat(path);
  if (s.uid !== process.getuid() || (s.mode & 0o077) !== 0 || s.isSymbolicLink() || !s[type]())
    throw Error(`Unsafe ${type} entry: ${path}`);
  return s;
}
export async function prepareAlias(config) {
  await mkdir(dirname(config.alias), { recursive: true, mode: 0o700 });
  await privateEntry(dirname(config.alias), 'isDirectory');
  try {
    const s = await lstat(config.alias);
    if (s.uid !== process.getuid() || !s.isSymbolicLink() || await readlink(config.alias) !== config.socket)
      throw Error('Existing shared alias does not identify the approved endpoint');
  } catch (e) { if (e.code !== 'ENOENT') throw e; }
}
export async function socketIdentity(path) {
  await privateEntry(dirname(path), 'isDirectory');
  const s = await privateEntry(path, 'isSocket');
  return createHash('sha256').update(JSON.stringify([path, s.dev, s.ino, s.birthtimeMs])).digest('hex');
}
export async function connectHealth(config, WebSocket, timeoutMs = 5000) {
  const identity = await socketIdentity(config.socket);
  const ws = new WebSocket(`ws+unix://localhost${config.socket}:/rpc`, { handshakeTimeout: timeoutMs, maxPayload: 1024 * 1024, perMessageDeflate: false });
  try {
    await new Promise((resolve, reject) => {
      ws.once('open', resolve); ws.once('error', reject);
      ws.once('close', () => reject(Error('Shared server closed during handshake')));
    });
    if (await socketIdentity(config.socket) !== identity) throw Error('Shared endpoint changed during handshake');
    // No initialization, account read, subscription or permission response is
    // needed for liveness. A WebSocket ping avoids model/plugin work entirely.
    let settled = false, timer, heartbeat;
    const closed = new Promise(resolve => {
      const done = () => { if (settled) return; settled = true; clearInterval(heartbeat); clearTimeout(timer); resolve(); };
      ws.once('close', done); ws.once('error', done);
      ws.on('pong', () => clearTimeout(timer));
      const ping = () => {
        if (ws.readyState !== WebSocket.OPEN) return done();
        ws.ping(); timer = setTimeout(() => { ws.terminate(); done(); }, timeoutMs);
      };
      heartbeat = setInterval(ping, 15000); ping();
    });
    return { identity, closed, close: () => ws.terminate() };
  } catch (e) { ws.terminate(); throw e; }
}
export function mayStartServer(error, childAlive) {
  return !childAlive && ['ENOENT', 'ECONNREFUSED'].includes(error?.code);
}
export async function ensureDesktopEnvironment(config, run = exec) {
  const key = 'CODEX_APP_SERVER_WS_URL', value = `ws+unix://localhost${config.socket}:/rpc`;
  const current = (await run('/bin/launchctl', ['getenv', key])).stdout.trim();
  if (current && current !== value) throw Error('Another desktop server override exists; leaving it unchanged');
  const forced = (await run('/bin/launchctl', ['getenv', 'CODEX_APP_SERVER_FORCE_CLI'])).stdout.trim();
  if (forced === '1') throw Error('Desktop FORCE_CLI override exists; leaving it unchanged');
  if (!current) await run('/bin/launchctl', ['setenv', key, value]);
  return { changed: !current, value };
}
export async function writeStatus(config, state) {
  await privateEntry(dirname(config.statusPath), 'isDirectory');
  const temporary = `${config.statusPath}.${process.pid}.tmp`;
  await writeFile(temporary, JSON.stringify({ ...state, at: new Date().toISOString() }) + '\n', { mode: 0o600, flag: 'wx' });
  await rename(temporary, config.statusPath);
}
export async function supervise(config, dependencies) {
  const { probe, start, publish, delay, signal } = dependencies;
  let child = null, health = null;
  const childAlive = () => Boolean(child?.pid && child.exitCode === null && child.signalCode === null);
  const stop = () => { health?.close(); if (childAlive()) child.kill('SIGTERM'); };
  signal.addEventListener('abort', stop, { once: true });
  try {
    while (!signal.aborted) {
      try {
        await prepareAlias(config);
        health = await probe();
        if (signal.aborted) { health.close(); break; }
        await publish({ phase: 'ready', server: childAlive() ? 'managed' : 'adopted', socketIdentity: health.identity });
        await health.closed;
        health.close(); health = null;
      } catch (error) {
        health?.close(); health = null;
        if (signal.aborted) break;
        if (mayStartServer(error, childAlive())) {
          child = start();
          // Consume spawn errors; the next pass retries with a bounded interval.
          child.on('error', () => {});
          await publish({ phase: 'starting', server: 'managed' });
        } else {
          await publish({ phase: 'waiting', reason: error.code ?? 'verification-failed', message: error.message });
        }
      }
      if (!signal.aborted) await delay(2000, signal);
    }
  } finally { stop(); signal.removeEventListener('abort', stop); }
}
export async function readConfig(path) {
  await privateEntry(dirname(path), 'isDirectory');
  await privateEntry(path, 'isFile');
  return validateConfig(JSON.parse(await readFile(path, 'utf8')));
}
async function main() {
  const config = await readConfig(process.argv[2]);
  const { default: WebSocket } = await import(pathToFileURL(config.wsModule).href);
  await ensureDesktopEnvironment(config);
  const controller = new AbortController();
  process.once('SIGTERM', () => controller.abort()); process.once('SIGINT', () => controller.abort());
  await supervise(config, {
    signal: controller.signal,
    probe: () => connectHealth(config, WebSocket),
    start: () => spawn(config.cli, serverArguments(config), { stdio: ['ignore', 'inherit', 'inherit'], env: {
      ...process.env, CODEX_MCP_NODE_PATH: config.node,
      PATH: `${dirname(config.cli)}:/Applications/ChatGPT.app/Contents/Resources:${process.env.PATH ?? ''}` } }),
    publish: state => writeStatus(config, state),
    delay: (ms, signal) => new Promise(resolve => { const done = () => { clearTimeout(timer); signal.removeEventListener('abort', done); resolve(); }; const timer = setTimeout(done, ms); signal.addEventListener('abort', done, { once: true }); }),
  });
}
if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href)
  main().catch(e => { console.error(JSON.stringify({ message: 'Shared startup stopped', error: e.message })); process.exitCode = 1; });
