#!/usr/bin/env node
// Fails when a file that git would publish contains a personal path, a concrete tunnel address or key material.
// Run before every commit and push: `node scripts/check-public-tree.mjs`.
import { execFileSync } from 'node:child_process';
import { readFileSync, statSync } from 'node:fs';

const files = execFileSync('git', ['ls-files', '-co', '--exclude-standard', '-z'], { encoding: 'utf8', maxBuffer: 64 << 20 }).split('\0').filter(Boolean);
const placeholderUsers = new Set(['example', 'you', 'YOU', 'USER', 'user', 'username', 'runner', 'Shared', 'private', 'me', 'YOUR_NAME']);
const placeholderHosts = /^(your-[a-z-]+|example|name|<[^>]+>)$/i;
const rules = [
  ['personal home path', /\/(?:Users|home)\/([A-Za-z0-9._-]+)\//g, m => !placeholderUsers.has(m[1])],
  ['concrete tunnel address', /\b([a-z0-9-]+)\.shares?\.zrok\.io\b/gi, m => !placeholderHosts.test(m[1])],
  ['private key', /-----BEGIN (?:RSA |EC )?PRIVATE KEY-----(?:\\n|\s)+[A-Za-z0-9+\/=]{40,}/g, () => true],
  ['hardcoded Dot URL', /\/dots\/[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}~[a-f0-9]{32}/gi, () => true],
];
const forbiddenPaths = [/^docs\/(feature-status|regression-ledger)\.md$/, /^deliverables\//, /(^|\/)\.env(\.local)?$/, /(^|\/)settings\.json$/, /google-services\.json$/];
const self = 'scripts/check-public-tree.mjs';
const problems = [];
for (const file of files) {
  if (forbiddenPaths.some(p => p.test(file))) { problems.push(`${file}: internal or private file must not be published`); continue; }
  if (file === self) continue;
  let text;
  try { if (statSync(file).size > 4 << 20) continue; text = readFileSync(file, 'utf8'); } catch { continue; }
  if (text.includes('\0')) continue;
  for (const [label, pattern, real] of rules) {
    for (const match of text.matchAll(pattern)) {
      if (!real(match)) continue;
      const line = text.slice(0, match.index).split('\n').length;
      problems.push(`${file}:${line}: ${label}`);
      break;
    }
  }
}
if (problems.length) { console.error(problems.join('\n')); console.error(`\n${problems.length} problem(s). Nothing here may be committed or pushed.`); process.exit(1); }
console.log(`Public tree check passed: ${files.length} files.`);
