import { afterEach, describe, expect, it, vi } from "vitest";
import { LocalBarkTranscriber, isLocalBarkConfigured } from "../src/local-bark.js";
import { LocalWhisperTranscriber } from "../src/local-whisper.js";
import { SelectableTranscriber } from "../src/selectable-transcriber.js";
import { watchPayloadSchema } from "../src/schemas.js";

afterEach(() => { vi.restoreAllMocks(); vi.useRealTimers(); vi.unstubAllEnvs(); });

describe("optional Bark Clean", () => {
  it("keeps the current default and prepares only that backend", async () => {
    const phonon = { transcribe: vi.fn(async () => "phonon"), prepare: vi.fn(), close: vi.fn() };
    const bark = { transcribe: vi.fn(async () => "clean"), prepare: vi.fn(), close: vi.fn() };
    const router = new SelectableTranscriber(phonon, { phonon, bark }, "phonon");
    await router.prepare();
    expect(phonon.prepare).toHaveBeenCalledTimes(1);
    expect(bark.prepare).not.toHaveBeenCalled();
    expect(await router.transcribe(new Uint8Array(2048), "audio/aac")).toBe("phonon");
    expect(await router.transcribe(new Uint8Array(2048), "audio/aac", "bark")).toBe("clean");
    expect(await router.transcribe(new Uint8Array(2048), "audio/aac", "phonon")).toBe("phonon");
    await router.close();
    expect(phonon.close).toHaveBeenCalledTimes(1);
    expect(bark.close).toHaveBeenCalledTimes(1);
  });

  it("fails an unavailable Bark choice without falling back or invoking the default", async () => {
    const fallback = { transcribe: vi.fn(async () => "default") };
    const router = new SelectableTranscriber(fallback, {});
    await expect(router.transcribe(new Uint8Array(2048), "audio/aac", "bark")).rejects.toThrow(/not configured/u);
    expect(fallback.transcribe).not.toHaveBeenCalled();
  });

  it("accepts explicit Bark and legacy/Phonon/Whisper requests, but rejects unknown names", () => {
    const payload = { version: 1, kind: "transcription.create", requestId: "synthetic-1", audioBase64: "a".repeat(24), mimeType: "audio/aac", threadId: null };
    for (const backend of [undefined, "phonon", "whisper", "bark"]) {
      expect(watchPayloadSchema.safeParse({ ...payload, backend }).success).toBe(true);
    }
    expect(watchPayloadSchema.safeParse({ ...payload, backend: "unknown" }).success).toBe(false);
  });

  it("requires an explicit local trial path; no automatic setup or default switch", () => {
    vi.stubEnv("AGENTIC_WEAR_BARK_TRIAL_DIR", "");
    expect(isLocalBarkConfigured()).toBe(false);
    expect(() => new LocalBarkTranscriber()).toThrow(/not configured/u);
    vi.stubEnv("AGENTIC_WEAR_BARK_TRIAL_DIR", "relative/path");
    expect(() => new LocalBarkTranscriber()).toThrow(/absolute/u);
  });

  it("closes only its own child after an idle minute, with a fresh delay after use", async () => {
    vi.useFakeTimers();
    vi.spyOn(LocalWhisperTranscriber.prototype, "transcribe").mockResolvedValue("synthetic");
    const close = vi.spyOn(LocalWhisperTranscriber.prototype, "close").mockResolvedValue();
    const bark = new LocalBarkTranscriber("/isolated/trial");
    await bark.transcribe(new Uint8Array(2048), "audio/aac");
    await vi.advanceTimersByTimeAsync(59_000);
    expect(close).not.toHaveBeenCalled();
    await bark.transcribe(new Uint8Array(2048), "audio/aac");
    await vi.advanceTimersByTimeAsync(59_000);
    expect(close).not.toHaveBeenCalled();
    await vi.advanceTimersByTimeAsync(1_000);
    expect(close).toHaveBeenCalledTimes(1);
  });

  it("does not retire the Bark child while another request is active", async () => {
    vi.useFakeTimers();
    let finish!: (text: string) => void;
    vi.spyOn(LocalWhisperTranscriber.prototype, "transcribe")
      .mockResolvedValueOnce("first")
      .mockImplementationOnce(() => new Promise(resolve => { finish = resolve; }));
    const close = vi.spyOn(LocalWhisperTranscriber.prototype, "close").mockResolvedValue();
    const bark = new LocalBarkTranscriber("/isolated/trial");
    await bark.transcribe(new Uint8Array(2048), "audio/aac");
    const pending = bark.transcribe(new Uint8Array(2048), "audio/aac");
    await vi.advanceTimersByTimeAsync(120_000);
    expect(close).not.toHaveBeenCalled();
    finish("second");
    await pending;
    await vi.advanceTimersByTimeAsync(60_000);
    expect(close).toHaveBeenCalledTimes(1);
  });
});
