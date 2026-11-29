import { randomUUID } from "node:crypto";
import { MacReadAloud } from "./local-speech.js";
import { ClientOwnedCloudVoice } from "./cloud-client-owned-voice.js";
import { createCloudCallTransport } from "./cloud-call-transport.js";
import { NativeCloudTextHistory } from "./cloud-text-history.js";
import { CloudRecoveryPicker, RECOVERY_REVISION_PREFIX } from "./cloud-recovery-picker.js";
import type { CloudCapabilities } from "./cloud-picker.js";
import { CloudSettingsResync } from "./cloud-settings-resync.js";
import { NativeCloudText, NativeCloudTextUncertain } from "./cloud-text-native.js";
import { CloudRealtimeVoice, cloudVoiceRpcFactory } from "./cloud-realtime-voice.js";
import { CloudVoiceCompanion } from "./cloud-voice-companion.js";
import { CloudVoiceActions } from "./cloud-voice-actions.js";
import { snapshotReplacementKey } from "./snapshot-replacement.js";
import { chatSnapshotRevision, sessionsDirectoryRevision } from "./snapshot-revision.js";
import { cloudHistoryPayloads } from "./cloud-history-push.js";
import { TurnTiming } from "./turn-timing.js";
import { LiveVoice } from "./live-voice.js";
import { LiveApprovalView } from "./live-approval-view.js";
import { NativeDotVoice } from "./native-dot-voice.js";
import { CloudTextProof } from "./cloud-text-proof.js";
import { CloudTextSession } from "./cloud-text-session.js";
import { BrowserSendNotSentError, BrowserSendUncertainError, CloudOpenRefusedError, DesktopCloudReceiver } from "./desktop-cloud-receiver.js";
import { MAX_CLOUD_IMAGE_BASE64_CHARS, MAX_CLOUD_IMAGE_BYTES, MAX_CLOUD_MEDIA_CHUNK_BYTES, MAX_CLOUD_VIDEO_BYTES, type CloudMediaAttachment } from "./desktop-cloud-protocol.js";
import { mergeSessionInventory } from "./session-inventory.js";
import { T3DeliveryUncertainError, T3RequestError, T3Source, T3UnavailableError, isT3Id, type T3Catalog, type T3CompletionEvent } from "./t3-source.js";
import { T3CompletionMonitor } from "./t3-completions.js";
import type { BridgeConfig } from "./config.js";
import { TurnReceipts } from "./turn-receipts.js";
import { SharedApprovalLedger, sharedServerOptions } from "./shared-approval-authority.js";
import { configPath, writeConfig } from "./config.js";
import { registerSharedCodexChat } from "./shared-codex-chat.js";
import { CryptoBox, type SealedLocalPayload } from "./crypto-box.js";
import {
  AppServerClient,
  ForeignThreadSelectionError,
  ForeignThreadSteerError,
  FastModeUnavailableError,
  TurnDeliveryUncertainError,
  readPersistedFollowUpMode,
  type ActiveFollowUpMode,
  type ModelView,
  type ApprovalEvent,
  type QuestionEvent,
  buildQuestionReplyText,
  type SessionView,
  type TerminalEvent,
  type ExternalTurnBaseline,
  type RealtimeVoiceCapability,
  type TurnSubmissionResult,
} from "./app-server-client.js";
import { RelayClient, RelayUnavailableError, delay } from "./relay-client.js";
import { shouldWakeWatch } from "./wake-policy.js";
import { ReplayGuard } from "./replay-guard.js";
import { processAuthenticatedEnvelope } from "./inbound-envelope.js";
import { followUpActionSchema, watchPayloadSchema, type FollowUpAction, type WatchPayload, type WireEnvelope } from "./schemas.js";
import type { Transcriber } from "./transcriber.js";
import { cleanPhononFillers, type CleanupDiagnostics } from "./filler-cleanup.js";
import type { ExplicitCorrectionDiagnostics } from "./explicit-correction.js";
import { LocalDraftEditor, startOllama, type DraftEdit } from "./draft-editor.js";
import { FluidVoiceCleanup } from "./local-fluidvoice.js";
import { MAX_AUDIO_BYTES } from "./limits.js";
import { sanitizePublicText } from "./public-text.js";
import { homedir } from "node:os";
import { join } from "node:path";
import { MAX_CAPTURE_ATTACHMENTS, WatchCaptureAssembler, formatWatchCaptureMessage } from "./watch-capture.js";
import { DictationTraces, formatDictationTrace } from "./dictation-trace.js";
import { z } from "zod";

type SendablePayload = Record<string, unknown> & { version: 1; kind: string };
// Keep actual catalog evidence and scope. The projection timestamp alone does
// not establish new picker choices or extend their validity.
function withoutPickerProjectionTime<T extends { cloudCapabilities?: CloudCapabilities }>(view: T): T {
  const capability = view.cloudCapabilities;
  return capability ? { ...view, cloudCapabilities: { ...capability, observedAt: 0 } } : view;
}

type FeedbackProducer = { fingerprint: string };
type WaitingLiveStart = { callId: string; cancelled: boolean };
const LIVE_START_HANDOFF_WAIT_MS = 5_000;
const LIVE_START_HANDOFF_POLL_MS = 100;
const LIVE_STOP_TOMBSTONE_MS = 120_000;
const LIVE_STOP_TOMBSTONE_LIMIT = 128;

/** A live desktop queue is progress, not proof of delivery or an error. */
export function browserQueueProgress(error: unknown, requestId: string, threadId: string | null): "queued" | "sending" | undefined {
  if (!(error instanceof BrowserSendUncertainError) || !threadId || error.result.requestId !== requestId ||
      error.result.threadId !== threadId || error.result.outcome !== "uncertain") return undefined;
  const queue = error.result.browserQueue;
  return queue?.id && (queue.state === "queued" || queue.state === "sending") ? queue.state : undefined;
}
const pendingTurnSchema = z.object({
  requestId: z.string().min(1).max(128),
  threadId: z.string().min(1).max(128),
  text: z.string().trim().min(1).max(12_000),
  model: z.string().min(1).max(128).nullable(),
  effort: z.string().min(1).max(32).nullable(),
  followUpAction: followUpActionSchema.default("default"),
  fastMode: z.boolean().optional(),
  createdAt: z.number().int().positive(),
  blockedReason: z.string().min(1).max(1200).optional(),
  blockedDeliveryUncertain: z.boolean().optional(),
  externalAttempt: z.object({
    attemptedAt: z.number().int().positive(),
    userMessageIds: z.array(z.string().min(1).max(128)).max(200),
  }).strict().optional(),
}).strict();
type PendingTurn = z.infer<typeof pendingTurnSchema>;
type StoredPendingTurn = { payload: PendingTurn; sealed: SealedLocalPayload };

export class BridgeService {
  private readonly ownedThreads: Set<string>;
  private readonly crypto: CryptoBox;
  private readonly appServer: AppServerClient;
  private readonly liveVoice: LiveVoice;
  private readAloudInstance?: MacReadAloud;
  // Ephemeral, bounded categories allow a private Watch diagnostic to identify a matching Mac failure.
  private readAloudFailuresInstance?: Map<string, { category: string; at: number }>;
  private get readAloudFailures(): Map<string, { category: string; at: number }> {
    return this.readAloudFailuresInstance ??= new Map();
  }
  private get readAloud(): MacReadAloud { return this.readAloudInstance ??= new MacReadAloud(); }
  private readonly cloudVoice: CloudVoiceCompanion;
  private readonly cloudRealtimeVoice: CloudRealtimeVoice | null;
  private readonly clientOwnedCloudVoice: ClientOwnedCloudVoice | null;
  private get selectedCloudVoice(): CloudVoiceCompanion | CloudRealtimeVoice | ClientOwnedCloudVoice {
    return this.clientOwnedCloudVoice?.active ? this.clientOwnedCloudVoice : this.cloudRealtimeVoice ?? this.cloudVoice;
  }
  private cloudVoiceForThread(threadId: string): CloudVoiceCompanion | CloudRealtimeVoice | ClientOwnedCloudVoice {
    return this.clientOwnedCloudVoice && process.env.AGENTIC_WEAR_CLIENT_OWNED_CLOUD_VOICE_THREAD === threadId
      ? this.clientOwnedCloudVoice : this.cloudRealtimeVoice ?? this.cloudVoice;
  }
  private readonly nativeDotVoice: NativeDotVoice;
  private turnTimingInstance: TurnTiming | undefined;
  private get turnTiming(): TurnTiming { return this.turnTimingInstance ??= new TurnTiming(); }
  private liveTimer: NodeJS.Timeout | null = null;
  private readonly turnReceipts: TurnReceipts;
  private readonly feedbackProducers = new Map<string, FeedbackProducer>();
  private waitingLiveStart: WaitingLiveStart | undefined;
  private cancelledLiveStartsInstance?: Map<string, number>;
  private get cancelledLiveStarts(): Map<string, number> { return this.cancelledLiveStartsInstance ??= new Map(); }
  private recordLiveStop(callId: string): void {
    const now = Date.now(), tombstones = this.cancelledLiveStarts;
    for (const [id, expires] of tombstones) if (expires <= now) tombstones.delete(id);
    tombstones.delete(callId); tombstones.set(callId, now + LIVE_STOP_TOMBSTONE_MS);
    while (tombstones.size > LIVE_STOP_TOMBSTONE_LIMIT) tombstones.delete(tombstones.keys().next().value!);
  }
  private liveStartCancelled(callId: string): boolean {
    const expires = this.cancelledLiveStarts.get(callId);
    if (expires === undefined) return false;
    if (expires <= Date.now()) { this.cancelledLiveStarts.delete(callId); return false; }
    return true;
  }
  private readonly controller = new AbortController();
  private persistTask: Promise<void> = Promise.resolve();
  private fatalError: Error | null = null;
  /** T3 Code chats: read from T3's local state, written through the t3 command. Failures never touch Codex chats. */
  private readonly t3 = new T3Source();
  private chatImageBusy = false;
  private readonly watchCaptures = new WatchCaptureAssembler(join(homedir(), ".agentic-wear", "watch-captures"));
  private readonly dictationTraces = new DictationTraces(join(homedir(), ".agentic-wear", "watch-captures", "dictation"));
  private t3Timer: NodeJS.Timeout | null = null;
  private t3Fingerprint: string | null = null;
  private watchedT3Commands = false;
  private t3SubmittedAtInstance?: Map<string, number>;
  private get t3SubmittedAt(): Map<string, number> { return this.t3SubmittedAtInstance ??= new Map(); }
  private t3ProblemLogged: string | null = null;
  private watchedThreadId: string | null = null;
  private watchExpiresAt = 0;
  private watchedNativeAppScopes = false;
  private watchAcceptedAt = 0;
  private chatSyncTimer: NodeJS.Timeout | null = null;
  private lastChatStreamAt = 0;
  private pendingTurnTimer: NodeJS.Timeout | null = null;
  private pendingTurnTask: Promise<void> | null = null;
  private readonly draftEditor = new LocalDraftEditor(undefined, startOllama);
  private readonly fluidCleanup = new FluidVoiceCleanup();
  private readonly pendingTurns = new Map<string, StoredPendingTurn>();
  private readonly cloudTextProof = new CloudTextProof();
  private readonly cloudTextSession = new CloudTextSession();
  private readonly desktopCloud: DesktopCloudReceiver;
  private readonly nativeCloudText: NativeCloudText | null;
  private readonly recoveryPicker: CloudRecoveryPicker | null;
  private settingsResyncInstance?: CloudSettingsResync;
  /** Brings an open browser page back in step after a native send changed its chat's settings. */
  private get settingsResync(): CloudSettingsResync {
    return this.settingsResyncInstance ??= new CloudSettingsResync({
      pageSource: id => this.desktopCloud.pageSource(id),
      busy: id => this.desktopCloud.snapshot(id).status === "active" || this.recoveryAdmissions.has(id) || this.cloudChatInCall(id),
      request: id => this.desktopCloud.resyncSettings(id),
      wait: (ms, signal) => delay(ms, signal),
      log: (outcome, threadId) => console.info(JSON.stringify({ level: "info", message: "cloud.settings.resync", at: Date.now(), threadId, outcome })),
    }, this.controller.signal);
  }
  private cloudChatInCall(threadId: string): boolean {
    return [...this.liveCallThreads].some(([callId, id]) => id === threadId &&
      (this.liveVoice?.owns(callId) || this.cloudVoice?.owns(callId) || this.clientOwnedCloudVoice?.owns(callId) ||
       this.cloudRealtimeVoice?.owns(callId) || this.nativeDotVoice?.owns(callId)));
  }
  private recoveryAdmissionsInstance?: Set<string>;
  private get recoveryAdmissions(): Set<string> { return this.recoveryAdmissionsInstance ??= new Set(); }
  private readonly cloudVoiceActions: CloudVoiceActions | null;
  private readonly nativeCloudHistory: NativeCloudTextHistory | null;
  private lastCloudListState = "";
  private cloudInventoryTask: Promise<void> | null = null;
  private cloudInventoryQueued = false;
  private readonly cloudHistorySignatures = new Map<string,string>();
  // High-priority (wake) history pushes are throttled per thread. See sendCloudHistory.
  private readonly cloudInlineLastAt = new Map<string,number>();
  private readonly cloudInlineTimers = new Map<string,NodeJS.Timeout>();
  private readonly cloudTerminalAt = new Map<string,number>();

  constructor(
    private readonly config: BridgeConfig,
    private readonly relay: RelayClient,
    private readonly privateKey: string,
    private readonly transcriber: Transcriber,
    private readonly replayGuard = new ReplayGuard(),
  ) {
    this.ownedThreads = new Set(config.watchOwnedThreadIds);
    this.crypto = new CryptoBox(config.pairId, privateKey, config.bridgePublicKey, config.watchPublicKey);
    this.turnReceipts = new TurnReceipts(`${configPath()}.turn-receipts-v1`, this.crypto);
    this.desktopCloud = new DesktopCloudReceiver(config,
      async ({ eventId, kind, turnScope, threadId, title, detail, occurredAt, requestId }) => {
        this.cloudTerminalAt.set(threadId, Date.now());
        await this.send({ version: 1, eventId, kind, turnScope, threadId, title, detail, occurredAt, requestId });
      }, (threadId) => {
        this.cloudVoice?.snapshotChanged(threadId);
        void this.sendChatSnapshot(threadId).catch((error:unknown) => {
          console.error(JSON.stringify({level:"error",message:"Could not push cloud history",error:publicError(error)}));
        });
      });
    this.desktopCloud.setSessionsChangedHandler(() => this.refreshCloudInventory());
    this.nativeDotVoice = new NativeDotVoice(this.desktopCloud, payload => this.send(payload), undefined,
      fields => console.info(JSON.stringify({ level: "info", message: "native.voice.timing", ...fields })));
    this.desktopCloud.setVoiceHandlers(value => this.nativeDotVoice.event(value), () => this.nativeDotVoice.disconnected());
    // Text typed into a Dot's page while a Watch call runs there makes ChatGPT end the call, so such a send is refused instead.
    this.desktopCloud.setSendGuard(threadId => this.nativeDotVoice.inCall(threadId)
      ? `${this.desktopCloud.configuredDot(threadId)?.title ?? "This chat"} is on a call from your Watch. Sending text now would end the call, so nothing was sent. End the call first; your draft is kept.`
      : null);
    this.appServer = new AppServerClient(
      this.ownedThreads,
      (event) => this.onTerminal(event),
      (event) => this.onApproval(event),
      (error) => {
        this.fatalError = error;
        this.controller.abort(error);
      },
      (threadId) => this.onAgentOutput(threadId),
      undefined, null, undefined, sharedServerOptions(config.pairId, config.watchPublicKey, configPath()),
    );
    this.appServer.setQuestionHandler((event) => this.onQuestion(event));
    this.cloudVoiceActions = process.env.AGENTIC_WEAR_NATIVE_CLOUD_TEXT_RECOVERY === "1"
      ? new CloudVoiceActions(cloudVoiceRpcFactory(() => this.appServer.cloudVoiceCredential(), "text"), {
        ledger: new SharedApprovalLedger(`${configPath()}.cloud-voice-approvals-v1`),
        pairingBinding: [config.pairId, config.watchPublicKey ?? ""],
        canControl: threadId => Boolean(config.watchPublicKey) && process.env.AGENTIC_WEAR_NATIVE_APP_APPROVALS === "1" &&
          this.watchedThreadId === threadId && this.watchedNativeAppScopes && Date.now() <= this.watchExpiresAt,
        changed: async threadId => {
          this.cloudVoice?.snapshotChanged(threadId);
          await this.sendChatSnapshot(threadId);
        },
      }) : null;
    // Independent rollout gate: native cloud text recovery must not change voice routing.
    this.nativeCloudText = process.env.AGENTIC_WEAR_NATIVE_CLOUD_TEXT_RECOVERY === "1"
      ? new NativeCloudText(cloudVoiceRpcFactory(() => this.appServer.cloudVoiceCredential(), "text"),
        new TurnReceipts(`${configPath()}.native-cloud-text-v1`, this.crypto), this.cloudVoiceActions ?? undefined) : null;
    this.recoveryPicker = this.nativeCloudText ? new CloudRecoveryPicker(cloudVoiceRpcFactory(() => this.appServer.cloudVoiceCredential(), "text")) : null;
    this.nativeCloudHistory = this.nativeCloudText ? new NativeCloudTextHistory(cloudVoiceRpcFactory(() => this.appServer.cloudVoiceCredential(), "text")) : null;
    // Status/attention changes refresh the watch's session list (quiet sessions.snapshot, debounced in the client).
    this.appServer.setSessionsChangedHandler(() => { void this.sendSessions().catch(() => undefined); });
    this.cloudVoice = new CloudVoiceCompanion({
      owns: threadId => this.desktopCloud.owns(threadId) && !this.desktopCloud.configuredDot(threadId),
      snapshot: threadId => this.desktopCloud.snapshot(threadId),
      refreshSnapshot: threadId => {
        this.nativeCloudHistory?.remember(threadId);
        return this.cloudChatSnapshot(threadId, true);
      },
      submitText: (threadId, requestId, text) => this.submitCloudVoiceText(threadId, requestId, text),
    }, () => {
      // Separate owned connection: companion cleanup cannot restart local user tasks.
      const client = new AppServerClient(new Set(), async()=>{}, async()=>{}, ()=>{
        void this.cloudVoice?.disconnected().catch(()=>undefined);
      });
      client.setRealtimeHandler((method,params)=>this.cloudVoice.notification(method,params));
      // This private connection owns only ephemeral companions. Scanning every
      // persisted chat can exceed the Watch's capability deadline on a cold call.
      return {connect:()=>client.connect("stdio",{inventory:false}), capability:async()=>({...await client.realtimeVoiceCapability()}),
        create:(context)=>client.createCloudCompanion(this.config.defaultCwd,context),
        start:(threadId,sdp,voice)=>client.startCloudCompanion(threadId,sdp,voice),
        speak:(threadId,text)=>client.speakCloudCompanion(threadId,text),
        stop:threadId=>client.stopCloudCompanion(threadId), release:threadId=>client.releaseCloudCompanion(threadId), close:()=>client.close()};
    },payload=>this.send(payload));
    // Deliberate rollout gate: enabling this needs native-call/device acceptance.
    // Constructor/capability reads never start or prepare a call.
    this.cloudRealtimeVoice = process.env.AGENTIC_WEAR_NATIVE_CLOUD_VOICE === "1"
      ? new CloudRealtimeVoice(this.desktopCloud,
        cloudVoiceRpcFactory(() => this.appServer.cloudVoiceCredential()), payload => this.send(payload))
      : null;
    const directVoiceThread = process.env.AGENTIC_WEAR_CLIENT_OWNED_CLOUD_VOICE_THREAD;
    if (directVoiceThread && (!/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(directVoiceThread) ||
        !this.cloudVoiceActions || this.cloudRealtimeVoice)) throw new Error("Native cloud voice pilot configuration is inconsistent.");
    this.clientOwnedCloudVoice = directVoiceThread && this.cloudVoiceActions ? new ClientOwnedCloudVoice({
      owns: id => id === directVoiceThread && this.desktopCloud.owns(id) && !this.desktopCloud.configuredDot(id),
      snapshot: id => this.desktopCloud.snapshot(id), submitText: async () => { throw new Error("Native voice never submits transcript copies."); },
    }, cloudVoiceRpcFactory(() => this.appServer.cloudVoiceCredential()),
      createCloudCallTransport(() => this.appServer.cloudVoiceCredential()), this.cloudVoiceActions,
      id => this.desktopCloud.voiceButtonSelection(id), payload => this.send(payload), id => {
        this.nativeCloudHistory?.remember(id);
        if (this.watchedThreadId === id) void this.sendChatSnapshot(id).catch(() => undefined);
      }) : null;
    this.liveVoice = new LiveVoice(this.appServer, (payload) => this.send(payload));
    this.appServer.setRealtimeHandler((method, params) => this.liveVoice.notification(method, params));
    this.appServer.setTurnStageHandler((threadId, stage) => this.turnTiming.markThread(threadId, stage));
  }

