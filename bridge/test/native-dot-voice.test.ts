import { describe, it, expect } from "vitest";
import { NativeDotVoice, type NativeDotConnection } from "../src/native-dot-voice.js";
import { nativeVoiceCommandSchema, nativeVoiceEventSchema, type NativeVoiceCommand } from "../src/native-dot-protocol.js";

const sdp = "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111";
function fixture() {
  let now = 1000, connected = true;
  const commands: NativeVoiceCommand[] = [], delivered: Record<string, unknown>[] = [], timing: Record<string, unknown>[] = [];
  const browser: NativeDotConnection = {
    configuredDot: id => id === "dot" ? { title: "Your Dot" } : null,
    nativeVoiceAvailable: () => connected,
    voiceCommand: command => { if (!connected) throw new Error("Disconnected"); commands.push(command); },
  };
  const voice = new NativeDotVoice(browser, async payload => { delivered.push(payload); }, () => now, fields => { timing.push({ ...fields }); });
  return { voice, commands, delivered, timing, advance(ms: number) { now += ms; }, disconnect() { connected = false; } };
}
async function healthyFixture() {
  const f = fixture(); f.voice.start("healthy", "dot", sdp);
  f.voice.transport("healthy", { seq: 1, peerState: "connected", iceState: "completed", channelState: "open" });
  await f.voice.event({ callId: "healthy", threadId: "dot", state: "accepted" });
  await f.voice.event({ callId: "healthy", threadId: "dot", state: "answer", sdp });
  await f.voice.event({ callId: "healthy", threadId: "dot", state: "active" });
  return f;
}
describe("native Dot media delegation", () => {
  it("keeps a healthy active call across a 63-second bridge pause and revalidates with fresh Watch control", async () => {
    const f = await healthyFixture();
    f.advance(63000); await f.voice.expire();
    expect(f.voice.owns("healthy")).toBe(true);
    expect(f.commands.filter(c => c.action === "stop")).toHaveLength(0);
    f.voice.heartbeat("healthy", 64000);
    expect(f.commands.at(-1)).toMatchObject({ action: "heartbeat", continuityConfirmed: true, expiresAt: 79000 });
    f.advance(44000); await f.voice.expire(); expect(f.voice.owns("healthy")).toBe(true);
  });
  it("recovers when the fresh heartbeat resumes before the overdue expiry timer", async () => {
    const f = await healthyFixture(); f.advance(63000);
    f.voice.heartbeat("healthy", 64000);
    await f.voice.expire(); expect(f.voice.owns("healthy")).toBe(true);
    expect(f.timing.some(e => e.stage === "lease.revalidated")).toBe(true);
    expect(f.commands.filter(c => c.action === "stop")).toHaveLength(0);
  });
  it("old or missing recovery timestamps cannot renew the fixed grace deadline", async () => {
    const f = await healthyFixture(); f.advance(45000); await f.voice.expire();
    for (const sentAt of [undefined, 1000, Number.NaN, Number.POSITIVE_INFINITY, 51001]) f.voice.heartbeat("healthy", sentAt);
    expect(f.commands.filter(c => c.action === "heartbeat")).toHaveLength(0);
    f.advance(18000); f.voice.heartbeat("healthy", 1000);
    expect(() => f.voice.start("other", "dot", sdp)).toThrow("Another live");
    f.advance(27000); // Exactly 90s from the original heartbeat, not 90s after stale traffic.
    expect(() => f.voice.heartbeat("healthy", 91000)).toThrow("expired");
    expect(f.voice.active).toBe(false);
    f.voice.start("new", "dot", sdp);
    expect(() => f.voice.heartbeat("healthy", 91000)).toThrow("ended");
    expect(f.voice.owns("new")).toBe(true);
  });
  it("a failed transport or explicit stop during grace retires the owner immediately", async () => {
    const f = await healthyFixture(); f.advance(50000); await f.voice.expire();
    f.voice.transport("healthy", { seq: 2, peerState: "failed", iceState: "failed", channelState: "closed" });
    expect(f.voice.active).toBe(false);
    const g = await healthyFixture(); g.advance(50000); await g.voice.expire();
    await g.voice.stop("healthy"); expect(g.voice.active).toBe(false);
    expect(g.timing.at(-1)).toMatchObject({ endReason: "watch" });
  });
  it("revalidation is a bounded heartbeat-only command field", () => {
    const command = { version: 1, kind: "native-voice", callId: "healthy", threadId: "dot", expiresAt: 1000, action: "heartbeat", continuityConfirmed: true };
    expect(nativeVoiceCommandSchema.safeParse(command).success).toBe(true);
    expect(nativeVoiceCommandSchema.safeParse({ ...command, continuityConfirmed: "PRIVATE_TEXT" }).success).toBe(false);
    expect(nativeVoiceCommandSchema.safeParse({ ...command, action: "stop" }).success).toBe(false);
  });
  it("does not resurrect abandoned ownership when queued heartbeats arrive before a delayed expiry timer", async () => {
    const f = fixture(); f.voice.start("old", "dot", sdp);
    // Model a 63-second bridge pause: advance wall time without running expire().
    f.advance(63000);
    expect(() => f.voice.heartbeat("old")).toThrow("expired");
    expect(f.voice.active).toBe(false);
    expect(f.timing.at(-1)).toMatchObject({ stage: "call.closed", endReason: "expired" });
    f.voice.start("new", "dot", sdp);
    expect(() => f.voice.heartbeat("old")).toThrow("ended");
    await f.voice.event({ callId: "old", threadId: "dot", state: "closed",
      stopDiagnostics: { reason: "heartbeat-expired", at: 46001, heartbeatAgeMs: 45001 } });
    expect(f.voice.owns("new")).toBe(true);
    expect(f.commands.filter(c => c.action === "heartbeat")).toHaveLength(0);
  });
  it("renews a recovered current heartbeat inside the lease, but not at or beyond its deadline", async () => {
    const f = fixture(); f.voice.start("recovering", "dot", sdp);
    f.advance(44999); f.voice.heartbeat("recovering");
    await f.voice.expire(); expect(f.voice.owns("recovering")).toBe(true);
    f.advance(45000);
    expect(() => f.voice.heartbeat("recovering")).toThrow("expired");
    expect(f.voice.active).toBe(false);
  });
  it("records heartbeat gaps without changing the lease and preserves a delayed browser stop after expiry", async () => {
    const f = fixture(); f.voice.start("first", "dot", sdp);
    f.advance(10000); f.voice.heartbeat("first");
    expect(f.timing.at(-1)).toMatchObject({ stage: "watch.heartbeat", heartbeatAgeMs: 10000 });
    f.advance(10000); f.voice.heartbeat("first");
    expect(f.timing.filter(e => e.stage === "watch.heartbeat")).toHaveLength(1);
    f.advance(63347); await f.voice.expire();
    expect(f.timing.find(e => e.stage === "lease.expired")).toMatchObject({ heartbeatAgeMs: 63347 });
    f.voice.start("second", "dot", sdp);
    const event = nativeVoiceEventSchema.parse({ callId: "first", threadId: "dot", state: "closed",
      stopDiagnostics: { reason: "heartbeat-expired", at: 66001, heartbeatAgeMs: 45001 } });
    await f.voice.event({ ...event, threadId: "other" });
    const deliveries = f.delivered.length, commands = f.commands.length;
    await f.voice.event(event); await f.voice.event(event);
    expect(f.timing.filter(e => e.stage === "browser.closed.late")).toHaveLength(1);
    expect(f.timing.at(-1)).toMatchObject({ stopDiagnostics: event.stopDiagnostics });
    expect(f.voice.owns("second")).toBe(true);
    expect(f.delivered).toHaveLength(deliveries); expect(f.commands).toHaveLength(commands);
  });
  it("bounds late-report retention and rejects unstructured stop/heartbeat diagnostics", async () => {
    const f = fixture(); f.voice.start("first", "dot", sdp); await f.voice.stop("first");
    const event = { callId: "first", threadId: "dot", state: "closed", stopDiagnostics: { reason: "pagehide", at: 1000, heartbeatAgeMs: 0 } };
    f.advance(120000); const count = f.timing.length;
    await f.voice.event(nativeVoiceEventSchema.parse(event)); expect(f.timing).toHaveLength(count);
    for (const stopDiagnostics of [{ ...event.stopDiagnostics, reason: "PRIVATE_TEXT" }, { ...event.stopDiagnostics, url: "PRIVATE_URL" },
      { ...event.stopDiagnostics, nativeControl: "PRIVATE_TEXT" },
      { ...event.stopDiagnostics, documentVisibility: "PRIVATE_TEXT" },
      { ...event.stopDiagnostics, controlState: "PRIVATE_TEXT" },
      { ...event.stopDiagnostics, heartbeatAgeMs: -1 }, { ...event.stopDiagnostics, at: 0 }])
      expect(nativeVoiceEventSchema.safeParse({ ...event, stopDiagnostics }).success).toBe(false);
    for (const nativeControl of ["not-started", "page-changed", "unavailable", "dispatch-failed", "clicked", "clicked-background"])
      expect(nativeVoiceEventSchema.safeParse({ ...event, stopDiagnostics: { ...event.stopDiagnostics, nativeControl } }).success).toBe(true);
    expect(nativeVoiceEventSchema.safeParse({ ...event, stopDiagnostics: { ...event.stopDiagnostics,
      nativeControl: "clicked-background", documentVisibility: "hidden", controlState: "hidden" } }).success).toBe(true);
    expect(nativeVoiceEventSchema.safeParse({ ...event, state: "active" }).success).toBe(false);
    expect(nativeVoiceEventSchema.safeParse({ callId: "first", threadId: "dot", state: "heartbeat" }).success).toBe(false);
    expect(nativeVoiceEventSchema.safeParse({ callId: "first", threadId: "dot", state: "heartbeat", heartbeatAgeMs: 10000001 }).success).toBe(false);
  });
  it("never advertises or dispatches automatic preparation, including stale repeated requests", () => {
    const f = fixture();
    expect(f.voice.capability("dot")).toMatchObject({ nativeDotPreparation: false, nativeDot: true, realtimeApiAvailable: true });
    for (const target of ["dot", "other"]) {
      for (let i = 0; i < 3; i++)
        expect(() => f.voice.start(`warm-${i}`, target, sdp, true)).toThrow("Automatic call preparation is disabled");
    }
    expect(f.commands).toEqual([]); expect(f.voice.active).toBe(false);
    expect(() => f.voice.activate("warm-0")).toThrow();
  });
  it("rejects stale preparation before duplicate-call handling and preserves the explicit owner", () => {
    const f = fixture(); f.voice.start("explicit", "dot", sdp);
    for (const id of ["explicit", "late-warm"])
      expect(() => f.voice.start(id, "dot", sdp, true)).toThrow("Automatic call preparation is disabled");
    expect(f.voice.owns("explicit")).toBe(true);
    expect(f.commands).toHaveLength(1); expect(f.commands[0]?.action).toBe("start");
    f.voice.heartbeat("explicit"); expect(f.commands.at(-1)?.action).toBe("heartbeat");
  });
  it("dispatches start without waiting for the peer messages needed to connect", async () => {
    const f = fixture(); f.voice.start("first", "dot", sdp);
    expect(f.commands[0]?.action).toBe("start");
    f.voice.transport("first", { seq: 1, peerState: "connecting", iceState: "checking", channelState: "connecting" });
    expect(f.commands.at(-1)?.action).toBe("transport");
    await f.voice.event({ callId: "first", threadId: "dot", state: "active" });
    expect(f.delivered).toEqual([]);
    await f.voice.event({ callId: "first", threadId: "dot", state: "accepted" });
    await f.voice.event({ callId: "first", threadId: "dot", state: "answer", sdp });
    await f.voice.event({ callId: "first", threadId: "dot", state: "active" });
    expect(f.delivered.map(value => value.kind)).toEqual(["live.answer", "live.ready"]);
  });
  it("suppresses repeated start, answer, ready and old transport states", async () => {
    const f = fixture(); f.voice.start("first", "dot", sdp); f.voice.start("first", "dot", sdp);
    expect(f.commands).toHaveLength(1);
    await f.voice.event({ callId: "first", threadId: "dot", state: "accepted" });
    for (let i = 0; i < 2; i++) await f.voice.event({ callId: "first", threadId: "dot", state: "answer", sdp });
    for (let i = 0; i < 2; i++) await f.voice.event({ callId: "first", threadId: "dot", state: "active" });
    expect(f.delivered).toHaveLength(2);
    f.voice.transport("first", { seq: 2, peerState: "connected", iceState: "connected", channelState: "open" });
    f.voice.transport("first", { seq: 1, peerState: "connecting", iceState: "checking", channelState: "connecting" });
    expect(f.commands).toHaveLength(2);
  });
  it("stale stop/events cannot affect a newer call", async () => {
    const f = fixture(); f.voice.start("first", "dot", sdp); await f.voice.stop("first"); f.voice.start("second", "dot", sdp);
    await f.voice.stop("first");
    await f.voice.event({ callId: "first", threadId: "dot", state: "failed" });
    expect(f.voice.owns("second")).toBe(true);
    expect(f.commands.filter(value => value.action === "stop")).toHaveLength(1);
  });
  it("expiry and disconnected-browser cleanup release only the current owned call", async () => {
    const f = fixture(); f.voice.start("first", "dot", sdp); f.advance(45000); await f.voice.expire();
    expect(f.voice.active).toBe(false);
    expect(f.delivered.at(-1)?.kind).toBe("live.closed");
    f.voice.start("second", "dot", sdp); f.disconnect(); await f.voice.disconnected();
    expect(f.voice.active).toBe(false);
  });
  it("unconfigured targets and wrong call/target replies are rejected without exposing messages", async () => {
    const f = fixture(); expect(() => f.voice.start("first", "other", sdp)).toThrow();
    f.voice.start("first", "dot", sdp);
    await f.voice.event({ callId: "foreign", threadId: "dot", state: "answer", sdp });
    await f.voice.event({ callId: "first", threadId: "other", state: "failed" });
    expect(f.delivered).toEqual([]);
    expect(nativeVoiceEventSchema.safeParse({ callId: "first", threadId: "dot", state: "failed", message: "PRIVATE_TOKEN" }).success).toBe(false);
  });
  it("separates browser startup and relay delivery timing without logging SDP or arbitrary page data", async () => {
    const f = fixture(); f.voice.start("first", "dot", sdp);
    f.advance(10); await f.voice.event({ callId: "first", threadId: "dot", state: "accepted", elapsedMs: 0 });
    f.advance(400); await f.voice.event({ callId: "first", threadId: "dot", state: "answer", sdp, elapsedMs: 300,
      setupTiming: { captureMs: 20, peerMs: 50, createStartMs: 55, createEndMs: 299 } });
    expect(f.timing.find(value => value.stage === "browser.answer")).toMatchObject({ sinceStartMs: 410, browserElapsedMs: 300,
      setupTiming: { captureMs: 20, peerMs: 50, createStartMs: 55, createEndMs: 299 } });
    expect(f.timing.at(-1)?.stage).toBe("relay.answer.accepted");
    expect(JSON.stringify(f.timing)).not.toContain(sdp);
    expect(nativeVoiceEventSchema.safeParse({ callId: "first", threadId: "dot", state: "accepted",
      setupTiming: { token: "PRIVATE_TOKEN" } }).success).toBe(false);
    expect(nativeVoiceEventSchema.safeParse({ callId: "first", threadId: "dot", state: "accepted", elapsedMs: -1 }).success).toBe(false);
  });
  it("records only bounded HTTP durations and does not turn a timing report into call readiness", async () => {
    const f = fixture(); f.voice.start("first", "dot", sdp);
    const event = { callId: "first", threadId: "dot", state: "timing", elapsedMs: 16000, allocationMode: "instant",
      httpTiming: { phase: "create", totalMs: 16000, responseWaitMs: 15000, allocationMode: "instant", statusCode: 201 } };
    await f.voice.event(nativeVoiceEventSchema.parse(event));
    expect(f.timing.at(-1)).toMatchObject({ stage: "browser.http.create", httpTiming: event.httpTiming });
    expect(f.delivered).toEqual([]);
    for (const httpTiming of [{ ...event.httpTiming, url: "PRIVATE_URL" }, { ...event.httpTiming, totalMs: -1 },
      { ...event.httpTiming, responseWaitMs: 120001 }, { ...event.httpTiming, serverMs: "PRIVATE_HEADER" }])
      expect(nativeVoiceEventSchema.safeParse({ ...event, httpTiming }).success).toBe(false);
    expect(nativeVoiceEventSchema.safeParse({ ...event, httpTiming: undefined }).success).toBe(false);
    expect(nativeVoiceEventSchema.safeParse({ ...event, state: "active" }).success).toBe(false);
    expect(nativeVoiceEventSchema.safeParse({ ...event, allocationMode: "PRIVATE_MODE" }).success).toBe(false);
    await f.voice.stop("first"); f.voice.start("second", "dot", sdp);
    const count = f.timing.length;
    await f.voice.event(nativeVoiceEventSchema.parse(event));
    expect(f.timing).toHaveLength(count);
  });
  it("records native control and media checkpoints without treating them as readiness", async () => {
    const f = fixture(); f.voice.start("first", "dot", sdp);
    for (const progressStage of ["control-clicked", "cleanup", "capture", "peer"] as const) {
      await f.voice.event(nativeVoiceEventSchema.parse({ callId: "first", threadId: "dot", state: "progress", progressStage }));
      expect(f.timing.at(-1)?.stage).toBe(`browser.startup.${progressStage}`);
    }
    expect(f.delivered).toEqual([]);
    expect(nativeVoiceEventSchema.safeParse({ callId: "first", threadId: "dot", state: "progress" }).success).toBe(false);
    expect(nativeVoiceEventSchema.safeParse({ callId: "first", threadId: "dot", state: "progress", progressStage: "PRIVATE_ERROR" }).success).toBe(false);
    expect(nativeVoiceEventSchema.safeParse({ callId: "first", threadId: "dot", state: "accepted", progressStage: "capture" }).success).toBe(false);
  });
  it("distinguishes previous-call cleanup failures and the actor that ended a call", async () => {
    const f = fixture(); f.voice.start("first", "dot", sdp);
    await f.voice.event({ callId: "first", threadId: "dot", state: "failed", statusCode: 503, setupTiming: { cleanupStartMs: 1 } });
    expect(f.delivered.at(-1)).toMatchObject({ kind: "live.closed", reason: "Chrome could not finish closing the previous your selected Dot call. Retry after it has closed." });
    expect(f.timing.at(-1)).toMatchObject({ stage: "call.closed", endReason: "native" });
    f.voice.start("second", "dot", sdp); await f.voice.stop("second");
    expect(f.timing.at(-1)).toMatchObject({ endReason: "watch" });
  });
});

it("a failed fresh readiness check cannot reuse a cached ready capability", () => {
  const f = fixture();
  expect(f.voice.capability("dot")).toMatchObject({ realtimeApiAvailable: true });
  expect(f.voice.capability("dot", false)).toMatchObject({ realtimeApiAvailable: false, readinessReason: "stale-observation" });
  expect(f.voice.capability("dot", true)).toMatchObject({ realtimeApiAvailable: true });
  expect(f.commands).toHaveLength(0);
});
