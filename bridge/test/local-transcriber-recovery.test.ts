import { EventEmitter } from "node:events";
import { PassThrough } from "node:stream";
import { afterEach, describe, expect, it, vi } from "vitest";
const mocks = vi.hoisted(() => ({ spawn: vi.fn() }));
vi.mock("node:child_process", () => ({ spawn: mocks.spawn }));
import { LocalWhisperTranscriber } from "../src/local-whisper.js";

class Child extends EventEmitter {
  stdin = new PassThrough(); stdout = new PassThrough(); stderr = new PassThrough();
  exitCode: number | null = null; signalCode: string | null = null; killed = false;
  kill = vi.fn((_signal: string) => { this.killed = true; return true; });
  message(value: unknown) { this.stdout.write(JSON.stringify(value) + "\n"); }
  exit() { this.exitCode = 0; this.emit("exit", 0, null); }
}
const audio = new Uint8Array(2048);
function fixture() {
  const children: Child[] = [];
  mocks.spawn.mockImplementation(() => { const c = new Child(); children.push(c); return c; });
  return { worker: new LocalWhisperTranscriber("unused", "unused"), children };
}
afterEach(() => { vi.useRealTimers(); mocks.spawn.mockReset(); });

describe("local transcription recovery without replay", () => {
  it("bounds silent startup and ignores an old child's exit after replacement", async () => {
    vi.useFakeTimers(); const { worker, children } = fixture();
    const failed = expect(worker.prepare()).rejects.toThrow(/too long to start/);
    await vi.advanceTimersByTimeAsync(120_000); await failed;
    expect(children[0]!.kill).toHaveBeenCalledWith("SIGTERM");
    const prepared = worker.prepare(); children[1]!.message({ type: "ready" }); await prepared;
    children[0]!.exit();
    const result = worker.transcribe(audio, "audio/aac"); await Promise.resolve(); await Promise.resolve();
    const request = JSON.parse(children[1]!.stdin.read().toString()) as { id: string };
    children[1]!.message({ type: "result", id: request.id, text: "fresh result" });
    await expect(result).resolves.toBe("fresh result");
    const closing = worker.close(); children[1]!.exit(); await closing;
  });
  it("retires a stalled sequential worker, rejects queued callers, and never replays audio", async () => {
    vi.useFakeTimers(); const { worker, children } = fixture();
    const prepared = worker.prepare(); children[0]!.message({ type: "ready" }); await prepared;
    const first = expect(worker.transcribe(audio, "audio/aac")).rejects.toThrow(/too long/);
    const queued = expect(worker.transcribe(audio, "audio/aac")).rejects.toThrow(/too long/);
    await vi.advanceTimersByTimeAsync(120_000); await first; await queued;
    await vi.advanceTimersByTimeAsync(2_000);
    expect(children[0]!.kill).toHaveBeenCalledWith("SIGKILL");
    const next = worker.prepare(); children[1]!.message({ type: "ready" }); await next;
    expect(children[1]!.stdin.read()).toBeNull();
    const closing = worker.close(); children[1]!.exit(); children[0]!.exit(); await closing;
  });
  it("rejects an empty completed result immediately without a timeout", async () => {
    const { worker, children } = fixture();
    const prepared = worker.prepare(); children[0]!.message({ type: "ready" }); await prepared;
    const result = expect(worker.transcribe(audio, "audio/aac")).rejects.toThrow(/No speech/);
    await Promise.resolve(); await Promise.resolve();
    const request = JSON.parse(children[0]!.stdin.read().toString()) as { id: string };
    children[0]!.message({ type: "result", id: request.id, text: "  " }); await result;
    expect(children[0]!.kill).not.toHaveBeenCalled();
    const closing = worker.close(); children[0]!.exit(); await closing;
  });
  it("settles callers waiting for readiness when the bridge closes", async () => {
    const { worker, children } = fixture();
    const pending = expect(worker.prepare()).rejects.toThrow(/stopped/);
    const closing = worker.close(); children[0]!.exit(); await closing; await pending;
  });
});
