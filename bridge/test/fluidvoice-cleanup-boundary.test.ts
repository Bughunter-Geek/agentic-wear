import { describe, expect, it, vi } from "vitest";
import { BridgeService } from "../src/bridge-service.js";
import { FluidVoiceCleanup } from "../src/local-fluidvoice.js";

const audioBase64 = Buffer.alloc(2048).toString("base64");
function serviceWith(text: string, clean: (raw: string) => Promise<{ text: string; notice?: string; outcome?: string }>) {
  const send = vi.fn(), rewrite = vi.fn(), reviseDraft = vi.fn(), cleanup = vi.fn(clean);
  const service = Object.create(BridgeService.prototype);
  Object.assign(service, { config: { defaultCwd: "/tmp" }, send,
    transcriber: { defaultBackend: "bark", transcribe: async () => text }, draftEditor: { rewrite }, appServer: { reviseDraft },
    fluidCleanup: { clean: cleanup } });
  return { service, send, rewrite, reviseDraft, cleanup };
}

describe("FluidVoice initial dictation", () => {
  it("uses FluidVoice's own cleanup, never Qwen or the Phonon cleaner, and keeps the original restorable", async () => {
    const raw = "um so the the dot is uh hidden";
    const { service, send, rewrite, reviseDraft, cleanup } = serviceWith(raw, async () => ({ text: "So the dot is hidden.", outcome: "fluid_cleanup" }));
    await service.createTranscription({ version: 1, kind: "transcription.create", requestId: "fluid-test", threadId: null,
      backend: "fluidvoice", finalIntent: true, mimeType: "audio/aac", audioBase64 });
    expect(cleanup).toHaveBeenCalledWith(raw);
    expect(send).toHaveBeenCalledWith(expect.objectContaining({ kind: "transcription.ready", text: "So the dot is hidden.", rawText: raw }));
    expect(rewrite).not.toHaveBeenCalled(); expect(reviseDraft).not.toHaveBeenCalled();
  });

  it("delivers Fluid Speech Pro output unchanged, without an original, when cleanup leaves it as is", async () => {
    const text = "Fluid Speech Pro output.";
    const { service, send } = serviceWith(text, async raw => ({ text: raw, outcome: "fluid_cleanup_off" }));
    await service.createTranscription({ version: 1, kind: "transcription.create", requestId: "fluid-off", threadId: null,
      backend: "fluidvoice", mimeType: "audio/aac", audioBase64 });
    const sent = send.mock.calls[0]![0] as Record<string, unknown>;
    expect(sent).toMatchObject({ kind: "transcription.ready", text });
    expect(sent).not.toHaveProperty("rawText");
  });

  it("sends a spoken edit to the draft editor, not to cleanup", async () => {
    const { service, rewrite, cleanup } = serviceWith("change hidden to visible", async raw => ({ text: raw }));
    rewrite.mockResolvedValue({ text: "The dot is visible." });
    await service.createTranscription({ version: 1, kind: "transcription.create", requestId: "fluid-edit", threadId: null,
      backend: "fluidvoice", previousText: "The dot is hidden.", localEdit: true, mimeType: "audio/aac", audioBase64 });
    expect(rewrite).toHaveBeenCalledWith("change hidden to visible", "The dot is hidden.", expect.objectContaining({ onPreparing: expect.any(Function) }));
    expect(cleanup).not.toHaveBeenCalled();
  });
});

describe("FluidVoiceCleanup", () => {
  const selected = async () => true;
  it("returns Fluid Intelligence's cleaned text", async () => {
    const post = vi.fn(async () => ({ provider: "fluid-1", model: "fluid-1.1-splash", text: " So the dot is hidden. " }));
    expect(await new FluidVoiceCleanup(selected, post).clean("so the the dot is uh hidden"))
      .toEqual({ text: "So the dot is hidden.", outcome: "fluid_cleanup" });
  });
  it("sends nothing when FluidVoice's cleanup is off or not Fluid Intelligence", async () => {
    const post = vi.fn();
    expect(await new FluidVoiceCleanup(async () => false, post).clean("raw words")).toEqual({ text: "raw words", outcome: "fluid_cleanup_off" });
    expect(post).not.toHaveBeenCalled();
  });
  it("keeps the transcript when the result did not come from Fluid Intelligence", async () => {
    const result = await new FluidVoiceCleanup(selected, async () => ({ provider: "openai", text: "Other." })).clean("raw words here");
    expect(result).toMatchObject({ text: "raw words here", outcome: "fluid_cleanup_unverified" });
    expect(result.notice).toBeTruthy();
  });
  it("keeps the transcript, with a notice, when FluidVoice fails", async () => {
    const result = await new FluidVoiceCleanup(selected, async () => { throw new Error("400"); }).clean("raw words here");
    expect(result).toMatchObject({ text: "raw words here", outcome: "fluid_cleanup_unavailable" });
    expect(result.notice).toBeTruthy();
  });
  it("never lets cleanup drop a do-not instruction or a sentence", async () => {
    const prohibition = await new FluidVoiceCleanup(selected, async () => ({ provider: "fluid-1", text: "Delete the build folder." }))
      .clean("Um, do not delete the build folder.");
    expect(prohibition).toMatchObject({ text: "Um, do not delete the build folder.", outcome: "fluid_cleanup_prohibition_guard" });
    const raw = "The capture dot hides the clock on the home screen. Swiping back loses the screenshot attachment completely.";
    const dropped = await new FluidVoiceCleanup(selected, async () => ({ provider: "fluid-1", text: "The capture dot hides the clock on the home screen." }))
      .clean(raw);
    expect(dropped).toMatchObject({ text: raw, outcome: "fluid_cleanup_content_guard" });
  });
  it("accepts digits for spoken numbers and dropped fillers as the same content", async () => {
    const raw = "Hey Codex, uh, look at the battery drain on the watch. It went from eighty to sixty percent in an hour, which is way too much.";
    const cleaned = "Hey Codex, look at the battery drain on the watch. It went from 80 to 60% in an hour, which is way too much.";
    expect(await new FluidVoiceCleanup(selected, async () => ({ provider: "fluid-1", text: cleaned })).clean(raw))
      .toEqual({ text: cleaned, outcome: "fluid_cleanup" });
    const slow = "Okay so I think the the dictation is slow. Like it takes five seconds. Maybe it's the Mac, I'm not sure.";
    const tidy = "Okay, so I think the dictation is slow. It takes 5 seconds. Maybe it's the Mac, I'm not sure.";
    expect((await new FluidVoiceCleanup(selected, async () => ({ provider: "fluid-1", text: tidy })).clean(slow)).outcome).toBe("fluid_cleanup");
    // Dropping a hedge still counts: "I think" is the author's meaning, not a filler.
    const hedgeLost = await new FluidVoiceCleanup(selected, async () => ({ provider: "fluid-1", text: "The dictation is slow. It takes 5 seconds." }))
      .clean("I think the dictation is slow. It takes five seconds.");
    expect(hedgeLost.outcome).toBe("fluid_cleanup_content_guard");
  });
});
