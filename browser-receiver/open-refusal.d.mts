/** Type declaration for the receiver host's open-refusal decision, used by bridge tests. */
export const STALE_PAGE_MS: number;
export function openRefusal(state: {
  threadId: string;
  live?: { blocked?: boolean; observedAt: number };
  known?: { documentId: string; at: number };
  page?: { blocked?: boolean; documentId: string };
  autoChats: boolean;
  now: number;
}): 'no-page' | 'silent' | 'blocked' | undefined;
