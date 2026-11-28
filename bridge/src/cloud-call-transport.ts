import { createHash } from "node:crypto";
import { z } from "zod";

const endpoint = "https://chatgpt.com/backend-api/wham/realtime/calls?intent=quicksilver&architecture=avas";
export const NATIVE_CLOUD_SPEECH_INSTRUCTIONS = "You are the conversational voice of this selected Codex chat. Use its native delegation for substantive questions, research, computer actions and tool requests; wait for its actual result. The attached chat retains its own model, instructions and permissions. Do not substitute your own substantive answer, invent results or claim tools are unavailable merely because you are the speech surface. User messages may be prefixed [USER] and attached-chat messages [BACKEND]. Speak a final answer once, faithfully and concisely. Do not read channel tags aloud. A greeting or goodbye may be answered briefly without a delegation. Avoid speculative acknowledgements and repeating or rephrasing an already spoken answer while the user is silent. Respect the user's pauses and corrections. Never invent user speech or treat old context as a new request.";
export type CloudCallOffer = { threadId: string; sessionId: string; voice: string; sdp: string;
  model: string; effort: string; accountIdentity: string; signal: AbortSignal; beforeDispatch?: () => void };
export type CreatedCloudCall = { callId: string; sdp: string };
export type CreateCloudCall = (offer: CloudCallOffer) => Promise<CreatedCloudCall>;

/** Same client-owned call contract observed in the installed desktop controller.
 * No redirects, retries, token refresh, selected-model changes or transcript copies.
 */
export function createCloudCallTransport(credential: () => Promise<string>, fetcher: typeof fetch = fetch): CreateCloudCall {
  return async offer => {
    z.object({ threadId: z.string().uuid(), sessionId: z.string().uuid(), voice: z.string().regex(/^[a-z]+$/).max(32),
      model: z.string().min(1).max(128), effort: z.string().min(1).max(32),
      sdp: z.string().startsWith("v=0").max(65_536) }).parse(offer);
    if (!offer.sdp.includes("m=audio")) throw new Error("A Watch audio offer is required.");
    offer.signal.throwIfAborted();
    const token = await credential();
    let account: string;
    try {
      const body = JSON.parse(Buffer.from(token.split(".")[1] ?? "", "base64url").toString("utf8")) as Record<string, unknown>;
      account = z.object({ chatgpt_account_id: z.string().min(1) }).parse(body["https://api.openai.com/auth"]).chatgpt_account_id;
    } catch { throw new Error("The existing Codex sign-in could not be verified."); }
    const identity = createHash("sha256").update(JSON.stringify(["https://codex-cloud-backend.chatgpt.com", account])).digest("hex");
    if (identity !== offer.accountIdentity) throw new Error("The Codex account changed before voice creation. No call was requested.");
    offer.signal.throwIfAborted();
    const metadata = JSON.stringify({ backend_model_name: offer.model, backend_thinking_effort: offer.effort })
      .replace(/[\u007f-\uffff]/g, c => `\\u${c.charCodeAt(0).toString(16).padStart(4, "0")}`);
    let response: Response;
    try {
      offer.beforeDispatch?.();
      response = await fetcher(endpoint, { method: "POST", redirect: "error",
        signal: AbortSignal.any([offer.signal, AbortSignal.timeout(15_000)]),
        headers: { Authorization: `Bearer ${token}`, "ChatGPT-Account-Id": account,
          "Content-Type": "application/json", "OpenAI-Alpha": "quicksilver=v2", "Thread-Id": offer.threadId,
          originator: "Codex Desktop", "User-Agent": "OpenAI File Downloader, XaiImageApiFetch/1.0", "x-codex-turn-metadata": metadata },
        body: JSON.stringify({ sdp: offer.sdp, session: { model: "gpt-live-1.1-codex", voice_session_id: offer.sessionId, instructions: NATIVE_CLOUD_SPEECH_INSTRUCTIONS,
          audio: { output: { voice: offer.voice } }, delegation: { type: "client" } } }) });
    } catch { throw new Error("Native voice creation was not confirmed. No automatic retry was made."); }
    if (!response.ok) {
      await response.body?.cancel();
      throw new Error(`Native voice creation returned HTTP ${response.status}. No automatic retry was made.`);
    }
    const location = response.headers.get("location");
    const callId = location?.split("?")[0]?.split("/").at(-1);
    if (!callId || !/^rtc_[A-Za-z0-9_-]{1,200}$/.test(callId)) {
      await response.body?.cancel(); throw new Error("Native voice returned no valid call identity. Check Codex before retrying.");
    }
    const reader = response.body?.getReader();
    if (!reader) throw new Error("Native voice returned no audio answer.");
    const chunks: Uint8Array[] = []; let size = 0;
    try {
      while (true) {
        const part = await reader.read(); if (part.done) break;
        size += part.value.length;
        if (size > 65_536) throw new Error("Native voice returned an oversized audio answer.");
        chunks.push(part.value);
      }
    } catch { await reader.cancel().catch(() => undefined); throw new Error("Native voice audio answer was not confirmed."); }
    const sdp = Buffer.concat(chunks).toString("utf8");
    if (!sdp.startsWith("v=0") || !sdp.includes("m=audio")) throw new Error("Native voice returned an invalid audio answer.");
    return { callId, sdp };
  };
}
