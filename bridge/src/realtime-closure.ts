import { z } from "zod";

type Read = (method: string, params: Record<string, unknown>) => Promise<unknown>;
const page = z.object({ data: z.array(z.object({ type: z.string(), item: z.object({
  type: z.string(), realtimeSessionId: z.string().optional(),
  outcome: z.enum(["ended", "failed"]).optional(),
}).passthrough().optional() }).passthrough()).max(100), nextCursor: z.string().nullable().optional() });

/** Absence, idle status, another session's close and unavailable history prove
 * nothing. Only an exact native closed timeline item releases the owner fence.
 * No resume, stop, restart, transcript submission or model changes. */
export async function realtimeClosureConfirmed(read: Read, threadId: string, sessionId: string): Promise<boolean> {
  const cursors = new Set<string>();
  let cursor: string | undefined;
  try {
    for (let n = 0; n < 3; n++) {
      const result = page.parse(await read("thread/timeline/list", { threadId, limit: 100, ...(cursor ? { cursor } : {}) }));
      if (result.data.some(entry => entry.type === "realtime" && entry.item?.type === "realtimeSessionClosed" &&
          entry.item.realtimeSessionId === sessionId && entry.item.outcome !== undefined)) return true;
      if (!result.nextCursor || cursors.has(result.nextCursor)) return false;
      cursor = result.nextCursor; cursors.add(cursor);
    }
  } catch { /* Missing or malformed evidence retains the exact-call fence. */ }
  return false;
}
