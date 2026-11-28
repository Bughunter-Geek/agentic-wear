import { createHash } from 'node:crypto';
import { constants, createReadStream } from 'node:fs';
import { chmod, copyFile, lstat, mkdir, readFile, readdir, realpath, rm, writeFile } from 'node:fs/promises';
import { basename, dirname, join, relative, resolve, sep } from 'node:path';
import { fileURLToPath } from 'node:url';
import { bundleHash, loadSettings, runtimeVersion, takeLock } from './server.mjs';

async function privateRoot(path) {
  const stat = await lstat(path);
  if (!stat.isDirectory() || stat.isSymbolicLink() || (stat.mode & 0o077) || (process.getuid && stat.uid !== process.getuid())) {
    throw new Error('Recovery input must be a private directory owned by this user.');
  }
  return realpath(path);
}

async function destination(path, source) {
  path = resolve(path);
  path = join(await realpath(dirname(path)), basename(path));
  const inside = relative(source, path);
  if (inside === '' || (!inside.startsWith('..' + sep) && inside !== '..' && !inside.startsWith(sep))) {
    throw new Error('Recovery destination must be outside its source.');
  }
  return path;
}

async function digest(path) {
  const hash = createHash('sha256');
  for await (const chunk of createReadStream(path)) hash.update(chunk);
  return hash.digest('hex');
}

// Traverse the real files, never paths supplied by a manifest. Do not follow links.
async function inventory(root) {
  const files = [];
  async function visit(name) {
    const path = join(root, name), stat = await lstat(path);
    if (stat.isSymbolicLink() || (!stat.isDirectory() && !stat.isFile())) throw new Error('Recovery data contains a link or special file.');
    if (stat.isDirectory()) {
      for (const child of (await readdir(path)).sort()) await visit(join(name, child));
    } else {
      files.push({path:name, bytes:stat.size, sha256:await digest(path)});
    }
  }
  await visit('objects');
  await visit('settings.json');
  return files;
}

async function copyData(source, target, files) {
  await mkdir(join(target, 'objects'), {mode:0o700});
  for (const file of files) {
    const output = join(target, file.path);
    await mkdir(dirname(output), {recursive:true, mode:0o700});
    await copyFile(join(source, file.path), output, constants.COPYFILE_EXCL);
    await chmod(output, 0o600);
  }
}

export async function createSnapshot(stateDir, snapshotDir) {
  stateDir = await privateRoot(stateDir);
  snapshotDir = await destination(snapshotDir, stateDir);
  const lock = await takeLock(stateDir);
  let created = false;
  try {
    await loadSettings(stateDir, true);
    const files = await inventory(stateDir);
    await mkdir(snapshotDir, {mode:0o700}); created = true;
    await copyData(stateDir, snapshotDir, files);
    if (JSON.stringify(await inventory(snapshotDir)) !== JSON.stringify(files)) throw new Error('Backup verification failed.');
    await writeFile(join(snapshotDir, 'snapshot.json'), JSON.stringify({schema:1, runtimeVersion, bundleHash, files}, null, 2) + '\n', {flag:'wx',mode:0o600});
    return {files:files.length, bytes:files.reduce((sum, file) => sum + file.bytes, 0)};
  } catch (error) {
    if (created) await rm(snapshotDir, {recursive:true,force:true});
    throw error;
  } finally { await lock.release(); }
}

export async function restoreSnapshot(snapshotDir, stateDir) {
  snapshotDir = await privateRoot(snapshotDir);
  stateDir = await destination(stateDir, snapshotDir);
  const manifestPath = join(snapshotDir, 'snapshot.json');
  const manifestStat = await lstat(manifestPath);
  if (!manifestStat.isFile() || manifestStat.isSymbolicLink()) throw new Error('Invalid backup manifest.');
  const manifest = JSON.parse(await readFile(manifestPath, 'utf8'));
  if (manifest.schema !== 1 || manifest.runtimeVersion !== runtimeVersion || manifest.bundleHash !== bundleHash) {
    throw new Error('Backup belongs to a different relay/runtime version; validate an upgrade separately.');
  }
  const files = await inventory(snapshotDir);
  if (JSON.stringify(files) !== JSON.stringify(manifest.files)) throw new Error('Backup integrity check failed.');
  await loadSettings(snapshotDir, true);
  // A new directory only. Never overwrite or merge with an existing installation.
  await mkdir(stateDir, {mode:0o700});
  let lock;
  try {
    lock = await takeLock(stateDir);
    await copyData(snapshotDir, stateDir, files);
    if (JSON.stringify(await inventory(stateDir)) !== JSON.stringify(files)) throw new Error('Restore verification failed.');
    await loadSettings(stateDir, true);
    await lock.release(); lock = null;
    return {files:files.length};
  } catch (error) {
    if (lock) await lock.release();
    await rm(stateDir, {recursive:true,force:true});
    throw error;
  }
}

async function main() {
  process.umask(0o077);
  const [command, source, target, ...extra] = process.argv.slice(2);
  if (!source || !target || extra.length || !['backup','restore'].includes(command)) {
    throw new Error('Usage: node recovery.mjs backup|restore SOURCE NEW_DESTINATION');
  }
  const result = command === 'backup' ? await createSnapshot(source,target) : await restoreSnapshot(source,target);
  console.log(`${command === 'backup' ? 'Backup' : 'Restore'} verified (${result.files} files). No credentials printed.`);
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  main().catch(error => { console.error(error.message); process.exitCode = 1; });
}
