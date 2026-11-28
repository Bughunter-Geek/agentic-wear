import { describe, expect, it, vi } from "vitest";
import { CloudRealtimeVoice, CloudVoiceRpcRejected, type CloudVoiceRpc } from "../src/cloud-realtime-voice.js";
import type { CompanionCloud } from "../src/cloud-voice-companion.js";

const target = "cloud-target", offer = "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111", answer = offer + "\r\na=answer";
const deferred = <T>() => { let resolve!: (value: T) => void, reject!: (reason: Error) => void;
  const promise = new Promise<T>((a, b) => { resolve = a; reject = b; }); return { promise, resolve, reject }; };
function setup() {
  const deliveries: Record<string, unknown>[] = [], calls: { method: string; params: Record<string, unknown> }[] = [];
  let notification: (method: string, params: unknown) => void = () => {}, disconnect = () => {};
  let startResult: (() => Promise<unknown>) | undefined, stopResult: (() => Promise<unknown>) | undefined;
  const close = vi.fn();
  const rpc: CloudVoiceRpc = { close, async request(method, params) {
    calls.push({ method, params });
    if (method === "thread/realtime/listVoices") return { voices: { v1: ["sol"], v2: [], defaultV1: "sol", defaultV2: null } };
    if (method === "thread/read" || method === "thread/resume") return { thread: { id: target } };
    if (method === "thread/realtime/start") return startResult?.() ?? {};
    if (method === "thread/realtime/stop") return stopResult?.() ?? {};
    throw Error("Unexpected RPC");
  } };
  const cloud = { owns: (id: string) => id === target, snapshot: () => ({ status: "idle", title: "Cloud", cloudModel: "unchanged", cloudEffort: { label: "High" } }) } as unknown as CompanionCloud;
  const factory = vi.fn(async (notify: typeof notification, lost: () => void) => { notification = notify; disconnect = lost; return rpc; });
  const voice = new CloudRealtimeVoice(cloud, factory, async value => { deliveries.push(value); });
  return { voice, rpc, calls, close, factory, deliveries,
    notify: (method: string, params: unknown) => notification(method, params), lost: () => disconnect(),
    startResult: (result: () => Promise<unknown>) => { startResult = result; }, stopResult: (result: () => Promise<unknown>) => { stopResult = result; } };
}
const flush = async () => { for (let i = 0; i < 12; i++) await Promise.resolve(); };

