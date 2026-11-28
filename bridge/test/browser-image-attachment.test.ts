import { createHash, randomUUID } from "node:crypto";
import { EventEmitter } from "node:events";
import { readFileSync } from "node:fs";
import { chmod, mkdtemp, rm, writeFile } from "node:fs/promises";
import { join } from "node:path";
import vm from "node:vm";
import { afterEach, describe, expect, it, vi } from "vitest";
import { BrowserCloudObservers, browserDirectoryObservationSchema, browserObservationSchema } from "../src/browser-cloud-observer.js";
import { BridgeService } from "../src/bridge-service.js";
import { CryptoBox, generateBridgeKeyPair } from "../src/crypto-box.js";
import { TurnReceipts } from "../src/turn-receipts.js";
import { DesktopCloudTransport } from "../src/desktop-cloud-adapter.js";
import {
  autoCloudChatsEnabled,
  CLOUD_FRAME_BYTES,
  cloudImageAttachmentSchema,
  cloudMediaAttachmentSchema,
  cloudMediaChunkSchema,
  cloudOpenResultSchema,
  cloudSendResultSchema,
  cloudSendSchema,
  desktopCloudPairBinding,
  desktopCloudSocketPath,
  MAX_CLOUD_IMAGE_BYTES,
  type CloudImageAttachment,
  type CloudMediaAttachment,
  type CloudMediaChunk,
  type DesktopCloudConfig,
} from "../src/desktop-cloud-protocol.js";
import { BrowserSendNotSentError, DesktopCloudReceiver } from "../src/desktop-cloud-receiver.js";
import { nativeVoiceEventSchema } from "../src/native-dot-protocol.js";
import { WatchCaptureAssembler } from "../src/watch-capture.js";
import { validDotRouteDiagnostic } from "../../browser-receiver/dot-route-diagnostic.mjs";
import { openRefusal } from "../../browser-receiver/open-refusal.mjs";

const cleanup: (() => Promise<void>)[] = [];
afterEach(async () => {
  for (const fn of cleanup.splice(0).reverse()) await fn();
  vi.restoreAllMocks();
});

function makePng(byteLength = 32): Buffer {
  const buf = Buffer.alloc(byteLength, 0x11);
  Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0x00, 0x00, 0x00, 0x0d]).copy(buf, 0);
  return buf;
}

function makeJpeg(byteLength = 32): Buffer {
  const buf = Buffer.alloc(byteLength, 0x22);
  Buffer.from([0xff, 0xd8, 0xff, 0xe0, 0x00, 0x10, 0x4a, 0x46]).copy(buf, 0);
  return buf;
}

function makeMp4(byteLength = 64): Buffer {
  const buf = Buffer.alloc(byteLength, 0x33);
  Buffer.from("00000018667479706d7034320000000069736f6d6d703432", "hex").copy(buf, 0);
  return buf;
}

function buildAttachment(bytes: Buffer, overrides: Record<string, unknown> = {}): CloudImageAttachment {
  return {
    kind: "image",
    mimeType: "image/png",
    filename: "watch-capture-20261120-210000-test01.png",
    byteLength: bytes.byteLength,
    sha256: createHash("sha256").update(bytes).digest("hex"),
    dataBase64: bytes.toString("base64"),
    ...overrides,
  } as CloudImageAttachment;
}

