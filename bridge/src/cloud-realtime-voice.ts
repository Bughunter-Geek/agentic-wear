import WebSocket from "ws";
import { createHash } from "node:crypto";
import { z } from "zod";
import { realtimeVoiceListResponseSchema } from "./schemas.js";
import type { CompanionCloud } from "./cloud-voice-companion.js";

type Delivery = (value: Record<string, unknown> & { version: 1; kind: string }) => Promise<void>;
type Notification = (method: string, params: unknown) => void;
export interface CloudVoiceRpc {
  readonly identity?: string;
  request(method: string, params: Record<string, unknown>): Promise<unknown>;
  respondElicitation?(id: string | number, result: unknown): void;
  close(): void;
}
export type CloudVoiceServerRequest = (id: string | number, method: string, params: unknown) => void;
export type CloudVoiceRpcFactory = (notification: Notification, disconnected: () => void, serverRequest?: CloudVoiceServerRequest) => Promise<CloudVoiceRpc>;
export class CloudVoiceRpcRejected extends Error {
  constructor(readonly code: number) { super("Codex rejected the cloud voice request."); }
}

/** Credentials are borrowed from the current sign-in, never refreshed, stored or logged. */
export function cloudVoiceRpcFactory(credential: () => Promise<string>, purpose: "voice" | "text" = "voice"): CloudVoiceRpcFactory {
  return async (notification, disconnected, serverRequest) => {
    const token = await credential();
    let accountId: string;
    try {
      const body = JSON.parse(Buffer.from(token.split(".")[1] ?? "", "base64url").toString("utf8")) as Record<string, unknown>;
      const auth = z.object({ chatgpt_account_id: z.string().min(1) }).parse(body["https://api.openai.com/auth"]);
      accountId = auth.chatgpt_account_id;
    } catch { throw new Error("Sign in to Codex again before starting cloud voice."); }
    // Same fixed first-party endpoint and handshake as the native desktop client.
    // Never accept an endpoint, account override or credential from the Watch/page.
    const socket = new WebSocket("wss://codex-cloud-backend.chatgpt.com/",
      ["codex-app-server", "codex-client.desktop", `openai-bearer.${token}`], {
        headers: { "ChatGPT-Account-Id": accountId, "X-OpenAI-Product-Sku": "codex" },
        handshakeTimeout: 8_000, maxPayload: 8 * 1024 * 1024, perMessageDeflate: false,
        followRedirects: false,
      });
    let sequence = 0, closed = false;
    const elicitations = new Set<string | number>();
    const pending = new Map<number, { resolve(value: unknown): void; reject(error: Error): void; timer: NodeJS.Timeout }>();
    const close = () => {
      if (closed) return;
      closed = true;
      for (const entry of pending.values()) { clearTimeout(entry.timer); entry.reject(new Error("Cloud voice connection closed.")); }
      pending.clear(); elicitations.clear(); socket.terminate();
    };
    socket.on("error", () => { if (!closed) { close(); disconnected(); } });
    socket.on("close", () => { if (!closed) { close(); disconnected(); } });
    socket.on("message", bytes => {
      let value: Record<string, unknown>;
      try { value = z.record(z.string(), z.unknown()).parse(JSON.parse(bytes.toString())); } catch { return; }
      if (value.method === undefined && typeof value.id === "number" && pending.has(value.id)) {
        const entry = pending.get(value.id)!; pending.delete(value.id); clearTimeout(entry.timer);
        if (value.error) {
          const error = z.object({ code: z.number() }).safeParse(value.error);
          entry.reject(new CloudVoiceRpcRejected(error.success ? error.data.code : -32603));
        } else entry.resolve(value.result);
      } else if (typeof value.method === "string" && value.id === undefined) {
        if (value.method === "serverRequest/resolved") {
          const resolved = z.object({ requestId: z.union([z.string(), z.number()]) }).safeParse(value.params);
          if (resolved.success) elicitations.delete(resolved.data.requestId);
        }
        notification(value.method, value.params);
      } else if (typeof value.method === "string" && (typeof value.id === "string" || typeof value.id === "number")) {
        // Never execute or automatically approve an inbound tool/permission request.
        if (value.method === "mcpServer/elicitation/request") elicitations.add(value.id);
        if (serverRequest) serverRequest(value.id, value.method, value.params);
        else notification("agenticWear/cloudActionRequired", {});
      }
    });
    const rpc: CloudVoiceRpc = { close,
      identity: createHash("sha256").update(JSON.stringify(["https://codex-cloud-backend.chatgpt.com", accountId])).digest("hex"),
      respondElicitation(id, result) {
        const decision = z.object({ action: z.enum(["accept", "decline", "cancel"]), content: z.union([z.object({}).strict(), z.null()]),
          _meta: z.object({ persist: z.literal("session") }).strict().nullable().optional() }).strict().parse(result);
        if (decision.action === "accept" && decision.content === null)
          throw new Error("An accepted empty permission form requires explicit content.");
        if (decision.action !== "accept" && (decision.content !== null || decision._meta != null))
          throw new Error("A declined permission cannot carry a grant.");
        if (closed || socket.readyState !== WebSocket.OPEN || !elicitations.delete(id))
          throw new Error("The native permission request is no longer attached to this connection.");
        socket.send(JSON.stringify({ id, result: decision }));
      }, request(method, params) {
      if (closed || socket.readyState !== WebSocket.OPEN) return Promise.reject(new Error("Cloud voice connection is unavailable."));
      return new Promise((resolve, reject) => {
        const id = ++sequence;
        const timer = setTimeout(() => { pending.delete(id); reject(new Error("Cloud voice acknowledgement timed out.")); }, 15_000);
        timer.unref(); pending.set(id, { resolve, reject, timer });
        socket.send(JSON.stringify({ id, method, params }), error => {
          if (!error) return;
          const entry = pending.get(id); if (!entry) return;
          pending.delete(id); clearTimeout(entry.timer); entry.reject(new Error("Cloud voice request delivery is uncertain."));
        });
      });
    } };
    try {
      await new Promise<void>((resolve, reject) => {
        socket.once("open", resolve);
        socket.once("error", () => reject(new Error("Could not connect cloud voice.")));
        socket.once("close", () => reject(new Error("Cloud voice connection closed before opening.")));
      });
      await rpc.request("initialize", { clientInfo: { name: `agentic_wear_cloud_${purpose}`, title: `Agentic Wear cloud ${purpose}`, version: "0.3.48" }, capabilities: { experimentalApi: true } });
      socket.send(JSON.stringify({ method: "initialized", params: {} }));
      return rpc;
    } catch (error) { close(); throw error; }
  };
}

