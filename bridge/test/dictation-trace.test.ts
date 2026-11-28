import { mkdtemp, readdir, readFile, rm, stat } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { afterEach, describe, expect, it, vi } from "vitest";
import { DictationTraces, formatDictationTrace } from "../src/dictation-trace.js";
import { watchPayloadSchema } from "../src/schemas.js";

const dirs: string[] = [];
afterEach(async () => { while (dirs.length > 0) await rm(dirs.pop()!, { recursive: true, force: true }); });
async function tempDir(): Promise<string> {
  const dir = await mkdtemp(join(tmpdir(), "dictation-trace-"));
  dirs.push(dir);
  return join(dir, "dictation");
}

describe("DictationTraces", () => {
  it("keeps its own audio copy and saves it privately only when a capture asks", async () => {
    const dir = await tempDir();
    const traces = new DictationTraces(dir, { now: () => Date.UTC(2026, 10, 25, 21, 30, 0) });
    const audio = Buffer.from("fake-aac-audio-bytes");
    traces.begin({ requestId: "req-1", audio, mimeType: "audio/aac", backend: "fluidvoice", polishRequested: true });
    audio.fill(0);
    traces.update("req-1", { heard: "um fix the login bug and update the readme", fastCleanup: "Fix the login bug and update the readme.",
      timings: { transcriberMs: 812 } });
    traces.update("req-1", { result: "- Fix the login bug\n- Update the README", outcome: "polished", finished: true,
      timings: { editMs: 1350, totalMs: 2200 } });
    await expect(readdir(dir)).rejects.toThrow();

    const trace = await traces.forCapture("req-1");
    expect(trace?.savedAudioPath).toBeDefined();
    expect(await readFile(trace!.savedAudioPath!, "utf8")).toBe("fake-aac-audio-bytes");
    expect((await stat(trace!.savedAudioPath!)).mode & 0o777).toBe(0o600);
    expect((await stat(dir)).mode & 0o777).toBe(0o700);
    // A second capture of the same dictation reuses the saved file.
    expect((await traces.forCapture("req-1"))?.savedAudioPath).toBe(trace!.savedAudioPath);
    expect(await readdir(dir)).toHaveLength(1);

    const message = formatDictationTrace(trace, { watchTimings: "stop→sent 640 ms · sent→ready 2600 ms" });
    expect(message).toContain("Dictation · Fluid Speech Pro · polish on:");
    expect(message).toContain(`Audio: ${trace!.savedAudioPath}`);
    expect(message).toContain("Heard: um fix the login bug and update the readme");
    expect(message).toContain("Fast cleanup: Fix the login bug and update the readme.");
    expect(message).toContain("Result (polished): - Fix the login bug\n  - Update the README");
    expect(message).toContain("Mac timings: transcribe 812 ms · edit 1350 ms · Mac total 2200 ms");
    expect(message).toContain("Watch timings: stop→sent 640 ms · sent→ready 2600 ms");
  });

  it("binds disclosures to the exact destination and clears idle audio without another lookup", async () => {
    vi.useFakeTimers();
    try {
      const traces = new DictationTraces(await tempDir(), { ttlMs: 5_000 });
      traces.begin({ requestId: "trace", threadId: "origin", audio: Buffer.from("sample"), mimeType: "audio/aac", backend: "fluidvoice", polishRequested: false });
      expect(traces.permitsDestination("trace", "origin")).toBe(true);
      expect(traces.permitsDestination("trace", "elsewhere")).toBe(false);
      expect(traces.permitsDestination("trace", "elsewhere", "third")).toBe(false);
      expect(traces.permitsDestination("trace", "elsewhere", "elsewhere")).toBe(true);
      const retained = await traces.forCapture("trace");
      await vi.advanceTimersByTimeAsync(5_001);
      expect(retained?.audio).toEqual(Buffer.alloc(6));
    } finally { vi.useRealTimers(); }
  });

  it("expires records and bounds how many it holds", async () => {
    let now = 1_000_000;
    const traces = new DictationTraces(await tempDir(), { now: () => now, ttlMs: 60_000, maxHeld: 2 });
    const start = (id: string) => traces.begin({ requestId: id, audio: Buffer.from("x".repeat(32)), mimeType: "audio/aac", backend: "fluidvoice", polishRequested: false });
    start("a"); start("b"); start("c");
    expect(traces.has("a")).toBe(false);
    expect(traces.has("c")).toBe(true);
    now += 61_000;
    expect(await traces.forCapture("c")).toBeUndefined();
  });

  it("describes a voice edit, a failure, and a missing record", () => {
    const traces = new DictationTraces("/nonexistent");
    traces.begin({ requestId: "e", audio: Buffer.alloc(0), mimeType: "audio/aac", backend: "fluidvoice", previousText: "Fix the bug.", polishRequested: false });
    traces.update("e", { heard: "make it a list", finished: true, failedStage: "rewrite", error: "Edit model timed out" });
    return traces.forCapture("e").then(trace => {
      const text = formatDictationTrace(trace, { singleLine: true });
      expect(text).toContain("Voice edit · Fluid Speech Pro: | Draft before: Fix the bug. | Heard: make it a list | Failed at rewrite: Edit model timed out");
      expect(formatDictationTrace(undefined, { watchTimings: "stop→sent 500 ms" })).toContain("details unavailable");
    });
  });

  it("accepts the private trace fields and rejects unsafe timing text", () => {
    const base = { version: 1, kind: "watch.capture.upload", requestId: "r1", captureId: "c1", chunkIndex: 0, chunkCount: 1,
      mediaType: "image/png", dataBase64: "iVBORw0KGgo=", threadId: null };
    expect(watchPayloadSchema.safeParse({ ...base, dictationRequestId: "req-1", dictationWatchTimings: "stop→sent 640 ms · shown 120 ms" }).success).toBe(true);
    expect(watchPayloadSchema.safeParse({ ...base, dictationWatchTimings: "<script>" }).success).toBe(false);
    expect(watchPayloadSchema.safeParse({ version: 1, kind: "transcription.create", requestId: "r2", audioBase64: "A".repeat(32),
      mimeType: "audio/aac", threadId: null, trace: true }).success).toBe(true);
  });
});

