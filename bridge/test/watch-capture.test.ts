import { createHash } from "node:crypto";
import { mkdtemp, readdir, readFile, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { afterEach, describe, expect, it } from "vitest";
import { watchPayloadSchema } from "../src/schemas.js";
import {
  WatchCaptureAssembler,
  formatWatchCaptureMessage,
  validateCaptureBytes,
} from "../src/watch-capture.js";

const PNG_HEADER = Buffer.from("89504e470d0a1a0a", "hex");
const MP4_BYTES = Buffer.concat([Buffer.from("00000018667479706d703432", "hex"), Buffer.from("test-mp4-body")]);
const tempDirs: string[] = [];

afterEach(async () => {
  while (tempDirs.length > 0) {
    const dir = tempDirs.pop();
    if (dir) await rm(dir, { recursive: true, force: true });
  }
});

async function makeTempDir(): Promise<string> {
  const dir = await mkdtemp(join(tmpdir(), "aw-watch-capture-test-"));
  tempDirs.push(dir);
  return dir;
}

describe("WatchCaptureAssembler", () => {
  it("stores single-chunk PNG and JPEG captures atomically", async () => {
    const dir = await makeTempDir();
    const assembler = new WatchCaptureAssembler(dir, { now: () => 1_800_000_000_000 });
    const png = Buffer.concat([PNG_HEADER, Buffer.from("png-pixels")]);
    const sha = createHash("sha256").update(png).digest("hex");

    const res = await assembler.acceptChunk({
      captureId: "cap-png-1",
      chunkIndex: 0,
      chunkCount: 1,
      mediaType: "image/png",
      dataBase64: png.toString("base64"),
      sha256: sha,
    });
    expect(res.complete).toBe(true);
    if (!res.complete) throw new Error("expected complete");
    expect(res.savedPath.endsWith(".png")).toBe(true);
    expect(await readFile(res.savedPath)).toEqual(png);
  });

  it("reassembles out-of-order MP4 chunks and verifies digest", async () => {
    const dir = await makeTempDir();
    const assembler = new WatchCaptureAssembler(dir, { now: () => 1_800_000_000_123 });
    const sha = createHash("sha256").update(MP4_BYTES).digest("hex");
    const firstHalf = MP4_BYTES.subarray(0, 10);
    const secondHalf = MP4_BYTES.subarray(10);

    const a = await assembler.acceptChunk({
      captureId: "cap-mp4-1",
      chunkIndex: 1,
      chunkCount: 2,
      mediaType: "video/mp4",
      dataBase64: secondHalf.toString("base64"),
      sha256: sha,
    });
    expect(a).toEqual({ complete: false, receivedChunks: 1, chunkCount: 2 });

    const b = await assembler.acceptChunk({
      captureId: "cap-mp4-1",
      chunkIndex: 0,
      chunkCount: 2,
      mediaType: "video/mp4",
      dataBase64: firstHalf.toString("base64"),
      sha256: sha,
    });
    expect(b.complete).toBe(true);
    if (!b.complete) throw new Error("expected complete");
    expect(b.savedPath.endsWith(".mp4")).toBe(true);
    expect(await readFile(b.savedPath)).toEqual(MP4_BYTES);
  });

  it("loads original recording bytes in bounded pieces only in their recorded chat", async () => {
    const dir = await makeTempDir();
    const captures = new WatchCaptureAssembler(dir);
    const original = Buffer.concat([MP4_BYTES, Buffer.alloc(200_000, 0xa5)]);
    const upload = await captures.acceptChunk({ captureId: "clip", chunkIndex: 0, chunkCount: 1,
      mediaType: "video/mp4", dataBase64: original.toString("base64") });
    if (!upload.complete) throw new Error("Incomplete test recording");
    const rec = await captures.recordDelivery({ ...upload, requestId: "req", threadId: "chat",
      messageText: "test clip" });
    const reopened = new WatchCaptureAssembler(dir);
    const first = await reopened.readVideoChunk("chat", rec.imageId, 0);
    const last = await reopened.readVideoChunk("chat", rec.imageId, 144 * 1024);
    expect(first?.size).toBe(original.length);
    expect(last?.sha256).toBe(createHash("sha256").update(original).digest("hex"));
    expect(Buffer.concat([first!, last!].map(c => Buffer.from(c.dataBase64, "base64"))).equals(original)).toBe(true);
    expect(await reopened.readVideoChunk("other", rec.imageId, 0)).toBeUndefined();
    expect(await reopened.readVideoChunk("chat", rec.imageId, 1)).toBeUndefined();
    expect(await reopened.readVideoChunk("chat", rec.imageId, 288 * 1024)).toBeUndefined();
  });

  it("rejects mismatched digests and invalid headers", async () => {
    const dir = await makeTempDir();
    const assembler = new WatchCaptureAssembler(dir);
    const bad = Buffer.from("not-an-image-file");
    expect(() => validateCaptureBytes("image/png", bad)).toThrow();

    await expect(assembler.acceptChunk({
      captureId: "cap-bad-hdr",
      chunkIndex: 0,
      chunkCount: 1,
      mediaType: "image/png",
      dataBase64: bad.toString("base64"),
    })).rejects.toThrow("Invalid PNG");

    const png = Buffer.concat([PNG_HEADER, Buffer.from("valid-hdr")]);
    await expect(assembler.acceptChunk({
      captureId: "cap-bad-sha",
      chunkIndex: 0,
      chunkCount: 1,
      mediaType: "image/png",
      dataBase64: png.toString("base64"),
      sha256: "0".repeat(64),
    })).rejects.toThrow("integrity");
  });

  it("prunes oldest captures past maxSaved", async () => {
    const dir = await makeTempDir();
    let tick = 1_800_000_000_000;
    const assembler = new WatchCaptureAssembler(dir, { now: () => (tick += 1000), maxSaved: 2 });
    const png = Buffer.concat([PNG_HEADER, Buffer.from("pixels")]);
    for (const id of ["c1", "c2", "c3"]) {
      await assembler.acceptChunk({
        captureId: id,
        chunkIndex: 0,
        chunkCount: 1,
        mediaType: "image/png",
        dataBase64: png.toString("base64"),
      });
    }
    const files = (await readdir(dir)).filter(n => n.startsWith("watch-capture-"));
    expect(files.length).toBe(2);
    expect(files.some(n => n.includes("c1"))).toBe(false);
  });
});

describe("formatWatchCaptureMessage and schema", () => {
  it("formats screenshots, recordings, voice notes, and schema payloads", () => {
    const shotMsg = formatWatchCaptureMessage({
      mediaType: "image/png",
      savedPath: "/tmp/watch-capture.png",
      byteLength: 94_000,
      buildCode: 307,
      screen: "Chat",
      textSize: "Default",
      width: 454,
      height: 454,
      noteText: "Bottom arrow overlaps here",
    });
    expect(shotMsg).toContain("[Watch screenshot] (Build 307 · Chat · Default text · 454x454 · 92 KB)");
    expect(shotMsg).toContain("File: /tmp/watch-capture.png");
    expect(shotMsg).toContain("Bottom arrow overlaps here");

    const clipMsg = formatWatchCaptureMessage({
      mediaType: "video/mp4",
      savedPath: "/tmp/watch-clip.mp4",
      byteLength: 1_572_864,
      durationMs: 14_200,
      noteError: true,
    });
    expect(clipMsg).toContain("[Watch screen recording · 14.2s] (1.5 MB)");
    expect(clipMsg).toContain("(Voice note could not be transcribed.)");

    const parsed = watchPayloadSchema.parse({
      version: 1,
      kind: "watch.capture.upload",
      requestId: "req-1",
      captureId: "cap-1",
      chunkIndex: 0,
      chunkCount: 1,
      mediaType: "image/png",
      dataBase64: Buffer.concat([PNG_HEADER, Buffer.from("payload")]).toString("base64"),
      buildCode: 307,
      screen: "Chat",
    });
    expect(parsed.kind).toBe("watch.capture.upload");
  });

  it("formats browser singleLine captures without newlines and preserves multi-line default", () => {
    const single = formatWatchCaptureMessage({
      mediaType: "image/png",
      savedPath: "/tmp/watch-capture.png",
      byteLength: 33_000,
      buildCode: 308,
      screen: "Chat",
      textSize: "Default",
      width: 454,
      height: 454,
      noteText: "First line\n\n  Second\tline\r\nThird",
      singleLine: true,
    });
    expect(single).not.toMatch(/[\r\n]/u);
    expect(single).toBe(
      "[Watch screenshot] (Build 308 · Chat · Default text · 454x454 · 32 KB) · File: /tmp/watch-capture.png — First line Second line Third",
    );

    const singleErr = formatWatchCaptureMessage({
      mediaType: "video/mp4",
      savedPath: "/tmp/watch-clip.mp4",
      byteLength: 2_097_152,
      durationMs: 6_500,
      noteError: true,
      singleLine: true,
    });
    expect(singleErr).not.toMatch(/[\r\n]/u);
    expect(singleErr).toBe(
      "[Watch screen recording · 6.5s] (2.0 MB) · File: /tmp/watch-clip.mp4 — (Voice note could not be transcribed.)",
    );

    const singlePlain = formatWatchCaptureMessage({
      mediaType: "image/png",
      savedPath: "/tmp/plain.png",
      byteLength: 1_024,
      singleLine: true,
    });
    expect(singlePlain).not.toMatch(/[\r\n]/u);
    expect(singlePlain).toBe("[Watch screenshot] (1 KB) · File: /tmp/plain.png");

    const multi = formatWatchCaptureMessage({
      mediaType: "image/png",
      savedPath: "/tmp/multi.png",
      byteLength: 1_024,
      noteText: "Keep multi-line for T3",
    });
    expect(multi).toContain("\n");
  });
});

describe("formatWatchCaptureMessage omitFilePath", () => {
  it("omits raw Mac file paths in single-line browser messages when requested", () => {
    const withPath = formatWatchCaptureMessage({
      mediaType: "image/png",
      savedPath: "/Users/example/.agentic-wear/watch-captures/watch-capture-20261120-210000-abc1.png",
      byteLength: 32_768,
      buildCode: 308,
      screen: "Chat",
      textSize: "Large",
      width: 456,
      height: 456,
      noteText: "  Look at   this clipping ",
      singleLine: true,
    });
    expect(withPath).toContain("File: /Users/example/.agentic-wear/watch-captures/watch-capture-20261120-210000-abc1.png");

    const omitted = formatWatchCaptureMessage({
      mediaType: "image/png",
      savedPath: "/Users/example/.agentic-wear/watch-captures/watch-capture-20261120-210000-abc1.png",
      byteLength: 32_768,
      buildCode: 308,
      screen: "Chat",
      textSize: "Large",
      width: 456,
      height: 456,
      noteText: "  Look at   this clipping ",
      singleLine: true,
      omitFilePath: true,
    });
    expect(omitted).toBe("[Watch screenshot] (Build 308 · Chat · Large text · 456x456 · 32 KB) — Look at this clipping");
    expect(omitted).not.toContain("/Users/");
    expect(omitted).not.toContain("File:");
  });

  it("records delivery metadata without pixels/text, decorates chat snapshots, and renders bounded Watch JPEGs with thread isolation", async () => {
    const dir = await makeTempDir();
    const assembler = new WatchCaptureAssembler(dir, { now: () => 1_800_000_000_000 });
    // Real 1x1 PNG so /usr/bin/sips decodes dimensions and transcodes to JPEG
    const realPng = Buffer.from(
      "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR4nGP4z8DwHwAFAAH/iZk9HQAAAABJRU5ErkJggg==",
      "base64",
    );
    const sha = createHash("sha256").update(realPng).digest("hex");
    const accepted = await assembler.acceptChunk({
      captureId: "shot01",
      chunkIndex: 0,
      chunkCount: 1,
      mediaType: "image/png",
      dataBase64: realPng.toString("base64"),
      sha256: sha,
    });
    expect(accepted.complete).toBe(true);
    if (!accepted.complete) throw new Error("expected complete");

    const messageText = "[Watch screenshot] (Build 308 · Chat · 1 KB) — Secret caption text";
    const rec = await assembler.recordDelivery({
      threadId: "dot:lumen-thread",
      requestId: "req-shot-1",
      messageId: "dot-msg-1",
      filename: accepted.filename,
      mediaType: "image/png",
      sha256: sha,
      messageText,
    });
    expect(rec.imageId).toMatch(/^t3-image:[a-f0-9]{32}$/u);

    // index.json must never store raw pixel base64 or raw message text
    const indexRaw = await readFile(join(dir, "index.json"), "utf8");
    expect(indexRaw).not.toContain(realPng.toString("base64"));
    expect(indexRaw).not.toContain("Secret caption text");

    // Re-load from disk in a fresh assembler instance and decorate snapshot
    const reloaded = new WatchCaptureAssembler(dir);
    const decorated = await reloaded.decorateSnapshot({
      threadId: "dot:lumen-thread",
      messages: [
        {
          id: "dot-msg-1",
          turnId: "dot-msg-1",
          role: "user" as const,
          kind: "message" as const,
          text: messageText,
          phase: "unknown" as const,
          approvalId: null,
          canControl: false as const,
          resolved: true as const,
        },
      ],
    });
    expect(decorated.messages[0]?.images).toEqual([{ id: rec.imageId, label: "Watch screenshot" }]);

    const prior = decorated.messages[0]!;
    const legacy = { ...prior, id: "old", images: [], text: "[Watch screenshot] (Build 308 · Chat · 1 KB)" };
    for (const text of [legacy.text, "File: /watch-captures/" + accepted.filename]) {
      const sameChat = await reloaded.decorateSnapshot({ threadId: rec.threadId, messages: [{ ...legacy, text }] });
      expect(sameChat.messages[0]?.images).toEqual([{ id: rec.imageId, label: rec.label }]);
      const otherChat = await reloaded.decorateSnapshot({ threadId: "dot:another", messages: [{ ...legacy, text }] });
      expect(otherChat.messages[0]?.images).toEqual([]);
    }
    // Cross-thread read must be refused (returns undefined)
    expect(await reloaded.readChatImage("dot:other-thread", rec.imageId, true)).toBeUndefined();

    // Valid thread read returns bounded JPEG (FF D8 FF)
    const thumbB64 = await reloaded.readChatImage("dot:lumen-thread", rec.imageId, true);
    expect(thumbB64).toBeDefined();
    const jpgBytes = Buffer.from(thumbB64!, "base64");
    expect(jpgBytes[0]).toBe(0xff);
    expect(jpgBytes[1]).toBe(0xd8);
    expect(jpgBytes[2]).toBe(0xff);
    expect(jpgBytes.byteLength).toBeLessThanOrEqual(160 * 1024);
  });
});
