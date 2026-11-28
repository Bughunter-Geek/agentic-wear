import { mkdtemp, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { describe, it, expect } from 'vitest';
import { CryptoBox, generateBridgeKeyPair } from '../src/crypto-box.js';
import { generateTestKeyPair, encryptAsWatch } from './helpers/paired-watch.js';
import { processAuthenticatedEnvelope } from '../src/inbound-envelope.js';
import { ReplayGuard } from '../src/replay-guard.js';
import { watchPayloadSchema, type WatchPayload } from '../src/schemas.js';
const draft = { version: 1, kind: 'turn.submit', requestId: 'new-chat', text: 'Synthetic test', effort: 'medium' };
describe('Android new-chat wire compatibility', () => {
  it('accepts an authenticated omitted thread once and replays only its receipt', async () => {
    const root = await mkdtemp(join(tmpdir(), 'new-chat-wire-'));
    try {
      const bridge = await generateBridgeKeyPair(); const watch = await generateTestKeyPair();
      const box = new CryptoBox('fixture', bridge.privateKeyMaterial, bridge.publicKeyBase64, watch.publicKeyBase64);
      const envelope = await encryptAsWatch('fixture', watch.privateKeyBase64, bridge.publicKeyBase64, draft);
      const handled: WatchPayload[] = []; const duplicates: WatchPayload[] = [];
      const run = () => processAuthenticatedEnvelope(envelope, box, new ReplayGuard(root),
        async p => { handled.push(p); }, async p => { duplicates.push(p); });
      expect(await run()).toBe(true); expect(await run()).toBe(false);
      expect(handled).toHaveLength(1); expect(duplicates).toHaveLength(1);
      expect(handled[0]).toEqual(expect.objectContaining({ kind: 'turn.submit', threadId: null }));
      expect(duplicates[0]).toEqual(handled[0]);
    } finally { await rm(root, { recursive: true, force: true }); }
  });
  it('normalizes omitted and explicit null identically but rejects invalid targets', () => {
    expect(watchPayloadSchema.parse(draft)).toEqual(watchPayloadSchema.parse({ ...draft, threadId: null }));
    for (const threadId of ['', 42, {}, 'bad target']) {
      expect(watchPayloadSchema.safeParse({ ...draft, threadId }).success).toBe(false);
    }
    expect(watchPayloadSchema.parse({ ...draft, threadId: 'existing' })).toMatchObject({ threadId: 'existing' });
    expect(watchPayloadSchema.safeParse({ ...draft, kind: 'approval.respond' }).success).toBe(false);
  });
});
