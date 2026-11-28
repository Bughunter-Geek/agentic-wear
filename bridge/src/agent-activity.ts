/** A bounded projection of existing native observations; no I/O or transcript access. */
export type AgentActivityStatus = "running" | "waiting" | "completed" | "failed" | "paused" | "unknown";

export interface AgentActivityScope {
  threadId: string;
  turnId: string;
}

export interface AgentActivityCard {
  /** Exact child thread ID, for correlation/keys only. Never render as text. */
  id: string;
  name: string;
  task: string;
  status: AgentActivityStatus;
  /** Epoch milliseconds of the accepted observation, not snapshot serialization time. */
  updatedAt: number;
}

/** Caller-vetted display metadata only. Do not pass prompt-derived titles or replies. */
export interface TrustedAgentMetadata {
  agentNickname?: string | null;
  name?: string | null;
  safeTaskTitle?: string | null;
}

export interface AgentActivityStoreOptions {
  /** Defaults to 64; cannot exceed 64. */
  maxThreads?: number;
  /** Defaults to 32; cannot exceed 32. Full scopes retain their existing cards. */
  maxCardsPerThread?: number;
}

type RecordValue = Record<string, unknown>;
interface Entry { card: AgentActivityCard; fallbackName: string }
interface ThreadActivity {
  scope: AgentActivityScope;
  selectedAt: number;
  cards: Map<string, Entry>;
  workItems: Map<string, number>;
  forgottenWorkAt: number;
}

const TOOLS = new Set(["spawnAgent", "sendInput", "resumeAgent", "wait", "closeAgent", "sendMessage", "followupTask", "interruptAgent", "listAgents"]);
const NEW_TASK_TOOLS = new Set(["spawnAgent", "sendInput", "followupTask"]);
const TOOL_STATUSES = new Set(["inProgress", "completed", "failed", "interrupted"]);
const MAX_RECEIVERS = 256;
const MAX_WORK_ITEMS = 256;
const STATUS_RANK: Record<AgentActivityStatus, number> = {
  unknown: 0, running: 1, waiting: 2, paused: 3, completed: 4, failed: 5,
};

function record(value: unknown): value is RecordValue {
  return value !== null && typeof value === "object" && !Array.isArray(value);
}

function validId(value: unknown): value is string {
  return typeof value === "string" && value.length > 0 && value.length <= 256 && !/[\s\p{C}]/u.test(value);
}

function validTime(value: number): boolean {
  return Number.isSafeInteger(value) && value >= 0;
}

function validScope(scope: AgentActivityScope): boolean {
  return record(scope) && validId(scope.threadId) && validId(scope.turnId);
}

function terminal(status: AgentActivityStatus): boolean {
  return status === "completed" || status === "failed";
}

/** Native CollabAgentStatus, CollabAgentState, or ThreadStatus; idle is not completion. */
export function parseAgentActivityStatus(value: unknown): AgentActivityStatus | undefined {
  if (record(value)) {
    if (Object.hasOwn(value, "status")) {
      if (typeof value.status !== "string") return undefined;
      value = value.status;
    } else {
      switch (value.type) {
        case "active":
          if (!Array.isArray(value.activeFlags) || value.activeFlags.length > 32 ||
              !value.activeFlags.every(flag => typeof flag === "string")) return undefined;
          return value.activeFlags.some(flag => flag === "waitingOnApproval" || flag === "waitingOnUserInput")
            ? "waiting" : "running";
        case "systemError": return "failed";
        case "idle": case "notLoaded": return "unknown";
        default: return undefined;
      }
    }
  }
  if (typeof value !== "string" || value.length === 0 || value.length > 64) return undefined;
  switch (value) {
    case "running": return "running";
    case "pendingInit": case "waiting": return "waiting";
    case "completed": return "completed";
    case "errored": case "failed": return "failed";
    case "interrupted": case "shutdown": case "paused": return "paused";
    default: return "unknown";
  }
}

