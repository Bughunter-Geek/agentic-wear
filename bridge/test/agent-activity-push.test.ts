import { expect, it } from "vitest";
import { cloudHistoryPayloads } from "../src/cloud-history-push.js";
import type { ChatSnapshot } from "../src/app-server-client.js";
import { CryptoBox, generateBridgeKeyPair } from "../src/crypto-box.js";
const snapshot: ChatSnapshot = { threadId: "parent", title: "Current task", status: "active", paragraphs: [], messages: [],
  agents: Array.from({ length: 32 }, (_, i) => ({ id: `child-${i}`, name: "Agent name", task: "Checking the requested changes", status: "running", updatedAt: 100 })) };

it("preserves all agent observations in inbox while omitting oversized inline metadata", async () => {
  const { full, inline } = cloudHistoryPayloads(snapshot, 100);
  expect(full.agents).toEqual(snapshot.agents);
  expect(inline).not.toHaveProperty("agents");
  expect(inline.partial).toBe(true);
  const a = await generateBridgeKeyPair(), b = await generateBridgeKeyPair();
  const box = new CryptoBox("pair", a.privateKeyMaterial, a.publicKeyBase64, b.publicKeyBase64);
  expect(JSON.stringify(await box.encrypt(inline)).length).toBeLessThanOrEqual(3000);
});

it("keeps a small live card and an explicit empty clear in inline delivery", () => {
  const small = cloudHistoryPayloads({ ...snapshot, agents: snapshot.agents!.slice(0, 1) }, 100);
  expect(small.inline.agents).toEqual(small.full.agents);
  expect(small.inline).not.toHaveProperty("partial");
  expect(cloudHistoryPayloads({ ...snapshot, agents: [] }, 100).inline.agents).toEqual([]);
});
