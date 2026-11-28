import { describe, expect, it, vi } from "vitest";
import { LocalFluidVoiceTranscriber } from "../src/local-fluidvoice.js";
import { SelectableTranscriber } from "../src/selectable-transcriber.js";
import { watchPayloadSchema } from "../src/schemas.js";

const audio = new Uint8Array(2048);
const selected = async () => "fluid-parakeet-pro";

describe("Fluid Speech Pro via the desktop app", () => {
  it("passes AAC and MP4 to the app and checks its Pro provider identity", async () => {
    const post = vi.fn(async () => ({ text: "  Local dictation.  ", provider: "Fluid Speech Pro" }));
    const model = new LocalFluidVoiceTranscriber(selected, post);
    for (const mime of ["audio/aac", "audio/mp4"] as const) {
      expect(await model.transcribe(audio, mime)).toBe("Local dictation.");
      expect(post).toHaveBeenLastCalledWith(audio, mime);
    }
  });
  it("sends no audio if another model is selected, including a missing setting", async () => {
    const post = vi.fn();
    for (const id of ["fluid-parakeet-mini", "", "phonon2"]) {
      await expect(new LocalFluidVoiceTranscriber(async () => id, post).transcribe(audio, "audio/aac")).rejects.toThrow(/Select Fluid Speech Pro/u);
    }
    expect(post).not.toHaveBeenCalled();
  });
  it("rejects wrong-provider, empty, and malformed results without substituting a model", async () => {
    for (const result of [null, {}, { text: "wrong", provider: "Fluid Speech Mini" },
      { text: " ", provider: "Fluid Speech Pro" }, { text: 42, provider: "Fluid Speech Pro" }]) {
      await expect(new LocalFluidVoiceTranscriber(selected, async () => result).transcribe(audio, "audio/aac")).rejects.toThrow();
    }
  });
  it("validates audio bounds before reading settings or sending audio", async () => {
    const read = vi.fn(selected), post = vi.fn();
    const model = new LocalFluidVoiceTranscriber(read, post);
    for (const bytes of [new Uint8Array(), new Uint8Array(1023), new Uint8Array(1_300_001)]) {
      await expect(model.transcribe(bytes, "audio/aac")).rejects.toThrow(/between 1 KiB/u);
    }
    expect(read).not.toHaveBeenCalled(); expect(post).not.toHaveBeenCalled();
  });
  it("surfaces busy/unavailable errors and does not invoke the configured default", async () => {
    const fallback = { transcribe: vi.fn(async () => "fallback") };
    const fluidvoice = new LocalFluidVoiceTranscriber(selected, async () => { throw new Error("FluidVoice busy"); });
    const router = new SelectableTranscriber(fallback, { fluidvoice }, "bark");
    await expect(router.transcribe(audio, "audio/aac", "fluidvoice")).rejects.toThrow("FluidVoice busy");
    expect(fallback.transcribe).not.toHaveBeenCalled();
  });
  it("accepts the new wire choice and rejects unrelated model names", () => {
    const p = { version: 1, kind: "transcription.create", requestId: "fluid-test", threadId: null, audioBase64: "a".repeat(24), mimeType: "audio/aac" };
    expect(watchPayloadSchema.safeParse({ ...p, backend: "fluidvoice" }).success).toBe(true);
    expect(watchPayloadSchema.safeParse({ ...p, backend: "fluid-mini" }).success).toBe(false);
  });
  it("leaves Phonon-2 routing available", async () => {
    const phonon = { transcribe: vi.fn(async () => "phonon") };
    const router = new SelectableTranscriber(phonon, { phonon }, "phonon");
    expect(await router.transcribe(audio, "audio/aac", "phonon")).toBe("phonon");
  });
  it("keeps Bark/Whisper routing and does not prepare the Fluid desktop app on bridge startup", async () => {
    const bark = { prepare: vi.fn(), transcribe: vi.fn(async () => "bark") };
    const whisper = { transcribe: vi.fn(async () => "whisper") };
    const fluidvoice = { prepare: vi.fn(), transcribe: vi.fn(async () => "fluid") };
    const router = new SelectableTranscriber(bark, { bark, whisper, fluidvoice }, "bark");
    await router.prepare();
    expect(await router.transcribe(audio, "audio/aac")).toBe("bark");
    expect(await router.transcribe(audio, "audio/aac", "whisper")).toBe("whisper");
    expect(await router.transcribe(audio, "audio/aac", "fluidvoice")).toBe("fluid");
    expect(bark.prepare).not.toHaveBeenCalled(); expect(fluidvoice.prepare).not.toHaveBeenCalled();
  });
});
