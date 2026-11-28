import { createHash, randomUUID } from "node:crypto";
import { constants } from "node:fs";
import { lstat, open, rename, unlink, writeFile } from "node:fs/promises";
import { homedir } from "node:os";
import { dirname, join } from "node:path";
import { z } from "zod";
import { cloudCapabilitiesSchema, cloudSelectionRequestSchema } from "./cloud-picker.js";
import { nativeVoiceEventSchema, nativeVoiceReadinessSchema } from "./native-dot-protocol.js";

// Local capability, never a ChatGPT credential. Both ends must opt into the
// same explicit thread allowlist and current authenticated Watch pairing.
const id = z.string().min(1).max(128).regex(/^[A-Za-z0-9_.:-]+$/u);
const time = z.number().int().nonnegative();
export const desktopCloudConfigSchema = z.object({
  version: z.literal(1), enabled: z.boolean(),
  capability: z.string().regex(/^[a-f0-9]{64}$/u),
  pairBinding: z.string().regex(/^[a-f0-9]{64}$/u),
  targets: z.array(z.object({ hostId: z.literal("durable"), threadId: id,
    title: z.string().min(1).max(200), url: z.string().url().max(300).optional(),
    dotNamespace: z.string().regex(/^[a-f0-9]{32}$/u).optional(), sendEnabled: z.boolean().optional() }).strict()).min(1).max(4),
  reconcileMs: z.number().int().min(1_000).max(10_000).default(2_000),
  // Every open https://chatgpt.com/local/<uuid> tab becomes a session. Absent means true.
  autoCloudChats: z.boolean().optional(),
  receiveOnly: z.boolean().optional(),
}).strict().refine(value => !value.receiveOnly || (value.autoCloudChats === false && !value.targets.some(target => target.sendEnabled)),
  "A receive-only receiver must disable discovery and sending").refine((value) => new Set(value.targets.map((t) => t.threadId)).size === value.targets.length);
export type DesktopCloudConfig = z.infer<typeof desktopCloudConfigSchema>;
export const MAX_DYNAMIC_CLOUD_CHATS = 8;
export const DYNAMIC_CLOUD_OWN_MS = 10 * 60_000;
export const DEFAULT_CLOUD_CHAT_TITLE = "Codex cloud chat";
const LOCAL_CHAT_URL = /^https:\/\/chatgpt\.com\/local\/([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})$/u;
const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/u;
/** Thread id of a valid `https://chatgpt.com/local/<uuid>` URL (no query or hash), else null. */
export function localCloudChatThreadId(url: string): string | null { return LOCAL_CHAT_URL.exec(url)?.[1] ?? null; }
export function isCloudChatUuid(value: unknown): value is string { return typeof value === "string" && UUID.test(value); }
export function autoCloudChatsEnabled(config: Pick<DesktopCloudConfig, "autoCloudChats" | "receiveOnly"> | null | undefined): boolean {
  return Boolean(config && !config.receiveOnly && config.autoCloudChats !== false);
}
export const CLOUD_FRAME_BYTES = 256 * 1024;
export const CLOUD_COMMAND_FRAME_BYTES = 768 * 1024;
export const MAX_CLOUD_IMAGE_BYTES = 450_000;
export const MAX_CLOUD_IMAGE_BASE64_CHARS = 600_000;
export const MAX_CLOUD_VIDEO_BYTES = 4_500_000;
export const MAX_CLOUD_MEDIA_CHUNK_BYTES = 400_000;
export const MAX_CLOUD_MEDIA_CHUNK_BASE64_CHARS = 533_336;
export const MAX_CLOUD_MEDIA_CHUNKS = 12;
export const CLOUD_IMAGE_FILENAME_RE = /^watch-capture-[0-9]{8}-[0-9]{6}-[A-Za-z0-9_-]{1,12}\.(?:png|jpg)$/u;
export const CLOUD_VIDEO_FILENAME_RE = /^watch-capture-[0-9]{8}-[0-9]{6}-[A-Za-z0-9_-]{1,12}\.mp4$/u;
export const CLOUD_MEDIA_FILENAME_RE = /^watch-capture-[0-9]{8}-[0-9]{6}-[A-Za-z0-9_-]{1,12}\.(?:png|jpg|mp4)$/u;
export const CLOUD_IMAGE_SHA256_RE = /^[a-f0-9]{64}$/u;
const ALLOWED_CLOUD_MP4_BRANDS = new Set(["isom", "mp41", "mp42", "avc1", "iso2", "iso5", "iso6", "M4V ", "qt  "]);

