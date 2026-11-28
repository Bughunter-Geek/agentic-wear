import type { SessionView } from "./app-server-client.js";

/** Native inventory owns identity; browser routes supply their live status/capabilities.
 * Browser updatedAt must be genuine activity, never observation/import time.
 */
export function mergeSessionInventory(native: SessionView[], routes: SessionView[], now = Date.now()): SessionView[] {
  const activity = (value: number) => Number.isFinite(value) && value > 0 && value <= now ? value : 0;
  const sessions = new Map(native.map(session => [session.id, { ...session, updatedAt: activity(session.updatedAt) }]));
  for (const route of routes) {
    const known = sessions.get(route.id);
    sessions.set(route.id, known ? {
      ...known, ...route,
      // Browser routing cannot inherit local command authority from an ID match.
      localCapabilities: route.localCapabilities,
      title: known.title || route.title,
      pinned: known.pinned ?? route.pinned,
      attention: known.attention ?? route.attention,
      // The native listing may contain a persisted idle copy of a cloud chat.
      // Receiver status already arbitrates fresh page/sidebar/terminal evidence.
      status: route.status === "notLoaded" ? known.status : route.status,
      updatedAt: Math.max(known.updatedAt, activity(route.updatedAt)),
    } : { ...route, updatedAt: activity(route.updatedAt) });
  }
  // A shared Codex thread has two routes on the Mac. Keep the native row on the Watch,
  // unless T3 has a pending request that can only be handled through its own route.
  for (const route of routes) {
    const prefix = "t3:wear-codex:";
    if (route.source !== "t3" || !route.id.startsWith(prefix)) continue;
    const nativeId = route.id.slice(prefix.length);
    if (!sessions.has(nativeId)) continue;
    if (route.attention === "question" || route.attention === "approval") sessions.delete(nativeId);
    else sessions.delete(route.id);
  }
  return [...sessions.values()].sort((a, b) => b.updatedAt - a.updatedAt || a.id.localeCompare(b.id));
}