describe("native cloud voice candidate", () => {
  it("reads capability without creating, resuming, starting or preparing a call", async () => {
    const s = setup(); expect(s.factory).not.toHaveBeenCalled();
    const capability = await s.voice.capability(target);
    expect(capability).toMatchObject({ realtimeApiAvailable: true, entitlement: "unverified", task: { id: target, model: "unchanged", effort: "High" } });
    expect(s.calls.map(c => c.method)).toEqual(["thread/realtime/listVoices"]); expect(s.close).toHaveBeenCalledOnce();
  });
  it("attaches the exact cloud thread without changing model/settings or importing transcript text", async () => {
    const s = setup(); await s.voice.start("call-1", target, offer, "sol");
    expect(s.calls).toContainEqual({ method: "thread/resume", params: { threadId: target, excludeTurns: true } });
    expect(s.calls.find(c => c.method === "thread/realtime/start")?.params).toEqual({ threadId: target, realtimeSessionId: "call-1",
      transport: { type: "webrtc", sdp: offer }, voice: "sol", outputModality: "audio", version: "v3", includeStartupContext: true, flushTranscriptTailOnSessionEnd: true });
    expect(s.calls.some(c => /thread\/start|turn\/start|injectItems|appendText/.test(c.method))).toBe(false);
  });
  it("buffers early SDP until the call is accepted and sends it once", async () => {
    const s = setup(), gate = deferred<unknown>(); s.startResult(() => gate.promise);
    const start = s.voice.start("one", target, offer, "sol"); await flush();
    s.notify("thread/realtime/sdp", { threadId: target, sdp: answer }); await flush(); expect(s.deliveries).toHaveLength(0);
    gate.resolve({}); await start; s.notify("thread/realtime/sdp", { threadId: target, sdp: answer }); await flush();
    expect(s.deliveries).toEqual([{ version: 1, kind: "live.answer", callId: "one", sdp: answer }]);
  });
  it("ignores foreign thread/session events and stale stop IDs", async () => {
    const s = setup(); await s.voice.start("one", target, offer, "sol");
    s.notify("thread/realtime/sdp", { threadId: "other", sdp: answer });
    s.notify("thread/realtime/closed", { threadId: target, sessionId: "other" });
    await s.voice.stop("stale"); await flush(); expect(s.voice.active).toBe(true); expect(s.deliveries).toHaveLength(0);
    expect(s.calls.some(c => c.method.endsWith("/stop"))).toBe(false);
  });
  it("deduplicates repeated start commands", async () => {
    const s = setup(), gate = deferred<unknown>(); s.startResult(() => gate.promise);
    const first = s.voice.start("one", target, offer, "sol"); await flush();
    const repeat = s.voice.start("one", target, offer, "sol"); gate.resolve({}); await Promise.all([first, repeat]);
    expect(s.calls.filter(c => c.method === "thread/realtime/start")).toHaveLength(1);
    await expect(s.voice.start("two", target, offer, "sol")).rejects.toThrow("Another cloud voice call");
  });
  it("does not start after cancellation during connection", async () => {
    const s = setup(), gate = deferred<CloudVoiceRpc>(); s.factory.mockImplementationOnce(async () => gate.promise);
    const starting = s.voice.start("one", target, offer, "sol").catch(e => e as Error);
    const stopping = s.voice.stop("one"); gate.resolve(s.rpc); await starting; await stopping;
    expect(s.calls).toHaveLength(0); expect(s.voice.active).toBe(false);
  });
  it("retains uncertainty after a lost start acknowledgement and never falls back or resends", async () => {
    const s = setup(); s.startResult(async () => { throw Error("connection lost"); });
    await expect(s.voice.start("one", target, offer, "sol")).rejects.toThrow("connection lost");
    expect(s.voice.active).toBe(true); await expect(s.voice.start("two", target, offer, "sol")).rejects.toThrow();
    await expect(s.voice.start("one", target, offer, "sol")).rejects.toThrow("uncertain");
    await expect(s.voice.stop("one")).rejects.toThrow("uncertain");
    expect(s.calls.filter(c => c.method === "thread/realtime/start")).toHaveLength(1);
    expect(s.calls.some(c => c.method === "thread/realtime/stop")).toBe(false);
  });
  it("releases a definitely unsupported call without stopping another client", async () => {
    const s = setup(); s.startResult(async () => { throw new CloudVoiceRpcRejected(-32601); });
    await expect(s.voice.start("one", target, offer, "sol")).rejects.toThrow();
    expect(s.voice.active).toBe(false); expect(s.close).toHaveBeenCalledOnce();
    expect(s.calls.some(c => c.method === "thread/realtime/stop")).toBe(false);
  });
  it("keeps ambiguous internal server failures fenced", async () => {
    const s = setup(); s.startResult(async () => { throw new CloudVoiceRpcRejected(-32603); });
    await expect(s.voice.start("one", target, offer, "sol")).rejects.toThrow(); expect(s.voice.active).toBe(true);
  });
  it("can end an accepted call and immediately start a second call", async () => {
    const s = setup(); await s.voice.start("one", target, offer, "sol"); await s.voice.stop("one");
    await s.voice.start("two", target, offer, "sol"); await s.voice.stop("one");
    expect(s.voice.owns("two")).toBe(true); expect(s.calls.filter(c => c.method === "thread/realtime/stop")).toHaveLength(1);
  });
  it("does not repeat an uncertain stop", async () => {
    const s = setup(); s.stopResult(async () => { throw Error("lost stop acknowledgement"); });
    await s.voice.start("one", target, offer, "sol"); await expect(s.voice.stop("one")).rejects.toThrow();
    await expect(s.voice.stop("one")).rejects.toThrow("not confirmed");
    expect(s.calls.filter(c => c.method === "thread/realtime/stop")).toHaveLength(1);
    s.notify("thread/realtime/closed", { threadId: target }); await flush(); expect(s.voice.active).toBe(false);
  });
  it("does not approve or execute native requests and keeps raw server errors out of Watch messages", async () => {
    const s = setup(); await s.voice.start("one", target, offer, "sol");
    s.notify("agenticWear/cloudActionRequired", {}); s.notify("thread/realtime/error", { threadId: target, message: "secret-internal-content" });
    await flush(); expect(s.deliveries).toHaveLength(2); expect(JSON.stringify(s.deliveries)).not.toContain("secret-internal-content");
    expect(s.calls).toHaveLength(4);
  });
  it("accepts a native closed event even if its stop response is lost", async () => {
    const s = setup(), gate = deferred<unknown>(); s.stopResult(() => gate.promise);
    await s.voice.start("one", target, offer, "sol");
    const stopping = s.voice.stop("one"); await flush();
    s.notify("thread/realtime/closed", { threadId: target }); await flush();
    gate.reject(Error("lost acknowledgement")); await stopping;
    expect(s.voice.active).toBe(false);
    expect(s.deliveries.filter(d => d.kind === "live.closed")).toHaveLength(1);
  });
  it("checks current native model and effort after resume without submitting overrides", async () => {
    const s = setup(), original = s.rpc.request.bind(s.rpc);
    vi.spyOn(s.rpc, "request").mockImplementation(async (method, params) => {
      const value = await original(method, params) as Record<string, unknown>;
      if (method === "thread/read") return { thread: { id: target, model: "selected-model", reasoningEffort: "high" } };
      if (method === "thread/resume") return { ...value, model: "selected-model", reasoningEffort: "high" };
      return value;
    });
    await s.voice.start("one", target, offer, "sol");
    expect(s.calls.find(c => c.method === "thread/resume")?.params).toEqual({ threadId: target, excludeTurns: true });
  });
  it("does not start voice when resume returns a different model or effort", async () => {
    const s = setup(), original = s.rpc.request.bind(s.rpc);
    vi.spyOn(s.rpc, "request").mockImplementation(async (method, params) => {
      const value = await original(method, params) as Record<string, unknown>;
      if (method === "thread/read") return { thread: { id: target, model: "selected-model", reasoningEffort: "high" } };
      if (method === "thread/resume") return { ...value, model: "different", reasoningEffort: "low" };
      return value;
    });
    await expect(s.voice.start("one", target, offer, "sol")).rejects.toThrow("settings changed");
    expect(s.calls.some(c => c.method === "thread/realtime/start")).toBe(false); expect(s.voice.active).toBe(false);
  });
});
