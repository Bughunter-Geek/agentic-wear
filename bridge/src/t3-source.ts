import { childEnvironment } from "./child-environment.js";
import { chatImageCandidates, renderChatImage } from "./t3-chat-media.js";
import { execFile } from "node:child_process";
import { createHash, randomUUID } from "node:crypto";
import { readFile } from "node:fs/promises";
import { readFileSync } from "node:fs";
import { homedir } from "node:os";
import { join } from "node:path";
import type { DatabaseSync } from "node:sqlite";
import WebSocket from "ws";
import { pendingCommand, pendingCodexRequest, T3ApprovalLedger, digest, parse, type ApprovalGrant, type PendingCommand } from "./t3-approval.js";
import { previewText, type ChatMessage, type ChatParagraph, type ChatSnapshot, type QuestionView, type SessionView, type T3SessionInfo, type TerminalEvent } from "./app-server-client.js";
import { activityState, t3StepHeadline, t3StepTitle, type ActivityStep } from "./activity-headline.js";

/**
 * T3 Code (the local desktop app) as an extra chat source next to Codex.
 *
 * Reads: T3's own SQLite state, opened read-only, so the bridge needs no T3 credential.
 * Writes: the `t3` command line tool, which opens and closes its own short-lived session per call.
 * Every failure stays inside this module: callers get "unavailable" and keep serving Codex chats.
 */

export const T3_PREFIX = "t3:";
const SAFE_WIRE_ID_RE = /^[A-Za-z0-9_.:-]{1,128}$/u;

export const isSafeT3WireId = (value: string): boolean => SAFE_WIRE_ID_RE.test(value);
export const safeT3ItemId = (raw: string): string =>
  SAFE_WIRE_ID_RE.test(raw) ? raw : `${T3_PREFIX}${createHash("sha256").update(raw).digest("hex").slice(0, 32)}`;

export const isT3Id = (value: unknown): value is string =>
  typeof value === "string" && value.startsWith(T3_PREFIX) && value.length > T3_PREFIX.length;
export const toT3Id = (threadId: string): string => `${T3_PREFIX}${threadId}`;
export const fromT3Id = (id: string): string => id.slice(T3_PREFIX.length);

/** The monitor keeps the T3 run ID for its ledger. The Watch uses the native identity when both sources could see a turn. */
export type T3CompletionEvent = TerminalEvent & { codexEventId?: string };

export type T3Model = { model: string; label: string; reasoningEfforts?: string[]; codexSpeed?: boolean };
export type T3Provider = { instanceId: string; label: string; driver?: string; models: T3Model[]; runtimeModes?: string[] };
/** Permission names T3 stores and accepts, per driver. Codex offers no "auto-accept-edits"; Claude offers all four. */
export const DRIVER_RUNTIME_MODES: Readonly<Record<string, readonly string[]>> = {
  codex: ["approval-required", "auto", "full-access"],
  claudeAgent: ["approval-required", "auto-accept-edits", "auto", "full-access"],
};
const ANTIGRAVITY_RUNTIME_MODES = ["approval-required", "auto-accept-edits", "auto", "full-access"] as const;
export type T3Project = { id: string; title: string };
/** `project` is the default; `projects` lists every real project (most recently active first) for the Watch's picker. */
export type T3Catalog = { providers: T3Provider[]; project: T3Project | null; projects?: T3Project[] };
/** `projectId` picks the project for a new chat; `prepare` asks for the effort to be in place before the real message. */
export type T3Selection = { instanceId: string; model: string; effort?: string; projectId?: string; prepare?: boolean; serviceTier?: "default" | "priority"; runtimeMode?: "approval-required" | "auto-accept-edits" | "auto" | "full-access" };
export type T3DispatchCommand =
  | { type: "runtime-request.respond"; commandId: string; threadId: string; requestId: string; decision: "accept" | "acceptForSession" | "acceptAlways" | "decline" }
  /** Answers to an "Input requested" card, keyed by question id: an option's value (or label), or the user's own words. */
  | { type: "runtime-request.respond"; commandId: string; threadId: string; requestId: string; answers: Record<string, string | string[]> }
  | { type: "thread.runtime-mode.set"; commandId: string; threadId: string; runtimeMode: string }
  | {
      type: "thread.model-selection.set" | "provider.switch";
      commandId: string;
      threadId: string;
      modelSelection: {
        instanceId: string;
        model: string;
        options?: Array<{ id: string; value: unknown }>;
      };
    }
  | {
      type: "queued-message.promote-to-steer";
      commandId: string;
      threadId: string;
      queuedRunId: string;
      targetRunId: string;
    };

export type T3CliResult = { code: number | null; stdout: string; stderr: string; timedOut: boolean };
export type T3CliRunner = (args: string[], options: { stdin?: string; timeoutMs: number }) => Promise<T3CliResult>;

export type T3SourceOptions = {
  home?: string;
  runCli?: T3CliRunner;
  now?: () => number;
  sleep?: (ms: number) => Promise<void>;
  dispatchCommand?: (command: T3DispatchCommand) => Promise<void>;
};

const SUPPORTED_PROJECTION_VERSION = 2;
const MAX_SESSIONS = 100;
const MAX_MESSAGES = 60;
const MAX_MESSAGE_CHARS = 6_000;
const MAX_MODELS_PER_PROVIDER = 12;
const SESSION_CACHE_MS = 2_000;
const CATALOG_CACHE_MS = 30_000;
const SEND_TIMEOUT_MS = 45_000;
const MAX_PROJECTS = 12;
/** A new chat with a chosen effort starts with this short setup turn; the Watch never shows it or its reply. */
export const T3_SETUP_MARKER = "[Agentic Wear setup]";
const T3_SETUP_PROMPT = `${T3_SETUP_MARKER} Preparing this chat. Reply with only the word "ready" and do nothing else.`;
const DRIVER_LABELS: Record<string, string> = { codex: "Codex", claudeAgent: "Claude", antigravity: "Antigravity" };
const DRIVER_ORDER = ["codex", "claudeAgent", "antigravity"];

const REQUIRED_COLUMNS: Record<string, string[]> = {
  orchestration_v2_projection_threads: ["thread_id", "project_id", "title", "updated_at", "archived_at", "deleted_at", "payload_json"],
  orchestration_v2_projection_messages: ["message_id", "thread_id", "run_id", "role", "streaming", "created_at", "payload_json"],
  orchestration_v2_projection_runs: ["run_id", "thread_id", "ordinal", "status"],
  orchestration_v2_projection_runtime_requests: ["thread_id", "kind", "status"],
  orchestration_v2_projection_metadata: ["projection_name", "schema_version"],
  projection_projects: ["project_id", "title", "workspace_root", "deleted_at", "archived_at"],
};

/** A T3 failure whose message is already written for the Watch; callers show it as is. */
export class T3RequestError extends Error {
  constructor(message: string) {
    super(message);
    this.name = "T3RequestError";
  }
}

/** The send may have reached T3; the Watch keeps the draft marked "delivery unconfirmed" and never resends on its own. */
export class T3DeliveryUncertainError extends T3RequestError {
  constructor(message: string) {
    super(message);
    this.name = "T3DeliveryUncertainError";
  }
}

export class T3UnavailableError extends T3RequestError {
  constructor(message: string) {
    super(message);
    this.name = "T3UnavailableError";
  }
}

const defaultRunCli = (home: string): T3CliRunner => (args, { stdin, timeoutMs }) =>
  new Promise<T3CliResult>(resolve => {
    const child = execFile(join(home, ".t3", "bin", "t3"), args, { env: childEnvironment(["XDG_CONFIG_HOME", "XDG_DATA_HOME", "T3_HOME"]), timeout: timeoutMs, maxBuffer: 1_000_000, encoding: "utf8" },
      (error, stdout, stderr) => {
        const failure = error as (NodeJS.ErrnoException & { killed?: boolean; code?: number | string }) | null;
        resolve({
          code: failure === null ? 0 : typeof failure.code === "number" ? failure.code : null,
          stdout: String(stdout ?? ""), stderr: String(stderr ?? ""),
          timedOut: failure !== null && failure.killed === true,
        });
      });
    if (stdin !== undefined) child.stdin?.end(stdin); else child.stdin?.end();
  });

const CODEX_NATIVE_TURN_ID = "json_extract(p.payload_json, '$.nativeTurnRef.nativeId')";
const CODEX_NATIVE_THREAD_ID = "json_extract(s.payload_json, '$.nativeThreadRef.nativeId')";
// Only the root turn of the active attempt can own the completion. A fork,
// retired attempt or child can share a provider session with a visible chat.
const CODEX_COMPLETION_BINDING = `
  FROM orchestration_v2_projection_provider_turns p
  JOIN orchestration_v2_projection_provider_threads s ON s.provider_thread_id = p.provider_thread_id
  JOIN orchestration_v2_projection_runs r ON r.thread_id = p.thread_id
    AND r.provider_thread_id = p.provider_thread_id
    AND json_extract(r.payload_json, '$.activeAttemptId') = p.run_attempt_id
    AND json_extract(r.payload_json, '$.rootNodeId') = p.node_id
  WHERE s.thread_id = r.thread_id
    AND json_extract(p.payload_json, '$.nativeTurnRef.driver') = 'codex'
    AND json_extract(s.payload_json, '$.nativeThreadRef.driver') = 'codex'
    AND json_extract(p.payload_json, '$.nativeTurnRef.strength') = 'strong'
    AND json_extract(s.payload_json, '$.nativeThreadRef.strength') = 'strong'`;

type ThreadRow = {
  id: string; project_id: string; title: string; updated_at: string; payload_json: string;
  /** Newest real conversation activity (see activityExpression); absent on a layout without the needed columns. */
  activity_at?: string | null;
  latest_run_id?: string | null; run_status: string | null; pending_user_input: number; pending_command: number;
  /** Open secret cards (`request_secret`) in the chat's running turn; T3 keeps them out of runtime requests. */
  pending_secret: number;
};
type MessageRow = { message_id: string; run_id: string | null; role: string; streaming: number; created_at: string; text: string | null; attachments: string | null };
type T3InputOption = { label: string; description: string; value?: string };
type T3InputQuestion = { id: string; header: string; question: string; options: T3InputOption[]; multiSelect: boolean; allowCustomAnswer: boolean };
/** One T3 "Input requested" card: its questions and, once resolved, T3's recorded answers. */
type T3InputRequest = {
  requestId: string; runId: string | null; startedAt: string; pending: boolean;
  /** "message": T3 posts the answers into the chat itself as message `async-answer:<requestId>`; "live": they go to the agent. */
  mode: "live" | "message";
  questions: T3InputQuestion[]; answers: Record<string, unknown> | null;
};

export class T3Source {
  private readonly approvalEpoch = randomUUID();
  private readonly offeredApprovals = new Map<string, { threadId: string; binding: string; command: PendingCommand }>();
  private readonly approvalLedger: T3ApprovalLedger;
  private readonly home: string;
  private readonly runCli: T3CliRunner;
  private readonly now: () => number;
  private readonly sleep: (ms: number) => Promise<void>;
  private readonly dispatchCommand: (command: T3DispatchCommand) => Promise<void>;
  private db: DatabaseSync | null = null;
  private openTask?: Promise<DatabaseSync>;
  private schemaCheckedAt = 0;
  private schemaProblem: string | null = null;
  private hasCompactionItems = false;
  private hasActivityColumns = false;
  private hasRunPayload = false;
  private hasCompletionTimes = false;
  private hasCodexCompletionBindings = false;
  private sessionCache: { at: number; sessions: SessionView[] } | null = null;
  private catalogCache: { at: number; catalog: T3Catalog } | null = null;
  private readonly lastSentByThread = new Map<string, { text: string; messageId: string | null }>();
  private readonly watchRequestsByThread = new Map<string, { requestId: string; text: string | null; messageId: string | null }>();
  private readonly watchRequestByMessageId = new Map<string, string>();
  /** Watch-answerable questions offered in this process, by the token the Watch sends back. */
  private readonly offeredInputs = new Map<string, { threadId: string; binding: string; requestId: string; questionId: string }>();
  /** Answers given on the Watch per question set (digest of chat + request), and which Watch request gave each. */
  private readonly watchInputAnswers = new Map<string, { answers: Map<string, string | string[]>; watch: Map<string, string>; sent: boolean }>();

  constructor(options: T3SourceOptions = {}) {
    this.home = options.home ?? homedir();
    this.approvalLedger = new T3ApprovalLedger(join(this.home, ".agentic-wear", "t3-approval-consumed.sqlite"));
    this.runCli = options.runCli ?? defaultRunCli(this.home);
    this.now = options.now ?? Date.now;
    this.sleep = options.sleep ?? (ms => new Promise(resolve => setTimeout(resolve, ms)));
    this.dispatchCommand = options.dispatchCommand ?? (command => this.defaultDispatchCommand(command));
  }

  private get userdata(): string { return join(this.home, ".t3", "userdata"); }

  owns(id: unknown): id is string { return isT3Id(id); }

  close(): void {
    try { this.db?.close(); } catch { /* already closed */ }
    this.db = null;
  }

