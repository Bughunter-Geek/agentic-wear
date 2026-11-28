import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import ts from 'typescript';
import { checkExplicitCallPolicy } from '../scripts/check-explicit-call-policy.mjs';
const source = readFileSync(new URL('../src/native-dot-voice.ts', import.meta.url), 'utf8');
const moduleUrl = code => new URL('data:text/javascript;base64,' + Buffer.from(ts.transpileModule(code, {
  compilerOptions: { target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.ES2022 },
}).outputText).toString('base64'));
test('release policy accepts current explicit-call implementation', async () => {
  await checkExplicitCallPolicy(moduleUrl(source));
});
test('release policy rejects restored automatic preparation advertisement', async () => {
  const regression = source.replace('nativeDotPreparation: false', 'nativeDotPreparation: Boolean(dot)');
  assert.notEqual(regression, source);
  await assert.rejects(checkExplicitCallPolicy(moduleUrl(regression)), /Automatic preparation must remain disabled/);
});
test('release policy rejects a server that accepts stale preparation despite disabled capability', async () => {
  const regression = source.replace('if (preparing) throw new Error("Automatic call preparation is disabled. Tap Call to connect.");', '');
  assert.notEqual(regression, source);
  await assert.rejects(checkExplicitCallPolicy(moduleUrl(regression)), /Missing expected exception/);
});
test('release policy fails closed when the artifact module is missing', async () => {
  await assert.rejects(checkExplicitCallPolicy(new URL('./absent-policy-artifact.mjs', import.meta.url)), /Cannot find module/);
});
