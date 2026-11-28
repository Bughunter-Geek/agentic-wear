import { createHash } from "node:crypto";

/** Opaque per-pair slots for replaceable state only. Receipts, errors and calls never coalesce. */
export function snapshotReplacementKey(pairId: string, payload: Record<string, unknown>): string | undefined {
  if (payload.kind === "chat.unchanged") {
    if (typeof payload.threadId !== "string") return undefined;
    return createHash("sha256").update(JSON.stringify([pairId, "chat.unchanged", payload.threadId])).digest("hex");
  }
  if (payload.kind !== "chat.snapshot" && payload.kind !== "sessions.snapshot") return undefined;
  if (payload.kind === "chat.snapshot" && typeof payload.threadId !== "string") return undefined;
  // A preview/loading hint must never supersede complete history. Preserve the
  // latest explicit read separately from unsolicited updates so its ACK survives.
  const shape = payload.partial === true || payload.historyLoading === true ? "preview" : "full";
  const catalog = payload.kind === "sessions.snapshot" && payload.models !== undefined ? "catalog" : "state";
  return createHash("sha256").update(JSON.stringify([pairId, payload.kind, payload.threadId ?? "", shape,
    typeof payload.requestId === "string" ? "request" : "stream", catalog])).digest("hex");
}
