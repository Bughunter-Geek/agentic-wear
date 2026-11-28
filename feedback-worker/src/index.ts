import { FeedbackRateLimit, DAY_WINDOW_MS, type Admission } from "./rate-limit.ts";
import type { WorkerEnv } from "./types.ts";
import { MAX_ATTACHMENT_BYTES, ValidationError, detectMediaSignature, extensionForMime, formatGitHubIssue, validateFeedbackPayload } from "./validation.ts";
import { publicImage } from "./image-privacy.ts";

export { FeedbackRateLimit };

const CORS_HEADERS: Record<string, string> = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Methods": "GET, POST, OPTIONS",
  "Access-Control-Allow-Headers": "Content-Type, X-Feedback-Id",
};

function jsonResponse(body: unknown, status = 200, extraHeaders: Record<string, string> = {}): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      "X-Content-Type-Options": "nosniff",
      ...CORS_HEADERS,
      ...extraHeaders,
    },
  });
}


const encoder = new TextEncoder();
const MAX_JSON = 64 * 1024;
const MAX_FORM = MAX_ATTACHMENT_BYTES + MAX_JSON;
const idPattern = /^[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}$/i;
type IssueReceipt = { ok: true; issueNumber: number; issueUrl: string };
type Background = (task: Promise<unknown>) => void;

function checkLength(request: Request, max: number): void {
  const declared = request.headers.get("content-length");
  if (declared !== null && (!/^\d+$/.test(declared) || Number(declared) > max)) throw new ValidationError("Request too large.", 413);
}

function boundedBody(request: Request, max: number) {
  let size = 0;
  const stream = request.body?.pipeThrough(new TransformStream<Uint8Array, Uint8Array>({
    transform(chunk, controller) {
      size += chunk.byteLength;
      if (size > max) throw new ValidationError("Request too large.", 413);
      controller.enqueue(chunk);
    },
  }));
  return { response: new Response(stream, { headers: { "Content-Type": request.headers.get("content-type") || "" } }), tooLarge: () => size > max };
}

function hex(bytes: ArrayBuffer): string {
  return Array.from(new Uint8Array(bytes), b => b.toString(16).padStart(2, "0")).join("");
}

async function rateTags(ip: string, secret: string, now: number): Promise<string[]> {
  const day = Math.floor(now / DAY_WINDOW_MS);
  const key = await crypto.subtle.importKey("raw", encoder.encode(secret), { name: "HMAC", hash: "SHA-256" }, false, ["sign"]);
  // Include yesterday in rolling quotas. The legacy digest is read-only during migration.
  const sign = async (date: number) => hex(await crypto.subtle.sign("HMAC", key, encoder.encode(`wear-feedback-rate-v2:${date}:${ip}`)));
  return await Promise.all([sign(day), sign(day - 1), crypto.subtle.digest("SHA-256", encoder.encode("feedback-ip-v1:" + ip)).then(hex)]);
}

async function ledger<T>(env: WorkerEnv, action: string, data: Record<string, unknown>): Promise<T> {
  const stub = env.FEEDBACK_RATE_LIMIT.get(env.FEEDBACK_RATE_LIMIT.idFromName("global"));
  const response = await stub.fetch("https://rate-limit/" + action, { method: "POST",
    headers: { "Content-Type": "application/json" }, body: JSON.stringify(data) });
  if (!response.ok) throw new Error("Feedback receipt storage unavailable");
  return await response.json() as T;
}

function issueReceipt(env: WorkerEnv, issueNumber: number): IssueReceipt {
  return { ok: true, issueNumber, issueUrl: `https://github.com/${env.GITHUB_OWNER || "Bughunter-Geek"}/${env.GITHUB_REPO || "agentic-wear"}/issues/${issueNumber}` };
}

function unconfirmed(): Response {
  return jsonResponse({ ok: false, uncertain: true, error: "Delivery unconfirmed. Check GitHub Issues before posting again." }, 409);
}

async function removeMedia(env: WorkerEnv, media: string): Promise<void> {
  if (env.FEEDBACK_MEDIA) await env.FEEDBACK_MEDIA.delete(media);
  else if (env.FEEDBACK_MEDIA_KV) await env.FEEDBACK_MEDIA_KV.delete(media);
}