export function hasCloudMp4Magic(bytes: Buffer): boolean {
  if (bytes.byteLength < 16) return false;
  const boxSize = bytes.readUInt32BE(0);
  if (boxSize < 16 || boxSize > 256 || boxSize > bytes.byteLength) return false;
  if (bytes[4] !== 0x66 || bytes[5] !== 0x74 || bytes[6] !== 0x79 || bytes[7] !== 0x70) return false;
  return ALLOWED_CLOUD_MP4_BRANDS.has(bytes.toString("ascii", 8, 12));
}
export const CLOUD_MAX_AGE_MS = 60_000;
// Sidebar metadata confers discovery only. Sending and voice still require a
// separately observed live page and the existing document/identity checks.
export const cloudDirectoryEntrySchema = z.object({
  threadId: z.string().regex(UUID), title: z.string().trim().min(1).max(200), working: z.boolean(),
}).strict();
export type CloudDirectoryEntry = z.infer<typeof cloudDirectoryEntrySchema>;
const openThreadId = z.union([z.string().regex(UUID), z.string().regex(/^dot:[A-Za-z0-9_-]{1,128}$/)]);
export const cloudOpenSchema = z.object({ version: z.literal(1), kind: z.literal("open-cloud-chat"),
  requestId: id, threadId: openThreadId, expiresAt: time, refreshPicker: z.boolean().optional(),
  pickerExpiresAt: time.optional(), refreshVoice: z.boolean().optional(),
  // Asks an idle page to reload so it shows settings a native send changed. The page alone decides whether that is safe.
  resyncSettings: z.boolean().optional() }).strict();
export type CloudOpen = z.infer<typeof cloudOpenSchema>;
/** Why a receiver could not open a chat: a closed set the receiver chooses from facts it already holds. The bridge maps each
 * value to its own sentence; page text, identifiers and any other detail never cross this boundary. */
export const cloudOpenReasonSchema = z.enum(["no-page", "silent", "blocked", "vpn-off", "vpn-blocked"]);
export type CloudOpenReason = z.infer<typeof cloudOpenReasonSchema>;
export const cloudOpenResultSchema = z.object({ requestId: id, threadId: openThreadId,
  opened: z.boolean(), reason: cloudOpenReasonSchema.optional() }).strict()
  .refine(result => !result.opened || result.reason === undefined, "An opened chat has no failure reason");
