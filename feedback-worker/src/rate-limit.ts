import type { DurableStateLike, RateLimitResult } from "./types.ts";

export const HOUR_WINDOW_MS = 60 * 60 * 1000;
export const DAY_WINDOW_MS = 24 * 60 * 60 * 1000;
export const MAX_PER_IP_HOUR = 3;
export const MAX_PER_IP_DAY = 10;
export const MAX_GLOBAL_DAY = 100;

export function enforceLimitsFromEvents(
  ipTimestamps: number[],
  globalDayCount: number,
  now: number,
): RateLimitResult {
  const hourCutoff = now - HOUR_WINDOW_MS;
  const hourEvents = ipTimestamps.filter((ts) => ts >= hourCutoff);
  if (hourEvents.length >= MAX_PER_IP_HOUR) {
    const retryAfterSeconds = Math.max(1, Math.ceil((hourEvents[0] + HOUR_WINDOW_MS - now) / 1000));
    return { allowed: false, retryAfterSeconds, reason: "Hourly per-device limit reached. Please wait before posting again." };
  }
  const dayCutoff = now - DAY_WINDOW_MS;
  const dayEvents = ipTimestamps.filter((ts) => ts >= dayCutoff);
  if (dayEvents.length >= MAX_PER_IP_DAY) {
    const retryAfterSeconds = Math.max(1, Math.ceil((dayEvents[0] + DAY_WINDOW_MS - now) / 1000));
    return { allowed: false, retryAfterSeconds, reason: "Daily feedback limit reached. Please try again tomorrow." };
  }
  if (globalDayCount >= MAX_GLOBAL_DAY) {
    return { allowed: false, retryAfterSeconds: 3600, reason: "Daily public feedback quota reached. Please post directly on GitHub Issues." };
  }
  return { allowed: true, retryAfterSeconds: 0 };
}

export type Admission = RateLimitResult & { issueNumber?: number; uncertain?: boolean; repair?: { issue: number; media: string; digest: string } };
const MINUTE = 60_000;

export class FeedbackRateLimit {
  private initialized = false;
  private readonly state: DurableStateLike;
  constructor(state: DurableStateLike) { this.state = state; }

  private schema(): void {
    if (this.initialized) return;
    const { sql } = this.state.storage;
    sql.exec("CREATE TABLE IF NOT EXISTS feedback_events (id INTEGER PRIMARY KEY AUTOINCREMENT, ip_hash TEXT NOT NULL, created_at INTEGER NOT NULL)");
    sql.exec("CREATE INDEX IF NOT EXISTS idx_feedback_ip_time ON feedback_events (ip_hash, created_at)");
    sql.exec("CREATE TABLE IF NOT EXISTS feedback_attempts (ip_hash TEXT PRIMARY KEY, minute INTEGER NOT NULL, count INTEGER NOT NULL)");
    sql.exec("CREATE TABLE IF NOT EXISTS feedback_posts (id TEXT PRIMARY KEY, event_id INTEGER, issue INTEGER UNIQUE, media TEXT, ready INTEGER NOT NULL DEFAULT 0, repair_hash TEXT, created_at INTEGER NOT NULL)");
    sql.exec("CREATE TABLE IF NOT EXISTS feedback_withdrawn (issue INTEGER NOT NULL, media TEXT NOT NULL, PRIMARY KEY(issue,media))");
    this.initialized = true;
  }

  private prune(now: number): void {
    const { sql } = this.state.storage;
    sql.exec("DELETE FROM feedback_events WHERE created_at <= ?", now - DAY_WINDOW_MS);
    sql.exec("DELETE FROM feedback_attempts WHERE minute < ?", Math.floor(now / MINUTE) - 1);
  }

  private async scheduleExpiry(): Promise<void> {
    const storage = this.state.storage;
    const oldest = storage.sql.exec("SELECT MIN(created_at) AS at FROM feedback_events").toArray()[0]?.at;
    const attempt = storage.sql.exec("SELECT MIN(minute) AS minute FROM feedback_attempts").toArray()[0]?.minute;
    const due = Math.min(typeof oldest === "number" ? oldest + DAY_WINDOW_MS : Infinity,
      typeof attempt === "number" ? (attempt + 2) * MINUTE : Infinity);
    if (Number.isFinite(due)) {
      const next = await storage.getAlarm();
      if (next == null || next > due) await storage.setAlarm(due);
    }
  }

  async alarm(): Promise<void> {
    this.schema();
    this.prune(Date.now());
    await this.scheduleExpiry();
  }