  async run(): Promise<void> {
    const status = await this.waitForRelayStatus();
    if (!status.paired || !status.watchPublicKey) throw new Error("The watch has not completed authenticated pairing");
    this.assertWatchPublicKey(status.watchPublicKey);
    const socketTask = this.relay.runSocket(
      this.controller.signal,
      (envelope, localQueueMs) => this.onEnvelope(envelope, localQueueMs),
      (publicKey) => Promise.resolve(this.assertWatchPublicKey(publicKey)),
    );
    let t3CompletionTask: Promise<void> | undefined;
    try {
      if (this.controller.signal.aborted) throw abortError(this.controller.signal);
      this.prepareLocalModels();
      // The Desktop-managed daemon owns the shared session registry. A private
      // stdio App Server sees every Desktop-loaded thread as foreign, which
      // makes an otherwise idle existing chat permanently unsendable from the
      // watch. Connect through the control socket so ownership and idle state
      // are evaluated by the same App Server as Desktop.
      await this.appServer.connect("daemon");
      await this.desktopCloud.start();
      t3CompletionTask = new T3CompletionMonitor(
        `${configPath()}.t3-completions-v1`, this.config.pairId, this.t3, event => this.sendT3CompletionAlert(event),
      ).run(this.controller.signal);
      await this.loadPendingTurns();
      await this.processPendingTurns();
      let nextCallbackAt = performance.now() + PENDING_TURN_RETRY_MS;
      this.pendingTurnTimer = setInterval(() => {
        const callbackAt = performance.now();
        const callbackLatenessMs = Math.max(0, callbackAt - nextCallbackAt);
        nextCallbackAt = callbackAt + PENDING_TURN_RETRY_MS;
        if (callbackLatenessMs > 500) console.log(JSON.stringify({ level: "info",
          message: "cloud.history.callback_late", at: Date.now(), callbackLatenessMs }));
        if (this.nativeCloudHistory && this.watchedThreadId && Date.now() <= this.watchExpiresAt &&
            this.desktopCloud.owns(this.watchedThreadId) && !this.desktopCloud.configuredDot(this.watchedThreadId) &&
            this.nativeCloudHistory.needsRecovery(this.desktopCloud.snapshot(this.watchedThreadId))) {
          const threadId = this.watchedThreadId;
          this.runBackgroundRefresh(() => this.sendChatSnapshot(threadId));
        }
        const legacyDelivery = (payload: SendablePayload) => this.desktopCloud?.owns(payload.threadId)
          ? Promise.resolve() : this.send(payload);
        void this.cloudTextSession?.publish(legacyDelivery,
          this.cloudTextSession.owns(this.watchedThreadId) && Date.now() <= this.watchExpiresAt,
          { trigger: "periodic", subscriptionAcceptedAt: this.watchAcceptedAt, subscriptionExpiresAt: this.watchExpiresAt, callbackLatenessMs })
          .catch(() => undefined);
        void this.cloudTextProof?.publish(legacyDelivery,
          this.cloudTextProof.owns(this.watchedThreadId) && Date.now() <= this.watchExpiresAt)
          .catch(() => undefined);
        void this.processPendingTurns().catch((error: unknown) => {
          console.error(JSON.stringify({
            level: "error",
            message: "Could not retry a pending Watch prompt",
            error: publicError(error),
          }));
        });
      }, PENDING_TURN_RETRY_MS);
      this.pendingTurnTimer.unref();
      this.liveTimer = setInterval(() => {
        void this.nativeDotVoice.expire().catch(() => undefined);
        void this.selectedCloudVoice.expire().catch(() => undefined);
        void this.liveVoice.expire()
          .then(() => this.appServer.releaseEndedRealtimeLeases()).catch(() => undefined);
        // Refresh discovery/work-state transitions and Dot readiness, including
        // expiry. An unchanged heartbeat does not trigger another inventory read.
        this.refreshCloudInventory();
      }, 5_000);
      this.liveTimer.unref();
      await this.reportRealtimeVoiceCapability();
      await this.sendSessions();
      const monitorTask = this.appServer.monitorTerminals(this.controller.signal).catch((error: unknown) => {
        this.fatalError = error instanceof Error ? error : new Error("Terminal monitor stopped");
        this.controller.abort(this.fatalError);
      });
      await socketTask;
      await monitorTask;
      if (this.fatalError) throw this.fatalError;
    } finally {
      if (this.liveTimer) clearInterval(this.liveTimer);
      this.desktopCloud.setSessionsChangedHandler(() => {});
      await this.clientOwnedCloudVoice?.close().catch(() => undefined);
      await this.cloudRealtimeVoice?.close().catch(() => undefined);
      await this.cloudVoice.close().catch(() => undefined);
      this.cloudVoiceActions?.close();
      await this.liveVoice.close().catch(() => undefined);
      await this.nativeDotVoice.close().catch(() => undefined);
      for (const timer of this.cloudInlineTimers.values()) clearTimeout(timer);
      this.cloudInlineTimers.clear();
      await this.desktopCloud.close();
      await this.appServer.close();
      if (this.chatSyncTimer) clearTimeout(this.chatSyncTimer);
      this.chatSyncTimer = null;
      if (this.t3Timer) clearInterval(this.t3Timer);
      this.t3Timer = null;
      if (this.pendingTurnTimer) clearInterval(this.pendingTurnTimer);
      this.pendingTurnTimer = null;
      this.controller.abort();
      await t3CompletionTask;
      this.t3.close();
      await socketTask.catch(() => undefined);
      this.readAloudInstance?.close();
      await this.transcriber.close?.();
    }
  }

  private async waitForRelayStatus(): Promise<Awaited<ReturnType<RelayClient["status"]>>> {
    let retryInMs = 1_000;
    let failures = 0;
    while (true) {
      if (this.controller.signal.aborted) throw abortError(this.controller.signal);
      try {
        const status = await raceWithAbort(this.relay.status(), this.controller.signal);
        if (failures > 0) {
          console.info(JSON.stringify({
            level: "info",
            message: "relay.status.reachable",
            at: Date.now(),
            attempts: failures + 1,
          }));
        }
        return status;
      } catch (error) {
        if (this.controller.signal.aborted) throw abortError(this.controller.signal);
        if (!(error instanceof RelayUnavailableError)) throw error;
        failures += 1;
        console.error(JSON.stringify({
          level: "error",
          message: "relay unreachable at startup",
          at: Date.now(),
          retryInMs,
          error: safeRelayError(error, this.config?.pairId),
        }));
        await delay(retryInMs, this.controller.signal);
        if (this.controller.signal.aborted) throw abortError(this.controller.signal);
        retryInMs = Math.min(retryInMs * 2, 30_000);
      }
    }
  }

  stop(): void {
    this.dictationTraces?.clear();
    this.readAloudInstance?.close();
    this.controller.abort(new Error("Bridge stopped"));
  }

  private prepareLocalModels(): void {
    // Keep ASR/editor warmup sequential to avoid racing local model loads,
    // while the relay and cloud adapter start independently. Transcription
    // requests still await their backend's real readiness and report errors.
    let stage = "transcriber";
    void Promise.resolve().then(async () => {
      console.info(JSON.stringify({ level: "info", message: "bridge.model.preparing", stage,
        backend: this.transcriber.defaultBackend ?? "configured", at: Date.now() }));
      await this.transcriber.prepare?.();
      if (this.controller.signal.aborted) return;
      console.info(JSON.stringify({ level: "info", message: "bridge.model.prepared", stage,
        backend: this.transcriber.defaultBackend ?? "configured", at: Date.now() }));
      if (this.transcriber.defaultBackend === "phonon") {
        stage = "editor";
        await this.draftEditor.prepare();
        if (!this.controller.signal.aborted) console.info(JSON.stringify({ level: "info", message: "bridge.model.prepared", stage, at: Date.now() }));
      }
    }).catch((error: unknown) => {
      if (!this.controller.signal.aborted) console.error(JSON.stringify({ level: "error", message: "bridge.model.prepare_failed", stage, error: publicError(error) }));
    }).then(async () => {
      if (this.controller.signal.aborted) return;
      try { await this.readAloud.prepare(); }
      catch { if (!this.controller.signal.aborted) console.error(JSON.stringify({ level: "error", message: "readAloud.prepare_failed", at: Date.now() })); }
    });
  }

  private assertWatchPublicKey(publicKey: string): void {
    if (!this.config.watchPublicKey || this.config.watchPublicKey !== publicKey) {
      if (this.appServer?.sharedServerEnabled) this.appServer.revokeSharedApprovalAuthority();
      throw new Error("Relay presented a watch key that does not match the authenticated pairing");
    }
  }

  private async onEnvelope(envelope: WireEnvelope, localQueueMs = 0): Promise<void> {
    const receivedAt = performance.now();
    await processAuthenticatedEnvelope(
      envelope,
      this.crypto,
      this.replayGuard,
      (payload) => {
        if ((payload.kind === "turn.submit" || payload.kind === "question.answer") && !(payload.threadId !== null &&
            (this.desktopCloud?.owns(payload.threadId) || this.cloudTextProof?.owns(payload.threadId) || this.cloudTextSession?.owns(payload.threadId)))) {
          this.turnTiming.begin(payload.requestId, payload.threadId, envelope.sentAt);
        }
        if (payload.kind === "transcription.create") console.log(JSON.stringify({ level: "info", message: "transcription.ingress.timing",
          at: Date.now(),
          envelopeAgeMs: Math.min(10_000_000, Math.max(0, Date.now() - envelope.sentAt)),
          localQueueMs: Math.round(localQueueMs * 1000) / 1000, decryptAndReplayMs: Math.round((performance.now() - receivedAt) * 1000) / 1000 }));
        if (payload.kind === "live.heartbeat" && this.nativeDotVoice.owns(payload.callId)) console.log(JSON.stringify({
          level: "info", message: "native.voice.heartbeat.ingress", callId: payload.callId, at: Date.now(),
          localQueueMs: Math.min(10_000_000, Math.max(0, Math.round(localQueueMs))),
          decryptAndReplayMs: Math.min(10_000_000, Math.max(0, Math.round(performance.now() - receivedAt))),
          envelopeAgeMs: Math.min(10_000_000, Math.max(0, Date.now() - envelope.sentAt)) }));
        if (payload.kind === "notify.trace") console.log(JSON.stringify({ level: "info", message: "watch.notify.trace.ingress",
          receivedAt: Date.now(), watchSentAt: envelope.sentAt, envelopeId: envelope.messageId,
          eventIds: payload.alerts.map((alert) => alert.eventId) }));
        if (payload.kind === "chat.watch" && this.cloudTextSession?.owns(payload.threadId)) console.log(JSON.stringify({ level: "info",
          message: "cloud.history.ingress", at: Date.now(), threadId: payload.threadId, requestId: payload.requestId,
          localQueueMs, decryptAndReplayMs: Math.max(0, performance.now() - receivedAt) }));
        // Speech waits for local inference outside the command FIFO, so Stop and calls stay responsive.
        if (payload.kind.startsWith("readAloud.") || payload.kind === "chat.image.read" || payload.kind === "chat.video.read") {
          this.runBackgroundRefresh(() => this.handleWatchPayload(payload, envelope.sentAt));
          return Promise.resolve();
        }
        // Feedback waits for an upstream ACK. Keep that wait out of the
        // ordered relay lane so native call heartbeats remain responsive.
        if (payload.kind === "feedback.submit") {
          this.runBackgroundRefresh(() => this.handleAuthenticatedCommand(payload, envelope.sentAt));
          return Promise.resolve();
        }
        // History/catalog reads may take the full App Server request deadline.
        // Keep rendering work out of the relay's ordered command stream.
        if (payload.kind === "session.sync" || payload.kind === "chat.watch" || payload.kind === "approval.respond" || payload.kind === "turn.check") {
          this.runBackgroundRefresh(() => this.handleWatchPayload(payload));
          return Promise.resolve();
        }
        // Keep admission/authentication ordered. Slow mutations retain their
        // own FIFO, while exact-call control can run during a pending RPC.
        if (["live.stop", "live.heartbeat", "live.transport"].includes(payload.kind)) {
          this.runBackgroundRefresh(() => this.handleAuthenticatedCommand(payload, envelope.sentAt));
        } else this.queueAuthenticatedCommand(() => this.handleAuthenticatedCommand(payload, envelope.sentAt));
        return Promise.resolve();
      },
      (payload) => payload.kind === "turn.submit" || payload.kind === "question.answer" ? Promise.resolve(this.runBackgroundRefresh(() => this.replayTurnReceipt(payload)))
        : payload.kind === "feedback.submit" ? Promise.resolve(this.runBackgroundRefresh(() => this.replayFeedbackReceipt(payload)))
        : payload.kind === "live.newTask" ? Promise.resolve(this.runBackgroundRefresh(() => this.replayNewVoiceTask(payload)))
        : payload.kind === "approval.respond" || payload.kind === "turn.check" ? Promise.resolve(this.runBackgroundRefresh(() => this.handleWatchPayload(payload)))
        : Promise.resolve(),
    );
  }

  private commandLane: Promise<void> | undefined;
  private queueAuthenticatedCommand(operation: () => Promise<void>): void {
    const next = (this.commandLane ?? Promise.resolve()).catch(() => undefined).then(operation);
    this.commandLane = next;
    this.runBackgroundRefresh(async () => {
      try { await next; } finally { if (this.commandLane === next) this.commandLane = undefined; }
    });
  }

  private async handleAuthenticatedCommand(payload: WatchPayload, authenticatedSentAt?: number): Promise<void> {
    if (payload.kind === "live.start") {
      if (this.liveStartCancelled(payload.callId)) {
        await this.send({ version: 1, kind: "live.closed", callId: payload.callId, reason: "Call ended" });
        return;
      }
      if (this.waitingLiveStart) {
        await this.send({ version: 1, kind: "live.error", requestId: payload.requestId, callId: payload.callId,
          message: "Another voice call is connecting. Wait for it to finish." });
        return;
      }
      const active = this.liveVoice.active || this.nativeDotVoice.active || this.selectedCloudVoice.active;
      const sameCall = this.liveVoice.tracks(payload.callId) || this.nativeDotVoice.owns(payload.callId) || this.selectedCloudVoice.owns(payload.callId);
      if (active && !sameCall) {
        const waiting: WaitingLiveStart = { callId: payload.callId, cancelled: false };
        this.waitingLiveStart = waiting;
        // A Watch 193 stop can arrive after the next start. Do not block the
        // authenticated relay lane: the old call must receive its explicit stop.
        this.runBackgroundRefresh(async () => {
          try {
            const deadline = Date.now() + LIVE_START_HANDOFF_WAIT_MS;
            while (!waiting.cancelled && Date.now() < deadline &&
              (this.liveVoice.active || this.nativeDotVoice.active || this.selectedCloudVoice.active))
              await new Promise(resolve => setTimeout(resolve, LIVE_START_HANDOFF_POLL_MS));
            if (waiting.cancelled) return;
            if (this.liveVoice.active || this.nativeDotVoice.active || this.selectedCloudVoice.active) {
              await this.send({ version: 1, kind: "live.error", requestId: payload.requestId, callId: payload.callId,
                message: "Another live voice call is active. End it before reconnecting." });
              return;
            }
            await this.handleWatchPayload(payload, authenticatedSentAt, () => !waiting.cancelled);
          } finally { if (this.waitingLiveStart === waiting) this.waitingLiveStart = undefined; }
        });
        return;
      }
    }
    if (payload.kind === "live.stop") this.recordLiveStop(payload.callId);
    if (payload.kind === "live.stop" && this.waitingLiveStart?.callId === payload.callId) {
      this.waitingLiveStart.cancelled = true;
      if (!this.liveVoice.tracks(payload.callId) && !this.nativeDotVoice.owns(payload.callId) && !this.selectedCloudVoice.owns(payload.callId)) {
        await this.send({ version: 1, kind: "live.closed", callId: payload.callId, reason: "Call ended" });
        return;
      }
    }
    if (payload.kind === "feedback.submit") {
      if (this.hasActiveFeedbackProducer(payload)) return;
      const owner: FeedbackProducer = { fingerprint: JSON.stringify(payload) };
      // Admit synchronously, before begin() can yield while writing the claim.
      // Matching duplicates leave Watch pending for this producer's own reply.
      this.feedbackProducers.set(payload.requestId, owner);
      try {
        const receipt = await this.turnReceipts.begin(payload.requestId, payload);
        if (receipt) await this.replayFeedbackReceipt(payload, owner);
        else await this.handleWatchPayload(payload);
      } finally {
        if (this.feedbackProducers.get(payload.requestId) === owner) this.feedbackProducers.delete(payload.requestId);
      }
      return;
    }
    if (payload.kind === "live.newTask") {
      const receipt = await this.turnReceipts.begin(payload.requestId, payload);
      if (receipt) return this.replayNewVoiceTask(payload);
      return this.handleWatchPayload(payload);
    }
    if (payload.kind !== "turn.submit" && payload.kind !== "question.answer") return this.handleWatchPayload(payload, authenticatedSentAt, () => payload.kind !== "live.start" || !this.liveStartCancelled(payload.callId));
    const receipt = await this.turnReceipts.begin(payload.requestId, payload);
    if (receipt) return this.replayTurnReceipt(payload);
    await this.handleWatchPayload(payload);
  }

  private hasActiveFeedbackProducer(payload: Extract<WatchPayload, { kind: "feedback.submit" }>, owner?: FeedbackProducer): boolean {
    const producer = this.feedbackProducers.get(payload.requestId);
    if (!producer) return false;
    if (producer.fingerprint !== JSON.stringify(payload)) throw new Error("Watch request identity was reused with different content");
    return producer !== owner;
  }

