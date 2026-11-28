import { createHash } from "node:crypto";
import { mkdirSync } from "node:fs";
import { dirname } from "node:path";
import { DatabaseSync } from "node:sqlite";

type RecordValue = Record<string, unknown>;
export const object = (v: unknown): RecordValue | null => v !== null && typeof v === "object" && !Array.isArray(v) ? v as RecordValue : null;
export const parse = (v: string): RecordValue | null => { try { return object(JSON.parse(v)); } catch { return null; } };
const id = (v: unknown): v is string => typeof v === "string" && v.length > 0 && v.length <= 4096;
export const digest = (v: unknown): string => createHash("sha256").update(JSON.stringify(v)).digest("hex");
/** A choice beyond "allow once" that T3 itself listed on this request. Never offered unless listed. */
export type ApprovalGrant = "session" | "always";
/** `detail` is the complete text. `title`/`source` are the same text in pieces, so the Watch can lay it out without parsing it. */
export type PendingCommand = { requestId: string; turnId: string; sessionId: string; command: string; identity: string; expiresAt: number; detail: string;
  grants: readonly ApprovalGrant[]; title?: string; source?: string };

/** No title fallback, clipping, policy extension or inferred decision is actionable. */
export function pendingCommand(threadId: string, requestJson: string, itemJsons: string[], now: number): PendingCommand | null {
  const request = parse(requestJson), native = object(request?.nativeRequestRef), capability = object(request?.responseCapability);
  if (!request || request.kind !== "command" || request.status !== "pending" || native?.driver !== "antigravity" ||
      !id(native.nativeId) || !id(request.id) || !id(request.providerTurnId) || !id(request.nodeId) ||
      capability?.type !== "live" || !id(capability.providerSessionId)) return null;
  const created = typeof request.createdAt === "string" ? Date.parse(request.createdAt) : NaN;
  if (!Number.isFinite(created) || created > now + 5000 || now - created >= 120_000) return null;
  const items = itemJsons.map(parse).filter((v): v is RecordValue => v !== null && v.threadId === threadId &&
    v.providerTurnId === request.providerTurnId && object(v.nativeItemRef)?.driver === native.driver && object(v.nativeItemRef)?.nativeId === native.nativeId);
  const approvals = items.filter(i => i.type === "approval_request" && i.requestId === request.id);
  const commands = items.filter(i => i.type === "command_execution");
  if (approvals.length !== 1 || commands.length !== 1) return null;
  const a = approvals[0]!, c = commands[0]!;
  if (a.nodeId !== request.nodeId || a.status !== "waiting" || a.requestKind !== "command" || a.runId !== c.runId ||
      !id(a.runId) || a.providerThreadId !== c.providerThreadId || !id(a.providerThreadId) ||
      !["pending", "running", "waiting"].includes(String(c.status)) || !Array.isArray(a.options)) return null;
  const options = a.options.map(object);
  if (options.some(o => !o || !["accept", "acceptForSession", "decline", "cancel"].includes(String(o.decision))) ||
      options.filter(o => o?.decision === "accept").length !== 1 || options.filter(o => o?.decision === "decline").length !== 1) return null;
  const command = c.input;
  // Reject display-control characters and the adapter's ambiguous title/monitor fallbacks.
  if (typeof command !== "string" || !command.trim() || command.length > 4000 || command === c.title ||
      ["Command", "Monitor", "Ran command"].includes(command) || /[\u0000-\u0008\u000b-\u001f\u007f\u202a-\u202e\u2066-\u2069]/u.test(command)) return null;
  const detail = `Antigravity command — allow once or deny.\n${command}`;
  return { requestId: request.id, turnId: request.providerTurnId, sessionId: capability.providerSessionId, command,
    identity: digest([threadId, request, a, { ...c, output: undefined }]), expiresAt: created + 120_000, detail, grants: [] };
}

