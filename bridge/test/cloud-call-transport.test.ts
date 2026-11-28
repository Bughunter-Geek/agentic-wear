import { createHash } from "node:crypto";
import { expect, it, vi } from "vitest";
import { createCloudCallTransport, type CloudCallOffer } from "../src/cloud-call-transport.js";
const account = "test-account";
const token = `test.${Buffer.from(JSON.stringify({ "https://api.openai.com/auth": { chatgpt_account_id: account } })).toString("base64url")}.test`;
const identity = createHash("sha256").update(JSON.stringify(["https://codex-cloud-backend.chatgpt.com", account])).digest("hex");
const sdp = "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111";
const offer = (): CloudCallOffer => ({ threadId: "01a15d95-6cc0-76d3-bdac-2c9475c0e026", sessionId: "11111111-1111-4111-8111-111111111111",
  voice: "sol", sdp, model: "native-terra", effort: "high", accountIdentity: identity, signal: new AbortController().signal });
it("creates exactly one native 1.1 call with selected backend metadata, no transcript copies and no redirect", async () => {
  const fetcher = vi.fn<typeof fetch>(async () => new Response(sdp, { status: 201, headers: { location: "/calls/rtc_owned?ignored=true" } }));
  const before = vi.fn();
  expect(await createCloudCallTransport(async () => token, fetcher)({ ...offer(), beforeDispatch: before })).toEqual({ callId: "rtc_owned", sdp });
  expect(fetcher).toHaveBeenCalledOnce(); expect(before).toHaveBeenCalledOnce();
  const [url, init] = fetcher.mock.calls[0]!;
  expect(url).toBe("https://chatgpt.com/backend-api/wham/realtime/calls?intent=quicksilver&architecture=avas");
  expect(init).toMatchObject({ method: "POST", redirect: "error", headers: { "Thread-Id": offer().threadId, "OpenAI-Alpha": "quicksilver=v2" } });
  const body = JSON.parse(init!.body as string);
  expect(body.session).toMatchObject({ model: "gpt-live-1.1-codex", delegation: { type: "client" }, audio: { output: { voice: "sol" } } });
  expect(body.session.initial_items).toBeUndefined();
  expect(JSON.parse((init!.headers as Record<string, string>)["x-codex-turn-metadata"]!)).toEqual({ backend_model_name: "native-terra", backend_thinking_effort: "high" });
});
it("refuses changed account identity before any network write", async () => {
  const fetcher = vi.fn<typeof fetch>();
  await expect(createCloudCallTransport(async () => token, fetcher)({ ...offer(), accountIdentity: "other" })).rejects.toThrow("account changed");
  expect(fetcher).not.toHaveBeenCalled();
});
it("rejects invalid offers and canceled requests before credentials or HTTP", async () => {
  const credential = vi.fn(async () => token), fetcher = vi.fn<typeof fetch>();
  await expect(createCloudCallTransport(credential, fetcher)({ ...offer(), sdp: "invalid" })).rejects.toThrow();
  const controller = new AbortController(); controller.abort();
  await expect(createCloudCallTransport(credential, fetcher)({ ...offer(), signal: controller.signal })).rejects.toThrow();
  expect(credential).not.toHaveBeenCalled(); expect(fetcher).not.toHaveBeenCalled();
});
it("does not retry a network error or include its credential-bearing details", async () => {
  const fetcher = vi.fn<typeof fetch>(async () => { throw Error(`diagnostic ${token}`); });
  await expect(createCloudCallTransport(async () => token, fetcher)(offer())).rejects.toThrow("not confirmed");
  expect(fetcher).toHaveBeenCalledOnce();
});
it.each([401, 403, 429, 502])("does not retry HTTP %s or include the response body", async status => {
  const fetcher = vi.fn<typeof fetch>(async () => new Response("sensitive error detail", { status }));
  await expect(createCloudCallTransport(async () => token, fetcher)(offer())).rejects.toThrow(`HTTP ${status}`);
  expect(fetcher).toHaveBeenCalledOnce();
});
it.each([null, "/calls/not-rtc", "/calls/rtc_bad#fragment"])("refuses malformed call identity %s", async location => {
  const fetcher = vi.fn<typeof fetch>(async () => new Response(sdp, { headers: location ? { location } : {} }));
  await expect(createCloudCallTransport(async () => token, fetcher)(offer())).rejects.toThrow("call identity");
});
it("bounds the audio answer and rejects non-SDP responses", async () => {
  for (const body of ["not audio", sdp + "x".repeat(65_536)]) {
    const fetcher = vi.fn<typeof fetch>(async () => new Response(body, { headers: { location: "/calls/rtc_owned" } }));
    await expect(createCloudCallTransport(async () => token, fetcher)(offer())).rejects.toThrow();
    expect(fetcher).toHaveBeenCalledOnce();
  }
});
