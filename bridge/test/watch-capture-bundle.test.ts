import { createHash } from "node:crypto";
import { mkdtemp, rm, unlink } from "node:fs/promises";
import { join } from "node:path";
import { afterEach, describe, expect, it, vi } from "vitest";
import { BridgeService } from "../src/bridge-service.js";
import { CryptoBox, generateBridgeKeyPair } from "../src/crypto-box.js";
import { watchPayloadSchema } from "../src/schemas.js";
import { TurnReceipts } from "../src/turn-receipts.js";
import { WatchCaptureAssembler } from "../src/watch-capture.js";

const png = (label: string) => Buffer.concat([Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]), Buffer.from(label)]);
const cleanup: string[] = [];
afterEach(async () => { vi.restoreAllMocks(); await Promise.all(cleanup.splice(0).map(dir => rm(dir, { recursive: true, force: true }))); });

async function harness() {
  const dir = await mkdtemp("/tmp/aw-cap-bundle-");
  cleanup.push(dir);
  vi.spyOn(console, "info").mockImplementation(() => {});
  const t3 = { configure: vi.fn(), send: vi.fn(async () => ({ queued: false, steered: false })), noteWatchRequest: vi.fn() };
  const send = vi.fn().mockResolvedValue(undefined);
  const captures = new WatchCaptureAssembler(dir);
  const bridgeKey = await generateBridgeKeyPair(), watchKey = await generateBridgeKeyPair();
  const service = Object.create(BridgeService.prototype) as Record<string, unknown>;
  Object.assign(service, {
    t3, send, watchCaptures: captures,
    turnReceipts: new TurnReceipts(join(dir, "receipts"), new CryptoBox("test-pair", bridgeKey.privateKeyMaterial,
      bridgeKey.publicKeyBase64, watchKey.publicKeyBase64)),
    keepChatWatched: vi.fn(), runBackgroundRefresh: vi.fn(),
  });
  let request = 0;
  const upload = (captureId: string, extra: Record<string, unknown> = {}) => {
    const data = png(captureId);
    return (service.handleWatchCapture as (p: unknown) => Promise<void>).call(service, watchPayloadSchema.parse({
      version: 1, kind: "watch.capture.upload", requestId: `r${++request}`, captureId, chunkIndex: 0, chunkCount: 1,
      mediaType: "image/png", dataBase64: data.toString("base64"), sha256: createHash("sha256").update(data).digest("hex"),
      threadId: null, ...extra }));
  };
  const lastReply = () => send.mock.calls.at(-1)![0] as Record<string, unknown>;
  const message = () => (t3.send.mock.calls[0] as unknown as [string, string])[1];
  return { dir, t3, captures, upload, lastReply, message };
}

describe("several Watch captures in one message", () => {
  it("holds earlier captures and delivers them together, oldest first, with one note", async () => {
    const h = await harness();
    await h.upload("capture-first", { hold: true });
    expect(h.lastReply()).toMatchObject({ kind: "watch.capture.ready", delivered: false, captureId: "capture-first" });
    await h.upload("capture-second", { hold: true });
    expect(h.t3.send).not.toHaveBeenCalled();
    await h.upload("capture-last", { threadId: "t3:abc", noteText: "Compare these.",
      attachmentIds: ["capture-first", "capture-second"] });
    expect(h.t3.send).toHaveBeenCalledOnce();
    const text = h.message();
    const files = [...text.matchAll(/^File: .*-(capture-[a-z]+)\.png$/gmu)].map(match => match[1]);
    expect(files).toEqual(["capture-firs", "capture-seco", "capture-last"]);
    expect(text.match(/Compare these\./gu)).toHaveLength(1);
    expect(text.endsWith("Compare these.")).toBe(true);
    const shown = await h.captures.decorateSnapshot({ threadId: "t3:abc",
      messages: [{ id: "m1", role: "user", text, watchRequestId: "r3" }] } as never) as unknown as { messages: Array<{ images?: unknown[] }> };
    expect(shown.messages[0]!.images).toHaveLength(3);
  });

  it("sends nothing when an earlier capture is gone, and delivers once it is uploaded again", async () => {
    const h = await harness();
    await h.upload("capture-first", { hold: true });
    const [held] = await h.captures.held(["capture-first"]);
    await unlink(held!.savedPath);
    const send = { threadId: "t3:abc", attachmentIds: ["capture-first"] };
    await h.upload("capture-last", send);
    expect(h.t3.send).not.toHaveBeenCalled();
    expect(h.lastReply()).toMatchObject({ kind: "watch.capture.error" });
    await h.upload("capture-first", { hold: true });
    await h.upload("capture-last", send);
    expect(h.t3.send).toHaveBeenCalledOnce();
  });

  it("delivers fifteen captures in one message and shows all of them, and no more than that", async () => {
    const h = await harness();
    const ids = Array.from({ length: 14 }, (_, index) => `clip${String(index).padStart(2, "0")}-held`);
    for (const id of ids) await h.upload(id, { hold: true });
    await h.upload("capture-last", { threadId: "t3:abc", attachmentIds: ids });
    expect(h.t3.send).toHaveBeenCalledOnce();
    expect([...h.message().matchAll(/^File: /gmu)]).toHaveLength(15);
    const shown = await h.captures.decorateSnapshot({ threadId: "t3:abc",
      messages: [{ id: "m1", role: "user", text: h.message(), watchRequestId: "r15" }] } as never) as unknown as { messages: Array<{ images?: unknown[] }> };
    expect(shown.messages[0]!.images).toHaveLength(15);
    // A sixteenth is refused before anything is handled.
    expect(() => h.upload("capture-more", { threadId: "t3:abc", attachmentIds: [...ids, "one-too-many"] })).toThrow();
  });

  it("refuses a capture attached twice or to itself, and a held capture that names others", async () => {
    const h = await harness();
    for (const extra of [{ threadId: "t3:abc", attachmentIds: ["capture-last"] },
      { threadId: "t3:abc", attachmentIds: ["a-capture", "a-capture"] }, { hold: true, attachmentIds: ["a-capture"] }]) {
      await h.upload("capture-last", extra);
      expect(h.lastReply()).toMatchObject({ kind: "watch.capture.error" });
    }
    expect(h.t3.send).not.toHaveBeenCalled();
  });
});
