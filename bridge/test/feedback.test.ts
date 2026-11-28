import { chmod, mkdtemp, readFile, readdir, rm, writeFile } from "node:fs/promises";
import { join } from "node:path";
import { afterEach, describe, expect, it, vi } from "vitest";
import { AppServerClient } from "../src/app-server-client.js";
import { BridgeService } from "../src/bridge-service.js";
import { CryptoBox, generateBridgeKeyPair } from "../src/crypto-box.js";
import { DesktopCloudTransport } from "../src/desktop-cloud-adapter.js";
import { DesktopCloudReceiver } from "../src/desktop-cloud-receiver.js";
import { cloudFeedbackResultSchema, desktopCloudPairBinding, desktopCloudSocketPath, type CloudFeedback, type CloudFeedbackResult } from "../src/desktop-cloud-protocol.js";
import { TurnReceipts } from "../src/turn-receipts.js";

const threadId = "00000000-0000-4000-8000-000000000001", turnId = "00000000-0000-4000-8000-000000000002";
const itemId = `browser:${turnId}`;
const request = { version: 1 as const, kind: "feedback.submit" as const, requestId: "rating-1", threadId, turnId, itemId, rating: "liked" as const };
const message = { id: itemId, turnId, role: "assistant" as const, kind: "message" as const, text: "Exact response", phase: "final_answer" as const, approvalId: null, canControl: false as const, resolved: true as const };
const cleanups: Array<() => Promise<void>> = [];
afterEach(async () => { for (const close of cleanups.splice(0).reverse()) await close(); });
const accepted = (command: Pick<CloudFeedback, "requestId" | "threadId" | "turnId" | "itemId" | "rating">): CloudFeedbackResult => {
  const { requestId, threadId, turnId, itemId, rating } = command;
  return { requestId, threadId, turnId, itemId, rating, outcome: "accepted", message: "Provider accepted", upstream: { kind: "codex-turn-rating", httpStatus: 204 } };
};

async function receiverFixture(onFeedback: (command: CloudFeedback) => Promise<CloudFeedbackResult>, sendEnabled = true) {
  const dir = await mkdtemp("/tmp/aw-feedback-"); await chmod(dir, 0o700);
  cleanups.push(() => rm(dir, { force: true, recursive: true }));
  const pair = { pairId: "feedback-test", bridgePublicKey: "bridge", watchPublicKey: "watch" };
  const config = { version: 1 as const, enabled: true, capability: "b".repeat(64), pairBinding: desktopCloudPairBinding(pair),
    targets: [{ hostId: "durable" as const, threadId, title: "Feedback fixture", sendEnabled }], reconcileMs: 2000 };
  const path = join(dir, "cloud.json"); await writeFile(path, JSON.stringify(config), { mode: 0o600 });
  const receiver = new DesktopCloudReceiver(pair, vi.fn(), vi.fn(), path, vi.fn()); await receiver.start();
  cleanups.push(() => receiver.close());
  const transport = new DesktopCloudTransport(config, desktopCloudSocketPath(path), vi.fn(), undefined, undefined, undefined, undefined, onFeedback);
  cleanups.push(async () => { transport.close(); });
  transport.start(); transport.snapshot({ threadId, title: "Feedback fixture", status: "idle", inputReady: false, messages: [message] }, Date.now());
  await vi.waitFor(() => expect(receiver.snapshot(threadId).messages).toHaveLength(1));
  return { receiver, transport };
}