  private async replayFeedbackReceipt(payload: Extract<WatchPayload, { kind: "feedback.submit" }>, owner?: FeedbackProducer): Promise<void> {
    if (this.hasActiveFeedbackProducer(payload, owner)) return;
    const receipt = await this.turnReceipts.get(payload.requestId, payload);
    // A producer can be admitted while the receipt read is in flight. Its
    // original reply remains responsible for resolving Watch's pending state.
    if (this.hasActiveFeedbackProducer(payload, owner)) return;
    if (receipt?.response) { await this.send(receipt.response as SendablePayload); return; }
    // With no other live producer, an unfinished durable claim is orphaned.
    // Return uncertainty without dispatching or persisting it over that claim.
    const envelope = await this.crypto.encrypt({ version: 1, kind: "feedback.error", requestId: payload.requestId,
      threadId: payload.threadId, message: "Feedback delivery is not confirmed. No duplicate rating was sent.", occurredAt: Date.now() });
    if (this.hasActiveFeedbackProducer(payload, owner)) return;
    await this.relay.sendToWatch({ ...envelope, wake: false });
  }

  private async replayNewVoiceTask(payload: Extract<WatchPayload, { kind: "live.newTask" }>): Promise<void> {
    const receipt = await this.turnReceipts.get(payload.requestId, payload);
    await this.send(receipt?.response ? receipt.response as SendablePayload : {
      version: 1, kind: "live.error", requestId: payload.requestId, deliveryUncertain: true,
      message: "Task creation is not confirmed. Check Sessions before creating another task; Retry checks this same request.",
    });
  }

  private async replayTurnReceipt(payload: Extract<WatchPayload, { kind: "turn.submit" | "question.answer" }>): Promise<void> {
    // A replay claim may predate receipt support or survive a crash before
    // receipt creation. Absence is never permission to dispatch it again.
    const receipt = await this.turnReceipts.get(payload.requestId, payload);
    if (!receipt?.response && payload.kind === "turn.submit" && payload.threadId && this.nativeCloudText && (!payload.browserOnly || payload.cloudSelection?.capability?.revision.startsWith(RECOVERY_REVISION_PREFIX))) {
      try {
        const selected = payload.cloudSelection?.capability?.revision.startsWith(RECOVERY_REVISION_PREFIX) && payload.cloudSelection.effort
          ? { model: payload.cloudSelection.model ?? payload.cloudSelection.capability.scope.model, effort: payload.cloudSelection.effort.value } : undefined;
        const native = await this.nativeCloudText.check({ requestId: payload.requestId, threadId: payload.threadId, text: payload.text, ...(selected ? { selection: selected } : {}), ...(payload.fastMode !== undefined ? { fastMode: payload.fastMode } : {}) });
        if (native) { await this.send(native); return; }
      } catch (error) {
        await this.send({ version: 1, kind: "turn.error", requestId: payload.requestId, threadId: payload.threadId,
          deliveryUncertain: true, message: publicError(error), occurredAt: Date.now() });
        return;
      }
    }
    if(!receipt?.response && payload.kind==="turn.submit" && payload.threadId && this.desktopCloud?.owns(payload.threadId)) {
      try {
        const browserResult=await this.desktopCloud.submitText(payload.threadId,payload.requestId,payload.text,true);
        const verified=browserResult.verifiedSelection;
        const request=payload.cloudSelection;
        const uiSelectionApplied=Boolean(verified && (request?.model==null||verified.model===request.model) &&
          (!request?.effort||(verified.effortLabel===request.effort.label&&verified.effortValue===request.effort.value)));
        await this.send({version:1,kind:"turn.accepted",requestId:payload.requestId,threadId:payload.threadId,
          state:"running",selectionApplied:false,uiSelectionApplied,verifiedSelection:verified,backendAcknowledged:null,
          message:"Delivery confirmed from the existing browser receipt. Browser selection is UI evidence; backend settings are not reported. No second copy was sent."});
        if(browserResult.nativeTurnId)await this.send({version:1,kind:"turn.started",requestId:payload.requestId,threadId:payload.threadId,
          nativeTurnId:browserResult.nativeTurnId,deliveryState:"running",selectionApplied:false,uiSelectionApplied,verifiedSelection:verified,backendAcknowledged:null});
        await this.sendChatSnapshot(payload.threadId); return;
      } catch (error) {
        if(error instanceof BrowserSendNotSentError) {
          await this.send({version:1,kind:"turn.error",requestId:payload.requestId,threadId:payload.threadId,
            deliveryUncertain:false,message:error.message,occurredAt:Date.now()});
          return;
        }
        if(error instanceof BrowserSendUncertainError) {
          const progress=browserQueueProgress(error,payload.requestId,payload.threadId);
          await this.send({version:1,kind:"turn.error",requestId:payload.requestId,threadId:payload.threadId,
            deliveryUncertain:true,...(progress?{browserQueueState:progress}:{}),message:publicError(error),occurredAt:Date.now()});
          await this.sendChatSnapshot(payload.threadId).catch(()=>undefined);
          return;
        }
        // Missing/expired evidence is not proof of no delivery. Never resend.
      }
    }
    if(!receipt?.response&&payload.kind==="question.answer"&&payload.questionItemId.startsWith("browser-question:")&&this.desktopCloud?.owns(payload.threadId)) {
      try {
        await this.desktopCloud.submitText(payload.threadId,payload.requestId,payload.answer,true,{questionItemId:payload.questionItemId});
        await this.send({version:1,kind:"turn.accepted",requestId:payload.requestId,threadId:payload.threadId,
          state:"running",selectionApplied:false,message:"The existing question-answer receipt confirms delivery. No second copy was sent."});
        await this.sendChatSnapshot(payload.threadId);return;
      } catch { /* No receipt is never permission to answer again. */ }
    }
    await this.send(receipt?.response ? receipt.response as SendablePayload : {
      version: 1,
      kind: "turn.error",
      requestId: payload.requestId,
      threadId: payload.threadId,
      deliveryUncertain: true,
      message: "Delivery is not confirmed yet. This prompt may already have been sent. Check status checks the same request without sending another copy; your message is preserved.",
      occurredAt: Date.now(),
    });
  }

  private turnDeliveryChecksInstance: Map<string, Promise<void>> | undefined;
  private get turnDeliveryChecks(): Map<string, Promise<void>> { return this.turnDeliveryChecksInstance ??= new Map(); }

  private async checkTurnDelivery(query: Extract<WatchPayload, { kind: "turn.check" }>): Promise<void> {
    try {
      const original = watchPayloadSchema.parse(await this.crypto.decryptSavedForReceipt(query.originalEnvelope));
      if ((original.kind !== "turn.submit" && original.kind !== "question.answer") ||
          original.requestId !== query.originalRequestId || query.requestId === original.requestId ||
          (query.threadId !== null && query.threadId !== original.threadId)) {
        throw new Error("Saved delivery scope does not match");
      }
      const pending = this.turnDeliveryChecks.get(original.requestId);
      if (pending) { await pending; return; }
      // Reserve an unseen, still-valid original envelope before reporting no
      // delivery. This closes admission even if its delayed POST arrives next.
      // Existing/expired claims remain uncertain: missing receipts alone do
      // not prove that an earlier bridge never dispatched the request.
      const operation = this.settleCheckedTurn(original, query.originalEnvelope);
      this.turnDeliveryChecks.set(original.requestId, operation);
      try { await operation; } finally { this.turnDeliveryChecks.delete(original.requestId); }
    } catch {
      // Use the query ID so malformed evidence cannot fail/clear the original.
      await this.send({ version: 1, kind: "turn.check.error", requestId: query.requestId,
        originalRequestId: query.originalRequestId, threadId: query.threadId,
        message: "The saved delivery could not be verified. No message was sent.", occurredAt: Date.now() });
    }
  }

  private async settleCheckedTurn(original: Extract<WatchPayload, { kind: "turn.submit" | "question.answer" }>,
    envelope: WireEnvelope): Promise<void> {
    const now = Date.now();
    if (envelope.sentAt <= now + 5 * 60_000 && now - envelope.sentAt < 24 * 60 * 60_000 &&
        await this.replayGuard.claim(envelope.messageId, envelope.sentAt, now)) {
      // A distinct envelope may carry the same request. The durable request
      // claim must also be ours before we can certify that it was never sent.
      const receipt = await this.turnReceipts.begin(original.requestId, original);
      if (!receipt) {
        await this.send({ version: 1, kind: "turn.error", requestId: original.requestId,
          threadId: original.threadId, deliveryUncertain: false,
          message: "This reply did not reach Codex. Your draft is kept; tap Retry to send it.", occurredAt: now });
        console.info(JSON.stringify({ level: "info", message: "turn.delivery.unstarted_closed",
          requestId: original.requestId, threadId: original.threadId, at: now }));
        return;
      }
    }
    await this.replayTurnReceipt(original);
  }

  private liveCallThreadsInstance: Map<string, string> | undefined;
  private get liveCallThreads(): Map<string, string> { return this.liveCallThreadsInstance ??= new Map(); }
  private liveApprovalViewInstance: LiveApprovalView | undefined;
  private get liveApprovalView(): LiveApprovalView { return this.liveApprovalViewInstance ??= new LiveApprovalView(); }
  private liveSnapshotSequence = 0;

  // Single-entry cache of the Codex voice catalog, used only to validate live.start.
  // (live.capability stays uncached: it returns per-thread task metadata.)
  private liveCapabilityCache: { at: number; value: RealtimeVoiceCapability } | undefined;

  /** Fresh cached catalog if it still supports the voice; otherwise one fresh fetch. */
  private async liveStartCapability(voice: string): Promise<{ capability: RealtimeVoiceCapability; cached: boolean }> {
    const now = Date.now();
    const hit = this.liveCapabilityCache;
    if (hit && now - hit.at < LIVE_CAPABILITY_CACHE_MS && supportsLiveVoice(hit.value, voice))
      return { capability: hit.value, cached: true };
    const value = await this.appServer.realtimeVoiceCapability();
    // An unavailable API is usually transient; never remember it.
    this.liveCapabilityCache = value.realtimeApiAvailable ? { at: now, value } : undefined;
    return { capability: value, cached: false };
  }

  private rememberLiveCall(callId: string, threadId: string, nativeAppScopes = false): void {
    this.liveCallThreads.set(callId, threadId);
    while (this.liveCallThreads.size > 8) this.liveCallThreads.delete(this.liveCallThreads.keys().next().value!);
    this.keepChatWatched(threadId, nativeAppScopes);
  }

  private keepChatWatched(threadId: string, nativeAppScopes?: boolean): void {
    const previous = this.watchedThreadId;
    if (previous && previous !== threadId && !isT3Id(previous) && this.appServer?.sharedServerEnabled)
      void this.appServer.unwatchSharedThread(previous).catch(() => undefined);
    if (previous !== threadId) this.t3Fingerprint = null;
    this.watchedNativeAppScopes = nativeAppScopes ?? (previous === threadId && this.watchedNativeAppScopes);
    this.watchedThreadId = threadId;
    this.watchAcceptedAt = Date.now();
    this.watchExpiresAt = this.watchAcceptedAt + CHAT_WATCH_TTL_MS;
    if (isT3Id(threadId)) this.startT3Poll(); else this.stopT3Poll();
  }

  /** While the Watch looks at a T3 chat, check T3's state every 2 s and push only real changes. */
  private startT3Poll(): void {
    if (this.t3Timer) return;
    this.t3Timer = setInterval(() => {
      const id = this.watchedThreadId;
      const now = Date.now();
      const submittedAt = id ? this.t3SubmittedAt.get(id) : undefined;
      const awaitingSubmittedTurn = submittedAt !== undefined && now - submittedAt <= 15 * 60_000;
      if (!id || !isT3Id(id) || (now > this.watchExpiresAt && !awaitingSubmittedTurn)) {
        if (id && submittedAt !== undefined && now - submittedAt > 15 * 60_000) this.t3SubmittedAt.delete(id);
        this.stopT3Poll();
        return;
      }
      void (async () => {
        const next = await this.t3.fingerprint(id);
        if (this.t3Fingerprint === null) { this.t3Fingerprint = next; return; }
        if (next === this.t3Fingerprint) return;
        this.t3Fingerprint = next;
        if (now > this.watchExpiresAt) this.cloudTerminalAt.set(id, now);
        await this.sendChatSnapshot(id);
        await this.sendSessions();
      })().catch((error: unknown) => this.logT3Problem(error));
    }, 2_000);
  }

  private stopT3Poll(): void {
    if (this.t3Timer) clearInterval(this.t3Timer);
    this.t3Timer = null;
    this.t3Fingerprint = null;
  }

  private logT3Problem(error: unknown): void {
    const message = publicError(error);
    if (this.t3ProblemLogged === message) return;
    this.t3ProblemLogged = message;
    console.error(JSON.stringify({ level: "warn", at: Date.now(), message: "T3 Code chats unavailable", error: message }));
  }

  /** T3 chats and catalog for the chat list; an unreadable T3 yields no chats plus a reason, never an error. */
  private async t3Inventory(withCatalog: boolean): Promise<{ sessions: SessionView[]; catalog?: T3Catalog; problem?: string }> {
    try {
      const sessions = await this.t3.sessions();
      this.t3ProblemLogged = null;
      return { sessions, ...(withCatalog ? { catalog: await this.t3.catalog(this.config.defaultCwd) } : {}) };
    } catch (error) {
      this.logT3Problem(error);
      const reason = error instanceof T3UnavailableError ? error.message : "T3 Code could not be read.";
      // A Mac without T3 Code is normal; only a T3 that is present but unreadable is worth telling the Watch.
      return { sessions: [], ...(/was not found on this Mac/u.test(reason) ? {} : { problem: reason }) };
    }
  }

  private runBackgroundRefresh(refresh: () => Promise<void>): void {
    void refresh().catch((error: unknown) => {
      console.error(JSON.stringify({
        level: "warn",
        message: "Could not refresh Watch view",
        error: publicError(error),
      }));
    });
  }

