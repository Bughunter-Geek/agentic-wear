// Build126 accepts at most768KiB including the {messages:[]} JSON wrapper.
export const WATCH_INBOX_RESPONSE_BYTES = 768 * 1024;
export function boundedInboxBatch<T>(messages: readonly T[]): T[] {
  const selected: T[] = [];
  let bytes = new TextEncoder().encode(JSON.stringify({ messages: [] })).byteLength;
  for (const message of messages.slice(0, 50)) {
    const size = new TextEncoder().encode(JSON.stringify(message)).byteLength;
    if (bytes + size + (selected.length ? 1 : 0) > WATCH_INBOX_RESPONSE_BYTES) {
      // Never delete, acknowledge or silently skip an undeliverable old envelope.
      if (!selected.length) throw new Error("Queued message exceeds Watch inbox limit");
      break;
    }
    bytes += size + (selected.length ? 1 : 0);
    selected.push(message);
  }
  return selected;
}
