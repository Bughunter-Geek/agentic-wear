import { describe, expect, it, vi } from "vitest";
import { BridgeService } from "../src/bridge-service.js";

describe("native cloud rollout routing", () => {
  it("routes ordinary cloud start, heartbeat and stop through the enabled adapter", async () => {
    const service = Object.create(BridgeService.prototype) as Record<string, unknown>;
    const start = vi.fn(async () => {}), heartbeat = vi.fn(), stop = vi.fn(async () => {}), companion = vi.fn(), send = vi.fn(async () => {});
    Object.assign(service, { desktopCloud: { configuredDot: () => null, owns: (id: string) => id === "cloud" },
      cloudVoice: { active: false, start: companion }, cloudRealtimeVoice: { active: false, start, heartbeat, stop, owns: (id: string) => id === "call" },
      liveVoice: { active: false }, nativeDotVoice: { active: false, owns: () => false }, send });
    const handle = (p: unknown) => (service.handleWatchPayload as (p: unknown) => Promise<void>).call(service, p);
    await handle({ version: 1, kind: "live.start", requestId: "r", callId: "call", threadId: "cloud", sdp: "v=0 m=audio", voice: "sol" });
    await handle({ version: 1, kind: "live.heartbeat", requestId: "h", callId: "call" });
    await handle({ version: 1, kind: "live.stop", requestId: "s", callId: "call" });
    expect(start).toHaveBeenCalledExactlyOnceWith("call", "cloud", "v=0 m=audio", "sol");
    expect(heartbeat).toHaveBeenCalledWith("call"); expect(stop).toHaveBeenCalledWith("call"); expect(companion).not.toHaveBeenCalled();
  });
  it("keeps Lumen on its existing native Dot route", async () => {
    const service = Object.create(BridgeService.prototype) as Record<string, unknown>;
    const dot = vi.fn(), cloud = vi.fn();
    Object.assign(service, { desktopCloud: { configuredDot: () => ({}) }, cloudVoice: { active: false },
      cloudRealtimeVoice: { active: false, start: cloud }, liveVoice: { active: false }, nativeDotVoice: { start: dot } });
    await (service.handleWatchPayload as (p: unknown) => Promise<void>).call(service,
      { version: 1, kind: "live.start", callId: "call", threadId: "dot", sdp: "v=0 m=audio", voice: "sol" });
    expect(dot).toHaveBeenCalledExactlyOnceWith("call", "dot", "v=0 m=audio", false); expect(cloud).not.toHaveBeenCalled();
  });
});
