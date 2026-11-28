import { createHash } from "node:crypto";

function normalizeJsonValue(value: unknown): unknown {
  if (value === null || typeof value !== "object") return value;
  if (Array.isArray(value)) return value.map(normalizeJsonValue);
  const record = value as Record<string, unknown>;
  const sorted: Record<string, unknown> = {};
  for (const key of Object.keys(record).sort()) {
    const child = record[key];
    if (child !== undefined) sorted[key] = normalizeJsonValue(child);
  }
  return sorted;
}

/** Deterministic JSON encoding with sorted object keys and omitted undefined properties. */
export function canonicalJson(value: unknown): string {
  return JSON.stringify(normalizeJsonValue(value));
}

function stripPickerObservationTime(capabilities: unknown): unknown {
  if (capabilities === null || typeof capabilities !== "object" || Array.isArray(capabilities)) {
    return capabilities;
  }
  return { ...(capabilities as Record<string, unknown>), observedAt: 0 };
}

/** Content revision for a complete chat snapshot, ignoring requestId, generatedAt, and picker clock noise. */
export function chatSnapshotRevision(payload: Record<string, unknown>): string | undefined {
  if (payload.partial === true || payload.historyLoading === true) return undefined;
  if (
    Array.isArray(payload.messages) &&
    payload.messages.some(
      (message) =>
        message !== null &&
        typeof message === "object" &&
        (message as Record<string, unknown>).truncated === true,
    )
  ) {
    return undefined;
  }
  const normalized: Record<string, unknown> = {};
  for (const [key, value] of Object.entries(payload)) {
    if (key === "requestId" || key === "generatedAt" || key === "revision") continue;
    if (key === "cloudCapabilities" && value !== null && typeof value === "object" && !Array.isArray(value)) {
      normalized[key] = stripPickerObservationTime(value);
    } else {
      normalized[key] = value;
    }
  }
  return createHash("sha256").update(canonicalJson(normalized)).digest("hex");
}

/** Directory revision for the session list carried alongside chat refreshes. */
export function sessionsDirectoryRevision(input: {
  sessions: ReadonlyArray<Record<string, unknown>>;
  t3Problem?: string;
  nativeDotPreparation?: boolean;
}): string {
  const sessions = input.sessions.map((session) => {
    if ("cloudCapabilities" in session && session.cloudCapabilities !== undefined) {
      return { ...session, cloudCapabilities: stripPickerObservationTime(session.cloudCapabilities) };
    }
    return session;
  });
  return createHash("sha256")
    .update(
      canonicalJson({
        nativeDotPreparation: input.nativeDotPreparation ?? false,
        sessions,
        t3Problem: input.t3Problem ?? null,
      }),
    )
    .digest("hex");
}
