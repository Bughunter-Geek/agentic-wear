import { describe, expect, it, vi } from "vitest";
import { watchPayloadSchema } from "../src/schemas.js";
import { BridgeService } from "../src/bridge-service.js";

describe("private read-aloud timing", () => {
  const report = {version:1,kind:"readAloud.timing",requestId:"r",streamId:"s",connectedMs:10,firstReplyMs:1200,firstWriteMs:1220,playbackMs:1230,bridgeMs:1000};
  it("accepts bounded timings and rejects text/audio/arbitrary fields and invalid durations", () => {
    expect(watchPayloadSchema.safeParse(report).success).toBe(true);
    for (const extra of [{text:"private"},{audioBase64:"AQI="},{bridgeMs:-1},{playbackMs:Infinity},{firstWriteMs:120001},{firstReplyMs:0.5}])
      expect(watchPayloadSchema.safeParse({...report,...extra}).success).toBe(false);
  });
  it("accepts only bounded private diagnostic categories and no speech content", () => {
    const diagnostic = {version:1,kind:"readAloud.diagnostic",requestId:"r",streamId:"01234567-89ab-4def-8123-456789abcdef",stage:"buffer",reason:"underrun",durationMs:4200,sentence:1,packetMs:3500,fetching:true,textComplete:true};
    expect(watchPayloadSchema.safeParse(diagnostic).success).toBe(true);
    for (const extra of [{text:"private"},{audioBase64:"AQI="},{durationMs:120001},{sentence:-2},{reason:"arbitrary"},{streamId:"private"},{fetching:"yes"}])
      expect(watchPayloadSchema.safeParse({...diagnostic,...extra}).success).toBe(false);
  });
  it("joins a private Watch failure to a bounded Mac failure category", async () => {
    const log = vi.spyOn(console, "log").mockImplementation(() => {});
    try {
      const service = Object.create(BridgeService.prototype) as any;
      service.liveVoice = {active:false}; service.nativeDotVoice = {active:false};
      service.cloudVoice = {active:false}; service.cloudRealtimeVoice = null; service.clientOwnedCloudVoice = null;
      service.readAloudInstance = {start: async () => { throw new Error("Speech worker timed out"); }};
      service.send = async () => {};
      const stream = "01234567-89ab-4def-8123-456789abcdef";
      await service.handleWatchPayload({version:1,kind:"readAloud.start",requestId:"r",streamId:stream,text:"sensitive"});
      await service.handleWatchPayload({version:1,kind:"readAloud.diagnostic",requestId:"r2",streamId:"12345678-89ab-4def-8123-456789abcdef",sourceStreamId:stream,stage:"fetch",reason:"remote",durationMs:500,sentence:-1,packetMs:0,fetching:true,textComplete:true});
      const value = JSON.parse(String(log.mock.calls[0]?.[0]));
      expect(value.macFailure).toBe("worker_timeout");
      expect(JSON.stringify(value)).not.toContain("sensitive");
      expect(JSON.stringify(value)).not.toContain(stream);
    } finally { log.mockRestore(); }
  });
  it("proactively pushes seq=1 after seq=0 when pushAhead=1 and stops silently on cancellation", async () => {
    const sent: unknown[] = [];
    let releaseSecond!: () => void;
    const gate = new Promise<void>(resolve => { releaseSecond = resolve; });
    const service = Object.create(BridgeService.prototype) as any;
    service.liveVoice = { active: false }; service.nativeDotVoice = { active: false };
    service.cloudVoice = { active: false }; service.cloudRealtimeVoice = null; service.clientOwnedCloudVoice = null;
    service.waitingLiveStart = false;
    service.runBackgroundRefresh = (fn: () => Promise<void>) => { void fn(); };
    service.send = async (payload: unknown) => { sent.push(payload); };
    service.readAloudInstance = {
      start: async () => ({ sequence: 0, audioBase64: "AQI=", audioEncoding: "aac-m4a", pcmBytes: 96000, done: false, sampleRate: 24000 }),
      next: async (_id: string, seq: number) => {
        await gate;
        return { sequence: seq, audioBase64: "AwQ=", audioEncoding: "aac-m4a", pcmBytes: 120000, done: false, final: true, sampleRate: 24000 };
      },
      stop: () => {},
    };
    await service.handleWatchPayload({ version: 1, kind: "readAloud.start", requestId: "req-push", streamId: "stream-push", text: "Hello world.", audioEncoding: "aac-m4a", packetPcmBytes: 768000, pushAhead: 1 }, Date.now());
    expect(sent).toHaveLength(1);
    expect((sent[0] as any).sequence).toBe(0);
    releaseSecond();
    await new Promise(resolve => setTimeout(resolve, 10));
    expect(sent).toHaveLength(2);
    expect(sent[1]).toMatchObject({ kind: "readAloud.chunk", requestId: "req-push", streamId: "stream-push", sequence: 1, final: true });

    // Cancelled push never emits readAloud.error.
    const sent2: unknown[] = [];
    service.send = async (payload: unknown) => { sent2.push(payload); };
    service.readAloudInstance = {
      start: async () => ({ sequence: 0, audioBase64: "AQI=", audioEncoding: "aac-m4a", pcmBytes: 96000, done: false, sampleRate: 24000 }),
      next: async () => { throw new Error("Read-aloud stopped"); },
    };
    await service.handleWatchPayload({ version: 1, kind: "readAloud.start", requestId: "req-stop", streamId: "stream-stop", text: "Hello world.", audioEncoding: "aac-m4a", packetPcmBytes: 768000, pushAhead: 1 }, Date.now());
    await new Promise(resolve => setTimeout(resolve, 10));
    expect(sent2).toHaveLength(1);
  });

  it("logs only numeric timings without triggering synthesis or a response", async () => {
    const log = vi.spyOn(console,"log").mockImplementation(() => {});
    try {
      const service = Object.create(BridgeService.prototype) as {handleWatchPayload:(payload:unknown)=>Promise<void>};
      await service.handleWatchPayload(report);
      expect(log).toHaveBeenCalledTimes(1);
      const value=JSON.parse(String(log.mock.calls[0]?.[0]));
      expect(value).toEqual({level:"info",message:"readAloud.watch.timing",at:expect.any(Number),connectedMs:10,firstReplyMs:1200,firstWriteMs:1220,playbackMs:1230,bridgeMs:1000});
    } finally {log.mockRestore();}
  });
});
