// Keep full inbox history useful while bounding Watch memory and encrypted relay bytes.
export const MAX_HISTORY_MESSAGES = 120;
export const HISTORY_BYTES = 128_000;
export function boundedHistory<T>(items: readonly T[], limit = MAX_HISTORY_MESSAGES, bytes = HISTORY_BYTES): T[] {
  let used = 2;
  const kept: T[] = [];
  for (let i = items.length - 1; i >= 0 && kept.length < limit; i--) {
    const item = items[i]!;
    const size = Buffer.byteLength(JSON.stringify(item), "utf8") + 1;
    if (used + size > bytes && kept.length) break;
    kept.push(item); used += size;
  }
  return kept.reverse();
}

// Virtualized pages overlap as the history scroller moves. Keep unseen history,
// replace matching identities with fresh content, and use shared anchors for order.
// A completely new live window appends; callers reset on document/identity change.
export function mergeHistoryWindow<T extends { id: string }>(previous: readonly T[], incoming: readonly T[]): T[] {
  const positions = new Map(previous.map((item, index) => [item.id, index]));
  const values = new Map(incoming.map(item => [item.id, item]));
  const result: T[] = [], emitted = new Set<string>();
  const emit = (item: T) => { if (!emitted.has(item.id)) { emitted.add(item.id); result.push(values.get(item.id) ?? item); } };
  let cursor = 0;
  const first = incoming.find(item => positions.has(item.id));
  if (first) {
    const anchor = positions.get(first.id)!;
    while (cursor < anchor) emit(previous[cursor++]!);
  } else previous.forEach(emit);
  for (const item of incoming) {
    const position = positions.get(item.id);
    if (position !== undefined && position >= cursor) {
      while (cursor < position) emit(previous[cursor++]!);
      cursor = position + 1;
    }
    emit(item);
  }
  while (cursor < previous.length) emit(previous[cursor++]!);
  return boundedHistory(result);
}