  /** Opens the database read-only and verifies the tables this module depends on. Throws T3UnavailableError. */
  private async open(): Promise<DatabaseSync> {
    const now = this.now();
    if (this.db !== null && this.schemaProblem === null && now - this.schemaCheckedAt < 60_000) return this.db;
    if (this.schemaProblem !== null && now - this.schemaCheckedAt < 15_000) throw new T3UnavailableError(this.schemaProblem);
    this.openTask ??= this.openFresh(now).finally(() => { this.openTask = undefined; });
    return this.openTask;
  }

  private async openFresh(now: number): Promise<DatabaseSync> {
    this.close();
    try {
      const sqlite = await import("node:sqlite");
      const db = new sqlite.DatabaseSync(join(this.userdata, "statev2.sqlite"), { readOnly: true, timeout: 1_500 });
      this.db = db;
      this.schemaProblem = this.checkSchema(db);
    } catch (error) {
      this.close();
      const code = (error as NodeJS.ErrnoException).code;
      this.schemaProblem = code === "ENOENT" || String((error as Error).message).includes("unable to open")
        ? "T3 Code data was not found on this Mac." : "T3 Code data could not be opened.";
    }
    this.schemaCheckedAt = now;
    if (this.schemaProblem !== null || this.db === null) {
      this.close();
      throw new T3UnavailableError(this.schemaProblem ?? "T3 Code data could not be opened.");
    }
    return this.db;
  }

  private checkSchema(db: DatabaseSync): string | null {
    for (const [table, columns] of Object.entries(REQUIRED_COLUMNS)) {
      const present = new Set((db.prepare(`SELECT name FROM pragma_table_info('${table}')`).all() as { name: string }[]).map(row => row.name));
      if (columns.some(column => !present.has(column))) return "T3 Code changed its data layout; update Agentic Wear to read T3 chats.";
    }
    const itemColumns = new Set((db.prepare("SELECT name FROM pragma_table_info('orchestration_v2_projection_turn_items')").all() as { name: string }[]).map(row => row.name));
    this.hasCompactionItems = ["turn_item_id", "thread_id", "run_id", "node_id", "ordinal", "type", "status", "updated_at", "payload_json"].every(column => itemColumns.has(column));
    const columnsOf = (table: string) => new Set((db.prepare(`SELECT name FROM pragma_table_info('${table}')`).all() as { name: string }[]).map(row => row.name));
    const threadColumns = columnsOf("orchestration_v2_projection_threads");
    const messageColumns = columnsOf("orchestration_v2_projection_messages");
    const runColumns = columnsOf("orchestration_v2_projection_runs");
    // Without these columns the session time falls back to T3's own updated_at rather than failing the list.
    this.hasActivityColumns = threadColumns.has("created_at") && messageColumns.has("updated_at") &&
      runColumns.has("requested_at") && runColumns.has("completed_at") &&
      ["thread_id", "run_id", "type", "status", "updated_at"].every(column => itemColumns.has(column));
    this.hasRunPayload = runColumns.has("payload_json");
    this.hasCompletionTimes = runColumns.has("completed_at");
    const turns = columnsOf("orchestration_v2_projection_provider_turns");
    const threads = columnsOf("orchestration_v2_projection_provider_threads");
    this.hasCodexCompletionBindings = this.hasCompletionTimes && this.hasRunPayload && runColumns.has("provider_thread_id") &&
      ["thread_id", "run_attempt_id", "node_id", "provider_thread_id", "ordinal", "payload_json"].every(column => turns.has(column)) &&
      ["thread_id", "provider_thread_id", "payload_json"].every(column => threads.has(column));
    const version = db.prepare("SELECT schema_version AS v FROM orchestration_v2_projection_metadata WHERE projection_name = 'thread-projections'").get() as { v: number } | undefined;
    if (version?.v !== SUPPORTED_PROJECTION_VERSION) return "T3 Code changed its data layout; update Agentic Wear to read T3 chats.";
    return null;
  }

  async available(): Promise<{ ok: true } | { ok: false; reason: string }> {
    try { await this.open(); return { ok: true }; } catch (error) {
      return { ok: false, reason: error instanceof T3UnavailableError ? error.message : "T3 Code is unavailable." };
    }
  }

  private run<T>(operation: (db: DatabaseSync) => T, db: DatabaseSync): T {
    try { return operation(db); } catch (error) {
      // A locked or replaced database is retried on the next call with a fresh connection.
      this.close();
      this.schemaCheckedAt = 0;
      throw new T3UnavailableError(`T3 Code data could not be read (${(error as Error).message.slice(0, 80)}).`);
    }
  }

  /** A positive owner found through the exact provider references lets T3 send the alert with its chat destination. */
  async ownsCodexCompletion(threadId: string, turnId: string): Promise<boolean> {
    const db = await this.open();
    if (!this.hasCodexCompletionBindings) return false;
    return this.run(() => db.prepare(`
      SELECT 1 ${CODEX_COMPLETION_BINDING}
        AND ${CODEX_NATIVE_THREAD_ID} = ? AND ${CODEX_NATIVE_TURN_ID} = ?
        AND r.status IN ('running', 'waiting', 'completed')
        AND EXISTS (
          SELECT 1 FROM orchestration_v2_projection_threads t WHERE t.thread_id = r.thread_id
            AND t.archived_at IS NULL AND t.deleted_at IS NULL
            AND COALESCE(json_extract(t.payload_json, '$.lineage.relationshipToParent'), 'fork') = 'fork')
      LIMIT 1`).get(threadId, turnId) !== undefined, db);
  }

  private codexCompletionId(db: DatabaseSync, runId: string): string | undefined {
    if (!this.hasCodexCompletionBindings) return undefined;
    const row = this.run(() => db.prepare(`
      SELECT ${CODEX_NATIVE_THREAD_ID} AS thread_id, ${CODEX_NATIVE_TURN_ID} AS turn_id
      ${CODEX_COMPLETION_BINDING} AND r.run_id = ?
      ORDER BY p.ordinal DESC LIMIT 1`).get(runId) as { thread_id?: string; turn_id?: string } | undefined, db);
    if (typeof row?.thread_id !== "string" || typeof row.turn_id !== "string" || !row.thread_id || !row.turn_id) return undefined;
    const id = `turn:${row.thread_id}:${row.turn_id}:completed`;
    return isSafeT3WireId(id) ? id : undefined;
  }

  /** Recent completed conversations, independent of which chat the Watch is showing. */
  async completedReplies(since: number, through: number): Promise<T3CompletionEvent[]> {
    const db = await this.open();
    if (!this.hasCompletionTimes) return [];
    // The desktop stores run and message projections separately. Revisit the
    // recent window so a final message committed after its run can still qualify.
    const rows = this.run(() => db.prepare(`
      WITH completions AS (
      SELECT r.run_id, r.thread_id, r.completed_at, t.title,
        (SELECT CASE WHEN m.streaming = 0 AND json_type(m.payload_json, '$.text') = 'text'
                 THEN json_extract(m.payload_json, '$.text') END
         FROM orchestration_v2_projection_messages m
         WHERE m.run_id = r.run_id AND m.thread_id = r.thread_id AND m.role = 'assistant'
         ORDER BY m.created_at DESC, m.message_id DESC LIMIT 1) AS reply
      FROM orchestration_v2_projection_runs r
      JOIN orchestration_v2_projection_threads t ON t.thread_id = r.thread_id
      WHERE r.status = 'completed' AND r.completed_at >= ? AND r.completed_at <= ?
        AND t.archived_at IS NULL AND t.deleted_at IS NULL
        AND COALESCE(json_extract(t.payload_json, '$.lineage.relationshipToParent'), 'fork') = 'fork'
        AND NOT EXISTS (
          SELECT 1 FROM orchestration_v2_projection_messages m
          WHERE m.run_id = r.run_id AND m.thread_id = r.thread_id AND m.role = 'user'
            AND substr(ltrim(json_extract(m.payload_json, '$.text')), 1, length(?)) = ?)
      )
      SELECT * FROM completions WHERE length(trim(reply)) > 0 ORDER BY completed_at, run_id
    `).all(new Date(since).toISOString(), new Date(through).toISOString(), T3_SETUP_MARKER, T3_SETUP_MARKER) as
      { run_id: string; thread_id: string; completed_at: string; title: string; reply: string }[], db);

    return rows.flatMap(row => {
      const threadId = toT3Id(row.thread_id);
      const occurredAt = Date.parse(row.completed_at);
      if (!isSafeT3WireId(threadId) || !row.run_id || !Number.isFinite(occurredAt) || occurredAt < since || occurredAt > through) return [];
      const detail = previewText(row.reply);
      if (!detail) return [];
      const codexEventId = this.codexCompletionId(db, row.run_id);
      return [{ eventId: `t3:completion:${digest(JSON.stringify([threadId, row.run_id]))}`, kind: "terminal.completed",
        turnScope: "topLevel", threadId, title: clean(row.title, 100) || "T3 Code", detail, occurredAt,
        ...(codexEventId ? { codexEventId } : {}) }];
    });
  }

  // ---- session list -------------------------------------------------------------------------------------------

  /**
   * T3 rewrites a thread's `updated_at` for its own housekeeping: auto-settle runs 30 minutes after the last turn and
   * again after restarts, imports stamp the import time, and cancelled questions or interrupts touch old threads. That is
   * not conversation activity, and it put old or imported chats at the top of the Watch list. A chat's time is the newest
   * message, run start or finish, or live item of its latest run; a chat with none of those keeps its creation time.
   */
  /**
   * One column of the run that decides a chat's status. After a failed turn T3 holds the next queued message back
   * (`queueHeld`) until the user retries. A held message is not running, so the turn before it still decides; counting
   * it showed a failed chat as working for as long as the message stayed held.
   */
  private statusRun(column: "run_id" | "status"): string {
    const held = this.hasRunPayload ? " AND NOT (r.status = 'queued' AND json_extract(r.payload_json, '$.queueHeld') = 1)" : "";
    // A cancelled run says nothing about the chat: a queued message (e.g. a Watch capture) that was cancelled or folded
    // into the running turn must not make that still-running turn look finished.
    const cancelled = " AND r.status NOT IN ('cancelled', 'canceled')";
    return `(SELECT r.${column} FROM orchestration_v2_projection_runs r WHERE r.thread_id = t.thread_id${held}${cancelled} ORDER BY r.ordinal DESC LIMIT 1)`;
  }

  private activityExpression(): string {
    if (!this.hasActivityColumns) return "t.updated_at";
    return `MAX(COALESCE(t.created_at, ''),
      COALESCE((SELECT MAX(COALESCE(r.completed_at, r.requested_at)) FROM orchestration_v2_projection_runs r WHERE r.thread_id = t.thread_id), ''),
      COALESCE((SELECT MAX(m.updated_at) FROM orchestration_v2_projection_messages m WHERE m.thread_id = t.thread_id), ''),
      COALESCE((SELECT MAX(i.updated_at) FROM orchestration_v2_projection_turn_items i
        WHERE i.thread_id = t.thread_id
          AND i.run_id = (SELECT r2.run_id FROM orchestration_v2_projection_runs r2 WHERE r2.thread_id = t.thread_id ORDER BY r2.ordinal DESC LIMIT 1)
          AND i.type NOT IN ('run_interrupt_request', 'run_interrupt_result', 'system_notice')
          AND i.status NOT IN ('cancelled', 'interrupted')), ''))`;
  }

  /**
   * A T3 secret card is waiting on the desktop: the turn's `request_secret` tool call is still open. Each provider names
   * the tool its own way (`mcp__t3-code__request_secret`, `t3-code.request_secret`, `Run mcp_t3-code_request_secret`).
   * Only the latest run counts, and only while it runs, so a call left open by a crashed run never sticks.
   */
  private pendingSecretSql(thread: string): string {
    if (!this.hasCompactionItems) return "0";
    return `(SELECT COUNT(*) FROM orchestration_v2_projection_turn_items i
      WHERE i.thread_id = ${thread} AND i.type = 'dynamic_tool'
        AND i.status NOT IN ('completed', 'failed', 'cancelled', 'interrupted')
        AND json_extract(i.payload_json, '$.toolName') LIKE '%t3-code%request_secret'
        AND i.run_id = (SELECT CASE WHEN r.status = 'running' THEN r.run_id END FROM orchestration_v2_projection_runs r
          WHERE r.thread_id = ${thread} ORDER BY r.ordinal DESC LIMIT 1))`;
  }

