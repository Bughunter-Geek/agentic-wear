import { afterEach, describe, expect, it, vi } from "vitest";
import { BridgeService } from "../src/bridge-service.js";
import { LocalDraftEditor } from "../src/draft-editor.js";
afterEach(() => { vi.useRealTimers(); vi.unstubAllEnvs(); vi.restoreAllMocks(); });
describe("slow initial dictation delivery", () => {
  it("delivers the entire transcript without another model wait after slow recognition", async () => {
    vi.useFakeTimers(); vi.stubEnv("AGENTIC_WEAR_DRAFT_FULL_OUTPUT", "1");
    vi.spyOn(console, "log").mockImplementation(() => undefined);
    const request = vi.fn<typeof fetch>();
    const text = "This is the first sentence. Keep all three sentences. Do not send anything yet.";
    const service = Object.create(BridgeService.prototype) as Record<string, unknown>;
    const send = vi.fn().mockResolvedValue(undefined);
    Object.assign(service, {
      transcriber: { defaultBackend: "phonon", transcribe: async () => { await vi.advanceTimersByTimeAsync(24_000); return text; } },
      draftEditor: new LocalDraftEditor(request), send,
    });
    await (service.createTranscription as (payload: unknown) => Promise<void>).call(service, {
      kind: "transcription.create", requestId: "fixture", threadId: null,
      audioBase64: Buffer.alloc(2048).toString("base64"), mimeType: "audio/aac", finalIntent: true,
    });
    expect(request).not.toHaveBeenCalled();
    expect(send).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({
      kind: "transcription.ready", text, rawText: text, editNotice: expect.stringContaining("Wording retained"),
    }));
  });
});
