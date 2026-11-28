import { z } from "zod";
import { readPrivateJson, writePrivateJson } from "./desktop-cloud-protocol.js";
import { delay } from "./relay-client.js";
import { T3UnavailableError, type T3CompletionEvent, type T3Source } from "./t3-source.js";

const POLL_INTERVAL_MS = 3_000;
const RECENT_COMPLETIONS_MS = 2 * 60_000;
const MAX_RECENT_ALERTS = 1_024;
const time = z.number().int().nonnegative();
const stateSchema = z.object({
  pairId: z.string(),
  startedAt: time,
  handled: z.array(z.tuple([z.string().regex(/^t3:completion:[a-f0-9]{64}$/u), time])).max(MAX_RECENT_ALERTS),
}).strict();

/** Re-read only recent completions. Alert identity survives both transport retry and a bridge restart. */
export class T3CompletionMonitor {
  private readonly startedAt: number;
  private state?: { startedAt: number; handled: Map<string, number> };
  private dirty = false;

  constructor(
    private readonly path: string,
    private readonly pairId: string,
    private readonly source: Pick<T3Source, "completedReplies">,
    private readonly deliver: (event: T3CompletionEvent) => Promise<void>,
    private readonly now = Date.now,
  ) {
    this.startedAt = now();
  }

  async run(signal: AbortSignal): Promise<void> {
    let lastProblem: string | undefined;
    while (!signal.aborted) {
      try {
        await this.poll(signal);
        lastProblem = undefined;
      } catch (error) {
        const problem = error instanceof T3UnavailableError ? error.message : "Could not sync T3 Code completion alerts.";
        if (!signal.aborted && problem !== lastProblem && !problem.includes("was not found on this Mac")) {
          console.warn(JSON.stringify({ level: "warn", message: "watch.t3.completions.retry", at: this.now(), reason: problem }));
        }
        lastProblem = problem;
      }
      await delay(lastProblem ? 2 * POLL_INTERVAL_MS : POLL_INTERVAL_MS, signal);
    }
  }

  private async poll(signal: AbortSignal): Promise<void> {
    if (!this.state) {
      const raw = await readPrivateJson(this.path);
      const previous = raw === null ? null : stateSchema.parse(raw);
      const saved = previous?.pairId === this.pairId ? previous : null;
      this.state = { startedAt: saved?.startedAt ?? this.startedAt, handled: new Map(saved?.handled) };
      this.dirty = saved === null;
    }
    const { startedAt, handled } = this.state;
    if (this.dirty) await this.save(); // Establish the no-backfill boundary before the first delivery.
    const now = this.now();
    const since = Math.max(startedAt, now - RECENT_COMPLETIONS_MS);
    for (const [id, occurredAt] of handled) {
      if (occurredAt < since) {
        handled.delete(id);
        this.dirty = true;
      }
    }
    try {
      const completions = await this.source.completedReplies(since, now);
      for (const event of completions) {
        if (signal.aborted || handled.size >= MAX_RECENT_ALERTS) break;
        if (handled.has(event.eventId)) continue;
        await this.deliver(event);
        handled.set(event.eventId, event.occurredAt);
        this.dirty = true;
      }
    } finally {
      if (this.dirty) await this.save();
    }
  }

  private async save(): Promise<void> {
    const state = this.state!;
    await writePrivateJson(this.path, { pairId: this.pairId, startedAt: state.startedAt, handled: [...state.handled] });
    this.dirty = false;
  }
}
