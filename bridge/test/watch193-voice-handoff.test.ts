import { afterEach, describe, expect, it, vi } from "vitest";
import { BridgeService } from "../src/bridge-service.js";

const offer = "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111";
const tick = async () => { for (let i = 0; i < 12; i++) await Promise.resolve(); };
function fixture(capability?: () => Promise<unknown>) {
  let active: string | null = "old";
  const service = Object.create(BridgeService.prototype) as Record<string, unknown>;
  const start = vi.fn(async (id: string) => {
    if (active === id) return;
    if (active) throw new Error("Another live voice call is active. End it before reconnecting.");
    active = id;
  });
  const stop = vi.fn(async (id: string) => { if (active === id) active = null; });
  const send = vi.fn(async () => {});
  Object.assign(service, {
    appServer: { realtimeVoiceCapability: vi.fn(capability ?? (async () => ({ realtimeApiAvailable: true, voices: { v1: ["sol"] } }))) },
    desktopCloud: { configuredDot: () => null, owns: () => false },
    nativeDotVoice: { active: false, owns: () => false }, cloudVoice: { active: false, owns: () => false },
    liveVoice: { get active() { return active !== null; }, owns: (id: string) => active === id, tracks: (id: string) => active === id, start, stop },
    liveApprovalViewInstance: { forget: vi.fn() }, sendChatSnapshot: vi.fn(async () => {}), send,
  });
  const command = (payload: object) => (service.handleAuthenticatedCommand as (payload: object) => Promise<void>).call(service, payload);
  const begin = (id = "new") => command({ version: 1, kind: "live.start", requestId: `start-${id}`, callId: id, threadId: "task", sdp: offer, voice: "sol" });
  const end = (id: string) => command({ version: 1, kind: "live.stop", requestId: `stop-${id}`, callId: id });
  return { begin, end, start, stop, send, get active() { return active; } };
}
afterEach(() => vi.useRealTimers());
describe("Watch 193 immediate call handoff", () => {
  it("waits for the old explicit stop without blocking it, then starts the new call once", async () => {
    vi.useFakeTimers(); const f = fixture();
    await f.begin(); expect(f.send).not.toHaveBeenCalled(); expect(f.active).toBe("old");
    await f.end("old"); await vi.advanceTimersByTimeAsync(100); await tick();
    expect(f.start).toHaveBeenCalledOnce(); expect(f.active).toBe("new");
    expect(f.send).not.toHaveBeenCalledWith(expect.objectContaining({ kind: "live.error" }));
  });
  it("never ends an active call when no matching stop arrives", async () => {
    vi.useFakeTimers(); const f = fixture(); await f.begin();
    await vi.advanceTimersByTimeAsync(6_000); await tick();
    expect(f.active).toBe("old"); expect(f.stop).not.toHaveBeenCalled(); expect(f.start).not.toHaveBeenCalled();
    expect(f.send).toHaveBeenCalledWith(expect.objectContaining({ kind: "live.error", callId: "new" }));
  });
  it("does not start a queued call that was cancelled before the old call ended", async () => {
    vi.useFakeTimers(); const f = fixture(); await f.begin(); await f.end("new");
    expect(f.active).toBe("old"); await f.end("old"); await vi.advanceTimersByTimeAsync(6_000); await tick();
    expect(f.start).not.toHaveBeenCalled(); expect(f.active).toBeNull();
  });
  it("ignores a late start whose explicit stop arrived first", async () => {
    vi.useFakeTimers(); const f = fixture(); await f.end("new"); await f.begin();
    expect(f.active).toBe("old"); expect(f.start).not.toHaveBeenCalled();
    expect(f.send).toHaveBeenCalledWith(expect.objectContaining({ kind: "live.closed", callId: "new" }));
  });
  it("does not start a queued call cancelled while the local capability is loading", async () => {
    vi.useFakeTimers(); let resolve!: (value: unknown) => void;
    const f = fixture(() => new Promise(r => { resolve = r; }));
    await f.begin(); await f.end("old"); await vi.advanceTimersByTimeAsync(100); await tick();
    await f.end("new"); resolve({ realtimeApiAvailable: true, voices: { v1: ["sol"] } }); await tick();
    expect(f.start).not.toHaveBeenCalled(); expect(f.active).toBeNull();
  });
});

function browserFixture(route: "cloud" | "dot") {
  let active: string | null = "old";
  const service = Object.create(BridgeService.prototype) as Record<string, unknown>;
  const start = vi.fn(async (id: string) => { if (active) throw new Error("busy"); active = id; });
  const stop = vi.fn(async (id: string) => { if (active === id) active = null; });
  const voice = { get active() { return active !== null; }, owns: (id: string) => active === id, start, stop };
  const inactive = { active: false, owns: () => false, stop: vi.fn(async () => {}) };
  const send = vi.fn(async () => {});
  Object.assign(service, { desktopCloud: { configuredDot: () => route === "dot" ? { title: "Dot" } : null, owns: () => route === "cloud" },
    liveVoice: { ...inactive, tracks: () => false }, cloudVoice: route === "cloud" ? voice : inactive,
    nativeDotVoice: route === "dot" ? voice : inactive, liveApprovalViewInstance: { forget: vi.fn() }, send });
  const command = (payload: object) => (service.handleAuthenticatedCommand as (payload: object) => Promise<void>).call(service, payload);
  const begin = (id: string) => command({ version: 1, kind: "live.start", requestId: `start-${id}`, callId: id, threadId: "task", sdp: offer, voice: "sol" });
  const end = (id: string) => command({ version: 1, kind: "live.stop", requestId: `stop-${id}`, callId: id });
  return { begin, end, start, stop, send, get active() { return active; } };
}
describe("Watch 193 cloud and Dot handoff", () => {
  it.each(["cloud", "dot"] as const)("waits for the %s call's explicit stop before a new start", async route => {
    vi.useFakeTimers(); const f = browserFixture(route);
    await f.begin("new"); expect(f.active).toBe("old"); expect(f.start).not.toHaveBeenCalled();
    await f.end("old"); await vi.advanceTimersByTimeAsync(100); await tick();
    expect(f.start).toHaveBeenCalledOnce(); expect(f.active).toBe("new");
    await f.end("old"); expect(f.active).toBe("new");
  });
  it("rejects an additional queued start without ending the existing call", async () => {
    vi.useFakeTimers(); const f = browserFixture("cloud");
    await f.begin("new"); await f.begin("third");
    expect(f.active).toBe("old"); expect(f.stop).not.toHaveBeenCalled();
    expect(f.send).toHaveBeenCalledWith(expect.objectContaining({ kind: "live.error", callId: "third" }));
    await f.end("old"); await vi.advanceTimersByTimeAsync(100); await tick();
    expect(f.start).toHaveBeenCalledOnce(); expect(f.active).toBe("new");
  });
});
