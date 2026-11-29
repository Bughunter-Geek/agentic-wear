import { execFile } from "node:child_process";
import { createHash } from "node:crypto";
import { constants } from "node:fs";
import { chmod, lstat, mkdir, mkdtemp, open, readdir, readFile, realpath, rename, rm, stat, unlink, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { isAbsolute, join, relative, sep } from "node:path";
import { promisify } from "node:util";
import type { ChatSnapshot } from "./app-server-client.js";
import type { ChatImage } from "./t3-chat-media.js";

const runExecFile = promisify(execFile);
const MAX_WATCH_IMAGE_REPLY_BYTES = 160 * 1024;
const CAPTURE_FILENAME_RE = /^watch-capture-[0-9]{8}-[0-9]{6}-[A-Za-z0-9_-]{1,12}\.(?:png|jpg|mp4)$/u;
const BACKFILL_PATH_RE = /watch-captures\/(watch-capture-[0-9]{8}-[0-9]{6}-[A-Za-z0-9_-]{1,12}\.(?:png|jpg|mp4))\b/u;
const HEADER_CAPTURE_RE = /^\[(Watch screenshot|Watch screen recording(?:\s*·\s*([0-9.]+s))?)\]\s*\(([^)]+)\)/u;
const CHAT_IMAGE_ID_RE = /^t3-image:[a-f0-9]{32}$/u;
const ALLOWED_MP4_BRANDS = new Set(["isom", "mp41", "mp42", "avc1", "iso2", "iso5", "iso6", "M4V ", "qt  "]);

export type WatchCaptureRecord = {
  imageId: string;
  threadId: string;
  requestId: string;
  messageId?: string;
  filename: string;
  mediaType: WatchCaptureMediaType;
  sha256: string;
  label: string;
  textHash: string;
  createdAt: number;
};

export type WatchCaptureDeliveryInput = {
  threadId: string;
  requestId: string;
  messageId?: string;
  filename: string;
  mediaType: WatchCaptureMediaType;
  sha256: string;
  durationMs?: number;
  messageText: string;
};

export const MAX_CAPTURE_CHUNK_BYTES = 900_000;
export const MAX_CAPTURE_TOTAL_BYTES = 4_500_000;
export const MAX_CAPTURE_CHUNKS = 10;
export const MAX_PENDING_CAPTURES = 4;
export const PENDING_CAPTURE_TTL_MS = 120_000;
export const MAX_SAVED_CAPTURES = 200;
/** One message carries at most this many captures; the chat shows that many pictures for a message. */
export const MAX_CAPTURE_ATTACHMENTS = 15;
export const HELD_CAPTURE_TTL_MS = 60 * 60_000;
export const MAX_HELD_CAPTURES = 40;

/** A saved capture waiting for the upload that sends it together with others. */
export type HeldCapture = {
  captureId: string;
  filename: string;
  savedPath: string;
  byteLength: number;
  mediaType: WatchCaptureMediaType;
  sha256: string;
  buildCode?: number;
  screen?: string;
  textSize?: string;
  width?: number;
  height?: number;
  durationMs?: number;
};

export type WatchCaptureMediaType = "image/png" | "image/jpeg" | "video/mp4";

export type WatchCaptureChunkInput = {
  captureId: string;
  chunkIndex: number;
  chunkCount: number;
  mediaType: WatchCaptureMediaType;
  dataBase64: string;
  sha256?: string;
};

export type WatchCaptureAcceptResult =
  | { complete: false; receivedChunks: number; chunkCount: number }
  | { complete: true; filename: string; savedPath: string; byteLength: number; mediaType: WatchCaptureMediaType; sha256: string; data: Buffer };

type PendingCapture = {
  mediaType: WatchCaptureMediaType;
  chunkCount: number;
  createdAt: number;
  updatedAt: number;
  chunks: Map<number, Buffer>;
};

