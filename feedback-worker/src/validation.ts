export const MAX_NOTE_CHARS = 4_000;
export const MAX_ATTACHMENT_BYTES = 4 * 1024 * 1024;
export const ALLOWED_SOURCES = new Set(["watch", "chrome"]);

const PLACEHOLDER_USERS = new Set([
  "example", "you", "YOU", "USER", "user", "username",
  "runner", "Shared", "private", "me", "YOUR_NAME",
]);
const PLACEHOLDER_ZROK = /^(?:your-[a-z-]+|example|name|<[^>]+>)$/i;
const PERSONAL_HOME_RE = /\/(?:Users|home)\/([A-Za-z0-9._-]+)\//g;
const ZROK_HOST_RE = /\b([a-z0-9-]+)\.shares?\.zrok\.io\b/gi;
const SECRET_PATTERNS: Array<[string, RegExp]> = [
  ["private key material", /-----BEGIN (?:RSA |EC |OPENSSH )?PRIVATE KEY-----/i],
  ["GitHub token", /\b(?:ghp|gho|ghs|ghr)_[A-Za-z0-9]{16,}\b|\bgithub_pat_[A-Za-z0-9_]{20,}\b/],
  ["API credential", /\bsk-(?:proj-|ant-|live-)?[A-Za-z0-9_-]{20,}\b/],
  ["hardcoded Dot identifier", /\/dots\/[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}~[a-f0-9]{32}/i],
];

const METADATA_KEYS = new Set([
  "appVersion",
  "buildCode",
  "releaseChannel",
  "watchModel",
  "wearOsVersion",
  "sdkInt",
  "theme",
  "amoled",
  "textSize",
  "screen",
  "privacyMasked",
  "extensionVersion",
  "hostStatus",
  "vpn",
  "dotLinked",
  "dotOpen",
  "dotTextReady",
  "dotVoiceReady",
  "voiceHookVersion",
  "privacyStatusOmitted",
]);

export type AllowedMimeType = "image/png" | "image/jpeg" | "video/mp4";

export function detectMediaSignature(bytes: Uint8Array, declaredMime: string): AllowedMimeType | null {
  if (bytes.byteLength < 12) return null;
  const isPng = bytes[0] === 0x89 && bytes[1] === 0x50 && bytes[2] === 0x4e && bytes[3] === 0x47
    && bytes[4] === 0x0d && bytes[5] === 0x0a && bytes[6] === 0x1a && bytes[7] === 0x0a;
  if (isPng && declaredMime === "image/png") return "image/png";

  const isJpeg = bytes[0] === 0xff && bytes[1] === 0xd8 && bytes[2] === 0xff;
  if (isJpeg && (declaredMime === "image/jpeg" || declaredMime === "image/jpg")) return "image/jpeg";

  const isFtyp = bytes[4] === 0x66 && bytes[5] === 0x74 && bytes[6] === 0x79 && bytes[7] === 0x70;
  if (isFtyp && declaredMime === "video/mp4") return "video/mp4";

  return null;
}

export function extensionForMime(mime: AllowedMimeType): string {
  if (mime === "image/png") return "png";
  if (mime === "image/jpeg") return "jpg";
  return "mp4";
}

export function findSensitiveContent(text: string): string | null {
  for (const [label, regex] of SECRET_PATTERNS) {
    if (regex.test(text)) return label;
  }
  for (const match of text.matchAll(PERSONAL_HOME_RE)) {
    if (!PLACEHOLDER_USERS.has(match[1])) return "personal home directory path";
  }
  for (const match of text.matchAll(ZROK_HOST_RE)) {
    if (!PLACEHOLDER_ZROK.test(match[1])) return "private relay tunnel address";
  }
  return null;
}

