import { chmod, mkdir, readdir, unlink, writeFile } from "node:fs/promises";
import { join } from "node:path";

/**
 * Troubleshooting record of one dictation, kept only when the Watch asks for it (`trace: true`, private builds).
 * A Watch capture taken during or right after the dictation names its request, and the capture message then carries
 * what was said (the audio, saved next to the captures), what was heard, the fast cleanup and the edited result.
 * Records live in memory for a short time; audio is written to disk only when a capture asks for it.
 */
export type DictationTrace = {
  requestId: string;
  threadId?: string | null;
  startedAt: number;
  backend: string;
  mimeType: string;
  audio: Buffer;
  /** "dictation" for a new draft, "voice edit" when the recording edits an existing draft. */
  mode: "dictation" | "voice edit";
  polishRequested: boolean;
  previousText?: string;
  heard?: string;
  fastCleanup?: string;
  result?: string;
  outcome?: string;
  notice?: string;
  failedStage?: string;
  error?: string;
  timings: { transcriberMs?: number; editMs?: number; totalMs?: number };
  finished: boolean;
  savedAudioPath?: string;
};

const DEFAULT_TTL_MS = 15 * 60_000;
const DEFAULT_MAX_HELD = 4;
const DEFAULT_MAX_SAVED = 30;
const AUDIO_FILENAME_RE = /^watch-dictation-[0-9]{8}-[0-9]{6}-[A-Za-z0-9_-]{1,12}\.(?:aac|m4a)$/u;

export class DictationTraces {
  private readonly traces = new Map<string, DictationTrace>();
  private readonly expiry = new Map<string, NodeJS.Timeout>();
  private readonly saving = new WeakMap<DictationTrace, Promise<void>>();
  private readonly ttlMs: number;
  private readonly maxHeld: number;
  private readonly maxSaved: number;
  private readonly now: () => number;

  constructor(private readonly dir: string, options: { ttlMs?: number; maxHeld?: number; maxSaved?: number; now?: () => number } = {}) {
    this.ttlMs = options.ttlMs ?? DEFAULT_TTL_MS;
    this.maxHeld = options.maxHeld ?? DEFAULT_MAX_HELD;
    this.maxSaved = options.maxSaved ?? DEFAULT_MAX_SAVED;
    this.now = options.now ?? Date.now;
  }

  /** Starts a record with a private copy of the audio (the caller zeroes its own buffer). */
  begin(input: { requestId: string; threadId?: string | null; audio: Buffer; mimeType: string; backend: string; previousText?: string | null; polishRequested: boolean }): void {
    this.expire();
    const copy = Buffer.alloc(input.audio.byteLength);
    input.audio.copy(copy);
    this.drop(input.requestId);
    this.traces.set(input.requestId, {
      requestId: input.requestId,
      threadId: input.threadId,
      startedAt: this.now(),
      backend: input.backend,
      mimeType: input.mimeType,
      audio: copy,
      mode: input.previousText ? "voice edit" : "dictation",
      polishRequested: input.polishRequested,
      ...(input.previousText ? { previousText: input.previousText } : {}),
      timings: {},
      finished: false,
    });
    this.expiry.set(input.requestId, setTimeout(() => this.drop(input.requestId), this.ttlMs).unref());
    while (this.traces.size > this.maxHeld) {
      const oldest = this.traces.keys().next().value;
      if (oldest === undefined) break;
      this.drop(oldest);
    }
  }

  update(requestId: string, patch: Partial<Omit<DictationTrace, "requestId" | "audio" | "timings">> & { timings?: DictationTrace["timings"] }): void {
    const trace = this.traces.get(requestId);
    if (!trace) return;
    const { timings, ...rest } = patch;
    Object.assign(trace, rest);
    if (timings) trace.timings = { ...trace.timings, ...timings };
  }

  permitsDestination(requestId: string, destination: string | null, confirmed?: string): boolean {
    const trace = this.traces.get(requestId);
    return destination === null || confirmed === destination || (!!trace && trace.threadId === destination);
  }

  has(requestId: string): boolean {
    this.expire();
    return this.traces.has(requestId);
  }

  /**
   * The record for a capture, with its audio saved (0600, in a 0700 folder) on first use. The record stays until it
   * expires, so a second capture of the same dictation reuses the saved file.
   */
  async forCapture(requestId: string): Promise<DictationTrace | undefined> {
    this.expire();
    const trace = this.traces.get(requestId);
    if (!trace) return undefined;
    if (!trace.savedAudioPath && trace.audio.byteLength > 0) {
      let saved = this.saving.get(trace);
      if (!saved) {
        saved = this.saveAudio(trace).finally(() => {
          this.saving.delete(trace);
          if (this.traces.get(requestId) !== trace) trace.audio.fill(0);
        });
        this.saving.set(trace, saved);
      }
      await saved;
    }
    return trace;
  }