export function validateCaptureBytes(mediaType: WatchCaptureMediaType, data: Buffer): void {
  if (data.byteLength < 12 || data.byteLength > MAX_CAPTURE_TOTAL_BYTES) {
    throw new Error("Captured media size is outside the allowed range");
  }
  if (mediaType === "image/png") {
    if (!data.subarray(0, 8).equals(Buffer.from("89504e470d0a1a0a", "hex"))) {
      throw new Error("Invalid PNG screenshot bytes");
    }
    return;
  }
  if (mediaType === "image/jpeg") {
    if (!data.subarray(0, 3).equals(Buffer.from("ffd8ff", "hex"))) {
      throw new Error("Invalid JPEG screenshot bytes");
    }
    return;
  }
  if (mediaType === "video/mp4") {
    const boxSize = data.byteLength >= 16 ? data.readUInt32BE(0) : 0;
    const brand = data.byteLength >= 12 ? data.toString("ascii", 8, 12) : "";
    if (
      data.byteLength < 16 ||
      boxSize < 16 ||
      boxSize > 256 ||
      boxSize > data.byteLength ||
      data.subarray(4, 8).toString("ascii") !== "ftyp" ||
      !ALLOWED_MP4_BRANDS.has(brand)
    ) {
      throw new Error("Invalid MP4 video clip bytes");
    }
    return;
  }
  throw new Error("Unsupported capture media type");
}

function extensionFor(mediaType: WatchCaptureMediaType): string {
  switch (mediaType) {
    case "image/png": return "png";
    case "image/jpeg": return "jpg";
    case "video/mp4": return "mp4";
  }
}

function safeTagFor(captureId: string): string {
  return captureId.replace(/[^A-Za-z0-9_-]/gu, "").slice(0, 12) || "capture";
}

function stampFor(ms: number): string {
  return new Date(ms).toISOString().replace(/[-:]/gu, "").replace("T", "-").slice(0, 15);
}

function formatBytes(bytes: number): string {
  if (bytes >= 1_048_576) return `${(bytes / 1_048_576).toFixed(1)} MB`;
  return `${Math.max(1, Math.round(bytes / 1_024))} KB`;
}

function insideDir(root: string, target: string): boolean {
  const rel = relative(root, target);
  return rel !== "" && !isAbsolute(rel) && rel.split(sep).every(part => !part.startsWith("."));
}

function captureLabelFor(mediaType: WatchCaptureMediaType, durationMs?: number): string {
  if (mediaType === "video/mp4") {
    const dur = durationMs && durationMs > 0 ? ` · ${(durationMs / 1000).toFixed(1)}s` : "";
    return `Watch video${dur}`.slice(0, 80);
  }
  return "Watch screenshot";
}

export class WatchCaptureAssembler {
  private readonly pending = new Map<string, PendingCapture>();
  private readonly now: () => number;
  private readonly maxSaved: number;
  private indexLoad?: Promise<void>;
  private records: WatchCaptureRecord[] = [];
  private readonly legacySizes = new Map<string, number>();
  private readonly heldCaptures = new Map<string, HeldCapture & { heldAt: number }>();

  constructor(
    private readonly dir: string,
    options: { now?: () => number; maxSaved?: number } = {},
  ) {
    this.now = options.now ?? Date.now;
    this.maxSaved = options.maxSaved ?? MAX_SAVED_CAPTURES;
  }

  private indexPath(): string {
    return join(this.dir, "index.json");
  }

  private ensureIndexLoaded(): Promise<void> {
    return this.indexLoad ??= this.loadIndex();
  }

