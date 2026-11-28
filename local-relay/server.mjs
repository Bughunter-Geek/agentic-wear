import { spawn } from 'node:child_process';
import { createHash, randomBytes } from 'node:crypto';
import { createRequire } from 'node:module';
import { writeFileSync } from 'node:fs';
import { mkdir, readFile, writeFile, lstat, chmod, unlink, open, rename } from 'node:fs/promises';
import { resolve, dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = dirname(fileURLToPath(import.meta.url));
const require = createRequire(import.meta.url);
export const bundleHash = '7f48e46e89f5f70fb93dcaa70af6073dcb50437df6ec6a61314b4565c2e6791d';
export const runtimeVersion = '1.20260828.1';
const secret = () => randomBytes(32).toString('base64url');
const q = JSON.stringify; // Cap'n Proto text literals, never shell interpolation.

async function privateDirectory(path) {
  await mkdir(path, { recursive: true, mode: 0o700 });
  const stat = await lstat(path);
  if (!stat.isDirectory() || stat.isSymbolicLink()) throw new Error('State must be a real directory.');
  if (process.getuid && stat.uid !== process.getuid()) throw new Error('State must belong to this user.');
  await chmod(path, 0o700);
}

export async function initialize(stateDir) {
  stateDir = resolve(stateDir);
  await privateDirectory(stateDir);
  const config = {
    schema: 1,
    namespaceKeys: { PairRelay: secret(), PairAdmission: secret(), PairRateLimit: secret() },
    bindings: {
      PAIRING_BOOTSTRAP_SECRET: secret(),
      PAIRING_CREDENTIAL_SECRET: secret(),
      PAIR_CODE_TTL_SECONDS: '600',
      INBOX_TTL_SECONDS: '86400',
      MAX_PENDING_PAIRS: '500',
      MAX_PAIR_ATTEMPTS_PER_MINUTE: '120',
    },
  };
  // Never rotate existing pairing credentials or namespace identities implicitly.
  await writeFile(join(stateDir, 'settings.json'), JSON.stringify(config, null, 2) + '\n', { flag: 'wx', mode: 0o600 });
  return config;
}

export async function loadSettings(stateDir, options = false) {
  const { localTest = false, allowWithoutPush = false } =
    typeof options === 'boolean' ? { localTest: options } : (options ?? {});
  const path = join(stateDir, 'settings.json');
  const stat = await lstat(path);
  if (!stat.isFile() || stat.isSymbolicLink() || (stat.mode & 0o077)) {
    throw new Error('settings.json must be a private regular file (mode 600).');
  }
  if (process.getuid && stat.uid !== process.getuid()) throw new Error('Settings must belong to this user.');
  const settings = JSON.parse(await readFile(path, 'utf8'));
  const b = settings.bindings;
  if (settings.schema !== 1 || !b) throw new Error('Unsupported settings format.');
  for (const name of ['PairRelay', 'PairAdmission', 'PairRateLimit']) {
    if (!/^[A-Za-z0-9_-]{43}$/.test(settings.namespaceKeys?.[name] ?? '')) throw new Error('Invalid namespace identity.');
  }
  for (const name of ['PAIRING_BOOTSTRAP_SECRET', 'PAIRING_CREDENTIAL_SECRET']) {
    if (!/^[A-Za-z0-9_-]{43}$/.test(b[name] ?? '')) throw new Error('Invalid pairing secret.');
  }
  for (const [name, expected] of Object.entries({PAIR_CODE_TTL_SECONDS:'600', INBOX_TTL_SECONDS:'86400', MAX_PENDING_PAIRS:'500', MAX_PAIR_ATTEMPTS_PER_MINUTE:'120'})) {
    if (b[name] !== expected) throw new Error('Unexpected relay limits in settings.');
  }
  const push = ['FIREBASE_PROJECT_ID', 'FIREBASE_CLIENT_EMAIL', 'FIREBASE_PRIVATE_KEY'];
  if (b.PUBLIC_RELAY_ORIGIN) {
    const origin = new URL(b.PUBLIC_RELAY_ORIGIN);
    if (origin.protocol !== 'https:' || origin.username || origin.password || origin.pathname !== '/' || origin.search || origin.hash) {
      throw new Error('PUBLIC_RELAY_ORIGIN must be an HTTPS origin without a path or credentials.');
    }
  } else if (!localTest) {
    throw new Error('Set PUBLIC_RELAY_ORIGIN to the reserved HTTPS address before live use.');
  }
  const anyPushKey = push.some(name => Object.hasOwn(b, name));
  const presentPush = push.filter(name => typeof b[name] === 'string' && b[name].trim());
  if (!localTest) {
    if (anyPushKey && presentPush.length !== push.length) {
      throw new Error('Firebase push settings are incomplete. Set FIREBASE_PROJECT_ID, FIREBASE_CLIENT_EMAIL, and FIREBASE_PRIVATE_KEY, or remove all three and pass --without-push.');
    }
    if (presentPush.length === 0 && !allowWithoutPush) {
      throw new Error('Firebase push settings are missing. Configure them before live use, or pass --without-push for foreground sync only (--local-test is for isolated fixtures only).');
    }
  }
  if (Object.entries(b).some(([name, value]) => !/^[A-Z_]+$/.test(name) || typeof value !== 'string')) {
    throw new Error('Invalid binding settings.');
  }
  return settings;
}

export async function takeLock(stateDir) {
  const path = join(stateDir, 'server.lock');
  for (let attempt = 0; attempt < 2; attempt++) {
    try {
      const handle = await open(path, 'wx', 0o600);
      await handle.writeFile(JSON.stringify({ parent: process.pid }));
      await handle.close();
      return {
        // Record synchronously before an early child-exit event can release the
        // lock; an orphaned live workerd must also prevent a second writer.
        recordChild: pid => writeFileSync(path, JSON.stringify({ parent: process.pid, child: pid }), { mode: 0o600 }),
        release: () => unlink(path),
      };
    } catch (error) {
      if (error.code !== 'EEXIST') throw error;
      const record = JSON.parse(await readFile(path, 'utf8'));
      const pids = [record.parent, ...(record.child ? [record.child] : [])];
      if (pids.some(pid => !Number.isInteger(pid) || pid <= 0)) throw new Error('Invalid server lock; inspect it before restarting.');
      let live = false;
      for (const pid of pids) {
        try { process.kill(pid, 0); live = true; }
        catch (probe) { if (probe.code !== 'ESRCH') throw new Error('Cannot verify ownership of the running relay.'); }
      }
      if (live) throw new Error('This relay state is already in use.');
      if (attempt === 0) { await unlink(path); continue; }
    }
  }
  throw new Error('Could not lock relay state.');
}

export async function launch({ stateDir, port = 8789, localTest = false, allowWithoutPush = false, stdio = 'inherit' }) {
  if (!Number.isInteger(port) || port < 1024 || port > 65535) throw new Error('Port must be between 1024 and 65535.');
  stateDir = resolve(stateDir);
  await privateDirectory(stateDir);
  const settings = await loadSettings(stateDir, { localTest, allowWithoutPush });
  if (!localTest && allowWithoutPush && !settings.bindings.FIREBASE_PROJECT_ID) {
    console.error('Starting relay without Firebase push credentials (--without-push): Watch syncs while open; background push alerts are disabled.');
  }
  const source = await readFile(join(root, 'vendor/relay.mjs'));
  if (createHash('sha256').update(source).digest('hex') !== bundleHash) throw new Error('Relay bundle checksum does not match the reviewed deployment.');
  const lock = await takeLock(stateDir);
  try {
    await privateDirectory(join(stateDir, 'objects'));
    const configPath = join(stateDir, 'runtime.capnp');
    const bindings = Object.entries(settings.bindings).map(([name, value]) => `(name = ${q(name)}, text = ${q(value)})`);
    for (const [name, klass] of Object.entries({ PAIR_RELAY:'PairRelay', PAIR_ADMISSION:'PairAdmission', LOCAL_PAIR_RATE:'PairRateLimit' })) {
      bindings.push(`(name = ${q(name)}, durableObjectNamespace = ${q(klass)})`);
    }
    const namespaces = Object.entries(settings.namespaceKeys).map(([klass, key]) => `(className = ${q(klass)}, uniqueKey = ${q(key)}, enableSql = true)`);
    const config = `using Workerd = import "/workerd/workerd.capnp";
const config :Workerd.Config = (
  services = [
    (name = "relay", worker = (
      modules = [
        (name = "adapter.mjs", esModule = embed "/adapter.mjs"),
        (name = "vendor/relay.mjs", esModule = embed "/vendor/relay.mjs")
      ],
      compatibilityDate = "2026-08-28", compatibilityFlags = ["nodejs_compat"],
      bindings = [${bindings.join(',\n')}],
      durableObjectNamespaces = [${namespaces.join(',\n')}],
      durableObjectStorage = (localDisk = "data")
    )),
    (name = "data", disk = (path = ${q(join(stateDir, 'objects'))}, writable = true))
  ],
  sockets = [(name = "http", address = ${q('127.0.0.1:' + port)}, http = (), service = "relay")]
);
`;
    const temporaryConfig = configPath + '.' + randomBytes(8).toString('hex');
    await writeFile(temporaryConfig, config, { flag: 'wx', mode: 0o600 });
    await rename(temporaryConfig, configPath);
    const executable = require('workerd').default;
    const child = spawn(executable, ['serve', '--import-path=' + root, configPath], { cwd: root, stdio, env: { PATH: process.env.PATH } });
    let released = false;
    const release = async () => { if (!released) { released = true; await lock.release(); } };
    const done = new Promise((resolveDone, reject) => {
      child.once('error', error => { void release().then(() => reject(error), reject); });
      child.once('exit', (code, signal) => { void release().then(() => resolveDone({code, signal}), reject); });
    });
    if (child.pid) lock.recordChild(child.pid);
    return { child, done, url: `http://127.0.0.1:${port}` };
  } catch (error) {
    await lock.release();
    throw error;
  }
}

async function main() {
  process.umask(0o077);
  const [command, ...args] = process.argv.slice(2);
  const localTest = args.includes('--local-test');
  const allowWithoutPush = args.includes('--without-push');
  const portArg = args.find(arg => arg.startsWith('--port='));
  const stateArg = args.find(arg => arg.startsWith('--state='));
  if (args.some(arg => !['--local-test', '--without-push', portArg, stateArg].includes(arg))) throw new Error('Unknown option.');
  const stateDir = resolve(stateArg?.slice(8) ?? join(root, 'state'));
  if (command === 'init') {
    await initialize(stateDir);
    console.log('Created private relay settings. Existing pairings were not changed.');
    return;
  }
  if (command !== 'start') throw new Error('Usage: node server.mjs init|start [--state=/absolute/path] [--port=8789] [--local-test] [--without-push]');
  const server = await launch({ stateDir, port: portArg ? Number(portArg.slice(7)) : 8789, localTest, allowWithoutPush });
  for (const signal of ['SIGINT', 'SIGTERM']) process.once(signal, () => server.child.kill(signal));
  const { code, signal } = await server.done;
  process.exitCode = signal === 'SIGINT' || signal === 'SIGTERM' ? 0 : (code ?? 1);
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  main().catch(error => { console.error(error.message); process.exitCode = 1; });
}
