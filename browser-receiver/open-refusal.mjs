// Why the receiver host cannot open a chat, decided only from the page state it already holds. The result is one value from a closed
// set that the bridge turns into its own sentences: it never carries page text, titles or identifiers.
//   'no-page' : no page for this chat is known (not connected / not open)
//   'silent'  : a page is known but has not reported for a minute (or was replaced by a newer document)
//   'blocked' : the page reports it is unusable (wrong address, signed out, "Couldn't load messages", or a Dot whose identity it cannot confirm)
//   undefined : no specific cause (feature off, expired request, too many opens in flight): the bridge uses its general sentence
export const STALE_PAGE_MS = 60000;

/** @param {{threadId: string, live?: {blocked?: boolean, observedAt: number}, known?: {documentId: string, at: number}, page?: {blocked?: boolean, documentId: string}, autoChats: boolean, now: number}} state */
export function openRefusal({ threadId, live, known, page, autoChats, now }) {
  const stale = at => now - at >= STALE_PAGE_MS;
  // The chat's own page, when the host has one, says it best (a Dot only ever has this).
  if (live) return live.blocked ? 'blocked' : stale(live.observedAt) ? 'silent' : undefined;
  // Otherwise the directory entry and the page it was read from.
  if (!known || !page) return threadId.startsWith('dot:') || autoChats ? 'no-page' : undefined;
  if (page.blocked) return 'blocked';
  return page.documentId !== known.documentId || stale(known.at) ? 'silent' : undefined;
}