  private async loadIndex(): Promise<void> {
    try {
      const raw = JSON.parse(await readFile(this.indexPath(), "utf8"));
      const entries = Array.isArray(raw?.entries) ? raw.entries : [];
      const valid: WatchCaptureRecord[] = [];
      for (const item of entries.slice(-this.maxSaved)) {
        if (
          item &&
          typeof item === "object" &&
          typeof item.imageId === "string" &&
          CHAT_IMAGE_ID_RE.test(item.imageId) &&
          typeof item.threadId === "string" &&
          item.threadId.length > 0 &&
          typeof item.requestId === "string" &&
          CAPTURE_FILENAME_RE.test(item.filename ?? "") &&
          (item.mediaType === "image/png" || item.mediaType === "image/jpeg" || item.mediaType === "video/mp4") &&
          typeof item.sha256 === "string" &&
          /^[a-f0-9]{64}$/u.test(item.sha256) &&
          typeof item.label === "string" &&
          typeof item.textHash === "string" &&
          /^[a-f0-9]{64}$/u.test(item.textHash) &&
          typeof item.createdAt === "number"
        ) {
          valid.push({
            imageId: item.imageId,
            threadId: item.threadId,
            requestId: item.requestId,
            ...(typeof item.messageId === "string" && item.messageId ? { messageId: item.messageId } : {}),
            filename: item.filename,
            mediaType: item.mediaType,
            sha256: item.sha256,
            label: item.label.slice(0, 80),
            textHash: item.textHash,
            createdAt: item.createdAt,
          });
        }
      }
      this.records = valid;
    } catch {
      this.records = [];
    }
  }

  private async saveIndex(): Promise<void> {
    await mkdir(this.dir, { recursive: true, mode: 0o700 });
    const tmp = join(this.dir, `.index-${this.now()}-${Math.random().toString(16).slice(2)}.tmp`);
    const payload = JSON.stringify({ version: 1, entries: this.records.slice(-this.maxSaved) }, null, 2) + "\n";
    await writeFile(tmp, payload, { mode: 0o600 });
    try {
      await rename(tmp, this.indexPath());
    } catch (error) {
      await unlink(tmp).catch(() => undefined);
      throw error;
    }
  }

  private pruneExpired(nowMs: number): void {
    for (const [id, entry] of this.pending) {
      if (nowMs - entry.updatedAt > PENDING_CAPTURE_TTL_MS) this.pending.delete(id);
    }
  }

  private async pruneSaved(): Promise<void> {
    const names = (await readdir(this.dir))
      .filter(name => CAPTURE_FILENAME_RE.test(name))
      .sort();
    const excess = names.length - this.maxSaved;
    if (excess <= 0) return;
    const removed = new Set(names.slice(0, excess));
    for (const old of removed) {
      this.legacySizes.delete(old);
      await unlink(join(this.dir, old)).catch(() => undefined);
    }
    if (removed.size > 0) {
      await this.ensureIndexLoaded();
      this.records = this.records.filter(r => !removed.has(r.filename));
      await this.saveIndex().catch(() => undefined);
    }
  }

  hold(capture: HeldCapture): void {
    const nowMs = this.now();
    this.heldCaptures.delete(capture.captureId);
    this.heldCaptures.set(capture.captureId, { ...capture, heldAt: nowMs });
    for (const [id, entry] of this.heldCaptures) {
      if (nowMs - entry.heldAt > HELD_CAPTURE_TTL_MS || this.heldCaptures.size > MAX_HELD_CAPTURES) this.heldCaptures.delete(id);
    }
  }

  /** The held captures for [ids], in that order. Fails as a whole if any of them is gone. */
  async held(ids: readonly string[]): Promise<HeldCapture[]> {
    const nowMs = this.now();
    const found: HeldCapture[] = [];
    for (const id of ids) {
      const entry = this.heldCaptures.get(id);
      const file = entry && nowMs - entry.heldAt <= HELD_CAPTURE_TTL_MS ? await lstat(entry.savedPath).catch(() => null) : null;
      if (!entry || !file?.isFile() || file.size !== entry.byteLength) {
        throw new Error("An earlier attachment is no longer on the Mac. Nothing was sent; send again.");
      }
      found.push(entry);
    }
    return found;
  }

  release(ids: readonly string[]): void {
    for (const id of ids) this.heldCaptures.delete(id);
  }

  async recordDelivery(input: WatchCaptureDeliveryInput): Promise<WatchCaptureRecord> {
    return (await this.recordDeliveries([input]))[0]!;
  }

