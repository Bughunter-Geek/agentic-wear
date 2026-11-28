import { EventEmitter } from "node:events";
import { afterEach, beforeEach, expect, it, vi } from "vitest";
const { request, connectSpeechPeer, socket } = vi.hoisted(() => ({
  request: vi.fn(), connectSpeechPeer: vi.fn(), socket: { destroy: vi.fn() },
}));
vi.mock("../src/speech-socket.js", () => ({ connectSpeechPeer, services: { fluidvoice: { port: 47733 } } }));
vi.mock("node:http", () => ({ request }));
import { postFluidVoiceAudio } from "../src/local-fluidvoice.js";

let req: EventEmitter & { end: ReturnType<typeof vi.fn>; destroy: ReturnType<typeof vi.fn<(error: Error) => void>> };
beforeEach(() => {
  request.mockReset(); connectSpeechPeer.mockReset().mockResolvedValue(socket);
  req = Object.assign(new EventEmitter(), { end: vi.fn(), destroy: vi.fn<(error: Error) => void>() });
  req.destroy.mockImplementation((error: Error) => { req.emit("error", error); req.emit("close"); return req; });
});
afterEach(() => { vi.restoreAllMocks(); vi.useRealTimers(); });

function respond(status: number, body: string) {
  request.mockImplementation((_options, callback: (res: EventEmitter) => void) => {
    queueMicrotask(() => {
      const res = Object.assign(new EventEmitter(), { statusCode: status });
      callback(res); res.emit("data", Buffer.from(body)); res.emit("end"); req.emit("close");
    });
    return req;
  });
}

it("posts only to fixed loopback, bypasses proxy agents, and supplies in-memory audio and filename", async () => {
  respond(200, '{"provider":"Fluid Speech Pro","text":"Synthetic"}');
  const audio = new Uint8Array(2048);
  await expect(postFluidVoiceAudio(audio, "audio/aac")).resolves.toMatchObject({ text: "Synthetic" });
  expect(connectSpeechPeer).toHaveBeenCalledWith("fluidvoice", expect.any(AbortSignal));
  expect(request).toHaveBeenCalledWith(expect.objectContaining({
    hostname: "127.0.0.1", port: 47733, path: "/v1/transcribe", method: "POST",
    headers: { "content-type": "audio/aac", "content-length": "2048", "x-filename": "watch.aac" },
  }), expect.any(Function));
  expect(request.mock.calls[0]![0].createConnection()).toBe(socket);
  expect(req.end).toHaveBeenCalledWith(Buffer.from(audio));
});
it("labels an MP4 upload as m4a", async () => {
  respond(200, '{}'); await postFluidVoiceAudio(new Uint8Array(2048), "audio/mp4");
  expect(request.mock.calls[0]![0].headers["x-filename"]).toBe("watch.m4a");
});
it("rejects redirects and API failures without another request", async () => {
  for (const status of [302, 400, 503]) {
    request.mockClear(); respond(status, "private server diagnostic must not be echoed");
    await expect(postFluidVoiceAudio(new Uint8Array(2048), "audio/aac")).rejects.toThrow(/FluidVoice could not transcribe/u);
    expect(request).toHaveBeenCalledTimes(1);
  }
});
it("bounds response size and rejects malformed JSON", async () => {
  respond(200, "x".repeat(128 * 1024 + 1));
  await expect(postFluidVoiceAudio(new Uint8Array(2048), "audio/aac")).rejects.toThrow(/oversized/u);
  respond(200, "invalid");
  await expect(postFluidVoiceAudio(new Uint8Array(2048), "audio/aac")).rejects.toThrow(/invalid response/u);
});
it("reports a disabled local API without falling back", async () => {
  request.mockImplementation(() => {
    queueMicrotask(() => { req.emit("error", Object.assign(new Error("refused"), { code: "ECONNREFUSED" })); req.emit("close"); });
    return req;
  });
  await expect(postFluidVoiceAudio(new Uint8Array(2048), "audio/aac")).rejects.toThrow(/local API is unavailable/u);
  expect(request).toHaveBeenCalledTimes(1);
});
it("enforces a total deadline rather than waiting indefinitely for the app", async () => {
  const controller = new AbortController();
  const deadline = vi.spyOn(AbortSignal, "timeout").mockReturnValue(controller.signal);
  request.mockImplementation(options => {
    options.signal.addEventListener("abort", () => req.destroy(new Error("timed out")));
    return req;
  });
  const pending = expect(postFluidVoiceAudio(new Uint8Array(2048), "audio/aac")).rejects.toThrow(/timed out/u);
  await vi.waitFor(() => expect(request).toHaveBeenCalledTimes(1));
  expect(deadline).toHaveBeenCalledWith(120_000);
  controller.abort(); await pending;
  expect(req.destroy).toHaveBeenCalledTimes(1);
});

it("never passes a recording to HTTP when the connected peer is unverified", async () => {
  connectSpeechPeer.mockRejectedValue(new Error("Could not verify the signed local speech service"));
  await expect(postFluidVoiceAudio(new Uint8Array(2048), "audio/aac")).rejects.toThrow(/verify/);
  expect(request).not.toHaveBeenCalled();
});
