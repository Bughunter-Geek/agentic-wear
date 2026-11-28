import { expect, it, vi } from "vitest";
import { BridgeService } from "../src/bridge-service.js";

it("delivers Bark's own initial output without Phonon cleanup or Qwen even if finalIntent is set", async () => {
  const text = "I need five, no, six copies. Um, literal words.";
  const send = vi.fn();
  const rewrite = vi.fn();
  const reviseDraft = vi.fn();
  const transcribe = vi.fn(async () => text);
  const service = Object.create(BridgeService.prototype);
  Object.assign(service, { config: { defaultCwd: "/tmp" }, send, transcriber: { defaultBackend: "phonon", transcribe },
    draftEditor: { rewrite }, appServer: { reviseDraft } });
  await service.createTranscription({ version: 1, kind: "transcription.create", requestId: "bark-boundary", threadId: null,
    backend: "bark", finalIntent: true, mimeType: "audio/aac", audioBase64: Buffer.alloc(2048).toString("base64") });
  expect(transcribe).toHaveBeenCalledWith(expect.any(Buffer), "audio/aac", "bark");
  expect(send).toHaveBeenCalledWith(expect.objectContaining({ kind: "transcription.ready", text }));
  expect(send.mock.calls[0]![0].rawText).toBeUndefined();
  expect(rewrite).not.toHaveBeenCalled();
  expect(reviseDraft).not.toHaveBeenCalled();
});

it("retains explicit voice-edit behavior for an existing draft with Bark selected", async () => {
  const send = vi.fn();
  const rewrite = vi.fn(async () => ({ text: "Revised by explicit request." }));
  const service = Object.create(BridgeService.prototype);
  Object.assign(service, { config: { defaultCwd: "/tmp" }, send, transcriber: { transcribe: async () => "change the date" },
    draftEditor: { rewrite } });
  await service.createTranscription({ version: 1, kind: "transcription.create", requestId: "bark-edit", threadId: null,
    backend: "bark", localEdit: true, previousText: "Original draft", mimeType: "audio/aac", audioBase64: Buffer.alloc(2048).toString("base64") });
  expect(rewrite).toHaveBeenCalledWith("change the date", "Original draft", expect.objectContaining({ onPreparing: expect.any(Function) }));
  expect(send).toHaveBeenCalledWith(expect.objectContaining({ text: "Revised by explicit request.", revised: true }));
});
