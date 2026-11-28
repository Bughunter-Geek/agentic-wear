import { describe, expect, it, vi } from "vitest";
import { BridgeService } from "../src/bridge-service.js";
import { watchPayloadSchema } from "../src/schemas.js";
import { mkdtemp, rm } from "node:fs/promises";
import { join } from "node:path";
import { tmpdir } from "node:os";
import { ReplayGuard } from "../src/replay-guard.js";
import { TurnReceipts } from "../src/turn-receipts.js";
import { CryptoBox, generateBridgeKeyPair } from "../src/crypto-box.js";

const original = { version: 1, kind: "turn.submit", requestId: "old-send", threadId: "cloud",
  text: "Original preserved prompt", effort: "medium", followUpAction: "default" };
const envelope = { version: 1, messageId: "old-envelope", sender: "watch", recipient: "bridge",
  sentAt: Date.now() - 2 * 86_400_000, nonce: "a".repeat(16), ciphertext: "a".repeat(32) };
const query = { version: 1, kind: "turn.check", requestId: "fresh-check", originalRequestId: "old-send",
  threadId: "cloud", originalEnvelope: envelope };
function fixture(inner: unknown = original, response: unknown = null) {
  const service = Object.create(BridgeService.prototype) as Record<string, unknown>;
  const send = vi.fn().mockResolvedValue(undefined), submitTurn = vi.fn(), begin = vi.fn();
  const get = vi.fn().mockResolvedValue({ response });
  const submitText = vi.fn().mockResolvedValue({ requestId: original.requestId, threadId: "cloud", outcome: "accepted" });
  Object.assign(service, { crypto: { decryptSavedForReceipt: vi.fn().mockResolvedValue(inner) },
    turnReceipts: { get, begin }, desktopCloud: { owns: () => true, submitText }, send, submitTurn,
    appServer: { submitTurn: vi.fn() } });
  const check = (value: unknown = query) => (service.handleAuthenticatedCommand as (p: unknown) => Promise<void>).call(service, value);
  return { service, send, get, begin, submitText, submitTurn, check };
}

describe("read-only recovery of saved deliveries", () => {
  it("bounds the original envelope and requires the original Watch-to-bridge route", () => {
    expect(watchPayloadSchema.parse(query).kind).toBe("turn.check");
    expect(watchPayloadSchema.safeParse({ ...query, originalEnvelope: { ...envelope, sender: "bridge" } }).success).toBe(false);
    expect(watchPayloadSchema.safeParse({ ...query, originalEnvelope: { ...envelope, ciphertext: "a".repeat(131_076) } }).success).toBe(false);
  });
  it("checks a browser receipt even when no original dispatch claim exists, without first dispatch", async () => {
    const h=fixture(); h.get.mockResolvedValue(null); await h.check();
    expect(h.submitText).toHaveBeenCalledExactlyOnceWith("cloud", "old-send", original.text, true);
    expect(h.send).toHaveBeenCalledWith(expect.objectContaining({ kind: "turn.accepted", requestId: "old-send" }));
    expect(h.begin).not.toHaveBeenCalled(); expect(h.submitTurn).not.toHaveBeenCalled();
  });
  it("returns uncertainty for an unknown local request and never starts or queues it", async () => {
    const h=fixture(); Object.assign(h.service, { desktopCloud: { owns: () => false } });
    h.get.mockResolvedValue(null); await h.check();
    expect(h.send).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({kind:"turn.error",requestId:"old-send",deliveryUncertain:true}));
    expect(h.submitTurn).not.toHaveBeenCalled(); expect(h.begin).not.toHaveBeenCalled();
    expect((h.service.appServer as {submitTurn: unknown}).submitTurn).not.toHaveBeenCalled();
  });
  it("returns an existing authoritative receipt under the original ID", async () => {
    const receipt={version:1,kind:"turn.accepted",requestId:"old-send",threadId:"cloud",state:"running"};
    const h=fixture(original,receipt); await h.check();
    expect(h.send).toHaveBeenCalledExactlyOnceWith(receipt); expect(h.submitText).not.toHaveBeenCalled();
  });
  it.each([
    {...query,originalRequestId:"another-request"},
    {...query,threadId:"another-chat"},
    {...query,requestId:"old-send"},
  ])("cannot resolve another request or chat with mismatched saved evidence", async value => {
    const h=fixture(); await h.check(value);
    expect(h.send).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({kind:"turn.check.error",requestId:value.requestId}));
    expect(h.get).not.toHaveBeenCalled(); expect(h.submitText).not.toHaveBeenCalled(); expect(h.begin).not.toHaveBeenCalled();
  });
  it("can recover an orphaned owner's identity from authenticated original data", async () => {
    const h=fixture(); await h.check({...query,threadId:null});
    expect(h.submitText).toHaveBeenCalledExactlyOnceWith("cloud","old-send",original.text,true);
  });
  it("cannot turn an encrypted call command into a dispatch", async () => {
    const h=fixture({version:1,kind:"live.stop",requestId:"old-send",callId:"call"}); await h.check();
    expect(h.send).toHaveBeenCalledWith(expect.objectContaining({kind:"turn.check.error"}));
    expect(h.get).not.toHaveBeenCalled(); expect(h.submitTurn).not.toHaveBeenCalled();
  });
  it("reports unverifiable ciphertext on the query without failing the original delivery", async () => {
    const h=fixture(); (h.service.crypto as {decryptSavedForReceipt: ReturnType<typeof vi.fn>}).decryptSavedForReceipt.mockRejectedValue(Error("authentication failed"));
    await h.check(); expect(h.send).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({kind:"turn.check.error",requestId:"fresh-check"}));
    expect(h.get).not.toHaveBeenCalled(); expect(h.submitText).not.toHaveBeenCalled();
  });
  it("shares simultaneous status requests for the same original receipt", async () => {
    const h=fixture(); let complete!: (value: unknown) => void;
    h.get.mockImplementation(()=>new Promise(resolve=>{complete=resolve;}));
    const first=h.check(), second=h.check({...query,requestId:"second-check"});
    await new Promise(resolve=>setImmediate(resolve)); expect(h.get).toHaveBeenCalledTimes(1);
    complete({response:{version:1,kind:"turn.accepted",requestId:"old-send",threadId:"cloud",state:"running"}});
    await Promise.all([first,second]); expect(h.send).toHaveBeenCalledTimes(1); expect(h.submitText).not.toHaveBeenCalled();
  });
});

