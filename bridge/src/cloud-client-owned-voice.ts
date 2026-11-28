import { realtimeClosureConfirmed } from "./realtime-closure.js";
import { CloudVoiceDiagnostics } from "./cloud-voice-diagnostics.js";
import { z } from "zod";
import type { CompanionCloud } from "./cloud-voice-companion.js";
import type { CloudVoiceRpc, CloudVoiceRpcFactory } from "./cloud-realtime-voice.js";
import { CloudVoiceRpcRejected } from "./cloud-realtime-voice.js";
import type { CloudVoiceActions, CloudVoiceTurnActions } from "./cloud-voice-actions.js";
import type { CreateCloudCall } from "./cloud-call-transport.js";
import type { VoiceTransportState } from "./native-dot-protocol.js";
import { realtimeVoiceListResponseSchema } from "./schemas.js";
import { uniqueCloudModel } from "./cloud-model-identity.js";

type Selection = { model: string; effort: string; sourceId: string; observedAt: number };
type Delivery = (value: Record<string, unknown> & { version: 1; kind: string }) => Promise<void>;
type Call = { diagnostics: CloudVoiceDiagnostics; id: string; target: string; rpc: CloudVoiceRpc | null; rtcId: string | null;
  abort: AbortController; expires: number; attachDispatched: boolean; accepted: boolean; acknowledged: boolean; initialized: boolean;
  answerSent: boolean; ready: boolean; preparingReady: boolean; transport?: VoiceTransportState;
  start: Promise<void> | null; stop: Promise<void> | null; stopDispatched: boolean;
  actions: Map<string, CloudVoiceTurnActions>; completedTurns: Set<string>; pendingEvents: { id?: string | number; method: string; params: unknown }[] };

/** One native call attached to its selected cloud thread. Never dispatches a
 * transcript as another prompt and never manually speaks a backend result.
 */