  async sessions(): Promise<SessionView[]> {
    const now = this.now();
    if (this.sessionCache !== null && now - this.sessionCache.at < SESSION_CACHE_MS) return this.sessionCache.sessions;
    const db = await this.open();
    const projects = this.projectTitles(db);
    const rows = this.run(() => db.prepare(`
      SELECT t.thread_id AS id, t.project_id, t.title, t.updated_at, t.payload_json, ${this.activityExpression()} AS activity_at,
        ${this.statusRun("status")} AS run_status,
        (SELECT COUNT(*) FROM orchestration_v2_projection_runtime_requests q WHERE q.thread_id = t.thread_id AND q.status = 'pending' AND q.kind = 'user_input') AS pending_user_input,
        (SELECT COUNT(*) FROM orchestration_v2_projection_runtime_requests q WHERE q.thread_id = t.thread_id AND q.status = 'pending' AND q.kind <> 'user_input') AS pending_command,
        ${this.pendingSecretSql("t.thread_id")} AS pending_secret
      FROM orchestration_v2_projection_threads t
      WHERE t.deleted_at IS NULL AND t.archived_at IS NULL
        AND (json_extract(t.payload_json, '$.lineage.relationshipToParent') IS NULL
          OR json_extract(t.payload_json, '$.lineage.relationshipToParent') = 'fork')
      ORDER BY activity_at DESC, t.thread_id LIMIT ${MAX_SESSIONS}`).all() as ThreadRow[], db);
    // Subagent threads stay hidden. A fork is a full conversation the user continues on its own, so it is listed like
    // any other chat; hiding it left the Watch showing only the parent (and the parent's last, possibly failed, run).
    const [manifestNames, instanceNames] = await Promise.all([this.manifestNames(), this.instanceNames()]);
    const activeCompactions = this.hasCompactionItems ? new Set(this.run(() => db.prepare(`
      SELECT i.thread_id FROM orchestration_v2_projection_turn_items i
      JOIN orchestration_v2_projection_runs r ON r.run_id = i.run_id AND r.thread_id = i.thread_id
      WHERE i.type = 'compaction' AND i.status IN ('pending','running','waiting') AND i.node_id LIKE '%:root'
        AND r.status = 'running' AND r.ordinal = (SELECT MAX(r2.ordinal) FROM orchestration_v2_projection_runs r2 WHERE r2.thread_id = i.thread_id)
        AND i.ordinal = (SELECT MAX(i2.ordinal) FROM orchestration_v2_projection_turn_items i2
          WHERE i2.thread_id = i.thread_id AND i2.run_id = i.run_id AND i2.node_id = i.node_id AND i2.type = 'compaction')`).all() as { thread_id: string }[], db).map(row => row.thread_id)) : new Set<string>();
    const sessions = rows
      .filter(row => isSafeT3WireId(toT3Id(row.id)))
      .map(row => ({ ...this.sessionFromRow(row, projects, manifestNames, instanceNames), ...(activeCompactions.has(row.id) ? { compacting: true } : {}) }));
    this.sessionCache = { at: now, sessions };
    return sessions;
  }

  private projectTitles(db: DatabaseSync): Map<string, string> {
    const rows = this.run(() => db.prepare("SELECT project_id, title FROM projection_projects WHERE deleted_at IS NULL").all() as { project_id: string; title: string }[], db);
    return new Map(rows.map(row => [row.project_id, row.title]));
  }

  private sessionFromRow(row: ThreadRow, projects: Map<string, string>, names: Map<string, string>, instances: Map<string, string>): SessionView {
    const selection = parseSelection(row.payload_json);
    const info: T3SessionInfo | undefined = selection === null ? undefined : {
      instanceId: selection.instanceId, provider: instances.get(selection.instanceId) ?? providerLabel(selection.instanceId),
      model: selection.model, modelLabel: modelLabel(selection.model, names), project: projects.get(row.project_id) ?? null,
      effort: selection.effort ?? null,
      runtimeMode: selection.runtimeMode ?? null,
      ...(selection.serviceTier ? { serviceTier: selection.serviceTier } : {}),
    };
    return {
      id: toT3Id(row.id), title: clean(row.title, 300) || "Untitled T3 chat",
      updatedAt: Date.parse(row.activity_at ?? row.updated_at) || 0, status: statusFrom(row.run_status, row.pending_user_input + row.pending_command),
      ownedByWear: false, canAcceptDirectInput: true, watchReady: true, source: "t3",
      // A permission request is waiting: the Watch shows "Approval" instead of "Thinking". T3 never expires a pending request,
      // so this follows T3's own record of what is still unanswered.
      ...(row.pending_command > 0 ? { attention: "approval" as const }
        // An "Input requested" question waits for an answer the same way; the turn is paused, not thinking.
        : row.pending_user_input > 0 ? { attention: "question" as const }
        // A secret card can only be answered on the desktop; without this the Watch says "Thinking" while the turn waits.
        : row.pending_secret > 0 ? { attention: "secret" as const } : {}),
      ...(selection === null ? {} : { model: selection.model, modelProvider: selection.instanceId }),
      ...(info === undefined ? {} : { t3: info }),
    };
  }

  // ---- chat -----------------------------------------------------------------------------------------------------

  noteWatchRequest(id: string, requestId: string): void {
    if (!isSafeT3WireId(requestId)) return;
    const threadId = fromT3Id(id);
    const sent = this.lastSentByThread.get(threadId);
    if (sent?.messageId) this.watchRequestByMessageId.set(sent.messageId, requestId);
    this.watchRequestsByThread.set(threadId, {
      requestId,
      text: sent?.text ?? null,
      messageId: sent?.messageId ?? null,
    });
  }

  private imageRoots(db: DatabaseSync, threadId: string): string[] {
    const row = this.run(() => db.prepare(`
      SELECT p.workspace_root AS root, json_extract(t.payload_json, '$.worktreePath') AS worktree
      FROM orchestration_v2_projection_threads t
      JOIN projection_projects p ON p.project_id = t.project_id AND p.deleted_at IS NULL
      WHERE t.thread_id = ? AND t.deleted_at IS NULL`).get(threadId), db);
    return [row?.root, row?.worktree].filter((path): path is string => typeof path === "string");
  }

  async chatImage(id: string, imageId: string, thumbnail: boolean): Promise<string> {
    if (!isT3Id(id)) throw new T3RequestError("Image unavailable");
    const db = await this.open();
    const threadId = fromT3Id(id);
    const rows = this.run(() => db.prepare(`
      SELECT m.message_id, m.role, json_extract(m.payload_json, '$.text') AS text,
        json_extract(m.payload_json, '$.attachments') AS attachments
      FROM orchestration_v2_projection_messages m
      JOIN orchestration_v2_projection_threads t ON t.thread_id = m.thread_id AND t.deleted_at IS NULL
      WHERE m.thread_id = ? AND m.role IN ('user', 'assistant') AND m.streaming = 0
      ORDER BY m.created_at DESC, m.message_id DESC LIMIT ${MAX_MESSAGES}`).all(threadId) as MessageRow[], db);
    const roots = this.imageRoots(db, threadId);
    for (const row of rows) {
      const match = chatImageCandidates(threadId, row.message_id, row.role, clean(row.text ?? "", MAX_MESSAGE_CHARS),
        row.attachments, this.userdata, roots).find(candidate => candidate.image.id === imageId);
      if (match) return renderChatImage(match, thumbnail);
    }
    throw new T3RequestError("Image unavailable");
  }

  async chatSnapshot(id: string, pairingBinding?: string): Promise<ChatSnapshot> {
    const threadId = fromT3Id(id);
    const db = await this.open();
    const thread = this.run(() => db.prepare(`
      SELECT t.thread_id AS id, t.project_id, t.title, t.updated_at, t.payload_json,
        ${this.statusRun("run_id")} AS latest_run_id,
        ${this.statusRun("status")} AS run_status,
        (SELECT COUNT(*) FROM orchestration_v2_projection_runtime_requests q WHERE q.thread_id = t.thread_id AND q.status = 'pending' AND q.kind = 'user_input') AS pending_user_input,
        (SELECT COUNT(*) FROM orchestration_v2_projection_runtime_requests q WHERE q.thread_id = t.thread_id AND q.status = 'pending' AND q.kind <> 'user_input') AS pending_command,
        ${this.pendingSecretSql("t.thread_id")} AS pending_secret
      FROM orchestration_v2_projection_threads t WHERE t.thread_id = ? AND t.deleted_at IS NULL`).get(threadId) as ThreadRow | undefined, db);
    if (thread === undefined) throw new T3RequestError("This T3 chat is no longer available.");
    const rows = this.run(() => db.prepare(`
      SELECT message_id, run_id, role, streaming, created_at, json_extract(payload_json, '$.text') AS text,
        json_extract(payload_json, '$.attachments') AS attachments
      FROM orchestration_v2_projection_messages WHERE thread_id = ? ORDER BY created_at DESC, message_id DESC LIMIT ${MAX_MESSAGES}`).all(threadId) as MessageRow[], db).reverse();
    // How each user message entered the chat: T3 records "steer" (into the running turn, also after promotion from the
    // queue) on its user_message timeline item, and a queued message's own run stays "queued" until it starts.
    const steered = new Set<string>();
    const queuedRuns = new Set<string>();
    if (this.hasCompactionItems) {
      for (const item of this.run(() => db.prepare(`
        SELECT json_extract(payload_json, '$.messageId') AS message_id FROM orchestration_v2_projection_turn_items
        WHERE thread_id = ? AND type = 'user_message'
          AND json_extract(payload_json, '$.inputIntent') IN ('steer', 'promoted_queued_to_steer')`).all(threadId) as { message_id: string | null }[], db))
        if (item.message_id) steered.add(item.message_id);
    }
    for (const item of this.run(() => db.prepare(`SELECT run_id FROM orchestration_v2_projection_runs WHERE thread_id = ? AND status = 'queued'`)
      .all(threadId) as { run_id: string }[], db)) queuedRuns.add(item.run_id);
    const pendingWatch = this.watchRequestsByThread.get(threadId);
    if (pendingWatch !== undefined) {
      for (let idx = rows.length - 1; idx >= 0; idx -= 1) {
        const row = rows[idx]!;
        if (row.role !== "user") continue;
        const text = clean(row.text ?? "", MAX_MESSAGE_CHARS);
        if (text === "") continue;
        if (row.message_id === pendingWatch.messageId || pendingWatch.text === null || text === pendingWatch.text) {
          this.watchRequestByMessageId.set(row.message_id, pendingWatch.requestId);
          this.watchRequestsByThread.delete(threadId);
          break;
        }
      }
    }
    const imageRoots = this.imageRoots(db, threadId);
    const prepared: Array<{ row: MessageRow; role: "user" | "assistant"; text: string; itemId: string; turnId: string;
      images: import("./t3-chat-media.js").ChatImage[] }> = [];
    const lastAssistantByTurn = new Map<string, string>();
    const hiddenTurns = new Set<string>();
    let currentNullRunTurnId: string | null = null;
    for (const row of rows) {
      const text = clean(row.text ?? "", MAX_MESSAGE_CHARS);
      if (row.role !== "user" && row.role !== "assistant") continue;
      const images = row.streaming ? [] : chatImageCandidates(threadId, row.message_id, row.role, text,
        row.attachments, this.userdata, imageRoots).map(candidate => candidate.image);
      if (!text && !images.length) continue;
      const itemId = safeT3ItemId(row.message_id);
      let turnId: string;
      if (row.run_id !== null) {
        turnId = safeT3ItemId(row.run_id);
        if (row.role === "user") currentNullRunTurnId = null;
      } else if (row.role === "user") {
        turnId = itemId;
        currentNullRunTurnId = itemId;
      } else {
        turnId = currentNullRunTurnId ?? itemId;
      }
      // The setup turn of a chat started with a chosen effort, and its reply, never reach the Watch.
      if (row.role === "user" && text.startsWith(T3_SETUP_MARKER)) hiddenTurns.add(turnId);
      if (hiddenTurns.has(turnId)) continue;
      prepared.push({ row, role: row.role, text, itemId, turnId, images });
      if (row.role === "assistant") lastAssistantByTurn.set(turnId, row.message_id);
    }
    const messages: ChatMessage[] = [];
    const paragraphs: ChatParagraph[] = [];
    // "Input requested" cards, in conversation order: pending ones (answerable on the paired Watch) and answered ones
    // shown with the given answer, from the oldest message on screen onwards.
    const inputs = this.inputRequests(db, threadId, prepared[0]?.row.created_at ?? "");
    const inputMessages = inputs.map(request => ({ at: request.startedAt, messages: this.inputMessages(id, request, pairingBinding) }));
    const renderedPendingInputs = inputs.filter((request, index) => request.pending && inputMessages[index]!.messages.length > 0).length;
    let nextInput = 0;
    const flushInputs = (before: string | null) => {
      while (nextInput < inputMessages.length && (before === null || inputMessages[nextInput]!.at < before)) {
        for (const message of inputMessages[nextInput]!.messages) {
          messages.push(message);
          if (message.role === "assistant") paragraphs.push({ id: message.id, text: message.text, phase: message.phase });
        }
        nextInput += 1;
      }
    };
    for (const { row, role, text, itemId, turnId, images } of prepared) {
      flushInputs(row.created_at);
      const activeLatestRun =
        thread.run_status === "running" &&
        thread.pending_user_input + thread.pending_command === 0 &&
        row.run_id !== null &&
        row.run_id === (thread.latest_run_id ?? null);
      const intermediateInTurn = role === "assistant" && lastAssistantByTurn.get(turnId) !== row.message_id;
      const phase: ChatParagraph["phase"] =
        role === "assistant"
          ? row.streaming || intermediateInTurn || activeLatestRun
            ? "commentary"
            : "final_answer"
          : "unknown";
      const watchRequestId = role === "user" ? this.watchRequestByMessageId.get(row.message_id) : undefined;
      const delivery = role !== "user" ? undefined : steered.has(row.message_id) ? "steer" as const
        : row.run_id !== null && queuedRuns.has(row.run_id) ? "queued" as const : undefined;
      messages.push({
        id: itemId,
        turnId,
        role,
        kind: "message",
        text,
        phase,
        approvalId: null,
        canControl: false,
        resolved: true,
        ...(watchRequestId ? { watchRequestId } : {}),
        ...(delivery ? { delivery } : {}),
        ...(images.length ? { images } : {}),
        // A finished assistant message: the Watch can read it during the turn when its "Read updates" setting is on.
        ...(role === "assistant" && !row.streaming ? { settled: true } : {}),
      });
      if (role === "assistant" && text) paragraphs.push({ id: itemId, text, phase });
    }
    flushInputs(null);
    const approvals = pairingBinding ? await this.commandMessages(id, pairingBinding) : [];
    messages.push(...approvals);
    // The note is a fallback. Actionable approval cards already tell the user what to decide, so the note
    // appears only for pending commands that have no actionable card (for example, non-Gemini providers).
    const actionableCards = approvals.filter(m => m.kind === "permission" && m.canControl).length;
    const waiting = thread.pending_user_input > renderedPendingInputs ? "T3 Code is waiting for your answer. Open T3 Code to reply."
      : thread.pending_command > actionableCards ? "T3 Code is waiting for you to approve a request. Open T3 Code to decide."
      : thread.pending_secret > 0 ? "T3 Code needs a secret on the desktop. Enter it there to continue." : null;
    if (waiting !== null) {
      const note = { id: safeT3ItemId(`t3-note-${threadId}`), text: waiting, phase: "final_answer" as const };
      messages.push({ ...note, turnId: note.id, role: "assistant", kind: "message", approvalId: null, canControl: false, resolved: true });
      paragraphs.push(note);
    }
    const compactions = this.hasCompactionItems ? this.run(() => db.prepare(`
      SELECT turn_item_id, run_id, status, ordinal, json_extract(payload_json, '$.startedAt') AS started_at
      FROM orchestration_v2_projection_turn_items
      WHERE thread_id = ? AND type = 'compaction' AND node_id LIKE '%:root' AND status = 'completed'
      ORDER BY ordinal DESC LIMIT 20`).all(threadId) as {turn_item_id: string; run_id: string | null; status: string; ordinal: number; started_at: string | null}[], db).reverse() : [];
    const compactionSteps = compactions.flatMap(item => {
      if (!item.run_id) return [];
      const turnId = safeT3ItemId(item.run_id);
      const anchor = prepared.filter(entry => entry.turnId === turnId && item.started_at !== null && entry.row.created_at <= item.started_at).at(-1);
      if (!prepared.some(entry => entry.turnId === turnId)) return [];
      return [{ at: item.started_at ?? "", step: { id: safeT3ItemId(item.turn_item_id), turnId, icon: "tool" as const, title: "Compacted session", state: "completed" as const,
        ...(anchor ? { afterMessageId: anchor.itemId } : {}) } as ActivityStep }];
    });
    // Commands, file reads and edits, searches and tools of the visible turns, as the Watch shows them for Codex chats.
    // Only top-level items (no subagent internals), the newest 48 (what the Watch keeps), and only kind and state: no arguments, paths or output.
    // The timeline table is optional (older T3 Code): without it there are simply no steps.
    const tools = !this.hasCompactionItems ? [] : this.run(() => db.prepare(`
      SELECT turn_item_id, run_id, type, status,
        json_extract(payload_json, '$.startedAt') AS started_at,
        json_extract(payload_json, '$.toolName') AS tool_name,
        json_extract(payload_json, '$.exitCode') AS exit_code,
        CASE WHEN type = 'command_execution' THEN substr(json_extract(payload_json, '$.input'), 1, 512) END AS command
      FROM orchestration_v2_projection_turn_items
      WHERE thread_id = ? AND type IN ('command_execution', 'file_change', 'web_search', 'dynamic_tool')
        AND json_extract(payload_json, '$.parentItemId') IS NULL
      ORDER BY COALESCE(json_extract(payload_json, '$.startedAt'), updated_at) DESC LIMIT 48`).all(threadId) as {
        turn_item_id: string; run_id: string | null; type: string; status: string; started_at: string | null;
        tool_name: unknown; exit_code: unknown; command: unknown }[], db).reverse();
    const visibleTurns = new Set(prepared.map(entry => entry.turnId));
    const liveRun = thread.run_status === "running" ? thread.latest_run_id ?? null : null;
    const toolSteps = tools.flatMap(item => {
      if (!item.run_id) return [];
      const turnId = safeT3ItemId(item.run_id);
      if (!visibleTurns.has(turnId)) return [];
      const headline = t3StepHeadline(item.type, { toolName: item.tool_name, command: item.command });
      if (!headline) return [];
      // A step left "running" by a turn that is no longer running stopped without a result.
      const state = item.status === "running" && item.run_id !== liveRun ? "stopped" as const : activityState({ status: item.status, exitCode: item.exit_code });
      const anchor = prepared.filter(entry => entry.turnId === turnId && item.started_at !== null && entry.row.created_at <= item.started_at).at(-1);
      return [{ at: item.started_at ?? "", step: { id: safeT3ItemId(item.turn_item_id), turnId, icon: headline.icon, title: t3StepTitle(headline, state), state,
        ...(anchor ? { afterMessageId: anchor.itemId } : {}) } as ActivityStep }];
    });
    const activitySteps = [...compactionSteps, ...toolSteps].sort((a, b) => a.at < b.at ? -1 : a.at > b.at ? 1 : 0).slice(-48).map(entry => entry.step);
    const compacting = thread.run_status === "running" && this.hasCompactionItems ? this.run(() => db.prepare(`
      SELECT status FROM orchestration_v2_projection_turn_items WHERE thread_id = ? AND run_id = ? AND node_id LIKE '%:root' AND type = 'compaction'
      ORDER BY ordinal DESC LIMIT 1`).get(threadId, thread.latest_run_id ?? "") as {status: string} | undefined, db) : undefined;
    return {
      threadId: id, title: clean(thread.title, 300) || "Untitled T3 chat",
      status: statusFrom(thread.run_status, thread.pending_user_input + thread.pending_command), messages, paragraphs, activitySteps,
      ...(["pending", "running", "waiting"].includes(compacting?.status ?? "") ? { compacting: true } : {}),
    };
  }