export type CloudOpenResult = z.infer<typeof cloudOpenResultSchema>;
export function desktopCloudConfigPath(): string { return join(homedir(), ".agentic-wear", "desktop-cloud.json"); }
export function desktopCloudSocketPath(configFile: string): string { return join(dirname(configFile), "desktop-cloud.sock"); }
export function desktopCloudPairBinding(pair: { pairId: string; bridgePublicKey: string; watchPublicKey: string | null }): string {
  return createHash("sha256").update(JSON.stringify([pair.pairId, pair.bridgePublicKey, pair.watchPublicKey])).digest("hex");
}
export async function readPrivateJson(path: string): Promise<unknown | null> {
  let file;
  try { file = await open(path, constants.O_RDONLY | constants.O_NOFOLLOW); }
  catch (error) { if ((error as NodeJS.ErrnoException).code === "ENOENT") return null; throw error; }
  try {
    const stat = await file.stat(), parent = await lstat(dirname(path));
    if (!stat.isFile() || stat.size > CLOUD_FRAME_BYTES || (stat.mode & 0o077) !== 0 ||
        !parent.isDirectory() || (parent.mode & 0o077) !== 0 ||
        stat.uid !== process.getuid?.() || parent.uid !== stat.uid) throw new Error("Cloud receiver files must be private and owned by this user");
    return JSON.parse(await file.readFile("utf8")) as unknown;
  } finally { await file.close(); }
}
export async function readDesktopCloudConfig(path: string): Promise<DesktopCloudConfig | null> {
  const raw = await readPrivateJson(path);
  if (raw === null) return null;
  const config = desktopCloudConfigSchema.parse(raw);
  // The original single-chat helper promised receive-only and omitted these flags.
  const [only] = config.targets;
  if (config.receiveOnly === undefined && config.autoCloudChats === undefined && config.targets.length === 1 &&
      only && !only.url && !only.dotNamespace && !only.sendEnabled) {
    return { ...config, receiveOnly: true, autoCloudChats: false };
  }
  return config;
}
export async function writePrivateJson(path: string, value: unknown): Promise<void> {
  const temporary = `${path}.${randomUUID()}.tmp`;
  await writeFile(temporary, `${JSON.stringify(value)}\n`, { mode: 0o600, flag: "wx" });
  try { await rename(temporary, path); }
  finally { await unlink(temporary).catch((error: NodeJS.ErrnoException) => { if (error.code !== "ENOENT") throw error; }); }
}
const cloudModelField = z.string().min(1).max(128).regex(/^[A-Za-z0-9_.:/ -]+$/u);
export const browserQuestionSchema = z.object({
  id: z.string().regex(/^browser-question:[0-9a-f-]{36}$/u), turnId: id,
  title: z.string().min(1).max(1000), options: z.array(z.string().min(1).max(300)).max(4),
}).strict();
/** Current browser queue UI only; never proof of server acceptance or a native turn ID. */
export const browserQueueEntrySchema = z.object({
  id: id, text: z.string().max(4000),
  state: z.enum(["queued", "sending", "blocked", "uncertain"]), watchRequestId: id.optional(),
  failed: z.boolean().optional(),
}).strict();
export type BrowserQueueEntry = z.infer<typeof browserQueueEntrySchema>;
// Durable private recovery, independent of the browser's currently visible queue.
export const savedBrowserDraftSchema = z.object({
  id:z.string().uuid(), watchRequestId:id, text:z.string().min(1).max(4000),
  delivery:z.literal("unconfirmed"), retired:z.boolean(), savedAt:time,
}).strict();
export type SavedBrowserDraft = z.infer<typeof savedBrowserDraftSchema>;
export const cloudSnapshotSchema = z.object({
  threadId: id, title: z.string().max(200), status: z.enum(["active", "idle", "error", "notLoaded"]),
  statusSourceId: z.string().uuid().optional(),
  activeTurnId: id.optional(),
  compacting: z.boolean().optional(),
  cloudCapabilities: cloudCapabilitiesSchema.optional(),
  inputReady: z.boolean().optional(), historyLoading:z.boolean().optional(),
  browserQueue: z.array(browserQueueEntrySchema).max(16).optional(),
  savedBrowserDrafts: z.array(savedBrowserDraftSchema).max(16).optional(),
  nativeVoice: z.boolean().optional(),
  nativeVoiceReadiness: nativeVoiceReadinessSchema.optional(),
  voiceButtonEffort: z.string().min(1).max(64).optional(),
  cloudModel: cloudModelField.optional(), cloudModels: z.array(cloudModelField).max(24).optional(),
  cloudEffort: z.object({ index: z.number().int().min(0).max(9), label: z.string().min(1).max(64) }).strict().optional(),
  cloudEfforts: z.array(z.string().min(1).max(64)).max(10).optional(),
  messages: z.array(z.object({ id, turnId: id, watchRequestId:id.optional(), role: z.enum(["user", "assistant"]),
    kind: z.literal("message"), text: z.string().max(4_000),
    phase: z.enum(["commentary", "final_answer", "unknown"]), approvalId: z.null(),
    canControl: z.literal(false), resolved: z.literal(true),
    questions: z.array(z.object({title:z.string().min(1).max(1000),options:z.array(z.string().min(1).max(300)).max(4)}).strict()).max(1).optional(),
    questionItemId: z.string().regex(/^browser-question:[0-9a-f-]{36}$/u).optional(), answered:z.boolean().optional() }).strict()).max(120),
}).strict();
export type CloudSnapshot = z.infer<typeof cloudSnapshotSchema>;
export const cloudTerminalSchema = z.object({
  eventId: id, threadId: id, turnId: id, requestId: id.optional(),
  kind: z.enum(["terminal.completed", "terminal.failed", "terminal.interrupted"]),
  turnScope: z.literal("topLevel"), title: z.string().max(200), detail: z.string().max(400),
  occurredAt: time, nativeCompletedAt: time.nullable(), observedAt: time,
  source: z.enum(["notification", "reconcile", "browser-ui"]),
}).strict();
export type CloudTerminal = z.infer<typeof cloudTerminalSchema>;
export function cloudEventId(threadId: string, turnId: string, kind: string): string {
  return `desktop-cloud:${createHash("sha256").update(JSON.stringify([threadId, turnId, kind])).digest("hex")}`;
}
function hasCloudImageMagic(bytes: Buffer, mimeType: "image/png" | "image/jpeg"): boolean {
  if (mimeType === "image/png") {
    return (
      bytes.byteLength >= 8 &&
      bytes[0] === 0x89 &&
      bytes[1] === 0x50 &&
      bytes[2] === 0x4e &&
      bytes[3] === 0x47 &&
      bytes[4] === 0x0d &&
      bytes[5] === 0x0a &&
      bytes[6] === 0x1a &&
      bytes[7] === 0x0a
    );
  }
  return bytes.byteLength >= 3 && bytes[0] === 0xff && bytes[1] === 0xd8 && bytes[2] === 0xff;
}

