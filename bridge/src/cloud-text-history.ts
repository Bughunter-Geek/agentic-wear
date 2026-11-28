import { ActivityHeadlines, type ActivityHeadline, type ActivityStep } from "./activity-headline.js";
import { z } from "zod";
import { displayAgentText, displayUserText, type ChatMessage, type ChatSnapshot } from "./app-server-client.js";
import { boundedHistory, mergeHistoryWindow } from "./chat-history-window.js";
import type { CloudVoiceRpc, CloudVoiceRpcFactory } from "./cloud-realtime-voice.js";

const id = z.string().min(1).max(256);
const item = z.object({ id, type: z.string(), text: z.string().optional(), phase: z.string().nullable().optional(),
  questions: z.unknown().optional(), content: z.array(z.object({ type: z.string(), text: z.string().optional() }).passthrough()).optional() }).passthrough();
const page = z.object({ data: z.array(z.object({ turnId: id, item, completedAtMs: z.number().nullable().optional() })).max(100), nextCursor: z.string().nullable() });
type Entry = { steps?: ActivityStep[]; headline?: ActivityHeadline; nextRead: number; observedAt: number; messages: ChatMessage[]; aliases: Map<string, string>; status?: ChatSnapshot["status"]; task?: Promise<void> };
const messageKey = (message: ChatMessage) => JSON.stringify([message.turnId, message.role, message.text]);

/** Archiving a failed row does not repair the browser's failed submission socket. */
export function cloudTextRecoveryNeeded(base: Pick<ChatSnapshot, "browserQueue" | "savedBrowserDrafts">): boolean {
  return Boolean(base.browserQueue?.some(row => row.state === "blocked" || row.state === "uncertain") ||
    base.savedBrowserDrafts?.some(draft => draft.retired));
}

/** Read-only recovery for the currently viewed cloud chat. No resume, submission, queue mutation or voice calls. */
export class NativeCloudTextHistory {
  private readonly entries = new Map<string, Entry>();
  constructor(private readonly factory: CloudVoiceRpcFactory, private readonly now = Date.now) {}

  remember(threadId: string): void {
    if (!z.string().uuid().safeParse(threadId).success || this.entries.has(threadId)) return;
    while (this.entries.size >= 16) {
      const oldest = [...this.entries].find(([, entry]) => !entry.task);
      if (!oldest) return;
      this.entries.delete(oldest[0]);
    }
    this.entries.set(threadId, { nextRead: 0, observedAt: 0, messages: [], aliases: new Map() });
  }

  needsRecovery(base: ChatSnapshot): boolean {
    return this.entries.has(base.threadId) || cloudTextRecoveryNeeded(base);
  }

  async snapshot(base: ChatSnapshot, refresh: boolean): Promise<ChatSnapshot> {
    if (!this.needsRecovery(base)) return base;
    if (refresh) this.remember(base.threadId);
    const entry = this.entries.get(base.threadId);
    if (!entry) return base;
    if (refresh) {
      if (!entry.task && this.now() >= entry.nextRead) {
        entry.nextRead = this.now() + 3_000;
        entry.task = this.read(base, entry).catch(() => {
          entry.nextRead = this.now() + 8_000;
          console.warn(JSON.stringify({ level: "warn", message: "cloud.text.history_read_failed", threadId: base.threadId }));
        }).finally(() => { entry.task = undefined; });
      }
      await entry.task;
    }
    return this.project(base, entry);
  }