async function handleIssueEvent(request: Request, env: WorkerEnv): Promise<Response> {
  const signature = request.headers.get("x-hub-signature-256") || "";
  if (!env.GITHUB_WEBHOOK_SECRET || !/^sha256=[a-f0-9]{64}$/.test(signature)) return new Response(null, { status: 403 });
  checkLength(request, 512 * 1024);
  const raw = await boundedBody(request, 512 * 1024).response.arrayBuffer();
  const mac = Uint8Array.from(signature.slice(7).match(/../g)!, byte => parseInt(byte, 16));
  const key = await crypto.subtle.importKey("raw", encoder.encode(env.GITHUB_WEBHOOK_SECRET), { name: "HMAC", hash: "SHA-256" }, false, ["verify"]);
  if (!await crypto.subtle.verify("HMAC", key, mac, raw)) return new Response(null, { status: 403 });
  if (request.headers.get("x-github-event") !== "issues") return new Response(null, { status: 204 });
  const event = JSON.parse(new TextDecoder().decode(raw));
  const repo = `${env.GITHUB_OWNER || "Bughunter-Geek"}/${env.GITHUB_REPO || "agentic-wear"}`;
  if (event.repository?.full_name?.toLowerCase() !== repo.toLowerCase() || !Number.isSafeInteger(event.issue?.number) ||
      !(event.action === "deleted" || (event.action === "edited" && typeof event.changes?.body?.from === "string"))) return new Response(null, { status: 204 });
  const prefix = (env.FEEDBACK_PUBLIC_ORIGIN || new URL(request.url).origin).replace(/\/+$/, "") + "/v1/media/";
  const oldBody = String(event.changes?.body?.from ?? "");
  const newBody = String(event.issue.body ?? "");
  const removed = oldBody.split(prefix).slice(1).map(part => /^[a-f0-9-]{36}\.(?:png|jpg|mp4)\b/i.exec(part)?.[0])
    .filter((key): key is string => !!key && !newBody.includes(prefix + key));
  if (event.action === "deleted" || removed.length) {
    const { media } = await ledger<{ media: string | null }>(env, "withdraw", { issue: event.issue.number, deleted: event.action === "deleted", removed });
    if (media) await removeMedia(env, media);
  }
  return new Response(null, { status: 204 });
}

async function parseSubmission(body: Response, contentType: string) {
  let payloadRaw: unknown;
  let attachmentBytes: Uint8Array | null = null;
  let attachmentDeclaredMime = "";

  if (contentType.includes("multipart/form-data")) {
    const form = await body.formData();
    const payloadEntry = form.get("payload");
    if (!payloadEntry) {
      throw new ValidationError("Missing payload JSON part.");
    }
    if (typeof payloadEntry !== "string" && payloadEntry.size > 64 * 1024) throw new ValidationError("Feedback details are too large.", 413);
    const payloadText = typeof payloadEntry === "string" ? payloadEntry : await (payloadEntry as File).text();
    if (payloadText.length > 64 * 1024) throw new ValidationError("Feedback details are too large.", 413);
    try {
      payloadRaw = JSON.parse(payloadText);
    } catch {
      throw new ValidationError("Malformed payload JSON.");
    }
    const fileEntry = form.get("attachment");
    if (fileEntry && typeof fileEntry !== "string") {
      const file = fileEntry as File;
      if (file.size > MAX_ATTACHMENT_BYTES) {
        throw new ValidationError("Attachment exceeds 4 MB limit.", 413);
      }
      attachmentDeclaredMime = file.type || "";
      attachmentBytes = new Uint8Array(await file.arrayBuffer());
    }
  } else if (contentType.includes("application/json")) {
    const rawText = await body.text();
    if (rawText.length > 64 * 1024) throw new ValidationError("Request too large.", 413);
    try {
      payloadRaw = JSON.parse(rawText);
    } catch {
      throw new ValidationError("Malformed JSON request.");
    }
  } else {
    throw new ValidationError("Expected multipart/form-data or application/json.", 415);
  }

  const parsed = validateFeedbackPayload(payloadRaw);
  let verifiedMime: "image/png" | "image/jpeg" | "video/mp4" | null = null;
  if (attachmentBytes) {
    if (attachmentBytes.byteLength > MAX_ATTACHMENT_BYTES) {
      throw new ValidationError("Attachment exceeds 4 MB limit.", 413);
    }
    verifiedMime = detectMediaSignature(attachmentBytes, attachmentDeclaredMime);
    if (!verifiedMime) {
      throw new ValidationError("Unsupported or invalid media file signature.");
    }
  }
  if (!parsed.note && !verifiedMime) {
    throw new ValidationError("Feedback must include a description or capture.");
  }

  return { parsed, bytes: attachmentBytes && verifiedMime ? publicImage(attachmentBytes, verifiedMime) : null, mime: verifiedMime };
}