  private async saveAudio(trace: DictationTrace): Promise<void> {
    await mkdir(this.dir, { recursive: true, mode: 0o700 });
    await chmod(this.dir, 0o700).catch(() => undefined);
    const stamp = new Date(trace.startedAt).toISOString().replace(/[-:]/gu, "").replace("T", "-").slice(0, 15);
    const tag = trace.requestId.replace(/[^A-Za-z0-9_-]/gu, "").slice(0, 12) || "dictation";
    const filename = `watch-dictation-${stamp}-${tag}.${trace.mimeType === "audio/mp4" ? "m4a" : "aac"}`;
    const path = join(this.dir, filename);
    await writeFile(path, trace.audio, { mode: 0o600 });
    trace.savedAudioPath = path;
    await this.pruneSaved();
  }

  clear(): void {
    for (const id of this.traces.keys()) this.drop(id);
  }

  private expire(): void {
    const cutoff = this.now() - this.ttlMs;
    for (const [id, trace] of this.traces) if (trace.startedAt < cutoff) this.drop(id);
  }

  private drop(requestId: string): void {
    const trace = this.traces.get(requestId);
    if (!trace) return;
    clearTimeout(this.expiry.get(requestId));
    this.expiry.delete(requestId);
    if (!this.saving.has(trace)) trace.audio.fill(0);
    this.traces.delete(requestId);
  }

  private async pruneSaved(): Promise<void> {
    const names = (await readdir(this.dir)).filter(name => AUDIO_FILENAME_RE.test(name)).sort();
    for (const old of names.slice(0, Math.max(0, names.length - this.maxSaved))) {
      await unlink(join(this.dir, old)).catch(() => undefined);
    }
  }
}

const MAX_FIELD_CHARS = 1_500;

function clip(text: string): string {
  const clean = text.trim();
  return clean.length > MAX_FIELD_CHARS ? `${clean.slice(0, MAX_FIELD_CHARS)}…` : clean;
}

function backendLabel(backend: string): string {
  switch (backend) {
    case "fluidvoice": return "Fluid Speech Pro";
    case "phonon": return "Phonon";
    case "whisper": return "Whisper";
    case "bark": return "Bark";
    default: return backend;
  }
}

/** The capture message block. [watchTimings] is the Watch's own measurement, sent with the capture. */
export function formatDictationTrace(trace: DictationTrace | undefined, input: { watchTimings?: string; singleLine?: boolean }): string {
  const lines: string[] = [];
  if (!trace) {
    lines.push("Dictation: details unavailable (older than 15 minutes, or the Mac bridge restarted).");
    if (input.watchTimings) lines.push(`Watch timings: ${input.watchTimings}`);
  } else {
    const head = [`${trace.mode === "voice edit" ? "Voice edit" : "Dictation"}`, backendLabel(trace.backend)];
    if (trace.mode === "dictation" && trace.backend === "fluidvoice") head.push(trace.polishRequested ? "polish on" : "polish off");
    lines.push(`${head.join(" · ")}:`);
    if (trace.savedAudioPath) lines.push(`Audio: ${trace.savedAudioPath}`);
    if (trace.previousText) lines.push(`Draft before: ${clip(trace.previousText)}`);
    if (trace.heard !== undefined) lines.push(`Heard: ${clip(trace.heard) || "(nothing)"}`);
    if (trace.fastCleanup !== undefined && trace.fastCleanup !== trace.result) lines.push(`Fast cleanup: ${clip(trace.fastCleanup)}`);
    if (trace.result !== undefined) lines.push(`${trace.mode === "voice edit" ? "Edited" : "Result"}${trace.outcome ? ` (${trace.outcome})` : ""}: ${clip(trace.result)}`);
    if (trace.notice) lines.push(`Notice shown: ${clip(trace.notice)}`);
    if (trace.error) lines.push(`Failed at ${trace.failedStage ?? "unknown stage"}: ${clip(trace.error)}`);
    else if (!trace.finished) lines.push("Still running on the Mac when captured.");
    const t = trace.timings;
    const parts = [
      t.transcriberMs !== undefined ? `transcribe ${Math.round(t.transcriberMs)} ms` : undefined,
      t.editMs !== undefined ? `edit ${Math.round(t.editMs)} ms` : undefined,
      t.totalMs !== undefined ? `Mac total ${Math.round(t.totalMs)} ms` : undefined,
    ].filter((part): part is string => part !== undefined);
    if (parts.length > 0) lines.push(`Mac timings: ${parts.join(" · ")}`);
    if (input.watchTimings) lines.push(`Watch timings: ${input.watchTimings}`);
  }
  if (input.singleLine) return lines.map(line => line.replace(/\s+/gu, " ").trim()).join(" | ");
  // Multi-line text keeps its own line breaks inside a field (a polished list), indented under its label.
  return lines.map(line => line.replace(/\n/gu, "\n  ")).join("\n");
}