  private async pendingCommands(id: string): Promise<PendingCommand[]> {
    const db = await this.open(), threadId = fromT3Id(id);
    try {
      // One SQLite snapshot binds request, active run/turn/session and current provider instance.
      db.exec("BEGIN");
      try {
        const requests = db.prepare(`SELECT q.payload_json, json_extract(pt.payload_json,'$.nativeThreadRef.nativeId') AS native_session FROM orchestration_v2_projection_runtime_requests q
          JOIN orchestration_v2_projection_threads t ON t.thread_id=q.thread_id
          JOIN orchestration_v2_projection_provider_turns v ON v.provider_turn_id=q.provider_turn_id AND v.thread_id=q.thread_id
          JOIN orchestration_v2_projection_provider_threads pt ON pt.provider_thread_id=v.provider_thread_id AND pt.thread_id=q.thread_id
          JOIN orchestration_v2_projection_provider_sessions p ON p.provider_session_id=json_extract(q.payload_json,'$.responseCapability.providerSessionId')
          WHERE q.thread_id=? AND q.status='pending' AND q.kind='command'
          AND t.deleted_at IS NULL AND t.archived_at IS NULL AND v.status IN ('running','waiting')
          AND json_extract(pt.payload_json,'$.providerSessionId')=p.provider_session_id AND p.thread_id=q.thread_id AND p.driver='antigravity' AND p.status IN ('ready','running')
          AND p.provider_instance_id=json_extract(t.payload_json,'$.modelSelection.instanceId') LIMIT 21`).all(threadId) as {payload_json: string; native_session: string}[];
        // Codex shares ONE provider session across its chats, so that session's own thread_id is not the chat's (Claude's session is per chat). The chat is bound
        // through its provider thread instead, and the request must belong to this chat's currently selected Codex instance.
        const codexRequests = db.prepare(`SELECT q.payload_json FROM orchestration_v2_projection_runtime_requests q
          JOIN orchestration_v2_projection_threads t ON t.thread_id=q.thread_id
          JOIN orchestration_v2_projection_provider_turns v ON v.provider_turn_id=q.provider_turn_id AND v.thread_id=q.thread_id
          JOIN orchestration_v2_projection_provider_threads pt ON pt.provider_thread_id=v.provider_thread_id AND pt.thread_id=q.thread_id
          JOIN orchestration_v2_projection_provider_sessions p ON p.provider_session_id=json_extract(q.payload_json,'$.responseCapability.providerSessionId')
          WHERE q.thread_id=? AND q.status='pending' AND q.kind IN ('command','mcp-elicitation')
          AND t.deleted_at IS NULL AND t.archived_at IS NULL AND v.status IN ('running','waiting')
          AND json_extract(pt.payload_json,'$.providerSessionId')=p.provider_session_id AND p.status IN ('ready','running')
          AND (p.driver='codex' OR (p.driver='claudeAgent' AND p.thread_id=q.thread_id AND q.kind='command'))
          AND p.provider_instance_id=json_extract(t.payload_json,'$.modelSelection.instanceId') LIMIT 21`).all(threadId) as {payload_json: string}[];
        if (requests.length > 20 && codexRequests.length > 20) return [];
        const items = db.prepare(`SELECT i.payload_json FROM orchestration_v2_projection_turn_items i
          JOIN orchestration_v2_projection_runs r ON r.run_id=i.run_id AND r.thread_id=i.thread_id
          WHERE i.thread_id=? AND r.status='running' AND i.type IN ('approval_request','command_execution')
          ORDER BY i.ordinal DESC LIMIT 200`).all(threadId) as {payload_json: string}[];
        const codexCards = codexRequests.length > 20 ? [] : codexRequests.flatMap(r => {
          const p = pendingCodexRequest(threadId, r.payload_json, items.map(i => i.payload_json), this.now());
          return p ? [p] : [];
        });
        const antigravityCards = requests.length > 20 ? [] : requests.flatMap(r => {
          const p = pendingCommand(threadId, r.payload_json, items.map(i => i.payload_json), this.now());
          if (!p) return [];
          try {
            const request = parse(r.payload_json), native = request?.nativeRequestRef as {nativeId?: unknown};
            const w = parse(readFileSync(join(this.home, ".agentic-wear", "antigravity-command-capture", `${digest([r.native_session, native?.nativeId])}.json`), "utf8"));
            if (!w || w.version !== 1 || w.sessionId !== r.native_session || w.nativeId !== native?.nativeId ||
                typeof w.command !== "string" || w.command.trim() !== p.command || typeof w.cwd !== "string" || !w.cwd.startsWith("/") ||
                typeof w.epoch !== "string" || typeof w.pid !== "number" || !Number.isSafeInteger(w.pid) || w.pid <= 0 ||
                typeof w.heartbeat !== "number" || this.now()-w.heartbeat > 5000 || w.heartbeat > this.now()+5000 ||
                typeof w.createdAt !== "number" || Math.abs(w.createdAt-(p.expiresAt-120000))>5000) return [];
            process.kill(w.pid, 0);
            return [{ ...p, command:w.command, identity:digest([p.identity,w.epoch,w.command,w.cwd]),
              detail:`Antigravity — allow this command once or deny.\nDirectory: ${w.cwd}\nCommand (complete):\n${w.command}\n— End of command —` }];
          } catch { return []; }
        });
        return [...antigravityCards, ...codexCards];
      } finally { db.exec("ROLLBACK"); }
    } catch { return []; }
  }

  private claimKey(id: string, command: PendingCommand): string { return digest([id, command.requestId]); }

  /**
   * T3 "Input requested" cards from `since` on, plus every pending one. A card links its request (runtime_requests) to the
   * question item T3 shows (turn_items `user_input_request`). Older T3 layouts without these columns have none.
   */
  private inputRequests(db: DatabaseSync, threadId: string, since: string): T3InputRequest[] {
    let rows: { run_id: string | null; item: string; status: string; request: string }[];
    try {
      rows = db.prepare(`SELECT i.run_id, i.payload_json AS item, q.status, q.payload_json AS request
        FROM orchestration_v2_projection_turn_items i
        JOIN orchestration_v2_projection_runtime_requests q ON q.thread_id = i.thread_id AND q.kind = 'user_input'
          AND json_extract(q.payload_json, '$.id') = json_extract(i.payload_json, '$.requestId')
        WHERE i.thread_id = ? AND i.type = 'user_input_request'
          AND (q.status = 'pending' OR json_extract(i.payload_json, '$.startedAt') >= ?)
        ORDER BY json_extract(i.payload_json, '$.startedAt'), i.ordinal LIMIT 40`).all(threadId, since) as typeof rows;
    } catch { return []; }
    return rows.flatMap(row => {
      const item = parse(row.item), request = parse(row.request);
      const requestId = item?.requestId, startedAt = item?.startedAt;
      if (!item || !request || typeof requestId !== "string" || requestId !== request.id || typeof startedAt !== "string") return [];
      const questions = (Array.isArray(item.questions) ? item.questions : []).flatMap((raw): T3InputQuestion[] => {
        const q = raw as Record<string, unknown> | null;
        const text = (value: unknown, max: number) => typeof value === "string" ? clean(value, max) : "";
        const qid = typeof q?.id === "string" ? q.id : "", question = text(q?.question, 600), header = text(q?.header, 60);
        if (!qid || !question) return [];
        const options = (Array.isArray(q!.options) ? q!.options : []).flatMap((option): T3InputOption[] => {
          const o = option as Record<string, unknown> | null, label = text(o?.label, 120);
          if (!label) return [];
          return [{ label, description: text(o?.description, 240), ...(typeof o?.value === "string" ? { value: o.value } : {}) }];
        });
        return [{ id: qid, header, question, options, multiSelect: q!.multiSelect === true, allowCustomAnswer: q!.allowCustomAnswer !== false }];
      });
      if (questions.length === 0) return [];
      const capability = (request.responseCapability as { type?: unknown } | undefined)?.type;
      const answers = request.answers && typeof request.answers === "object" && !Array.isArray(request.answers)
        ? request.answers as Record<string, unknown> : null;
      return [{ requestId, runId: row.run_id, startedAt, pending: row.status === "pending",
        mode: item.responseMode === "message" || capability === "message" ? "message" as const : "live" as const, questions, answers }];
    });
  }