describe("confirmed browser response feedback", () => {
  it("rejects optimistic selection without provider proof and invalid HTTP acknowledgement", () => {
    const value = accepted(request);
    expect(cloudFeedbackResultSchema.safeParse(value).success).toBe(true);
    expect(cloudFeedbackResultSchema.safeParse({ ...value, upstream: undefined }).success).toBe(false);
    expect(cloudFeedbackResultSchema.safeParse({ ...value, upstream: { kind: "codex-turn-rating", httpStatus: 500 } }).success).toBe(false);
  });

  it.each(["liked", "disliked"] as const)("waits for an exact authenticated %s result even with a desktop draft", async rating => {
    let confirm!: (value: CloudFeedbackResult) => void;
    const onFeedback = vi.fn((_command: CloudFeedback) => new Promise<CloudFeedbackResult>(resolve => { confirm = resolve; }));
    const { receiver } = await receiverFixture(onFeedback);
    let settled = false;
    const task = receiver.submitFeedback(threadId, "rating-1", turnId, itemId, rating).then(() => { settled = true; });
    await vi.waitFor(() => expect(onFeedback).toHaveBeenCalledOnce());
    expect(settled).toBe(false);
    expect(onFeedback.mock.calls[0]?.[0]).toMatchObject({ kind: "feedback", browserItemId: itemId, itemId, turnId, rating });
    confirm(accepted({ ...request, rating })); await task;
    expect(settled).toBe(true);
  });

  it("never accepts a mismatched turn receipt or replays a disconnected command", async () => {
    const onFeedback = vi.fn(async (command: CloudFeedback) => accepted({ ...command, turnId: "other-turn" }));
    const { receiver, transport } = await receiverFixture(onFeedback);
    const task = receiver.submitFeedback(threadId, "rating-1", turnId, itemId, "liked");
    const rejected = expect(task).rejects.toThrow("disconnected");
    await vi.waitFor(() => expect(onFeedback).toHaveBeenCalledOnce());
    transport.close(); await rejected;
    expect(onFeedback).toHaveBeenCalledOnce();
  });

  it("requires opted-in write authority and the exact final message identity", async () => {
    const onFeedback = vi.fn(async (command: CloudFeedback) => accepted(command));
    const { receiver } = await receiverFixture(onFeedback);
    await expect(receiver.submitFeedback(threadId, "wrong-item", turnId, "wrong-item", "liked")).rejects.toThrow("exact response");
    await expect(receiver.submitFeedback(threadId, "wrong-turn", "wrong-turn", itemId, "liked")).rejects.toThrow("exact response");
    const disabled = await receiverFixture(onFeedback, false);
    await expect(disabled.receiver.submitFeedback(threadId, "disabled", turnId, itemId, "liked")).rejects.toThrow("Refresh");
    expect(onFeedback).not.toHaveBeenCalled();
  });

  it("maps legacy native item IDs only when the exact same-turn final text agrees", async () => {
    const onFeedback = vi.fn(async (command: CloudFeedback) => accepted(command));
    const { receiver } = await receiverFixture(onFeedback);
    await expect(receiver.submitFeedback(threadId, "bad-native", turnId, "native-item", "liked", { ...message, id: "native-item", text: "Other response" })).rejects.toThrow("exact response");
    await receiver.submitFeedback(threadId, "native", turnId, "native-item", "liked", { ...message, id: "native-item" });
    expect(onFeedback).toHaveBeenCalledWith(expect.objectContaining({ itemId: "native-item", browserItemId: itemId }));
  });
});

describe("local feedback upload", () => {
  function localClient(reply: unknown = { threadId: "upstream-feedback-receipt" }) {
    const client = new AppServerClient(new Set(), vi.fn(), vi.fn());
    const request = vi.fn().mockResolvedValue(reply);
    Object.assign(client, { request, chatCaches: new Map([[threadId, { messages: [message] }]]) });
    return { client, request };
  }
  it.each(["liked", "disliked"] as const)("requires the upload receipt and sends %s without logs or transcript", async rating => {
    const { client, request } = localClient(); await client.submitFeedback(threadId, turnId, itemId, rating);
    expect(request).toHaveBeenCalledExactlyOnceWith("feedback/upload", { classification: rating === "liked" ? "good_result" : "bad_result", threadId,
      includeLogs: false, tags: { turn_id: turnId, item_id: itemId, source: "agentic-wear" } });
  });
  it.each([undefined, null, {}, { threadId: "" }])("rejects a missing upload receipt (%j)", async response => {
    const { client, request } = localClient(null); request.mockResolvedValue(response);
    await expect(client.submitFeedback(threadId, turnId, itemId, "liked")).rejects.toThrow("no feedback upload receipt");
  });
  it("validates the exact assistant message before uploading", async () => {
    const { client, request } = localClient();
    await expect(client.submitFeedback(threadId, "other-turn", itemId, "liked")).rejects.toThrow("exact assistant response");
    await expect(client.submitFeedback(threadId, turnId, "other-item", "liked")).rejects.toThrow("exact assistant response");
    expect(request).not.toHaveBeenCalled();
  });
});

