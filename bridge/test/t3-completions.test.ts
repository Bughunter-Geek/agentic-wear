import { mkdir, mkdtemp, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { afterEach, beforeEach, expect, it, vi } from "vitest";
import type { TerminalEvent } from "../src/app-server-client.js";
import { BridgeService } from "../src/bridge-service.js";
import { CryptoBox, generateBridgeKeyPair } from "../src/crypto-box.js";
import { T3CompletionMonitor } from "../src/t3-completions.js";
import type { WireEnvelope } from "../src/schemas.js";

let dir: string;
let now: number;
const signal = new AbortController().signal;
const start = 1_795_300_000_000;

function completion(id: string, occurredAt: number): TerminalEvent {
  return {
    eventId: `t3:completion:${id.repeat(64)}`,
    kind: "terminal.completed",
    turnScope: "topLevel",
    threadId: "t3:desktop-chat",
    title: "Desktop chat",
    detail: "I’ve fixed the duplicate notifications.",
    occurredAt,
  };
}

beforeEach(async () => {
  const tmp = await mkdtemp(join(tmpdir(), "aw-completion-"));
  dir = join(tmp, "private");
  await mkdir(dir, { mode: 0o700 });
  now = start;
});
afterEach(async () => { await rm(join(dir, ".."), { recursive: true, force: true }); });

it("uses a new pairing boundary, remembers acknowledged alerts across restarts and catches completions during a short restart", async () => {
  const before = completion("a", start - 1);
  const after = completion("b", start + 1);
  const duringRestart = completion("c", start + 2_000);
  const feed = { completedReplies: vi.fn(async (since: number, through: number) =>
    [before, after, duringRestart].filter(event => event.occurredAt >= since && event.occurredAt <= through)) };
  const deliver = vi.fn<(event: TerminalEvent) => Promise<void>>().mockResolvedValue(undefined);
  const make = (pairId = "test-pair") => new T3CompletionMonitor(join(dir, "state.json"), pairId, feed, deliver, () => now);
  const first = make();
  await first["poll"](signal);
  expect(deliver).not.toHaveBeenCalled();
  now += 1_000;
  await first["poll"](signal);
  await first["poll"](signal);
  expect(deliver.mock.calls.map(([event]) => event)).toEqual([after]);
  now += 2_000;
  await make()["poll"](signal);
  expect(deliver.mock.calls.map(([event]) => event)).toEqual([after, duringRestart]);

  await make("different-pair")["poll"](signal);
  expect(deliver.mock.calls.map(([event]) => event)).toEqual([after, duringRestart]);
});

it("retries an unconfirmed delivery with the same identity and drops aged-out completions", async () => {
  const event = completion("d", start + 1);
  const feed = { completedReplies: vi.fn(async (since: number, through: number) =>
    event.occurredAt >= since && event.occurredAt <= through ? [event] : []) };
  const deliver = vi.fn(async (_event: TerminalEvent) => {});
  deliver.mockRejectedValueOnce(new Error("temporary relay failure"));
  const make = () => new T3CompletionMonitor(join(dir, "state.json"), "pair", feed, deliver, () => now);
  const first = make();
  now += 2_000;
  await expect(first["poll"](signal)).rejects.toThrow("temporary relay failure");
  const restarted = make();
  await restarted["poll"](signal);
  await restarted["poll"](signal);
  expect(deliver.mock.calls.map(([alert]) => alert.eventId)).toEqual([event.eventId, event.eventId]);
  now += 2 * 60_000;
  await make()["poll"](signal);
  expect(deliver).toHaveBeenCalledTimes(2);
});

it("delivers an encrypted wake alert with no open chat or inventory fetch", async () => {
  const [mac, watch] = await Promise.all([generateBridgeKeyPair(), generateBridgeKeyPair()]);
  const crypto = new CryptoBox("test-pair", mac.privateKeyMaterial, mac.publicKeyBase64, watch.publicKeyBase64);
  const encrypt = vi.spyOn(crypto, "encrypt");
  const sendToWatch = vi.fn(async (_envelope: WireEnvelope) => {});
  const service: BridgeService = Object.assign(Object.create(BridgeService.prototype), {
    config: { pairId: "test-pair" }, crypto, relay: { sendToWatch },
  });
  const event = { ...completion("e", start), codexEventId: "turn:native-thread:native-turn:completed" };
  const monitor = new T3CompletionMonitor(join(dir, "state.json"), "test-pair",
    { completedReplies: async () => [event] }, value => service["sendT3CompletionAlert"](value), () => now);
  await monitor["poll"](signal);
  const { codexEventId, ...reply } = event;
  expect(encrypt).toHaveBeenCalledExactlyOnceWith({ version: 1, ...reply, eventId: codexEventId });
  expect(sendToWatch).toHaveBeenCalledTimes(1);
  const envelope = sendToWatch.mock.calls[0]![0];
  expect(envelope).not.toHaveProperty("wake", false);
  expect(JSON.stringify(envelope).length).toBeLessThan(3000);
});