  /** Records every capture of one message; a repeated delivery of the same request replaces its earlier records. */
  async recordDeliveries(inputs: readonly WatchCaptureDeliveryInput[]): Promise<WatchCaptureRecord[]> {
    if (inputs.some(input => !CAPTURE_FILENAME_RE.test(input.filename) || !/^[a-f0-9]{64}$/u.test(input.sha256))) {
      throw new Error("Invalid capture delivery metadata");
    }
    await this.ensureIndexLoaded();
    const records = inputs.map(input => this.deliveryRecord(input));
    this.records = this.records.filter(r => !records.some(record =>
      (r.threadId === record.threadId && r.requestId === record.requestId) || r.imageId === record.imageId));
    this.records.push(...records);
    if (this.records.length > this.maxSaved) {
      this.records = this.records.slice(-this.maxSaved);
    }
    await this.saveIndex();
    return records;
  }

  private deliveryRecord(input: WatchCaptureDeliveryInput): WatchCaptureRecord {
    const imageId =
      "t3-image:" +
      createHash("sha256")
        .update(JSON.stringify(["watch-capture", input.threadId, input.filename, input.sha256]))
        .digest("hex")
        .slice(0, 32);
    const textHash = createHash("sha256").update(input.messageText.trim()).digest("hex");
    const label = captureLabelFor(input.mediaType, input.durationMs);
    const record: WatchCaptureRecord = {
      imageId,
      threadId: input.threadId,
      requestId: input.requestId,
      ...(input.messageId ? { messageId: input.messageId } : {}),
      filename: input.filename,
      mediaType: input.mediaType,
      sha256: input.sha256,
      label,
      textHash,
      createdAt: this.now(),
    };
    return record;
  }

  /** Older header-only messages may use a size match, but only among verified deliveries to this chat. */
  private async legacySize(record: WatchCaptureRecord): Promise<number> {
    const cached = this.legacySizes.get(record.filename);
    if (cached !== undefined) return cached;
    const file = await lstat(join(this.dir, record.filename)).catch(() => null);
    const size = file?.isFile() ? file.size : 0;
    if (size > 0) this.legacySizes.set(record.filename, size);
    return size;
  }

  async decorateSnapshot<T extends Pick<ChatSnapshot, "threadId" | "messages">>(snapshot: T): Promise<Omit<T, "messages"> & { messages: Array<T["messages"][number] & { images?: ChatImage[] }> }> {
    await this.ensureIndexLoaded();
    const threadRecords = this.records.filter(r => r.threadId === snapshot.threadId && CAPTURE_FILENAME_RE.test(r.filename));
    let sizes: Promise<number[]> | undefined;
    let changed = false;
    const messages = await Promise.all(
      snapshot.messages.map(async message => {
        const matched: ChatImage[] = [];
        for (const rec of threadRecords) {
          const byReq = Boolean(message.watchRequestId && message.watchRequestId === rec.requestId);
          const byMsgId = Boolean(rec.messageId && (message.id === rec.messageId || message.id === `user:${rec.messageId}`));
          const byText =
            message.role === "user" &&
            message.text.trim().length > 0 &&
            createHash("sha256").update(message.text.trim()).digest("hex") === rec.textHash;
          if (byReq || byMsgId || byText) {
            matched.push({ id: rec.imageId, label: rec.label, ...(rec.mediaType === "video/mp4" ? { video: true as const } : {}) });
          }
        }
        if (matched.length === 0 && message.role === "user" && threadRecords.length > 0) {
          const filename = BACKFILL_PATH_RE.exec(message.text)?.[1];
          let candidates: WatchCaptureRecord[] = [];
          if (filename) {
            candidates = threadRecords.filter(record => record.filename === filename);
          } else {
            const header = HEADER_CAPTURE_RE.exec(message.text.trim());
            if (header) {
              const isVideo = header[1]!.startsWith("Watch screen recording");
              const sizeLabel = header[3]!.split("·").at(-1)?.trim();
              sizes ??= Promise.all(threadRecords.map(record => this.legacySize(record)));
              const bytes = await sizes;
              candidates = threadRecords.filter((record, index) => (record.mediaType === "video/mp4") === isVideo
                && bytes[index]! > 0 && formatBytes(bytes[index]!) === sizeLabel);
            }
          }
          if (candidates.length === 1) {
            const [record] = candidates;
            matched.push({ id: record!.imageId, label: record!.label, ...(record!.mediaType === "video/mp4" ? { video: true as const } : {}) });
          }
        }
        if (matched.length === 0) return message;
        const existing = message.images ?? [];
        const merged: ChatImage[] = [...existing];
        for (const img of matched) {
          if (merged.length >= MAX_CAPTURE_ATTACHMENTS) break;
          if (!merged.some(e => e.id === img.id)) merged.push(img);
        }
        if (merged.length === existing.length) return message;
        changed = true;
        return { ...message, images: merged };
      }),
    );
    return changed ? { ...snapshot, messages } : snapshot;
  }