describe("browser image and video attachment protocol and security", () => {
  it("enforces strict raster and MP4 allowlist, magic bytes, extension, filename, size and sha256", () => {
    const png = makePng();
    const jpg = makeJpeg();
    const mp4 = makeMp4();
    expect(cloudImageAttachmentSchema.safeParse(buildAttachment(png)).success).toBe(true);
    expect(
      cloudImageAttachmentSchema.safeParse(
        buildAttachment(jpg, { mimeType: "image/jpeg", filename: "watch-capture-20261120-210000-test02.jpg" }),
      ).success,
    ).toBe(true);
    expect(
      cloudMediaAttachmentSchema.safeParse({
        kind: "video",
        mimeType: "video/mp4",
        filename: "watch-capture-20261120-210000-clip01.mp4",
        byteLength: mp4.byteLength,
        sha256: createHash("sha256").update(mp4).digest("hex"),
        dataBase64: mp4.toString("base64"),
      }).success,
    ).toBe(true);

    const invalidCases = [
      buildAttachment(Buffer.from("<svg xmlns='x'></svg>"), { mimeType: "image/svg+xml", filename: "watch-capture-20261120-210000-s1.svg" }),
      buildAttachment(Buffer.from("<html><script>1</script></html>")),
      buildAttachment(jpg, { mimeType: "image/png" }),
      buildAttachment(png, { filename: "watch-capture-20261120-210000-test01.jpg" }),
      buildAttachment(png, { filename: "../watch-capture-20261120-210000-test01.png" }),
      buildAttachment(png, { sha256: "0".repeat(64) }),
      buildAttachment(png, { byteLength: png.byteLength + 1 }),
      buildAttachment(makePng(MAX_CLOUD_IMAGE_BYTES + 1)),
      {
        kind: "video",
        mimeType: "video/mp4",
        filename: "watch-capture-20261120-210000-badbrand.mp4",
        byteLength: 32,
        sha256: createHash("sha256").update(Buffer.from("000000186674797068746d6c0000000000000000000000000000000000000000", "hex")).digest("hex"),
        dataBase64: Buffer.from("000000186674797068746d6c0000000000000000000000000000000000000000", "hex").toString("base64"),
      },
      { ...buildAttachment(png), extra: "nope" },
    ];
    for (const bad of invalidCases) {
      expect(cloudMediaAttachmentSchema.safeParse(bad).success).toBe(false);
    }

    const baseSend = {
      version: 1,
      kind: "send",
      requestId: "req-1",
      threadId: "cloud-1",
      text: "[Watch screenshot]",
      expiresAt: Date.now() + 5000,
    };
    expect(cloudSendSchema.safeParse({ ...baseSend, attachment: buildAttachment(png) }).success).toBe(true);
    expect(cloudSendSchema.safeParse({ ...baseSend, attachment: { ...buildAttachment(png), sha256: "f".repeat(64) } }).success).toBe(false);
    expect(
      cloudMediaChunkSchema.safeParse({
        version: 1,
        kind: "send-media-chunk",
        transferId: randomUUID(),
        threadId: "cloud-1",
        chunkIndex: 0,
        chunkCount: 2,
        byteLength: mp4.byteLength,
        dataBase64: mp4.toString("base64"),
        expiresAt: Date.now() + 5000,
      }).success,
    ).toBe(true);
  });

  it("gates image and video dispatch on features and streams multi-chunk >450KB MP4 videos over Unix socket", async () => {
    const dir = await mkdtemp("/tmp/aw-img-");
    await chmod(dir, 0o700);
    cleanup.push(() => rm(dir, { recursive: true, force: true }));
    const cfgPath = join(dir, "desktop-cloud.json");
    const pairing = { pairId: "pair-1", bridgePublicKey: "bpub", watchPublicKey: "wpub" };
    const config: DesktopCloudConfig = {
      version: 1,
      enabled: true,
      capability: "c".repeat(64),
      pairBinding: desktopCloudPairBinding(pairing),
      targets: [{ hostId: "durable", threadId: "cloud-1", title: "Lumen", sendEnabled: true }],
      reconcileMs: 2_000,
    };
    await writeFile(cfgPath, JSON.stringify(config), { mode: 0o600 });

    const receiver = new DesktopCloudReceiver(pairing, async () => {}, vi.fn(), cfgPath, vi.fn());
    await receiver.start();
    cleanup.push(() => receiver.close());

    // Simulate an older host hello without send-image / send-video capability
    const { createConnection } = await import("node:net");
    const oldSocket = createConnection(desktopCloudSocketPath(cfgPath));
    cleanup.push(async () => { oldSocket.destroy(); });
    await new Promise<void>((res, rej) => { oldSocket.once("connect", res); oldSocket.once("error", rej); });
    const oldStreamId = randomUUID();
    oldSocket.write(`${JSON.stringify({ version: 1, kind: "hello", capability: config.capability, pairBinding: config.pairBinding, streamId: oldStreamId, features: ["resync-settings"] })}\n`);
    oldSocket.write(`${JSON.stringify({ version: 1, kind: "snapshot", id: "s1", streamId: oldStreamId, observedAt: Date.now(), snapshot: { threadId: "cloud-1", title: "Lumen", status: "idle", inputReady: true, messages: [] } })}\n`);
    await vi.waitFor(() => expect(receiver.sessions()[0]?.canAcceptDirectInput).toBe(true));
    expect(receiver.supportsSendImage()).toBe(false);
    expect(receiver.supportsSendVideo()).toBe(false);
    await expect(receiver.submitText("cloud-1", "req-old", "Hello", false, { attachment: buildAttachment(makePng()) })).rejects.toThrow(BrowserSendNotSentError);
    oldSocket.destroy();

    // Connect real DesktopCloudTransport announcing send-image and send-video
    const receivedAttachments: CloudMediaAttachment[] = [];
    const receivedChunks: CloudMediaChunk[] = [];
    const transport = new DesktopCloudTransport(
      config,
      desktopCloudSocketPath(cfgPath),
      vi.fn(),
      async (cmd) => {
        if (cmd.attachment) receivedAttachments.push(cmd.attachment);
        return { requestId: cmd.requestId, threadId: cmd.threadId, outcome: "accepted", messageId: "m1", message: "ok" };
      },
      undefined,
      undefined,
      undefined,
      undefined,
      (chunk) => {
        receivedChunks.push(chunk);
      },
    );
    cleanup.push(async () => { transport.close(); });
    transport.start();
    transport.snapshot({ threadId: "cloud-1", title: "Lumen", status: "idle", inputReady: true, messages: [] }, Date.now());
    await vi.waitFor(() => {
      expect(receiver.supportsSendImage()).toBe(true);
      expect(receiver.supportsSendVideo()).toBe(true);
    });

    const largePng = makePng(380_000);
    const largeAttachment = buildAttachment(largePng);
    const res = await receiver.submitText("cloud-1", "req-large", "[Watch screenshot]", false, { attachment: largeAttachment });
    expect(res.outcome).toBe("accepted");
    expect(receivedAttachments).toHaveLength(1);

    // Stream a 900 KB MP4 across 3 chunks (400 KB + 400 KB + 100 KB) followed by staged send command
    const bigMp4 = makeMp4(900_000);
    const transferId = randomUUID();
    const stagedVideo: CloudMediaAttachment = {
      kind: "video",
      stagedTransferId: transferId,
      chunkCount: 3,
      mimeType: "video/mp4",
      filename: "watch-capture-20261120-215440-clip20s.mp4",
      byteLength: bigMp4.byteLength,
      sha256: createHash("sha256").update(bigMp4).digest("hex"),
    };
    const videoRes = await receiver.submitText("cloud-1", "req-video-big", "[Watch screen recording · 18.0s]", false, {
      attachment: stagedVideo,
      mediaData: bigMp4,
    });
    expect(videoRes.outcome).toBe("accepted");
    expect(receivedChunks).toHaveLength(3);
    expect(receivedChunks.map(c => c.chunkIndex)).toEqual([0, 1, 2]);
    expect(receivedAttachments.at(-1)).toEqual(stagedVideo);

    const oversizedFrame = JSON.stringify({ version: 1, kind: "snapshot", id: "huge", streamId: randomUUID(), observedAt: Date.now(), snapshot: { threadId: "cloud-1", title: "x".repeat(CLOUD_FRAME_BYTES + 1024), status: "idle", inputReady: true, messages: [] } });
    expect(Buffer.byteLength(oversizedFrame)).toBeGreaterThan(CLOUD_FRAME_BYTES);
  });

  it("native host validates inline and multi-chunk MP4 attachments, keeps dataBase64 out of receipts, and blocks >900KB outbound commands", async () => {
    const source = readFileSync(new URL("../../browser-receiver/native-host.mjs", import.meta.url), "utf8").replace(/^import .* from .*;\n/gm, "");
    const manifest = { key: Buffer.from("fixture").toString("base64"), version: "0.3.96", content_scripts: [] };
    const extId = [...createHash("sha256").update(Buffer.from(manifest.key, "base64")).digest("hex").slice(0, 32)].map(c => String.fromCharCode(97 + parseInt(c, 16))).join("");
    const url = "https://chatgpt.com/dots/home";
    const input = new EventEmitter();
    const output: Record<string, unknown>[] = [];
    const persisted: unknown[] = [];
    let sendFn!: (cmd: Record<string, unknown>) => Promise<Record<string, unknown>>;
    let chunkFn!: (chunk: Record<string, unknown>) => void;
    class MockTransport {
      connected = true;
      constructor(
        _cfg: unknown,
        _p: unknown,
        _l: unknown,
        onSend: typeof sendFn,
        _onVoice?: unknown,
        _onLost?: unknown,
        _onOpen?: unknown,
        _onFeedback?: unknown,
        onMediaChunk?: typeof chunkFn,
      ) {
        sendFn = onSend;
        if (onMediaChunk) chunkFn = onMediaChunk;
      }
      start() {} close() {} reset() {} terminal() {} snapshot() {} directory() {} voiceEvent() {}
    }
    const timers: ReturnType<typeof setInterval>[] = [];
    const cfg = { version: 1, enabled: true, capability: "a".repeat(64), pairBinding: "b".repeat(64), targets: [{ hostId: "h", threadId: "dot:11111111111111111111111111111111", title: "Lumen", url, dotNamespace: "1".repeat(32), sendEnabled: true }], reconcileMs: 2000 };
    const ctx = {
      validDotRouteDiagnostic, openRefusal, eligibleRetirement: () => null,
      isUnprovenHistoryReceipt: (r: { result?: { outcome?: string; message?: string } }) => r?.result?.outcome === "accepted" && r.result.message === "Previously submitted message found in browser history.",
      QueueDraftArchive: class { entries: unknown[] = []; visible() { return []; } },
      Buffer, URL, Map, Set, Date: { now: () => Date.now() }, Promise, createHash,
      BrowserCloudObservers, browserObservationSchema, browserDirectoryObservationSchema, DesktopCloudTransport: MockTransport,
      autoCloudChatsEnabled, cloudSendResultSchema, cloudOpenResultSchema, nativeVoiceEventSchema,
      readDesktopCloudConfig: async () => cfg, desktopCloudConfigPath: () => "/fixture/cfg", desktopCloudSocketPath: () => "/fixture/sock",
      readPrivateJson: async () => null,
      writePrivateJson: async (_p: string, val: unknown) => { persisted.push(val); },
      readFileSync: () => JSON.stringify(manifest), writeFileSync: () => {}, renameSync: () => {}, appendFileSync: () => {},
      statSync: () => ({ size: 0 }), homedir: () => "/fixture", join: (...parts: string[]) => parts.join("/"),
      setTimeout, clearTimeout,
      setInterval: (fn: () => void, ms: number) => { const t = setInterval(fn, ms); timers.push(t); return t; },
      process: {
        argv: ["node", "fixture", `chrome-extension://${extId}/`], pid: 999, stdin: input, stderr: { write() {} },
        stdout: { write: (b: Buffer) => { output.push(JSON.parse(b.subarray(4).toString())); } },
        memoryUsage: () => ({ rss: 0 }),
        exit: (c: number) => { throw new Error(`exit ${c}`); },
      },
    };
    cleanup.push(async () => { for (const t of timers) clearInterval(t); });
    await vm.runInNewContext(`(async()=>{${source.replaceAll("import.meta.url", JSON.stringify("file:///fixture/native-host.mjs"))}})()`, ctx);
    const writeMsg = (val: unknown) => {
      const b = Buffer.from(JSON.stringify(val)), h = Buffer.alloc(4);
      h.writeUInt32LE(b.length);
      input.emit("data", Buffer.concat([h, b]));
    };
    writeMsg({ version: 1, kind: "observation", url, documentId: "00000000-0000-4000-8000-000000000001", observedAt: Date.now(), extractionMs: 0, visibility: "visible", blocked: false, inputReady: true, identity: "1".repeat(32), turns: [] });

    const png = makePng(64);
    const att = buildAttachment(png);
    const threadId = "dot:11111111111111111111111111111111";

    // Reject forged SVG before writing receipt or calling reply
    const badRes = await sendFn({ version: 1, kind: "send", requestId: "r-svg", threadId, text: "Hello", expiresAt: Date.now() + 5000, attachment: { ...att, mimeType: "image/svg+xml" } });
    expect(badRes).toMatchObject({ outcome: "rejected", notSent: true });
    expect(output.some(m => m.requestId === "r-svg")).toBe(false);

    // Reject command exceeding 900,000 byte native messaging cap
    const hugeRes = await sendFn({ version: 1, kind: "send", requestId: "r-huge", threadId, text: "x".repeat(350_000), expiresAt: Date.now() + 5000, attachment: buildAttachment(makePng(440_000)) });
    expect(hugeRes).toMatchObject({ outcome: "rejected", notSent: true });
    expect(output.some(m => m.requestId === "r-huge")).toBe(false);

    // Dispatch valid multi-chunk MP4 and verify SHA-256 across chunks
    const mp4 = makeMp4(500_000);
    const mp4Sha = createHash("sha256").update(mp4).digest("hex");
    const transferId = randomUUID();
    const c0 = mp4.subarray(0, 300_000);
    const c1 = mp4.subarray(300_000);
    chunkFn({ version: 1, kind: "send-media-chunk", transferId, threadId, chunkIndex: 0, chunkCount: 2, byteLength: c0.byteLength, dataBase64: c0.toString("base64"), expiresAt: Date.now() + 10000 });
    chunkFn({ version: 1, kind: "send-media-chunk", transferId, threadId, chunkIndex: 1, chunkCount: 2, byteLength: c1.byteLength, dataBase64: c1.toString("base64"), expiresAt: Date.now() + 10000 });
    expect(output.filter(m => m.kind === "send-media-chunk")).toHaveLength(2);

    const stagedAtt = {
      kind: "video",
      stagedTransferId: transferId,
      chunkCount: 2,
      mimeType: "video/mp4",
      filename: "watch-capture-20261120-215440-clip01.mp4",
      byteLength: mp4.byteLength,
      sha256: mp4Sha,
    };
    const okVideoPromise = sendFn({ version: 1, kind: "send", requestId: "r-vid-ok", threadId, text: "Clip", expiresAt: Date.now() + 5000, attachment: stagedAtt });
    await new Promise(r => setImmediate(r));
    writeMsg({ kind: "send-result", result: { requestId: "r-vid-ok", threadId, outcome: "accepted", messageId: "m-vid", message: "ok" } });
    await expect(okVideoPromise).resolves.toMatchObject({ outcome: "accepted" });

    // Replaying the same stagedTransferId again must fail because it was consumed once
    await expect(sendFn({ version: 1, kind: "send", requestId: "r-vid-replay", threadId, text: "Clip", expiresAt: Date.now() + 5000, attachment: stagedAtt }))
      .resolves.toMatchObject({ outcome: "rejected", notSent: true });

    // Persisted receipt must NOT contain dataBase64 anywhere
    const dump = JSON.stringify(persisted.at(-1));
    expect(dump).not.toContain(c0.toString("base64").slice(0, 32));
    expect(dump).not.toContain("dataBase64");

    // Uncertain Dot attachment send reconciles to accepted via textOnlyHash when the posted turn arrives in the next observation
    const uncText = "[Watch screen recording · 2.3s] (Build 308 · Home · 99 KB)";
    const uncPromise = sendFn({ version: 1, kind: "send", requestId: "r-dot-unc", threadId, text: uncText, expiresAt: Date.now() + 5000, attachment: att });
    await new Promise(r => setImmediate(r));
    writeMsg({ kind: "send-result", result: { requestId: "r-dot-unc", threadId, outcome: "uncertain", message: "Send was clicked but the posted message could not be verified. Check the chat before retrying." } });
    await expect(uncPromise).resolves.toMatchObject({ outcome: "uncertain" });
    writeMsg({
      version: 1,
      kind: "observation",
      url,
      documentId: "00000000-0000-4000-8000-000000000001",
      observedAt: Date.now(),
      extractionMs: 0,
      visibility: "visible",
      blocked: false,
      inputReady: true,
      identity: "1".repeat(32),
      turns: [{ id: "dot-cccccccccccccccccccccccccccccccc", role: "user", reply: uncText, completed: true, evidence: "response-actions-without-stop" }],
    });
    await new Promise(r => setImmediate(r));
    await expect(sendFn({ version: 1, kind: "send", requestId: "r-dot-unc", threadId, text: uncText, checkOnly: true, expiresAt: Date.now() + 5000 }))
      .resolves.toMatchObject({ outcome: "accepted", messageId: "dot-cccccccccccccccccccccccccccccccc" });
  });

  it("BridgeService.handleWatchCapture attaches browser images and videos, records Watch previews, and zeroes buffers", async () => {
    const dir = await mkdtemp("/tmp/aw-svc-");
    cleanup.push(() => rm(dir, { recursive: true, force: true }));
    const infoSpy = vi.spyOn(console, "info").mockImplementation(() => {});
    const assembler = new WatchCaptureAssembler(dir);
    let capturedBuffer: Buffer | null = null;
    const origAccept = assembler.acceptChunk.bind(assembler);
    vi.spyOn(assembler, "acceptChunk").mockImplementation(async (payload) => {
      const res = await origAccept(payload);
      if (res.complete) capturedBuffer = res.data;
      return res;
    });
    const threadId = "dot:11111111111111111111111111111111";
    const submitText = vi.fn().mockResolvedValue({ requestId: "req-svc-vid", threadId, outcome: "accepted", messageId: "dot-m1", message: "ok" });
    const send = vi.fn().mockResolvedValue(undefined);
    const service = Object.create(BridgeService.prototype) as Record<string, unknown>;
    const bridgeKey = await generateBridgeKeyPair(), watchKey = await generateBridgeKeyPair();
    const turnReceipts = new TurnReceipts(join(dir, "receipts"), new CryptoBox("test-pair", bridgeKey.privateKeyMaterial,
      bridgeKey.publicKeyBase64, watchKey.publicKeyBase64));
    Object.assign(service, {
      turnReceipts, watchCaptures: assembler,
      watchedThreadId: threadId,
      desktopCloud: {
        owns: () => true,
        supportsSendImage: () => true,
        supportsSendVideo: () => true,
        submitText,
        configuredDot: () => ({ title: "Lumen" }),
        snapshot: () => ({
          threadId,
          title: "Lumen",
          status: "idle",
          inputReady: true,
          messages: [
            {
              id: "dot-m1",
              turnId: "dot-m1",
              watchRequestId: "req-svc-vid",
              role: "user",
              kind: "message",
              text: "[Watch screen recording · 3.8s] (Build 308 · Home · 1 KB) — Smooth scroll",
              phase: "unknown",
              approvalId: null,
              canControl: false,
              resolved: true,
            },
          ],
        }),
      },
      keepChatWatched: vi.fn(),
      runBackgroundRefresh: vi.fn(),
      sendChatSnapshot: vi.fn(),
      send,
    });
    const mp4 = makeMp4(600_000);
    const sha256 = createHash("sha256").update(mp4).digest("hex");
    const upload = (p: unknown) => (service.handleWatchCapture as (p: unknown) => Promise<void>).call(service, p);
    const capture = {
      version: 1,
      kind: "watch.capture.upload",
      requestId: "req-svc-vid",
      captureId: "cap-svc-vid1",
      chunkIndex: 0,
      chunkCount: 1,
      mediaType: "video/mp4",
      dataBase64: mp4.toString("base64"),
      sha256,
      threadId,
      screen: "Home",
      buildCode: 308,
      durationMs: 3812,
      noteText: "Smooth scroll",
    };
    await upload(capture);

    expect(submitText).toHaveBeenCalledOnce();
    const [, reqId, text, , sel] = submitText.mock.calls[0]!;
    expect(reqId).toBe("req-svc-vid");
    expect(text).toContain("[Watch screen recording · 3.8s]");
    expect(text).not.toContain("File:");
    expect(sel.attachment).toMatchObject({
      kind: "video",
      chunkCount: 2,
      mimeType: "video/mp4",
      byteLength: 600_000,
      sha256,
    });
    expect(capturedBuffer).not.toBeNull();
    expect(capturedBuffer!.every(b => b === 0)).toBe(true);

    // cloudChatSnapshot now includes message.images for the Watch chat view
    const snap = await (service.cloudChatSnapshot as (t: string) => Promise<{ messages: Array<{ images?: Array<{ id: string; label: string }> }> }>).call(service, threadId);
    expect(snap.messages[0]?.images).toEqual([
      { id: expect.stringMatching(/^t3-image:[a-f0-9]{32}$/u), label: "Watch video · 3.8s", video: true },
    ]);

    const savedLog = infoSpy.mock.calls.map(c => String(c[0])).find(line => line.includes("watch.capture.saved")) ?? "";
    expect(savedLog).toContain('"attachedMedia":"video"');

    await upload({ ...capture, requestId: "check-after-ack-loss" });
    expect(submitText).toHaveBeenCalledOnce();
    expect(send).toHaveBeenLastCalledWith(expect.objectContaining({ kind: "watch.capture.ready", requestId: "check-after-ack-loss", threadId }));
    for (const destination of [null, undefined]) {
      await upload({ ...capture, captureId: randomUUID(), threadId: destination });
      expect(send).toHaveBeenLastCalledWith(expect.objectContaining({ kind: "watch.capture.ready", delivered: false, threadId: null }));
    }
    expect(submitText).toHaveBeenCalledOnce();
    const sendToT3 = vi.fn().mockResolvedValue({});
    Object.assign(service, { t3: { send: sendToT3 } });
    for (const action of ["queue", "steer"] as const) {
      const chosen = { ...capture, captureId: randomUUID(), threadId: "t3:test", followUpAction: action };
      await upload(chosen);
      expect(sendToT3).toHaveBeenLastCalledWith(chosen.threadId, expect.stringContaining("Watch screen recording"), { steer: action === "steer" });
      await upload({ ...chosen, requestId: randomUUID() });
      expect(send).toHaveBeenLastCalledWith(expect.objectContaining({ kind: "watch.capture.ready" }));
    }
    expect(sendToT3).toHaveBeenCalledTimes(2);
    const submitTurn = vi.fn();
    Object.assign(service, { config: { defaultCwd: "/tmp" }, appServer: { submitTurn, markHot: vi.fn() } });
    const cloud = service.desktopCloud as { owns: (id: string) => boolean };
    cloud.owns = (id: string) => id === threadId;
    for (const action of ["queue", "steer"] as const) {
      const chosen = { ...capture, captureId: randomUUID(), threadId: "codex-test", followUpAction: action };
      await upload(chosen);
      expect(submitTurn).toHaveBeenLastCalledWith(chosen.threadId, expect.stringContaining("Watch screen recording"),
        "/tmp", null, null, chosen.requestId, undefined, action);
    }
    const ambiguous = { ...capture, captureId: randomUUID() };
    submitText.mockRejectedValueOnce(new Error("No receipt from provider"));
    await upload(ambiguous);
    await upload({ ...ambiguous, requestId: "check-uncertain" });
    expect(submitText).toHaveBeenCalledTimes(2);
    expect(send).toHaveBeenLastCalledWith(expect.objectContaining({ kind: "watch.capture.error" }));
  });
});
