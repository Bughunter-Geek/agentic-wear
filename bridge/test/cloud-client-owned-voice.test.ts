import { expect, it, vi } from "vitest";
import { ClientOwnedCloudVoice } from "../src/cloud-client-owned-voice.js";
import type { CloudVoiceRpc, CloudVoiceRpcFactory } from "../src/cloud-realtime-voice.js";
import { CloudVoiceRpcRejected } from "../src/cloud-realtime-voice.js";
import type { CloudVoiceActions } from "../src/cloud-voice-actions.js";
import type { CompanionCloud } from "../src/cloud-voice-companion.js";
import type { CreateCloudCall } from "../src/cloud-call-transport.js";

const target = "01a15d95-6cc0-76d3-bdac-2c9475c0e026", id = "11111111-1111-4111-8111-111111111111";
const sdp = "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111";
const healthy = { seq: 1, peerState: "connected", iceState: "connected", channelState: "open" } as const;
const flush = () => new Promise<void>(resolve => setImmediate(resolve));
function setup() {
  let notify: (method: string, params: unknown) => void = () => {};
  let serverRequest: (id: number, method: string, params: unknown) => void = () => {};
  let resumedModel = "native-terra", readModel = "native-terra";
  let selection: { model: string; effort: string; sourceId: string; observedAt: number } | null = { model: "GPT-6.1 Terra", effort: "high", sourceId: "page", observedAt: 100 };
  const deliver = vi.fn(async (_value: unknown) => {}), submit = vi.fn();
  const actions = { event: vi.fn(), close: vi.fn() };
  const approvals = { attachVoiceTurn: vi.fn(() => actions) };
  const cloud = { owns: () => true, snapshot: () => ({ status: "idle", title: "Bark" }), submitText: submit } as unknown as CompanionCloud;
  const request = vi.fn(async (method: string, _params: Record<string, unknown>): Promise<unknown> => {
    if (method === "thread/read") return { thread: { id: target, model: readModel, reasoningEffort: "high" } };
    if (method === "thread/resume") return { thread: { id: target }, model: resumedModel, reasoningEffort: "high" };
    if (method === "thread/realtime/listVoices") return { voices: { v1: ["sol"], v2: ["marin"], defaultV1: "sol", defaultV2: "marin" } };
    if (method === "model/list") return { data: [{ model: "native-terra", displayName: "GPT-6.1 Terra", supportedReasoningEfforts: [{ reasoningEffort: "high" }] }], nextCursor: null };
    return {};
  });
  const rpc: CloudVoiceRpc = { identity: "account", request, close: vi.fn() };
  const factory: CloudVoiceRpcFactory = async (n, _d, r) => { notify = n; serverRequest = (id, method, params) => r?.(id, method, params); return rpc; };
  const create = vi.fn<CreateCloudCall>(async offer => { offer.beforeDispatch?.(); return { callId: "rtc_native", sdp }; });
  const voice = new ClientOwnedCloudVoice(cloud, factory, create, approvals as unknown as CloudVoiceActions, () => selection, deliver);
  const emit = async (method: string, params: Record<string, unknown> = {}) => { notify(method, { threadId: target, ...params }); await flush(); };
  return { voice, create, request, deliver, rpc, approvals, actions, submit, emit, serverRequest: (...args: Parameters<typeof serverRequest>) => serverRequest(...args),
    selection: (value: typeof selection) => { selection = value; }, readModel: (value: string) => { readModel = value; }, resumedModel: (value: string) => { resumedModel = value; },
    start: () => voice.start(id, target, sdp, "sol") };
}
it("capability is read-only and never creates a call", async () => {
  const f = setup(); expect(await f.voice.capability(target)).toMatchObject({ requiresHostReady: true, nativeCloudVoice: true });
  expect(f.create).not.toHaveBeenCalled(); expect(f.request.mock.calls.map(c => c[0])).toEqual(["thread/realtime/listVoices"]);
});
it("attaches the created call to the selected thread without model overrides or transcript dispatch", async () => {
  const f = setup(); await f.start();
  expect(f.create).toHaveBeenCalledOnce(); expect(f.create.mock.calls[0]![0]).toMatchObject({ threadId: target, voice: "sol", model: "native-terra", effort: "high" });
  const attached = f.request.mock.calls.find(c => c[0] === "thread/realtime/start")![1];
  expect(attached).toMatchObject({ threadId: target, transport: { type: "existingCall", callId: "rtc_native" }, realtimeSessionId: id });
  expect(attached).not.toHaveProperty("model"); expect(attached).not.toHaveProperty("reasoningEffort");
  await f.emit("thread/realtime/transcript/done", { role: "user", text: "hello" });
  await f.emit("thread/realtime/transcript/done", { role: "assistant", text: "hello back" });
  expect(f.submit).not.toHaveBeenCalled(); expect(f.request.mock.calls.some(c => ["turn/start", "thread/realtime/appendSpeech"].includes(c[0]))).toBe(false);
  await f.voice.stop(id);
});
it("keeps the Watch microphone gated until native initialization and healthy media both exist", async () => {
  const f = setup(); await f.start(); await f.voice.transport(id, healthy);
  expect(f.deliver.mock.calls.some(([v]) => (v as {kind:string}).kind === "live.ready")).toBe(false);
  await f.emit("thread/realtime/started", { realtimeSessionId: "foreign" });
  expect(f.deliver.mock.calls.some(([v]) => (v as {kind:string}).kind === "live.ready")).toBe(false);
  await f.emit("thread/realtime/started", { realtimeSessionId: id });
  await f.voice.transport(id, { ...healthy, seq: 2 });
  expect(f.deliver.mock.calls.filter(([v]) => (v as {kind:string}).kind === "live.ready")).toHaveLength(1);
  await f.voice.stop(id);
});
it("does not infer readiness from an SDP or native start acknowledgement alone", async () => {
  const f = setup(); await f.start(); await f.emit("thread/realtime/started", { sessionId: id });
  await f.voice.transport(id, { ...healthy, peerState: "connecting" });
  expect(f.deliver.mock.calls.some(([v]) => (v as {kind:string}).kind === "live.ready")).toBe(false);
  await f.voice.stop(id);
});
it("duplicates one start without another call or sideband request", async () => {
  const f = setup(); await Promise.all([f.start(), f.start()]);
  expect(f.create).toHaveBeenCalledOnce(); expect(f.request.mock.calls.filter(c => c[0] === "thread/realtime/start")).toHaveLength(1);
  await f.voice.stop(id);
});
it("rejects a conflicting selected model before creating audio", async () => {
  const f = setup(); f.resumedModel("other"); await expect(f.start()).rejects.toThrow("settings disagree");
  expect(f.create).not.toHaveBeenCalled(); expect(f.voice.active).toBe(false);
});
it("reconciles stale thread metadata only with the exact fresh selected catalog entry", async () => {
  const f = setup(); f.readModel("old"); await f.start(); expect(f.create).toHaveBeenCalledOnce(); await f.voice.stop(id);
});
it("also checks the visible choice when native read and resume agree", async () => {
  const f = setup(); f.selection({ model: "Other", effort: "low", sourceId: "page", observedAt: 100 });
  await expect(f.start()).rejects.toThrow("settings disagree"); expect(f.create).not.toHaveBeenCalled();
});
it("rejects a changed selection between call creation and attachment without a sideband start", async () => {
  const f = setup(); f.create.mockImplementation(async o => { o.beforeDispatch?.(); f.selection(null); return { callId: "rtc_native", sdp }; });
  await expect(f.start()).rejects.toThrow("settings changed");
  expect(f.request.mock.calls.some(c => c[0] === "thread/realtime/start")).toBe(false); expect(f.voice.active).toBe(false);
});
it("keeps an uncertain sideband fenced and never blindly sends stop against the selected thread", async () => {
  const f = setup(), original = f.request.getMockImplementation()!;
  f.request.mockImplementation(async (method, params) => { if (method === "thread/realtime/start") throw Error("lost acknowledgement"); return original(method, params); });
  await expect(f.start()).rejects.toThrow("lost acknowledgement"); await expect(f.voice.stop(id)).rejects.toThrow("unconfirmed");
  await expect(f.voice.start("22222222-2222-4222-8222-222222222222", target, sdp, "sol")).rejects.toThrow("awaiting confirmation");
  expect(f.request.mock.calls.some(c => c[0] === "thread/realtime/stop")).toBe(false);
  await f.voice.close().catch(() => undefined);
});
it("permission adapters follow exact observed turns and never own the whole voice socket", async () => {
  const f = setup(); await f.start();
  await f.emit("turn/started", { threadId: "foreign", turn: { id: "foreign" } }); expect(f.approvals.attachVoiceTurn).not.toHaveBeenCalled();
  await f.emit("turn/started", { turn: { id: "turn" } });
  expect(f.approvals.attachVoiceTurn).toHaveBeenCalledExactlyOnceWith(target, "turn", f.rpc);
  f.serverRequest(7, "mcpServer/elicitation/request", { threadId: target, turnId: "turn" }); await flush();
  expect(f.actions.event).toHaveBeenCalledWith(expect.objectContaining({ id: 7 }));
  await f.emit("turn/completed", { turn: { id: "turn" } }); expect(f.actions.close).toHaveBeenCalledOnce(); expect(f.rpc.close).not.toHaveBeenCalled();
  await f.voice.stop(id); expect(f.rpc.close).toHaveBeenCalledOnce();
});
it("ignores foreign call closure and accepts only the owned native session closure", async () => {
  const f = setup(); await f.start(); await f.emit("thread/realtime/closed", { sessionId: "foreign" }); expect(f.voice.active).toBe(true);
  await f.emit("thread/realtime/closed", { sessionId: id }); expect(f.voice.active).toBe(false);
});
it("a canceled creation never attaches or unmutes and permits a later explicit call", async () => {
  const f = setup(); let resolve!: (value: { callId: string; sdp: string }) => void;
  f.create.mockImplementationOnce(() => new Promise(r => { resolve = r; }));
  const starting = f.start(); const failed = expect(starting).rejects.toThrow("cancelled");
  await vi.waitFor(() => expect(f.create).toHaveBeenCalledOnce());
  const stopping = f.voice.stop(id); resolve({ callId: "rtc_cancelled", sdp }); await failed; await stopping;
  expect(f.request.mock.calls.some(c => c[0] === "thread/realtime/start")).toBe(false);
  expect(f.deliver.mock.calls.some(([v]) => (v as {kind:string}).kind === "live.ready")).toBe(false);
  await f.start(); expect(f.create).toHaveBeenCalledTimes(2); await f.voice.stop(id);
});
it("cancellation during native attachment waits for its exact acknowledgement then stops it once", async () => {
  const f = setup(), original = f.request.getMockImplementation()!; let resolve!: (value: unknown) => void;
  f.request.mockImplementation((method, params) => method === "thread/realtime/start" ? new Promise(r => { resolve = r; }) : original(method, params));
  const starting = f.start(); await vi.waitFor(() => expect(resolve).toBeTypeOf("function"));
  const stopping = f.voice.stop(id); resolve({}); await starting; await stopping;
  expect(f.request.mock.calls.filter(c => c[0] === "thread/realtime/stop")).toHaveLength(1);
  expect(f.deliver.mock.calls.some(([v]) => (v as {kind:string}).kind === "live.ready")).toBe(false);
});
it("a definite native method rejection releases the failed startup without stopping a foreign session", async () => {
  const f = setup(), original = f.request.getMockImplementation()!; let reject = true;
  f.request.mockImplementation((method, params) => method === "thread/realtime/start" && reject ? Promise.reject(new CloudVoiceRpcRejected(-32602)) : original(method, params));
  await expect(f.start()).rejects.toThrow("rejected"); expect(f.voice.active).toBe(false);
  expect(f.request.mock.calls.some(c => c[0] === "thread/realtime/stop")).toBe(false);
  reject = false; await f.start(); await f.voice.stop(id);
});
it("initialization with exact session identity establishes stop ownership after a lost acknowledgement, but not Watch readiness", async () => {
  const f = setup(), original = f.request.getMockImplementation()!;
  f.request.mockImplementation(async (method, params) => {
    if (method === "thread/realtime/start") { await f.emit("thread/realtime/started", { sessionId: id }); throw Error("lost acknowledgement"); }
    return original(method, params);
  });
  await expect(f.start()).rejects.toThrow("lost acknowledgement"); await f.voice.transport(id, healthy);
  expect(f.deliver.mock.calls.some(([v]) => (v as {kind:string}).kind === "live.ready")).toBe(false);
  await f.voice.stop(id); expect(f.request.mock.calls.filter(c => c[0] === "thread/realtime/stop")).toHaveLength(1);
});
it("buffers an early permission until its exact turn arrives and ignores completed-turn replays", async () => {
  const f = setup(); await f.start();
  f.serverRequest(7, "mcpServer/elicitation/request", { threadId: target, turnId: "turn" }); await flush();
  expect(f.actions.event).not.toHaveBeenCalled();
  await f.emit("turn/started", { turn: { id: "turn" } });
  expect(f.actions.event).toHaveBeenCalledWith(expect.objectContaining({ id: 7 }));
  await f.emit("turn/completed", { turn: { id: "turn" } });
  await f.emit("turn/started", { turn: { id: "turn" } });
  expect(f.approvals.attachVoiceTurn).toHaveBeenCalledOnce(); await f.voice.stop(id);
});
it("diagnoses transport events once across queue replay and excludes foreign calls", async () => {
  const log = vi.spyOn(console, "info").mockImplementation(() => {});
  const f = setup();
  try {
    await f.start();
    await f.emit("thread/realtime/transcript/done", { sessionId: "foreign", role: "user", text: "private" });
    f.serverRequest(7, "mcpServer/elicitation/request", { threadId: target, turnId: "turn" }); await flush();
    await f.emit("turn/started", { turn: { id: "turn" } });
    await f.voice.stop(id);
    const rows = log.mock.calls.map(([v]) => JSON.parse(String(v)) as Record<string, unknown>);
    expect(rows.filter(r => r.event === "permission.received")).toHaveLength(1);
    expect(rows.filter(r => r.event === "transcript.user.done")).toHaveLength(0);
    expect(rows.filter(r => r.message === "cloud.voice.native.diagnostic.summary")).toHaveLength(1);
    expect(JSON.stringify(rows)).not.toContain("private");
  } finally { log.mockRestore(); await f.voice.close(); }
});