  /**
   * One message per question. Pending: an answer card, only for the paired Watch, until it is answered there. Answered:
   * the question, then the answer as the user's message, unless T3 posts that message itself ("message" requests).
   */
  private inputMessages(id: string, request: T3InputRequest, binding: string | undefined): ChatMessage[] {
    const given = this.watchInputAnswers.get(digest([id, request.requestId]));
    let consumed = true;
    try { consumed = this.approvalLedger.has(digest(["user-input", id, request.requestId])); } catch { /* storage failure disables answering */ }
    if (request.pending && !binding) return [];
    const turnId = safeT3ItemId(request.runId ?? `t3-input:${request.requestId}`);
    const messages: ChatMessage[] = [];
    for (const question of request.questions) {
      const answer = request.pending ? given?.answers.get(question.id) : request.answers?.[question.id];
      const answered = answer !== undefined && answer !== null;
      const view: QuestionView = {
        title: question.question, options: question.options.map(o => o.label),
        ...(question.options.some(o => o.description && o.description !== o.label) ? { details: question.options.map(o => o.description === o.label ? "" : o.description) } : {}),
        ...(question.header ? { header: question.header } : {}), ...(question.allowCustomAnswer ? {} : { ownWords: false as const }),
      };
      let questionItemId: string | undefined;
      if (request.pending && !answered && !consumed && binding) {
        questionItemId = `t3-input:${digest([this.approvalEpoch, binding, id, request.requestId, question.id]).slice(0, 48)}`;
        this.offeredInputs.set(questionItemId, { threadId: id, binding, requestId: request.requestId, questionId: question.id });
      }
      messages.push({ id: safeT3ItemId(`t3-input:${request.requestId}:${question.id}`), turnId, role: "assistant", kind: "message",
        text: question.question, phase: "commentary", approvalId: null, canControl: false, resolved: true, questions: [view],
        ...(questionItemId ? { questionItemId } : {}), ...(answered || !request.pending ? { answered: true } : {}) });
      if (!answered || (!request.pending && request.mode === "message")) continue;
      const shown = (Array.isArray(answer) ? answer : [answer]).map(value => {
        const option = question.options.find(o => (o.value ?? o.label) === value);
        return option ? option.label : clean(String(value), MAX_MESSAGE_CHARS);
      }).join(", ");
      const watchRequestId = given?.watch.get(question.id);
      messages.push({ id: safeT3ItemId(`t3-answer:${request.requestId}:${question.id}`), turnId, role: "user", kind: "message",
        text: quotedAnswer(question.question, shown), phase: "unknown", approvalId: null, canControl: false, resolved: true,
        ...(watchRequestId ? { watchRequestId } : {}) });
    }
    return messages;
  }

  /**
   * The Watch answers one question of a pending card. Answers are kept until every question of the card has one; then
   * they go to T3 together, once ("runtime-request.respond", as T3's own card sends them). Never replayed.
   */
  async answerUserInput(id: string, token: string, answer: string, binding: string, watchRequestId: string):
    Promise<{ state: "saved"; remaining: number } | { state: "accepted" | "uncertain" }> {
    const offer = this.offeredInputs.get(token);
    if (!offer || offer.threadId !== id || offer.binding !== binding)
      throw new T3RequestError("This question is no longer open on the Watch. Answer it in T3 Code.");
    const request = this.inputRequests(await this.open(), fromT3Id(id), "\uffff").find(r => r.requestId === offer.requestId && r.pending);
    const question = request?.questions.find(q => q.id === offer.questionId);
    if (!request || !question) throw new T3RequestError("This question was already answered or withdrawn. Check T3 Code.");
    const text = answer.trim(), option = question.options.find(o => o.label === text);
    if (!option && !question.allowCustomAnswer) throw new T3RequestError("Choose one of the listed answers for this question.");
    const value = option ? option.value ?? option.label : text;
    const key = digest([id, request.requestId]);
    const given = this.watchInputAnswers.get(key) ?? { answers: new Map<string, string | string[]>(), watch: new Map<string, string>(), sent: false };
    if (given.sent || given.answers.has(question.id)) throw new T3RequestError("This question was already answered on the Watch.");
    given.answers.set(question.id, question.multiSelect ? [value] : value);
    given.watch.set(question.id, watchRequestId);
    this.watchInputAnswers.delete(key); this.watchInputAnswers.set(key, given);
    while (this.watchInputAnswers.size > 200) this.watchInputAnswers.delete(this.watchInputAnswers.keys().next().value!);
    this.offeredInputs.delete(token);
    const remaining = request.questions.filter(q => !given.answers.has(q.id)).length;
    if (remaining > 0) return { state: "saved", remaining };
    // Synchronous unique commit, as for command decisions: concurrent taps and a restart can never send twice.
    if (!this.approvalLedger.claim(digest(["user-input", id, request.requestId]), this.now()))
      throw new T3RequestError("These answers were already sent once. Check T3 Code; they will not be sent again.");
    given.sent = true;
    // T3 posts a "message" card's answers into the chat itself; that message is this Watch request's echo.
    if (request.mode === "message") this.watchRequestByMessageId.set(`async-answer:${request.requestId}`, watchRequestId);
    try {
      await this.dispatchCommand({ type: "runtime-request.respond", commandId: randomUUID(), threadId: fromT3Id(id),
        requestId: request.requestId, answers: Object.fromEntries(given.answers) });
    } catch { return { state: "uncertain" }; /* The dispatch or its acknowledgement may have been lost. Never replay. */ }
    return { state: "accepted" };
  }

  private async commandMessages(id: string, binding: string): Promise<ChatMessage[]> {
    for (const [token, offer] of this.offeredApprovals) if (offer.command.expiresAt <= this.now()) this.offeredApprovals.delete(token);
    const messages: ChatMessage[] = [];
    for (const command of await this.pendingCommands(id)) {
      const token = `t3-approval:${digest([this.approvalEpoch, binding, id, command.identity])}`;
      let consumed = true;
      try { consumed = this.approvalLedger.has(this.claimKey(id, command)); } catch { /* storage failure disables controls */ }
      if (!consumed) this.offeredApprovals.set(token, { threadId: id, binding, command });
      messages.push({ id: token, turnId: safeT3ItemId(command.turnId), role: "assistant", kind: "permission",
        text: command.detail, phase: "unknown", approvalId: token, canControl: !consumed, resolved: false,
        approvalState: consumed ? "uncertain" : "pending",
        ...(!consumed && command.grants.length > 0 ? { approvalGrants: command.grants } : {}),
        ...(command.title === undefined ? {} : { approvalTitle: command.title }),
        ...(command.source === undefined ? {} : { approvalSource: command.source }) });
    }
    return messages;
  }

  /**
   * `grant` turns an allow into T3's "this session" or "always" decision. It is accepted only with an allow, only if the
   * card offered it AND T3 still lists it on the live request, and it is checked before the one-time claim is spent.
   */
  async respondToCommand(id: string, token: string, decision: "accept" | "decline", binding: string, grant?: ApprovalGrant): Promise<"accepted" | "uncertain"> {
    const offer = this.offeredApprovals.get(token);
    if (!["accept", "decline"].includes(decision) || (grant !== undefined && (decision !== "accept" || !["session", "always"].includes(grant))) ||
        !offer || offer.threadId !== id || offer.binding !== binding || offer.command.expiresAt <= this.now())
      throw new T3RequestError("This request is no longer available to the Watch; it may have expired or changed. Review it in T3 Code.");
    const current = (await this.pendingCommands(id)).find(c => c.identity === offer.command.identity);
    if (!current) throw new T3RequestError("This request changed or expired. Review it in T3 Code.");
    // `current` was matched by identity, which covers the listed choices, so a choice T3 withdrew already shows up as "changed" above.
    if (grant !== undefined && !current.grants.includes(grant))
      throw new T3RequestError("T3 does not offer that choice for this request. Allow it once, or review it in T3 Code.");
    const t3Decision = decision === "decline" ? "decline" : grant === "session" ? "acceptForSession" : grant === "always" ? "acceptAlways" : "accept";
    // Synchronous unique commit closes concurrent decision and process-restart replay races.
    if (!this.approvalLedger.claim(this.claimKey(id, current), this.now()))
      throw new T3RequestError("This decision was already attempted. Check T3 Code; it will not be sent again.");
    this.offeredApprovals.delete(token);
    try { await this.dispatchCommand({ type: "runtime-request.respond", commandId: randomUUID(), threadId: fromT3Id(id), requestId: current.requestId, decision: t3Decision }); }
    catch { return "uncertain"; /* Dispatch or native acknowledgement may have been lost. Never replay. */ }
    // "accepted" means T3 answered the dispatch with Success. It is not proof the provider received it, and the Watch says so.
    return "accepted";
  }

  /** Built-in drivers are their own instance ids; extra instances (for example a second Codex account) use their driver. */
  private async driverOf(instanceId: string): Promise<string | null> {
    if (DRIVER_ORDER.includes(instanceId)) return instanceId;
    return (await this.extraInstances()).find(p => p.instanceId === instanceId)?.driver ?? null;
  }

  private async runtimeModes(instanceId: string, driverHint?: string): Promise<string[]> {
    if (!isSafeT3WireId(instanceId)) return [];
    const driver = driverHint ?? await this.driverOf(instanceId);
    if (driver !== "antigravity") return [...(DRIVER_RUNTIME_MODES[driver ?? ""] ?? [])];
    try {
      const cache = parse(await readFile(join(this.home, ".t3", "caches", `${instanceId}.json`), "utf8"));
      if (cache?.instanceId !== instanceId || cache.driver !== "antigravity" || !Array.isArray(cache.supportedRuntimeModes)) return [];
      return ANTIGRAVITY_RUNTIME_MODES.filter(m => (cache.supportedRuntimeModes as unknown[]).includes(m));
    } catch { return []; }
  }

  /** A permission-only action never sends content or reapplies a saved model/effort draft. */
  async setPermissionMode(id: string, instanceId: string, mode: NonNullable<T3Selection["runtimeMode"]>, expectedMode: string): Promise<void> {
    if (!isT3Id(id)) throw new T3RequestError("Choose an existing T3 chat.");
    const db = await this.open();
    const row = db.prepare("SELECT payload_json FROM orchestration_v2_projection_threads WHERE thread_id=? AND deleted_at IS NULL AND archived_at IS NULL").get(fromT3Id(id)) as {payload_json: string} | undefined;
    const current = row && parseSelection(row.payload_json);
    if (!current || current.instanceId !== instanceId || current.runtimeMode !== expectedMode)
      throw new T3RequestError("This chat's permissions or provider changed. Refresh before choosing again.");
    if (!(await this.runtimeModes(instanceId)).includes(mode)) throw new T3RequestError("That permission mode is unavailable.");
    await this.configureRuntimeMode(id, { ...current, runtimeMode: mode }, true);
    this.sessionCache = null;
  }

  private async configureRuntimeMode(id: string, selection: T3Selection, explicit = false): Promise<void> {
    if (!selection.runtimeMode) return;
    if (!(await this.runtimeModes(selection.instanceId)).includes(selection.runtimeMode))
      throw new T3RequestError("That permission mode is unavailable. Refresh the picker; your draft is kept.");
    const db = await this.open(), threadId = fromT3Id(id);
    const read = () => parse((db.prepare("SELECT payload_json FROM orchestration_v2_projection_threads WHERE thread_id=? AND deleted_at IS NULL AND archived_at IS NULL").get(threadId) as {payload_json: string} | undefined)?.payload_json ?? "");
    if (read()?.runtimeMode === selection.runtimeMode) return;
    if (!explicit && db.prepare("SELECT 1 FROM orchestration_v2_projection_runs WHERE thread_id=? AND status IN ('running','queued')").get(threadId))
      throw new T3RequestError("Wait for this T3 turn to finish before changing permissions. Your draft is kept.");
    await this.dispatchCommand({ type: "thread.runtime-mode.set", commandId: randomUUID(), threadId, runtimeMode: selection.runtimeMode });
    for (let i = 0; i < 10; i++) { if (read()?.runtimeMode === selection.runtimeMode) return; await this.sleep(100); }
    throw new T3RequestError("T3 has not confirmed the permission mode. Your message was not sent; check T3 Code.");
  }