  private async read(base: ChatSnapshot, entry: Entry): Promise<void> {
    const threadId = base.threadId;
    let rpc: CloudVoiceRpc | undefined;
    try {
      rpc = await this.factory(() => {}, () => {});
      const metadata = z.object({ thread: z.object({ id: z.literal(threadId), status: z.object({ type: z.enum(["active", "idle", "notLoaded", "systemError"]) }) }) })
        .parse(await rpc.request("thread/read", { threadId, includeTurns: false }));
      const rows: z.infer<typeof page>["data"] = [];
      let cursor: string | undefined;
      // Bound tool-heavy history scans. Older browser history is always retained.
      for (let n = 0; n < 3; n++) {
        const result = page.parse(await rpc.request("thread/items/list", { threadId, limit: 100, sortDirection: "desc", ...(cursor ? { cursor } : {}) }));
        rows.push(...result.data);
        if (!result.nextCursor || rows.filter(row => row.item.type === "userMessage" || row.item.type === "agentMessage").length >= 12) break;
        if (result.nextCursor === cursor) throw new Error("Repeated native history cursor");
        cursor = result.nextCursor;
      }
      const incoming: ChatMessage[] = [];
      const nativeMessageIds = new Map<string, string>();
      const finalTurns = new Set<string>();
      // Choose only the last final item for the same stable browser final-answer ID.
      for (const row of rows) {
        const value = row.item;
        if (value.type !== "userMessage" && value.type !== "agentMessage") continue;
        const user = value.type === "userMessage";
        if (!user && ((Array.isArray(value.questions) && value.questions.length > 0) || !["commentary", "final_answer", null, undefined].includes(value.phase))) continue;
        const final = !user && value.phase !== "commentary";
        if (final && finalTurns.has(row.turnId)) continue;
        const raw = user ? (value.content ?? []).filter(part => part.type === "text").map(part => part.text ?? "").join("\n") : value.text ?? "";
        let text = user ? displayUserText(raw) : displayAgentText(raw);
        if (!text.trim()) continue;
        if (final) finalTurns.add(row.turnId);
        if (text.length > 4_000) text = `${text.slice(0, 3_950)}\n[Message continues in Codex.]`;
        incoming.push({ id: user ? `user:${value.id}` : final ? `browser:${row.turnId}` : value.id,
          turnId: row.turnId, role: user ? "user" : "assistant", kind: "message", text,
          phase: user ? "unknown" : final ? "final_answer" : "commentary", approvalId: null, canControl: false, resolved: true });
        nativeMessageIds.set(value.id, incoming.at(-1)!.id);
      }
      const normalized = incoming.reverse().map(message => {
        if (!entry.aliases.has(message.id) && !entry.messages.some(old => old.id === message.id)) {
          const matches = base.messages.filter(old => !old.questions && old.kind === "message" && messageKey(old) === messageKey(message));
          if (matches.length === 1 && incoming.filter(row => messageKey(row) === messageKey(message)).length === 1)
            entry.aliases.set(message.id, matches[0]!.id);
        }
        const old = base.messages.find(row => row.id === (entry.aliases.get(message.id) ?? message.id));
        return { ...message, id: entry.aliases.get(message.id) ?? message.id,
          ...(old?.watchRequestId ? { watchRequestId: old.watchRequestId } : {}) };
      });
      entry.messages = mergeHistoryWindow(entry.messages, normalized);
      const retainedIds = new Set(entry.messages.map(message => message.id));
      for (const [nativeId, alias] of entry.aliases) if (!retainedIds.has(alias)) entry.aliases.delete(nativeId);
      entry.status = metadata.thread.status.type === "systemError" ? "error" : metadata.thread.status.type;
      const latest = rows[0];
      const activities = new ActivityHeadlines();
      let anchorTurn: string | undefined, afterMessageId: string | undefined;
      for (const row of [...rows].reverse()) {
        if (anchorTurn !== row.turnId) { anchorTurn = row.turnId; afterMessageId = undefined; }
        const messageId = nativeMessageIds.get(row.item.id);
        if (messageId) afterMessageId = entry.aliases.get(messageId) ?? messageId;
        activities.select(threadId, row.turnId);
        activities.observeHistory(threadId, row.turnId, row.item, this.now(), row.completedAtMs != null, row === rows[0], afterMessageId);
      }
      entry.steps = activities.history(threadId, entry.status === "active");
      entry.headline = entry.status === "active" && latest
        ? activities.snapshot(threadId, latest.turnId) : undefined;
      entry.observedAt = this.now();
    } finally { rpc?.close(); }
  }

  private project(base: ChatSnapshot, entry: Entry): ChatSnapshot {
    if (!entry.observedAt) return base;
    // Browser user-message IDs contain DOM search keys. Match only a unique,
    // exact same-turn message to avoid duplicating it or conflating repeated text.
    const key = messageKey;
    const nativeKeys = new Map<string, ChatMessage[]>();
    for (const message of entry.messages) nativeKeys.set(key(message), [...nativeKeys.get(key(message)) ?? [], message]);
    const browserKeys = new Map<string, number>();
    for (const message of base.messages) browserKeys.set(key(message), (browserKeys.get(key(message)) ?? 0) + 1);
    const browser = base.messages.map(message => {
      const matches = nativeKeys.get(key(message));
      return !message.questions && message.kind === "message" && matches?.length === 1 && browserKeys.get(key(message)) === 1
        ? { ...message, id: matches[0]!.id } : message;
    });
    const messages = boundedHistory(mergeHistoryWindow(browser, entry.messages));
    const fresh = this.now() - entry.observedAt < 15_000;
    return { ...base, activitySteps: entry.steps?.map(step => !fresh && step.state === "running" ? {...step, state: "stopped" as const} : step), activityHeadline: fresh && entry.status === "active" ? entry.headline : undefined, messages, paragraphs: messages.filter(row => row.role === "assistant").map(({ id, text, phase }) => ({ id, text, phase })),
      ...(fresh ? { status: entry.status!, historyLoading: false, ...(entry.status !== "active" ? { compacting: false } : {}) } : {}) };
  }
}
