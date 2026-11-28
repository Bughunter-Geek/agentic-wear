import { createHash } from "node:crypto";
import { chmodSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { describe, expect, it, vi } from "vitest";
import { localParadeeFactory, MacReadAloud, pcmFrames, residentParadeeFactory, SPEECH_PCM_BYTES, type SpeechFactory } from "../src/local-speech.js";
import { watchPayloadSchema } from "../src/schemas.js";
import { shouldWakeWatch } from "../src/wake-policy.js";
function frame(bytes: Buffer): Buffer { const size = Buffer.alloc(4); size.writeUInt32BE(bytes.length); return Buffer.concat([size, bytes]); }
async function* input(bytes: Buffer): AsyncGenerator<Buffer> { for (let i = 0; i < bytes.length; i++) yield bytes.subarray(i, i + 1); }
async function decode(bytes: Buffer): Promise<Buffer[]> { const result: Buffer[] = []; for await (const pcm of pcmFrames(input(bytes))) result.push(pcm); return result; }
function fixture() {
  let now = 1_000_000;
  const stop = vi.fn(); const advances = vi.fn();
  const factory: SpeechFactory = vi.fn(async () => ({ stop, chunks: (async function* () {
    for (const data of [Buffer.from([1, 2]), Buffer.from([3, 4, 5, 6])]) { advances(); yield data; }
  })() }));
  return { reader: new MacReadAloud(factory, () => now), factory, stop, advances, time: () => now, advance: () => ++now };
}
describe("Mac read-aloud streaming", () => {
  it("negotiates compact audio while preserving PCM sentence boundaries and byte-identical retries", async () => {
    const encode = vi.fn(async () => Buffer.from("encoded-fixture"));
    const factory: SpeechFactory = async () => ({ stop: vi.fn(), chunks: (async function* () { yield Buffer.from([1,2,3,4]); })() });
    const reader = new MacReadAloud(factory, () => 100, 45000, encode);
    try {
      const first = await reader.start("aac", "First.", 100, ["Next."], "aac-m4a");
      expect(first).toMatchObject({ audioEncoding: "aac-m4a", pcmBytes: 8, batch: true, sentenceEnds: [4,8], final: true });
      expect(first.audioBase64).toBe(Buffer.from("encoded-fixture").toString("base64"));
      expect(await reader.next("aac",0)).toEqual(first); expect(encode).toHaveBeenCalledTimes(1);
      await expect(reader.start("aac", "First.", 100, ["Next."])).rejects.toThrow("identity");
      expect(await reader.next("aac",1)).toMatchObject({done:true,audioBase64:""});
    } finally { reader.close(); }
  });
  it("cancellation cannot publish a completed encoding from a replaced session", async () => {
    let finish!: (value: Buffer) => void;
    const pending = new Promise<Buffer>(resolve => { finish = resolve; });
    const encode = vi.fn(() => pending);
    const reader = new MacReadAloud(async () => ({stop:vi.fn(),chunks:(async function*(){yield Buffer.from([1,2]);})()}), () => 100, 45000, encode);
    const first = reader.start("cancel-aac", "First.", 100, [], "aac-m4a");
    const rejected = expect(first).rejects.toThrow("stopped");
    await new Promise(resolve => setImmediate(resolve));
    expect(encode).toHaveBeenCalledTimes(1); reader.stop(); finish(Buffer.from("encoded-fixture"));
    await rejected; reader.close();
  });

  it("decodes split headers and payloads without changing audio", async () => {
    const pcm = Buffer.from([1, 2, 3, 4]); expect(await decode(Buffer.concat([frame(pcm), Buffer.alloc(4)]))).toEqual([pcm]);
  });
  it.each([Buffer.alloc(0), Buffer.from([0, 0]), Buffer.from([0, 0, 0, 2, 1]), Buffer.from([0, 0, 0, 3, 1, 2, 3]), Buffer.concat([Buffer.alloc(4), Buffer.from([1])])])("rejects incomplete or malformed framing %#", async bytes => { await expect(decode(bytes)).rejects.toThrow(); });
  it("rejects oversized frames before buffering their declared payload", async () => {
    const header = Buffer.alloc(4); header.writeUInt32BE(SPEECH_PCM_BYTES + 2); await expect(decode(header)).rejects.toThrow("Invalid speech frame");
  });
  it("coalesces simultaneous first requests and replays retries without advancing", async () => {
    const f = fixture(); const result = await Promise.all([f.reader.start("a", "hello", f.time()), f.reader.start("a", "hello", f.time())]);
    expect(result[0]).toEqual(result[1]); expect(f.factory).toHaveBeenCalledTimes(1); expect(f.advances).toHaveBeenCalledTimes(2);
    expect(await f.reader.next("a", 0)).toEqual(result[0]); expect(f.advances).toHaveBeenCalledTimes(2);
    expect(result[0]).toMatchObject({ audioBase64: Buffer.from([1,2,3,4,5,6]).toString("base64"), done: false, final: true });
    expect(await f.reader.next("a", 1)).toMatchObject({done:true,audioBase64:""}); f.reader.stop();
  });
  it("pulls two bounded frames ahead without another network request", async () => {
    const advances = vi.fn(), stop = vi.fn();
    const reader = new MacReadAloud(async () => ({ stop, chunks: (async function* () {
      for (let i = 0; i < 20; i++) { advances(); yield Buffer.alloc(SPEECH_PCM_BYTES, i); }
    })() }), () => 100);
    try {
      const first = await reader.start("a", "hello", 100);
      await new Promise(resolve => setImmediate(resolve));
      expect(Buffer.from(first.audioBase64, "base64")).toEqual(Buffer.alloc(SPEECH_PCM_BYTES));
      expect(advances).toHaveBeenCalledTimes(3); // first delivered, two held; no unbounded draining
      expect(await reader.next("a", 0)).toEqual(first);
      expect(advances).toHaveBeenCalledTimes(3);
      expect(Buffer.from((await reader.next("a", 1)).audioBase64, "base64")).toEqual(Buffer.alloc(SPEECH_PCM_BYTES, 1));
      await new Promise(resolve => setImmediate(resolve));
      expect(advances).toHaveBeenCalledTimes(4);
      reader.stop(); await new Promise(resolve => setImmediate(resolve));
      expect(stop).toHaveBeenCalled(); expect(advances).toHaveBeenCalledTimes(4);
    } finally { reader.close(); }
  });
  it("coalesces small frames without losing bytes and keeps legacy EOF replayable", async () => {
    const bytes = Buffer.alloc(SPEECH_PCM_BYTES + 14, 7);
    const reader = new MacReadAloud(async () => ({ stop: vi.fn(), chunks: (async function* () {
      yield bytes.subarray(0, 4); yield bytes.subarray(4, SPEECH_PCM_BYTES + 4); yield bytes.subarray(SPEECH_PCM_BYTES + 4);
    })() }), () => 100);
    try {
      const first = await reader.start("a", "hello", 100);
      const last = await reader.next("a", 1);
      expect(last).toMatchObject({ done: false, final: true });
      expect(Buffer.concat([first, last].map(c => Buffer.from(c.audioBase64, "base64")))).toEqual(bytes);
      expect(await reader.next("a", 1)).toEqual(last);
      const eof = await reader.next("a", 2);
      expect(eof).toMatchObject({done: true, audioBase64: ""}); expect(eof.final).toBeUndefined();
      expect(await reader.next("a", 2)).toEqual(eof);
    } finally { reader.close(); }
  });
  it("reports proactive synthesis failure on next without an unhandled rejection", async () => {
    const stop = vi.fn(); let fail!: () => void;
    const waiting = new Promise<void>(resolve => { fail = resolve; });
    const reader = new MacReadAloud(async () => ({ stop, chunks: (async function* () {
      yield Buffer.alloc(SPEECH_PCM_BYTES); await waiting; throw new Error("failed while ahead");
    })() }), () => 100);
    try {
      await reader.start("a", "hello", 100);
      fail(); await new Promise(resolve => setImmediate(resolve));
      expect(stop).toHaveBeenCalled();
      await expect(reader.next("a", 1)).rejects.toThrow("failed while ahead");
      await expect(reader.next("a", 1)).rejects.toThrow("ended");
    } finally { reader.close(); }
  });
  it("stop wakes a network request waiting for a partial frame", async () => {
    let pull!: () => void;
    const held = new Promise<void>(resolve => { pull = resolve; });
    const stop = vi.fn(pull);
    const reader = new MacReadAloud(async () => ({ stop, chunks: (async function* () {
      yield Buffer.from([1, 2]); await held; yield Buffer.from([3, 4]);
    })() }), () => 100);
    const first = reader.start("a", "hello", 100);
    const rejected = expect(first).rejects.toThrow("stopped");
    await new Promise(resolve => setImmediate(resolve)); reader.stop();
    await rejected; expect(stop).toHaveBeenCalled(); reader.close();
  });
  it("rejects changed identities, missing streams and out-of-order chunks", async () => {
    const f = fixture(); await f.reader.start("a", "hello", f.time());
    await expect(f.reader.start("a", "changed", f.time())).rejects.toThrow("identity");
    await expect(f.reader.next("other", 1)).rejects.toThrow("ended"); await expect(f.reader.next("a", 2)).rejects.toThrow("order"); f.reader.stop();
  });
  it("stale starts and stops cannot replace or end a newer stream", async () => {
    const f = fixture(); await f.reader.start("a", "first", f.time()); await f.reader.start("b", "second", f.advance()); f.reader.stop("a");
    await expect(f.reader.start("a", "first", f.time() - 1)).rejects.toThrow(); expect((await f.reader.next("b", 0)).done).toBe(false); f.reader.stop();
  });
  it("a stop arriving before start prevents delayed synthesis", async () => {
    const f = fixture(); f.reader.stop("a"); await expect(f.reader.start("a", "hello", f.time())).rejects.toThrow("expired"); expect(f.factory).not.toHaveBeenCalled();
  });
  it("cancellation during startup stops the eventual child and suppresses audio", async () => {
    let ready!: (value: Awaited<ReturnType<SpeechFactory>>) => void;
    const stop = vi.fn(); const source: SpeechFactory = () => new Promise(resolve => { ready = resolve; }); const reader = new MacReadAloud(source, () => 100);
    const result = reader.start("a", "hello", 100); const rejected = expect(result).rejects.toThrow("stopped"); reader.stop();
    ready({stop,chunks:(async function* () { yield Buffer.from([1,2]); })()}); await rejected; expect(stop).toHaveBeenCalled();
  });
  it("expires abandoned sessions and kills their source", async () => {
    vi.useFakeTimers(); try { const f = fixture(); await f.reader.start("a", "hello", f.time()); await vi.advanceTimersByTimeAsync(45_001); expect(f.stop).toHaveBeenCalled(); await expect(f.reader.next("a", 1)).rejects.toThrow("ended"); } finally { vi.useRealTimers(); }
  });
  it("caps text and sequences and never pushes speech notifications", () => {
    const request = {version:1,kind:"readAloud.start",requestId:"r",streamId:"s",text:"hello"};
    expect(watchPayloadSchema.safeParse(request).success).toBe(true); expect(watchPayloadSchema.safeParse({...request,text:"x".repeat(12001)}).success).toBe(false);
    expect(watchPayloadSchema.safeParse({version:1,kind:"readAloud.next",requestId:"r",streamId:"s",sequence:301}).success).toBe(false);
    expect(shouldWakeWatch("readAloud.chunk")).toBe(false); expect(shouldWakeWatch("readAloud.error")).toBe(false); expect(shouldWakeWatch("turn.completed")).toBe(true);
  });
});

describe("bounded multi-sentence speech transport", () => {
  it("grows compressed replies and keeps raw PCM at one frame", async () => {
    const speech = (): SpeechFactory => async () => ({ stop: vi.fn(), chunks: (async function* () {
      for (let i = 0; i < 10; i++) yield Buffer.alloc(SPEECH_PCM_BYTES, i + 1);
    })() });
    const encode = vi.fn(async (pcm: Buffer) => Buffer.from([pcm[0]!, pcm[pcm.length - 1]!]));
    const reader = new MacReadAloud(speech(), () => 100, 45000, encode);
    try {
      const sizes: number[] = [];
      let chunk = await reader.start("grow", "Long.", 100, [], "aac-m4a", 4 * SPEECH_PCM_BYTES);
      for (let sequence = 1; !chunk.done; sequence++) {
        sizes.push(chunk.pcmBytes!);
        // The producer runs ahead of the Watch between two requests.
        await new Promise(resolve => setTimeout(resolve, 5));
        if (chunk.final) break;
        chunk = await reader.next("grow", sequence);
      }
      expect(sizes[0]).toBe(2 * SPEECH_PCM_BYTES);
      expect(sizes.reduce((a, b) => a + b, 0)).toBe(10 * SPEECH_PCM_BYTES);
      expect(Math.max(...sizes)).toBe(4 * SPEECH_PCM_BYTES);
      expect(sizes[1]).toBeLessThanOrEqual(2 * SPEECH_PCM_BYTES);
      expect(encode.mock.calls[0]![0][0]).toBe(1);
      expect(encode.mock.calls[0]![0][2 * SPEECH_PCM_BYTES - 1]).toBe(2);
      await expect(reader.start("raw-large", "Long.", 200, [], undefined, 4 * SPEECH_PCM_BYTES)).rejects.toThrow("packet size");
      await expect(reader.start("odd", "Long.", 300, [], "aac-m4a", SPEECH_PCM_BYTES + 2)).rejects.toThrow("packet size");
      const raw = new MacReadAloud(speech(), () => 100);
      try {
        await raw.start("raw", "Long.", 100, []);
        await new Promise(resolve => setTimeout(resolve, 5));
        expect(Buffer.from((await raw.next("raw", 1)).audioBase64, "base64").length).toBe(SPEECH_PCM_BYTES);
        expect(Buffer.from((await raw.next("raw", 2)).audioBase64, "base64").length).toBe(SPEECH_PCM_BYTES);
      } finally { raw.close(); }
    } finally { reader.close(); }
  });
  it("packs a ready partial frame into opening AAC and preserves every PCM byte and sentence boundary", async () => {
    let releaseTail!: () => void;
    const tail = new Promise<void>(resolve => { releaseTail = resolve; });
    const frames = [Buffer.alloc(SPEECH_PCM_BYTES, 1), Buffer.alloc(120_000, 2), Buffer.alloc(90_000, 3)];
    const speech: SpeechFactory = async text => ({ stop: vi.fn(), chunks: (async function* () {
      if (text === "first") { yield frames[0]!; return; }
      yield frames[1]!;
      await tail;
      yield frames[2]!;
    })() });
    const encode = vi.fn(async (pcm: Buffer) => pcm);
    const reader = new MacReadAloud(speech, () => 100, 45000, encode);
    try {
      const opening = await reader.start("prefill", "first", 100, ["later"], "aac-m4a", 4 * SPEECH_PCM_BYTES);
      expect(opening.pcmBytes).toBe(312_000);
      expect(opening.sentenceEnds).toEqual([192_000]);
      expect(await reader.start("prefill", "first", 100, ["later"], "aac-m4a", 4 * SPEECH_PCM_BYTES)).toEqual(opening);
      releaseTail();
      const rest = await reader.next("prefill", 1);
      expect(rest.final).toBe(true);
      expect(rest.sentenceEnds).toEqual([192_000, 402_000]);
      expect(Buffer.concat(encode.mock.calls.map(([pcm]) => pcm))).toEqual(Buffer.concat(frames));
    } finally { releaseTail(); reader.close(); }
  });

  it("sends what is ready after the bounded opening wait even when synthesis is slow", async () => {
    vi.useFakeTimers();
    let releaseTail!: () => void;
    const tail = new Promise<void>(resolve => { releaseTail = resolve; });
    const speech: SpeechFactory = async () => ({ stop: vi.fn(), chunks: (async function* () {
      yield Buffer.alloc(SPEECH_PCM_BYTES);
      await tail;
    })() });
    const reader = new MacReadAloud(speech, () => 100, 45000, async () => Buffer.of(1));
    try {
      const sent = vi.fn();
      const opening = reader.start("slow-prefill", "Long.", 100, [], "aac-m4a", 4 * SPEECH_PCM_BYTES).then(value => {
        sent(); return value;
      });
      await vi.advanceTimersByTimeAsync(200);
      expect(sent).not.toHaveBeenCalled();
      await vi.advanceTimersByTimeAsync(250);
      expect((await opening).pcmBytes).toBe(SPEECH_PCM_BYTES);
    } finally { releaseTail(); reader.close(); vi.useRealTimers(); }
  });

  it("coalesces across sentence boundaries and replays byte-identical metadata", async () => {
    const factory: SpeechFactory = vi.fn(async text => ({ stop: vi.fn(), chunks: (async function* () {
      yield Buffer.alloc(text === "third" ? 2000 : 100000, text === "first" ? 1 : text === "second" ? 2 : 3);
    })() }));
    const reader = new MacReadAloud(factory, () => 100);
    try {
      const first = await reader.start("batch", "first", 100, ["second", "third"]);
      expect(first).toMatchObject({ batch: true, done: false, sentenceEnds: [100000] });
      expect(Buffer.from(first.audioBase64, "base64").length).toBe(SPEECH_PCM_BYTES);
      expect(await reader.start("batch", "first", 100, ["second", "third"])).toEqual(first);
      await expect(reader.start("batch", "first", 100, ["different"])).rejects.toThrow("identity");
      const last = await reader.next("batch", 1);
      expect(last).toMatchObject({ batch: true, final: true, sentenceEnds: [100000, 200000, 202000] });
      expect(Buffer.concat([first, last].map(c => Buffer.from(c.audioBase64, "base64")))).toEqual(
        Buffer.concat([Buffer.alloc(100000, 1), Buffer.alloc(100000, 2), Buffer.alloc(2000, 3)]));
      expect(await reader.next("batch", 1)).toEqual(last);
      expect(await reader.next("batch", 2)).toMatchObject({ batch: true, done: true, sentenceEnds: [100000, 200000, 202000] });
      expect(factory).toHaveBeenCalledTimes(3);
    } finally { reader.close(); }
  });
  it("reports an exact packet-end boundary discovered after that packet was sent", async () => {
    let finish!: () => void;
    const gate = new Promise<void>(resolve => { finish = resolve; });
    const reader = new MacReadAloud(async text => ({ stop: vi.fn(), chunks: (async function* () {
      if (text === "first") { yield Buffer.alloc(SPEECH_PCM_BYTES, 1); await gate; }
      else yield Buffer.from([2, 2]);
    })() }), () => 100);
    try {
      const first = await reader.start("batch", "first", 100, ["second"]);
      expect(first).toMatchObject({ batch: true, sentenceEnds: [] });
      finish();
      const last = await reader.next("batch", 1);
      expect(last).toMatchObject({ batch: true, final: true, sentenceEnds: [SPEECH_PCM_BYTES, SPEECH_PCM_BYTES + 2] });
    } finally { finish(); reader.close(); }
  });
  it("rejects an empty sentence without silently moving to the following text", async () => {
    const factory: SpeechFactory = vi.fn(async text => ({ stop: vi.fn(), chunks: (async function* () {
      if (text !== "empty") yield Buffer.from([1, 2]);
    })() }));
    const reader = new MacReadAloud(factory, () => 100);
    try {
      await expect(reader.start("batch", "first", 100, ["empty", "never"])).rejects.toThrow("Empty speech sentence");
      expect(factory).toHaveBeenCalledTimes(2);
    } finally { reader.close(); }
  });
  it("stops a pending later sentence and never opens the remaining batch", async () => {
    let ready!: (value: Awaited<ReturnType<SpeechFactory>>) => void;
    const laterStop = vi.fn();
    const factory: SpeechFactory = vi.fn(async text => {
      if (text === "second") return new Promise<Awaited<ReturnType<SpeechFactory>>>(resolve => { ready = resolve; });
      return { stop: vi.fn(), chunks: (async function* () { yield Buffer.from([1, 2]); })() };
    });
    const reader = new MacReadAloud(factory, () => 100);
    const start = reader.start("batch", "first", 100, ["second", "never"]);
    const rejection = expect(start).rejects.toThrow("stopped");
    await new Promise(resolve => setImmediate(resolve)); reader.stop();
    await rejection;
    ready({ stop: laterStop, chunks: (async function* () { yield Buffer.from([3, 4]); })() });
    await new Promise(resolve => setImmediate(resolve));
    expect(laterStop).toHaveBeenCalled(); expect(factory).toHaveBeenCalledTimes(2); reader.close();
  });
  it("starts push-ahead streams as soon as two seconds are ready, caps chunk 1 at 6s, caches retries, and joins concurrent next calls", async () => {
    let releaseTail!: () => void;
    const tail = new Promise<void>(resolve => { releaseTail = resolve; });
    const frames = [
      Buffer.alloc(108_000, 1), // 2.25s (< 4s frame, > 96KB fast opening min)
      Buffer.alloc(192_000, 2),
      Buffer.alloc(192_000, 3),
    ];
    const speech: SpeechFactory = async () => ({ stop: vi.fn(), chunks: (async function* () {
      yield frames[0]!;
      await tail;
      yield frames[1]!;
      yield frames[2]!;
    })() });
    const encode = vi.fn(async (pcm: Buffer) => pcm);
    const reader = new MacReadAloud(speech, () => 100, 45000, encode);
    try {
      const opening = await reader.start("push-fast", "Long.", 100, [], "aac-m4a", 4 * SPEECH_PCM_BYTES, 1);
      expect(opening.pcmBytes).toBe(108_000);
      expect(opening.final).toBeUndefined();
      // Release both tail frames and let BufferedSpeech pump them before requesting seq=1 via two concurrent calls.
      releaseTail();
      await new Promise(resolve => setTimeout(resolve, 10));
      const [chunk1A, chunk1B] = await Promise.all([
        reader.next("push-fast", 1),
        reader.next("push-fast", 1),
      ]);
      expect(chunk1A).toEqual(chunk1B);
      expect(chunk1A.pcmBytes).toBe(288_000);
      expect(await reader.next("push-fast", 0)).toEqual(opening);
      expect(await reader.next("push-fast", 1)).toEqual(chunk1A);
      const chunk2 = await reader.next("push-fast", 2);
      expect(chunk2.pcmBytes).toBe(96_000);
      expect(chunk2.final).toBe(true);
      expect(Buffer.concat(encode.mock.calls.map(([pcm]) => pcm))).toEqual(Buffer.concat(frames));
    } finally { releaseTail(); reader.close(); }
  });

  it("sends a <=4s push-ahead opening frame in one packet without splitting", async () => {
    const short = Buffer.alloc(180_000, 9);
    const readerShort = new MacReadAloud(async () => ({ stop: vi.fn(), chunks: (async function* () { yield short; })() }), () => 100, 45000, async p => p);
    try {
      const only = await readerShort.start("short-push", "Hi.", 100, [], "aac-m4a", 4 * SPEECH_PCM_BYTES, 1);
      expect(only.pcmBytes).toBe(180_000);
      if (!only.final) {
        expect((await readerShort.next("short-push", 1)).done).toBe(true);
      }
    } finally { readerShort.close(); }

    vi.useFakeTimers();
    let releaseTail!: () => void;
    const tail = new Promise<void>(resolve => { releaseTail = resolve; });
    const readerSlow = new MacReadAloud(async () => ({ stop: vi.fn(), chunks: (async function* () {
      yield Buffer.alloc(48_000, 4);
      await tail;
      yield Buffer.alloc(96_000, 5);
    })() }), () => 100, 45000, async p => p);
    try {
      const sent = vi.fn();
      const opening = readerSlow.start("slow-push", "Wait.", 100, [], "aac-m4a", 4 * SPEECH_PCM_BYTES, 1).then(v => { sent(); return v; });
      await vi.advanceTimersByTimeAsync(60);
      expect(sent).not.toHaveBeenCalled();
      await vi.advanceTimersByTimeAsync(80);
      expect((await opening).pcmBytes).toBe(48_000);
    } finally { releaseTail(); readerSlow.close(); vi.useRealTimers(); }
  });

  it("validates pushAhead schema bounds and requires compressed audio", () => {
    expect(watchPayloadSchema.safeParse({ version: 1, kind: "readAloud.start", requestId: "r", streamId: "s", text: "hi", audioEncoding: "aac-m4a", pushAhead: 1 }).success).toBe(true);
    expect(watchPayloadSchema.safeParse({ version: 1, kind: "readAloud.start", requestId: "r", streamId: "s", text: "hi", pushAhead: 1 }).success).toBe(false);
    expect(watchPayloadSchema.safeParse({ version: 1, kind: "readAloud.start", requestId: "r", streamId: "s", text: "hi", audioEncoding: "aac-m4a", pushAhead: 3 }).success).toBe(false);
    expect(watchPayloadSchema.safeParse({ version: 1, kind: "readAloud.next", requestId: "r", streamId: "s", sequence: 1, pushAhead: 1 }).success).toBe(true);
  });

  it("bounds batching without changing the legacy single-text request limit", async () => {
    const request = {version:1,kind:"readAloud.start",requestId:"r",streamId:"s",text:"x".repeat(480),following:Array(7).fill("y".repeat(480))};
    expect(watchPayloadSchema.safeParse(request).success).toBe(true);
    expect(watchPayloadSchema.safeParse({...request,following:Array(8).fill("y")}).success).toBe(false);
    expect(watchPayloadSchema.safeParse({...request,text:"x".repeat(481)}).success).toBe(false);
    expect(watchPayloadSchema.safeParse({...request,following:[""]}).success).toBe(false);
    expect(watchPayloadSchema.safeParse({...request,following:undefined,text:"x".repeat(12000)}).success).toBe(true);
    const f=fixture();try { const chunk=await f.reader.start("single","hello",f.time());expect(chunk.batch).toBeUndefined();expect(chunk.sentenceEnds).toBeUndefined(); }finally{f.reader.close();}
  });
});

describe("Paradee runtime", () => {
  const sha = (data: string) => createHash("sha256").update(data).digest("hex");
  function install(overrides: Record<string, unknown> = {}) {
    const dir = mkdtempSync(join(tmpdir(), "paradee-test-"));
    const python = join(dir, "python"), script = join(dir, "stream.py"), model = join(dir, "model.onnx"), config = join(dir, "config.json");
    // A stand-in interpreter: records how it was started and what it was sent, then streams one 4-byte frame and the end marker.
    writeFileSync(python, `#!/bin/sh\nprintf '%s\\n' "$@" > "${dir}/args.txt"\ncat > "${dir}/stdin.txt"\nprintf '\\000\\000\\000\\004\\001\\000\\002\\000\\000\\000\\000\\000'\n`);
    chmodSync(python, 0o755);
    writeFileSync(script, "# stand-in"); writeFileSync(model, "model bytes"); writeFileSync(config, "config bytes");
    const runtime = join(dir, "runtime.json");
    writeFileSync(runtime, JSON.stringify({ schema: 2, engine: "paradee", python, script, model, config, voice: "bm_fable", ...overrides }));
    const pins = { model: sha("model bytes"), config: sha("config bytes") };
    return { dir, runtime, pins, python, script, model, config, done: () => rmSync(dir, { recursive: true, force: true }) };
  }
  const start = (factory: SpeechFactory, text = "Hello there.") => factory(text, new AbortController().signal);
  async function drain(source: Awaited<ReturnType<SpeechFactory>>): Promise<Buffer[]> {
    const out: Buffer[] = []; for await (const part of { [Symbol.asyncIterator]: () => source.chunks }) out.push(part); return out;
  }

  it("starts the pinned runtime in isolated mode with the chosen voice and streams its audio", async () => {
    const r = install();
    try {
      const source = await start(localParadeeFactory(r.runtime, r.pins), "Read this aloud.");
      expect(await drain(source)).toEqual([Buffer.from([1, 0, 2, 0])]);
      expect(readFileSync(join(r.dir, "args.txt"), "utf8").trim().split("\n")).toEqual(["-I", r.script, r.model, r.config, "bm_fable"]);
      expect(JSON.parse(readFileSync(join(r.dir, "stdin.txt"), "utf8"))).toEqual({ text: "Read this aloud." });
    } finally { r.done(); }
  });
  it("fails closed when Paradee is not installed, is a different engine, or names an unknown voice", async () => {
    const r = install();
    try {
      await expect(start(localParadeeFactory(join(r.dir, "missing.json"), r.pins))).rejects.toThrow();
      for (const bad of [{ schema: 1 }, { engine: "woof" }, { voice: "af_unknown" }, { voice: undefined }, { python: "relative/python" }, { model: "model.onnx" }]) {
        const broken = install(bad);
        try { await expect(start(localParadeeFactory(broken.runtime, broken.pins))).rejects.toThrow("Paradee is not installed on this Mac"); }
        finally { broken.done(); }
      }
    } finally { r.done(); }
  });
  it("never starts the interpreter when the model or config does not match its pinned hash", async () => {
    const r = install();
    try {
      await expect(start(localParadeeFactory(r.runtime, { ...r.pins, model: sha("another model") }))).rejects.toThrow("model integrity");
      await expect(start(localParadeeFactory(r.runtime, { ...r.pins, config: sha("another config") }))).rejects.toThrow("config integrity");
      expect(() => readFileSync(join(r.dir, "args.txt"))).toThrow();
    } finally { r.done(); }
  });
  it("reuses verified resident model stat cache and still fails closed if modified", async () => {
    const dir = mkdtempSync(join(tmpdir(), "paradee-stat-cache-"));
    try {
      const python = join(dir, "python"), worker = join(dir, "worker.py"), stream = join(dir, "stream.py");
      const model = join(dir, "model.onnx"), config = join(dir, "config.json"), runtime = join(dir, "runtime.json");
      writeFileSync(python, `#!/usr/bin/env node
const rl = require("node:readline").createInterface({ input: process.stdin });
rl.on("line", line => {
  const r = JSON.parse(line);
  if (r.op === "ping") { process.stdout.write(JSON.stringify({ request: r.request, ready: true }) + "\\n"); return; }
  if (r.op === "start") { process.stdout.write(JSON.stringify({ request: r.request, done: false, pcm: "AQACAA==" }) + "\\n"); return; }
  if (r.op === "next") { process.stdout.write(JSON.stringify({ request: r.request, done: true, pcm: "" }) + "\\n"); return; }
  if (r.op === "stop") { process.stdout.write(JSON.stringify({ request: r.request, stopped: true }) + "\\n"); }
});
`);
      chmodSync(python, 0o755);
      writeFileSync(worker, "# worker"); writeFileSync(stream, "# stream");
      writeFileSync(model, "model-bytes-v1"); writeFileSync(config, "config-bytes-v1");
      writeFileSync(runtime, JSON.stringify({ schema: 2, engine: "paradee", workerProtocol: 1, python, worker, script: stream, model, config, voice: "af_heart" }));
      const factory = residentParadeeFactory(runtime, { model: sha("model-bytes-v1"), config: sha("config-bytes-v1") });
      try {
        await factory.prepare!();
        const first = await factory("First sentence.", new AbortController().signal);
        expect(await drain(first)).toEqual([Buffer.from([1, 0, 2, 0])]);
        writeFileSync(model, "tampered-model-bytes");
        await expect(factory("Second sentence.", new AbortController().signal)).rejects.toThrow("model integrity");
      } finally { factory.close?.(); }
    } finally { rmSync(dir, { recursive: true, force: true }); }
  });

  it("reports a failed run as an error, not as silence", async () => {
    const r = install();
    try {
      writeFileSync(r.python, "#!/bin/sh\ncat > /dev/null\nexit 1\n");
      const source = await start(localParadeeFactory(r.runtime, r.pins));
      await expect(drain(source)).rejects.toThrow();
    } finally { r.done(); }
  });
});