  /** Cheap change marker for polling a watched chat; equal strings mean nothing new to send. */
  async fingerprint(id: string): Promise<string> {
    const threadId = fromT3Id(id);
    const db = await this.open();
    const row = this.run(() => db.prepare(`
      SELECT (SELECT updated_at FROM orchestration_v2_projection_threads WHERE thread_id = ?1) AS t,
        (SELECT COALESCE(MAX(updated_at), '') || ':' || COUNT(*) || ':' || COALESCE(SUM(streaming), 0) || ':' || COALESCE(SUM(LENGTH(payload_json)), 0) FROM orchestration_v2_projection_messages WHERE thread_id = ?1) AS m,
        (SELECT status FROM orchestration_v2_projection_runs WHERE thread_id = ?1 ORDER BY ordinal DESC LIMIT 1) AS r,
        (SELECT COUNT(*) FROM orchestration_v2_projection_runtime_requests WHERE thread_id = ?1 AND status = 'pending') AS q,
        ${this.pendingSecretSql("?1")} AS s`).get(threadId) as Record<string, unknown>, db);
    const compaction = this.hasCompactionItems ? this.run(() => db.prepare(`SELECT COALESCE(MAX(updated_at), '') || ':' || COUNT(*) AS marker
      FROM orchestration_v2_projection_turn_items WHERE thread_id = ? AND type = 'compaction' AND node_id LIKE '%:root'`).get(threadId) as {marker: string}, db).marker : "";
    // Tool steps start and finish without touching messages or runs; their own marker makes step-only changes visible.
    const steps = this.hasCompactionItems ? this.run(() => db.prepare(`SELECT COALESCE(MAX(updated_at), '') || ':' || COUNT(*) AS marker
      FROM orchestration_v2_projection_turn_items WHERE thread_id = ? AND type IN ('command_execution', 'file_change', 'web_search', 'dynamic_tool')`).get(threadId) as {marker: string}, db).marker : "";
    // A pushed snapshot and its following inventory must observe the same current T3 state.
    this.sessionCache = null;
    return JSON.stringify({ ...row, compaction, steps });
  }

  // ---- catalog ---------------------------------------------------------------------------------------------------

  private async manifestNames(): Promise<Map<string, string>> {
    const manifest = await this.readManifest();
    const names = new Map<string, string>();
    for (const provider of Object.values(manifest)) for (const model of provider) names.set(model.slug, model.name);
    return names;
  }

  private async readManifest(): Promise<Record<string, { slug: string; name: string; status: string }[]>> {
    try {
      const parsed = JSON.parse(await readFile(join(this.userdata, "model-manifest.json"), "utf8")) as
        { manifest?: { providers?: Record<string, { models?: { slug?: unknown; name?: unknown; status?: unknown }[] }> } };
      const out: Record<string, { slug: string; name: string; status: string }[]> = {};
      for (const [driver, provider] of Object.entries(parsed.manifest?.providers ?? {})) {
        out[driver] = (provider.models ?? []).flatMap(model => typeof model.slug === "string" && typeof model.name === "string"
          ? [{ slug: model.slug, name: model.name, status: typeof model.status === "string" ? model.status : "current" }] : []);
      }
      return out;
    } catch { return {}; }
  }

  /** Display names you gave extra provider instances in T3 (for example a second Codex account). */
  private async instanceNames(): Promise<Map<string, string>> {
    try {
      const parsed = JSON.parse(await readFile(join(this.userdata, "settings.json"), "utf8")) as { providerInstances?: Record<string, { displayName?: unknown }> };
      return new Map(Object.entries(parsed.providerInstances ?? {}).flatMap(([id, value]) =>
        typeof value?.displayName === "string" && value.displayName.trim() !== "" ? [[id, clean(value.displayName, 32)] as const] : []));
    } catch { return new Map(); }
  }

  /** Extra provider instances from T3's settings whose driver the Watch supports, in settings order. */
  private async extraInstances(): Promise<{ instanceId: string; driver: string; label: string }[]> {
    try {
      const parsed = JSON.parse(await readFile(join(this.userdata, "settings.json"), "utf8")) as { providerInstances?: Record<string, { driver?: unknown; displayName?: unknown }> };
      return Object.entries(parsed.providerInstances ?? {}).flatMap(([id, value]) => {
        const driver = typeof value?.driver === "string" ? value.driver : null;
        if (driver === null || !DRIVER_ORDER.includes(driver) || DRIVER_ORDER.includes(id) || !isSafeSlug(id)) return [];
        const name = typeof value.displayName === "string" ? clean(value.displayName, 32) : "";
        return [{ instanceId: id, driver, label: name !== "" ? name : `${DRIVER_LABELS[driver] ?? driver} (${id})` }];
      });
    } catch { return []; }
  }

  private async favorites(): Promise<{ provider: string; model: string }[]> {
    try {
      const parsed = JSON.parse(await readFile(join(this.userdata, "settings.json"), "utf8")) as { favorites?: { provider?: unknown; model?: unknown }[] };
      return (parsed.favorites ?? []).flatMap(item => typeof item.provider === "string" && typeof item.model === "string"
        ? [{ provider: item.provider, model: item.model }] : []);
    } catch { return []; }
  }

  /** Antigravity 1.4's native catalog, scoped to the selected account instance. Never fall back to manifest aliases. */
  private async antigravityModels(instanceId: string): Promise<T3Model[] | null> {
    if (!isSafeT3WireId(instanceId)) return null;
    const extra = await this.extraInstances();
    const isAntigravity = instanceId === "antigravity" || extra.some(p => p.instanceId === instanceId && p.driver === "antigravity");
    if (!isAntigravity) return null;
    try {
      const cache = JSON.parse(await readFile(join(this.home, ".t3", "caches", `${instanceId}.json`), "utf8"));
      if (cache.instanceId !== instanceId || cache.driver !== "antigravity" || cache.enabled !== true || cache.status !== "ready" || !Array.isArray(cache.models)) return [];
      const reasoning = await this.reasoningOptions(instanceId);
      return cache.models.flatMap((m: {slug?: unknown; name?: unknown}) => typeof m.slug === "string" && isSafeSlug(m.slug)
        ? [{ model: m.slug, label: typeof m.name === "string" ? clean(m.name, 80) : m.slug, reasoningEfforts: reasoning.get(m.slug) ?? [] }] : []);
    } catch { return []; }
  }

  /** Convert only an exact advertised legacy family/level pair. This is an encoding change, never a model fallback. */
  private async nativeSelection(selection: T3Selection): Promise<T3Selection> {
    const models = await this.antigravityModels(selection.instanceId);
    if (models === null) return selection;
    let model = models.find(m => m.model === selection.model);
    let effort = selection.effort;
    if (!model) {
      const match = /^(.*)-(low|medium|high)$/.exec(selection.model);
      model = match ? models.find(m => m.model === match[1] && m.reasoningEfforts?.includes(match[2]!)) : undefined;
      if (model) effort ??= match![2];
    }
    if (!model) throw new T3RequestError("That T3 model is not available. Nothing was sent; your draft is kept.");
    if (effort && !model.reasoningEfforts?.includes(effort))
      throw new T3RequestError("That reasoning effort is no longer available for this model. Refresh the picker; your draft is kept.");
    return { ...selection, model: model.model, ...(effort ? { effort } : {}) };
  }

  /** Read only the model options from T3's provider capability cache. */
  private async reasoningOptions(instanceId: string): Promise<Map<string, string[]>> {
    if (!isSafeT3WireId(instanceId)) return new Map();
    try {
      const cache = JSON.parse(await readFile(join(this.home, ".t3", "caches", `${instanceId}.json`), "utf8")) as {
        instanceId?: unknown; models?: Array<{ slug?: unknown; capabilities?: { optionDescriptors?: Array<{ id?: unknown; type?: unknown; options?: Array<{ id?: unknown }> }> } }>;
      };
      if (cache.instanceId !== instanceId || !Array.isArray(cache.models)) return new Map();
      return new Map(cache.models.flatMap(model => {
        if (typeof model.slug !== "string" || !isSafeSlug(model.slug)) return [];
        const descriptor = model.capabilities?.optionDescriptors?.find(item =>
          item.type === "select" && (item.id === "reasoningEffort" || item.id === "effort" || item.id === "thinking_level" || item.id === "thought_level"));
        if (!Array.isArray(descriptor?.options)) return [];
        const efforts = [...new Set(descriptor.options.flatMap(option =>
          typeof option.id === "string" && isSafeSlug(option.id) ? [option.id] : []))].slice(0, 8);
        return efforts.length ? [[model.slug, efforts] as const] : [];
      }));
    } catch { return new Map(); }
  }

  /** Use the exact speed options advertised by this Codex instance and model. */
  private async codexSpeedModels(instanceId: string): Promise<Set<string>> {
    if (!isSafeT3WireId(instanceId)) return new Set();
    try {
      const cache = JSON.parse(await readFile(join(this.home, ".t3", "caches", `${instanceId}.json`), "utf8")) as {
        instanceId?: unknown; models?: Array<{ slug?: unknown; capabilities?: { optionDescriptors?: Array<{ id?: unknown; type?: unknown; options?: Array<{ id?: unknown }> }> } }>;
      };
      if (cache.instanceId !== instanceId || !Array.isArray(cache.models)) return new Set();
      return new Set(cache.models.flatMap(model => {
        const options = model.capabilities?.optionDescriptors?.find(item => item.id === "serviceTier" && item.type === "select")?.options;
        return typeof model.slug === "string" && isSafeSlug(model.slug) && Array.isArray(options) &&
          options.some(item => item.id === "default") && options.some(item => item.id === "priority") ? [model.slug] : [];
      }));
    } catch { return new Set(); }
  }

  /** Returns the option key Antigravity expects ("thought_level" in 1.5+, "thinking_level" in 1.4). */
  private async antigravityEffortKey(instanceId: string, modelSlug: string): Promise<"thought_level" | "thinking_level"> {
    if (!isSafeT3WireId(instanceId)) return "thought_level";
    try {
      const cache = JSON.parse(await readFile(join(this.home, ".t3", "caches", `${instanceId}.json`), "utf8")) as {
        instanceId?: unknown;
        models?: Array<{ slug?: unknown; capabilities?: { optionDescriptors?: Array<{ id?: unknown; type?: unknown }> } }>;
      };
      if (cache.instanceId !== instanceId || !Array.isArray(cache.models)) return "thought_level";
      const match = cache.models.find(m => m.slug === modelSlug);
      const matchDescriptor = match?.capabilities?.optionDescriptors?.find(d => d.type === "select" && (d.id === "thought_level" || d.id === "thinking_level"));
      if (matchDescriptor?.id === "thought_level") return "thought_level";
      if (matchDescriptor?.id === "thinking_level") return "thinking_level";
      const anyThought = cache.models.some(m => m.capabilities?.optionDescriptors?.some(d => d.type === "select" && d.id === "thought_level"));
      if (anyThought) return "thought_level";
      const anyThinking = cache.models.some(m => m.capabilities?.optionDescriptors?.some(d => d.type === "select" && d.id === "thinking_level"));
      return anyThinking ? "thinking_level" : "thought_level";
    } catch {
      return "thought_level";
    }
  }

  /** Models for new chats, using the native Antigravity catalog and per-model reasoning options. */
  async catalog(defaultCwd?: string): Promise<T3Catalog> {
    const now = this.now();
    if (this.catalogCache !== null && now - this.catalogCache.at < CATALOG_CACHE_MS) return this.catalogCache.catalog;
    const db = await this.open();
    const [manifest, favorites] = await Promise.all([this.readManifest(), this.favorites()]);
    const used = this.run(() => db.prepare(`
      SELECT json_extract(payload_json, '$.modelSelection.instanceId') AS instance, json_extract(payload_json, '$.modelSelection.model') AS model, COUNT(*) AS n
      FROM orchestration_v2_projection_threads WHERE deleted_at IS NULL AND archived_at IS NULL GROUP BY 1, 2 ORDER BY n DESC`).all() as { instance: string | null; model: string | null; n: number }[], db);
    const names = new Map<string, string>();
    const legacy = new Set<string>();
    for (const models of Object.values(manifest)) for (const model of models) {
      names.set(model.slug, model.name);
      if (model.status === "legacy") legacy.add(model.slug);
    }
    const providers: T3Provider[] = [];
    // The three built-in providers first, then any extra provider instance you added in T3 (for example a second Codex account).
    const targets = [
      ...DRIVER_ORDER.map(driver => ({ instanceId: driver, driver, label: DRIVER_LABELS[driver] ?? driver })),
      ...await this.extraInstances(),
    ];
    for (const { instanceId, driver, label } of targets) {
      const nativeModels = await this.antigravityModels(instanceId);
      if (nativeModels !== null) {
        if (nativeModels.length) providers.push({ instanceId, label, driver, models: nativeModels.slice(0, MAX_MODELS_PER_PROVIDER), runtimeModes: await this.runtimeModes(instanceId, driver) });
        continue;
      }
      const [reasoning, speed] = await Promise.all([this.reasoningOptions(instanceId),
        driver === "codex" ? this.codexSpeedModels(instanceId) : new Set<string>()]);
      const slugs: string[] = [];
      const add = (slug: string) => { if (!slugs.includes(slug)) slugs.push(slug); };
      for (const favorite of favorites) if (favorite.provider === instanceId && !legacy.has(favorite.model)) add(favorite.model);
      for (const model of manifest[driver] ?? []) if (model.status === "current") add(model.slug);
      // In-use models without a slash only: slash slugs are provider-specific aliases that must be favourited to appear.
      for (const row of used) if (row.instance === instanceId && row.model && !row.model.includes("/") && !legacy.has(row.model)) add(row.model);
      const list = slugs.filter(isSafeSlug).slice(0, MAX_MODELS_PER_PROVIDER).map(model => ({ model, label: modelLabel(model, names),
        ...(reasoning.has(model) ? { reasoningEfforts: reasoning.get(model)! } : {}), ...(speed.has(model) ? { codexSpeed: true } : {}) }));
      if (list.length > 0) providers.push({ instanceId, label, driver, models: list, runtimeModes: await this.runtimeModes(instanceId, driver) });
    }
    const catalog: T3Catalog = { providers, project: this.defaultProject(db, defaultCwd), projects: this.projectList(db) };
    this.catalogCache = { at: now, catalog };
    return catalog;
  }

