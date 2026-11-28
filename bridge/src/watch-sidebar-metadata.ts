import { readFileSync } from "node:fs";
import { homedir } from "node:os";
import { join } from "node:path";
export function parseWatchSidebarMetadata(raw: unknown): { pinned: Set<string>; titles: Record<string, string> } {
  const o = raw && typeof raw === "object" ? raw as Record<string, unknown> : {};
  const pinned = new Set(Array.isArray(o["pinned-thread-ids"]) ? o["pinned-thread-ids"].filter((id): id is string => typeof id === "string" && id.length > 0 && id.length <= 128) : []);
  const t = o["thread-titles"] as { titles?: unknown } | undefined;
  const titles: Record<string, string> = Object.create(null) as Record<string, string>;
  if (t?.titles && typeof t.titles === "object") for (const [id, title] of Object.entries(t.titles))
    if (typeof title === "string" && title.trim()) titles[id] = title.trim().slice(0, 300);
  return { pinned, titles };
}
export function readWatchSidebarMetadata() {
  try { return parseWatchSidebarMetadata(JSON.parse(readFileSync(join(process.env.CODEX_HOME ?? join(homedir(), ".codex"), ".codex-global-state.json"), "utf8"))); }
  catch { return parseWatchSidebarMetadata(null); }
}