  private async admit(id: string, hashes: string[], now: number): Promise<Admission> {
    const { sql } = this.state.storage;
    this.prune(now);
    const minute = Math.floor(now / MINUTE);
    const attempt = sql.exec(
      "INSERT INTO feedback_attempts VALUES (?, ?, 1) ON CONFLICT(ip_hash) DO UPDATE SET count = CASE WHEN minute = excluded.minute THEN count + 1 ELSE 1 END, minute = excluded.minute RETURNING count",
      hashes[0], minute).toArray()[0];
    let result: Admission;
    const prior = sql.exec("SELECT issue, media, ready, repair_hash FROM feedback_posts WHERE id = ?", id).toArray()[0];
    if (Number(attempt?.count) > 30) {
      result = { allowed: false, retryAfterSeconds: 60, reason: "Too many attempts. Please try again shortly." };
    } else if (prior) {
      const issue = Number(prior.issue);
      if (prior.ready || (issue && this.withdrawn(issue, prior.media))) result = { allowed: false, retryAfterSeconds: 0, issueNumber: issue };
      else if (prior.repair_hash) result = { allowed: true, retryAfterSeconds: 0, repair: { issue, media: String(prior.media), digest: String(prior.repair_hash) } };
      else result = { allowed: false, retryAfterSeconds: 0, uncertain: true };
    } else {
      const events = sql.exec("SELECT created_at FROM feedback_events WHERE ip_hash IN (?, ?, ?) AND created_at > ? ORDER BY created_at",
        ...hashes, now - DAY_WINDOW_MS).toArray();
      const count = Number(sql.exec("SELECT COUNT(*) AS n FROM feedback_events").toArray()[0]?.n ?? 0);
      result = enforceLimitsFromEvents(events.map(row => Number(row.created_at)), count, now);
      if (result.allowed) {
        const event = sql.exec("INSERT INTO feedback_events (ip_hash, created_at) VALUES (?, ?) RETURNING id", hashes[0], now).toArray()[0]!;
        sql.exec("INSERT INTO feedback_posts(id,event_id,created_at) VALUES(?,?,?)", id, event.id, now);
      }
    }
    await this.scheduleExpiry();
    return result;
  }

  private withdrawn(issue: number, media: unknown): boolean {
    return this.state.storage.sql.exec("SELECT 1 FROM feedback_withdrawn WHERE issue = ? AND media IN ('*', ?) LIMIT 1", issue, media ?? "").toArray().length > 0;
  }

  async fetch(request: Request): Promise<Response> {
    if (request.method !== "POST") return new Response(null, { status: 405 });
    this.schema();
    const data = await request.json() as { id?: string; hashes?: string[]; issue?: number; media?: string | null; removed?: string[]; deleted?: boolean; digest?: string };
    const path = new URL(request.url).pathname;
    const { sql } = this.state.storage;
    if (path === "/withdraw" && Number.isSafeInteger(data.issue)) {
      const keys = data.deleted ? ["*"] : (data.removed ?? []);
      for (const key of keys) sql.exec("INSERT OR IGNORE INTO feedback_withdrawn VALUES (?,?)", data.issue, key);
      const row = sql.exec("SELECT media FROM feedback_posts WHERE issue = ?", data.issue).toArray()[0];
      return Response.json({ media: row?.media && this.withdrawn(Number(data.issue), row.media) ? row.media : null });
    }
    if (typeof data.id !== "string" || !/^[a-f0-9-]{36}$/i.test(data.id)) return new Response(null, { status: 400 });
    if (path === "/check" && data.hashes?.length === 3 && data.hashes.every(h => /^[a-f0-9]{64}$/.test(h))) {
      return Response.json(await this.admit(data.id, data.hashes, Date.now()));
    }
    if (path === "/release") {
      sql.exec("DELETE FROM feedback_events WHERE id IN (SELECT event_id FROM feedback_posts WHERE id = ? AND issue IS NULL)", data.id);
      sql.exec("DELETE FROM feedback_posts WHERE id = ? AND issue IS NULL", data.id);
    } else if (["/associate", "/repair", "/finish"].includes(path) && Number.isSafeInteger(data.issue) && Number(data.issue) > 0) {
      sql.exec("UPDATE feedback_posts SET issue = ?, media = ?, event_id = NULL WHERE id = ? AND (issue IS NULL OR issue = ?)", data.issue, data.media ?? null, data.id, data.issue);
      if (path === "/finish") sql.exec("UPDATE feedback_posts SET ready = 1, repair_hash = NULL WHERE id = ? AND issue = ?", data.id, data.issue);
      if (path === "/repair") sql.exec("UPDATE feedback_posts SET repair_hash = ? WHERE id = ? AND issue = ? AND ready = 0", data.digest, data.id, data.issue);
      return Response.json({ withdrawn: this.withdrawn(Number(data.issue), data.media) });
    } else return new Response(null, { status: 400 });
    return Response.json({ ok: true });
  }
}