  private async handleWatchPayload(payload: WatchPayload, authenticatedSentAt?: number, startWanted: () => boolean = () => true): Promise<void> {
    if (payload.kind === "chat.video.read") {
      const { threadId, imageId, requestId, offset } = payload;
      const chunk = await this.watchCaptures.readVideoChunk(threadId, imageId, offset).catch(() => undefined);
      await this.send({ version: 1, threadId, imageId, requestId, offset,
        kind: chunk ? "chat.video.ready" : "chat.video.error", ...chunk });
      return;
    }
    if (payload.kind === "chat.image.read") {
      const { requestId, threadId, imageId, thumbnail } = payload;
      const reply = { version: 1 as const, requestId, threadId, imageId, thumbnail };
      let jpegBase64: string | undefined;
      if (!this.chatImageBusy) {
        this.chatImageBusy = true;
        try {
          jpegBase64 =
            (await this.watchCaptures?.readChatImage?.(threadId, imageId, thumbnail)) ??
            (isT3Id(threadId) ? await this.t3.chatImage(threadId, imageId, thumbnail) : undefined);
        } catch { /* The Watch receives a retryable error without local paths. */ }
        finally { this.chatImageBusy = false; }
      }
      await this.send(jpegBase64 ? { ...reply, kind: "chat.image.ready", jpegBase64 }
        : { ...reply, kind: "chat.image.error" });
      return;
    }
    if (payload.kind === "watch.capture.upload") {
      await this.handleWatchCapture(payload);
      return;
    }
    if (payload.kind === "readAloud.diagnostic") {
      // Only bounded diagnostic categories and timings are accepted; never log speech text or audio.
      const failure = payload.sourceStreamId ? this.readAloudFailures.get(payload.sourceStreamId) : undefined;
      const macFailure = failure && Date.now() - failure.at < 120_000 ? failure.category : undefined;
      if (payload.sourceStreamId) this.readAloudFailures.delete(payload.sourceStreamId);
      console.log(JSON.stringify({ level: "info", message: "readAloud.watch.diagnostic", at: Date.now(),
        trace: payload.streamId.slice(0, 8), stage: payload.stage, reason: payload.reason,
        durationMs: payload.durationMs, sentence: payload.sentence, packetMs: payload.packetMs,
        fetching: payload.fetching, textComplete: payload.textComplete, ...(macFailure ? { macFailure } : {}) }));
      return;
    }
    if (payload.kind === "readAloud.timing") {
      // Authenticated, bounded durations only. Never log source text, audio or arbitrary fields.
      console.log(JSON.stringify({ level: "info", message: "readAloud.watch.timing", at: Date.now(),
        connectedMs: payload.connectedMs, firstReplyMs: payload.firstReplyMs,
        firstWriteMs: payload.firstWriteMs, playbackMs: payload.playbackMs, bridgeMs: payload.bridgeMs }));
      return;
    }
    if (payload.kind === "readAloud.start" || payload.kind === "readAloud.next" || payload.kind === "readAloud.stop") {
      try {
        if (payload.kind === "readAloud.stop") { this.readAloud.stop(payload.streamId); return; }
        if (this.liveVoice.active || this.nativeDotVoice.active || this.selectedCloudVoice.active || this.waitingLiveStart)
          throw new Error("A voice call is active");
        const speechStartedAt = performance.now();
        const chunk = payload.kind === "readAloud.start"
          ? await this.readAloud.start(payload.streamId, payload.text, authenticatedSentAt ?? 0, payload.following, payload.audioEncoding, payload.packetPcmBytes, payload.pushAhead ?? 0)
          : await this.readAloud.next(payload.streamId, payload.sequence);
        const processingMs = Math.min(120000, Math.max(0, Math.round(performance.now() - speechStartedAt)));
        await this.send({ version: 1, kind: "readAloud.chunk", requestId: payload.requestId, streamId: payload.streamId, ...chunk,
          ...(chunk.sequence === 0 ? { processingMs } : {}) });
        console.log(JSON.stringify({ level: "info", message: "readAloud.bridge.timing", at: Date.now(),
          sequence: chunk.sequence, audioEncoding: chunk.audioEncoding ?? "pcm16",
          audioBytes: Buffer.from(chunk.audioBase64, "base64").length, pcmBytes: chunk.pcmBytes, processingMs, replySendMs: Math.max(0, Math.round(performance.now() - speechStartedAt) - processingMs) }));
        const pushAhead = payload.pushAhead ?? 0;
        if (pushAhead > 0 && !chunk.done && !chunk.final) {
          this.runBackgroundRefresh(() => this.pushReadAloudAhead(payload.streamId, payload.requestId, chunk.sequence + 1, pushAhead));
        }
      } catch (error) {
        const reasons: Record<string, string> = {
          "A voice call is active": "call_active", "Speech worker timed out": "worker_timeout",
          "Speech worker is closed or busy": "worker_busy", "Speech worker unavailable": "worker_unavailable",
          "Speech worker exited": "worker_exited", "Speech synthesis failed": "synthesis_failed",
          "Paradee synthesis failed": "synthesis_failed", "Read-aloud request expired": "request_expired",
          "Read-aloud session ended": "session_ended", "Speech sequence is out of order": "sequence_mismatch",
        };
        const category = error instanceof Error ? reasons[error.message] ?? "other" : "other";
        const failures = this.readAloudFailures;
        for (const [id, item] of failures) if (Date.now() - item.at >= 120_000) failures.delete(id);
        if (failures.size >= 64) failures.delete(failures.keys().next().value!);
        failures.set(payload.streamId, { category, at: Date.now() });
        await this.send({ version: 1, kind: "readAloud.error", requestId: payload.requestId, streamId: payload.streamId,
          message: "Mac read-aloud stopped. Check that your Mac is online and the read-aloud voice is installed, then try again." });
      }
      return;
    }
    if (payload.kind === "live.start") this.readAloudInstance?.stop();
    let resolvedSubmit: Extract<WatchPayload, { kind: "turn.submit" }> | null = payload.kind === "turn.submit" ? payload : null;
    try {
      // T3 chats are read and answered with text from the Watch; calls, approvals and feedback stay in T3 Code.
      // The one question a T3 chat answers on the Watch is T3's own "Input requested" card (see question.answer).
      if ("threadId" in payload && isT3Id(payload.threadId) && T3_TEXT_ONLY_KINDS.has(payload.kind) &&
          !(payload.kind === "question.answer" && payload.questionItemId.startsWith("t3-input:")))
        throw new T3RequestError("T3 chats support reading and text replies on the Watch. Calls and unsupported requests stay in T3 Code.");
      if (payload.kind === "turn.check") { await this.checkTurnDelivery(payload); return; }
      if (payload.kind === "live.capability" && payload.threadId && this.desktopCloud.configuredDot(payload.threadId)) {
        const startedAt = Date.now();
        const observedReady = await this.desktopCloud.refreshNativeVoice(payload.threadId);
        const capability = this.nativeDotVoice.capability(payload.threadId, observedReady);
        console.info(JSON.stringify({ level: "info", message: "native.voice.capability", at: Date.now(),
          elapsedMs: Date.now() - startedAt,
          ready: capability.realtimeApiAvailable, reason: capability.readinessReason }));
        await this.send({ version: 1, kind: "live.capability", requestId: payload.requestId, ...capability });
        return;
      }
      if ((payload.kind === "live.start" || payload.kind === "live.prepare") && this.desktopCloud.configuredDot(payload.threadId)) {
        if (payload.kind === "live.start" && !startWanted()) return;
        if (this.liveVoice.active || this.selectedCloudVoice.active) throw new Error("Another live voice call is active. End it before reconnecting.");
        this.nativeDotVoice.start(payload.callId, payload.threadId, payload.sdp, payload.kind === "live.prepare");
        this.rememberLiveCall(payload.callId, payload.threadId, payload.kind === "live.start" && payload.approvalProtocol === 2);
        return;
      }
      if ((payload.kind === "live.capability" || payload.kind === "live.start") && payload.threadId && this.desktopCloud.owns(payload.threadId)) {
        if(payload.kind === "live.capability") {
          const startedAt = Date.now();
          const catalog = await this.cloudVoiceForThread(payload.threadId).capability(payload.threadId);
          console.info(JSON.stringify({level:"info",message:"cloud.voice.capability",requestId:payload.requestId,threadId:payload.threadId,stage:"prepared",elapsedMs:Date.now()-startedAt,at:Date.now()}));
          await this.send({version:1,kind:"live.capability",requestId:payload.requestId,...catalog});
          console.info(JSON.stringify({level:"info",message:"cloud.voice.capability",requestId:payload.requestId,threadId:payload.threadId,stage:"relayAccepted",elapsedMs:Date.now()-startedAt,at:Date.now()}));
        } else {
          if(this.liveVoice.active || this.nativeDotVoice.active || (this.selectedCloudVoice.active && !this.selectedCloudVoice.owns(payload.callId)))
            throw new Error("Another live voice call is active. End it before reconnecting.");
          if(!startWanted())return;
          await this.cloudVoiceForThread(payload.threadId).start(payload.callId,payload.threadId,payload.sdp,payload.voice);
          if(!startWanted())return;
          this.rememberLiveCall(payload.callId,payload.threadId,payload.approvalProtocol === 2);
        }
        return;
      }
      if (payload.kind === "live.transport") {
        if (this.clientOwnedCloudVoice?.owns(payload.callId)) await this.clientOwnedCloudVoice.transport(payload.callId, payload.transport);
        else if (this.cloudVoice.owns(payload.callId)) await this.cloudVoice.transport(payload.callId, payload.transport);
        else this.nativeDotVoice.transport(payload.callId, payload.transport);
        return;
      }
      if ("threadId" in payload && this.desktopCloud?.owns(payload.threadId) &&
          ["live.start", "live.capability"].includes(payload.kind)) {
        throw new Error("This browser cloud connection supports text replies and history. Live voice is not connected.");
      }
      if ("threadId" in payload && (this.cloudTextProof?.owns(payload.threadId) || this.cloudTextSession?.owns(payload.threadId)) &&
          (payload.kind === "live.start" || payload.kind === "live.capability")) {
        throw new Error("This cloud connection supports text and chat history. Native cloud voice is not connected.");
      }
      switch (payload.kind) {
        case "live.newTask": {
          const task = await this.appServer.createVoiceTask(this.config.defaultCwd);
          await this.send({ version: 1, kind: "live.taskCreated", requestId: payload.requestId, task });
          await this.sendSessions();
          return;
        }
        case "live.capability": {
          const capability = await this.appServer.realtimeVoiceCapability(payload.threadId);
          await this.send({ version: 1, kind: "live.capability", requestId: payload.requestId, ...capability,
            fastMode: await this.fastModeAdvertisement() });
          return;
        }
        case "live.start": {
          if (this.nativeDotVoice.active || this.selectedCloudVoice.active) throw new Error("Another live voice call is active. End it before reconnecting.");
          const capabilityStartedAt = Date.now();
          const { capability, cached } = await this.liveStartCapability(payload.voice);
          if (!startWanted()) return;
          console.log(JSON.stringify({ level: "info", message: "live.voice.capability", callId: payload.callId,
            cached, durationMs: Date.now() - capabilityStartedAt }));
          if (!supportsLiveVoice(capability, payload.voice))
            throw new Error("Codex voice or the selected voice is unavailable on this host.");
          await this.liveVoice.start(payload.callId, payload.threadId, payload.sdp, payload.voice, payload.fastMode);
          if (!startWanted()) return;
          this.rememberLiveCall(payload.callId, payload.threadId, payload.kind === "live.start" && payload.approvalProtocol === 2);
          return;
        }
        case "live.prepare": throw new Error("Advance preparation is available only for the selected Dot");
        case "live.activate": {
          this.nativeDotVoice.activate(payload.callId);
          return;
        }
        case "live.heartbeat": {
          if (this.nativeDotVoice.owns(payload.callId)) this.nativeDotVoice.heartbeat(payload.callId, authenticatedSentAt);
          else if(this.selectedCloudVoice.owns(payload.callId))this.selectedCloudVoice.heartbeat(payload.callId);
          else this.liveVoice.heartbeat(payload.callId);
          // A call outlasts the chat subscription; keep its turn updates reaching the Watch.
          const threadId = this.liveCallThreads.get(payload.callId);
          if (threadId) {
            this.keepChatWatched(threadId, payload.approvalProtocol === 2);
            // Renew the shared subscription and recover a missed dialog after
            // reconnection. This only reads state; it never submits a decision.
            if (this.liveVoice.owns(payload.callId) || this.cloudVoice?.owns(payload.callId))
              this.runBackgroundRefresh(() => this.sendChatSnapshot(threadId, undefined, false, true));
          }
          return;
        }
        case "live.stop": {
          if (this.nativeDotVoice.owns(payload.callId)) await this.nativeDotVoice.stop(payload.callId);
          else if(this.selectedCloudVoice.owns(payload.callId))await this.selectedCloudVoice.stop(payload.callId);
          else await this.liveVoice.stop(payload.callId);
          const threadId = this.liveCallThreads.get(payload.callId);
          this.liveCallThreads.delete(payload.callId);
          this.liveApprovalView.forget(payload.callId);
          // Spoken transcript segments and the thread's final idle state arrive only on a fresh
          // load. Give Codex a moment to persist the last segment, then refresh once.
          if (threadId) this.runBackgroundRefresh(async () => {
            await new Promise((resolve) => setTimeout(resolve, POST_CALL_REFRESH_DELAY_MS));
            await this.sendChatSnapshot(threadId, undefined, true);
          });
          return;
        }
        case "live.trace":
          console.log(JSON.stringify({ level: "info", message: "live.voice.watchTrace", callId: payload.callId,
            events: payload.events.map(({ stage, elapsedMs, state, count, durationMs, atEpochMs }) => ({ stage, elapsedMs, state, count, durationMs, atEpochMs })) }));
          return;
        case "notify.trace":
          // Watch-side push -> fetch -> notify timings (watch wall clock) and per-alert decisions.
          // The Watch sends no message text; only ids, decision names and epoch milliseconds.
          console.log(JSON.stringify({ level: "info", message: "watch.notify.trace", receivedAt: Date.now(),
            pushReceivedAt: payload.pushReceivedAt, fetchStartedAt: payload.fetchStartedAt,
            fetchCompletedAt: payload.fetchCompletedAt, fetchAttempt: payload.fetchAttempt,
            deliveredVia: payload.deliveredVia, alerts: payload.alerts }));
          return;
        case "voice.loop.trace":
          console.log(JSON.stringify({ level: "info", message: "watch.voice.loop.trace", receivedAt: Date.now(),
            phase: payload.phase, reason: payload.reason, at: payload.at }));
          return;
        case "relay.failures":
          // Watch-side relay request failures (operation, HTTP status, exception class, epoch ms). No text.
          console.log(JSON.stringify({ level: "info", message: "watch.relay.failures", receivedAt: Date.now(),
            failures: payload.failures }));
          return;
        case "push.diagnostics":
          // Watch-side per-push metadata (priorities, envelope presence/size, outcome, epoch ms). No text.
          console.log(JSON.stringify({ level: "info", message: "watch.push.diagnostics", receivedAt: Date.now(),
            pushes: payload.pushes }));
          return;
        case "session.sync":
          // Foreground watch refresh is an earlier, explicit user-use signal than
          // recording. Warm only the configured Phonon route; never block the
          // session reply or change the selected transcriber/rewrite settings.
          if (this.transcriber?.defaultBackend === "phonon") {
            void this.draftEditor.prepare().catch(() => undefined);
          }
          await this.sendSessions(payload.requestId);
          return;
        case "draft.prepare": {
          // The Watch asks while recording an edit. If the model has to load (after its idle unload), say so,
          // and say when it is ready, so a few seconds of loading read as normal rather than as a hang.
          let preparing = false;
          void this.draftEditor.prepare(() => { preparing = true; void this.sendEditModel(payload.requestId, "preparing"); })
            .catch(() => undefined)
            .then(() => { if (preparing) void this.sendEditModel(payload.requestId, "ready"); });
          return;
        }
        case "transcription.create":
          await this.createTranscription(payload);
          return;
        case "turn.submit": {
          await this.submitTurn(payload);
          return;
        }
        case "question.answer": {
          // T3 "Input requested" cards: answered only from the paired Watch, sent to T3 once every question has an answer.
          if (payload.questionItemId.startsWith("t3-input:")) {
            if (!isT3Id(payload.threadId) || !this.config.watchPublicKey)
              throw new T3RequestError("This question is not bound to the paired T3 chat.");
            const outcome = await this.t3.answerUserInput(payload.threadId, payload.questionItemId, payload.answer,
              JSON.stringify([this.config.pairId, this.config.watchPublicKey]), payload.requestId);
            console.info(JSON.stringify({ level: "info", message: "watch.t3_input.answered", at: Date.now(), state: outcome.state,
              threadId: payload.threadId }));
            await this.send({ version: 1, kind: "turn.accepted", requestId: payload.requestId, threadId: payload.threadId,
              state: outcome.state === "saved" ? "accepted" : "running", selectionApplied: false,
              message: outcome.state === "saved"
                ? `Answer kept. ${outcome.remaining === 1 ? "One more question" : `${outcome.remaining} more questions`} to answer before it goes to T3.`
                : outcome.state === "accepted" ? "Your answer reached T3 Code."
                : "Your answer was sent to T3 Code once, but T3 did not confirm it. Check T3 Code; it will not be sent again." });
            await this.sendChatSnapshot(payload.threadId);
            return;
          }
          if(payload.questionItemId.startsWith("browser-question:")) {
            if(!this.desktopCloud?.owns(payload.threadId)||payload.questionIndex!==0)
              throw new BrowserSendNotSentError("This browser question is no longer available. Refresh the chat.");
            const result=await this.desktopCloud.submitText(payload.threadId,payload.requestId,payload.answer,false,{questionItemId:payload.questionItemId});
            this.keepChatWatched(payload.threadId);
            await this.send({version:1,kind:"turn.accepted",requestId:payload.requestId,threadId:payload.threadId,
              state:"running",selectionApplied:false,message:"Your answer appeared in the connected browser chat."});
            if(result.nativeTurnId)await this.send({version:1,kind:"turn.started",requestId:payload.requestId,threadId:payload.threadId,
              nativeTurnId:result.nativeTurnId,deliveryState:"running",selectionApplied:false});
            await this.sendChatSnapshot(payload.threadId);
            return;
          }
          const question = await this.appServer.findQuestionTitle(payload.threadId, payload.questionItemId, payload.questionIndex)
            ?? (payload.question || null);
          if (!question) throw new Error("That question is no longer available in Codex. Open the chat to answer it.");
          resolvedSubmit = {
            version: 1, kind: "turn.submit", requestId: payload.requestId, threadId: payload.threadId,
            text: buildQuestionReplyText({ questionItemId: payload.questionItemId, questionIndex: payload.questionIndex,
              question, answer: payload.answer }),
            // Keep the chat's own settings: no model and no effort override.
            model: null, effort: null, followUpAction: "default",
          };
          await this.submitTurn(resolvedSubmit);
          return;
        }
        case "chat.watch": {
          this.watchedT3Commands = payload.t3CommandApprovalProtocol === 1;
          const startedAt = Date.now();
          const route = this.desktopCloud?.owns(payload.threadId) ? "browser" : "native";
          const background = payload.background === true && payload.refreshPicker !== true;
          let preparedMs: number | undefined;
          try {
            this.keepChatWatched(payload.threadId, payload.approvalProtocol === 2);
            if (route === "browser") await this.desktopCloud!.ensureOpen(payload.threadId, payload.refreshPicker === true);
            preparedMs = Date.now() - startedAt;
            if (this.cloudTextSession?.owns(payload.threadId)) console.log(JSON.stringify({ level: "info",
              message: "cloud.history.subscription", action: "watch", at: this.watchAcceptedAt, expiresAt: this.watchExpiresAt }));
            await this.sendChatSnapshot(payload.threadId, payload.requestId, false, false, {
              background,
              knownRevision: background ? payload.knownChatRevision : undefined,
            });
            console.info(JSON.stringify({ level: "info", message: "chat.open.timing", requestId: payload.requestId,
              threadId: payload.threadId, route, outcome: "relayAccepted", preparedMs, totalMs: Date.now() - startedAt, at: Date.now() }));
          } catch (error) {
            console.info(JSON.stringify({ level: "warn", message: "chat.open.timing", requestId: payload.requestId,
              threadId: payload.threadId, route, outcome: "failed", preparedMs, totalMs: Date.now() - startedAt, at: Date.now() }));
            throw error;
          }
          await this.sendSessions(undefined, true, background ? payload.knownSessionsRevision : undefined);
          return;
        }
        case "chat.unwatch":
          if (!isT3Id(payload.threadId) && this.appServer.sharedServerEnabled) await this.appServer.unwatchSharedThread(payload.threadId);
          if (this.watchedThreadId === payload.threadId) {
            if (this.cloudTextSession?.owns(payload.threadId)) console.log(JSON.stringify({ level: "info",
              message: "cloud.history.subscription", action: "unwatch", at: Date.now(), previousExpiresAt: this.watchExpiresAt }));
            this.watchedThreadId = null;
            this.watchExpiresAt = 0;
            this.watchAcceptedAt = 0;
          }
          return;
        case "t3.permissions.set": {
          if (!isT3Id(payload.threadId)) throw new T3RequestError("Choose an existing T3 chat.");
          await this.t3.setPermissionMode(payload.threadId, payload.instanceId, payload.runtimeMode, payload.expectedMode);
          await this.sendChatSnapshot(payload.threadId, payload.requestId, true);
          await this.sendSessions(undefined, true);
          return;
        }
        case "approval.respond": {
          if (isT3Id(payload.threadId) || payload.approvalId.startsWith("t3-approval:")) {
            if (!isT3Id(payload.threadId) || payload.approvalScope || !this.config.watchPublicKey)
              throw new T3RequestError("This approval is not bound to the paired T3 chat.");
            const outcome = await this.t3.respondToCommand(payload.threadId, payload.approvalId, payload.decision,
              JSON.stringify([this.config.pairId, this.config.watchPublicKey]), payload.grant);
            // Audit trail for what the Watch decided. A remembered grant is long-lived, so it is always on record. No prompt or command text.
            console.info(JSON.stringify({ level: "info", message: "watch.t3_approval.decided", at: Date.now(), decision: payload.decision,
              grant: payload.grant ?? "once", threadId: payload.threadId }));
            // T3 answered the dispatch: the Watch clears its card quietly. Only a lost or failed dispatch is reported as unconfirmed.
            await this.send(outcome === "accepted"
              ? { version: 1, kind: "approval.resolved", requestId: payload.requestId, approvalId: payload.approvalId, threadId: payload.threadId,
                  message: "T3 accepted the decision. It was not replayed." }
              : { version: 1, kind: "approval.uncertain", requestId: payload.requestId,
                  approvalId: payload.approvalId, threadId: payload.threadId,
                  message: payload.grant === undefined
                    ? "T3 command decision attempted once. Delivery and execution are unconfirmed. Check T3 Code; no automatic retry."
                    : `T3 decision to allow ${payload.grant === "always" ? "always" : "for this session"} attempted once. Delivery and the saved permission are unconfirmed. Check T3 Code; no automatic retry.` });
            await this.sendChatSnapshot(payload.threadId);
            return;
          }
          // Only T3 cards offer a remembered grant; no other approval path was ever shown one.
          if (payload.grant !== undefined) throw new T3RequestError("This approval cannot be remembered from the Watch. Allow it once.");
          const outcome = this.cloudVoiceActions?.owns(payload.approvalId)
            ? await this.cloudVoiceActions.respond(payload.approvalId, payload.decision, payload.threadId, payload.approvalScope)
            : await this.appServer.respondToApproval(payload.approvalId, payload.decision, payload.threadId, payload.approvalScope);
          await this.send({ version: 1, kind: outcome === "resolved" ? "approval.resolved" : "approval.uncertain",
            requestId: payload.requestId, approvalId: payload.approvalId, threadId: payload.threadId,
            message: outcome === "resolved"
              ? "Codex resolved this permission request. The final decision and command result are not confirmed here."
              : "Your decision was sent, but Codex has not confirmed resolution. Check this chat on your Mac before trying again.",
          });
          return;
        }
        case "feedback.submit": {
          const legacy = await this.cloudTextRoute(payload.threadId);
          if (this.desktopCloud.owns(payload.threadId) || legacy) {
            const nativeMessage = legacy ? (await legacy.snapshot()).messages.find(value => value.id === payload.itemId && value.turnId === payload.turnId) : undefined;
            if (!this.desktopCloud.owns(payload.threadId)) await this.desktopCloud.ensureOpen(payload.threadId);
            await this.desktopCloud.submitFeedback(payload.threadId, payload.requestId, payload.turnId, payload.itemId, payload.rating, nativeMessage);
          } else {
            await this.appServer.submitFeedback(payload.threadId, payload.turnId, payload.itemId, payload.rating);
          }
          await this.send({
            version: 1,
            kind: "feedback.accepted",
            requestId: payload.requestId,
            threadId: payload.threadId,
            itemId: payload.itemId,
            rating: payload.rating,
          });
          return;
        }
      }
    } catch (error) {
      if (payload.kind === "live.prepare" || payload.kind === "live.activate" || payload.kind === "live.newTask" || payload.kind === "live.start" || payload.kind === "live.stop" || payload.kind === "live.heartbeat" || payload.kind === "live.capability" || payload.kind === "live.transport") {
        await this.send({ version: 1, kind: "live.error", requestId: payload.requestId,
          ...("callId" in payload ? { callId: payload.callId } : {}),
          ...(payload.kind === "live.newTask" ? { deliveryUncertain: true } : {}), message: publicRequestError(error, payload.kind) });
        return;
      }
      if (
        resolvedSubmit !== null &&
        resolvedSubmit.threadId !== null &&
        !isT3Id(resolvedSubmit.threadId) &&
        !this.cloudTextProof?.owns(resolvedSubmit.threadId) &&
        !this.cloudTextSession?.owns(resolvedSubmit.threadId) &&
        !this.desktopCloud?.owns(resolvedSubmit.threadId) &&
        isRetryablePendingTurnError(error)
      ) {
        // A Watch prompt already carries a stable idempotency key. If Codex's
        // shared rollout is briefly unreadable, persist that exact request
        // before acknowledging it and let the normal pending-turn worker keep
        // retrying. This avoids returning a destructive sync error for a
        // transient cross-client handoff while still guaranteeing one send.
        await this.storePendingTurn({
          requestId: resolvedSubmit.requestId,
          threadId: resolvedSubmit.threadId,
          text: resolvedSubmit.text,
          model: resolvedSubmit.model ?? null,
          effort: resolvedSubmit.effort,
          ...(resolvedSubmit.fastMode !== undefined ? { fastMode: resolvedSubmit.fastMode } : {}),
          followUpAction: resolvedSubmit.followUpAction,
          createdAt: Date.now(),
        });
        await this.send({
          version: 1,
          kind: "turn.accepted",
          requestId: payload.requestId,
          threadId: resolvedSubmit.threadId,
          state: "waiting",
          selectionApplied: false,
          message: "Prompt saved securely. Codex is synchronizing this chat, and Agentic Wear will send it once without another tap.",
        });
        await this.sendSessions().catch(() => undefined);
        return;
      }
      const kind = payload.kind === "transcription.create"
        ? "transcription.error"
        : payload.kind === "chat.watch" || payload.kind === "chat.unwatch" || payload.kind === "t3.permissions.set"
          ? "chat.error"
        : payload.kind === "approval.respond"
          ? "approval.error"
          : payload.kind === "feedback.submit"
            ? "feedback.error"
          : "turn.error";
      const queueProgress = payload.kind === "turn.submit" && resolvedSubmit
        ? browserQueueProgress(error, resolvedSubmit.requestId, resolvedSubmit.threadId) : undefined;
      await this.send({
        version: 1,
        kind,
        requestId: payload.requestId,
        threadId: "threadId" in payload ? payload.threadId : undefined,
        message: publicRequestError(error, payload.kind === "question.answer" ? "turn.submit" : payload.kind),
        ...(resolvedSubmit !== null && (error instanceof TurnDeliveryUncertainError || error instanceof T3DeliveryUncertainError || error instanceof NativeCloudTextUncertain || error instanceof BrowserSendUncertainError || /timed out|socket closed|not connected|app server closed/iu.test(publicError(error)))
          ? { deliveryUncertain: true }
          : {}),
        ...(queueProgress ? { browserQueueState: queueProgress } : {}),
        occurredAt: Date.now(),
      });
      if (error instanceof BrowserSendUncertainError && resolvedSubmit?.threadId) {
        await this.sendChatSnapshot(resolvedSubmit.threadId).catch(()=>undefined);
      }
      if (resolvedSubmit !== null || payload.kind === "question.answer" || payload.kind === "chat.watch") {
        await this.sendSessions().catch(() => undefined);
      }
    }
  }

