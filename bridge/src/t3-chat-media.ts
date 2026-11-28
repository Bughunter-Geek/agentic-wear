import { execFile } from "node:child_process";
import { createHash } from "node:crypto";
import { constants } from "node:fs";
import { mkdtemp, open, readFile, realpath, rm, stat, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { extname, isAbsolute, join, relative, resolve, sep } from "node:path";
import { fileURLToPath } from "node:url";
import { promisify } from "node:util";

const run = promisify(execFile);
const MAX_SOURCE_BYTES = 12 * 1024 * 1024;
const MAX_REPLY_BYTES = 160 * 1024;
const extensions = new Set([".png", ".jpeg", ".jpg", ".webp"]);
const mimeExtensions: Record<string, string[]> = {
  "image/png": [".png"], "image/jpeg": [".jpg", ".jpeg"], "image/webp": [".webp"],
};
export type ChatImage = { id: string; label: string; prototype?: true; video?: true };
type Candidate = { image: ChatImage; paths: string[]; roots: string[] };

function imageLabel(value: string): string {
  return value.replace(/[\p{Cc}\p{Cf}]/gu, "").trim().slice(0, 80) || "Image";
}

function imageTarget(value: string): string | undefined {
  try {
    if (value.startsWith("file://")) return fileURLToPath(value);
    if (value.startsWith("sandbox:")) return decodeURIComponent(value.slice("sandbox:".length));
    if (/^[\w+.-]+:/u.test(value) || value.includes("\\")) return undefined;
    return decodeURIComponent(value);
  } catch { return undefined; }
}

export function chatImageCandidates(
  thread: string, message: string, role: string, text: string, serialized: string | null,
  userdata: string, projectRoots: string[],
): Candidate[] {
  const candidates: Candidate[] = [];
  const attachments = join(userdata, "attachments");
  const roots = [join(userdata, "browser-artifacts"), ...projectRoots.filter(isAbsolute)];
  function add(key: string, label: string, paths: string[], allowedRoots: string[]) {
    const prototype = /^(?:prototype|preview)\b/iu.test(label);
    const id = "t3-image:" + createHash("sha256").update(JSON.stringify([thread, message, key])).digest("hex").slice(0, 32);
    if (!candidates.some(entry => entry.image.id === id)) {
      candidates.push({ image: { id, label: imageLabel(label), ...(prototype ? { prototype: true } : {}) },
        paths, roots: allowedRoots });
    }
  }
  let stored: unknown;
  try { stored = serialized && JSON.parse(serialized); } catch { /* Older and malformed rows have no images. */ }
  if (Array.isArray(stored)) for (const entry of stored.slice(0, 30)) {
    if (candidates.length >= 4) break;
    if (entry?.type !== "image" || typeof entry.id !== "string" || !/^[A-Za-z0-9_-]{1,240}$/u.test(entry.id) ||
        typeof entry.name !== "string" || typeof entry.mimeType !== "string" || !Object.hasOwn(mimeExtensions, entry.mimeType)) continue;
    add(entry.id, entry.name, mimeExtensions[entry.mimeType]!.map(ext => join(attachments, entry.id + ext)), [attachments]);
  }
  if (role !== "assistant") return candidates;
  // Only explicit local image links from the assistant's reply. Ignore fenced examples and external URLs.
  for (const section of text.split(/^\s*(?:```|~~~).*$/mu).filter((_, index) => index % 2 === 0)) {
    for (const match of section.matchAll(/!?\[([^\]\n]{0,160})\]\(\s*(?:<([^>\n]+)>|([^()\n]+?))\s*\)/gu)) {
      if (candidates.length >= 4) return candidates;
      const target = imageTarget(match[2] ?? match[3] ?? "");
      if (!target || !extensions.has(extname(target).toLowerCase())) continue;
      const paths = isAbsolute(target) ? [resolve(target)] : projectRoots.filter(isAbsolute).map(root => resolve(root, target));
      const inside = paths.filter(path => roots.some(root => insideImageRoot(root, path)));
      if (inside.length) add(target, match[1] ?? "", inside, roots);
    }
  }
  return candidates;
}

function insideImageRoot(root: string, path: string): boolean {
  const suffix = relative(root, path);
  return suffix !== "" && !isAbsolute(suffix) && suffix.split(sep).every(part => !part.startsWith("."));
}

async function readSource(candidate: Candidate): Promise<Buffer> {
  const roots = await Promise.all(candidate.roots.map(path => realpath(path).catch(() => null)));
  for (const path of candidate.paths) {
    const actual = await realpath(path).catch(() => null);
    if (!actual || !roots.some(root => root && insideImageRoot(root, actual))) continue;
    const source = await open(actual, constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK);
    try {
      const info = await source.stat();
      // Resolve again after opening and compare the handle with the authorized path.
      if (await realpath(path) !== actual) continue;
      const authorized = await stat(actual);
      if (info.ino !== authorized.ino || info.dev !== authorized.dev) continue;
      if (!info.isFile() || info.size < 12 || info.size > MAX_SOURCE_BYTES) continue;
      const buffer = Buffer.alloc(info.size);
      const { bytesRead } = await source.read(buffer, 0, info.size, 0);
      if (bytesRead !== info.size) continue;
      if (buffer.subarray(0, 8).equals(Buffer.from("89504e470d0a1a0a", "hex")) ||
          buffer.subarray(0, 3).equals(Buffer.from("ffd8ff", "hex")) ||
          (buffer.toString("ascii", 0, 4) === "RIFF" && buffer.toString("ascii", 8, 12) === "WEBP")) return buffer;
    } finally { await source.close(); }
  }
  throw new Error("Image unavailable");
}

export async function renderChatImage(candidate: Candidate, thumbnail: boolean): Promise<string> {
  const source = await readSource(candidate);
  const directory = await mkdtemp(join(tmpdir(), "agentic-wear-image-"));
  try {
    const input = join(directory, "source");
    const output = join(directory, "watch.jpg");
    await writeFile(input, source, { mode: 0o600 });
    const options = { timeout: 2500, maxBuffer: 8192 };
    const { stdout } = await run("/usr/bin/sips", ["-g", "pixelWidth", "-g", "pixelHeight", input], options);
    const width = Number(stdout.match(/pixelWidth: (\d+)/u)?.[1]);
    const height = Number(stdout.match(/pixelHeight: (\d+)/u)?.[1]);
    if (!(width > 0 && height > 0 && width <= 12_000 && height <= 12_000 && width * height <= 32_000_000))
      throw new Error("Image dimensions exceed the Watch preview limit");
    const encodes = thumbnail ? [["240", "normal"]] as const : [["1000", "normal"], ["720", "low"]] as const;
    for (const [edge, quality] of encodes) {
      await run("/usr/bin/sips", ["-s", "format", "jpeg", "-s", "formatOptions", quality,
        "-Z", edge, input, "--out", output], options);
      if ((await stat(output)).size <= MAX_REPLY_BYTES) break;
    }
    if ((await stat(output)).size > MAX_REPLY_BYTES) throw new Error("Image too large");
    return (await readFile(output)).toString("base64");
  } finally { await rm(directory, { recursive: true, force: true }); }
}
