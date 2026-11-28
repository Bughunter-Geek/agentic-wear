import type { NativeVoiceCommand, NativeVoiceEvent, VoiceTransportState } from "./native-dot-protocol.js";

type Delivery = (payload: Record<string, unknown> & { version: 1; kind: string }) => Promise<void>;
export interface NativeDotConnection {
  nativeVoiceAvailable(threadId: string): boolean;
  nativeVoiceReadiness?(threadId: string): string;
  configuredDot(threadId: string): { title: string } | null;
  nativeVoiceTarget?(threadId: string): { title: string } | null;
  voiceCommand(command: NativeVoiceCommand): void;
}
type Call = { id: string; threadId: string; dot: boolean; startedAt: number; expiresAt: number; accepted: boolean; answer: boolean; active: boolean; transportSeq: number; preparing: boolean; lastHeartbeatAt: number; lastHeartbeatLogAt: number | null; transport?: VoiceTransportState; continuityGrace: boolean };
const CONTROL_LEASE_MS = 45_000, CONTINUITY_MAX_GAP_MS = 90_000, RECOVERY_HEARTBEAT_MAX_AGE_MS = 15_000;
const healthyTransport = (call: Call): boolean => call.dot && call.active && !call.preparing && call.transport?.peerState === "connected" &&
  ["connected", "completed"].includes(call.transport.iceState) && call.transport.channelState === "open";
type EndReason = "watch" | "native" | "receiver-lost" | "expired" | "bridge-stop";
type TimingLog = (fields: { callId: string; stage: string; at: number; sinceStartMs: number;
  browserElapsedMs?: number; setupTiming?: NativeVoiceEvent["setupTiming"]; httpTiming?: NativeVoiceEvent["httpTiming"];
  allocationMode?: NativeVoiceEvent["allocationMode"]; statusCode?: number; endReason?: EndReason;
  heartbeatAgeMs?: number; stopDiagnostics?: NativeVoiceEvent["stopDiagnostics"] }) => void;

/** Account/call control stays in the native browser client; Watch WebRTC owns media. */
export class NativeDotVoice {
  private call: Call | null = null;
  // One bounded diagnostic tombstone. Late reports never act on a newer call.
  private lastClosed: { call: Call; until: number; reported: boolean } | null = null;
  get active(): boolean { return this.call !== null; }
  constructor(private readonly browser: NativeDotConnection, private readonly deliver: Delivery,
    private readonly now = () => Date.now(), private readonly log: TimingLog = () => {}) {}

