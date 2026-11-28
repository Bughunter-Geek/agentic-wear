export interface CloudSettingsResyncDeps {
  /** Identity of the page last seen showing this chat; it changes when that page reloads. Null when no page showed it. */
  pageSource(threadId: string): string | null;
  /** A response, a call or another send is in progress for this chat. */
  busy(threadId: string): boolean;
  /** Ask the page to reload if it holds nothing that a reload would lose. */
  request(threadId: string): Promise<boolean>;
  /** Returns after the time has passed, or early (resolving or rejecting) when the signal aborts. */
  wait(ms: number, signal: AbortSignal): Promise<void>;
  log(outcome: Outcome, threadId: string): void;
}
type Outcome = "reloaded" | "page_changed" | "expired";

const TICK_MS = 1_000;
/** Lets the page report the finished response before it is reloaded. */
const QUIET_MS = 3_000;
const REQUEST_RETRY_MS = 5_000;
const LIFETIME_MS = 10 * 60_000;

/**
 * A native send can change a chat's model, effort or speed. Codex applies that to the chat at once, but a browser page
 * reads a chat's settings only while it loads, so an already open page keeps showing, and would keep sending, the old
 * ones. Measured: a page reloaded five seconds after such a send already shows the new settings.
 * This waits until the response has finished, then asks the page to reload. The page itself refuses while it holds a
 * draft, a call, an open menu or a running response, so the request repeats until the page has reloaded.
 */
export class CloudSettingsResync {
  private readonly tasks = new Map<string, AbortController>();
  constructor(private readonly deps: CloudSettingsResyncDeps, private readonly shutdown: AbortSignal,
    private readonly now: () => number = Date.now) {}

  /** The latest change for a chat replaces an earlier one that is still waiting. */
  schedule(threadId: string): void {
    this.tasks.get(threadId)?.abort();
    this.tasks.delete(threadId);
    const source = this.deps.pageSource(threadId);
    if (!source || this.shutdown.aborted) return;
    const task = new AbortController();
    this.tasks.set(threadId, task);
    void this.run(threadId, source, AbortSignal.any([task.signal, this.shutdown]))
      .then(outcome => this.deps.log(outcome, threadId), () => undefined)
      .finally(() => { if (this.tasks.get(threadId) === task) this.tasks.delete(threadId); });
  }

  private async run(threadId: string, source: string, signal: AbortSignal): Promise<Outcome> {
    const started = this.now();
    let quietSince: number | null = null, requestedAt = -Infinity;
    while (this.now() - started < LIFETIME_MS) {
      await this.deps.wait(TICK_MS, signal);
      // Some waits resolve early on abort instead of rejecting. Without this check a replaced task would stop waiting
      // and spin, starving everything else in the process.
      signal.throwIfAborted();
      if (this.deps.pageSource(threadId) !== source) return Number.isFinite(requestedAt) ? "reloaded" : "page_changed";
      if (this.deps.busy(threadId)) { quietSince = null; continue; }
      quietSince ??= this.now();
      if (this.now() - quietSince < QUIET_MS || this.now() - requestedAt < REQUEST_RETRY_MS) continue;
      requestedAt = this.now();
      await this.deps.request(threadId).catch(() => false);
      signal.throwIfAborted();
    }
    return "expired";
  }
}