type Call = { id: string; target: string; rpc: CloudVoiceRpc | null; expires: number; cancelled: boolean;
  dispatched: boolean; accepted: boolean; stopping: boolean; answer: string | null; answerSent: boolean;
  start: Promise<void> | null; stop: Promise<void> | null };

/** Opt-in native cloud attachment. No proxy, transcript imports or automatic retries. */
export class CloudRealtimeVoice {
  private call: Call | null = null;
  constructor(private readonly cloud: CompanionCloud, private readonly factory: CloudVoiceRpcFactory,
    private readonly deliver: Delivery, private readonly now = () => performance.now()) {}
  get active(): boolean { return this.call !== null; }
  owns(callId: string): boolean { return this.call?.id === callId; }
  snapshotChanged(_threadId: string): void { /* Native Codex persists its own transcript. */ }
  private selected(threadId: string): void {
    if (!this.cloud.owns(threadId) || this.cloud.snapshot(threadId).status === "notLoaded")
      throw new Error("Open the selected cloud chat in its paired receiver before calling.");
  }
  async capability(threadId: string): Promise<Record<string, unknown>> {
    this.selected(threadId);
    const rpc = await this.factory(() => {}, () => {});
    try {
      const result = realtimeVoiceListResponseSchema.parse(await rpc.request("thread/realtime/listVoices", {}));
      const voices = result.voices.v1.includes("sol") ? { ...result.voices, defaultV1: "sol" } : result.voices;
      const snapshot = this.cloud.snapshot(threadId);
      return { available: false, realtimeApiAvailable: true, voices, transport: "webrtc", entitlement: "unverified",
        blocker: "session_not_verified", requiresHostReady: false,
        task: { id: threadId, title: snapshot.title, cwd: "", model: snapshot.cloudModel ?? null, effort: snapshot.cloudEffort?.label ?? null } };
    } finally { rpc.close(); }
  }
  async start(id: string, target: string, sdp: string, voice: string): Promise<void> {
    if (this.call) {
      if (this.call.id === id && this.call.target === target && !this.call.cancelled) {
        if (this.call.start) await this.call.start;
        else if (!this.call.accepted) throw new Error("Cloud call delivery is still uncertain. No new call was started.");
        return;
      }
      throw new Error("Another cloud voice call is active or awaiting confirmation. End it before reconnecting.");
    }
    this.selected(target);
    if (!sdp.startsWith("v=0") || !sdp.includes("m=audio") || sdp.length > 65_536)
      throw new Error("A valid Watch audio offer is required.");
    const call: Call = { id, target, rpc: null, expires: this.now() + 45_000, cancelled: false,
      dispatched: false, accepted: false, stopping: false, answer: null, answerSent: false, start: null, stop: null };
    this.call = call;
    const operation = (async () => {
      call.rpc = await this.factory((method, params) => {
        void this.notification(call, method, params).catch(() => {});
      }, () => { void this.disconnected(call).catch(() => {}); });
      this.current(call);
      const [rawMetadata, rawVoices] = await Promise.all([
        call.rpc.request("thread/read", { threadId: target, includeTurns: false }),
        call.rpc.request("thread/realtime/listVoices", {}),
      ]);
      const metadata = z.object({ thread: z.object({ id: z.literal(target), model: z.string().nullish(), reasoningEffort: z.string().nullish() }) }).parse(rawMetadata);
      this.current(call);
      const { voices } = realtimeVoiceListResponseSchema.parse(rawVoices);
      if (!voices.v1.includes(voice)) throw new Error("This voice is unavailable for the cloud chat. Refresh voice settings.");
      this.current(call);
      // No model, effort, service tier, permission or instruction overrides.
      const resumed = z.object({ thread: z.object({ id: z.literal(target) }), model: z.string().nullish(), reasoningEffort: z.string().nullish() }).parse(
        await call.rpc.request("thread/resume", { threadId: metadata.thread.id, excludeTurns: true }));
      if (metadata.thread.model != null && resumed.model !== metadata.thread.model ||
          metadata.thread.reasoningEffort != null && resumed.reasoningEffort !== metadata.thread.reasoningEffort)
        throw new Error("Cloud chat settings changed while preparing voice. Check the selected model and effort in Codex before calling.");
      this.current(call);
      call.dispatched = true;
      await call.rpc.request("thread/realtime/start", { threadId: target, realtimeSessionId: id,
        transport: { type: "webrtc", sdp }, voice, outputModality: "audio", version: "v3",
        includeStartupContext: true, flushTranscriptTailOnSessionEnd: true });
      call.accepted = true;
      if (!call.cancelled) await this.sendAnswer(call);
    })();
    call.start = operation;
    try { await operation; }
    catch (error) {
      if (!call.dispatched || error instanceof CloudVoiceRpcRejected && [-32600, -32601, -32602].includes(error.code) && !call.accepted) this.clear(call);
      // A lost start response is not a rejection. Retain its fence; never fall back
      // to a companion or send another start while the native outcome is unknown.
      throw error;
    } finally { call.start = null; }
  }
  heartbeat(id: string): void {
    const call = this.call;
    if (!call || call.id !== id || call.cancelled) throw new Error("This voice call has ended.");
    call.expires = this.now() + 45_000;
  }
  async stop(id: string): Promise<void> {
    const call = this.call;
    if (!call || call.id !== id) return;
    if (call.stop) return call.stop;
    if (call.stopping) throw new Error("The previous cloud call's end is not confirmed. Check its status in Codex.");
    call.cancelled = true;
    const operation = (async () => {
      await call.start?.catch(() => {});
      if (this.call !== call) return;
      if (call.dispatched && !call.accepted) throw new Error("Cloud call delivery is uncertain. Check its status in Codex before reconnecting.");
      if (call.accepted) {
        call.stopping = true;
        try { await call.rpc!.request("thread/realtime/stop", { threadId: call.target }); }
        catch (error) { if (this.call === call) throw error; }
      }
      if (this.call !== call) return; // A native closed event already confirmed and reported it.
      this.clear(call);
      await this.deliver({ version: 1, kind: "live.closed", callId: id, reason: "Call ended" });
    })();
    call.stop = operation;
    try { await operation; } finally { call.stop = null; }
  }
  async expire(): Promise<void> { if (this.call && !this.call.cancelled && this.now() >= this.call.expires) await this.stop(this.call.id); }
  async close(): Promise<void> { if (this.call) { const call = this.call; try { await this.stop(call.id); } finally { call.rpc?.close(); } } }
  private current(call: Call): void { if (this.call !== call || call.cancelled) throw new Error("Cloud voice start was cancelled."); }
  private clear(call: Call): void { if (this.call === call) this.call = null; call.rpc?.close(); }
  private async sendAnswer(call: Call): Promise<void> {
    if (this.call !== call || !call.accepted || call.cancelled || call.answerSent || !call.answer) return;
    call.answerSent = true;
    await this.deliver({ version: 1, kind: "live.answer", callId: call.id, sdp: call.answer });
  }
  private async notification(call: Call, method: string, value: unknown): Promise<void> {
    if (this.call !== call) return;
    if (method === "agenticWear/cloudActionRequired") {
      await this.deliver({ version: 1, kind: "live.error", callId: call.id, message: "This cloud call needs action in Codex. Check the selected chat on desktop." });
      return;
    }
    const parsed = z.object({ threadId: z.string(), sessionId: z.string().optional(), realtimeSessionId: z.string().optional() }).passthrough().safeParse(value);
    if (!parsed.success || parsed.data.threadId !== call.target) return;
    const session = parsed.data.sessionId ?? parsed.data.realtimeSessionId;
    if (session !== undefined && session !== call.id) return;
    if (method === "thread/realtime/started" && session === call.id && call.dispatched) call.accepted = true;
    if (method === "thread/realtime/sdp" && call.dispatched) {
      const sdp = parsed.data.sdp;
      if (typeof sdp === "string" && sdp.startsWith("v=0") && sdp.includes("m=audio") && sdp.length <= 65_536) call.answer = sdp;
      await this.sendAnswer(call);
    } else if (method === "thread/realtime/closed" && call.accepted) {
      this.clear(call);
      await this.deliver({ version: 1, kind: "live.closed", callId: call.id, reason: "Cloud voice call ended" });
    } else if (method === "thread/realtime/error") {
      await this.deliver({ version: 1, kind: "live.error", callId: call.id, message: "Cloud voice failed. Check the call in Codex before reconnecting." });
    }
  }
  private async disconnected(call: Call): Promise<void> {
    if (this.call !== call) return;
    if (!call.dispatched) this.clear(call);
    await this.deliver({ version: 1, kind: "live.error", callId: call.id,
      message: "Cloud voice disconnected. Check the call in Codex before reconnecting." });
  }
}