// Defense in depth for explicitly trusted labels, not a sanitizer for arbitrary content.
function safeLabel(value: unknown, max: number, privateIds: readonly string[]): string | undefined {
  if (typeof value !== "string" || value.length > max * 2 || /[\p{C}\r\n\t]/u.test(value)) return undefined;
  const label = value.trim();
  if (!label || [...label].length > max || !/^[\p{L}\p{M}\p{N} .,'’()!?–—-]+$/u.test(label)) return undefined;
  if (/\b[0-9a-f]{8}-[0-9a-f-]{27,}\b|\b[0-9a-f]{16,}\b|\b(?:sk-|exec-|msg_|thread[-_]|turn[-_])|\b(?:bearer|password|secret|credential|token|api[ -]?key|reasoning|xhigh|gpt[- ]?\d|claude|gemini)\b/i.test(label)) return undefined;
  if (privateIds.some(id => label === id || (id.length >= 4 && label.includes(id)))) return undefined;
  return label;
}

function limit(value: number | undefined, maximum: number): number {
  if (value === undefined) return maximum;
  if (!Number.isInteger(value) || value < 1 || value > maximum) throw new RangeError(`Limit must be 1..${maximum}`);
  return value;
}

export class AgentActivityStore {
  private readonly threads = new Map<string, ThreadActivity>();
  private readonly maxThreads: number;
  private readonly maxCards: number;

  constructor(options: AgentActivityStoreOptions = {}) {
    this.maxThreads = limit(options.maxThreads, 64);
    this.maxCards = limit(options.maxCardsPerThread, 32);
  }

  /** Select an authoritative current turn, never a turn inferred from a late item read.
   * observedAt fences selection changes only, not items' native observation times.
   * Older items from this exact scope may seed cold history. Re-selection preserves cards.
   * The caller must reject obsolete same-scope reads using its generation/read revision.
   */
  setScope(scope: AgentActivityScope, observedAt: number): boolean {
    if (!validScope(scope) || !validTime(observedAt)) return false;
    const current = this.threads.get(scope.threadId);
    if (current?.scope.turnId === scope.turnId) {
      current.selectedAt = Math.max(current.selectedAt, observedAt);
      return false;
    }
    if (current && observedAt <= current.selectedAt) return false;
    this.threads.delete(scope.threadId);
    this.threads.set(scope.threadId, {
      scope: { ...scope }, selectedAt: observedAt,
      cards: new Map(), workItems: new Map(), forgottenWorkAt: -1,
    });
    if (this.threads.size > this.maxThreads) this.threads.delete(this.threads.keys().next().value!);
    return true;
  }

  /** Pass the item's exact enclosing thread/turn scope and original observation time.
   * Missing child states project unknown; tool completion never implies child completion.
   * Only a distinct, successfully accepted task call can reopen a terminal card.
   */
  observeItem(
    scope: AgentActivityScope, item: unknown, observedAt: number,
    metadata?: ReadonlyMap<string, TrustedAgentMetadata>,
  ): boolean {
    const thread = this.current(scope, observedAt);
    if (!thread || !record(item) || item.type !== "collabAgentToolCall" || !validId(item.id) ||
        item.senderThreadId !== scope.threadId || typeof item.tool !== "string" || !TOOLS.has(item.tool) ||
        typeof item.status !== "string" || !TOOL_STATUSES.has(item.status) ||
        !Array.isArray(item.receiverThreadIds) || item.receiverThreadIds.length === 0 ||
        item.receiverThreadIds.length > MAX_RECEIVERS || !record(item.agentsStates)) return false;
    // Reject mismatched optional envelope fields as well as the required sender.
    if ((Object.hasOwn(item, "threadId") && item.threadId !== scope.threadId) ||
        (Object.hasOwn(item, "turnId") && item.turnId !== scope.turnId)) return false;

    const work = NEW_TASK_TOOLS.has(item.tool) && item.status === "completed";
    const previousWorkAt = thread.workItems.get(item.id);
    const newWork = work && previousWorkAt === undefined && observedAt > thread.forgottenWorkAt;
    let changed = false;
    let validChild = false;
    const seen = new Set<string>();
    for (const childId of item.receiverThreadIds) {
      if (!validId(childId) || childId === scope.threadId || seen.has(childId)) continue;
      seen.add(childId);
      const hasState = Object.hasOwn(item.agentsStates, childId);
      const state = hasState ? item.agentsStates[childId] : undefined;
      if (hasState && (!record(state) || !Object.hasOwn(state, "status"))) continue;
      const status = hasState ? parseAgentActivityStatus(state) : "unknown";
      if (!status) continue;
      validChild = true;
      changed = this.apply(thread, childId, status, observedAt, newWork, metadata?.get(childId), item.id) || changed;
    }
    if (work && validChild && previousWorkAt === undefined) {
      thread.workItems.set(item.id, observedAt);
      if (thread.workItems.size > MAX_WORK_ITEMS) {
        const oldest = thread.workItems.entries().next().value!;
        thread.forgottenWorkAt = Math.max(thread.forgottenWorkAt, oldest[1]);
        thread.workItems.delete(oldest[0]);
      }
    }
    return changed;
  }

  /** Existing native metadata only; this cannot establish a new parent/child link. */
  observeChild(
    scope: AgentActivityScope, childId: string, nativeStatus: unknown, observedAt: number,
    metadata?: TrustedAgentMetadata,
  ): boolean {
    const thread = this.current(scope, observedAt);
    const status = parseAgentActivityStatus(nativeStatus);
    if (!thread || !thread.cards.has(childId) || !status) return false;
    return this.apply(thread, childId, status, observedAt, false, metadata);
  }

  /** Fresh copies, in stable first-seen order; IDs are correlation data only. */
  snapshot(scope: AgentActivityScope): AgentActivityCard[] {
    if (!validScope(scope)) return [];
    const thread = this.threads.get(scope.threadId);
    return thread?.scope.turnId === scope.turnId ? [...thread.cards.values()].map(({ card }) => ({ ...card })) : [];
  }

  /** Clear on account/authority changes, or when the caller explicitly retires a parent. */
  clear(threadId?: string): void {
    if (threadId === undefined) this.threads.clear();
    else this.threads.delete(threadId);
  }

  private current(scope: AgentActivityScope, observedAt: number): ThreadActivity | undefined {
    if (!validScope(scope) || !validTime(observedAt)) return undefined;
    const thread = this.threads.get(scope.threadId);
    return thread?.scope.turnId === scope.turnId ? thread : undefined;
  }

  private apply(
    thread: ThreadActivity, childId: string, status: AgentActivityStatus, observedAt: number,
    restart: boolean, metadata?: TrustedAgentMetadata, itemId?: string,
  ): boolean {
    const entry = thread.cards.get(childId);
    const previous = entry?.card;
    if (previous && (observedAt < previous.updatedAt ||
        (observedAt === previous.updatedAt && STATUS_RANK[status] < STATUS_RANK[previous.status]) ||
        (terminal(previous.status) && !terminal(status) && status !== "paused" &&
          (!restart || observedAt <= previous.updatedAt)))) return false;
    if (!entry && thread.cards.size >= this.maxCards) return false;
    const fallbackName = entry?.fallbackName ?? `Agent ${thread.cards.size + 1}`;
    const ids = [thread.scope.threadId, thread.scope.turnId, childId, ...(itemId ? [itemId] : [])];
    const newTask = restart && previous !== undefined && observedAt > previous.updatedAt;
    const card: AgentActivityCard = {
      id: childId,
      name: safeLabel(metadata?.agentNickname, 32, ids) ?? safeLabel(metadata?.name, 32, ids) ?? previous?.name ?? fallbackName,
      task: safeLabel(metadata?.safeTaskTitle, 64, ids) ?? (newTask ? "Delegated task" : previous?.task ?? "Delegated task"),
      status, updatedAt: observedAt,
    };
    if (previous && previous.name === card.name && previous.task === card.task &&
        previous.status === card.status && previous.updatedAt === card.updatedAt) return false;
    thread.cards.set(childId, { card, fallbackName });
    this.threads.delete(thread.scope.threadId);
    this.threads.set(thread.scope.threadId, thread);
    return true;
  }
}
