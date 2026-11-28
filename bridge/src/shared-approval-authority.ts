import { createHash, randomUUID } from "node:crypto";
import { closeSync, fsyncSync, lstatSync, openSync, readFileSync, renameSync, unlinkSync, writeFileSync } from "node:fs";
import { dirname, isAbsolute } from "node:path";
import { DatabaseSync } from "node:sqlite";
import { z } from "zod";
import type { ElicitationRecord } from "./watch-elicitation.js";

export type SharedServerOptions = { socketPath: string; ledgerPath: string; pairingBinding: string };
const hash = (value: unknown) => createHash("sha256").update(JSON.stringify(value)).digest("hex");

export function sharedServerOptions(pairId: string, watchKey: string | null | undefined, configPath: string): SharedServerOptions | undefined {
  const socketPath = process.env.AGENTIC_WEAR_SHARED_CODEX_SOCKET;
  if (!socketPath) return undefined;
  if (!watchKey || !isAbsolute(socketPath) || /[:\r\n?#]/u.test(socketPath))
    throw new Error("Shared Codex requires an absolute Unix socket path and an authenticated Watch pairing.");
  return { socketPath, ledgerPath: `${configPath}.shared-approvals-v1`, pairingBinding: hash([pairId, watchKey]) };
}

function secureParent(path: string): void {
  const parent = lstatSync(dirname(path));
  if (!parent.isDirectory() || parent.isSymbolicLink() || parent.uid !== process.getuid?.() || (parent.mode & 0o077) !== 0)
    throw new Error("Shared Codex state requires a private directory owned by this user.");
}

/** Identity of the managed socket incarnation, not the retired native MCP pipe. */
export function sharedSocketIdentity(path: string): string {
  if (!isAbsolute(path) || /[:\r\n?#]/u.test(path)) throw new Error("Invalid shared Codex socket path.");
  secureParent(path);
  const stat = lstatSync(path);
  if (!stat.isSocket() || stat.isSymbolicLink() || stat.uid !== process.getuid?.() || (stat.mode & 0o077) !== 0)
    throw new Error("Shared Codex socket must be private and owned by this user.");
  return hash([path, stat.dev, stat.ino, stat.birthtimeMs]);
}

/** Metadata only. An email address or account type is not a workspace identity. */
export function sharedAccountBinding(raw: unknown): string {
  const result = z.object({ account: z.object({ type: z.literal("chatgpt") }).passthrough(),
    workspaceRouting: z.object({ chatgptAccountId: z.string().min(1), backendOrigin: z.string().min(1),
      accountRoutingOverride: z.string().min(1) }).passthrough() }).passthrough().safeParse(raw);
  if (!result.success) throw new Error("Codex did not expose a verified account binding for shared Watch approvals.");
  return hash(result.data.workspaceRouting);
}

const entrySchema = z.object({ digest: z.string().regex(/^[a-f0-9]{64}$/u), expiresAt: z.number().finite().positive(), consumed: z.boolean() }).strict();
const ledgerSchema = z.object({ version: z.literal(1), entries: z.record(z.string().regex(/^[a-f0-9]{64}$/u), entrySchema) }).strict();
type Entry = z.infer<typeof entrySchema>;

/** Existing JSON receipts stay valid. New receipts spill into indexed durable storage. */
export class SharedApprovalLedger {
  private entries: Record<string, Entry>;
  private failed = false;
  constructor(private readonly path: string) { this.entries = this.readEntries(); }
  private readEntries(): Record<string, Entry> {
    secureParent(this.path);
    try {
      const stat = lstatSync(this.path);
      if (!stat.isFile() || stat.isSymbolicLink() || stat.uid !== process.getuid?.() || (stat.mode & 0o077) !== 0 || stat.size > 1_000_000)
        throw new Error("Shared approval ledger permissions or size are invalid.");
      const entries = ledgerSchema.parse(JSON.parse(readFileSync(this.path, "utf8"))).entries;
      if (Object.keys(entries).length > 2_000) throw new Error("Shared approval ledger capacity exceeded.");
      return entries;
    } catch (error) {
      if ((error as NodeJS.ErrnoException).code !== "ENOENT") throw error;
      return {};
    }
  }
  private transaction<T>(action: () => T): T {
    if (this.failed) throw new Error("Shared approval ledger is unavailable; restart after repairing its storage.");
    secureParent(this.path);
    // Exclusive per-operation lock: a second bridge cannot use a stale in-memory
    // receipt. A crash leaves the lock in place and disables controls until repair.
    const lock = `${this.path}.lock`;
    const descriptor = openSync(lock, "wx", 0o600);
    try { this.entries = this.readEntries(); return action(); }
    finally { closeSync(descriptor); unlinkSync(lock); }
  }
  private withOverflow<T>(action: (database: DatabaseSync) => T): T {
    const path = this.path + ".sqlite";
    try { closeSync(openSync(path, "wx", 0o600)); }
    catch (error) { if ((error as NodeJS.ErrnoException).code !== "EEXIST") throw error; }
    const stat = lstatSync(path);
    if (!stat.isFile() || stat.uid !== process.getuid?.() || (stat.mode & 0o077) !== 0)
      throw new Error("Shared approval database permissions are invalid.");
    const db = new DatabaseSync(path);
    try {
      db.exec("PRAGMA synchronous=FULL; CREATE TABLE IF NOT EXISTS receipts (id TEXT PRIMARY KEY, digest TEXT NOT NULL, expires INTEGER NOT NULL, consumed INTEGER NOT NULL) WITHOUT ROWID");
      return action(db);
    } finally { db.close(); }
  }
  claim(scope: string[], request: ElicitationRecord, now: number): { key: string; expiresAt: number } | null {
    return this.transaction(() => {
      if (now >= request.expiresAt) return null;
      const key = hash([...scope, request.threadId, request.turnId, typeof request.rpcId, request.rpcId]);
      const prior = this.entries[key];
      if (prior) return !prior.consumed && prior.digest === request.digest && now < prior.expiresAt
        ? { key, expiresAt: Math.min(prior.expiresAt, request.expiresAt) } : null;
      if (Object.keys(this.entries).length >= 2_000) {
        return this.withOverflow(db => {
          db.prepare("INSERT OR IGNORE INTO receipts VALUES (?, ?, ?, 0)").run(key, request.digest, request.expiresAt);
          const row = db.prepare("SELECT expires FROM receipts WHERE id=? AND digest=? AND consumed=0 AND expires>?").get(key, request.digest, now);
          return row ? { key, expiresAt: Math.min(Number(row.expires), request.expiresAt) } : null;
        });
      }
      this.entries[key] = { digest: request.digest, expiresAt: request.expiresAt, consumed: false };
      this.persist();
      return { key, expiresAt: request.expiresAt };
    });
  }
  consume(key: string, digest: string, now: number): void {
    this.transaction(() => {
      const entry = this.entries[key];
      if (entry && !entry.consumed && entry.digest === digest && now < entry.expiresAt) {
        entry.consumed = true;
        this.persist();
        return;
      }
      if (!entry && Object.keys(this.entries).length >= 2_000 && this.withOverflow(db =>
        db.prepare("UPDATE receipts SET consumed=1 WHERE id=? AND digest=? AND consumed=0 AND expires>?").run(key, digest, now).changes === 1)) return;
      throw new Error("Shared approval expired or was already answered. Review in Codex.");
    });
  }
  private persist(): void {
    const temporary = `${this.path}.${randomUUID()}.tmp`;
    let descriptor: number | undefined;
    try {
      secureParent(this.path);
      descriptor = openSync(temporary, "wx", 0o600);
      writeFileSync(descriptor, JSON.stringify({ version: 1, entries: this.entries }));
      fsyncSync(descriptor); closeSync(descriptor); descriptor = undefined;
      renameSync(temporary, this.path);
      descriptor = openSync(dirname(this.path), "r"); fsyncSync(descriptor);
    } catch (error) {
      this.failed = true;
      throw error;
    } finally {
      if (descriptor !== undefined) closeSync(descriptor);
      try { unlinkSync(temporary); } catch { /* renamed or creation failed */ }
    }
  }
}