  async readVideoChunk(threadId: string, imageId: string, offset: number) {
    const chunkSize = 144 * 1024;
    if (!Number.isSafeInteger(offset) || offset < 0 || offset >= MAX_CAPTURE_TOTAL_BYTES || offset % chunkSize !== 0) return undefined;
    await this.ensureIndexLoaded();
    const entry = this.records.find(r => r.threadId === threadId && r.imageId === imageId && r.mediaType === "video/mp4");
    if (!entry) return undefined;
    return this.withCaptureFile(entry.filename, async (handle, size) => {
      if (offset >= size) return undefined;
      const bytes = Buffer.alloc(Math.min(chunkSize, size - offset));
      const { bytesRead } = await handle.read(bytes, 0, bytes.length, offset);
      if (bytesRead !== bytes.length) throw new Error("Incomplete clip read");
      return { size, sha256: entry.sha256, dataBase64: bytes.toString("base64") };
    });
  }

  private async readAuthorizedCaptureBytes(filename: string, expectedType: WatchCaptureMediaType): Promise<Buffer> {
    return this.withCaptureFile(filename, async (handle, size) => {
      const buf = Buffer.alloc(size);
      const { bytesRead } = await handle.read(buf, 0, size, 0);
      if (bytesRead !== size) throw new Error("Incomplete capture read");
      validateCaptureBytes(expectedType, buf);
      return buf;
    });
  }

  private async withCaptureFile<T>(filename: string, read: (handle: import("node:fs/promises").FileHandle, size: number) => Promise<T>): Promise<T> {
    if (!CAPTURE_FILENAME_RE.test(filename)) throw new Error("Invalid capture filename");
    const rootReal = await realpath(this.dir).catch(() => null);
    if (!rootReal) throw new Error("Capture directory unavailable");
    const candidatePath = join(this.dir, filename);
    const actual = await realpath(candidatePath).catch(() => null);
    if (!actual || !insideDir(rootReal, actual)) throw new Error("Capture file outside directory");
    const handle = await open(actual, constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK);
    try {
      const info = await handle.stat();
      if ((await realpath(candidatePath)) !== actual) throw new Error("Capture path changed");
      const authorized = await stat(actual);
      if (info.ino !== authorized.ino || info.dev !== authorized.dev) throw new Error("Capture inode changed");
      if (!info.isFile() || info.size < 12 || info.size > MAX_CAPTURE_TOTAL_BYTES) throw new Error("Capture file size invalid");
      return await read(handle, info.size);
    } finally {
      await handle.close();
    }
  }