  /** Spoken requests use the same paused-queue recovery as new Watch text. */
  private async submitCloudVoiceText(threadId: string, requestId: string, text: string) {
    if (!this.desktopCloud.owns(threadId) || this.desktopCloud.configuredDot(threadId))
      throw new Error("This voice request does not belong to an ordinary cloud chat.");
    // Voice always has default selected-chat settings. Admit NEW requests on
    // the existing durable native route before a browser attempt can become
    // uncertain. Never migrate or retry an older browser request.
    if (this.nativeCloudText) {
      const button = this.desktopCloud.voiceButtonSelection(threadId);
      const observed = button ? {model:button.model, effort:button.effort.trim().toLowerCase(), revalidate: async () => {
        const latest=this.desktopCloud.voiceButtonSelection(threadId);
        if (!latest || latest.sourceId!==button.sourceId || latest.model!==button.model || latest.effort!==button.effort ||
            latest.observedAt<button.observedAt)
          throw new Error("The selected chat settings changed. Nothing was sent.");
      }} : undefined;
      const result = await this.nativeCloudText.submitVoice({ requestId, threadId, text }, observed);
      this.nativeCloudHistory?.remember(threadId);
      return { requestId, threadId, outcome: "accepted" as const, nativeTurnId: result.nativeTurnId, message: result.message };
    }
    return this.desktopCloud.submitText(threadId, requestId, text);
  }

  /** Shared by turn.submit and question.answer: one dispatch path, one receipt/idempotency key. */
  /** T3 Code replies and new T3 chats, including model/provider switches on existing T3 chats. */
  private async submitT3Turn(payload: Extract<WatchPayload, { kind: "turn.submit" }>): Promise<void> {
    if (payload.cloudSelection || payload.cloudEffortIndex !== undefined || payload.browserOnly || payload.fastMode !== undefined)
      throw new T3RequestError("T3 chats do not use these settings. Nothing was sent; your draft is kept.");
    let threadId: string;
    let created = false;
    if (payload.threadId !== null) {
      if (!isT3Id(payload.threadId))
        throw new T3RequestError("A T3 model can only be chosen for a T3 chat. Nothing was sent; your draft is kept.");
      if (payload.model != null)
        throw new T3RequestError("Use the T3 Code model picker for T3 chats. Nothing was sent; your draft is kept.");
      threadId = payload.threadId;
      const followUpMode: ActiveFollowUpMode =
        payload.followUpAction === "steer"
          ? "steer"
          : payload.followUpAction === "queue"
            ? "queue"
            : readPersistedFollowUpMode();
      const shouldSteer = followUpMode === "steer";
      if (payload.t3Selection) {
        const effort = payload.t3Selection.effort ?? payload.effort ?? "medium";
        await this.t3.configure(threadId, { ...payload.t3Selection,
          effort: payload.t3Selection.serviceTier !== undefined ? payload.t3Selection.effort : effort });
      }
      const { queued, steered } = await this.t3.send(threadId, payload.text, { steer: shouldSteer });
      this.t3.noteWatchRequest?.(threadId, payload.requestId);
      this.t3SubmittedAt.set(threadId, Date.now());
      await this.send({
        version: 1,
        kind: "turn.accepted",
        requestId: payload.requestId,
        threadId,
        state: "running",
        selectionApplied: Boolean(payload.t3Selection),
        ...(payload.t3Selection ? { requestedSelection: { model: payload.t3Selection.model, effort: payload.t3Selection.effort ?? payload.effort ?? "medium" } } : {}),
        message: steered
          ? "Steered active turn in T3 Code."
          : queued
            ? "Queued in T3 Code as the next turn."
            : "Sent to T3 Code.",
      });
    } else {
      if (!payload.t3Selection || payload.model != null)
        throw new T3RequestError("Choose a T3 model to start a new T3 chat. Nothing was sent; your draft is kept.");
      const effort = payload.t3Selection.effort ?? payload.effort ?? "medium";
      threadId = await this.t3.start({ ...payload.t3Selection, effort }, payload.text);
      this.t3.noteWatchRequest?.(threadId, payload.requestId);
      this.t3SubmittedAt.set(threadId, Date.now());
      created = true;
      await this.send({ version: 1, kind: "turn.accepted", requestId: payload.requestId, threadId, state: "running", selectionApplied: true,
        requestedSelection: { model: payload.t3Selection.model, effort }, message: "Started a new chat in T3 Code." });
    }
    this.keepChatWatched(threadId);
    this.runBackgroundRefresh(async () => {
      await this.sendChatSnapshot(threadId, payload.requestId);
      await this.sendSessions();
    });
    if (created) console.log(JSON.stringify({ level: "info", message: "t3.chat.started", requestId: payload.requestId, at: Date.now() }));
  }

  private async submitTurn(payload: Extract<WatchPayload, { kind: "turn.submit" }>): Promise<void> {
    if (isT3Id(payload.threadId) || payload.t3Selection) { await this.submitT3Turn(payload); return; }
          if (payload.browserOnly && (!payload.threadId || !this.desktopCloud?.owns(payload.threadId) || this.desktopCloud.configuredDot(payload.threadId)))
            throw new Error("The original browser chat is unavailable. Nothing was sent; your draft and settings are kept.");
          if(payload.threadId && this.desktopCloud?.owns(payload.threadId)) {
            const recoveryRequest = payload.cloudSelection?.capability?.revision.startsWith(RECOVERY_REVISION_PREFIX);
            const browserSnapshot = this.desktopCloud.snapshot(payload.threadId);
            if (payload.fastMode !== undefined && (!recoveryRequest || payload.browserOnly || this.desktopCloud.configuredDot(payload.threadId)))
              throw new Error("This route cannot apply the requested speed. Nothing was sent; your draft is kept.");
            if (recoveryRequest) {
              const chatVoiceActive = () => [...this.liveCallThreads].some(([callId, id]) => id === payload.threadId &&
                (this.liveVoice?.owns(callId) || this.cloudVoice?.owns(callId) || this.clientOwnedCloudVoice?.owns(callId) ||
                 this.cloudRealtimeVoice?.owns(callId) || this.nativeDotVoice?.owns(callId)));
              if (payload.followUpAction !== "default" || browserSnapshot.status === "active")
                throw new Error("Wait for the current response to finish before sending with these settings. Nothing was sent; your draft is kept.");
              if (chatVoiceActive())
                throw new Error("Wait until the current call or response ends. Nothing was sent; your draft is kept.");
              if (!this.nativeCloudText || !this.recoveryPicker || this.desktopCloud.configuredDot(payload.threadId))
                throw new Error("The selected recovery route is unavailable. Nothing was sent; your draft is kept.");
              if ((payload.model != null && payload.model !== payload.cloudSelection?.model) ||
                  (payload.cloudEffortIndex !== undefined && payload.cloudEffortIndex !== payload.cloudSelection?.effort?.index))
                throw new Error("The requested settings disagree. Nothing was sent; your draft is kept.");
              const verifiedAt = Date.now();
              const selected = await this.recoveryPicker.selected(browserSnapshot, payload.cloudSelection!, verifiedAt);
              const revalidate = async () => {
                const snapshot = this.desktopCloud.snapshot(payload.threadId!);
                if (chatVoiceActive() || snapshot.status === "active")
                  throw new Error("Wait until the current call or response ends. Nothing was sent; your draft is kept.");
                const fresh = await this.recoveryPicker!.selected(snapshot, payload.cloudSelection!, verifiedAt);
                if (fresh.model !== selected.model || fresh.effort !== selected.effort)
                  throw new Error("This chat's settings changed. Nothing was sent; your draft is kept.");
              };
              if (this.recoveryAdmissions.has(payload.threadId))
                throw new Error("Another message is being prepared for this chat. Nothing was sent; your draft is kept.");
              this.recoveryAdmissions.add(payload.threadId);
              let result: Awaited<ReturnType<NativeCloudText["submitSelected"]>>;
              try {
                result = await this.nativeCloudText.submitSelected({ requestId: payload.requestId, threadId: payload.threadId, text: payload.text, selection: selected, ...(payload.fastMode !== undefined ? {fastMode:payload.fastMode} : {}) }, revalidate,
                  () => this.settingsResync.schedule(payload.threadId!));
              } finally { this.recoveryAdmissions.delete(payload.threadId); }
              this.nativeCloudHistory?.remember(payload.threadId); this.keepChatWatched(payload.threadId);
              await this.send(result);
              await this.send({ version: 1, kind: "turn.started", requestId: payload.requestId, threadId: payload.threadId,
                nativeTurnId: result.nativeTurnId, deliveryState: "running", selectionApplied: false });
              await this.sendChatSnapshot(payload.threadId); return;
            }
            if (!this.desktopCloud.configuredDot(payload.threadId) && browserSnapshot.browserQueue?.some(row => row.state === "blocked" || row.state === "uncertain") && !payload.cloudSelection)
              throw new Error("The desktop queue needs attention. Choose this chat's model and reasoning level before sending a new copy. Nothing was sent; your draft is kept.");
            // Admit new default-settings replies before a browser attempt can
            // become uncertain. Replays use their original read-only receipt
            // path; explicit picker changes remain with the browser.
            if (this.nativeCloudText && !this.desktopCloud.configuredDot(payload.threadId) &&
                !payload.browserOnly && !payload.cloudSelection && payload.model == null && payload.cloudEffortIndex === undefined) {
              const cap = browserSnapshot.cloudCapabilities;
              const now = Date.now();
              const fresh = cap && cap.scope.threadId === payload.threadId && cap.scope.model === browserSnapshot.cloudModel &&
                cap.modelsObservedAt > 0 && cap.effortsObservedAt > 0 && now - cap.modelsObservedAt < 60_000 && now - cap.effortsObservedAt < 60_000 &&
                cap.modelsObservedAt <= now + 5_000 && cap.effortsObservedAt <= now + 5_000;
              const expected = fresh ? await this.nativeCloudText.matchingSettings(payload.threadId, browserSnapshot.cloudModel, browserSnapshot.cloudEffort?.label) : null;
              if (expected) {
                const revalidateBrowser = async () => {
                  const latest = this.desktopCloud.snapshot(payload.threadId!);
                  const next = latest.cloudCapabilities, now = Date.now();
                  if (latest.status === "notLoaded" || latest.cloudModel !== browserSnapshot.cloudModel ||
                      latest.cloudEffort?.label !== browserSnapshot.cloudEffort?.label || next?.revision !== cap?.revision ||
                      next?.scope.sourceId !== cap?.scope.sourceId || next?.scope.threadId !== payload.threadId ||
                      !next.modelsObservedAt || !next.effortsObservedAt || now - next.modelsObservedAt >= 60_000 || now - next.effortsObservedAt >= 60_000 ||
                      next.modelsObservedAt > now + 5_000 || next.effortsObservedAt > now + 5_000)
                    throw new Error("The browser settings changed. Nothing was sent; your draft is kept.");
                };
                const result = await this.nativeCloudText.submit({ requestId: payload.requestId, threadId: payload.threadId, text: payload.text }, expected, revalidateBrowser);
                this.nativeCloudHistory?.remember(payload.threadId); this.keepChatWatched(payload.threadId);
                await this.send(result);
                await this.send({ version: 1, kind: "turn.started", requestId: payload.requestId, threadId: payload.threadId,
                  nativeTurnId: result.nativeTurnId, deliveryState: "running", selectionApplied: false });
                await this.sendChatSnapshot(payload.threadId); return;
              }
            }

            const model=payload.model??undefined,effortIndex=payload.cloudEffortIndex;
            if (!payload.cloudSelection && (model !== undefined || effortIndex !== undefined))
              throw new Error("Refresh the Watch picker before requesting model settings. Nothing was sent; your draft and requested settings are kept.");
            if (payload.cloudSelection && ((model !== undefined && model !== payload.cloudSelection.model) ||
              (effortIndex !== undefined && effortIndex !== payload.cloudSelection.effort?.index)))
              throw new Error("The requested model settings disagree. Nothing was sent; your draft is kept.");
            const browserResult=await this.desktopCloud.submitText(payload.threadId,payload.requestId,payload.text,false,
              {...(payload.cloudSelection?{selection:payload.cloudSelection}:{})});
            const verified=browserResult.verifiedSelection;
            const requested=payload.cloudSelection;
            const uiSelectionApplied=Boolean(verified && (!requested || ((requested.model===undefined||verified.model===requested.model) &&
              (!requested.effort||(verified.effortLabel===requested.effort.label&&verified.effortValue===requested.effort.value)))));
            this.keepChatWatched(payload.threadId);
            await this.send({version:1,kind:"turn.accepted",requestId:payload.requestId,threadId:payload.threadId,
              state:"running",selectionApplied:false,uiSelectionApplied,verifiedSelection:verified,backendAcknowledged:null,
              message:verified?`${requested&&!uiSelectionApplied?"Message delivered with a picker mismatch. ":"Message delivered. "}Browser selected ${verified.model}${verified.effortLabel?` · ${verified.effortLabel}`:""}. Backend settings are not reported.`:
                "Message appeared in the connected browser chat; model settings were not independently verified."});
            if(browserResult.nativeTurnId)await this.send({version:1,kind:"turn.started",requestId:payload.requestId,threadId:payload.threadId,
              nativeTurnId:browserResult.nativeTurnId,deliveryState:"running",selectionApplied:false,uiSelectionApplied,verifiedSelection:verified,backendAcknowledged:null});
            await this.sendChatSnapshot(payload.threadId);
            return;
          }
    const cloudRoute = await this.cloudTextRoute(payload.threadId);
    if (cloudRoute) {
      if (payload.cloudSelection || payload.model != null || payload.cloudEffortIndex !== undefined || (payload.effort != null && payload.effort !== "medium"))
        throw new Error("This cloud route cannot verify requested model settings. Nothing was sent; your draft and requested settings are kept.");
      await cloudRoute.enqueue(payload.requestId, payload.text);
      this.keepChatWatched(payload.threadId!);
      await this.send({ version: 1, kind: "turn.accepted", requestId: payload.requestId,
        threadId: payload.threadId, state: "waiting", selectionApplied: false,
        message: "Watch message queued for this existing cloud task. Its current model settings are kept." });
      await this.sendChatSnapshot(payload.threadId!);
      return;
    }
    if (payload.cloudSelection || payload.cloudEffortIndex !== undefined)
      throw new Error("The requested browser picker belongs to a different target. Nothing was sent; your draft is kept.");
    const submittedAt = Date.now();
    const pendingPayload = (
      threadId: string,
      followUpAction: FollowUpAction = payload.followUpAction,
    ): PendingTurn => ({
      requestId: payload.requestId,
      threadId,
      text: payload.text,
      model: payload.model ?? null,
      effort: payload.effort,
      ...(payload.fastMode !== undefined ? { fastMode: payload.fastMode } : {}),
      followUpAction,
      createdAt: submittedAt,
    });
    const result = await this.appServer.submitTurn(
      payload.threadId,
      payload.text,
      this.config.defaultCwd,
      payload.model ?? null,
      payload.effort,
      payload.requestId,
      (baseline, followUpMode) => {
        if (payload.threadId === null) throw new Error("A new chat cannot require an external handoff");
        return this.markPendingExternalAttempt(
          pendingPayload(payload.threadId, followUpMode),
          baseline,
        );
      },
      payload.followUpAction,
      ...(payload.fastMode !== undefined ? [payload.fastMode] as const : []),
    );
    this.turnTiming.bindThread(payload.requestId, result.threadId);
    this.turnTiming.markRequest(payload.requestId, "appServerAccepted");
    // Routing metadata only: ids and states, never prompt or reply text.
    console.log(JSON.stringify({ level: "info", message: "watch.turn.route", requestId: payload.requestId,
      threadId: result.threadId, state: result.state, created: result.created, steered: result.steered ?? false,
      followUpMode: result.followUpMode ?? null }));
    // The Watch is using this chat, so poll it every second until its turn finishes.
    this.appServer.markHot(result.threadId);
    if (result.created) {
      await this.persistOwnedThreads();
      // T3 registration is optional. A local indexing error must never turn a delivered prompt into a retry.
      await registerSharedCodexChat(configPath(), result.threadId, this.config.defaultCwd).catch(() => {
        console.warn(JSON.stringify({ level: "warn", message: "T3 native chat registration failed" }));
      });
    }
    if (result.state === "waiting") {
      await this.storePendingTurn(pendingPayload(
        result.threadId,
        result.followUpMode ?? payload.followUpAction,
      ));
    } else await this.removePendingTurn(payload.requestId);
    this.keepChatWatched(result.threadId);
    await this.send({
      version: 1,
      kind: "turn.accepted",
      requestId: payload.requestId,
      threadId: result.threadId,
      state: result.state,
      selectionApplied: result.selectionApplied,
      requestedSelection: { model: payload.model ?? null, effort: payload.effort }, backendAcknowledged: null,
      message: [turnAcceptedMessage(result), tierNotice(payload.fastMode), "Backend model settings are not reported."].filter(Boolean).join(" "),
    });
    this.turnTiming.markRequest(payload.requestId, "watchAckSent");
    this.runBackgroundRefresh(async () => {
      await this.sendChatSnapshot(result.threadId);
      await this.sendSessions();
    });
    return;
  }