describe("BridgeService dictation records", () => {
  it("records a traced Fluid polish and adds it to a capture that names it", async () => {
    const { BridgeService } = await import("../src/bridge-service.js");
    const dir = await tempDir();
    const sent: Record<string, unknown>[] = [];
    const service = Object.create(BridgeService.prototype) as Record<string, unknown>;
    Object.assign(service, {
      config: { defaultCwd: "/tmp" },
      dictationTraces: new DictationTraces(dir),
      transcriber: { defaultBackend: "fluidvoice", transcribe: async () => "um fix the login bug and uh update the readme" },
      fluidCleanup: { clean: async () => ({ text: "Fix the login bug and update the readme.", outcome: "fluid_cleanup" }) },
      draftEditor: { polish: async (_text: string, fallback: () => unknown) => { await fallback(); return { text: "- Fix the login bug\n- Update the README", outcome: "polished" }; } },
      sendEditModel: async () => undefined,
      send: async (x: Record<string, unknown>) => { sent.push(x); },
    });
    const audio = Buffer.from("A".repeat(2048));
    const create = service.createTranscription as (p: unknown) => Promise<void>;
    await create.call(service, { kind: "transcription.create", requestId: "traced", threadId: null, backend: "fluidvoice", mimeType: "audio/aac",
      audioBase64: audio.toString("base64"), polish: true, trace: true });
    await create.call(service, { kind: "transcription.create", requestId: "untraced", threadId: null, backend: "fluidvoice", mimeType: "audio/aac",
      audioBase64: audio.toString("base64"), polish: true });
    expect(sent.filter(x => x.kind === "transcription.ready")).toHaveLength(2);

    const block = service.dictationBlock as (p: unknown, singleLine: boolean) => Promise<string>;
    const text = await block.call(service, { dictationRequestId: "traced", dictationWatchTimings: "stop→sent 700 ms" }, false);
    expect(text).toContain("Dictation · Fluid Speech Pro · polish on:");
    expect(text).toContain("Heard: um fix the login bug and uh update the readme");
    expect(text).toContain("Fast cleanup: Fix the login bug and update the readme.");
    expect(text).toContain("Result (polished): - Fix the login bug");
    expect(text).toContain("Watch timings: stop→sent 700 ms");
    expect(await readFile(join(dir, (await readdir(dir))[0]!), "utf8")).toBe("A".repeat(2048));
    // Without trace:true nothing is kept, and a capture without a dictation id adds nothing.
    expect(await block.call(service, { dictationRequestId: "untraced" }, false)).toContain("details unavailable");
    expect(await block.call(service, {}, false)).toBe("");
  });
});