  async readChatImage(threadId: string, imageId: string, thumbnail: boolean): Promise<string | undefined> {
    if (!CHAT_IMAGE_ID_RE.test(imageId)) return undefined;
    await this.ensureIndexLoaded();
    const entry = this.records.find(r => r.threadId === threadId && r.imageId === imageId);
    if (!entry) return undefined;

    const rawBytes = await this.readAuthorizedCaptureBytes(entry.filename, entry.mediaType);
    const tmpDir = await mkdtemp(join(tmpdir(), "agentic-wear-watch-media-"));
    await chmod(tmpDir, 0o700);
    try {
      let rasterInput = join(tmpDir, "source");
      if (entry.mediaType === "video/mp4") {
        const clipPath = join(tmpDir, "clip.mp4");
        await writeFile(clipPath, rawBytes, { mode: 0o600 });
        const maxEdge = thumbnail ? "240" : "1000";
        await runExecFile("/usr/bin/qlmanage", ["-t", "-s", maxEdge, "-o", tmpDir, clipPath], {
          timeout: 5_000,
          maxBuffer: 16_384,
        });
        const posterPath = join(tmpDir, "clip.mp4.png");
        const posterBytes = await readFile(posterPath);
        validateCaptureBytes("image/png", posterBytes);
        posterBytes.fill(0);
        rasterInput = posterPath;
      } else {
        await writeFile(rasterInput, rawBytes, { mode: 0o600 });
      }

      const sipsOpts = { timeout: 3_000, maxBuffer: 8_192 };
      const { stdout } = await runExecFile("/usr/bin/sips", ["-g", "pixelWidth", "-g", "pixelHeight", rasterInput], sipsOpts);
      const width = Number(stdout.match(/pixelWidth: (\d+)/u)?.[1]);
      const height = Number(stdout.match(/pixelHeight: (\d+)/u)?.[1]);
      if (!(width > 0 && height > 0 && width <= 12_000 && height <= 12_000 && width * height <= 32_000_000)) {
        throw new Error("Capture dimensions exceed Watch preview limits");
      }
      const outputJpg = join(tmpDir, "watch.jpg");
      const encodes = thumbnail ? ([["240", "normal"]] as const) : ([["1000", "normal"], ["720", "low"]] as const);
      for (const [edge, quality] of encodes) {
        await runExecFile(
          "/usr/bin/sips",
          ["-s", "format", "jpeg", "-s", "formatOptions", quality, "-Z", edge, rasterInput, "--out", outputJpg],
          sipsOpts,
        );
        if ((await stat(outputJpg)).size <= MAX_WATCH_IMAGE_REPLY_BYTES) break;
      }
      const outBytes = await readFile(outputJpg);
      try {
        if (
          outBytes.byteLength < 3 ||
          outBytes.byteLength > MAX_WATCH_IMAGE_REPLY_BYTES ||
          outBytes[0] !== 0xff ||
          outBytes[1] !== 0xd8 ||
          outBytes[2] !== 0xff
        ) {
          throw new Error("Encoded Watch preview is not a valid bounded JPEG");
        }
        return outBytes.toString("base64");
      } finally {
        outBytes.fill(0);
      }
    } finally {
      rawBytes.fill(0);
      await rm(tmpDir, { recursive: true, force: true }).catch(() => undefined);
    }
  }