export function sanitizeMetadata(raw: unknown): Record<string, string | number | boolean> {
  const out: Record<string, string | number | boolean> = {};
  if (!raw || typeof raw !== "object" || Array.isArray(raw)) return out;
  const record = raw as Record<string, unknown>;
  for (const key of Object.keys(record)) {
    if (!METADATA_KEYS.has(key)) continue;
    const value = record[key];
    if (typeof value === "boolean") out[key] = value;
    else if (typeof value === "number" && Number.isFinite(value)) out[key] = value;
    else if (typeof value === "string") out[key] = value.trim().slice(0, 120);
  }
  return out;
}

export function validateFeedbackPayload(raw: unknown): {
  source: "watch" | "chrome";
  note: string;
  metadata: Record<string, string | number | boolean>;
} {
  if (!raw || typeof raw !== "object" || Array.isArray(raw)) {
    throw new ValidationError("Feedback payload must be a JSON object.");
  }
  const obj = raw as Record<string, unknown>;
  if (obj.version !== 1) throw new ValidationError("Unsupported payload version.");
  if (typeof obj.source !== "string" || !ALLOWED_SOURCES.has(obj.source)) {
    throw new ValidationError("Invalid feedback source.");
  }
  const note = typeof obj.note === "string" ? obj.note.trim() : "";
  if (note.length > MAX_NOTE_CHARS) {
    throw new ValidationError(`Note exceeds ${MAX_NOTE_CHARS} character limit.`);
  }
  const metadata = sanitizeMetadata(obj.metadata);
  const sensitiveInNote = findSensitiveContent(note);
  if (sensitiveInNote) {
    throw new ValidationError(`Removed before posting: appears to contain ${sensitiveInNote}.`);
  }
  const sensitiveInMeta = findSensitiveContent(JSON.stringify(metadata));
  if (sensitiveInMeta) {
    throw new ValidationError(`Metadata appears to contain ${sensitiveInMeta}.`);
  }
  return { source: obj.source as "watch" | "chrome", note, metadata };
}

export function formatGitHubIssue(args: {
  source: "watch" | "chrome";
  note: string;
  metadata: Record<string, string | number | boolean>;
  mediaUrl?: string | null;
  mediaMime?: AllowedMimeType | null;
}): { title: string; body: string; labels: string[] } {
  const sourceTag = args.source === "watch" ? "Watch" : "Chrome";
  const firstLine = (args.note.split(/\r?\n/).find((l) => l.trim().length > 0) || "").trim();
  const titleSummary = (firstLine || (args.mediaMime ? "Screen capture feedback" : "Alpha feedback")).slice(0, 72);
  const title = `[2.0 Beta 1][${sourceTag}] ${titleSummary}`;

  const sections: string[] = [];
  sections.push(`Submitted from **Agentic Wear (${sourceTag})**.`);
  if (args.source === "watch") {
    const masked = args.metadata.privacyMasked !== false;
    sections.push(
      masked
        ? "**Privacy mode:** ON (private chat text masked & clip audio muted)."
        : "**Privacy mode:** OFF (reporter chose to post screen text unmasked).",
    );
  }
  if (args.note) {
    sections.push("### Description\n" + args.note);
  }
  if (args.mediaUrl) {
    if (args.mediaMime === "video/mp4") {
      sections.push(`### Recording\n[Download screen recording (MP4)](${args.mediaUrl})`);
    } else {
      sections.push(`### Screenshot\n![Agentic Wear ${sourceTag} capture](${args.mediaUrl})`);
    }
  } else if (args.mediaMime) {
    sections.push(`### Attachment\n(${args.mediaMime} uploaded, media storage not configured)`);
  }

  const metaEntries = Object.entries(args.metadata);
  if (metaEntries.length > 0) {
    const rows = metaEntries.map(([k, v]) => `| \`${k}\` | ${String(v)} |`).join("\n");
    sections.push(`### Environment\n| Field | Value |\n| --- | --- |\n${rows}`);
  }

  return {
    title,
    body: sections.join("\n\n"),
    labels: ["alpha-feedback", args.source === "watch" ? "from-watch" : "from-chrome"],
  };
}

export class ValidationError extends Error {
  status: number;
  constructor(message: string, status = 400) {
    super(message);
    this.status = status;
  }
}
