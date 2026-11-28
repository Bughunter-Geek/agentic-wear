import { z } from "zod";
import type { ChatMessage } from "./app-server-client.js";
import type { CloudVoiceRpc, CloudVoiceRpcFactory } from "./cloud-realtime-voice.js";
import { WatchElicitationAdapter, type ElicitationRecord } from "./watch-elicitation.js";
import { exactNativeAppApproval, nativeAppApprovalContract } from "./watch-native-app-approval.js";
import { exactMcpToolConfirmation, mcpToolConfirmationContract } from "./watch-mcp-tool-approval.js";
import type { SharedApprovalLedger } from "./shared-approval-authority.js";
import { sanitizePublicText } from "./public-text.js";

type Event = { id?: string | number; method: string; params: unknown };
type Session = { threadId: string; turnId: string | null; generation: number; rpc?: CloudVoiceRpc;
  closed: boolean; queue: Event[]; timer?: ReturnType<typeof setTimeout> };
type Permission = { request: ElicitationRecord; session: Session; message: ChatMessage; key?: string };
type Outcome = "resolved" | "uncertain";
type Decision = { threadId: string; decision: string; scope?: string; result: Promise<Outcome>; settle: (outcome: Outcome) => void };
export type CloudActionConnection = { rpc: CloudVoiceRpc; accept(turnId: string): void; close(): void };
export type CloudVoiceTurnActions = { event(event: Event): void; close(): void };
type Options = { ledger: Pick<SharedApprovalLedger, "claim" | "consume">; pairingBinding: string[];
  canControl(threadId: string): boolean; changed(threadId: string): Promise<void> };

/** An accepted selected-cloud turn owns its callback connection, never a local executor.
 * Only the existing reviewed Cua forms can be answered, by an authenticated Watch decision.
 */
export class CloudVoiceActions {
  private generation = 0;
  private readonly sessions = new Set<Session>();
  private readonly permissions = new Map<string, Permission>();
  private readonly decisions = new Map<string, Decision>();
  private readonly adapter = new WatchElicitationAdapter(new Map([
    ["cua_repl", nativeAppApprovalContract], ["cua-driver", mcpToolConfirmationContract],
  ]), (token, state) => {
    const p = this.permissions.get(token);
    if (!p) return;
    p.message.canControl = false;
    p.message.approvalState = state === "expired" ? "expired" : state === "submitted" ? "decisionSent" : "requestResolved";
    if (state === "resolved") p.message.resolved = true;
    this.changed(p.session.threadId);
  });
  constructor(private readonly factory: CloudVoiceRpcFactory, private readonly options: Options) {}

  /** Native voice owns its socket across turns. This adapter owns only the
   * exact observed turn's approval capabilities, never that shared transport.
   */
  attachVoiceTurn(threadId: string, turnId: string, rpc: CloudVoiceRpc): CloudVoiceTurnActions {
    if (!threadId || !turnId || this.sessions.size >= 8) throw new Error("Native voice approval capacity is unavailable.");
    const session: Session = { threadId, turnId, generation: ++this.generation, closed: false, queue: [],
      rpc: { identity: rpc.identity, request: (method, params) => rpc.request(method, params), close: () => {},
        ...(rpc.respondElicitation ? { respondElicitation: (id, result) => rpc.respondElicitation!(id, result) } : {}) } };
    this.sessions.add(session);
    session.timer = setTimeout(() => this.release(session), 15 * 60_000); session.timer.unref();
    return { event: event => this.event(session, event), close: () => this.release(session) };
  }