  /** Every real project, most recently active first, for choosing where a new chat starts. */
  private projectList(db: DatabaseSync): T3Project[] {
    const rows = this.run(() => db.prepare(`
      SELECT p.project_id AS id, p.title
      FROM projection_projects p WHERE p.deleted_at IS NULL AND p.archived_at IS NULL
      ORDER BY COALESCE((SELECT MAX(t.updated_at) FROM orchestration_v2_projection_threads t WHERE t.project_id = p.project_id), p.updated_at) DESC`).all() as { id: string; title: string }[], db);
    return rows.filter(row => !row.id.startsWith("mcp:") && isSafeT3WireId(row.id)).slice(0, MAX_PROJECTS)
      .map(row => ({ id: row.id, title: clean(row.title, 64) || "Untitled project" }));
  }

  private defaultProject(db: DatabaseSync, cwd?: string): { id: string; title: string } | null {
    const rows = this.run(() => db.prepare(`
      SELECT p.project_id AS id, p.title, p.workspace_root AS root
      FROM projection_projects p WHERE p.deleted_at IS NULL AND p.archived_at IS NULL
      ORDER BY COALESCE((SELECT MAX(t.updated_at) FROM orchestration_v2_projection_threads t WHERE t.project_id = p.project_id), p.updated_at) DESC`).all() as { id: string; title: string; root: string }[], db);
    const real = rows.filter(row => !row.id.startsWith("mcp:"));
    const match = cwd === undefined ? undefined : real.find(row => row.root === cwd);
    const chosen = match ?? real[0];
    return chosen === undefined ? null : { id: chosen.id, title: clean(chosen.title, 64) };
  }

  // ---- writes -----------------------------------------------------------------------------------------------------

  /** Switches an existing T3 chat's model or provider in T3 Code before sending a turn. */
  async configure(id: string, selection: T3Selection): Promise<void> {
    const threadId = fromT3Id(id);
    const db = await this.open();
    const row = this.run(() => db.prepare(
      "SELECT payload_json FROM orchestration_v2_projection_threads WHERE thread_id = ? AND deleted_at IS NULL AND archived_at IS NULL",
    ).get(threadId) as { payload_json: string } | undefined, db);
    if (row === undefined) throw new T3RequestError("This T3 chat is no longer available. Nothing was sent; your draft is kept.");
    const catalog = await this.catalog();
    const provider = catalog.providers.find(item => item.instanceId === selection.instanceId);
    selection = await this.nativeSelection(selection);
    const targetModel = selection.model;
    if (provider === undefined || !provider.models.some(item => item.model === targetModel))
      throw new T3RequestError("That T3 model is not available. Nothing was sent; your draft is kept.");
    if (selection.serviceTier !== undefined && (provider.driver !== "codex" ||
        !(await this.codexSpeedModels(selection.instanceId)).has(targetModel)))
      throw new T3RequestError("This Codex model no longer offers the selected speed. Refresh the picker; your draft is kept.");
    const advertised = (await this.reasoningOptions(selection.instanceId)).get(targetModel);
    if (selection.effort && advertised?.length && !advertised.includes(selection.effort))
      throw new T3RequestError("That reasoning effort is no longer available for this model. Refresh the picker; your draft is kept.");
    if (selection.runtimeMode && !(await this.runtimeModes(selection.instanceId)).includes(selection.runtimeMode))
      throw new T3RequestError("That permission mode is unavailable. Your draft is kept.");
    const current = parseSelection(row.payload_json);
    if (selection.runtimeMode && parse(row.payload_json)?.runtimeMode !== selection.runtimeMode &&
        db.prepare("SELECT 1 FROM orchestration_v2_projection_runs WHERE thread_id=? AND status IN ('running','queued')").get(threadId))
      throw new T3RequestError("Wait for this T3 turn to finish before changing permissions. Your draft is kept.");
    if (selection.effort === undefined && current?.instanceId === selection.instanceId && current.model === targetModel && current.effort)
      selection = await this.nativeSelection({ ...selection, effort: current.effort });
    if (
      current !== null &&
      current.instanceId === selection.instanceId &&
      current.model === targetModel &&
      current.effort === selection.effort &&
      (selection.serviceTier === undefined || current.serviceTier === selection.serviceTier)
    ) {
      await this.configureRuntimeMode(id, selection);
      this.sessionCache = null;
      return;
    }
    const type = current !== null && current.instanceId !== selection.instanceId
      ? "provider.switch"
      : "thread.model-selection.set";

    let existingOptions: { id: string; value: unknown }[] = [];
    if (current === null || current.instanceId === selection.instanceId) {
      try {
        const parsed = JSON.parse(row.payload_json) as { modelSelection?: { options?: unknown } };
        if (Array.isArray(parsed?.modelSelection?.options)) {
          existingOptions = parsed.modelSelection.options.filter(
            (o): o is { id: string; value: unknown } =>
              typeof o === "object" && o !== null && typeof (o as { id?: unknown }).id === "string"
          );
        }
      } catch {
        existingOptions = [];
      }
    }

    const nativeModels = await this.antigravityModels(selection.instanceId);
    const effortOptionKey = nativeModels !== null ? await this.antigravityEffortKey(selection.instanceId, targetModel) : selection.instanceId.startsWith("claude") ? "effort" : "reasoningEffort";
    const options = existingOptions.filter(o => o.id !== "effort" && o.id !== "reasoningEffort" && o.id !== "thinking_level" && o.id !== "thought_level" &&
      (selection.serviceTier === undefined || (o.id !== "serviceTier" && o.id !== "fastMode")));
    if (selection.effort) {
      options.unshift({ id: effortOptionKey, value: selection.effort });
    }

    if (selection.serviceTier !== undefined) {
      options.push({ id: "serviceTier", value: selection.serviceTier });
    }

    const modelSelection = {
      instanceId: selection.instanceId,
      model: targetModel,
      ...(options.length > 0 ? { options } : {}),
    };

    await this.dispatchCommand({
      type,
      commandId: randomUUID(),
      threadId,
      modelSelection,
    });
    if (nativeModels !== null || selection.serviceTier !== undefined) {
      let confirmed = false;
      for (let i = 0; i < 10; i++) {
        const saved = db.prepare("SELECT payload_json FROM orchestration_v2_projection_threads WHERE thread_id=?").get(threadId) as {payload_json: string} | undefined;
        const actual = saved ? parseSelection(saved.payload_json) : null;
        if (actual?.instanceId === selection.instanceId && actual.model === targetModel && actual.effort === selection.effort &&
            (selection.serviceTier === undefined || actual.serviceTier === selection.serviceTier)) { confirmed = true; break; }
        await this.sleep(100);
      }
      if (!confirmed) throw new T3RequestError("T3 has not confirmed the model settings. Your message was not sent; your draft is kept.");
    }
    await this.configureRuntimeMode(id, selection);
    this.sessionCache = null;
  }

  /** Queues a message on an existing T3 chat. Only a successful response to this send confirms acceptance. */
  async send(id: string, text: string, options?: { steer?: boolean }): Promise<{ queued: boolean; steered: boolean }> {
    const threadId = fromT3Id(id);
    const db = await this.open();
    const exists = this.run(() => db.prepare("SELECT payload_json FROM orchestration_v2_projection_threads WHERE thread_id = ? AND deleted_at IS NULL AND archived_at IS NULL").get(threadId) as {payload_json: string} | undefined, db);
    if (exists === undefined) throw new T3RequestError("This T3 chat is no longer available. Nothing was sent; your draft is kept.");
    const current = parseSelection(exists.payload_json);
    if (current) {
      const native = await this.nativeSelection(current);
      // Repair the legacy encoding on an explicit send, never by rewriting idle chats or historic runs.
      // Existing native queue/steer behavior below remains authoritative.
      if (native.model !== current.model)
        await this.configure(id, { instanceId: native.instanceId, model: native.model, ...(native.effort ? {effort: native.effort} : {}) });
    }
    const activeRun = this.run(() => db.prepare("SELECT run_id, status FROM orchestration_v2_projection_runs WHERE thread_id = ? AND status = 'running' ORDER BY ordinal DESC LIMIT 1").get(threadId) as { run_id: string; status: string } | undefined, db);
    const busy = activeRun !== undefined;
    const result = await this.runCli(["thread", "send", threadId, "-", "--json"], { stdin: text, timeoutMs: SEND_TIMEOUT_MS });
    if (result.code === 0 && !result.timedOut) {
      const parsed = parseSendResult(result.stdout);
      this.lastSentByThread.set(threadId, { text: text.trim(), messageId: parsed.messageId });
      this.sessionCache = null;
      if (busy && activeRun && options?.steer) {
        const queuedRunId = parsed.runId;
        if (queuedRunId !== null && parsed.messageId !== null && parsed.delivery === "queued") {
          try {
            await this.dispatchCommand({
              type: "queued-message.promote-to-steer",
              commandId: randomUUID(),
              threadId,
              queuedRunId,
              targetRunId: activeRun.run_id,
            });
            return { queued: false, steered: true };
          } catch (err) {
            console.warn(JSON.stringify({ level: "warn", message: "t3.promote_to_steer_failed", threadId, error: String(err) }));
          }
        }
      }
      return { queued: busy, steered: false };
    }
    if (!result.timedOut && result.code !== null && /^Thread is archived(?:\r?\n|$)/iu.test(result.stderr)) {
      throw new T3RequestError("T3 Code did not accept the message (Thread is archived). Nothing was sent; your draft is kept.");
    }
    throw new T3DeliveryUncertainError("T3 Code did not confirm delivery. Check the selected chat before sending again.");
  }

  /** Starts a new T3 chat in the default project with an explicit provider and model. Returns the Watch chat id. */
  async start(selection: T3Selection, text: string): Promise<string> {
    const catalog = await this.catalog();
    const provider = catalog.providers.find(item => item.instanceId === selection.instanceId);
    selection = await this.nativeSelection(selection);
    const targetModel = selection.model;
    if (provider === undefined || !provider.models.some(item => item.model === targetModel))
      throw new T3RequestError("That T3 model is not available. Nothing was sent; your draft is kept.");
    if (selection.serviceTier !== undefined && (provider.driver !== "codex" ||
        !(await this.codexSpeedModels(selection.instanceId)).has(targetModel)))
      throw new T3RequestError("This Codex model no longer offers the selected speed. Refresh the picker; your draft is kept.");
    const advertised = (await this.reasoningOptions(selection.instanceId)).get(targetModel);
    if (selection.effort && advertised?.length && !advertised.includes(selection.effort))
      throw new T3RequestError("That reasoning effort is no longer available for this model. Refresh the picker; your draft is kept.");
    const projectId = selection.projectId ?? catalog.project?.id;
    if (projectId === undefined) throw new T3RequestError("T3 Code has no project to start a chat in. Nothing was sent; your draft is kept.");
    if (selection.projectId !== undefined && !(catalog.projects ?? []).some(item => item.id === selection.projectId))
      throw new T3RequestError("That T3 project is not available. Nothing was sent; your draft is kept.");
    // With a chosen effort the chat starts with a short hidden setup turn, so the effort is in place before the real message.
    // Native Antigravity levels are options too; older Watches may still send prepare=false.
    if (selection.runtimeMode && !(await this.runtimeModes(selection.instanceId)).includes(selection.runtimeMode))
      throw new T3RequestError("That permission mode is unavailable. Your draft is kept.");
    const prepare = selection.serviceTier !== undefined || selection.runtimeMode !== undefined || (selection.effort !== undefined && (selection.prepare === true || await this.antigravityModels(selection.instanceId) !== null));
    const result = await this.runCli(["thread", "start", projectId, "-", "--provider", selection.instanceId, "--model", targetModel,
      ...(prepare ? ["--title", "New Watch chat"] : []), "--json"],
    { stdin: prepare ? T3_SETUP_PROMPT : text, timeoutMs: SEND_TIMEOUT_MS });
    const created = result.code === 0 && !result.timedOut ? parseThreadId(result.stdout) : null;
    if (created !== null) {
      if (prepare) return this.finishPreparedStart(created, { ...selection, model: targetModel }, text);
      this.lastSentByThread.set(created, { text: text.trim(), messageId: parseMessageId(result.stdout) });
      if (selection.effort) {
        try {
          await this.configure(toT3Id(created), { ...selection, model: targetModel });
        } catch (err) {
          console.warn(JSON.stringify({ level: "warn", message: "t3.start.configure_effort_failed", error: String(err) }));
        }
      }
      this.sessionCache = null;
      return toT3Id(created);
    }
    throw new T3DeliveryUncertainError("T3 Code did not confirm the new chat. Check T3 Code before sending again. Your draft is kept.");
  }