  owns(callId: string): boolean { return this.call?.id === callId; }
  /** A Watch call (not a preparation) is running on this chat's page. */
  inCall(threadId: string): boolean { return this.call?.threadId === threadId && !this.call.preparing; }
  capability(threadId: string, observedReady?: boolean): Record<string, unknown> {
    const dot = this.browser.configuredDot(threadId);
    const target = dot ?? this.browser.nativeVoiceTarget?.(threadId);
    return { realtimeApiAvailable: Boolean(target && observedReady !== false && this.browser.nativeVoiceAvailable(threadId)), requiresHostReady: true,
      nativeDot: Boolean(dot), nativeBrowserVoice: true, nativeDotPreparation: false,
      ...(this.browser.nativeVoiceReadiness ? { readinessReason: observedReady === false && this.browser.nativeVoiceReadiness(threadId) === "ready"
        ? "stale-observation" : this.browser.nativeVoiceReadiness(threadId) } : observedReady === false ? { readinessReason: "stale-observation" } : {}),
      voices: { defaultV1: dot ? "dot" : "cloud" }, task: { id: threadId, title: target?.title ?? "Cloud chat", cwd: "", model: null, effort: null } };
  }
  start(callId: string, threadId: string, sdp: string, preparing = false): void {
    // Preparation clicks the native Call control; only an explicit Watch action may do that.
    if (preparing) throw new Error("Automatic call preparation is disabled. Tap Call to connect.");
    if (this.call) {
      if (this.call.id === callId && this.call.threadId === threadId) return;
      throw new Error("Another live voice call is active. End it before reconnecting.");
    }
    if (!(this.browser.configuredDot(threadId) ?? this.browser.nativeVoiceTarget?.(threadId)) || !this.browser.nativeVoiceAvailable(threadId))
      throw new Error(this.browser.configuredDot(threadId) ? "Open your selected Dot in Chrome with the current Watch receiver before connecting native voice." : "Open this cloud chat in Chrome with the current Watch receiver before connecting native voice.");
    if (!sdp.startsWith("v=0") || !sdp.includes("m=audio") || sdp.length > 65_536) throw new Error("A valid WebRTC audio offer is required");
    const call: Call = { id: callId, threadId, dot: Boolean(this.browser.configuredDot(threadId)), startedAt: this.now(), expiresAt: this.now() + CONTROL_LEASE_MS, accepted: false, answer: false, active: false, transportSeq: 0, preparing, lastHeartbeatAt: this.now(), lastHeartbeatLogAt: null, continuityGrace: false };
    this.call = call;
    try { this.command(call, { action: preparing ? "prepare" : "start", sdp }); this.timing(call, preparing ? "prepare.dispatched" : "start.dispatched"); }
    catch (error) { if (this.call === call) this.call = null; throw error; }
    // Do not await media here: Watch peer-state messages must remain dispatchable
    // while the native client creates and attaches its authenticated call.
  }
  activate(callId: string): void {
    const call = this.call;
    if (!call || call.id !== callId || !call.preparing || this.now() >= call.expiresAt) throw new Error("Preparation expired. Reconnect explicitly.");
    this.command(call, { action: "activate" });
    call.preparing = false; call.expiresAt = this.now() + 45_000;
    call.lastHeartbeatAt = this.now();
    this.timing(call, "prepare.activated");
  }
  transport(callId: string, transport: VoiceTransportState): void {
    const call = this.call;
    if (!call || call.id !== callId || transport.seq <= call.transportSeq) return;
    call.transportSeq = transport.seq;
    call.transport = transport;
    this.command(call, { action: "transport", transport });
    if (call.continuityGrace && !healthyTransport(call)) {
      call.expiresAt = Math.min(call.expiresAt, call.lastHeartbeatAt + CONTROL_LEASE_MS);
      void this.expire().catch(() => undefined);
    }
  }
  heartbeat(callId: string, authenticatedSentAt?: number): void {
    const call = this.call;
    if (!call || call.id !== callId) throw new Error("This call has ended. Reconnect explicitly.");
    if (call.preparing) throw new Error("Preparation has a fixed expiry");
    const at = this.now();
    // Retain the same established owner through one bounded control gap.
    // Neither queued old packets nor repeated timer callbacks move its cap.
    if (at >= call.expiresAt && !this.enterContinuityGrace(call)) {
      void this.expire().catch(() => undefined);
      throw new Error("This call expired. Reconnect explicitly.");
    }
    const heartbeatAgeMs = Math.max(0, Math.min(10_000_000, at - call.lastHeartbeatAt));
    // Only the already authenticated envelope timestamp is accepted here.
    // Recovery needs current Watch control, not packets queued during a stall.
    const fresh = authenticatedSentAt !== undefined && Number.isFinite(authenticatedSentAt) &&
      at - authenticatedSentAt >= -5_000 && at - authenticatedSentAt <= RECOVERY_HEARTBEAT_MAX_AGE_MS;
    if (call.continuityGrace && !fresh) {
      this.timing(call, "watch.heartbeat.stale", { callId, threadId: call.threadId, state: "heartbeat", heartbeatAgeMs });
      return;
    }
    if (call.continuityGrace) this.timing(call, "lease.revalidated", { callId, threadId: call.threadId, state: "heartbeat", heartbeatAgeMs });
    call.continuityGrace = false;
    call.lastHeartbeatAt = at;
    if (call.lastHeartbeatLogAt === null || at - call.lastHeartbeatLogAt >= 30_000 || heartbeatAgeMs > 15_000) {
      call.lastHeartbeatLogAt = at;
      this.timing(call, "watch.heartbeat", { callId: call.id, threadId: call.threadId, state: "heartbeat", heartbeatAgeMs });
    }
    call.expiresAt = this.now() + 45_000;
    this.command(call, { action: "heartbeat", ...(fresh ? { continuityConfirmed: true as const } : {}) },
      fresh ? Math.min(at + CONTROL_LEASE_MS, authenticatedSentAt! + RECOVERY_HEARTBEAT_MAX_AGE_MS) : undefined);
  }
  async stop(callId: string, reason = "Call ended", endReason: EndReason = "watch"): Promise<void> {
    const call = this.call;
    if (!call || call.id !== callId) return;
    this.call = null;
    this.lastClosed = { call, until: this.now() + 120_000, reported: false };
    this.timing(call, "call.closed", undefined, endReason);
    // Browser commands carry the call id. A delayed stop cannot close a later
    // call, and loss of the browser socket is handled by its own ownership lease.
    try { this.command(call, { action: "stop" }); }
    catch { /* The disconnected client releases its owned call on control loss. */ }
    await this.deliver({ version: 1, kind: "live.closed", callId, reason });
  }
  async event(value: NativeVoiceEvent): Promise<void> {
    const call = this.call;
    if (!call || value.callId !== call.id || value.threadId !== call.threadId) {
      const previous = this.lastClosed;
      if (previous && this.now() >= previous.until) this.lastClosed = null;
      else if (previous && !previous.reported && value.state === "closed" && value.stopDiagnostics &&
          value.callId === previous.call.id && value.threadId === previous.call.threadId) {
        previous.reported = true;
        this.timing(previous.call, "browser.closed.late", value);
      }
      return;
    }
    if (value.state === "progress") { this.timing(call, `browser.startup.${value.progressStage}`, value); }
    else if (value.state === "timing") { this.timing(call, `browser.http.${value.httpTiming?.phase}`, value); }
    else if (value.state === "heartbeat") { this.timing(call, "browser.heartbeat", value); }
    else if (value.state === "accepted") { call.accepted = true; this.timing(call, "browser.accepted", value); }
    else if (value.state === "answer" && call.accepted && !call.answer) {
      call.answer = true;
      this.timing(call, "browser.answer", value);
      await this.deliver({ version: 1, kind: "live.answer", callId: call.id, sdp: value.sdp });
      this.timing(call, "relay.answer.accepted");
    } else if (value.state === "active" && call.accepted && call.answer && !call.active && !call.preparing) {
      call.active = true;
      this.timing(call, "browser.active", value);
      await this.deliver({ version: 1, kind: "live.ready", callId: call.id });
      this.timing(call, "relay.ready.accepted");
    } else if (value.state === "failed" || value.state === "closed") {
      this.timing(call, `browser.${value.state}`, value);
      const cleanupFailed = value.setupTiming?.cleanupStartMs !== undefined && value.setupTiming.captureMs === undefined;
      await this.stop(call.id, value.state === "closed" ? (call.dot ? "your selected Dot ended the call" : "The cloud chat ended the call") : cleanupFailed
        ? "Chrome could not finish closing the previous your selected Dot call. Retry after it has closed."
        : (call.dot ? "your selected Dot could not connect its native call. Reconnect when it is available." : "The cloud chat could not connect its native call. Reconnect when it is available."), "native");
    }
  }
  async disconnected(): Promise<void> { if (this.call) await this.stop(this.call.id, "The native Dot browser disconnected. Reconnect when it is available.", "receiver-lost"); }
  async expire(): Promise<void> {
    const call = this.call;
    if (call && this.now() >= call.expiresAt) {
      if (this.enterContinuityGrace(call)) return;
      this.timing(call, "lease.expired", { callId: call.id, threadId: call.threadId, state: "heartbeat",
        heartbeatAgeMs: Math.max(0, Math.min(10_000_000, this.now() - call.lastHeartbeatAt)) });
      await this.stop(call.id, "Watch voice connection expired", "expired");
    }
  }
  async close(): Promise<void> { if (this.call) await this.stop(this.call.id, "Call ended", "bridge-stop"); }