describe("bridge routing and durable feedback dispatch", () => {
  type Internals = { handleWatchPayload: (payload: unknown) => Promise<void>; handleAuthenticatedCommand: (payload: unknown) => Promise<void>; replayFeedbackReceipt: (payload: unknown) => Promise<void> };
  function service(cloud: boolean) {
    const target = Object.create(BridgeService.prototype) as Internals;
    const send = vi.fn().mockResolvedValue(undefined), browserFeedback = vi.fn().mockResolvedValue(undefined), localFeedback = vi.fn().mockResolvedValue(undefined);
    const feedbackProducers = new Map<string, { fingerprint: string }>();
    Object.assign(target, { send, feedbackProducers, desktopCloud: { owns: () => cloud, submitFeedback: browserFeedback }, cloudTextRoute: vi.fn().mockResolvedValue(null), appServer: { submitFeedback: localFeedback } });
    return { target, send, browserFeedback, localFeedback, feedbackProducers };
  }
  it.each([true, false])("routes cloud=%s feedback and accepts only after the chosen route finishes", async cloud => {
    const h = service(cloud), upload = cloud ? h.browserFeedback : h.localFeedback;
    let confirm!: () => void; upload.mockImplementation(() => new Promise<void>(resolve => { confirm = resolve; }));
    const task = h.target.handleWatchPayload(request); await vi.waitFor(() => expect(upload).toHaveBeenCalledOnce());
    expect(h.send).not.toHaveBeenCalled(); confirm(); await task;
    expect(h.send).toHaveBeenCalledWith(expect.objectContaining({ kind: "feedback.accepted", itemId, rating: "liked" }));
    expect(cloud ? h.localFeedback : h.browserFeedback).not.toHaveBeenCalled();
  });
  it("keeps the upstream acknowledgement wait out of the ordered voice heartbeat lane", async () => {
    const target = Object.create(BridgeService.prototype) as { onEnvelope: (value: unknown) => Promise<void> };
    const handleAuthenticatedCommand = vi.fn().mockResolvedValue(undefined);
    const runBackgroundRefresh = vi.fn<(task: () => Promise<void>) => void>();
    Object.assign(target, { crypto: { decrypt: async () => request }, replayGuard: { claim: async () => true }, handleAuthenticatedCommand, runBackgroundRefresh });
    await target.onEnvelope({ messageId: "envelope", sentAt: Date.now() });
    expect(runBackgroundRefresh).toHaveBeenCalledOnce(); expect(handleAuthenticatedCommand).not.toHaveBeenCalled();
    await runBackgroundRefresh.mock.calls[0]![0]();
    expect(handleAuthenticatedCommand).toHaveBeenCalledWith(request, expect.any(Number));
  });
  it("keeps provider failure as feedback.error", async () => {
    const h = service(true); h.browserFeedback.mockRejectedValue(new Error("Provider rejected this rating"));
    await h.target.handleWatchPayload(request);
    expect(h.send).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({ kind: "feedback.error", message: "Provider rejected this rating" }));
  });
  async function durableService(cloud = false) {
    const dir = await mkdtemp("/tmp/aw-feedback-receipts-"); cleanups.push(() => rm(dir, { recursive: true, force: true }));
    const bridge = await generateBridgeKeyPair(), watch = await generateBridgeKeyPair();
    const crypto = new CryptoBox("pair", bridge.privateKeyMaterial, bridge.publicKeyBase64, watch.publicKeyBase64);
    const ledger = new TurnReceipts(dir, crypto), h = service(cloud), sent: Array<Record<string, unknown>> = [];
    const relay = { sendToWatch: vi.fn().mockResolvedValue(undefined) };
    // Use the production send path: its durable receipt and encrypted reply are
    // part of the race, rather than manually finishing a mocked acknowledgement.
    Object.assign(h.target, { send: Reflect.get(BridgeService.prototype, "send"), turnReceipts: ledger,
      crypto: { encrypt: async (value: Record<string, unknown>) => { sent.push(value); return { encrypted: true }; } }, relay });
    return { ...h, ledger, crypto, dir, sent, relay };
  }

  it.each([false, true])("keeps matching duplicates pending until the original provider ACK, cloud=%s", async cloud => {
    const h = await durableService(cloud), upload = cloud ? h.browserFeedback : h.localFeedback;
    let releaseClaim!: () => void, confirm!: () => void;
    const claimReady = new Promise<void>(resolve => { releaseClaim = resolve; });
    const begin = h.ledger.begin.bind(h.ledger);
    const beginSpy = vi.spyOn(h.ledger, "begin").mockImplementation(async (id, payload) => { await claimReady; return begin(id, payload); });
    const getSpy = vi.spyOn(h.ledger, "get");
    upload.mockImplementation(() => new Promise<void>(resolve => { confirm = resolve; }));

    const first = h.target.handleAuthenticatedCommand(request);
    // Admission must be visible before the first durable-claim await. Neither
    // duplicate path may read a partially written claim or emit a pending error.
    expect(h.feedbackProducers.size).toBe(1);
    await h.target.handleAuthenticatedCommand(request);
    await h.target.replayFeedbackReceipt(request);
    expect(beginSpy).toHaveBeenCalledOnce(); expect(getSpy).not.toHaveBeenCalled();
    expect(h.sent).toEqual([]); expect(upload).not.toHaveBeenCalled();
    await expect(h.target.handleAuthenticatedCommand({ ...request, rating: "disliked" })).rejects.toThrow("reused with different content");
    await expect(h.target.replayFeedbackReceipt({ ...request, itemId: "other-item" })).rejects.toThrow("reused with different content");

    releaseClaim(); await vi.waitFor(() => expect(upload).toHaveBeenCalledOnce());
    expect((await h.ledger.get(request.requestId, request))?.response).toBeNull();
    await h.target.handleAuthenticatedCommand(request);
    await h.target.replayFeedbackReceipt(request);
    expect(h.sent).toEqual([]); expect(h.relay.sendToWatch).not.toHaveBeenCalled();

    confirm(); await first;
    expect(h.feedbackProducers.size).toBe(0);
    expect(h.sent).toEqual([expect.objectContaining({ kind: "feedback.accepted", requestId: request.requestId, itemId, rating: "liked" })]);
    expect(h.relay.sendToWatch).toHaveBeenCalledOnce(); expect(upload).toHaveBeenCalledOnce();
    expect((await h.ledger.get(request.requestId, request))?.response).toMatchObject({ kind: "feedback.accepted" });
    for (const file of await readdir(h.dir)) expect(await readFile(join(h.dir, file), "utf8")).not.toContain(itemId);
  });

  it("lets a producer that appears during an orphan receipt read deliver its own ACK", async () => {
    const h = await durableService();
    let readReceipt!: (value: null) => void, confirm!: () => void;
    vi.spyOn(h.ledger, "get").mockImplementationOnce(() => new Promise<null>(resolve => { readReceipt = resolve; }));
    h.localFeedback.mockImplementation(() => new Promise<void>(resolve => { confirm = resolve; }));
    const replay = h.target.replayFeedbackReceipt(request);
    const first = h.target.handleAuthenticatedCommand(request);
    await vi.waitFor(() => expect(h.localFeedback).toHaveBeenCalledOnce());
    readReceipt(null); await replay;
    expect(h.sent).toEqual([]);
    confirm(); await first;
    expect(h.sent).toEqual([expect.objectContaining({ kind: "feedback.accepted" })]);
    expect(h.localFeedback).toHaveBeenCalledOnce(); expect(h.feedbackProducers.size).toBe(0);
  });

  it("suppresses an orphan error if a live producer starts while encryption is pending", async () => {
    const h = await durableService();
    let releaseEncryption!: () => void, encryptionStarted!: () => void, confirm!: () => void;
    const encrypting = new Promise<void>(resolve => { encryptionStarted = resolve; });
    const encryptionReady = new Promise<void>(resolve => { releaseEncryption = resolve; });
    Object.assign(h.target, { crypto: { encrypt: async (value: Record<string, unknown>) => {
      if (value.kind === "feedback.error") { encryptionStarted(); await encryptionReady; }
      return { encrypted: true, kind: value.kind };
    } } });
    h.localFeedback.mockImplementation(() => new Promise<void>(resolve => { confirm = resolve; }));
    const replay = h.target.replayFeedbackReceipt(request); await encrypting;
    const first = h.target.handleAuthenticatedCommand(request);
    await vi.waitFor(() => expect(h.localFeedback).toHaveBeenCalledOnce());
    releaseEncryption(); await replay;
    expect(h.relay.sendToWatch).not.toHaveBeenCalled();
    confirm(); await first;
    expect(h.relay.sendToWatch).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({ kind: "feedback.accepted" }));
    expect(h.feedbackProducers.size).toBe(0);
  });

  it("reports an unfinished restart claim without self-waiting or uploading it again", async () => {
    const h = await durableService();
    await h.ledger.begin(request.requestId, request);
    Object.assign(h.target, { turnReceipts: new TurnReceipts(h.dir, h.crypto) });
    // This entry point registers its own producer before discovering the orphan.
    // The replay helper must distinguish that caller from another live upload.
    await h.target.handleAuthenticatedCommand(request);
    expect(h.sent).toEqual([expect.objectContaining({ kind: "feedback.error", message: expect.stringContaining("not confirmed") })]);
    expect(h.feedbackProducers.size).toBe(0);
    expect(h.localFeedback).not.toHaveBeenCalled(); expect(h.browserFeedback).not.toHaveBeenCalled();
    expect((await h.ledger.get(request.requestId, request))?.response).toBeNull();
    await expect(h.target.handleAuthenticatedCommand({ ...request, rating: "disliked" })).rejects.toThrow("reused with different content");
    expect(h.feedbackProducers.size).toBe(0);
  });

  it("replays the durable accepted receipt after restart without redispatching", async () => {
    const h = await durableService();
    await h.target.handleAuthenticatedCommand(request);
    expect(h.sent).toEqual([expect.objectContaining({ kind: "feedback.accepted" })]);
    Object.assign(h.target, { turnReceipts: new TurnReceipts(h.dir, h.crypto), feedbackProducers: new Map() });
    await h.target.handleAuthenticatedCommand(request);
    expect(h.localFeedback).toHaveBeenCalledOnce(); expect(h.sent).toHaveLength(2);
    expect(h.sent[1]).toEqual(h.sent[0]);
    await expect(h.target.replayFeedbackReceipt({ ...request, rating: "disliked" })).rejects.toThrow("reused with different content");
  });

  it("retires a failed producer and replays its persisted error without another upload", async () => {
    const h = await durableService(); h.localFeedback.mockRejectedValue(new Error("Provider refused this rating"));
    await h.target.handleAuthenticatedCommand(request);
    expect(h.feedbackProducers.size).toBe(0);
    expect(h.sent).toEqual([expect.objectContaining({ kind: "feedback.error", message: "Provider refused this rating" })]);
    await h.target.handleAuthenticatedCommand(request);
    expect(h.localFeedback).toHaveBeenCalledOnce(); expect(h.sent).toHaveLength(2);
    expect(h.sent[1]).toEqual(h.sent[0]);
  });
});