export class ClientOwnedCloudVoice {
  private call: Call | null = null;
  private reconciling: Promise<boolean> | null = null;
  private nextReconcileAt = 0;
  constructor(private readonly cloud: CompanionCloud, private readonly factory: CloudVoiceRpcFactory,
    private readonly create: CreateCloudCall, private readonly approvals: CloudVoiceActions,
    private readonly selection: (threadId: string) => Selection | null, private readonly deliver: Delivery,
    private readonly changed: (threadId: string) => void = () => {}, private readonly now = Date.now) {}
  get active(): boolean { return this.call !== null; }
  owns(id: string): boolean { return this.call?.id === id; }
  snapshotChanged(_id: string): void { /* Native history remains authoritative. */ }
  private selected(id: string): void {
    if (!this.cloud.owns(id) || this.cloud.snapshot(id).status === "notLoaded")
      throw new Error("Open the selected cloud chat in its paired receiver before calling.");
  }
  async capability(target: string): Promise<Record<string, unknown>> {
    this.selected(target);
    const rpc = await this.factory(() => {}, () => {});
    try {
      const { voices } = realtimeVoiceListResponseSchema.parse(await rpc.request("thread/realtime/listVoices", {}));
      const snapshot = this.cloud.snapshot(target);
      return { realtimeApiAvailable: true, requiresHostReady: true, nativeCloudVoice: true,
        voices: voices.v1.includes("sol") ? { ...voices, defaultV1: "sol" } : voices,
        task: { id: target, title: snapshot.title, cwd: "", model: snapshot.cloudModel ?? null, effort: snapshot.cloudEffort?.label ?? null } };
    } finally { rpc.close(); }
  }
  private current(call: Call): void {
    if (this.call !== call || call.abort.signal.aborted) throw new Error("Native cloud call was cancelled.");
  }
  async start(id: string, target: string, sdp: string, voice: string): Promise<void> {
    if (this.call?.abort.signal.aborted || this.call?.stopDispatched) await this.reconcile(this.call);
    if (this.call) {
      if (this.call.id === id && this.call.target === target && !this.call.abort.signal.aborted) {
        if (this.call.start) await this.call.start;
        else if (!this.call.accepted) throw new Error("The prior native start remains unconfirmed. No new call was started.");
        return;
      }
      throw new Error("Another cloud call is active or awaiting confirmation.");
    }
    this.selected(target);
    z.object({ id: z.string().uuid(), target: z.string().uuid(), voice: z.string().min(1),
      sdp: z.string().startsWith("v=0").max(65_536) }).parse({ id, target, voice, sdp });
    if (!sdp.includes("m=audio")) throw new Error("A Watch audio offer is required.");
    const call: Call = { diagnostics: new CloudVoiceDiagnostics(id, this.now), id, target, rpc: null, rtcId: null, abort: new AbortController(), expires: this.now() + 45_000,
      attachDispatched: false, accepted: false, acknowledged: false, initialized: false, answerSent: false, ready: false, preparingReady: false,
      start: null, stop: null, stopDispatched: false, actions: new Map(), completedTurns: new Set(), pendingEvents: [] };
    this.call = call; this.mark(call, "start.preparing");
    const operation = (async () => {
      call.rpc = await this.factory((method, params) => { void this.received(call, { method, params }).catch(() => this.failed(call)); },
        () => { void this.failed(call); }, (id, method, params) => { void this.received(call, { id, method, params }).catch(() => this.failed(call)); });
      this.current(call);
      const modelSettings = await this.settings(call);
      const { voices } = realtimeVoiceListResponseSchema.parse(await call.rpc.request("thread/realtime/listVoices", {}));
      if (!voices.v1.includes(voice)) throw new Error("The selected native voice is unavailable. Refresh voice settings.");
      this.current(call);
      if (!call.rpc.identity) throw new Error("Native voice account identity is unavailable.");
      const created = await this.create({ threadId: target, sessionId: id, voice, sdp, model: modelSettings.model,
        effort: modelSettings.effort, accountIdentity: call.rpc.identity, signal: call.abort.signal,
        beforeDispatch: () => { this.current(call); modelSettings.revalidate(); this.mark(call, "call.create.dispatched"); } });
      call.rtcId = created.callId; this.current(call);
      // Watch requiresHostReady keeps its microphone muted through negotiation.
      await this.deliver({ version: 1, kind: "live.answer", callId: id, sdp: created.sdp });
      call.answerSent = true; this.current(call); modelSettings.revalidate();
      call.attachDispatched = true; this.mark(call, "attach.dispatched");
      await call.rpc.request("thread/realtime/start", { threadId: target, transport: { type: "existingCall", callId: created.callId },
        outputModality: "audio", version: "v3", realtimeSessionId: id, includeStartupContext: false,
        flushTranscriptTailOnSessionEnd: true,
        realtimeStartInstructions: "Realtime voice is active for this existing task. Preserve its original instructions, role, permissions, memory policy, ongoing work, model and reasoning effort. Prefix meaningful progress with [STATUS] and a final result, question or blocker with [COMPLETE]. [ANALYSIS] remains silent context. Never speak channel prefixes. Keep spoken answers concise. Do not create another chat or delegate to a replacement agent merely because voice is active.",
        realtimeEndInstructions: "Realtime voice has ended. Resume this task's original instructions, role, normal text-output policy, permissions, memory policy and ongoing work. Do not add realtime channel prefixes." });
      call.accepted = true; call.acknowledged = true; this.mark(call, "attach.accepted");
      if (!call.abort.signal.aborted) {
        for (const event of call.pendingEvents.splice(0)) await this.event(call, event);
        this.current(call);
        await this.ready(call);
      }
    })();
    call.start = operation;
    try { await operation; }
    catch (error) {
      // Before sideband attachment the selected chat has received no input and
      // Watch audio is muted. Close the Watch peer; never fall back in this call.
      if (!call.attachDispatched || (!call.accepted && error instanceof CloudVoiceRpcRejected && [-32600, -32601, -32602].includes(error.code))) {
        this.clear(call); await this.deliver({ version: 1, kind: "live.closed", callId: id, reason: "Native voice could not start." }).catch(() => undefined);
      }
      throw error;
    } finally { call.start = null; }
  }
  private async settings(call: Call): Promise<{ model: string; effort: string; revalidate: () => void }> {
    const rpc = call.rpc!;
    const observed = this.selection(call.target);
    const before = z.object({ thread: z.object({ id: z.literal(call.target), model: z.string().min(1), reasoningEffort: z.string().min(1) }) })
      .parse(await rpc.request("thread/read", { threadId: call.target, includeTurns: false })).thread;
    this.current(call);
    const resumed = z.object({ thread: z.object({ id: z.literal(call.target) }), model: z.string().min(1), reasoningEffort: z.string().min(1) })
      .parse(await rpc.request("thread/resume", { threadId: call.target, excludeTurns: true }));
    this.current(call);
    const revalidate = () => {
      this.current(call); this.selected(call.target);
      if (observed) {
        const fresh = this.selection(call.target);
        if (!fresh || fresh.sourceId !== observed.sourceId || fresh.model !== observed.model || fresh.effort !== observed.effort || fresh.observedAt < observed.observedAt)
          throw new Error("The selected chat settings changed before voice attachment.");
      }
    };
    if (observed || before.model !== resumed.model || before.reasoningEffort !== resumed.reasoningEffort) {
      if (!observed) throw new Error("Native cloud settings disagree. No voice call was created.");
      const catalog = z.object({ data: z.array(z.object({ displayName: z.string(), model: z.string(),
        supportedReasoningEfforts: z.array(z.object({ reasoningEffort: z.string() })) })), nextCursor: z.string().nullable().optional() })
        .parse(await rpc.request("model/list", { limit: 100, includeHidden: false }));
      const match = uniqueCloudModel(catalog.data, observed.model), effort = observed.effort.trim().toLowerCase();
      if (catalog.nextCursor || !match || match.model !== resumed.model || effort !== resumed.reasoningEffort ||
          !match.supportedReasoningEfforts.some(e => e.reasoningEffort === effort))
        throw new Error("Native cloud settings disagree. No voice call was created.");
    }
    revalidate(); return { model: resumed.model, effort: resumed.reasoningEffort, revalidate };
  }
  async transport(id: string, transport: VoiceTransportState): Promise<void> {
    const c = this.call; if (!c || c.id !== id || (c.transport && transport.seq <= c.transport.seq)) return;
    c.transport = transport; await this.ready(c);
  }
  private async ready(c: Call): Promise<void> {
    if (this.call !== c || c.abort.signal.aborted || !c.acknowledged || !c.initialized || !c.answerSent || c.ready || c.preparingReady ||
        c.transport?.peerState !== "connected" || !["connected", "completed"].includes(c.transport.iceState) || c.transport.channelState !== "open") return;
    c.preparingReady = true;
    try { await this.deliver({ version: 1, kind: "live.ready", callId: c.id }); this.current(c); c.ready = true; this.mark(c, "watch.ready"); }
    finally { c.preparingReady = false; }
  }
  heartbeat(id: string): void { const c = this.call; if (!c || c.id !== id || c.abort.signal.aborted) throw new Error("Native cloud call has ended."); c.expires = this.now() + 45_000; }
  async stop(id: string): Promise<void> {
    const c = this.call; if (!c || c.id !== id) return;
    if (c.stop) return c.stop;
    if (c.stopDispatched && await this.reconcile(c)) return;
    c.abort.abort();
    const operation = (async () => {
      await c.start?.catch(() => undefined); if (this.call !== c) return;
      if (c.attachDispatched && !c.accepted) throw new Error("Native attachment is unconfirmed. Check the selected call in Codex before reconnecting.");
      if (c.accepted) {
        if (c.stopDispatched) throw new Error("Native call closure is still unconfirmed.");
        c.stopDispatched = true; await c.rpc!.request("thread/realtime/stop", { threadId: c.target });
      }
      if (this.call !== c) return;
      this.clear(c); this.mark(c, "call.closed");
      await this.deliver({ version: 1, kind: "live.closed", callId: c.id, reason: "Call ended" });
    })();
    c.stop = operation; try { await operation; } finally { c.stop = null; }
  }
  private async reconcile(c: Call): Promise<boolean> {
    if (this.reconciling) return this.reconciling;
    if (this.now() < this.nextReconcileAt) return false;
    this.nextReconcileAt = this.now() + 15_000;
    const operation = (async () => {
      let rpc: CloudVoiceRpc | undefined;
      try {
        // A fresh read-only connection works even when the call's control socket
        // died. Bind to the original account; never resume or stop another owner.
        rpc = await this.factory(() => {}, () => {});
        if (!c.rpc?.identity || rpc.identity !== c.rpc.identity) return false;
        if (!await realtimeClosureConfirmed((m,p) => rpc!.request(m,p), c.target, c.id) || this.call !== c) return false;
        this.clear(c);
        await this.deliver({version:1,kind:"live.closed",callId:c.id,reason:"Call ended"});
        return true;
      } catch { return false; } finally { rpc?.close(); }
    })();
    this.reconciling = operation;
    try { return await operation; } finally { if (this.reconciling === operation) this.reconciling = null; }
  }
  async expire(): Promise<void> {
    const c = this.call; if (!c) return;
    if (c.abort.signal.aborted || c.stopDispatched) { await this.reconcile(c); return; }
    if (this.now() >= c.expires) await this.stop(c.id);
  }
  async close(): Promise<void> { const c = this.call; if (c) try { await this.stop(c.id); } finally { this.clear(c); } }
  private clear(c: Call): void { c.diagnostics.finish(); for (const a of c.actions.values()) a.close(); c.actions.clear(); c.pendingEvents.length = 0; c.rpc?.close(); if (this.call === c) this.call = null; }
  private async received(c: Call, event: { id?: string | number; method: string; params: unknown }): Promise<void> {
    if (this.call !== c || !c.attachDispatched) return;
    const p = z.object({ threadId: z.literal(c.target), sessionId: z.string().optional(), realtimeSessionId: z.string().optional() }).safeParse(event.params);
    if (!p.success) return;
    const session = p.data.sessionId ?? p.data.realtimeSessionId;
    if (session && session !== c.id && session !== c.rtcId) return;
    // Log only receipt from the transport, never internal queued-event replays.
    c.diagnostics.observe(event.method, event.params);
    await this.event(c, event);
  }
  private async event(c: Call, event: { id?: string | number; method: string; params: unknown }): Promise<void> {
    if (this.call !== c || !c.attachDispatched) return;
    const p = z.object({ threadId: z.literal(c.target), sessionId: z.string().optional(), realtimeSessionId: z.string().optional() }).passthrough().safeParse(event.params);
    if (!p.success) return;
    const session = p.data.sessionId ?? p.data.realtimeSessionId;
    if (session && session !== c.id && session !== c.rtcId) return;
    if (event.method === "thread/realtime/started") { c.initialized = true; if (session) c.accepted = true; await this.ready(c); return; }
    if (event.method === "thread/realtime/closed" && c.accepted) {
      if (!session && !await realtimeClosureConfirmed((m,p) => c.rpc!.request(m,p), c.target, c.id)) return;
      if (this.call !== c) return;
      this.clear(c); this.mark(c, "call.closed"); await this.deliver({ version: 1, kind: "live.closed", callId: c.id, reason: "Native call ended" }); return;
    }
    if (event.method === "thread/realtime/error") { await this.failed(c); return; }
    if (!c.acknowledged) {
      if (event.id === undefined && !["turn/started", "turn/completed", "serverRequest/resolved"].includes(event.method)) return;
      if (c.pendingEvents.length >= 64) throw new Error("Native voice event buffer is full.");
      c.pendingEvents.push(event); return;
    }
    if (c.abort.signal.aborted) return;
    if (event.method === "turn/started") {
      const turn = z.object({ turn: z.object({ id: z.string().min(1) }) }).safeParse(event.params);
      if (turn.success && !c.actions.has(turn.data.turn.id) && !c.completedTurns.has(turn.data.turn.id)) {
        if (c.completedTurns.size >= 128) throw new Error("Native voice turn limit reached.");
        c.actions.set(turn.data.turn.id, this.approvals.attachVoiceTurn(c.target, turn.data.turn.id, c.rpc!));
        for (const pending of c.pendingEvents.splice(0)) await this.event(c, pending);
      }
    }
    if (event.id !== undefined && event.method === "mcpServer/elicitation/request") {
      const turn = z.object({ turnId: z.string().min(1) }).safeParse(event.params);
      if (!turn.success || c.completedTurns.has(turn.data.turnId)) return;
      if (!c.actions.has(turn.data.turnId)) {
        if (c.pendingEvents.length >= 64) throw new Error("Native voice event buffer is full.");
        c.pendingEvents.push(event); return;
      }
    }
    for (const action of c.actions.values()) action.event(event);
    if (event.method === "turn/completed") {
      const turn = z.object({ turn: z.object({ id: z.string() }) }).safeParse(event.params);
      if (turn.success) { c.actions.get(turn.data.turn.id)?.close(); c.actions.delete(turn.data.turn.id); c.completedTurns.add(turn.data.turn.id); }
    }
    if (event.method === "thread/realtime/transcript/done" || event.method === "turn/completed") this.changed(c.target);
  }
  private async failed(c: Call): Promise<void> {
    if (this.call !== c) return;
    c.abort.abort();
    this.mark(c, "native.failure");
    await this.deliver({ version: 1, kind: "live.error", callId: c.id, message: "Native cloud voice lost its connection. Check the selected call before reconnecting." }).catch(() => undefined);
  }
  private mark(c: Call, stage: string): void { console.info(JSON.stringify({ message: "cloud.voice.native.timing", callId: c.id, threadId: c.target, stage, at: this.now() })); }
}