  private async handleWatchCapture(payload: Extract<WatchPayload, { kind: "watch.capture.upload" }>): Promise<void> {
    try {
      const isFinal = payload.chunkIndex === payload.chunkCount - 1;
      const action = payload.followUpAction ?? "default";
      if (action !== "default" && (!payload.threadId || this.desktopCloud?.owns(payload.threadId) && !isT3Id(payload.threadId)))
        throw new Error("This destination cannot steer or queue a capture. Choose a Codex or T3 chat.");
      const receiptId = `capture:${payload.captureId}`;
      // Transport request IDs may change. The capture, content and chosen destination cannot.
      const identity = { ...payload, requestId: undefined };
      const replay = async (receipt: { response: Record<string, unknown> | null }) => {
        if (!receipt.response) throw new Error("Delivery is unconfirmed. Check the selected destination before taking another capture.");
        if (receipt.response.kind !== "watch.capture.ready" || receipt.response.captureId !== payload.captureId) {
          throw new Error("Invalid stored capture receipt");
        }
        await this.send({ ...receipt.response, version: 1, kind: "watch.capture.ready", requestId: payload.requestId });
      };
      const attachmentIds = payload.attachmentIds ?? [];
      if (payload.hold && attachmentIds.length > 0) throw new Error("A held capture cannot carry other captures.");
      if (new Set(attachmentIds).size !== attachmentIds.length || attachmentIds.includes(payload.captureId))
        throw new Error("Each capture can be attached only once.");
      if (isFinal && !payload.hold) {
        const prior = await this.turnReceipts.get(receiptId, identity);
        if (prior) { await replay(prior); return; }
      }
      const assembled = await this.watchCaptures.acceptChunk(payload);
      if (!assembled.complete) {
        await this.send({
          version: 1,
          kind: "watch.capture.ack",
          requestId: payload.requestId,
          captureId: payload.captureId,
          chunkIndex: payload.chunkIndex,
          complete: false,
        });
        return;
      }

      try {
        if (!isFinal) throw new Error("Capture chunks must finish with the final chunk");
        if (payload.hold) {
          // Saved and kept; the upload that names it delivers it. Nothing reaches a chat yet.
          this.watchCaptures.hold({
            captureId: payload.captureId, filename: assembled.filename, savedPath: assembled.savedPath,
            byteLength: assembled.byteLength, mediaType: assembled.mediaType, sha256: assembled.sha256,
            buildCode: payload.buildCode, screen: payload.screen, textSize: payload.textSize,
            width: payload.width, height: payload.height, durationMs: payload.durationMs,
          });
          await this.send({ version: 1, kind: "watch.capture.ready", requestId: payload.requestId,
            captureId: payload.captureId, threadId: null, delivered: false, byteLength: assembled.byteLength });
          return;
        }
        // Everything that can refuse the message runs before the delivery receipt begins.
        const attached = attachmentIds.length > 0 ? await this.watchCaptures.held(attachmentIds) : [];
        if (attached.length > 0 && payload.threadId && !isT3Id(payload.threadId) && this.desktopCloud?.owns(payload.threadId))
          throw new Error("This chat takes one attachment. Nothing was sent.");
        // Switch the model before the delivery receipt begins: a refused model leaves nothing sent and nothing unconfirmed.
        if (payload.t3Selection) {
          if (!payload.threadId || !isT3Id(payload.threadId))
            throw new T3RequestError("A T3 model can only be chosen for a T3 chat. Nothing was sent.");
          const { effort, serviceTier } = payload.t3Selection;
          await this.t3.configure(payload.threadId, { ...payload.t3Selection,
            effort: serviceTier !== undefined ? effort : effort ?? "medium" });
        }
        const existing = await this.turnReceipts.begin(receiptId, identity);
        if (existing) { await replay(existing); return; }
        let noteText = payload.noteText?.trim() || undefined;
        let noteError = false;
        if (!noteText && payload.audioBase64 && payload.audioMimeType) {
          const audio = Buffer.from(payload.audioBase64, "base64");
          try {
            if (payload.audioBackend && audio.byteLength >= 1_024 && audio.byteLength <= MAX_AUDIO_BYTES) {
              const transcribed = await this.transcriber.transcribe(
                audio,
                payload.audioMimeType,
                payload.audioBackend,
              );
              noteText = transcribed.trim() || undefined;
            } else {
              noteError = true;
            }
          } catch (error) {
            noteError = true;
            console.warn(JSON.stringify({
              level: "warn",
              message: "watch.capture.note_transcribe_failed",
              at: Date.now(),
              captureId: payload.captureId,
              error: publicError(error),
            }));
          } finally {
            audio.fill(0);
          }
        }

        const targetThreadId = payload.threadId ?? null;
        const isBrowserChat = targetThreadId !== null && !isT3Id(targetThreadId) && Boolean(this.desktopCloud?.owns(targetThreadId));
        let browserAttachment: CloudMediaAttachment | undefined;
        let stagedMediaData: Buffer | undefined;
        if (
          isBrowserChat &&
          (assembled.mediaType === "image/png" || assembled.mediaType === "image/jpeg") &&
          this.desktopCloud?.supportsSendImage() &&
          assembled.byteLength >= 12 &&
          assembled.byteLength <= MAX_CLOUD_IMAGE_BYTES
        ) {
          const dataBase64 = assembled.data.toString("base64");
          if (dataBase64.length <= MAX_CLOUD_IMAGE_BASE64_CHARS) {
            browserAttachment = {
              kind: "image",
              mimeType: assembled.mediaType,
              filename: assembled.filename,
              byteLength: assembled.byteLength,
              sha256: assembled.sha256,
              dataBase64,
            };
          }
        } else if (
          isBrowserChat &&
          assembled.mediaType === "video/mp4" &&
          this.desktopCloud?.supportsSendVideo?.() &&
          assembled.byteLength >= 16 &&
          assembled.byteLength <= MAX_CLOUD_VIDEO_BYTES
        ) {
          if (assembled.byteLength <= MAX_CLOUD_IMAGE_BYTES) {
            const dataBase64 = assembled.data.toString("base64");
            if (dataBase64.length <= MAX_CLOUD_IMAGE_BASE64_CHARS) {
              browserAttachment = {
                kind: "video",
                mimeType: "video/mp4",
                filename: assembled.filename,
                byteLength: assembled.byteLength,
                sha256: assembled.sha256,
                dataBase64,
              };
            }
          } else {
            browserAttachment = {
              kind: "video",
              stagedTransferId: randomUUID(),
              chunkCount: Math.ceil(assembled.byteLength / MAX_CLOUD_MEDIA_CHUNK_BYTES),
              mimeType: "video/mp4",
              filename: assembled.filename,
              byteLength: assembled.byteLength,
              sha256: assembled.sha256,
            };
            stagedMediaData = assembled.data;
          }
        }
        const attachBrowserMedia = browserAttachment !== undefined;
        const attachBrowserImage = browserAttachment?.kind === "image";
        const earlierText = attached.map(capture => `${formatWatchCaptureMessage(capture)}\n\n`).join("");
        const messageText = earlierText + formatWatchCaptureMessage({
          mediaType: assembled.mediaType,
          savedPath: assembled.savedPath,
          byteLength: assembled.byteLength,
          buildCode: payload.buildCode,
          screen: payload.screen,
          textSize: payload.textSize,
          width: payload.width,
          height: payload.height,
          durationMs: payload.durationMs,
          noteText,
          noteError,
          singleLine: isBrowserChat,
          omitFilePath: attachBrowserMedia,
        }) + await this.dictationBlock(payload, isBrowserChat);

        if (targetThreadId !== null) {
          let deliveredMessageId: string | undefined;
          if (isT3Id(targetThreadId)) {
            // A tap retains the original capture behavior. Queue explicitly waits behind an active turn.
            await this.t3.send(targetThreadId, messageText, { steer: action !== "queue" });
            this.t3.noteWatchRequest?.(targetThreadId, payload.requestId);
            this.t3SubmittedAt.set(targetThreadId, Date.now());
          } else if (this.desktopCloud?.owns(targetThreadId)) {
            const sendResult = await this.desktopCloud.submitText(
              targetThreadId,
              payload.requestId,
              messageText,
              false,
              attachBrowserMedia
                ? { attachment: browserAttachment, ...(stagedMediaData ? { mediaData: stagedMediaData } : {}) }
                : {},
            );
            deliveredMessageId = sendResult?.messageId;
          } else {
            await this.appServer.submitTurn(targetThreadId, messageText, this.config.defaultCwd, null, null, payload.requestId, undefined, action);
            this.appServer.markHot(targetThreadId);
          }
          const delivered = [...attached, { ...assembled, durationMs: payload.durationMs }].map(capture => ({
            threadId: targetThreadId,
            requestId: payload.requestId,
            ...(deliveredMessageId ? { messageId: deliveredMessageId } : {}),
            filename: capture.filename,
            mediaType: capture.mediaType,
            sha256: capture.sha256,
            durationMs: capture.durationMs,
            messageText,
          }));
          await this.watchCaptures?.recordDeliveries?.(delivered).catch(() => undefined);
          this.cloudHistorySignatures?.delete?.(targetThreadId);
          this.keepChatWatched(targetThreadId);
          if (isT3Id(targetThreadId)) {
            this.runBackgroundRefresh(async () => {
              await this.sendChatSnapshot(targetThreadId, payload.requestId);
              await this.sendSessions();
            });
          } else if (this.desktopCloud?.owns(targetThreadId)) {
            this.runBackgroundRefresh(async () => {
              await this.sendChatSnapshot(targetThreadId);
            });
          } else {
            this.runBackgroundRefresh(async () => {
              await this.sendChatSnapshot(targetThreadId);
              await this.sendSessions();
            });
          }
        }

        console.info(JSON.stringify({
          level: "info",
          message: "watch.capture.saved",
          at: Date.now(),
          captureId: payload.captureId,
          mediaType: assembled.mediaType,
          byteLength: assembled.byteLength,
          durationMs: payload.durationMs ?? 0,
          delivered: targetThreadId !== null,
          attachedImage: attachBrowserImage,
          attachedMedia: browserAttachment?.kind ?? "none",
          threadId: targetThreadId,
        }));
        const receipt = {
          version: 1,
          kind: "watch.capture.ready",
          requestId: payload.requestId,
          captureId: payload.captureId,
          threadId: targetThreadId,
          delivered: targetThreadId !== null,
          byteLength: assembled.byteLength,
          ...(noteText ? { noteText } : {}),
        } as const;
        await this.turnReceipts.finish(receiptId, receipt);
        this.watchCaptures?.release?.(attachmentIds);
        await this.send(receipt);
      } finally {
        assembled.data.fill(0);
      }
    } catch (error) {
      await this.send({
        version: 1,
        kind: "watch.capture.error",
        requestId: payload.requestId,
        captureId: payload.captureId,
        message: publicError(error),
      });
    }
  }

  /** The dictation record a private-build capture asked for, as extra message lines; empty when none was asked for. */
  private async dictationBlock(payload: Extract<WatchPayload, { kind: "watch.capture.upload" }>, singleLine: boolean): Promise<string> {
    if (!payload.dictationRequestId) return "";
    const destination = payload.threadId ?? null;
    if (!this.dictationTraces.permitsDestination(payload.dictationRequestId, destination, payload.dictationConfirmedDestination)) return "";
    const trace = await this.dictationTraces.forCapture(payload.dictationRequestId).catch((error: unknown) => {
      console.warn(JSON.stringify({ level: "warn", message: "watch.capture.dictation_save_failed", at: Date.now(), error: publicError(error) }));
      return undefined;
    });
    const block = formatDictationTrace(trace, { watchTimings: payload.dictationWatchTimings, singleLine });
    return singleLine ? ` | ${block}` : `\n\n${block}`;
  }

  private async createTranscription(payload: Extract<WatchPayload, { kind: "transcription.create" }>): Promise<void> {
    const startedAt = performance.now();
    const audio = Buffer.from(payload.audioBase64, "base64");
    const decodedAt = performance.now();
    let stage = "transcriber";
    try {
      if (audio.byteLength < 1_024 || audio.byteLength > MAX_AUDIO_BYTES) {
        throw new Error("Voice recordings must be between 1 KiB and the four-minute limit");
      }
      if (payload.trace) {
        this.dictationTraces.begin({ requestId: payload.requestId, threadId: payload.threadId, audio, mimeType: payload.mimeType,
          backend: payload.backend ?? this.transcriber.defaultBackend ?? "default", previousText: payload.previousText,
          polishRequested: payload.polish === true });
      }
      const rawText = await this.transcriber.transcribe(audio, payload.mimeType, payload.backend);
      const transcribedAt = performance.now();
      stage = "rewrite";
      if (payload.trace) this.dictationTraces.update(payload.requestId, { heard: rawText, timings: { transcriberMs: transcribedAt - decodedAt } });
      const backend = payload.backend ?? this.transcriber.defaultBackend;
      const isPhonon = backend === "phonon";
      const isBark = backend === "bark";
      const isFluidVoice = backend === "fluidvoice";
      let cleanupDiagnostics: CleanupDiagnostics | undefined;
      let explicitRepairDiagnostics: ExplicitCorrectionDiagnostics | undefined;
      const cleanInitialPhonon = isPhonon && !payload.previousText && process.env.AGENTIC_WEAR_PHONON_CLEAN_FILLERS !== "0";
      const text = cleanInitialPhonon
        ? cleanPhononFillers(rawText, value => { cleanupDiagnostics = value; }) : rawText;
      const cleanedAt = performance.now();
      // New watch explicitly requests local editing. Legacy build 51 keeps its existing path.
      const edit: DraftEdit = payload.localEdit && payload.previousText
        ? await this.draftEditor.rewrite(rawText, payload.previousText,
            { onPreparing: () => { void this.sendEditModel(payload.requestId, "preparing"); },
              onEditing: () => { void this.sendEditModel(payload.requestId, "editing"); } })
        : payload.finalIntent && !payload.previousText && !isBark && !isFluidVoice
          ? await this.draftEditor.rewrite(text, undefined, { clauseRestarts: cleanInitialPhonon, explicitCorrections: cleanInitialPhonon,
              modelBudgetMs: Math.max(0, 8_000 - (cleanedAt - startedAt)),
              onExplicitRepairs: value => { explicitRepairDiagnostics = value; } })
          // Fluid Speech Pro dictation gets FluidVoice's own on-device cleanup (Fluid 1.1 Splash), never Qwen or the Phonon cleaner.
          : isFluidVoice && !payload.previousText
            ? payload.polish
              // "Polish dictation": the local edit model structures the prompt. FluidVoice's fast cleanup runs
              // alongside and is the result whenever the polish is unavailable or refused.
              ? await this.draftEditor.polish(text, () => {
                  const fast = Promise.resolve(this.fluidCleanup.clean(text));
                  if (payload.trace) void fast.then(value => this.dictationTraces.update(payload.requestId, { fastCleanup: value.text }), () => undefined);
                  return fast;
                }, {
                  onPreparing: () => { void this.sendEditModel(payload.requestId, "preparing"); },
                  onEditing: () => { void this.sendEditModel(payload.requestId, "editing"); } })
              : await this.fluidCleanup.clean(text)
            : { text: payload.previousText ? await this.appServer.reviseDraft(payload.previousText, text, this.config.defaultCwd) : text };
      // A model can reintroduce fillers or stutters. Keep deterministic cleanup
      // on the final draft too, including every bounded rewrite fallback.
      const revisedText = cleanInitialPhonon ? cleanPhononFillers(edit.text) : edit.text;
      const beforeDelivery = performance.now();
      stage = "delivery";
      await this.send({
        version: 1,
        kind: "transcription.ready",
        requestId: payload.requestId,
        threadId: payload.threadId,
        text: revisedText,
        // The Watch offers "Restore original" whenever cleanup changed the words.
        ...((text !== rawText || (isFluidVoice && revisedText !== rawText) || (payload.finalIntent && !isBark && !isFluidVoice)) && !payload.previousText ? { rawText } : {}),
        ...(edit.notice ? { editNotice: edit.notice } : {}),
        ...(edit.editChoices ? { editChoices: edit.editChoices } : {}),
        revised: payload.previousText != null,
      });
      const deliveredAt = performance.now();
      if (payload.trace) {
        this.dictationTraces.update(payload.requestId, { result: revisedText, outcome: edit.outcome ?? "not_requested", finished: true,
          ...(edit.notice ? { notice: edit.notice } : {}),
          timings: { editMs: beforeDelivery - cleanedAt, totalMs: deliveredAt - startedAt } });
      }
      const ms = (value: number) => Math.round(value * 1000) / 1000;
      console.log(JSON.stringify({ level: "info", message: "transcription.bridge.timing",
        at: Date.now(),
        backend: isPhonon ? "phonon" : isBark ? "bark" : isFluidVoice ? "fluidvoice" : "other", audioBytes: audio.byteLength, cleanupApplied: cleanupDiagnostics !== undefined,
        ...(cleanupDiagnostics ? { cleanupDiagnostics } : {}),
        ...(explicitRepairDiagnostics ? { explicitRepairDiagnostics } : {}),
        rewriteOutcome: edit.outcome ?? "not_requested", postCleanupApplied: cleanInitialPhonon,
        postCleanupChanged: revisedText !== edit.text,
        base64DecodeMs: ms(decodedAt - startedAt), transcriberMs: ms(transcribedAt - decodedAt),
        cleanupMs: ms(cleanedAt - transcribedAt), revisionMs: ms(beforeDelivery - cleanedAt),
        encryptAndResultRelayMs: ms(deliveredAt - beforeDelivery), bridgeTotalMs: ms(deliveredAt - startedAt),
      }));
    } catch (error) {
      if (payload.trace) {
        this.dictationTraces.update(payload.requestId, { finished: true, failedStage: stage, error: publicError(error),
          timings: { totalMs: performance.now() - startedAt } });
      }
      console.error(JSON.stringify({ level: "error", message: "transcription.bridge.failed",
        at: Date.now(), stage,
        bridgeTotalMs: Math.round(performance.now() - startedAt) }));
      throw error;
    } finally {
      audio.fill(0);
    }
  }