export const cloudImageAttachmentSchema = z.object({
  kind: z.literal("image"),
  mimeType: z.enum(["image/png", "image/jpeg"]),
  filename: z.string().regex(CLOUD_IMAGE_FILENAME_RE),
  byteLength: z.number().int().min(12).max(MAX_CLOUD_IMAGE_BYTES),
  sha256: z.string().regex(CLOUD_IMAGE_SHA256_RE),
  dataBase64: z.string().min(16).max(MAX_CLOUD_IMAGE_BASE64_CHARS).regex(/^[A-Za-z0-9+/]+={0,2}$/u),
}).strict().superRefine((value, ctx) => {
  const expectedExt = value.mimeType === "image/png" ? ".png" : ".jpg";
  if (!value.filename.endsWith(expectedExt)) {
    ctx.addIssue({ code: z.ZodIssueCode.custom, path: ["filename"], message: "Image filename extension does not match MIME type" });
    return;
  }
  if (value.dataBase64.length % 4 !== 0) {
    ctx.addIssue({ code: z.ZodIssueCode.custom, path: ["dataBase64"], message: "Image payload must be valid padded base64" });
    return;
  }
  const decoded = Buffer.from(value.dataBase64, "base64");
  try {
    if (decoded.byteLength !== value.byteLength || decoded.toString("base64") !== value.dataBase64) {
      ctx.addIssue({ code: z.ZodIssueCode.custom, path: ["dataBase64"], message: "Image payload size or encoding mismatch" });
      return;
    }
    if (!hasCloudImageMagic(decoded, value.mimeType)) {
      ctx.addIssue({ code: z.ZodIssueCode.custom, path: ["dataBase64"], message: "Image magic bytes do not match declared MIME type" });
      return;
    }
    const actualSha256 = createHash("sha256").update(decoded).digest("hex");
    if (actualSha256 !== value.sha256) {
      ctx.addIssue({ code: z.ZodIssueCode.custom, path: ["sha256"], message: "Image SHA-256 checksum mismatch" });
    }
  } finally {
    decoded.fill(0);
  }
});
export type CloudImageAttachment = z.infer<typeof cloudImageAttachmentSchema>;