  /** Second half of a chat started with a hidden setup turn: apply the effort, then send the real message as the next turn. */
  private async finishPreparedStart(threadId: string, selection: T3Selection, text: string): Promise<string> {
    const id = toT3Id(threadId);
    for (let attempt = 0; attempt < 12 && !(await this.threadExists(threadId)); attempt += 1) await this.sleep(500);
    try {
      if (selection.serviceTier !== undefined || selection.runtimeMode || await this.antigravityModels(selection.instanceId) !== null) {
        const db = await this.open();
        for (let i = 0; i < 90; i++) {
          if (!db.prepare("SELECT 1 FROM orchestration_v2_projection_runs WHERE thread_id=? AND status IN ('running','queued')").get(threadId)) break;
          await this.sleep(500);
        }
      }
      await this.configure(id, selection);
    } catch (err) {
      console.warn(JSON.stringify({ level: "warn", message: "t3.start.configure_effort_failed", error: String(err) }));
      throw new T3DeliveryUncertainError("T3 Code created the chat but could not confirm the chosen settings. Your message was not sent; open the chat in T3 Code to continue.");
    }
    try {
      await this.send(id, text);
    } catch {
      // The chat exists, so a retry from the Watch would create a second one: report it as unconfirmed instead.
      throw new T3DeliveryUncertainError("T3 Code created the chat, but your message could not be sent. Check T3 Code before sending it again.");
    }
    this.sessionCache = null;
    return id;
  }

  private async threadExists(threadId: string): Promise<boolean> {
    const db = await this.open();
    return this.run(() => db.prepare("SELECT 1 AS ok FROM orchestration_v2_projection_threads WHERE thread_id = ? AND deleted_at IS NULL").get(threadId), db) !== undefined;
  }

  private async defaultDispatchCommand(command: T3DispatchCommand): Promise<void> {
    let origin: string | null = null;
    try {
      const raw = await readFile(join(this.userdata, "server-runtime.json"), "utf8");
      const parsed = JSON.parse(raw) as { origin?: unknown };
      if (typeof parsed.origin === "string" && parsed.origin.trim() !== "") origin = parsed.origin.trim();
    } catch {
      origin = null;
    }
    if (origin === null) {
      throw new T3RequestError("T3 Code is not running on this Mac. Open T3 Code and try again. Nothing was sent; your draft is kept.");
    }
    const endpoint = URL.canParse(origin) ? new URL(origin) : null;
    if (!endpoint || !["http:", "https:"].includes(endpoint.protocol) ||
        !["localhost", "127.0.0.1", "[::1]"].includes(endpoint.hostname) ||
        endpoint.username || endpoint.password || endpoint.pathname !== "/" || endpoint.search || endpoint.hash) {
      throw new T3RequestError("T3 routing requires the local authenticated endpoint.");
    }
    const issued = await this.runCli(["auth", "session", "issue", "--ttl", "1m", "--label", "Agentic Wear", "--json"], { timeoutMs: 10_000 });
    if (issued.code !== 0 || issued.timedOut) {
      throw new T3RequestError(`T3 Code did not allow changing the model${reason(issued.stderr)}. Nothing was sent; your draft is kept.`);
    }
    const session = parseIssuedSession(issued.stdout);
    if (session === null) {
      throw new T3RequestError("T3 Code did not issue a session to change the model. Nothing was sent; your draft is kept.");
    }
    try {
      await dispatchOverWebSocket(origin, session.token, command);
    } finally {
      if (session.sessionId !== null) {
        void this.runCli(["auth", "session", "revoke", session.sessionId], { timeoutMs: 5_000 }).catch(() => undefined);
      }
    }
  }


}

// ---- pure helpers (exported for tests) ----------------------------------------------------------------------------

export function statusFrom(runStatus: string | null, pending: number): SessionView["status"] {
  if (pending > 0) return "active";
  switch (runStatus) {
    case null: case "completed": case "cancelled": case "canceled": case "interrupted": return "idle";
    case "failed": case "error": return "error";
    default: return "active";
  }
}

export function parseSelection(payloadJson: string): T3Selection | null {
  try {
    const raw = JSON.parse(payloadJson) as {
      runtimeMode?: unknown;
      modelSelection?: { instanceId?: unknown; model?: unknown; options?: unknown };
    };
    const s = raw.modelSelection;
    if (typeof s?.instanceId !== "string" || typeof s.model !== "string" || !isSafeSlug(s.model)) return null;
    let effort: string | undefined = undefined;
    let serviceTier: T3Selection["serviceTier"];
    if (Array.isArray(s.options)) {
      const tier = s.options.find(o => o?.id === "serviceTier")?.value;
      if (tier === "priority" || tier === "default") serviceTier = tier;
      const isNativeThinkingKey = (id: unknown) => id === "thought_level" || id === "thinking_level";
      const opt = [...s.options].sort((a, b) => Number(isNativeThinkingKey(b?.id)) - Number(isNativeThinkingKey(a?.id))).find(
        (o: unknown) =>
          typeof o === "object" &&
          o !== null &&
          ((o as { id?: unknown }).id === "reasoningEffort" || (o as { id?: unknown }).id === "effort" || (o as { id?: unknown }).id === "thinking_level" || (o as { id?: unknown }).id === "thought_level") &&
          typeof (o as { value?: unknown }).value === "string"
      ) as { id: string; value: string } | undefined;
      if (opt && isSafeSlug(opt.value)) {
        effort = opt.value;
      }
    }
    if (!effort) {
      const match = /-(low|medium|high|xhigh|max)$/i.exec(s.model);
      if (match) {
        effort = match[1]!.toLowerCase();
      }
    }
    return {
      instanceId: s.instanceId,
      model: s.model,
      ...(effort ? { effort } : {}),
      ...(serviceTier ? { serviceTier } : {}),
      ...(["approval-required", "auto-accept-edits", "auto", "full-access"].includes(String(raw.runtimeMode)) ? { runtimeMode: raw.runtimeMode as T3Selection["runtimeMode"] } : {}),
    };
  } catch { return null; }
}

export function parseThreadId(stdout: string): string | null {
  const start = stdout.indexOf("{");
  const end = stdout.lastIndexOf("}");
  if (start < 0 || end <= start) return null;
  try {
    const value = (JSON.parse(stdout.slice(start, end + 1)) as { threadId?: unknown }).threadId;
    return typeof value === "string" && /^[A-Za-z0-9_.:-]{1,120}$/u.test(value) ? value : null;
  } catch { return null; }
}

function parseSendResult(stdout: string): { messageId: string | null; runId: string | null; delivery: string | null } {
  const start = stdout.indexOf("{");
  const end = stdout.lastIndexOf("}");
  if (start < 0 || end <= start) return { messageId: null, runId: null, delivery: null };
  try {
    const value = JSON.parse(stdout.slice(start, end + 1)) as { messageId?: unknown; runId?: unknown; delivery?: unknown };
    return {
      // Native T3 message IDs can contain percent-encoded separators. Keep the receipt ID verbatim.
      messageId: typeof value.messageId === "string" && value.messageId.trim() !== "" ? value.messageId : null,
      runId: typeof value.runId === "string" && /^[A-Za-z0-9_.:-]{1,128}$/u.test(value.runId) ? value.runId : null,
      delivery: typeof value.delivery === "string" ? value.delivery : null,
    };
  } catch {
    return { messageId: null, runId: null, delivery: null };
  }
}

function parseMessageId(stdout: string): string | null {
  const start = stdout.indexOf("{");
  const end = stdout.lastIndexOf("}");
  if (start < 0 || end <= start) return null;
  try {
    const value = (JSON.parse(stdout.slice(start, end + 1)) as { messageId?: unknown }).messageId;
    return typeof value === "string" && value.trim() !== "" ? value.trim() : null;
  } catch { return null; }
}

function parseIssuedSession(stdout: string): { sessionId: string | null; token: string } | null {
  const start = stdout.indexOf("{");
  const end = stdout.lastIndexOf("}");
  if (start < 0 || end <= start) return null;
  try {
    const parsed = JSON.parse(stdout.slice(start, end + 1)) as { sessionId?: unknown; token?: unknown };
    if (typeof parsed.token !== "string" || parsed.token.trim() === "") return null;
    return {
      sessionId: typeof parsed.sessionId === "string" && parsed.sessionId.trim() !== "" ? parsed.sessionId.trim() : null,
      token: parsed.token.trim(),
    };
  } catch { return null; }
}

/** Why T3 refused a command. Only refusals with a known remedy are named; T3's own text never reaches the Watch. */
export function t3DispatchRefusal(exit: unknown): string {
  let detail = "";
  try { detail = JSON.stringify(exit) ?? ""; } catch { detail = ""; }
  if (/still running background agents or commands/iu.test(detail))
    return "This chat still has background work running in T3 Code, and changing the model would end it. Stop it in T3 Code or wait for it to finish, then send again. Nothing was sent; your draft is kept.";
  return "T3 Code did not allow this action. Nothing was sent; your draft is kept.";
}

async function dispatchOverWebSocket(origin: string, token: string, command: T3DispatchCommand): Promise<void> {
  const wsUrl = new URL("/ws?orchestrationProtocol=2", origin);
  wsUrl.protocol = wsUrl.protocol === "https:" ? "wss:" : "ws:";
  await new Promise<void>((resolve, reject) => {
    const ws = new WebSocket(wsUrl.href, {
      headers: { authorization: `Bearer ${token}` },
      handshakeTimeout: 5_000,
    });
    let settled = false;
    const finish = (err?: Error) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      try { ws.close(); } catch { /* ignore */ }
      if (err) reject(err);
      else resolve();
    };
    const timer = setTimeout(() => {
      finish(new T3RequestError("T3 Code took too long to apply changes. Nothing was sent; your draft is kept."));
    }, 10_000);
    timer.unref();
    ws.on("open", () => {
      ws.send(JSON.stringify({
        _tag: "Request",
        id: "1",
        tag: "orchestration.dispatchCommand",
        payload: command,
        headers: [],
      }));
    });
    ws.on("message", data => {
      try {
        const parsed = JSON.parse(String(data)) as unknown;
        const frames = Array.isArray(parsed) ? parsed : [parsed];
        for (const raw of frames) {
          const msg = (raw ?? {}) as {
            _tag?: unknown;
            id?: unknown;
            requestId?: unknown;
            exit?: { _tag?: unknown };
          };
          const correlationId = String(msg.requestId ?? msg.id ?? "");
          if (msg._tag !== "Exit" || correlationId !== "1") continue;
          if (msg.exit?._tag === "Success") {
            finish();
            return;
          }
          finish(new T3RequestError(t3DispatchRefusal(msg.exit)));
          return;
        }
      } catch { /* ignore non-JSON frames */ }
    });
    ws.on("error", () => {
      finish(new T3RequestError("Could not reach T3 Code on this Mac. Nothing was sent; your draft is kept."));
    });
    ws.on("close", () => {
      if (!settled) {
        finish(new T3RequestError("T3 Code closed the connection before completing the action. Nothing was sent; your draft is kept."));
      }
    });
  });
}

export function isSafeSlug(value: string): boolean {
  return /^[A-Za-z0-9][A-Za-z0-9_.:/-]{0,63}$/u.test(value);
}

export function providerLabel(instanceId: string): string {
  return DRIVER_LABELS[instanceId] ?? clean(instanceId.replace(/^[a-z]+_/u, "").replace(/_/gu, " "), 32);
}

export function modelLabel(slug: string, names: Map<string, string>): string {
  const known = names.get(slug);
  if (known !== undefined) return clean(known, 64);
  const bare = slug.replace(/^chatgpt-web\//u, "ChatGPT Web · ");
  const [prefix, rest] = bare.includes("·") ? bare.split(" · ") as [string, string] : ["", bare];
  const words = rest.split("-").filter(Boolean).map(word => /^\d/u.test(word) ? word : word.toLowerCase() === "gpt" ? "GPT" : word[0]!.toUpperCase() + word.slice(1));
  const level = words.length > 1 && /^(Low|Medium|High)$/u.test(words[words.length - 1]!) ? words.pop()! : null;
  const base = words[0] === "GPT" && words.length > 1 ? `GPT-${words.slice(1).join(" ")}` : words.join(" ");
  const label = level === null ? base : `${base} (${level})`;
  return clean(prefix === "" ? label : `${prefix} · ${label}`, 64);
}

/** The answer as the user's message, quoting the question exactly as the Watch's own echo does (first 120 characters). */
export function quotedAnswer(question: string, answer: string): string {
  const line = question.trim().replace(/\s+/gu, " ");
  return `> ${line.length > 120 ? `${line.slice(0, 120)}…` : line}\n${answer.trim()}`;
}

function clean(value: string, limit: number): string {
  return value.replace(/[\u0000-\u0008\u000b\u000c\u000e-\u001f\u007f]/gu, "").trim().slice(0, limit);
}

function reason(stderr: string): string {
  const line = clean(stderr.split("\n").find(item => item.trim() !== "") ?? "", 120);
  return line === "" ? "" : ` (${line})`;
}