/** How long a Codex or Claude request stays actionable from the Watch. T3 keeps a request pending with no deadline of its own, and the live T3 state is re-checked at the tap, so this only retires cards nobody answered for an hour. */
export const CODEX_APPROVAL_WINDOW_MS = 60 * 60_000;
const DISPLAY_CONTROLS = /[\u0000-\u0008\u000b-\u001f\u007f\u202a-\u202e\u2066-\u2069]/u;
const CODEX_DECISIONS = ["accept", "acceptForSession", "acceptAlways", "decline", "cancel"];
const shown = (v: unknown, max: number): v is string => typeof v === "string" && v.trim() !== "" && v.length <= max && !DISPLAY_CONTROLS.test(v);
// Older Watches print the whole card as plain text. Text that could pass for one of this card's own label lines
// (for example a command line reading "Reason: harmless") could fake part of the card, so it is never actionable.
const WATCH_LABEL_LINE = /^[ \t]*(?:(?:Command|Directory|Parameters):[ \t]*$|(?:Reason|Scope|Application|Requested by):[ \t]|(?:Computer Use|Elevated risk)[ \t]*$)/mu;
const exact = (v: unknown, max: number): v is string => shown(v, max) && !WATCH_LABEL_LINE.test(v);

/** T3 offers a command "this session" by default; if it listed its own choices, only those count (and never "always"). */
const commandGrants = (options: unknown): ApprovalGrant[] =>
  options === undefined || options === null ? ["session"] : (options as unknown[]).some(o => object(o)?.decision === "acceptForSession") ? ["session"] : [];

/**
 * Codex (and Claude, for shell commands) asks through request kinds: a command to run, and an MCP/app-access prompt (for example Computer Use
 * wanting Chrome). Like the Antigravity path, a request is actionable only when T3 recorded exactly one matching
 * approval item and the text shown is the complete thing being approved. An app-access prompt can also offer
 * "this session" and "always" grants, but only the ones T3 itself listed on that request. A command is only ever
 * given "this session" only: T3 lists no choices for a command and its own default is a session grant, which approves every
 * later command in the chat. "Always" is never offered for a command.
 */