export const cloudInlineVideoAttachmentSchema = z.object({
  kind: z.literal("video"),
  mimeType: z.literal("video/mp4"),
  filename: z.string().regex(CLOUD_VIDEO_FILENAME_RE),
  byteLength: z.number().int().min(16).max(MAX_CLOUD_IMAGE_BYTES),
  sha256: z.string().regex(CLOUD_IMAGE_SHA256_RE),
  dataBase64: z.string().min(20).max(MAX_CLOUD_IMAGE_BASE64_CHARS).regex(/^[A-Za-z0-9+/]+={0,2}$/u),
}).strict().superRefine((value, ctx) => {
  if (value.dataBase64.length % 4 !== 0) {
    ctx.addIssue({ code: z.ZodIssueCode.custom, path: ["dataBase64"], message: "Video payload must be valid padded base64" });
    return;
  }
  const decoded = Buffer.from(value.dataBase64, "base64");
  try {
    if (decoded.byteLength !== value.byteLength || decoded.toString("base64") !== value.dataBase64) {
      ctx.addIssue({ code: z.ZodIssueCode.custom, path: ["dataBase64"], message: "Video payload size or encoding mismatch" });
      return;
    }
    if (!hasCloudMp4Magic(decoded)) {
      ctx.addIssue({ code: z.ZodIssueCode.custom, path: ["dataBase64"], message: "Video magic bytes do not match ISO MP4 header" });
      return;
    }
    const actualSha256 = createHash("sha256").update(decoded).digest("hex");
    if (actualSha256 !== value.sha256) {
      ctx.addIssue({ code: z.ZodIssueCode.custom, path: ["sha256"], message: "Video SHA-256 checksum mismatch" });
    }
  } finally {
    decoded.fill(0);
  }
});

export const cloudStagedVideoAttachmentSchema = z.object({
  kind: z.literal("video"),
  stagedTransferId: z.string().uuid(),
  chunkCount: z.number().int().min(1).max(MAX_CLOUD_MEDIA_CHUNKS),
  mimeType: z.literal("video/mp4"),
  filename: z.string().regex(CLOUD_VIDEO_FILENAME_RE),
  byteLength: z.number().int().min(16).max(MAX_CLOUD_VIDEO_BYTES),
  sha256: z.string().regex(CLOUD_IMAGE_SHA256_RE),
}).strict();

export const cloudMediaAttachmentSchema = z.union([
  cloudImageAttachmentSchema,
  cloudInlineVideoAttachmentSchema,
  cloudStagedVideoAttachmentSchema,
]);
export type CloudMediaAttachment = z.infer<typeof cloudMediaAttachmentSchema>;

export const cloudMediaChunkSchema = z.object({
  version: z.literal(1),
  kind: z.literal("send-media-chunk"),
  transferId: z.string().uuid(),
  threadId: id,
  chunkIndex: z.number().int().min(0).max(MAX_CLOUD_MEDIA_CHUNKS - 1),
  chunkCount: z.number().int().min(1).max(MAX_CLOUD_MEDIA_CHUNKS),
  byteLength: z.number().int().min(1).max(MAX_CLOUD_MEDIA_CHUNK_BYTES),
  dataBase64: z.string().min(4).max(MAX_CLOUD_MEDIA_CHUNK_BASE64_CHARS).regex(/^[A-Za-z0-9+/]+={0,2}$/u),
  expiresAt: time,
}).strict().superRefine((value, ctx) => {
  if (value.chunkIndex >= value.chunkCount) {
    ctx.addIssue({ code: z.ZodIssueCode.custom, path: ["chunkIndex"], message: "Media chunk index out of range" });
    return;
  }
  if (value.dataBase64.length % 4 !== 0) {
    ctx.addIssue({ code: z.ZodIssueCode.custom, path: ["dataBase64"], message: "Media chunk must be valid padded base64" });
    return;
  }
  const decoded = Buffer.from(value.dataBase64, "base64");
  try {
    if (decoded.byteLength !== value.byteLength || decoded.toString("base64") !== value.dataBase64) {
      ctx.addIssue({ code: z.ZodIssueCode.custom, path: ["dataBase64"], message: "Media chunk size or encoding mismatch" });
    }
  } finally {
    decoded.fill(0);
  }
});
export type CloudMediaChunk = z.infer<typeof cloudMediaChunkSchema>;

export const cloudSendSchema = z.object({version:z.literal(1), kind:z.literal("send"),
  requestId:id, threadId:id, text:z.string().trim().min(1).max(4000), expiresAt:time, checkOnly:z.boolean().optional(),
  model:cloudModelField.optional(), effortIndex:z.number().int().min(0).max(9).optional(),
  selection: cloudSelectionRequestSchema.optional(),
  questionItemId:z.string().regex(/^browser-question:[0-9a-f-]{36}$/u).optional(),
  attachment: cloudMediaAttachmentSchema.optional()}).strict();