  private async sendTerminalAlert(event: TerminalEvent): Promise<void> {
    await this.send({ version: 1, ...event });
    console.log(JSON.stringify({ level: "info", message: "watch.terminal.sent", eventId: event.eventId,
      threadId: event.threadId, sentAt: Date.now() }));
  }

  private sendT3CompletionAlert({ codexEventId, ...event }: T3CompletionEvent): Promise<void> {
    // A native alert could have gone out before T3 projected its ownership.
    // In that case the Watch recognizes the same ID and vibrates only once.
    return this.sendTerminalAlert({ ...event, eventId: codexEventId ?? event.eventId });
  }

  private async onTerminal(event: TerminalEvent): Promise<void> {
    const prefix = `turn:${event.threadId}:`;
    const suffix = ":completed";
    const nativeTurnId = event.kind === "terminal.completed" && event.eventId.startsWith(prefix) && event.eventId.endsWith(suffix)
      ? event.eventId.slice(prefix.length, -suffix.length) : "";
    const t3OwnsAlert = nativeTurnId && await this.t3.ownsCodexCompletion(event.threadId, nativeTurnId).catch((error: unknown) => {
      this.logT3Problem(error);
      return false;
    });
    if (!t3OwnsAlert) await this.sendTerminalAlert(event);
    this.turnTiming.markThread(event.threadId, "terminalSentToWatch");
    if (this.watchedThreadId === event.threadId && Date.now() <= this.watchExpiresAt) {
      await this.sendChatSnapshot(event.threadId, undefined, true).catch((error: unknown) => {
        console.error(JSON.stringify({
          level: "error",
          message: "Could not refresh the completed live chat",
          error: publicError(error),
        }));
      });
    }
    this.turnTiming.finishThread(event.threadId);
    void this.processPendingTurns().catch(() => undefined);
    await this.sendSessions().catch((error: unknown) => {
      console.error(JSON.stringify({ level: "error", message: "Could not refresh sessions", error: publicError(error) }));
    });
  }

  private async onQuestion(event: QuestionEvent): Promise<void> {
    await this.send({ version: 1, ...event });
    // Metadata only: never the question title, detail or options.
    console.log(JSON.stringify({ level: "info", message: "watch.question.sent", eventId: event.eventId,
      threadId: event.threadId, sentAt: Date.now() }));
    if (this.watchedThreadId === event.threadId && Date.now() <= this.watchExpiresAt) {
      await this.sendChatSnapshot(event.threadId, undefined, true).catch(() => undefined);
    }
  }

  private async onApproval(event: ApprovalEvent): Promise<void> {
    await this.send({ version: 1, ...event });
    if ([...this.liveCallThreads].some(([callId, threadId]) => threadId === event.threadId && this.liveVoice.owns(callId)))
      this.runBackgroundRefresh(() => this.sendChatSnapshot(event.threadId));
  }

  private async reportRealtimeVoiceCapability(): Promise<void> {
    const capability = await this.appServer.realtimeVoiceCapability();
    console.info(JSON.stringify({
      level: capability.realtimeApiAvailable ? "info" : "warn",
      message: capability.realtimeApiAvailable
        ? "Codex WebRTC signaling is exposed; voice entitlement is verified only by a negotiated call."
        : "Codex realtime API is unavailable.",
      realtimeVoiceAvailable: capability.available,
      realtimeApiAvailable: capability.realtimeApiAvailable,
      realtimeVoiceBlocker: capability.blocker,
    }));
  }

  /** Push live list changes, including activity-only updates. Coalesce while a
   * read is in flight; commit the signature only after relay delivery succeeds.
   * The existing five-second timer still handles expiry and delivery retries.
   */
  private refreshCloudInventory(): void {
    if (this.controller.signal.aborted) return;
    if (this.cloudInventoryTask) { this.cloudInventoryQueued = true; return; }
    // Receiver heartbeats move entries to the end of its discovery cache. Use
    // the same stable order regardless of which tab reported most recently.
    const signature = JSON.stringify(this.desktopCloud.sessions()
      .toSorted((left, right) => left.id.localeCompare(right.id))
      .map(withoutPickerProjectionTime));
    if (signature === this.lastCloudListState) return;
    this.cloudInventoryTask = this.sendSessions(undefined, true).then(() => { this.lastCloudListState = signature; })
      .catch((error: unknown) => {
        console.error(JSON.stringify({ level: "warn", message: "Could not push cloud inventory", error: publicError(error) }));
      }).finally(() => {
        this.cloudInventoryTask = null;
        if (this.cloudInventoryQueued) { this.cloudInventoryQueued = false; this.refreshCloudInventory(); }
      });
  }

  private async sendSessions(requestId?: string, reuseNativeInventory = false, knownRevision?: string): Promise<void> {
    const startedAt = performance.now();
    const cachedNative = reuseNativeInventory ? this.appServer.cachedSessions() : null;
    // Independent metadata reads must not add their deadlines together. Capture
    // browser routes only after they finish: a slow catalog must not publish a
    // directory captured before a newly discovered/opened chat arrived.
    let nativeMs = 0;
    const [nativeSessions, cloudSession, models, fastMode] = await Promise.all([
      cachedNative ?? this.appServer.listSessions().finally(() => { nativeMs = Math.round(performance.now() - startedAt); }),
      this.cloudTextSession?.session().then(value => value ?? this.cloudTextProof?.session())
        ?? this.cloudTextProof?.session(),
      cachedNative === null ? this.appServer.listModels().catch((error: unknown) => {
        console.error(JSON.stringify({ level: "warn", at: Date.now(),
          message: "Codex model catalog unavailable; using bridge defaults on the watch", error: publicError(error) }));
        return [] as ModelView[];
      }) : undefined,
      cachedNative === null ? this.fastModeAdvertisement() : undefined,
    ]);
    const routes: SessionView[] = [];
    if (cloudSession && !this.desktopCloud?.owns(cloudSession.id)) routes.push(cloudSession);
    const browserRoutes = this.desktopCloud?.sessions() ?? [];
    const projectedRoutes = await Promise.all(browserRoutes.map(async route => {
      if (!this.recoveryPicker || this.desktopCloud.configuredDot(route.id)) return route;
      const snapshot = await this.recoveryPicker.project(this.desktopCloud.snapshot(route.id));
      if (!snapshot.cloudCapabilities?.revision.startsWith(RECOVERY_REVISION_PREFIX)) return route;
      const { cloudEffort: _oldEffort, cloudEfforts: _oldEfforts, ...rest } = route;
      return { ...rest, cloudModel: snapshot.cloudModel, cloudCapabilities: snapshot.cloudCapabilities, cloudModels: snapshot.cloudModels, cloudEfforts: snapshot.cloudEfforts };
    }));
    routes.push(...projectedRoutes);
    const t3 = await this.t3Inventory(models !== undefined);
    const sessions = mergeSessionInventory(nativeSessions, [...routes, ...t3.sessions]);
    const revision = sessionsDirectoryRevision({
      sessions,
      t3Problem: t3.problem,
      nativeDotPreparation: false,
    });
    if (reuseNativeInventory && cachedNative !== null && knownRevision !== undefined && knownRevision === revision) {
      return;
    }
    const snapshot: SendablePayload = { version: 1, kind: "sessions.snapshot", sessions,
      revision,
      // Opening a Dot never prepares a call on this bridge. Advertise that on the existing inventory response.
      nativeDotPreparation: false,
      // chatSettings.inherit: a turn.submit with a null effort keeps the chat's own settings. Older bridges reject null without
      // answering, so the Watch sends it only after seeing this advertisement.
      // draftPolish: transcription.create may carry polish:true. Older bridges reject the unknown key without answering,
      // so the Watch asks for a polish only after seeing this advertisement.
      ...(models !== undefined ? { models, fastMode, chatSettings: { protocolVersion: 1, inherit: true }, draftPolish: { protocolVersion: 1, supported: true }, readAloudPush: { protocolVersion: 1, supported: true },
        // dictationTrace: transcription.create may carry trace:true and watch.capture.upload dictationRequestId/dictationWatchTimings.
        dictationTrace: { protocolVersion: 1, supported: true, destinationConsent: true } } : {}),
      // captureBundle: watch.capture.upload may hold captures and send up to this many in one message.
      captureBundle: { protocolVersion: 1, maxAttachments: MAX_CAPTURE_ATTACHMENTS },
      // captureSelection: this bridge accepts a model choice with a Watch capture.
      ...(t3.catalog && t3.catalog.providers.length > 0 ? { t3Catalog: { ...t3.catalog, captureSelection: true } } : {}),
      ...(t3.problem ? { t3Problem: t3.problem } : {}), generatedAt: Date.now() };
    if (requestId !== undefined) snapshot.requestId = requestId;
    const preparedMs = Math.round(performance.now() - startedAt);
    await this.send(snapshot);
    if (requestId) console.info(JSON.stringify({ level: "info", message: "session.inventory.sent", at: Date.now(),
      requestId, nativeCount: nativeSessions.length, browserCount: routes.length,
      browserThreadIds: routes.map(session => session.id).slice(0, 64),
      preparedMs, nativeMs, totalMs: Math.round(performance.now() - startedAt) }));
  }

  private async pushReadAloudAhead(streamId: string, requestId: string, fromSequence: number, count: number): Promise<void> {
    for (let i = 0; i < count; i++) {
      if (this.controller?.signal.aborted || this.liveVoice.active || this.nativeDotVoice.active || this.selectedCloudVoice.active || this.waitingLiveStart) {
        return;
      }
      const startedAt = performance.now();
      let chunk: Awaited<ReturnType<MacReadAloud["next"]>>;
      try {
        chunk = await this.readAloud.next(streamId, fromSequence + i);
      } catch {
        return;
      }
      const processingMs = Math.min(120000, Math.max(0, Math.round(performance.now() - startedAt)));
      if (this.controller?.signal.aborted || this.liveVoice.active || this.nativeDotVoice.active || this.selectedCloudVoice.active || this.waitingLiveStart) {
        return;
      }
      await this.send({ version: 1, kind: "readAloud.chunk", requestId, streamId, ...chunk });
      console.log(JSON.stringify({ level: "info", message: "readAloud.bridge.timing", at: Date.now(),
        sequence: chunk.sequence, pushed: true, audioEncoding: chunk.audioEncoding ?? "pcm16",
        audioBytes: Buffer.from(chunk.audioBase64, "base64").length, pcmBytes: chunk.pcmBytes, processingMs,
        replySendMs: Math.max(0, Math.round(performance.now() - startedAt) - processingMs) }));
      if (chunk.done || chunk.final) return;
    }
  }

  private async fastModeAdvertisement(): Promise<{
    protocolVersion: number; supported: boolean; eligible: boolean; defaultModel: string | null;
  }> {
    const capability = await this.appServer.fastModeCapability(this.config.defaultCwd)
      .catch(() => ({ supported: this.appServer.supportsFastMode, eligible: false, defaultModel: null }));
    return { protocolVersion: 1, ...capability };
  }

  private async cloudChatSnapshot(threadId: string, refresh = false) {
    const browser = this.desktopCloud.snapshot(threadId);
    const snapshot = this.nativeCloudHistory && !this.desktopCloud.configuredDot(threadId)
      ? await this.nativeCloudHistory.snapshot(browser, refresh) : browser;
    const projected = this.recoveryPicker && !this.desktopCloud.configuredDot(threadId)
      ? await this.recoveryPicker.project(snapshot) : snapshot;
    const permissions = this.cloudVoiceActions?.messages(threadId) ?? [];
    const combined = permissions.length ? { ...projected, messages: [...projected.messages, ...permissions] } : projected;
    return this.watchCaptures?.decorateSnapshot ? await this.watchCaptures.decorateSnapshot(combined) : combined;
  }

  private async sendChatSnapshot(
    threadId: string,
    requestId?: string,
    forceRefresh = false,
    refreshLiveApproval = false,
    refreshOptions?: { background?: boolean; knownRevision?: string },
  ): Promise<void> {
    if (isT3Id(threadId)) {
      // Sample the fingerprint before reading: a change that lands while the snapshot is read then differs from it
      // and is pushed by the next poll, instead of being marked as already sent.
      const before = this.watchedThreadId === threadId
        ? await (this.t3.fingerprint?.(threadId) ?? Promise.resolve(undefined)).catch(() => undefined) : undefined;
      const rawSnapshot = await this.t3.chatSnapshot(threadId, this.watchedT3Commands && this.watchedThreadId === threadId && Date.now() <= this.watchExpiresAt && this.config.watchPublicKey ? JSON.stringify([this.config.pairId, this.config.watchPublicKey]) : undefined);
      const snapshot = this.watchCaptures?.decorateSnapshot ? await this.watchCaptures.decorateSnapshot(rawSnapshot) : rawSnapshot;
      if (this.watchedThreadId === threadId && before !== undefined) this.t3Fingerprint = before;
      if (snapshot.status !== "active") {
        this.t3SubmittedAt.delete(threadId);
      }
      const generatedAt = Date.now();
      const full: SendablePayload = {
        version: 1 as const,
        kind: "chat.snapshot",
        requestId,
        ...snapshot,
        generatedAt,
      };
      await this.deliverChatPayload(
        threadId,
        full,
        (fullWithRevision) =>
          Buffer.byteLength(JSON.stringify(fullWithRevision), "utf8") <= 1900
            ? fullWithRevision
            : cloudHistoryPayloads(snapshot, generatedAt, requestId).inline,
        requestId,
        refreshOptions,
      );
      return;
    }
    const liveSequence = this.liveSnapshotSequence = (this.liveSnapshotSequence || 0) + 1;
    // Capture the call before awaiting a snapshot, so a response from an ended
    // call cannot be attached to a newer call on the same thread.
    const liveCallIds = [...this.liveCallThreads].filter(([callId, id]) =>
      id === threadId && (this.liveVoice?.owns(callId) || this.cloudVoice?.owns(callId))).map(([callId]) => callId);
    if (this.desktopCloud?.owns(threadId)) {
      const snapshot = await this.cloudChatSnapshot(threadId, Boolean(requestId) ||
        (this.watchedThreadId === threadId && Date.now() <= this.watchExpiresAt));
      for (const callId of liveCallIds) {
        if (!this.cloudVoice?.owns(callId) || this.liveCallThreads.get(callId) !== threadId) continue;
        const view = this.liveApprovalView.project(callId, snapshot, liveSequence, refreshLiveApproval);
        if (view) await this.send(view);
      }
      const signature = JSON.stringify(withoutPickerProjectionTime(snapshot));
      if(!requestId && this.cloudHistorySignatures.get(threadId)===signature)return;
      this.cloudHistorySignatures.set(threadId,signature);
      try {
        const { full, inline } = cloudHistoryPayloads(snapshot, Date.now(), requestId);
        // The complete supported window always reaches the inbox quietly. The
        // high-priority inline push (latest history inside the encrypted push,
        // independent of an inbox DNS lookup) is limited to moments where the
        // Watch is plausibly looking, and coalesced to one per 3 s per thread.
        // Unthrottled wake pushes with no visible notification risk FCM
        // deprioritising the app and drain the Watch battery.
        await this.deliverChatPayload(threadId, full, () => inline, requestId, refreshOptions);
      } catch(error) {
        if(this.cloudHistorySignatures.get(threadId)===signature)this.cloudHistorySignatures.delete(threadId);
        throw error;
      }
      return;
    }
    const cloudRoute = await this.cloudTextRoute(threadId);
    if (cloudRoute && cloudRoute === this.cloudTextSession) {
      // A direct refresh also carries durable request progress, without waiting
      // for the periodic callback or allowing a snapshot failure to hide it.
      await cloudRoute.publish((payload) => this.send(payload), false);
      await cloudRoute.deliverSnapshot((payload) => this.send(payload), requestId, { trigger: "direct",
        subscriptionAcceptedAt: this.watchAcceptedAt, subscriptionExpiresAt: this.watchExpiresAt });
      return;
    }
    if (!cloudRoute && this.appServer.sharedServerEnabled && this.watchedThreadId === threadId && this.watchExpiresAt > Date.now())
      await this.appServer.watchSharedThread(threadId, this.watchExpiresAt - Date.now(), this.watchedNativeAppScopes);
    const rawSnapshot = cloudRoute
      ? await cloudRoute.snapshot()
      : await this.appServer.chatSnapshot(threadId, requestId !== undefined || forceRefresh);
    const snapshot = this.watchCaptures?.decorateSnapshot ? await this.watchCaptures.decorateSnapshot(rawSnapshot) : rawSnapshot;
    if (!cloudRoute) for (const callId of liveCallIds) {
      if (!this.liveVoice.owns(callId) || this.liveCallThreads.get(callId) !== threadId) continue;
      const view = this.liveApprovalView.project(callId, snapshot, liveSequence, refreshLiveApproval);
      if (view) await this.send(view);
    }
    const generatedAt = "generatedAt" in snapshot && typeof snapshot.generatedAt === "number" ? snapshot.generatedAt : Date.now();
    const full: SendablePayload = {
      version: 1 as const, kind: "chat.snapshot", requestId, ...snapshot,
      generatedAt,
    };
    await this.deliverChatPayload(
      threadId,
      full,
      () => cloudHistoryPayloads(snapshot, generatedAt, requestId).inline,
      requestId,
      refreshOptions,
    );
    if (!cloudRoute) this.turnTiming.markThread(threadId, forceRefresh ? "finalSnapshotSent" : "firstStreamSnapshotSent");
  }