export function pendingCodexRequest(threadId: string, requestJson: string, itemJsons: string[], now: number): PendingCommand | null {
  const request = parse(requestJson), native = object(request?.nativeRequestRef), capability = object(request?.responseCapability);
  const driver = native?.driver;
  // Claude is accepted for shell commands only: its other prompts (web search, files) are not shown in full here.
  if (!request || native === null || (request.kind !== "command" && request.kind !== "mcp-elicitation") || request.status !== "pending" ||
      (driver !== "codex" && !(driver === "claudeAgent" && request.kind === "command")) ||
      !id(native.nativeId) || !id(request.id) || !id(request.providerTurnId) || !id(request.nodeId) ||
      capability?.type !== "live" || !id(capability.providerSessionId)) return null;
  const created = typeof request.createdAt === "string" ? Date.parse(request.createdAt) : NaN;
  if (!Number.isFinite(created) || created > now + 5000 || now - created >= CODEX_APPROVAL_WINDOW_MS) return null;
  const items = itemJsons.map(parse).filter((v): v is RecordValue => v !== null && v.threadId === threadId &&
    v.providerTurnId === request.providerTurnId && object(v.nativeItemRef)?.driver === driver && object(v.nativeItemRef)?.nativeId === native.nativeId);
  const approvals = items.filter(i => i.type === "approval_request" && i.requestId === request.id);
  if (approvals.length !== 1) return null;
  const a = approvals[0]!;
  if (a.nodeId !== request.nodeId || a.status !== "waiting" || a.requestKind !== request.kind || !id(a.runId) || !id(a.providerThreadId)) return null;
  // App-access prompts must list their choices; command prompts list none. Whenever choices exist they need exactly one accept and one decline.
  const listed = a.options !== undefined && a.options !== null;
  if (!listed && request.kind === "mcp-elicitation") return null;
  if (listed) {
    const options = Array.isArray(a.options) ? a.options.map(object) : null;
    if (!options || options.some(o => !o || !CODEX_DECISIONS.includes(String(o.decision))) ||
        options.filter(o => o?.decision === "accept").length !== 1 || options.filter(o => o?.decision === "decline").length !== 1) return null;
  }
  const expiresAt = created + CODEX_APPROVAL_WINDOW_MS;
  if (request.kind === "command") {
    // Codex puts its own "reason" in the prompt when it gives one, so the command itself comes from the command item.
    const commands = items.filter(i => i.type === "command_execution");
    if (commands.length !== 1) return null;
    const c = commands[0]!, command = c.input;
    if (c.runId !== a.runId || c.providerThreadId !== a.providerThreadId || !["pending", "running", "waiting"].includes(String(c.status)) ||
        !exact(command, 4000) || command === c.title || ["Command", "Monitor", "Ran command"].includes(command)) return null;
    const reason = a.prompt === undefined || a.prompt === null || a.prompt === command ? null : a.prompt;
    if (reason !== null && (!exact(reason, 500) || /[\r\n]/u.test(reason))) return null;
    return { requestId: request.id, turnId: request.providerTurnId, sessionId: capability.providerSessionId, command,
      identity: digest([threadId, request, a, { ...c, output: undefined }]), expiresAt, grants: commandGrants(a.options),
      detail: `Allow this command once?\nCommand:\n${command}${reason === null ? "" : `\nReason: ${reason}`}` };
  }
  // Plain "accept" is T3's one-time approval. A session or permanent grant is a separate T3 decision, offered only when T3 lists it.
  const prompt = a.prompt, app = a.appName;
  const server = native.nativeId.startsWith("mcp-elicitation:") ? native.nativeId.slice("mcp-elicitation:".length) : null;
  const single = (v: unknown): v is string => exact(v, 200) && !/[\r\n]/u.test(v);
  if (!exact(prompt, 2000) || (app !== undefined && app !== null && !single(app)) || (server !== null && !single(server))) return null;
  // The source line names only what the question does not already say, so "t3-code" is never shown twice.
  const said = prompt.toLowerCase(), named: string[] = [];
  for (const value of [typeof app === "string" ? app : null, server])
    if (value !== null && !said.includes(value.toLowerCase()) && !named.some(n => n.toLowerCase() === value.toLowerCase())) named.push(value);
  const source = named.join(" \u00b7 ");
  const offered = new Set((a.options as unknown[]).map(o => String(object(o)?.decision)));
  const grants: ApprovalGrant[] = [...(offered.has("acceptForSession") ? ["session" as const] : []), ...(offered.has("acceptAlways") ? ["always" as const] : [])];
  return { requestId: request.id, turnId: request.providerTurnId, sessionId: capability.providerSessionId, command: prompt,
    identity: digest([threadId, request, a]), expiresAt, grants, title: prompt, ...(source ? { source } : {}),
    detail: source ? `${prompt}\n\n${source}` : prompt };
}

/** FULL synchronous SQLite commit precedes dispatch; a unique key arbitrates processes and survives crashes.
 * Never prune, roll back a claim, or turn a lost acknowledgement into a retry. Failure disables controls.
 */
export class T3ApprovalLedger {
  constructor(private readonly path: string) {}
  private open(): DatabaseSync {
    mkdirSync(dirname(this.path), { recursive: true, mode: 0o700 });
    const db = new DatabaseSync(this.path, { timeout: 1500 });
    try {
      db.exec("PRAGMA journal_mode=DELETE; PRAGMA synchronous=FULL; CREATE TABLE IF NOT EXISTS consumed (identity TEXT PRIMARY KEY, claimed_at INTEGER NOT NULL) STRICT;");
      return db;
    } catch (error) { db.close(); throw error; }
  }
  has(key: string): boolean {
    const db = this.open();
    try { return db.prepare("SELECT 1 FROM consumed WHERE identity=?").get(key) !== undefined; } finally { db.close(); }
  }
  claim(key: string, now: number): boolean {
    const db = this.open();
    try { return db.prepare("INSERT OR IGNORE INTO consumed VALUES (?,?)").run(key, now).changes === 1; } finally { db.close(); }
  }
}