export type CloudSend = z.infer<typeof cloudSendSchema>;
export const cloudSendResultSchema = z.object({requestId:id, threadId:id,
  outcome:z.enum(["accepted","rejected","uncertain"]), messageId:id.optional(), nativeTurnId:id.optional(),
  notSent:z.literal(true).optional(),
  browserQueue: browserQueueEntrySchema.omit({text:true,watchRequestId:true}).optional(),
  message:z.string().max(400),
  verifiedSelection:z.object({model:cloudModelField,effortIndex:z.number().int().min(0).max(9).optional(),effortLabel:z.string().min(1).max(64).optional(),
    effortValue:z.string().min(1).max(64).optional(),basis:z.literal("browser-ui").optional(),backendAcknowledged:z.null().optional(),
    requested:cloudSelectionRequestSchema.optional()}).strict().optional()}).strict()
  .refine(value=>value.notSent!==true||value.outcome==="rejected", "Only a rejected pre-Send result can prove no dispatch");
export type CloudSendResult = z.infer<typeof cloudSendResultSchema>;
// The browser acknowledges the exact requested response only after the provider
// accepts its turn-rating request. A selected thumb is optimistic UI, not proof.
const feedbackIdentity = { requestId: id, threadId: id, turnId: id, itemId: id,
  rating: z.enum(["liked", "disliked"]) };
export const cloudFeedbackSchema = z.object({ version: z.literal(1), kind: z.literal("feedback"),
  ...feedbackIdentity, browserItemId: id, expiresAt: time }).strict();
export type CloudFeedback = z.infer<typeof cloudFeedbackSchema>;
export const cloudFeedbackResultSchema = z.object({ ...feedbackIdentity,
  outcome: z.enum(["accepted", "rejected", "uncertain"]), message: z.string().min(1).max(400),
  upstream: z.object({ kind: z.literal("codex-turn-rating"), httpStatus: z.number().int().min(200).max(299) }).strict().optional(),
}).strict().refine(value => value.outcome !== "accepted" || value.upstream !== undefined,
  "Feedback acceptance requires a matching upstream HTTP acknowledgement");
export type CloudFeedbackResult = z.infer<typeof cloudFeedbackResultSchema>;
const frame = { version: z.literal(1), id, streamId: z.string().uuid() };
export const cloudFrameSchema = z.discriminatedUnion("kind", [
  z.object({ ...frame, kind: z.literal("snapshot"), observedAt: time, snapshot: cloudSnapshotSchema }).strict(),
  z.object({ ...frame, kind: z.literal("directory"), sourceId: z.string().uuid(), observedAt: time, entries: z.array(cloudDirectoryEntrySchema).max(64) }).strict(),
  z.object({ ...frame, kind: z.literal("open-result"), result: cloudOpenResultSchema }).strict(),
  z.object({ ...frame, kind: z.literal("terminal"), event: cloudTerminalSchema }).strict(),
  z.object({ ...frame, kind: z.literal("reset") }).strict(),
  z.object({ ...frame, kind: z.literal("send-result"), result:cloudSendResultSchema }).strict(),
  z.object({ ...frame, kind: z.literal("feedback-result"), result: cloudFeedbackResultSchema }).strict(),
  z.object({ ...frame, kind: z.literal("native-voice-event"), event: nativeVoiceEventSchema }).strict(),
]);
export type CloudFrame = z.infer<typeof cloudFrameSchema>;
/** A receiver host drops its connection on a command it does not know, so it names the optional commands it accepts. */
export const CLOUD_FEATURE_RESYNC_SETTINGS = "resync-settings";
export const CLOUD_FEATURE_SEND_IMAGE = "send-image";
export const CLOUD_FEATURE_SEND_VIDEO = "send-video";
export const cloudHelloSchema = z.object({ version: z.literal(1), kind: z.literal("hello"),
  capability: z.string().length(64), pairBinding: z.string().length(64), streamId: z.string().uuid(),
  features: z.array(z.string().regex(/^[a-z0-9-]{1,32}$/u)).max(16).optional() }).strict();
export const cloudAckSchema = z.object({ version: z.literal(1), kind: z.literal("ack"), id }).strict();
export type CloudLog = (event: string, fields?: Record<string, string | number | boolean | null>) => void;
export const logDesktopCloud: CloudLog = (event, fields = {}) => console.info(JSON.stringify({
  level: "info", message: `desktop.cloud.${event}`, at: Date.now(), ...fields,
}));