  private changed(threadId: string): void {
    void this.options.changed(threadId).catch(() => console.warn(JSON.stringify({
      message: "cloud.voice.permission_delivery_failed", threadId })));
  }
  async connect(threadId: string): Promise<CloudActionConnection> {
    if (this.sessions.size >= 8) throw new Error("Cloud voice action connections are busy. Nothing was sent.");
    const session: Session = { threadId, turnId: null, generation: ++this.generation, closed: false, queue: [] };
    this.sessions.add(session);
    try {
      session.rpc = await this.factory((method, params) => this.event(session, { method, params }),
        () => this.release(session), (id, method, params) => this.event(session, { id, method, params }));
      if (session.closed) throw new Error("The cloud action connection closed before admission.");
      return { rpc: session.rpc, close: () => this.release(session), accept: turnId => {
        if (session.closed) return;
        session.turnId = turnId;
        // A new explicit request may join the same pending turn. Retire its old
        // transport capabilities before exposing callbacks from this connection.
        for (const prior of this.sessions) if (prior !== session && prior.threadId === threadId && prior.turnId)
          this.release(prior);
        session.timer = setTimeout(() => this.release(session), 15 * 60_000); session.timer.unref();
        for (const event of session.queue.splice(0)) this.event(session, event);
      } };
    } catch (error) { this.release(session); throw error; }
  }
  private event(session: Session, event: Event): void {
    if (session.closed) return;
    if (event.id === undefined && !["turn/completed", "serverRequest/resolved"].includes(event.method)) return;
    if (!session.turnId) {
      if (session.queue.length < 64) session.queue.push(event);
      else this.release(session);
      return;
    }
    const value = z.object({ threadId: z.literal(session.threadId) }).passthrough().safeParse(event.params);
    if (!value.success) return;
    if (event.id !== undefined) {
      if (event.method !== "mcpServer/elicitation/request") return; // No tool execution or automatic grants.
      const r = this.adapter.observe(event.id, session.generation, event.params, Date.now(), true);
      if (!r || r.turnId !== session.turnId || this.permissions.has(r.token)) return;
      const native = exactNativeAppApproval(r), exact = native?.detail ?? exactMcpToolConfirmation(r);
      let key: string | undefined;
      if (exact && this.options.canControl(r.threadId) && session.rpc?.identity && session.rpc.respondElicitation) {
        try {
          // Native Cua's stable call identity survives transport RPC-id changes.
          const callId = native ? (r.payload._meta as { callId: string }).callId : r.rpcId;
          const claim = this.options.ledger.claim([session.rpc.identity, ...this.options.pairingBinding],
            { ...r, rpcId: callId }, Date.now());
          if (claim) { key = claim.key; r.expiresAt = claim.expiresAt; this.adapter.limitExpiry(r.token, claim.expiresAt); }
        } catch { /* Missing durable authority: show the native prompt without controls. */ }
      }
      const detail = exact ?? `${sanitizePublicText(String(r.payload.message ?? r.payload.description ?? "Codex needs permission."))}\nReview this request in the selected chat on your computer.`;
      this.permissions.set(r.token, { request: r, session, key, message: {
        id: r.token, turnId: r.turnId!, role: "assistant", kind: "permission", text: detail,
        phase: "unknown", approvalId: r.token, canControl: !!key, resolved: false,
        approvalState: key ? "pending" : "unavailable", ...(native ? { approvalScope: native.scope } : {}),
      } });
      while (this.permissions.size > 100) {
        const oldest = this.permissions.keys().next().value!;
        const prior = this.permissions.get(oldest)!;
        this.adapter.resolve(prior.session.generation, prior.request.rpcId, prior.request.threadId);
        this.permissions.delete(oldest);
      }
      console.info(JSON.stringify({ message: "cloud.voice.permission_pending", threadId: r.threadId,
        turnId: r.turnId, provider: r.provider === "cua_repl" ? "cua_repl" : r.provider === "cua-driver" ? "cua-driver" : "other",
        canControl: !!key, scope: native?.scope }));
      this.changed(r.threadId);
    } else if (event.method === "serverRequest/resolved") {
      const resolved = z.object({ requestId: z.union([z.string(), z.number()]) }).safeParse(event.params);
      if (!resolved.success) return;
      for (const [token, p] of this.permissions) if (p.session === session && p.request.rpcId === resolved.data.requestId) {
        this.adapter.resolve(session.generation, p.request.rpcId, session.threadId);
        this.decisions.get(token)?.settle("resolved");
      }
    } else if (event.method === "turn/completed") {
      const done = z.object({ turn: z.object({ id: z.literal(session.turnId) }) }).safeParse(event.params);
      if (done.success) this.release(session, true);
    }
  }
  messages(threadId: string): ChatMessage[] {
    return [...this.permissions.values()].filter(p => p.request.threadId === threadId).map(p => ({ ...p.message,
      canControl: p.message.canControl && !p.session.closed && this.adapter.has(p.request.token) && this.options.canControl(threadId) }));
  }
  owns(approvalId: string): boolean { return this.permissions.has(approvalId) || this.decisions.has(approvalId); }
  respond(approvalId: string, decision: "accept" | "decline", threadId: string, scope?: "conversation"): Promise<Outcome> {
    const prior = this.decisions.get(approvalId);
    if (prior) {
      if (prior.threadId !== threadId || prior.decision !== decision || prior.scope !== scope)
        throw new Error("That permission decision belongs to another request or scope.");
      return prior.result;
    }
    const p = this.permissions.get(approvalId);
    if (!p || p.request.threadId !== threadId || p.message.approvalScope !== scope || !p.key ||
        p.session.closed || p.session.turnId !== p.request.turnId || !this.options.canControl(threadId) || !p.session.rpc?.respondElicitation)
      throw new Error("That exact cloud permission is unavailable. Review the selected chat.");
    const response = this.adapter.takeResponse(approvalId, { authenticatedOwner: true, generation: p.session.generation,
      threadId, activeTurn: p.session.turnId ?? undefined, digest: p.request.digest },
      { action: decision, content: decision === "accept" ? {} : null, _meta: scope && decision === "accept" ? { persist: "session" } : null }, Date.now());
    this.options.ledger.consume(p.key, p.request.digest, Date.now()); // Durable before the native write.
    let complete!: (outcome: Outcome) => void;
    const result = new Promise<Outcome>(resolve => { complete = resolve; });
    let finished = false;
    const settle = (outcome: Outcome) => {
      if (finished) return;
      finished = true; clearTimeout(timer); p.message.canControl = false;
      p.message.approvalState = outcome === "resolved" ? "requestResolved" : "uncertain";
      if (outcome === "resolved") p.message.resolved = true;
      complete(outcome); this.changed(threadId);
    };
    const timer = setTimeout(() => settle("uncertain"), 5_000); timer.unref();
    this.decisions.set(approvalId, { threadId, decision, scope, result, settle });
    while (this.decisions.size > 100) {
      const oldest = this.decisions.keys().next().value!;
      this.decisions.get(oldest)!.settle("uncertain"); this.decisions.delete(oldest);
    }
    try { p.session.rpc.respondElicitation(response.id, response.result); } catch { settle("uncertain"); }
    return result;
  }
  private release(session: Session, completed = false): void {
    if (session.closed) return;
    session.closed = true; clearTimeout(session.timer); this.sessions.delete(session); session.queue.length = 0;
    for (const [token, p] of this.permissions) if (p.session === session) {
      this.decisions.get(token)?.settle("uncertain");
      this.adapter.resolve(session.generation, p.request.rpcId, session.threadId);
      p.message.resolved = completed;
      p.message.approvalState = completed ? "requestResolved" : "unavailable";
      this.changed(session.threadId);
    }
    session.rpc?.close();
  }
  close(): void { for (const session of this.sessions) this.release(session); }
}