  private async deliverChatPayload(
    threadId: string,
    full: SendablePayload,
    buildInline: (fullWithRevision: SendablePayload) => SendablePayload,
    requestId?: string,
    refreshOptions?: { background?: boolean; knownRevision?: string },
  ): Promise<void> {
    const revision = chatSnapshotRevision(full);
    const fullWithRevision: SendablePayload = revision ? { ...full, revision } : full;
    if (refreshOptions?.background === true && requestId) {
      if (revision && refreshOptions.knownRevision === revision) {
        await this.send({
          version: 1,
          kind: "chat.unchanged",
          requestId,
          threadId,
          revision,
          generatedAt: Date.now(),
        });
        return;
      }
      await this.send(fullWithRevision);
      return;
    }
    const reason = requestId ? "request" as const : this.cloudInlineReason(threadId);
    if (!reason) {
      await this.send(fullWithRevision);
      return;
    }
    const wait = (this.cloudInlineLastAt.get(threadId) ?? 0) + CLOUD_INLINE_MIN_INTERVAL_MS - Date.now();
    if (requestId || wait <= 0) {
      this.clearCloudInlineTimer(threadId);
      this.cloudInlineLastAt.set(threadId, Date.now());
      const inline = buildInline(fullWithRevision);
      const inlineComplete =
        inline.partial !== true &&
        inline.historyLoading !== true &&
        (!Array.isArray(inline.messages) ||
          !inline.messages.some(
            (message) =>
              message !== null &&
              typeof message === "object" &&
              (message as Record<string, unknown>).truncated === true,
          ));
      let inlineOut = inline;
      if (inlineComplete && revision && !("revision" in inline)) {
        const candidate = { ...inline, revision };
        if (Buffer.byteLength(JSON.stringify(candidate), "utf8") <= 1900) {
          inlineOut = candidate;
        }
      }
      await this.send(inlineOut, reason);
      if (JSON.stringify(fullWithRevision) !== JSON.stringify(inlineOut)) {
        await this.send(fullWithRevision);
      }
    } else {
      await this.send(fullWithRevision);
      this.scheduleCloudInline(threadId, wait);
    }
  }

  private async cloudTextRoute(threadId: unknown): Promise<CloudTextSession | CloudTextProof | null> {
    if (this.cloudTextSession?.owns(threadId) && await this.cloudTextSession.configured()) return this.cloudTextSession;
    return this.cloudTextProof?.owns(threadId) ? this.cloudTextProof : null;
  }

  private onAgentOutput(threadId: string): Promise<void> {
    if (this.watchedThreadId !== threadId || Date.now() > this.watchExpiresAt || this.chatSyncTimer) {
      return Promise.resolve();
    }
    // The first output after a quiet spell (normally a turn's first text) goes out at once; the burst that
    // follows is coalesced as before.
    const quiet = Date.now() - this.lastChatStreamAt > CHAT_SYNC_DEBOUNCE_MS * 3;
    this.chatSyncTimer = setTimeout(() => {
      this.chatSyncTimer = null;
      if (this.watchedThreadId !== threadId || Date.now() > this.watchExpiresAt) return;
      this.lastChatStreamAt = Date.now();
      void this.sendChatSnapshot(threadId).catch((error: unknown) => {
        console.error(JSON.stringify({ level: "error", message: "Could not stream chat snapshot", error: publicError(error) }));
      });
    }, quiet ? 0 : CHAT_SYNC_DEBOUNCE_MS);
    this.chatSyncTimer.unref();
    return Promise.resolve();
  }

  private cloudInlineReason(threadId: string): "watched" | "terminal" | null {
    const now = Date.now();
    if (this.watchedThreadId === threadId && now <= this.watchExpiresAt) return "watched";
    const terminalAt = this.cloudTerminalAt.get(threadId);
    if (terminalAt !== undefined && now - terminalAt <= CLOUD_INLINE_TERMINAL_WINDOW_MS) return "terminal";
    return null;
  }

  private clearCloudInlineTimer(threadId: string): void {
    const timer = this.cloudInlineTimers.get(threadId);
    if (timer) clearTimeout(timer);
    this.cloudInlineTimers.delete(threadId);
  }

  // One trailing inline push per window, carrying the latest snapshot.
  private scheduleCloudInline(threadId: string, delayMs: number): void {
    if (this.cloudInlineTimers.has(threadId)) return;
    const timer = setTimeout(() => {
      this.cloudInlineTimers.delete(threadId);
      const reason = this.cloudInlineReason(threadId);
      if (!reason) return;
      if (!this.desktopCloud?.owns(threadId)) {
        // Read the latest native cache at the trailing edge; never replay old controls.
        void this.sendChatSnapshot(threadId).catch((error: unknown) => {
          console.error(JSON.stringify({ level: "error", message: "Could not push native history", error: publicError(error) }));
        });
        return;
      }
      this.cloudInlineLastAt.set(threadId, Date.now());
      void this.cloudChatSnapshot(threadId).then(snapshot => {
        const { inline } = cloudHistoryPayloads(snapshot, Date.now());
        return this.send(inline, reason);
      }).catch((error: unknown) => {
        console.error(JSON.stringify({ level: "error", message: "Could not push cloud history", error: publicError(error) }));
      });
    }, Math.max(0, delayMs));
    timer.unref();
    this.cloudInlineTimers.set(threadId, timer);
  }

  /** Edit-model loading notice for the Watch. Older Watch builds ignore these kinds. */
  private async sendEditModel(requestId: string, state: "preparing" | "ready" | "editing"): Promise<void> {
    try { await this.send({ version: 1, kind: `draft.model.${state}`, requestId }); } catch { /* notice only */ }
  }

  private async send(payload: SendablePayload, inlineReason?: "request" | "watched" | "terminal"): Promise<void> {
    const inlineHistory = inlineReason !== undefined;
    if ((payload.kind === "feedback.accepted" || payload.kind === "feedback.error") && typeof payload.requestId === "string")
      payload = await this.turnReceipts.finish(payload.requestId, payload) as SendablePayload;
    if ((payload.kind === "turn.accepted" || payload.kind === "turn.error" || payload.kind === "live.taskCreated" ||
        (payload.kind === "live.error" && payload.callId === undefined)) &&
        typeof payload.requestId === "string") {
      payload = await this.turnReceipts.finish(
        payload.requestId, payload, payload.deliveryUncertain !== true, payload.deferred === true,
      ) as SendablePayload;
    }
    const encrypted = await this.crypto.encrypt(payload);
    const replaceKey = snapshotReplacementKey(this.config?.pairId ?? "", payload);
    const envelope = replaceKey ? { ...encrypted, replaceKey } : encrypted;
    if(inlineHistory && JSON.stringify(envelope).length>3000)throw new Error("Chat history exceeded the inline push limit");
    await this.relay.sendToWatch(inlineHistory || shouldWakeWatch(payload.kind) ? envelope : { ...envelope, wake: false });
    if(inlineHistory)console.info(JSON.stringify({level:"info",message:"desktop.cloud.history_pushed",threadId:payload.threadId,
      reason:inlineReason,generatedAt:payload.generatedAt,relayAcceptedAt:Date.now(),envelopeChars:JSON.stringify(envelope).length}));
  }

  private async persistOwnedThreads(): Promise<void> {
    this.config.watchOwnedThreadIds = [...this.ownedThreads].slice(-200);
    await this.persistConfig();
  }

  private async loadPendingTurns(): Promise<void> {
    this.pendingTurns.clear();
    for (const stored of this.config.pendingTurns ?? []) {
      const payload = pendingTurnSchema.parse(await this.crypto.openLocal(stored.id, stored));
      if (payload.requestId !== stored.id) {
        throw new Error("Pending Watch prompt id did not match its encrypted record");
      }
      this.pendingTurns.set(stored.id, {
        payload,
        sealed: { nonce: stored.nonce, ciphertext: stored.ciphertext },
      });
    }
  }

  private async storePendingTurn(payload: PendingTurn): Promise<void> {
    const parsed = pendingTurnSchema.parse(payload);
    if (this.pendingTurns.has(parsed.requestId)) return;
    if (this.pendingTurns.size >= MAX_PENDING_TURNS) {
      throw new Error("The bridge already has too many prompts waiting for session ownership. No prompt was queued; release a Codex session and retry.");
    }
    await this.savePendingTurn(parsed);
  }

  private async savePendingTurn(payload: PendingTurn): Promise<void> {
    const parsed = pendingTurnSchema.parse(payload);
    const sealed = await this.crypto.sealLocal(parsed.requestId, parsed);
    this.pendingTurns.set(parsed.requestId, { payload: parsed, sealed });
    await this.persistPendingTurns();
  }

  private async markPendingExternalAttempt(
    payload: PendingTurn,
    baseline: ExternalTurnBaseline,
  ): Promise<void> {
    await this.savePendingTurn({
      ...payload,
      externalAttempt: {
        attemptedAt: Date.now(),
        userMessageIds: baseline.userMessageIds,
      },
    });
  }

  private async clearPendingExternalAttempt(pending: StoredPendingTurn): Promise<void> {
    const { externalAttempt: _externalAttempt, ...payload } = pending.payload;
    await this.savePendingTurn(payload);
  }

  private async removePendingTurn(requestId: string): Promise<boolean> {
    if (!this.pendingTurns.delete(requestId)) return false;
    await this.persistPendingTurns();
    return true;
  }

  private async processPendingTurns(): Promise<void> {
    if (this.pendingTurnTask) return this.pendingTurnTask;
    this.pendingTurnTask = this.processPendingTurnsNow().finally(() => {
      this.pendingTurnTask = null;
    });
    return this.pendingTurnTask;
  }

  private async processPendingTurnsNow(): Promise<void> {
    for (const [requestId, pending] of this.pendingTurns) {
      if (this.desktopCloud?.owns(pending.payload.threadId)) {
        await this.reportBlockedPendingTurn({ ...pending.payload,
          blockedReason: "This cloud chat now receives messages only. This adapter will not resend the saved prompt. Check Codex for any earlier attempt before sending your draft there." });
        continue;
      }
      if (pending.payload.blockedReason) {
        await this.reportBlockedPendingTurn(pending.payload);
        continue;
      }
      if (pending.payload.externalAttempt) {
        let deliveryStatus;
        try {
          deliveryStatus = await this.appServer.reconcileExternalTurn(
            pending.payload.threadId,
            pending.payload.text,
            pending.payload.externalAttempt,
          );
        } catch (error) {
          if (isRetryablePendingTurnError(error)) continue;
          throw error;
        }
        if (deliveryStatus === "delivered") {
          await this.finishPendingTurn(requestId, pending.payload.threadId);
          continue;
        }
        if (deliveryStatus === "waiting") continue;
        await this.clearPendingExternalAttempt(pending);
      }
      let result;
      try {
        result = await this.appServer.submitTurn(
          pending.payload.threadId,
          pending.payload.text,
          this.config.defaultCwd,
          pending.payload.model,
          pending.payload.effort,
          requestId,
          (baseline, followUpMode) => this.markPendingExternalAttempt({
            ...pending.payload,
            followUpAction: followUpMode,
          }, baseline),
          pending.payload.followUpAction ?? "default",
          ...(pending.payload.fastMode !== undefined ? [pending.payload.fastMode] as const : []),
        );
      } catch (error) {
        if (error instanceof ForeignThreadSelectionError || error instanceof ForeignThreadSteerError || error instanceof FastModeUnavailableError || error instanceof TurnDeliveryUncertainError) {
          // Persist the terminal decision before notifying the watch. A crash
          // or lost notification must never revive this rejected submission.
          const blocked = { ...pending.payload, blockedReason: error.message,
            ...(error instanceof TurnDeliveryUncertainError ? { blockedDeliveryUncertain: true } : {}) };
          await this.savePendingTurn(blocked);
          await this.reportBlockedPendingTurn(blocked);
          continue;
        }
        if (isRetryablePendingTurnError(error)) continue;
        throw error;
      }
      if (result.state === "waiting") continue;
      await this.finishPendingTurn(requestId, result.threadId, result.steered);
    }
  }

  private async reportBlockedPendingTurn(pending: PendingTurn): Promise<void> {
    try {
      await this.send({
        version: 1,
        kind: "turn.error",
        requestId: pending.requestId,
        threadId: pending.threadId,
        deferred: true,
        draftText: pending.text,
        message: pending.blockedReason,
        ...(pending.blockedDeliveryUncertain ? { deliveryUncertain: true } : {}),
        occurredAt: Date.now(),
      });
      await this.removePendingTurn(pending.requestId);
    } catch (error) {
      // Keep the blocked record for receipt redelivery; never resubmit it.
      console.error(JSON.stringify({ level: "warn", message: "Could not deliver a blocked Watch prompt notice", error: publicError(error) }));
    }
  }

  private async finishPendingTurn(requestId: string, threadId: string, steered = false): Promise<void> {
    const fastMode = this.pendingTurns.get(requestId)?.payload.fastMode;
    await this.removePendingTurn(requestId);
    await this.send({
      version: 1,
      kind: "turn.started",
      requestId,
      threadId,
      selectionApplied: true,
      backendAcknowledged: null,
      message: [steered
        ? "Steered the active turn. Your selected model and reasoning will be used for the next new turn."
        : "Prompt submitted with the requested settings. Backend model settings are not reported.",
        tierNotice(fastMode)].filter(Boolean).join(" "),
    });
    await this.sendSessions().catch(() => undefined);
  }

  private async persistPendingTurns(): Promise<void> {
    this.config.pendingTurns = [...this.pendingTurns].map(([id, pending]) => ({
      id,
      nonce: pending.sealed.nonce,
      ciphertext: pending.sealed.ciphertext,
    }));
    await this.persistConfig();
  }

  private async persistConfig(): Promise<void> {
    this.persistTask = this.persistTask.catch(() => undefined).then(() => writeConfig(this.config));
    await this.persistTask;
  }
}

function tierNotice(fastMode?: boolean): string | undefined {
  if (fastMode === undefined) return undefined;
  return `${fastMode ? "Fast" : "Standard"} requested for new turns in this task. An already-running turn keeps its current tier.`;
}

function turnAcceptedMessage(result: TurnSubmissionResult): string | undefined {
  if (result.state === "waiting" && result.followUpMode === "queue") {
    return "Queued on the Watch. Waiting for the active turn to finish so the selected model and reasoning can be applied exactly.";
  }
  if (result.state === "waiting") {
    return "Prompt saved for this chat. Waiting for Codex Desktop to apply the Watch model and reasoning selection exactly.";
  }
  if (result.steered) {
    return "Steered the active turn. Your selected model and reasoning will be used for the next new turn.";
  }
  if (result.state === "queued" && result.followUpMode === "queue") {
    return "Queued after the active turn.";
  }
  return undefined;
}

export function publicError(error: unknown): string {
  const message = error instanceof Error ? error.message : "The request could not be completed";
  return sanitizePublicText(message) || "The request could not be completed";
}

export function publicRequestError(error: unknown, kind: WatchPayload["kind"]): string {
  if (error instanceof T3RequestError) return error.message;
  const message = publicError(error);
  if (error instanceof BrowserSendUncertainError || error instanceof CloudOpenRefusedError) return message;
  if (kind.startsWith("live.")) {
    if (kind === "live.start" && /active writer|actively writing this session|active session in another client|session is (?:currently )?active in another client|another (?:Codex )?client|owns this session/iu.test(message)) {
      return "Another Codex client holds this task's writer. Voice did not start. Restore the shared Desktop/bridge connection, then reconnect to this task.";
    }
    if (/timed out/iu.test(message))
      return "Codex did not confirm this voice request. Check the call in Codex before reconnecting.";
    return message;
  }
  if (/timed out/iu.test(message)) {
    if (kind === "feedback.submit") {
      return "Codex did not acknowledge the feedback. Delivery is unconfirmed; no automatic retry was sent.";
    }
    return kind === "chat.watch"
      ? "Codex did not return this chat in time. Keep Codex and your private bridge running, then retry."
      : "Codex did not acknowledge the prompt in time. Keep Codex and your private bridge running, then retry.";
  }
  if (/unauthori[sz]ed|sign(?:ed)? out|log in/iu.test(message)) {
    return "Codex is signed out on the bridge host. Sign in there, then retry.";
  }
  if (/not found|no rollout|not loaded/iu.test(message)) {
    if (kind === "turn.submit") {
      return "Codex could not synchronize this session after retrying. Agentic Wear did not queue or send your message, and your draft remains on the watch. Refresh sessions and retry.";
    }
    return "The bridge could not load this session after resyncing. Agentic Wear kept your selection. Refresh sessions and retry; choose another chat only if this one no longer appears.";
  }
  if (/cancel(?:led|ed)/iu.test(message)) {
    if (kind === "turn.submit") {
      return "Codex cancelled session synchronization after the bridge retried it. Agentic Wear did not queue or send your message, and your draft remains on the watch. Refresh sessions and retry.";
    }
    return "Codex briefly cancelled the chat-history sync after the bridge retried it. Agentic Wear kept your selection and draft; refresh sessions and retry.";
  }
  if (/not connected|socket closed|app server closed/iu.test(message)) {
    return "The private bridge lost its Codex connection. Restart Codex and the Agentic Wear bridge, then retry.";
  }
  if (/active writer|actively writing this session|active session in another client|session is (?:currently )?active in another client|session is busy|another (?:Codex )?client|owns this session/iu.test(message)) {
    return "Another Codex client owns this active session. Agentic Wear did not queue or send your prompt. Keep the draft and retry this same chat after its turn finishes; Agentic Wear will not create another chat.";
  }
  if (/unknown variant [`']thread\/queue\/add|queued submission operation failed/iu.test(message)) {
    return "This Codex App Server does not support queued watch prompts. Agentic Wear did not queue or send your prompt; keep the draft and retry after the current turn finishes.";
  }
  return message;
}

const T3_TEXT_ONLY_KINDS: ReadonlySet<string> = new Set([
  "live.prepare", "live.activate", "live.newTask", "live.start", "live.capability", "question.answer", "feedback.submit",
]);
const CHAT_SYNC_DEBOUNCE_MS = 700;
const CHAT_WATCH_TTL_MS = 90_000;
const CLOUD_INLINE_MIN_INTERVAL_MS = 3_000;
const CLOUD_INLINE_TERMINAL_WINDOW_MS = 15_000;
const POST_CALL_REFRESH_DELAY_MS = 750;
const LIVE_CAPABILITY_CACHE_MS = 60_000;
const PENDING_TURN_RETRY_MS = 2_000;
const MAX_PENDING_TURNS = 20;

function supportsLiveVoice(capability: RealtimeVoiceCapability, voice: string): boolean {
  return capability.realtimeApiAvailable && Boolean(capability.voices?.v1.includes(voice));
}

function isRetryablePendingTurnError(error: unknown): boolean {
  if (error instanceof TurnDeliveryUncertainError) return false;
  return /active writer|actively writing this session|active session in another client|session is (?:currently )?active in another client|not found|no rollout|not available|temporarily unavailable|cancel(?:led|ed)/iu
    .test(error instanceof Error ? error.message : "");
}

function abortError(signal: AbortSignal): Error {
  return signal.reason instanceof Error ? signal.reason : new Error("Bridge stopped");
}

function raceWithAbort<T>(promise: Promise<T>, signal: AbortSignal): Promise<T> {
  if (signal.aborted) return Promise.reject(abortError(signal));
  return new Promise<T>((resolve, reject) => {
    const onAbort = () => reject(abortError(signal));
    signal.addEventListener("abort", onAbort, { once: true });
    promise.then(
      (value) => { signal.removeEventListener("abort", onAbort); resolve(value); },
      (error: unknown) => { signal.removeEventListener("abort", onAbort); reject(error); },
    );
  });
}

function safeRelayError(error: unknown, pairId?: string): string {
  const raw = error instanceof Error ? error.message : "Unknown error";
  let sanitized = sanitizePublicText(raw)
    .replace(/https?:\/\/\S+/giu, "[url]")
    .replace(/\/v1\/pairs\/\S+/giu, "/v1/pairs/[redacted]");
  if (pairId) {
    sanitized = sanitized.split(pairId).join("[pair]");
  }
  return (sanitized.trim() || "Unknown error").slice(0, 160);
}
