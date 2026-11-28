import { z } from "zod";
import { uniqueCloudModel } from "./cloud-model-identity.js";
import { CloudVoiceRpcRejected, type CloudVoiceRpcFactory } from "./cloud-realtime-voice.js";
import type { TurnReceipts } from "./turn-receipts.js";
import type { CloudVoiceActions, CloudActionConnection } from "./cloud-voice-actions.js";

type VoiceSettings = { model: string; effort: string; revalidate: () => Promise<void> };

type Request = { requestId: string; threadId: string; text: string; fastMode?: boolean; selection?: { model: string; effort: string } };
const accepted = z.object({ version: z.literal(1), kind: z.literal("turn.accepted"),
  requestId: z.string(), threadId: z.string(), state: z.literal("running"),
  nativeTurnId: z.string(), selectionApplied: z.literal(false), message: z.string() }).strict();
type Accepted = z.infer<typeof accepted>;
export class NativeCloudTextUncertain extends Error {
  constructor() { super("Codex has not confirmed this reply yet. Your message is preserved; Check status will not send another copy. You can write a different reply."); }
}
export class NativeCloudTextNotSent extends Error {}
/** Service tier ids that mean Fast: a send asks for `priority`, and a resumed chat reports `fast`. */
const FAST_TIERS = ["priority", "fast"];
/** JSON-RPC: the request was not valid and was not carried out. */
const INVALID_PARAMS = -32602;

const runRevalidate = async (fn: () => Promise<void>): Promise<void> => {
  try {
    await fn();
  } catch (error) {
    if (error instanceof NativeCloudTextNotSent || error instanceof NativeCloudTextUncertain) throw error;
    const message = error instanceof Error ? error.message : String(error);
    throw new NativeCloudTextNotSent(/nothing was sent/i.test(message) ? message : `${message} Nothing was sent; your draft is kept.`);
  }
};

/** Separate durable admission for native sends; old browser receipts never become native sends. */
export class NativeCloudText {
  constructor(private readonly factory: CloudVoiceRpcFactory, private readonly receipts: TurnReceipts,
    private readonly actions?: CloudVoiceActions) {}

  async check(request: Request): Promise<Accepted | null> {
    const prior = await this.receipts.get(request.requestId, request);
    if (!prior) return null;
    if (!prior.response) throw new NativeCloudTextUncertain();
    const result = accepted.parse(prior.response);
    if (result.requestId !== request.requestId || result.threadId !== request.threadId) throw new NativeCloudTextUncertain();
    return result;
  }