  private enterContinuityGrace(call: Call): boolean {
    const until = call.lastHeartbeatAt + CONTINUITY_MAX_GAP_MS;
    if (!healthyTransport(call) || this.now() >= until) return false;
    if (!call.continuityGrace) {
      call.continuityGrace = true;
      this.timing(call, "lease.grace", { callId: call.id, threadId: call.threadId, state: "heartbeat",
        heartbeatAgeMs: Math.max(0, Math.min(10_000_000, this.now() - call.lastHeartbeatAt)) });
    }
    call.expiresAt = until;
    return true;
  }

  private timing(call: Call, stage: string, event?: NativeVoiceEvent, endReason?: EndReason): void {
    const at = this.now();
    this.log({ callId: call.id, stage, at, sinceStartMs: Math.max(0, at - call.startedAt),
      ...(event?.elapsedMs !== undefined ? { browserElapsedMs: event.elapsedMs } : {}),
      ...(event?.setupTiming ? { setupTiming: event.setupTiming } : {}),
      ...(event?.httpTiming ? { httpTiming: event.httpTiming } : {}),
      ...(event?.allocationMode ? { allocationMode: event.allocationMode } : {}),
      ...(event?.heartbeatAgeMs !== undefined ? { heartbeatAgeMs: event.heartbeatAgeMs } : {}),
      ...(event?.stopDiagnostics ? { stopDiagnostics: event.stopDiagnostics } : {}),
      ...(endReason ? { endReason } : {}),
      ...(event?.statusCode !== undefined ? { statusCode: event.statusCode } : {}) });
  }

  private command(call: Call, fields: { action: "start" | "prepare"; sdp: string } | { action: "transport"; transport: VoiceTransportState } | { action: "heartbeat"; continuityConfirmed?: true } | { action: "stop" | "activate" }, expiresAt = this.now() + CONTROL_LEASE_MS): void {
    this.browser.voiceCommand({ version: 1, kind: "native-voice", callId: call.id, threadId: call.threadId,
      expiresAt, ...fields });
  }
}
