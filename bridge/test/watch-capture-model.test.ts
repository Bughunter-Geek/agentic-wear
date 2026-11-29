import { createHash } from "node:crypto";
import { mkdtemp, rm } from "node:fs/promises";
import { join } from "node:path";
import { afterEach, describe, expect, it, vi } from "vitest";
import { BridgeService } from "../src/bridge-service.js";
import { CryptoBox, generateBridgeKeyPair } from "../src/crypto-box.js";
import { watchPayloadSchema } from "../src/schemas.js";
import { TurnReceipts } from "../src/turn-receipts.js";
import { WatchCaptureAssembler } from "../src/watch-capture.js";

const png = Buffer.concat([Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]), Buffer.from("payload")]);
const cleanup: string[] = [];
afterEach(async () => { vi.restoreAllMocks(); await Promise.all(cleanup.splice(0).map(dir => rm(dir, { recursive: true, force: true }))); });

async function harness(configure: (...args: unknown[]) => unknown) {
  const dir = await mkdtemp("/tmp/aw-cap-model-");
  cleanup.push(dir);
  vi.spyOn(console, "info").mockImplementation(() => {});
  const order: string[] = [];
  const t3 = {
    configure: vi.fn(async (...args: unknown[]) => { order.push("configure"); await configure(...args); }),
    send: vi.fn(async () => { order.push("send"); return { queued: false, steered: false }; }),
    noteWatchRequest: vi.fn(),
  };
  const send = vi.fn().mockResolvedValue(undefined);
  const bridgeKey = await generateBridgeKeyPair(), watchKey = await generateBridgeKeyPair();
  const service = Object.create(BridgeService.prototype) as Record<string, unknown>;
  Object.assign(service, {
    t3, send, watchCaptures: new WatchCaptureAssembler(dir),
    turnReceipts: new TurnReceipts(join(dir, "receipts"), new CryptoBox("test-pair", bridgeKey.privateKeyMaterial,
      bridgeKey.publicKeyBase64, watchKey.publicKeyBase64)),
    keepChatWatched: vi.fn(), runBackgroundRefresh: vi.fn(),
  });
  const upload = (extra: Record<string, unknown>) => (service.handleWatchCapture as (p: unknown) => Promise<void>).call(service,
    watchPayloadSchema.parse({ version: 1, kind: "watch.capture.upload", requestId: "r1", captureId: "capture-model-1",
      chunkIndex: 0, chunkCount: 1, mediaType: "image/png", dataBase64: png.toString("base64"),
      sha256: createHash("sha256").update(png).digest("hex"), threadId: "t3:abc", ...extra }));
  return { t3, send, order, upload };
}

describe("model choice with a Watch capture", () => {
  it("switches the T3 chat's model before the capture is delivered", async () => {
    const h = await harness(vi.fn());
    await h.upload({ t3Selection: { instanceId: "codex", model: "m-1", effort: "high" } });
    expect(h.order).toEqual(["configure", "send"]);
    expect(h.t3.configure).toHaveBeenCalledWith("t3:abc", { instanceId: "codex", model: "m-1", effort: "high" });
  });

  it("sends nothing when the model is refused, and a corrected retry delivers", async () => {
    const h = await harness(vi.fn().mockRejectedValueOnce(new Error("unavailable")));
    await h.upload({ t3Selection: { instanceId: "codex", model: "gone" } });
    expect(h.t3.send).not.toHaveBeenCalled();
    expect(h.send).toHaveBeenLastCalledWith(expect.objectContaining({ kind: "watch.capture.error" }));
    await h.upload({});
    expect(h.t3.send).toHaveBeenCalledOnce();
  });

  it("refuses a model choice for a chat that is not a T3 chat", async () => {
    const h = await harness(vi.fn());
    await h.upload({ threadId: "dot:11111111111111111111111111111111", t3Selection: { instanceId: "codex", model: "m-1" } });
    expect(h.t3.configure).not.toHaveBeenCalled();
    expect(h.send).toHaveBeenLastCalledWith(expect.objectContaining({ kind: "watch.capture.error" }));
  });
});
