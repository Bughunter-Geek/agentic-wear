import { createHash, randomUUID, timingSafeEqual } from "node:crypto";
import { chmod, lstat, unlink } from "node:fs/promises";
import { createConnection, createServer, type Server, type Socket } from "node:net";
import { z } from "zod";
import type { ChatSnapshot, SessionView } from "./app-server-client.js";
import type { BridgeConfig } from "./config.js";
import { CloudActivity } from "./cloud-activity.js";
import { CLOUD_PICKER_MAX_AGE_MS, validateCloudSelection, type CloudSelectionRequest } from "./cloud-picker.js";
import { nativeVoiceCommandSchema, type NativeVoiceCommand, type NativeVoiceEvent } from "./native-dot-protocol.js";
import {
  CLOUD_COMMAND_FRAME_BYTES, CLOUD_FEATURE_RESYNC_SETTINGS, CLOUD_FEATURE_SEND_IMAGE, CLOUD_FEATURE_SEND_VIDEO, CLOUD_FRAME_BYTES, CLOUD_MAX_AGE_MS, DEFAULT_CLOUD_CHAT_TITLE, DYNAMIC_CLOUD_OWN_MS, MAX_CLOUD_MEDIA_CHUNK_BYTES, MAX_CLOUD_MEDIA_CHUNKS, autoCloudChatsEnabled, cloudEventId, hasCloudMp4Magic, isCloudChatUuid, cloudFrameSchema, cloudHelloSchema, cloudMediaAttachmentSchema,
  desktopCloudConfigPath, desktopCloudPairBinding, desktopCloudSocketPath, logDesktopCloud,
  readDesktopCloudConfig, readPrivateJson, writePrivateJson,
  type CloudFeedback, type CloudFeedbackResult, type CloudImageAttachment, type CloudMediaAttachment, type CloudOpenReason, type CloudSendResult, type CloudFrame, type CloudLog, type CloudSnapshot, type CloudTerminal, type DesktopCloudConfig,
} from "./desktop-cloud-protocol.js";

const receiptsSchema = z.object({ version: z.literal(1), pairBinding: z.string(),
  eventIds: z.array(z.string().max(128)).max(1024) }).strict();
/** An authenticated matching browser receipt proves Send was never clicked. */
export class BrowserSendNotSentError extends Error {}
/** Browser evidence may show a local queue without proving provider acceptance. */
export class BrowserSendUncertainError extends Error {
  constructor(readonly result: CloudSendResult) { super(result.browserQueue ? result.message : `Browser delivery is uncertain. ${result.message}`); }
}
/** The receiver refused to open a chat. Its message is one of the bridge's own fixed sentences (see OPEN_FAILURE_TEXT), already
 * written for the Watch, so it is shown as is and never reinterpreted as an upstream Codex error. */
export class CloudOpenRefusedError extends Error {}
function sameSecret(a: string, b: string): boolean {
  const left = Buffer.from(a), right = Buffer.from(b);
  return left.length === right.length && timingSafeEqual(left, right);
}
async function removeStaleSocket(path: string): Promise<void> {
  const stat = await lstat(path).catch((error: NodeJS.ErrnoException) => {
    if (error.code === "ENOENT") return null; throw error;
  });
  if (!stat) return;
  if (!stat.isSocket() || stat.uid !== process.getuid?.()) throw new Error("Cloud socket path is already occupied");
  const inactive = await new Promise<boolean>((resolve) => {
    const probe = createConnection(path);
    probe.once("connect", () => { probe.destroy(); resolve(false); });
    probe.once("error", (error: NodeJS.ErrnoException) => resolve(error.code === "ECONNREFUSED" || error.code === "ENOENT"));
    probe.setTimeout(500, () => { probe.destroy(); resolve(false); });
  });
  if (!inactive) throw new Error("A cloud receiver is already listening");
  const current = await lstat(path).catch(() => null);
  if (current?.ino === stat.ino && current.isSocket()) await unlink(path);
}

function cloudFields(snapshot: CloudSnapshot | undefined): Pick<SessionView, "cloudModel" | "cloudModels" | "cloudEffort" | "cloudEfforts" | "cloudCapabilities"> {
  if (!snapshot) return {};
  return { ...(snapshot.cloudCapabilities ? { cloudCapabilities: snapshot.cloudCapabilities } : {}), ...(snapshot.cloudModel ? { cloudModel: snapshot.cloudModel } : {}), ...(snapshot.cloudModels?.length ? { cloudModels: snapshot.cloudModels } : {}),
    ...(snapshot.cloudEffort ? { cloudEffort: snapshot.cloudEffort } : {}), ...(snapshot.cloudEfforts?.length ? { cloudEfforts: snapshot.cloudEfforts } : {}) };
}
/** A model-only intermediate snapshot is not a completed reasoning refresh. */
function pickerReady(snapshot: CloudSnapshot, since: number, now = Date.now()): boolean {
  const cap = snapshot.cloudCapabilities;
  const fresh = (at: number) => at > 0 && at <= now + 5_000 && now - at < CLOUD_PICKER_MAX_AGE_MS;
  if (!cap || cap.scope.threadId !== snapshot.threadId || cap.modelsObservedAt < since ||
      !fresh(cap.modelsObservedAt) || !cap.models.includes(cap.scope.model) ||
      (snapshot.cloudModel !== undefined && snapshot.cloudModel !== cap.scope.model)) return false;
  const effort = snapshot.cloudEffort;
  if (!effort && !snapshot.cloudEfforts?.length && !cap.efforts.length) return true;
  // Previously observed unselected positions may remain valid within their real
  // observation window; do not require refreshing every position by changing it.
  return fresh(cap.effortsObservedAt) && cap.efforts.length > 0 &&
    (!effort || cap.efforts.some(choice => choice.index === effort.index && choice.label === effort.label));
}
/** What the receiver said about an open request. `reason` is absent when it gave none (an older receiver, a timeout, an expired request). */
type OpenOutcome = { opened: boolean; reason?: CloudOpenReason };
/** What the user can do about a chat that would not open. Fixed sentences chosen by the receiver's closed reason; none carries page
 * text. `no-page`/`silent`/`blocked` are what the receiver's page state says, `vpn-off`/`vpn-blocked` what Chrome's VPN extension
 * state adds to a redirect; the last entry is the general case with no reason. */