  async acceptChunk(input: WatchCaptureChunkInput): Promise<WatchCaptureAcceptResult> {
    const nowMs = this.now();
    this.pruneExpired(nowMs);
    const { captureId, chunkIndex, chunkCount, mediaType, dataBase64, sha256 } = input;
    if (!Number.isInteger(chunkIndex) || !Number.isInteger(chunkCount) ||
        chunkCount < 1 || chunkCount > MAX_CAPTURE_CHUNKS || chunkIndex < 0 || chunkIndex >= chunkCount) {
      throw new Error("Invalid capture chunk indices");
    }
    const decoded = Buffer.from(dataBase64, "base64");
    if (decoded.byteLength < 1 || decoded.byteLength > MAX_CAPTURE_CHUNK_BYTES) {
      throw new Error("Capture chunk size is outside the allowed limit");
    }

    let entry = this.pending.get(captureId);
    if (!entry) {
      if (this.pending.size >= MAX_PENDING_CAPTURES) {
        throw new Error("Too many incomplete Watch captures in progress");
      }
      entry = { mediaType, chunkCount, createdAt: nowMs, updatedAt: nowMs, chunks: new Map() };
      this.pending.set(captureId, entry);
    } else if (entry.mediaType !== mediaType || entry.chunkCount !== chunkCount) {
      this.pending.delete(captureId);
      throw new Error("Capture chunk metadata did not match previous chunk");
    }

    entry.chunks.set(chunkIndex, decoded);
    entry.updatedAt = nowMs;

    let runningBytes = 0;
    for (const chunk of entry.chunks.values()) runningBytes += chunk.byteLength;
    if (runningBytes > MAX_CAPTURE_TOTAL_BYTES) {
      this.pending.delete(captureId);
      throw new Error("Captured media exceeds the maximum upload size");
    }

    if (entry.chunks.size < chunkCount) {
      return { complete: false, receivedChunks: entry.chunks.size, chunkCount };
    }

    this.pending.delete(captureId);
    const ordered: Buffer[] = [];
    for (let i = 0; i < chunkCount; i += 1) {
      const part = entry.chunks.get(i);
      if (!part) throw new Error(`Missing capture chunk ${i}`);
      ordered.push(part);
    }
    const full = Buffer.concat(ordered);
    validateCaptureBytes(mediaType, full);
    const actualSha256 = createHash("sha256").update(full).digest("hex");
    if (sha256 && actualSha256 !== sha256) {
      throw new Error("Capture integrity check failed");
    }

    await mkdir(this.dir, { recursive: true, mode: 0o700 });
    const filename = `watch-capture-${stampFor(nowMs)}-${safeTagFor(captureId)}.${extensionFor(mediaType)}`;
    const savedPath = join(this.dir, filename);
    const tmpPath = join(this.dir, `.tmp-${safeTagFor(captureId)}-${nowMs}`);
    await writeFile(tmpPath, full, { mode: 0o600 });
    try {
      await rename(tmpPath, savedPath);
    } catch (error) {
      await unlink(tmpPath).catch(() => undefined);
      throw error;
    }
    await this.pruneSaved();
    return { complete: true, filename, savedPath, byteLength: full.byteLength, mediaType, sha256: actualSha256, data: full };
  }
}

export function formatWatchCaptureMessage(input: {
  mediaType: WatchCaptureMediaType;
  savedPath: string;
  byteLength: number;
  buildCode?: number;
  screen?: string;
  textSize?: string;
  width?: number;
  height?: number;
  durationMs?: number;
  noteText?: string;
  noteError?: boolean;
  singleLine?: boolean;
  omitFilePath?: boolean;
}): string {
  const kindLabel = input.mediaType === "video/mp4"
    ? `[Watch screen recording${input.durationMs ? ` · ${(input.durationMs / 1000).toFixed(1)}s` : ""}]`
    : "[Watch screenshot]";
  const meta: string[] = [];
  if (input.buildCode !== undefined) meta.push(`Build ${input.buildCode}`);
  if (input.screen) meta.push(input.screen);
  if (input.textSize) meta.push(`${input.textSize} text`);
  if (input.width !== undefined && input.height !== undefined) meta.push(`${input.width}x${input.height}`);
  meta.push(formatBytes(input.byteLength));
  const header = `${kindLabel} (${meta.join(" · ")})`;
  const filePart = input.omitFilePath ? null : `File: ${input.savedPath}`;
  const note = input.noteText?.trim();
  if (input.singleLine) {
    // Browser ProseMirror editors normalize newlines, breaking exact insertion verification.
    const singleLineNote = note ? note.replace(/\s+/gu, " ").trim() : undefined;
    const base = filePart ? `${header} · ${filePart}` : header;
    if (singleLineNote) return `${base} — ${singleLineNote}`;
    if (input.noteError) return `${base} — (Voice note could not be transcribed.)`;
    return base;
  }
  const lines = filePart ? [header, filePart] : [header];
  if (note) {
    lines.push("", note);
  } else if (input.noteError) {
    lines.push("", "(Voice note could not be transcribed.)");
  }
  return lines.join("\n");
}