describe("safe recovery when the relay never admitted the original send", () => {
  async function durableFixture() {
    const root = await mkdtemp(join(tmpdir(), "watch-unsent-"));
    const keys = await generateBridgeKeyPair(), watch = await generateBridgeKeyPair();
    const crypto = new CryptoBox("pair", keys.privateKeyMaterial, keys.publicKeyBase64, watch.publicKeyBase64);
    const receipts = new TurnReceipts(join(root, "receipts"), crypto);
    const guard = new ReplayGuard(join(root, "replay"));
    const h = fixture();
    Object.assign(h.service, { replayGuard: guard, turnReceipts: receipts });
    h.send.mockImplementation(async (payload: Record<string, unknown>) => {
      await receipts.finish(String(payload.requestId), payload, payload.deliveryUncertain !== true);
    });
    return { ...h, receipts, guard, root, query: { ...query, originalEnvelope: { ...envelope, sentAt: Date.now() } } };
  }
  it("closes an unadmitted request, preserves its draft, and rejects a delayed original after restart", async () => {
    const h = await durableFixture();
    try {
      await h.check(h.query);
      expect(h.send).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({ kind: "turn.error", requestId: "old-send", deliveryUncertain: false }));
      expect(h.submitText).not.toHaveBeenCalled(); expect(h.submitTurn).not.toHaveBeenCalled();
      expect(await new ReplayGuard(join(h.root, "replay")).claim(envelope.messageId, h.query.originalEnvelope.sentAt)).toBe(false);
      expect((await h.receipts.begin("old-send", original))?.response).toMatchObject({ kind: "turn.error", deliveryUncertain: false });
      await h.check({ ...h.query, requestId: "second-check" });
      expect(h.send.mock.calls[1]?.[0]).toEqual(h.send.mock.calls[0]?.[0]);
    } finally { await rm(h.root, { recursive: true, force: true }); }
  });
  it("does not certify no delivery if original admission won the race", async () => {
    const h = await durableFixture();
    try {
      await h.guard.claim(envelope.messageId, h.query.originalEnvelope.sentAt);
      Object.assign(h.service, { desktopCloud: { owns: () => false } });
      await h.check(h.query);
      expect(h.send).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({ deliveryUncertain: true }));
      // Status did not take the producer's request claim while it was in flight.
      expect(await h.receipts.begin("old-send", original)).toBeNull();
    } finally { await rm(h.root, { recursive: true, force: true }); }
  });
  it("does not cancel a request already admitted under a distinct envelope", async () => {
    const h = await durableFixture();
    try {
      await h.receipts.begin("old-send", original);
      Object.assign(h.service, { desktopCloud: { owns: () => false } });
      await h.check(h.query);
      expect(h.send).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({ deliveryUncertain: true }));
      expect((await h.receipts.get("old-send", original))?.response).toBeNull();
    } finally { await rm(h.root, { recursive: true, force: true }); }
  });
  it("does not infer nondelivery from an expired and possibly pruned admission record", async () => {
    const h = await durableFixture();
    try {
      Object.assign(h.service, { desktopCloud: { owns: () => false } });
      await h.check(query);
      expect(h.send).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({ deliveryUncertain: true }));
      expect(await h.receipts.get("old-send", original)).toBeNull();
    } finally { await rm(h.root, { recursive: true, force: true }); }
  });
});