const OPEN_FAILED = "The receiver could not open this chat.";
const OPEN_FAILURE_TEXT: Record<"dot" | "cloud", Record<CloudOpenReason | "unknown", string>> = {
  dot: {
    "no-page": `${OPEN_FAILED} The Dot is not connected. Open it in Chrome and make sure Chrome is online, then retry.`,
    silent: `${OPEN_FAILED} The Dot has stopped responding. Reload its tab in Chrome, then retry.`,
    blocked: `${OPEN_FAILED} Your Dot is not showing in Chrome. You may have disconnected it, or Chrome is signed out or offline (or your VPN is off, if you use one). Open your Dot on chatgpt.com, check it is still connected, then retry.`,
    "vpn-off": `${OPEN_FAILED} Your VPN extension is off in Chrome, so ChatGPT will not show your Dot. Turn it on: your Dot reopens by itself, then retry.`,
    "vpn-blocked": `${OPEN_FAILED} Your VPN extension is on, but ChatGPT will not show your Dot from that location. Pick another location in it: your Dot reopens by itself, then retry.`,
    unknown: `${OPEN_FAILED} The Dot is probably not connected. Open it in Chrome and make sure Chrome is online, then retry.`,
  },
  cloud: {
    "no-page": `${OPEN_FAILED} Codex is not connected. Open the chat's page in Chrome with the receiver extension on, then retry.`,
    silent: `${OPEN_FAILED} Codex has stopped responding. Reload its page in Chrome, then retry.`,
    blocked: `${OPEN_FAILED} The Codex page is not ready. It may be signed out, offline or still loading. Check that Chrome is online and signed in, reload the page, then retry.`,
    "vpn-off": `${OPEN_FAILED} Your VPN extension is off in Chrome, so ChatGPT will not show this chat. Turn it on, then retry.`,
    "vpn-blocked": `${OPEN_FAILED} Your VPN extension is on, but ChatGPT will not show this chat from that location. Pick another location in it, then retry.`,
    unknown: `${OPEN_FAILED} Make sure Codex is connected, finish any draft or call in its receiver tabs, then retry.`,
  },
};
/** A Dot that was opened (or brought back by the receiver) but sent no fresh report in time. */
const DOT_NO_REPORT_TEXT = "The Dot did not report back from Chrome within 14 seconds. Check that Chrome is online (and your VPN is on, if you use one), then retry.";
export class DesktopCloudReceiver {
  private config: DesktopCloudConfig | null = null;
  private server: Server | null = null;
  private active: Socket | null = null;
  /** Optional commands the connected receiver host said it accepts. An older host names none. */
  private activeFeatures = new Set<string>();
  private sockets = new Set<Socket>();
  private snapshots = new Map<string, { snapshot: CloudSnapshot; observedAt: number }>();
  // Open `chatgpt.com/local/<uuid>` tabs reported by the browser (not in the config allowlist).
  private dynamicSeen = new Map<string, { title: string; seenAt: number }>();
  private activityAt = new Map<string, number>();
  private directorySeen = new Map<string, { title: string; observedAt: number }>();
  private statusSources = new Map<string, CloudActivity>();
  private onSessionsChanged: () => void = () => {};
  setSessionsChangedHandler(handler: () => void): void { this.onSessionsChanged = handler; }
  private activity(threadId: string): CloudActivity {
    let activity = this.statusSources.get(threadId);
    if (!activity) { activity = new CloudActivity(); this.statusSources.set(threadId, activity); }
    return activity;
  }
  private opens = new Map<string, { threadId: string; resolve: (outcome: OpenOutcome) => void; timer: NodeJS.Timeout }>();
  /** Chats the receiver could not open (refused, or never reported back), and when. Each stays marked until its page reports
   * fresh history again, so the Watch shows it red at once on Home and in the chat list instead of after the page goes stale. */
  private openFailedAt = new Map<string, number>();
  private openTasks = new Map<string, Promise<void>>();
  private snapshotWaiters = new Map<string, Set<() => void>>();
  private receipts = new Set<string>();
  private socketInode: number | null = null;
  private closed = false;
  private sends = new Map<string, {threadId:string; checkOnly:boolean; resolve:(value:CloudSendResult)=>void; timer:NodeJS.Timeout}>();
  private feedbacks = new Map<string, { command: CloudFeedback; resolve: (result: CloudFeedbackResult) => void; timer: NodeJS.Timeout }>();
  private onVoice: (event: NativeVoiceEvent) => Promise<void> = async () => {};
  private onVoiceDisconnected: () => Promise<void> = async () => {};
  setVoiceHandlers(event: (value: NativeVoiceEvent) => Promise<void>, disconnected: () => Promise<void>): void {
    this.onVoice = event; this.onVoiceDisconnected = disconnected;
  }
  /** True when the active receiver host announced it accepts inline raster-image attachments. */
  supportsSendImage(): boolean {
    return Boolean(this.active && this.activeFeatures.has(CLOUD_FEATURE_SEND_IMAGE));
  }
  /** True when the active receiver host announced it accepts inline and chunked MP4 video attachments. */
  supportsSendVideo(): boolean {
    return Boolean(this.active && this.activeFeatures.has(CLOUD_FEATURE_SEND_VIDEO));
  }
  configuredDot(threadId: string): { title: string } | null {
    const target = this.config?.targets.find(target => target.threadId === threadId && target.dotNamespace);
    return target ? { title: target.title } : null;
  }
  nativeVoiceTarget(threadId: string): { title: string } | null {
    if (!this.config || this.config.receiveOnly) return null;
    const dot = this.configuredDot(threadId);
    if (dot) return dot;
    // Only configured or freshly observed cloud chats on this paired receiver.
    const cached = this.snapshots.get(threadId);
    const allowed = this.config?.targets.some(target => target.threadId === threadId) ||
      autoCloudChatsEnabled(this.config) && isCloudChatUuid(threadId);
    return allowed && cached && Date.now() - cached.observedAt < CLOUD_MAX_AGE_MS
      ? { title: cached.snapshot.title } : null;
  }
  nativeVoiceAvailable(threadId: string): boolean {
    const cached = this.snapshots.get(threadId);
    return Boolean(this.nativeVoiceTarget(threadId) && this.active && cached?.snapshot.nativeVoice && Date.now() - cached.observedAt < CLOUD_MAX_AGE_MS);
  }
  nativeVoiceReadiness(threadId: string): string {
    if (this.config?.receiveOnly) return "unavailable";
    if (!this.active) return "receiver-disconnected";
    const cached = this.snapshots.get(threadId);
    if (!cached) return "page-unobserved";
    if (Date.now() - cached.observedAt >= CLOUD_MAX_AGE_MS) return "stale-observation";
    return cached.snapshot.nativeVoiceReadiness ?? (cached.snapshot.nativeVoice ? "ready" : "unavailable");
  }
  async refreshNativeVoice(threadId: string): Promise<boolean> {
    const cached = this.snapshots.get(threadId);
    if (this.nativeVoiceAvailable(threadId) && cached && Date.now() - cached.observedAt < 2_000) return true;
    if (!this.active || !this.nativeVoiceTarget(threadId) || this.opens.size >= 8) return false;
    const since = Date.now(), deadline = since + 2_000, requestId = randomUUID();
    const { opened } = await new Promise<OpenOutcome>(resolve => {
      const timer = setTimeout(() => { this.opens.delete(requestId); resolve({ opened: false }); }, 2_000);
      this.opens.set(requestId, { threadId, resolve, timer });
      this.active!.write(`${JSON.stringify({ version: 1, kind: "open-cloud-chat", requestId, threadId, expiresAt: deadline, refreshVoice: true })}\n`);
    });
    if (!opened) return false;
    try { await this.waitForSnapshot(threadId, since, deadline, false, true); } catch { return false; }
    return this.nativeVoiceAvailable(threadId);
  }
  voiceCommand(value: NativeVoiceCommand): void {
    const command = nativeVoiceCommandSchema.parse(value);
    if (!this.active || !this.nativeVoiceTarget(command.threadId)) throw new Error("The native Dot browser is unavailable");
    this.active.write(`${JSON.stringify(command)}\n`);
  }
  /** Options a browser cloud chat reports right now (empty for Dot or before the first snapshot). */
  cloudOptions(threadId:string):{models:string[];efforts:string[]}|null {
    const s=this.snapshots.get(threadId)?.snapshot;
    return s ? {models:s.cloudModels??[], efforts:s.cloudEfforts??[]} : null;
  }
  /** Refuses a real send while something else uses the chat's page (a live Watch call): its sentence, or null. */
  private sendGuard: ((threadId: string) => string | null) | null = null;
  setSendGuard(guard: (threadId: string) => string | null): void { this.sendGuard = guard; }
  async submitText(threadId:string, requestId:string, text:string, checkOnly=false, selection:{model?:string;effortIndex?:number;questionItemId?:string;selection?:CloudSelectionRequest;attachment?:CloudMediaAttachment;mediaData?:Buffer}={}):Promise<CloudSendResult> {
    const target=this.config?.targets.find(t=>t.threadId===threadId);
    let attachment: CloudMediaAttachment | undefined;
    if (selection.attachment !== undefined) {
      if (checkOnly || selection.questionItemId) {
        throw new BrowserSendNotSentError("Media attachments cannot be combined with check-only or question replies. Nothing was sent.");
      }
      const parsedAttachment = cloudMediaAttachmentSchema.safeParse(selection.attachment);
      if (!parsedAttachment.success) {
        throw new BrowserSendNotSentError("The media attachment failed validation. Nothing was sent.");
      }
      attachment = parsedAttachment.data;
      if ("stagedTransferId" in attachment) {
        const raw = selection.mediaData;
        if (
          !raw ||
          raw.byteLength !== attachment.byteLength ||
          Math.ceil(raw.byteLength / MAX_CLOUD_MEDIA_CHUNK_BYTES) !== attachment.chunkCount ||
          attachment.chunkCount > MAX_CLOUD_MEDIA_CHUNKS ||
          !hasCloudMp4Magic(raw) ||
          createHash("sha256").update(raw).digest("hex") !== attachment.sha256
        ) {
          throw new BrowserSendNotSentError("The staged video attachment failed integrity verification. Nothing was sent.");
        }
      }
    }
    if(!checkOnly){ const refusal=this.sendGuard?.(threadId); if(refusal) throw new BrowserSendNotSentError(refusal); }
    let cached=this.snapshots.get(threadId);
    // A Dot that has stopped reporting is brought back first (the receiver reopens it through chatgpt.com/dots/), so a send says
    // why it cannot be reached (the VPN extension is off, a location ChatGPT will not serve it from) instead of asking for the
    // chat to be opened by hand. Nothing is sent before the Dot reports again.
    if(!checkOnly && target?.sendEnabled && this.configuredDot(threadId) && this.active && (!cached || Date.now()-cached.observedAt > CLOUD_MAX_AGE_MS)){
      try { await this.ensureOpen(threadId); }
      catch (error) { if (error instanceof CloudOpenRefusedError) throw new Error(`${error.message} Your Watch draft is kept.`); throw error; }
      cached=this.snapshots.get(threadId);
    }
    let requested: ReturnType<typeof validateCloudSelection> | undefined;
    if (!checkOnly && selection.selection) {
      try { requested = validateCloudSelection(threadId, selection.selection, cached?.snapshot.cloudCapabilities); }
      catch (error) { throw new BrowserSendNotSentError((error as Error).message); }
    } else if (!checkOnly && (selection.model !== undefined || selection.effortIndex !== undefined)) {
      throw new BrowserSendNotSentError("Refresh the Watch picker before requesting model settings. The old index-only selection cannot be verified. Nothing was sent; your draft is kept.");
    }
    if(!checkOnly && cached?.snapshot.browserQueue?.some(entry=>entry.state==="blocked"||entry.state==="uncertain"))
      throw new BrowserSendNotSentError("The desktop queue is paused on an earlier reply. Your new draft is kept and nothing was sent. Review the desktop queue before continuing.");
    const sendEnabled=target ? target.sendEnabled : this.isDynamic(threadId);
    const question=selection.questionItemId;
    const pendingQuestion=question && cached?.snapshot.messages.some(m=>m.questionItemId===question&&!m.answered&&m.questions?.length===1);
    if(!checkOnly&&question&&!pendingQuestion)throw new BrowserSendNotSentError("This question changed or was answered. Refresh the chat before answering.");
    if(!sendEnabled || !this.active || (!checkOnly && !question && !cached?.snapshot.inputReady) || !cached ||
       Date.now()-cached.observedAt > CLOUD_MAX_AGE_MS) throw new Error("Open the connected browser chat with an empty composer before sending. Your Watch draft is kept.");
    if (attachment?.kind === "image" && !this.activeFeatures.has(CLOUD_FEATURE_SEND_IMAGE)) {
      throw new BrowserSendNotSentError("The connected browser extension does not support image attachments yet. Reload or update it before retrying.");
    }
    if (attachment?.kind === "video" && !this.activeFeatures.has(CLOUD_FEATURE_SEND_VIDEO)) {
      throw new BrowserSendNotSentError("The connected browser extension does not support video attachments yet. Reload or update it to 0.3.96 before retrying.");
    }
    if(this.sends.has(requestId) || (!checkOnly && [...this.sends.values()].some(s=>s.threadId===threadId&&!s.checkOnly))) throw new Error("A Watch send is already in progress for this chat.");
    const hasAttachment = attachment !== undefined;
    const isVideo = attachment?.kind === "video";
    const commandTtlMs = isVideo ? 36_000 : hasAttachment ? 28_000 : 15_000;
    const timeoutMs = isVideo ? 40_000 : hasAttachment ? 32_000 : 18_000;
    const expiresAt = Date.now() + commandTtlMs;
    const encodedChunks: string[] = [];
    if (attachment && "stagedTransferId" in attachment && selection.mediaData) {
      const raw = selection.mediaData;
      for (let i = 0; i < attachment.chunkCount; i += 1) {
        const slice = raw.subarray(i * MAX_CLOUD_MEDIA_CHUNK_BYTES, Math.min(raw.byteLength, (i + 1) * MAX_CLOUD_MEDIA_CHUNK_BYTES));
        const encodedChunk = JSON.stringify({
          version: 1,
          kind: "send-media-chunk",
          transferId: attachment.stagedTransferId,
          threadId,
          chunkIndex: i,
          chunkCount: attachment.chunkCount,
          byteLength: slice.byteLength,
          dataBase64: slice.toString("base64"),
          expiresAt,
        });
        if (Buffer.byteLength(encodedChunk, "utf8") > CLOUD_COMMAND_FRAME_BYTES) {
          throw new BrowserSendNotSentError("A video attachment chunk exceeds the command frame limit. Nothing was sent.");
        }
        encodedChunks.push(encodedChunk);
      }
    }
    const encodedCommand = JSON.stringify({
      version:1, kind:"send", requestId, threadId, text, checkOnly, expiresAt,
      ...(question?{questionItemId:question}:{}),
      ...(requested?{model:requested.model,...(requested.effortIndex!==undefined?{effortIndex:requested.effortIndex}:{}),selection:selection.selection}:{}),
      ...(attachment?{attachment}:{}),
    });
    if (Buffer.byteLength(encodedCommand, "utf8") > CLOUD_COMMAND_FRAME_BYTES) {
      throw new BrowserSendNotSentError("The media attachment exceeds the command frame limit. Nothing was sent.");
    }
    const socket=this.active;
    this.log("send_dispatched",{threadId,requestId,checkOnly,hasAttachment,attachmentKind:attachment?.kind??null,dispatchedAt:Date.now()});
    const result=await new Promise<CloudSendResult>(resolve=>{
      const timer=setTimeout(()=>{this.sends.delete(requestId);resolve({requestId,threadId,outcome:"uncertain",message:"Browser send timed out; check the chat before retrying."});},timeoutMs);
      this.sends.set(requestId,{threadId,checkOnly,resolve,timer});
      for (const chunkLine of encodedChunks) {
        socket.write(`${chunkLine}\n`);
      }
      socket.write(`${encodedCommand}\n`);
    });
    let finalResult = result;
    if (!checkOnly && finalResult.outcome === "uncertain" && !finalResult.browserQueue && this.configuredDot(threadId)) {
      const reconciled = await this.reconcileDotUncertainSend(threadId, requestId, text, expiresAt);
      if (reconciled) finalResult = reconciled;
    }
    this.log("send_result",{threadId,requestId,outcome:finalResult.outcome,receivedAt:Date.now()});
    if(finalResult.outcome==="rejected"&&finalResult.notSent===true) throw new BrowserSendNotSentError(finalResult.message);
    if(finalResult.outcome==="uncertain") throw new BrowserSendUncertainError(finalResult);
    if(result.outcome!=="accepted") throw new Error(result.message);
    if (!checkOnly) { this.activityAt.set(threadId, Date.now()); this.onSessionsChanged(); }
    return finalResult;
  }
  private async reconcileDotUncertainSend(threadId: string, requestId: string, text: string, commandExpiresAt: number): Promise<CloudSendResult | null> {
    if (!this.active) return null;
    const deadline = Math.min(commandExpiresAt, Date.now() + (this.timing?.dotReconcileMs ?? 8_000));
    while (this.active && !this.closed && Date.now() < deadline) {
      const since = Date.now();
      try {
        await this.waitForSnapshot(threadId, since, Math.min(deadline, since + (this.timing?.dotReconcilePollMs ?? 2_500)), false);
      } catch {
        if (!this.active || this.closed) return null;
      }
      if (!this.active || this.closed) return null;
      try {
        const check = await this.submitText(threadId, requestId, text, true);
        if (check.outcome === "accepted") return check;
      } catch (err) {
        if (err instanceof BrowserSendNotSentError) {
          return { requestId, threadId, outcome: "rejected", notSent: true, message: err.message };
        }
      }
    }
    return null;
  }
  async submitFeedback(threadId: string, requestId: string, turnId: string, itemId: string,
    rating: "liked" | "disliked", nativeMessage?: Pick<ChatSnapshot["messages"][number], "id" | "turnId" | "text" | "role" | "phase">): Promise<void> {
    const target = this.config?.targets.find(value => value.threadId === threadId);
    const cached = this.snapshots.get(threadId);
    if (target?.dotNamespace) throw new Error("This Dot does not expose confirmed response feedback. No feedback was sent.");
    if (!this.active || !(target ? target.sendEnabled : this.isDynamic(threadId)) || !cached ||
        cached.snapshot.historyLoading || Date.now() - cached.observedAt >= CLOUD_MAX_AGE_MS)
      throw new Error("Refresh this connected browser chat before rating its response. No feedback was sent.");
    const browserItemId = `browser:${turnId}`;
    const message = cached.snapshot.messages.find(value => value.id === browserItemId && value.turnId === turnId &&
      value.role === "assistant" && value.phase === "final_answer" && !value.questions?.length);
    // Legacy native-history routes carry native item IDs. Map only when their
    // exact final response agrees with the current browser's same-turn reply.
    if (!message || (itemId !== browserItemId && !(nativeMessage?.id === itemId && nativeMessage.turnId === turnId &&
        nativeMessage.role === "assistant" && nativeMessage.phase === "final_answer" && nativeMessage.text === message.text)))
      throw new Error("This exact response is no longer in the connected browser history. Refresh the chat before rating it.");
    if (this.feedbacks.size >= 8 || this.feedbacks.has(requestId) || [...this.feedbacks.values()].some(value => value.command.threadId === threadId))
      throw new Error("Feedback is already being checked. Wait for its acknowledgement before rating again.");
    const command: CloudFeedback = { version: 1, kind: "feedback", requestId, threadId, turnId, itemId, browserItemId, rating, expiresAt: Date.now() + 12_000 };
    const result = await new Promise<CloudFeedbackResult>(resolve => {
      const timer = setTimeout(() => { this.feedbacks.delete(requestId); resolve({ requestId, threadId, turnId, itemId, rating,
        outcome: "uncertain", message: "Feedback acknowledgement timed out. Its delivery is unconfirmed; no automatic retry was sent." }); }, 13_000);
      this.feedbacks.set(requestId, { command, resolve, timer });
      this.active!.write(`${JSON.stringify(command)}\n`);
    });
    if (result.outcome !== "accepted") throw new Error(result.message);
    console.info(JSON.stringify({ level: "info", message: "feedback.upstream.accepted", at: Date.now(),
      route: "cloud", requestId, threadId, turnId, itemId, rating,
      kind: result.upstream!.kind, httpStatus: result.upstream!.httpStatus }));
  }
  private interruptFeedback(): void {
    for (const pending of this.feedbacks.values()) {
      clearTimeout(pending.timer);
      const { requestId, threadId, turnId, itemId, rating } = pending.command;
      pending.resolve({ requestId, threadId, turnId, itemId, rating, outcome: "uncertain",
        message: "The browser disconnected before feedback was confirmed. No automatic retry was sent." });
    }
    this.feedbacks.clear();
  }
  constructor(private readonly pairing: Pick<BridgeConfig, "pairId" | "bridgePublicKey" | "watchPublicKey">,
    private readonly onTerminal: (event: CloudTerminal) => Promise<void>,
    private readonly onSnapshot: (threadId: string) => void,
    private readonly path = desktopCloudConfigPath(), private readonly log: CloudLog = logDesktopCloud,
    private readonly timing?: { openTimeoutMs?: number; dotReconcileMs?: number; dotReconcilePollMs?: number }) {}
  async start(): Promise<void> {
    this.config = await readDesktopCloudConfig(this.path);
    if (!this.config?.enabled) { this.config = null; return; }
    if (this.config.pairBinding !== desktopCloudPairBinding(this.pairing)) {
      this.log("pairing_mismatch"); return; // Retain receive-only ownership; never fall back to a sender.
    }
    const raw = await readPrivateJson(`${this.path}.receipts`);
    if (raw !== null) {
      const stored = receiptsSchema.parse(raw);
      if (stored.pairBinding === this.config.pairBinding) this.receipts = new Set(stored.eventIds);
    }
    const socketPath = desktopCloudSocketPath(this.path);
    if (Buffer.byteLength(socketPath) > 103) throw new Error("Cloud socket path is too long");
    await removeStaleSocket(socketPath);
    const server = createServer((socket) => this.accept(socket)); this.server = server;
    await new Promise<void>((resolve, reject) => {
      server.once("error", reject); server.listen(socketPath, () => { server.off("error", reject); resolve(); });
    });
    server.on("error", () => { this.log("listener_error"); });
    await chmod(socketPath, 0o600);
    this.socketInode = (await lstat(socketPath)).ino;
    this.log("listening", { targets: this.config.targets.length });
  }
  /** A dynamic (non-config) cloud chat seen within DYNAMIC_CLOUD_OWN_MS while auto chats are enabled. */
  private isDynamic(threadId: unknown): boolean {
    if (typeof threadId !== "string" || !autoCloudChatsEnabled(this.config) || this.config?.targets.some((t) => t.threadId === threadId)) return false;
    const seen = this.dynamicSeen.get(threadId);
    return seen !== undefined && Date.now() - seen.seenAt <= DYNAMIC_CLOUD_OWN_MS;
  }
  private noteDynamic(threadId: string, title: string | null): void {
    const previous = this.dynamicSeen.get(threadId);
    this.dynamicSeen.delete(threadId);
    this.dynamicSeen.set(threadId, { title: title?.trim() || previous?.title || DEFAULT_CLOUD_CHAT_TITLE, seenAt: Date.now() });
    // Listing a remembered chat does not confer fresh send/voice authority.
    // Keep bounded metadata when a tab closes; activity is never its last heartbeat.
    while (this.dynamicSeen.size > 256) {
      const oldest = this.dynamicSeen.keys().next().value!;
      this.dynamicSeen.delete(oldest); this.activityAt.delete(oldest); this.snapshots.delete(oldest); this.directorySeen.delete(oldest); this.statusSources.delete(oldest);
    }
  }
  owns(threadId: unknown): boolean {
    return (this.config?.targets.some((target) => target.threadId === threadId) ?? false) ||
      (typeof threadId === "string" && autoCloudChatsEnabled(this.config) && this.dynamicSeen.has(threadId));
  }
  /** Explicit Watch selection may open a freshly discovered cloud page. This
   * never starts a turn, requests voice, or grants input/approval authority. */
  ensureOpen(threadId: string, refreshPicker = false): Promise<void> {
    const key = `${threadId}:${refreshPicker}`;
    const pending = this.openTasks.get(key);
    if (pending) return pending;
    const startedAt = Date.now();
    const task = this.ensureOpenNow(threadId, refreshPicker).then(() => {
      if (this.openFailedAt.delete(threadId)) this.onSessionsChanged();
    }, (error: unknown) => {
      // A page that reported fresh history after this attempt began is open, whatever this late attempt says.
      const cached = this.snapshots.get(threadId), recovered = cached && cached.observedAt >= startedAt && !cached.snapshot.historyLoading;
      if (error instanceof CloudOpenRefusedError && !recovered) { this.openFailedAt.set(threadId, Date.now()); this.onSessionsChanged(); }
      throw error;
    }).finally(() => {
      if (this.openTasks.get(key) === task) this.openTasks.delete(key);
    });
    this.openTasks.set(key, task);
    return task;
  }
  private async ensureOpenNow(threadId: string, refreshPicker: boolean): Promise<void> {
    const refreshAfter = Date.now();
    const deadline = refreshAfter + (this.timing?.openTimeoutMs ?? 14_000);
    const dot = this.config?.targets.find(target => target.threadId === threadId && target.dotNamespace);
    if (!isCloudChatUuid(threadId) && !dot) return;
    const entry = this.directorySeen.get(threadId), cached = this.snapshots.get(threadId);
    const freshPage=cached && !cached.snapshot.historyLoading && Date.now()-cached.observedAt<CLOUD_MAX_AGE_MS;
    if (!dot && !entry && !freshPage) return;
    if (!this.active || (!dot && !freshPage && (!autoCloudChatsEnabled(this.config) || !entry || Date.now() - entry.observedAt >= CLOUD_MAX_AGE_MS)))
      throw new Error("Cloud chat discovery is unavailable. Keep the connected ChatGPT page open and retry.");
    if (this.opens.size >= 8) throw new Error("Other chats are connecting. Try this chat again in a moment.");
    const requestId = randomUUID();
    // A Dot may first be brought back (reloaded or reopened) and watched for a redirect: give its receiver a little longer.
    const answerWithin = dot ? 9_000 : 5_000;
    const outcome = await new Promise<OpenOutcome>(resolve => {
      const timer = setTimeout(() => { this.opens.delete(requestId); resolve({ opened: false }); }, answerWithin + 1_000);
      this.opens.set(requestId, { threadId, resolve, timer });
      this.active!.write(`${JSON.stringify({ version: 1, kind: "open-cloud-chat", requestId, threadId, expiresAt: Date.now() + answerWithin,
        ...(refreshPicker ? { refreshPicker: true, ...(!dot ? { pickerExpiresAt: deadline - 1_000 } : {}) } : {}) })}\n`);
    });
    if (!outcome.opened) throw new CloudOpenRefusedError(OPEN_FAILURE_TEXT[dot ? "dot" : "cloud"][outcome.reason ?? "unknown"]);
    await this.waitForSnapshot(threadId, refreshAfter, deadline, refreshPicker && !dot);
  }
  /** Identity of the page last seen showing this chat. It changes when that page reloads. */
  pageSource(threadId: string): string | null {
    return this.snapshots.get(threadId)?.snapshot.statusSourceId ?? null;
  }
  /** Ask the page showing this chat to reload so its picker shows settings that a native send changed. The page reloads only
   * when nobody is using it. This never sends, selects or navigates, and `true` means the request was relayed, not that
   * the page reloaded: a new `pageSource` is the evidence of that. A host that did not announce the command is never sent it. */
  async resyncSettings(threadId: string): Promise<boolean> {
    const cached = this.snapshots.get(threadId);
    if (!isCloudChatUuid(threadId) || !this.active || !this.activeFeatures.has(CLOUD_FEATURE_RESYNC_SETTINGS) || this.opens.size >= 8 ||
        !cached || Date.now() - cached.observedAt >= CLOUD_MAX_AGE_MS) return false;
    const requestId = randomUUID();
    const outcome = await new Promise<OpenOutcome>(resolve => {
      const timer = setTimeout(() => { this.opens.delete(requestId); resolve({ opened: false }); }, 6_000);
      this.opens.set(requestId, { threadId, resolve, timer });
      this.active!.write(`${JSON.stringify({ version: 1, kind: "open-cloud-chat", requestId, threadId, expiresAt: Date.now() + 5_000,
        resyncSettings: true })}\n`);
    });
    return outcome.opened;
  }
  private waitForSnapshot(threadId: string, since: number, deadline: number, picker: boolean, voice = false): Promise<void> {
    return new Promise((resolve, reject) => {
      let timer: NodeJS.Timeout;
      const finish = (error?: Error) => {
        clearTimeout(timer);
        const waiters = this.snapshotWaiters.get(threadId);
        waiters?.delete(check);
        if (!waiters?.size) this.snapshotWaiters.delete(threadId);
        if (error) reject(error); else resolve();
      };
      const check = () => {
        if (this.closed || !this.active) { finish(new Error("The browser disconnected while opening this chat. Reconnect Codex and retry.")); return; }
        const cached = this.snapshots.get(threadId);
        if (cached && cached.observedAt >= since && (voice ? cached.snapshot.nativeVoice === true : !cached.snapshot.historyLoading) &&
            (!picker || pickerReady(cached.snapshot, since))) finish();
      };
      let waiters = this.snapshotWaiters.get(threadId);
      if (!waiters) { waiters = new Set(); this.snapshotWaiters.set(threadId, waiters); }
      waiters.add(check);
      // A Dot the receiver just brought back (reloaded or reopened) is waited for here too, so its sentence is the bridge's own.
      const late = () => picker ? new Error("The browser has not confirmed a fresh picker. Your draft and requested settings are kept.")
        : this.configuredDot(threadId) ? new CloudOpenRefusedError(DOT_NO_REPORT_TEXT)
        : new Error("Codex opened, but its current history did not arrive within 14 seconds. Check the browser connection and retry.");
      timer = setTimeout(() => finish(late()), Math.max(1, deadline - Date.now()));
      check();
    });
  }
  private currentStatus(threadId: string): SessionView["status"] {
    if (!this.active) return "notLoaded";
    return this.statusSources.get(threadId)?.status(Date.now()) ?? "notLoaded";
  }
  sessions(): SessionView[] {
    const now = Date.now();
    const fresh = (threadId: string) => { const cached = this.snapshots.get(threadId); return cached !== undefined && now - cached.observedAt < CLOUD_MAX_AGE_MS; };
    const targets = (this.config?.targets ?? []).map((target) => {
      const cached = this.snapshots.get(target.threadId);
      const ready = Boolean(target.sendEnabled && this.active && cached?.snapshot.inputReady && now-cached.observedAt<CLOUD_MAX_AGE_MS);
      return { id: target.threadId, title: target.title, updatedAt: this.activityAt.get(target.threadId) ?? 0,
        status: this.openFailedAt.has(target.threadId) ? "error" as const
          : target.dotNamespace ? this.active && cached && fresh(target.threadId) ? cached.snapshot.status : "notLoaded" : this.currentStatus(target.threadId),
        ...(this.active && cached && fresh(target.threadId) && cached.snapshot.compacting && cached.snapshot.status === "active" ? { compacting: true } : {}),
        source: target.dotNamespace ? "dot" as const : "cloud" as const,
        ...(target.dotNamespace ? { voiceReady: this.nativeVoiceAvailable(target.threadId) } : cloudFields(cached?.snapshot)),
        ownedByWear: false, canAcceptDirectInput: ready, watchReady: ready, ...(this.openFailedAt.has(target.threadId) ? { openFailed: true as const } : {}) };
    });
    const dynamic: SessionView[] = !autoCloudChatsEnabled(this.config) ? [] : [...this.dynamicSeen.entries()]
      .map(([id, seen]) => {
        const cached = this.snapshots.get(id), live = Boolean(this.active && cached && fresh(id));
        const ready = Boolean(live && cached?.snapshot.inputReady && this.isDynamic(id));
        return { id, title: this.directorySeen.get(id)?.title || cached?.snapshot.title.trim() || seen.title, updatedAt: this.activityAt.get(id) ?? 0,
          status: this.openFailedAt.has(id) ? "error" as const : this.currentStatus(id),
          ...(live && cached?.snapshot.compacting && cached.snapshot.status === "active" ? { compacting: true } : {}),
          source: "cloud" as const, ...cloudFields(cached?.snapshot), ownedByWear: false, canAcceptDirectInput: ready, watchReady: ready,
          ...(this.openFailedAt.has(id) ? { openFailed: true as const } : {}) };
      });
    return [...targets, ...dynamic];
  }
  /** Fresh same-document compact-button label, kept private to voice admission. */
  voiceButtonSelection(threadId: string): {model:string;effort:string;sourceId:string;observedAt:number}|null {
    const cached=this.snapshots.get(threadId), value=cached?.snapshot, now=Date.now();
    if (!this.active || !cached || !value || value.status==="notLoaded" || !value.statusSourceId ||
        !value.cloudModel || !value.voiceButtonEffort || cached.observedAt>now+5_000 || now-cached.observedAt>=10_000)
      return null;
    return {model:value.cloudModel, effort:value.voiceButtonEffort, sourceId:value.statusSourceId, observedAt:cached.observedAt};
  }
  snapshot(threadId: string): ChatSnapshot {
    const target = this.config?.targets.find((entry) => entry.threadId === threadId);
    const dynamic = target ? undefined : this.dynamicSeen.get(threadId);
    if (!target && !(dynamic && autoCloudChatsEnabled(this.config))) throw new Error("Cloud chat is not in the receive-only allowlist");
    const title = target?.title ?? dynamic?.title ?? DEFAULT_CLOUD_CHAT_TITLE;
    const cached = this.snapshots.get(threadId)?.snapshot;
    const snapshot = cached ?? { threadId, title, status: "notLoaded" as const, historyLoading:true, messages: [] };
    const { cloudModel: _m, cloudModels: _ms, cloudEffort: _e, cloudEfforts: _es, cloudCapabilities: _c, statusSourceId: _s, voiceButtonEffort: _v, ...rest } = snapshot;
    const fresh = Date.now() - (this.snapshots.get(threadId)?.observedAt ?? 0) < CLOUD_MAX_AGE_MS;
    return { ...rest, compacting: Boolean(this.active && fresh && snapshot.status === "active" && snapshot.compacting), ...(target?.dotNamespace ? {} : cloudFields(snapshot)), status: this.active && fresh
      ? target?.dotNamespace ? snapshot.status : snapshot.historyLoading ? "notLoaded" : this.currentStatus(threadId) : "notLoaded",
      paragraphs: snapshot.messages.filter((message) => message.role === "assistant")
        .map(({ id, text, phase }) => ({ id, text, phase })) };
  }
  async close(): Promise<void> {
    this.closed = true;
    for (const waiters of this.snapshotWaiters.values()) for (const check of [...waiters]) check();
    for (const socket of this.sockets) socket.destroy();
    if (this.server) await new Promise<void>((resolve) => this.server!.close(() => resolve()));
    const socketPath = desktopCloudSocketPath(this.path), stat = await lstat(socketPath).catch(() => null);
    if (this.socketInode !== null && stat?.ino === this.socketInode && stat.isSocket()) await unlink(socketPath);
  }
  private accept(socket: Socket): void {
    if (this.closed || this.sockets.size >= 4) { socket.destroy(); return; }
    this.sockets.add(socket);
    let input = "", streamId: string | null = null, queued = 0, chain = Promise.resolve();
    let normal = Promise.resolve(), voice = Promise.resolve();
    const reject = () => { this.log("frame_rejected"); socket.destroy(); };
    socket.setEncoding("utf8");
    const handshakeTimeout = setTimeout(() => { if (!streamId) socket.destroy(); }, 2_000);
    handshakeTimeout.unref();
    socket.on("error", () => {});
    socket.on("close", () => {
      clearTimeout(handshakeTimeout); this.sockets.delete(socket);
      if (this.active === socket) { this.active = null; this.log("disconnected");
        this.onSessionsChanged();
        void this.onVoiceDisconnected().catch(() => this.log("voice_cleanup_failed"));
        for(const [requestId,pending] of this.sends){clearTimeout(pending.timer);pending.resolve({requestId,threadId:pending.threadId,outcome:"uncertain",message:"Browser socket closed after dispatch; check the chat before retrying."});}
        this.sends.clear(); this.interruptFeedback(); }
      if (!this.active) { for (const pending of this.opens.values()) { clearTimeout(pending.timer); pending.resolve({ opened: false }); } this.opens.clear(); }
    });
    socket.on("data", (chunk: string) => {
      input += chunk;
      if (Buffer.byteLength(input) > CLOUD_FRAME_BYTES) { socket.destroy(); return; }
      let newline;
      while ((newline = input.indexOf("\n")) >= 0) {
        const line = input.slice(0, newline); input = input.slice(newline + 1);
        if (++queued > 16) { socket.destroy(); return; }
        let finished = false;
        const finish = () => { if (!finished) { finished = true; queued--; } };
        chain = chain.then(() => {
          if (socket.destroyed || this.closed) { finish(); return; }
          const value: unknown = JSON.parse(line);
          if (!streamId) {
            const hello = cloudHelloSchema.parse(value);
            if (this.active || !this.config || !sameSecret(hello.capability, this.config.capability) ||
                !sameSecret(hello.pairBinding, this.config.pairBinding)) throw new Error("Unauthorized cloud sender");
            this.active = socket; this.activeFeatures = new Set(hello.features); streamId = hello.streamId; this.snapshots.clear(); this.statusSources.clear();
            clearTimeout(handshakeTimeout); this.log("authenticated"); finish(); return;
          }
          const frame = cloudFrameSchema.parse(value);
          if (frame.streamId !== streamId || this.active !== socket) throw new Error("Retired cloud stream");
          const receive = async () => {
            if (socket.destroyed || this.closed || this.active !== socket) return;
            await this.receive(frame);
            if (!socket.destroyed) socket.write(`${JSON.stringify({ version: 1, kind: "ack", id: frame.id })}\n`);
          };
          // Authentication and frame admission stay ordered and bounded. Voice
          // events preserve their own order without awaiting slow alert I/O.
          const task = frame.kind === "native-voice-event" ? voice = voice.then(receive) : normal = normal.then(receive);
          void task.catch(reject).finally(finish);
        }).catch(() => { finish(); reject(); });
      }
    });
  }
  private async receive(frame: CloudFrame): Promise<void> {
    if (frame.kind === "native-voice-event") {
      if (!this.nativeVoiceTarget(frame.event.threadId)) throw new Error("Native voice target is not configured");
      await this.onVoice(frame.event); return;
    }
    if (frame.kind === "reset") {
      this.interruptFeedback();
      this.snapshots.clear(); this.dynamicSeen.clear(); this.activityAt.clear(); this.directorySeen.clear(); this.statusSources.clear();
      for (const pending of this.opens.values()) { clearTimeout(pending.timer); pending.resolve({ opened: false }); } this.opens.clear();
      this.onSessionsChanged();
      return;
    }
    if (frame.kind === "open-result") {
      const pending = this.opens.get(frame.result.requestId);
      if (pending?.threadId === frame.result.threadId) {
        clearTimeout(pending.timer); this.opens.delete(frame.result.requestId);
        pending.resolve({ opened: frame.result.opened, ...(frame.result.reason ? { reason: frame.result.reason } : {}) });
      }
      return;
    }
    if (frame.kind === "directory") {
      if (!autoCloudChatsEnabled(this.config) || frame.observedAt > Date.now() + 5_000 || Date.now() - frame.observedAt >= CLOUD_MAX_AGE_MS) return;
      for (const entry of frame.entries) {
        const configured = this.config?.targets.some(target => target.threadId === entry.threadId);
        const previous = this.directorySeen.get(entry.threadId);
        if (!configured) this.noteDynamic(entry.threadId, entry.title);
        if (!previous || previous.observedAt <= frame.observedAt) {
          this.directorySeen.delete(entry.threadId);
          this.directorySeen.set(entry.threadId, { title: entry.title, observedAt: frame.observedAt });
        }
        const changed = this.activity(entry.threadId).observe(`sidebar:${frame.sourceId}`, "directory", entry.working ? "active" : "idle", frame.observedAt);
        if (entry.working && this.currentStatus(entry.threadId) === "active" && (changed || !previous))
          this.activityAt.set(entry.threadId, Math.max(this.activityAt.get(entry.threadId) ?? 0, Math.min(frame.observedAt, Date.now())));
      }
      while (this.directorySeen.size > 256) this.directorySeen.delete(this.directorySeen.keys().next().value!);
      this.onSessionsChanged();
      return;
    }
    if (frame.kind === "feedback-result") {
      const result = frame.result, pending = this.feedbacks.get(result.requestId), command = pending?.command;
      if (pending && command && result.threadId === command.threadId && result.turnId === command.turnId &&
          result.itemId === command.itemId && result.rating === command.rating) {
        clearTimeout(pending.timer); this.feedbacks.delete(result.requestId); pending.resolve(result);
      }
      return;
    }
    if(frame.kind==="send-result") {
      const pending=this.sends.get(frame.result.requestId);
      if(pending && pending.threadId===frame.result.threadId){clearTimeout(pending.timer);this.sends.delete(frame.result.requestId);pending.resolve(frame.result);}
      return;
    }
    const threadId = frame.kind === "snapshot" ? frame.snapshot.threadId : frame.event.threadId;
    const configured = this.config?.targets.some((target) => target.threadId === threadId) ?? false;
    if (!configured && !(autoCloudChatsEnabled(this.config) && isCloudChatUuid(threadId))) throw new Error("Thread not allowlisted");
    const observedAt = frame.kind === "snapshot" ? frame.observedAt : frame.event.observedAt;
    if (observedAt > Date.now() + 5_000 || Date.now() - observedAt > CLOUD_MAX_AGE_MS) {
      this.log("stale_frame", { threadId }); return;
    }
    if (frame.kind === "snapshot") {
      const previous = this.snapshots.get(threadId);
      // Different documents may be delivered out of observation order. Admit
      // their status independently; only the history/capability cache is global.
      this.activity(threadId).observe(`page:${frame.snapshot.statusSourceId ?? "legacy"}`, "page",
        frame.snapshot.historyLoading ? "notLoaded" : frame.snapshot.status, observedAt, frame.snapshot.activeTurnId);
      if (!previous || observedAt >= previous.observedAt) {
        // Snapshot changes can be delayed history hydration, even during a turn.
        // Only confirmed sends/completion events establish activity here.
        this.snapshots.set(threadId, { snapshot: frame.snapshot, observedAt });
        const failedAt = this.openFailedAt.get(threadId);
        if (failedAt !== undefined && !frame.snapshot.historyLoading && observedAt >= failedAt) this.openFailedAt.delete(threadId);
        if (!configured) this.noteDynamic(threadId, frame.snapshot.title);
        // Ack cache admission immediately. Relay delivery of a quiet snapshot
        // must not hold an urgent terminal alert behind a slow network request.
        for (const check of [...(this.snapshotWaiters.get(threadId) ?? [])]) check();
        this.onSnapshot(threadId);
      }
      this.onSessionsChanged();
      return;
    }
    const event = frame.event;
    if (!configured) this.noteDynamic(threadId, event.title);
    if (event.eventId !== cloudEventId(threadId, event.turnId, event.kind) || frame.id !== event.eventId) throw new Error("Invalid terminal identity");
    // Browser observers emit completion only after establishing a history baseline;
    // retain that event's time, never the time a retry or snapshot arrived.
    const completedAt = event.nativeCompletedAt ?? (event.source === "browser-ui" ? event.occurredAt : 0);
    if (completedAt > 0 && completedAt <= observedAt) {
      this.activityAt.set(threadId, Math.max(this.activityAt.get(threadId) ?? 0, completedAt));
      this.activity(threadId).observe("terminal", "terminal", event.kind === "terminal.failed" ? "error" : "idle", completedAt, event.turnId);
      this.onSessionsChanged();
    }
    if (!this.receipts.has(event.eventId)) {
      const receivedAt = Date.now();
      try { await this.onTerminal(event); }
      catch { this.log("delivery_failed", { eventId: event.eventId }); throw new Error("Cloud relay delivery failed; retry with the same event id"); }
      this.receipts.add(event.eventId);
      if (this.receipts.size > 1024) this.receipts.delete(this.receipts.values().next().value!);
      this.log("terminal_relayed", { eventId: event.eventId, threadId, turnId: event.turnId,
        nativeCompletedAt: event.nativeCompletedAt, desktopObservedAt: event.observedAt, source: event.source,
        bridgeReceivedAt: receivedAt, relayAcceptedAt: Date.now(), desktopToRelayMs: Date.now() - event.observedAt });
    } else this.log("terminal_duplicate", { eventId: event.eventId });
    // A lost local ack may retry, but eventId deduplicates on both bridge and
    // Watch. Receipt storage contains no message text or account credentials.
    await writePrivateJson(`${this.path}.receipts`, { version: 1, pairBinding: this.config!.pairBinding, eventIds: [...this.receipts] });
  }
}