  async submit(request: Request, expectedNative?: {model:string;effort:string}, revalidate?: () => Promise<void>): Promise<Accepted> {
    return this.admit(request, true, revalidate, expectedNative);
  }
  /** Compare current browser labels to the account catalog and native thread without changing either. */
  async matchingSettings(threadId: string, displayModel?: string, displayEffort?: string): Promise<{model:string;effort:string}|null> {
    if (!displayModel || !displayEffort) return null;
    const effort = displayEffort.trim().toLowerCase();
    if (!["low", "medium", "high", "xhigh", "max", "ultra"].includes(effort)) return null;
    let rpc: Awaited<ReturnType<CloudVoiceRpcFactory>> | undefined;
    try {
      rpc = await this.factory(() => {}, () => {});
      const [rawThread, rawCatalog] = await Promise.all([
        rpc.request("thread/read", {threadId, includeTurns:false}), rpc.request("model/list", {limit:100, includeHidden:false})]);
      const thread = z.object({thread:z.object({id:z.literal(threadId),model:z.string(),reasoningEffort:z.string()})}).parse(rawThread).thread;
      const catalog = z.object({data:z.array(z.object({displayName:z.string(),model:z.string(),supportedReasoningEfforts:z.array(z.object({reasoningEffort:z.string()}))})),nextCursor:z.string().nullable().optional()}).parse(rawCatalog);
      const match = uniqueCloudModel(catalog.data, displayModel);
      if (catalog.nextCursor || !match || match.model !== thread.model || thread.reasoningEffort !== effort ||
          !match.supportedReasoningEfforts.some(e=>e.reasoningEffort===effort)) return null;
      return {model:thread.model,effort};
    } catch { return null; } finally { rpc?.close(); }
  }
  /** `onSettingsChanged` runs once Codex accepted a turn whose model, effort or speed differs from what the chat used before. */
  async submitSelected(request: Request & { selection: { model: string; effort: string } }, revalidate?: () => Promise<void>,
    onSettingsChanged?: () => void): Promise<Accepted> {
    return this.admit(request, true, revalidate, undefined, undefined, false, onSettingsChanged);
  }
  async submitVoice(request: Request, observed?: VoiceSettings): Promise<Accepted> {
    return this.admit(request, true, undefined, undefined, observed, true);
  }
  private async admit(request: Request, interactive: boolean, revalidate?: () => Promise<void>, expectedNative?: {model:string;effort:string}, voiceSettings?: VoiceSettings, voice = false, onSettingsChanged?: () => void): Promise<Accepted> {
    const prior = await this.check(request);
    if (prior) return prior;
    // This path accepts only ordinary cloud IDs and unchanged native settings.
    // The caller retains the browser path for explicit Watch picker requests.
    z.object({ requestId: z.string().uuid(), threadId: z.string().uuid(), text: z.string().min(1).max(4000), fastMode: z.boolean().optional(), selection: z.object({ model: z.string().min(1).max(128), effort: z.string().min(1).max(64) }).strict().optional() }).strict().parse(request);
    let rpc: Awaited<ReturnType<CloudVoiceRpcFactory>> | undefined;
    let connection: CloudActionConnection | undefined, retained = false;
    let admitted = false;
    let preparationStage = "connect";
    try {
      connection = interactive ? await this.actions?.connect(request.threadId) : undefined;
      rpc = connection?.rpc ?? await this.factory(() => {}, () => {});
      preparationStage = "thread_read";
      const thread = z.object({ thread: z.object({ id: z.literal(request.threadId),
        model: z.string().min(1).nullable().optional(),
        reasoningEffort: z.string().min(1).nullable().optional() }) }).parse(await rpc.request("thread/read", { threadId: request.threadId, includeTurns: false })).thread;
      preparationStage = "thread_resume";
      const resumed = z.object({ thread: z.object({ id: z.literal(request.threadId) }),
        model: z.string().min(1).nullable().optional(), serviceTier: z.string().nullable().optional(),
        reasoningEffort: z.string().min(1).nullable().optional() }).parse(await rpc.request("thread/resume", { threadId: request.threadId, excludeTurns: true }));
      preparationStage = "settings_check";
      if (expectedNative && (!thread.model || !thread.reasoningEffort || thread.model !== expectedNative.model || thread.reasoningEffort !== expectedNative.effort))
        throw new NativeCloudTextNotSent("Codex reports conflicting settings for this chat. Nothing was sent; your draft is kept.");
      if (!request.selection) {
        if (!thread.model || !thread.reasoningEffort || !resumed.model || !resumed.reasoningEffort)
          throw new NativeCloudTextNotSent("Codex reports conflicting settings for this chat. Nothing was sent; your draft is kept.");
        const defaultsDisagree = thread.model !== resumed.model || thread.reasoningEffort !== resumed.reasoningEffort;
        if (defaultsDisagree) {
          if (!voiceSettings) {
            console.info(JSON.stringify({ message: "cloud.voice.selection_check", requestId: request.requestId, outcome: "observation_unavailable" }));
            throw new NativeCloudTextNotSent("Codex reports conflicting settings for this chat. Nothing was sent; your draft is kept.");
          }
          preparationStage = "model_catalog";
          const catalog = z.object({ data: z.array(z.object({ displayName: z.string(), model: z.string(),
            supportedReasoningEfforts: z.array(z.object({ reasoningEffort: z.string() })) })), nextCursor: z.string().nullable().optional() })
            .parse(await rpc.request("model/list", { limit: 100, includeHidden: false }));
          const match = uniqueCloudModel(catalog.data, voiceSettings.model);
          if (catalog.nextCursor || !match || match.model !== resumed.model || voiceSettings.effort !== resumed.reasoningEffort ||
              !match.supportedReasoningEfforts.some(e => e.reasoningEffort === voiceSettings.effort)) {
            console.info(JSON.stringify({ message: "cloud.voice.selection_check", requestId: request.requestId, outcome: "selection_mismatch" }));
            throw new NativeCloudTextNotSent("Codex reports conflicting settings for this chat. Nothing was sent; your draft is kept.");
          }
          preparationStage = "selection_revalidate";
          await runRevalidate(voiceSettings.revalidate);
          console.info(JSON.stringify({ message: "cloud.voice.selection_check", requestId: request.requestId, outcome: "verified" }));
        }
      }
      if (request.fastMode !== undefined && !request.selection)
        throw new NativeCloudTextNotSent("Choose this chat's model and reasoning before changing speed. Nothing was sent.");
      let selected: { model: string; effort: string } | undefined;
      if (request.selection) {
        const catalog = z.object({ data: z.array(z.object({ displayName: z.string(), model: z.string(),
          serviceTiers: z.array(z.object({id: z.string()})).optional(),
          supportedReasoningEfforts: z.array(z.object({ reasoningEffort: z.string() })) })), nextCursor: z.string().nullable().optional() })
          .parse(await rpc.request("model/list", { limit: 100, includeHidden: false }));
        // A partial catalog or ambiguous display name cannot establish identity.
        const match = uniqueCloudModel(catalog.data, request.selection.model);
        if (catalog.nextCursor || !match || !match.supportedReasoningEfforts.some(e => e.reasoningEffort === request.selection!.effort))
          throw new NativeCloudTextNotSent("The chosen model or effort cannot be verified. Nothing was sent; your draft is kept.");
        if (request.fastMode === true && !match.serviceTiers?.some(t => t.id === "priority"))
          throw new NativeCloudTextNotSent("This model no longer advertises Fast. Nothing was sent; your draft and settings are kept.");
        selected = { model: match.model, effort: request.selection.effort };
      }
      preparationStage = "admission";
      if (revalidate) await runRevalidate(revalidate);
      const existing = await this.receipts.begin(request.requestId, request);
      if (existing) {
        const confirmed = await this.check(request);
        if (confirmed) return confirmed;
        throw new NativeCloudTextUncertain();
      }
      // Installed before the mutation. A crash or lost acknowledgement is never permission to retry.
      admitted = true;
      const response = z.object({ turn: z.object({ id: z.string().min(1) }), threadId: z.literal(request.threadId).optional() })
        .parse(await rpc.request("turn/start", { threadId: request.threadId,
          clientUserMessageId: request.requestId, ...(selected ?? {}),
          // Standard speed is the absence of a tier here: this backend refuses the name "default" as an invalid service tier.
          ...(request.fastMode !== undefined ? {serviceTier: request.fastMode ? "priority" : null} : {}), input: [{ type: "text", text: request.text, text_elements: [] }] }));
      const receipt: Accepted = { version: 1, kind: "turn.accepted", requestId: request.requestId,
        threadId: request.threadId, state: "running", nativeTurnId: response.turn.id, selectionApplied: false,
        message: selected ? "Codex accepted this reply with requested settings; backend selection is not independently confirmed." : "Codex accepted this reply. Native chat settings were preserved." };
      await this.receipts.finish(request.requestId, receipt);
      if (connection) { connection.accept(response.turn.id); retained = true; }
      if (selected && onSettingsChanged) {
        // The resumed session reports what the chat last used; the stored thread can lag behind it.
        const wasFast = FAST_TIERS.includes(resumed.serviceTier ?? "");
        const changed = (resumed.model ?? thread.model) !== selected.model || (resumed.reasoningEffort ?? thread.reasoningEffort) !== selected.effort ||
          (request.fastMode !== undefined && request.fastMode !== wasFast);
        // The turn is already accepted: a failing observer must not turn it into an uncertain send.
        if (changed) try { onSettingsChanged(); } catch { /* observer only */ }
      }
      return receipt;
    } catch (error) {
      if (!admitted && voice) console.info(JSON.stringify({ message: "cloud.voice.preparation_failed", requestId: request.requestId,
        stage: preparationStage, category: error instanceof z.ZodError ? "invalid_response" :
          error instanceof NativeCloudTextNotSent ? "not_sent" : "connection_or_other" }));
      const code = error instanceof CloudVoiceRpcRejected ? error.code : undefined;
      if (!voice) console.info(JSON.stringify({ level: "info", message: "cloud.text.send_failed", at: Date.now(), requestId: request.requestId,
        stage: admitted ? "turn_start" : preparationStage, category: error instanceof z.ZodError ? "invalid_response" :
          error instanceof NativeCloudTextNotSent ? "not_sent" : error instanceof NativeCloudTextUncertain ? "uncertain" :
          code !== undefined ? "rejected" : "connection_or_other", ...(code !== undefined ? { code } : {}) }));
      // Codex answered that the request itself is invalid, so no turn exists. That is a refusal, not a lost acknowledgement:
      // withdraw the claim so the same message can be sent again.
      if (admitted && code === INVALID_PARAMS && await this.receipts.abandon(request.requestId).catch(() => false))
        throw new NativeCloudTextNotSent("Codex refused this message before starting it. Nothing was sent; your draft is kept.");
      if (admitted || error instanceof NativeCloudTextUncertain) throw new NativeCloudTextUncertain();
      if (error instanceof NativeCloudTextNotSent) throw error;
      throw new NativeCloudTextNotSent("The direct Codex connection could not be prepared. Nothing was sent; your draft is kept.");
    } finally { if (!retained) { if (connection) connection.close(); else rpc?.close(); } }
  }
}