function acceptsFeedbackMedia(env: WorkerEnv): boolean {
  return Boolean(env.GITHUB_WEBHOOK_SECRET && (env.FEEDBACK_MEDIA || env.FEEDBACK_MEDIA_KV));
}

export async function handleFeedbackRequest(request: Request, env: WorkerEnv, fetchImpl: typeof fetch = fetch, background?: Background): Promise<Response> {
  const url = new URL(request.url);
  if (request.method === "OPTIONS") return new Response(null, { status: 204, headers: CORS_HEADERS });
  if (request.method === "GET" && url.pathname === "/health") return jsonResponse({ ok: true, service: "agentic-wear-feedback", version: 1 });
  if (request.method === "GET" && url.pathname === "/v1/media-status") {
    return jsonResponse({ acceptsMedia: acceptsFeedbackMedia(env) });
  }
  if (request.method === "POST" && url.pathname === "/v1/github/events") return handleIssueEvent(request, env);
  if (request.method === "GET" && url.pathname.startsWith("/v1/media/")) {
    const key = url.pathname.slice("/v1/media/".length);
    if (!/^[a-f0-9-]{36}\.(?:png|jpg|mp4)$/i.test(key) || (!env.FEEDBACK_MEDIA && !env.FEEDBACK_MEDIA_KV)) {
      return jsonResponse({ error: "Not found" }, 404);
    }
    const ext = key.split(".").pop();
    const fallbackType = ext === "mp4" ? "video/mp4" : ext === "jpg" ? "image/jpeg" : "image/png";
    let bodyBuffer: ArrayBuffer | null = null;
    let resolvedType = fallbackType;
    if (env.FEEDBACK_MEDIA) {
      const object = await env.FEEDBACK_MEDIA.get(key);
      if (object) {
        bodyBuffer = await object.arrayBuffer();
        resolvedType = object.httpMetadata?.contentType || fallbackType;
      }
    } else if (env.FEEDBACK_MEDIA_KV) {
      const kvResult = await env.FEEDBACK_MEDIA_KV.getWithMetadata(key, "arrayBuffer");
      if (kvResult.value) {
        bodyBuffer = kvResult.value;
        resolvedType = kvResult.metadata?.contentType || fallbackType;
      }
    }
    if (!bodyBuffer) return jsonResponse({ error: "Not found" }, 404);
    return new Response(bodyBuffer, {
      status: 200,
      headers: {
        "Content-Type": resolvedType,
        "X-Content-Type-Options": "nosniff",
        "Content-Security-Policy": resolvedType === "video/mp4" ? "default-src 'none'; media-src 'self'" : "default-src 'none'",
        "Cache-Control": "private, max-age=86400",
      },
    });
  }
  if (request.method !== "POST" || url.pathname !== "/v1/feedback") return jsonResponse({ error: "Not found" }, 404);
  if (!env.GITHUB_TOKEN) return jsonResponse({ ok: false, definitive: true, error: "Feedback service unavailable." }, 503);
  const contentType = request.headers.get("content-type") || "";
  const multipart = contentType.toLowerCase().startsWith("multipart/form-data");
  if (!multipart && !contentType.toLowerCase().startsWith("application/json")) throw new ValidationError("Expected multipart/form-data or application/json.", 415);
  const bound = multipart ? MAX_FORM : MAX_JSON;
  checkLength(request, bound);
  const id = request.headers.get("x-feedback-id") ?? crypto.randomUUID();
  if (!idPattern.test(id)) throw new ValidationError("Invalid feedback submission ID.");
  const hashes = await rateTags(request.headers.get("cf-connecting-ip") || "unknown", env.FEEDBACK_RATE_SECRET || env.GITHUB_TOKEN, Date.now());
  const admission = await ledger<Admission>(env, "check", { id, hashes });
  if (admission.issueNumber) return jsonResponse(issueReceipt(env, admission.issueNumber));
  if (admission.uncertain) return unconfirmed();
  if (!admission.allowed) return jsonResponse({ ok: false, error: admission.reason || "Rate limit exceeded." }, 429,
    { "Retry-After": String(admission.retryAfterSeconds) });

  const body = boundedBody(request, bound);
  let submission;
  try {
    submission = await parseSubmission(body.response, contentType.toLowerCase());
    if (submission.bytes && !acceptsFeedbackMedia(env)) throw new ValidationError("Feedback attachments are temporarily unavailable.", 503);
  } catch (error) {
    if (!admission.repair) await ledger(env, "release", { id });
    if (body.tooLarge()) throw new ValidationError("Request too large.", 413);
    if (error instanceof ValidationError) throw error;
    throw new ValidationError("Invalid or incomplete feedback body.");
  }
  const { parsed, bytes, mime } = submission;
  const media = admission.repair?.media ?? (bytes && mime ? `${crypto.randomUUID()}.${extensionForMime(mime)}` : null);
  const base = (env.FEEDBACK_PUBLIC_ORIGIN || url.origin).replace(/\/+$/, "");
  const issue = formatGitHubIssue({ source: parsed.source, note: parsed.note, metadata: parsed.metadata,
    mediaUrl: media ? base + "/v1/media/" + media : null, mediaMime: mime });
  const owner = env.GITHUB_OWNER || "Bughunter-Geek";
  const repo = env.GITHUB_REPO || "agentic-wear";
  // The claim predates this request. An uncertain GitHub reply must never create a second issue.
  let created: { number?: number };
  if (admission.repair) {
    if (!bytes || !mime || !media?.endsWith("." + extensionForMime(mime)) ||
        hex(await crypto.subtle.digest("SHA-256", bytes as Uint8Array<ArrayBuffer>)) !== admission.repair.digest) return unconfirmed();
    created = { number: admission.repair.issue };
  } else try {
    const gh = await fetchImpl(`https://api.github.com/repos/${owner}/${repo}/issues`, {
      method: "POST", redirect: "manual",
      headers: { Authorization: `Bearer ${env.GITHUB_TOKEN}`, Accept: "application/vnd.github+json",
        "Content-Type": "application/json", "User-Agent": "agentic-wear-feedback-worker/1", "X-GitHub-Api-Version": "2022-11-28" },
      body: JSON.stringify(issue),
    });
    if (!gh.ok) {
      if (gh.status < 400 || gh.status >= 500 || gh.status === 408) return unconfirmed();
      await ledger(env, "release", { id });
      return jsonResponse({ ok: false, definitive: true, error: "Could not create GitHub issue right now." }, 502);
    }
    created = await gh.json() as { number?: number };
  } catch { return unconfirmed(); }
  if (!Number.isSafeInteger(created?.number) || Number(created.number) <= 0) return unconfirmed();
  const number = Number(created.number);

  // Only a confirmed issue gets publicly addressable bytes. Keep its removal receipt durably.
  if (media && bytes && mime) {
    try {
      const save = env.FEEDBACK_MEDIA
        ? env.FEEDBACK_MEDIA.put(media, bytes, { httpMetadata: { contentType: mime } })
        : env.FEEDBACK_MEDIA_KV!.put(media, bytes, { metadata: { contentType: mime } });
      const results = await Promise.allSettled([save, ledger(env, "associate", { id, issue: number, media })]);
      if (results.some(result => result.status === "rejected")) throw new Error("Attachment receipt incomplete");
    } catch {
      const digest = hex(await crypto.subtle.digest("SHA-256", bytes as Uint8Array<ArrayBuffer>));
      const record = await ledger<{ withdrawn: boolean }>(env, "repair", { id, issue: number, media, digest });
      if (record.withdrawn) await removeMedia(env, media);
      return unconfirmed();
    }
  }
  const finish = ledger<{ withdrawn: boolean }>(env, "finish", { id, issue: number, media }).then(async receipt => {
    if (media && receipt.withdrawn) await removeMedia(env, media);
  });
  if (background) background(finish);
  else await finish;
  return jsonResponse(issueReceipt(env, number), 201);
}

export default {
  async fetch(request: Request, env: WorkerEnv, ctx?: { waitUntil(task: Promise<unknown>): void }): Promise<Response> {
    try { return await handleFeedbackRequest(request, env, fetch, ctx ? task => ctx.waitUntil(task) : undefined); }
    catch (error) {
      if (error instanceof ValidationError) return jsonResponse({ ok: false, definitive: true, error: error.message }, error.status);
      console.error("feedback_worker_error", { name: error instanceof Error ? error.name : "Error" });
      return unconfirmed();
    }
  },
};
