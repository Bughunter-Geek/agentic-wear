import { randomUUID } from "node:crypto";
import { z } from "zod";

const id = z.string().min(1).max(128);
const inputSchema = z.object({
  threadId: id, turnId: id, itemId: id,
  questions: z.array(z.object({
    id, header: z.string(), question: z.string(), isOther: z.boolean(), isSecret: z.boolean(),
    options: z.array(z.object({ label: z.string(), description: z.string() })).nullable(),
  })).min(1).max(20),
  isBlocking: z.boolean(), autoResolutionMs: z.number().int().nonnegative().nullable(),
});

export type NativeInputHandoff = {
  token: string; rpcId: string | number; generation: number;
  threadId: string; turnId: string; itemId: string;
  questionCount: number; hasSecret: boolean; isBlocking: boolean;
};

/** Metadata-only notice for a request delivered on this connection. Never a grant
 * or response capability: generic input options cannot establish app authority.
 * No prompt, answer, schema, URL, credential or arbitrary metadata is retained.
 */
export class WatchNativeInputHandoffs {
  private readonly pending = new Map<string, { record: NativeInputHandoff; timer: NodeJS.Timeout }>();
  constructor(private readonly onClear: (token: string) => void) {}

  observe(rpcId: string | number, generation: number, raw: unknown): NativeInputHandoff | null {
    // A malformed replacement must still revoke the old request's notice.
    for (const entry of this.pending.values()) {
      if (entry.record.rpcId === rpcId && entry.record.generation === generation) this.remove(entry.record.token);
    }
    const parsed = inputSchema.safeParse(raw);
    if (!parsed.success) return null;
    const p = parsed.data;
    if (p.autoResolutionMs === 0) return null;
    for (const entry of this.pending.values()) {
      const r = entry.record;
      if (r.generation === generation && r.threadId === p.threadId && r.turnId === p.turnId && r.itemId === p.itemId) this.remove(r.token);
    }
    const record: NativeInputHandoff = {
      token: randomUUID(), rpcId, generation, threadId: p.threadId, turnId: p.turnId, itemId: p.itemId,
      questionCount: p.questions.length, hasSecret: p.questions.some(q => q.isSecret), isBlocking: p.isBlocking,
    };
    const timer = setTimeout(() => this.remove(record.token), Math.min(120_000, p.autoResolutionMs ?? 120_000));
    timer.unref();
    this.pending.set(record.token, { record, timer });
    if (this.pending.size > 100) this.remove(this.pending.keys().next().value!);
    return { ...record };
  }

  has(token: string): boolean { return this.pending.has(token); }
  resolve(generation: number, rpcId: string | number, threadId: string): void {
    for (const { record: r } of this.pending.values()) {
      if (r.generation === generation && r.rpcId === rpcId && r.threadId === threadId) this.remove(r.token);
    }
  }
  endTurn(threadId: string, turnId: string): void {
    for (const { record: r } of this.pending.values()) {
      if (r.threadId === threadId && r.turnId === turnId) this.remove(r.token);
    }
  }
  clear(): void { for (const token of this.pending.keys()) this.remove(token); }
  private remove(token: string): void {
    const entry = this.pending.get(token);
    if (!entry) return;
    clearTimeout(entry.timer);
    this.pending.delete(token);
    this.onClear(token);
  }
}
