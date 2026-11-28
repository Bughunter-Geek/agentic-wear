/** Bulk state the watch fetches on its next inbox fetch; it never needs a high-priority wake push for these. */
const QUIET_KINDS: ReadonlySet<string> = new Set(["chat.snapshot", "sessions.snapshot", "chat.unchanged", "readAloud.chunk", "readAloud.error",
  // Edit-model stage notices: the Watch is already polling while it waits for the text; the text itself still wakes.
  "draft.model.preparing", "draft.model.editing", "draft.model.ready"]);

/** Pure decision: false only for the exact quiet kinds. Everything else (including unknown kinds) wakes. */
export function shouldWakeWatch(kind: unknown): boolean {
  return typeof kind !== "string" || !QUIET_KINDS.has(kind);
}
