import { childEnvironment } from "./child-environment.js";
import { encodeSpeechPcm } from "./speech-audio-codec.js";
import { randomUUID } from "node:crypto";
import { ParadeeWorker, type ParadeeWorkerConfig } from "./paradee-worker.js";
import { spawn } from "node:child_process";
import { createHash } from "node:crypto";
import { createReadStream } from "node:fs";
import { readFile, stat } from "node:fs/promises";
import { homedir } from "node:os";
import { isAbsolute, join } from "node:path";

export const SPEECH_PCM_BYTES = 192_000;
/** A compressed session may ask for up to sixteen seconds of speech in one reply. */
export const SPEECH_PACKET_PCM_BYTES = 4 * SPEECH_PCM_BYTES;
// Give the Watch 3.25 seconds of playable audio at 2× when it is ready nearby.
const OPENING_TARGET_PCM_BYTES = 312_000;
const OPENING_COALESCE_MS = 350;
// Fast opening for push-ahead streams: send 2.0–3.5 s immediately while chunk 1 pushes behind it.
const FAST_OPENING_MIN_PCM_BYTES = 96_000;
const FAST_OPENING_MAX_PCM_BYTES = SPEECH_PCM_BYTES;
const FAST_OPENING_COALESCE_MS = 120;
const PUSH_SECOND_PACKET_PCM_BYTES = 288_000;
/** Pinned release files of Paradee-8M v1.3 (Hugging Face revision b569f5efb789af5ba643a44af348427242ceb784). */
export const PARADEE_MODEL_SHA256 = "f68ed87562d040693dd0dd34e99c11b35ca24294e2149b840503bd1f25a2199f";
export const PARADEE_CONFIG_SHA256 = "021428dbdf35d2cc1d25f66e012ca2fef0439326eb3d60bea79955e223fdd713";
export const PARADEE_VOICES = ["af_heart", "am_puck", "bf_isabella", "bm_fable"] as const;
export type ParadeePins = { model: string; config: string };

async function sha256File(path: string, signal: AbortSignal): Promise<string> {
  const hash = createHash("sha256");
  for await (const chunk of createReadStream(path)) { signal.throwIfAborted(); hash.update(chunk); }
  return hash.digest("hex");
}
export type SpeechSource = { chunks: AsyncIterator<Buffer>; stop: () => void };
export type SpeechFactory = ((text: string, signal: AbortSignal) => Promise<SpeechSource>) & { prepare?: () => Promise<void>; close?: () => void };
export type SpeechChunk = { sequence: number; audioBase64: string; done: boolean; sampleRate: 24000; audioEncoding?: "aac-m4a"; pcmBytes?: number; final?: true; batch?: true; sentenceEnds?: number[] };

/** Frame parser fails closed on truncated, oversized, odd-sized or trailing PCM. */
export async function* pcmFrames(input: AsyncIterable<Uint8Array>): AsyncGenerator<Buffer> {
  let pending = Buffer.alloc(0), ended = false;
  for await (const part of input) {
    if (ended) { if (part.byteLength) throw new Error("Trailing speech data"); continue; }
    pending = Buffer.concat([pending, part]);
    while (pending.length >= 4) {
      const length = pending.readUInt32BE(0);
      if (length > SPEECH_PCM_BYTES || length % 2) throw new Error("Invalid speech frame");
      if (length === 0) {
        if (pending.length !== 4) throw new Error("Trailing speech data");
        ended = true; pending = Buffer.alloc(0); break;
      }
      if (pending.length < length + 4) break;
      const frame = Buffer.from(pending.subarray(4, length + 4));
      pending = pending.subarray(length + 4);
      yield frame;
    }
    if (pending.length > SPEECH_PCM_BYTES + 4) throw new Error("Speech buffer exceeded");
  }
  if (!ended || pending.length) throw new Error("Incomplete speech stream");
}

export function localParadeeFactory(
  configPath = join(homedir(), ".agentic-wear/paradee/runtime.json"),
  pins: ParadeePins = { model: PARADEE_MODEL_SHA256, config: PARADEE_CONFIG_SHA256 },
): SpeechFactory {
  return async (text, signal) => {
    const startedAt = performance.now();
    const config = JSON.parse(await readFile(configPath, "utf8")) as
      { schema?: number; engine?: string; python?: string; script?: string; model?: string; config?: string; voice?: string };
    const voice = PARADEE_VOICES.find(name => name === config.voice);
    if (config.schema !== 2 || config.engine !== "paradee" || !voice
      || ![config.python, config.script, config.model, config.config].every(p => typeof p === "string" && isAbsolute(p)))
      throw new Error("Paradee is not installed on this Mac");
    if (await sha256File(config.model!, signal) !== pins.model) throw new Error("Paradee model integrity check failed");
    if (await sha256File(config.config!, signal) !== pins.config) throw new Error("Paradee config integrity check failed");
    signal.throwIfAborted();
    const integrityMs = Math.round(performance.now() - startedAt);
    const child = spawn(config.python!, ["-I", config.script!, config.model!, config.config!, voice], { env: childEnvironment(), stdio: ["pipe", "pipe", "pipe"] });
    // No source text, generated speech or interpreter diagnostics enter bridge logs.
    child.stderr.resume();
    let failure: Error | undefined;
    child.on("error", error => { failure = error; });
    child.stdin.on("error", () => { /* Closed pipe during cancellation. */ });
    const closed = new Promise<number | null>(resolve => child.once("close", code => resolve(code)));
    const stop = () => {
      if (child.exitCode !== null || child.signalCode) return;
      child.kill("SIGTERM");
      const kill = setTimeout(() => { if (child.exitCode === null && !child.signalCode) child.kill("SIGKILL"); }, 1000);
      kill.unref();
    };
    signal.addEventListener("abort", stop, { once: true });
    if (signal.aborted) stop();
    child.stdin.end(JSON.stringify({ text }) + "\n");
    async function* chunks(): AsyncGenerator<Buffer> {
      try {
        let first = true;
        for await (const frame of pcmFrames(child.stdout)) {
          if (first) {
            first = false;
            console.log(JSON.stringify({ level: "info", message: "readAloud.synthesis.timing", at: Date.now(),
              integrityMs, firstPcmMs: Math.round(performance.now() - startedAt) }));
          }
          yield frame;
        }
        if (await closed !== 0 || failure) throw new Error("Paradee synthesis failed");
      } finally { signal.removeEventListener("abort", stop); stop(); }
    }
    return { chunks: chunks(), stop };
  };
}

/** Old runtime descriptors remain compatible; only explicitly installed workers stay resident. */
export function residentParadeeFactory(
  configPath = join(homedir(), ".agentic-wear/paradee/runtime.json"),
  pins: ParadeePins = { model: PARADEE_MODEL_SHA256, config: PARADEE_CONFIG_SHA256 },
): SpeechFactory {
  const legacy = localParadeeFactory(configPath, pins);
  let worker: ParadeeWorker | undefined, identity = "", closed = false;
  const verifiedFiles = new Map<string, { size: bigint; mtimeNs: bigint; ctimeNs: bigint; ino: bigint; sha256: string }>();
  async function verifyPinnedFile(path: string, expected: string, label: "model" | "config", signal: AbortSignal): Promise<void> {
    const info = await stat(path, { bigint: true });
    const cached = verifiedFiles.get(path);
    if (cached && cached.sha256 === expected && cached.size === info.size && cached.ino === info.ino
      && cached.mtimeNs === info.mtimeNs && cached.ctimeNs === info.ctimeNs) {
      return;
    }
    const digest = await sha256File(path, signal);
    if (digest !== expected) {
      verifiedFiles.delete(path);
      throw new Error(`Paradee ${label} integrity check failed`);
    }
    verifiedFiles.set(path, { size: info.size, mtimeNs: info.mtimeNs, ctimeNs: info.ctimeNs, ino: info.ino, sha256: digest });
  }
  async function ready(signal: AbortSignal): Promise<ParadeeWorker | undefined> {
    signal.throwIfAborted();
    const config = JSON.parse(await readFile(configPath, "utf8")) as ParadeeWorkerConfig & { schema: number; engine: string; workerProtocol?: number };
    if (closed) throw new Error("Speech worker closed");
    if (config.workerProtocol === undefined) { worker?.close(); worker = undefined; identity = ""; return undefined; }
    if (config.schema !== 2 || config.engine !== "paradee" || config.workerProtocol !== 1
      || !PARADEE_VOICES.includes(config.voice as typeof PARADEE_VOICES[number])
      || ![config.python, config.worker, config.model, config.config].every(p => typeof p === "string" && isAbsolute(p)))
      throw new Error("Paradee worker is not installed on this Mac");
    await verifyPinnedFile(config.model, pins.model, "model", signal);
    await verifyPinnedFile(config.config, pins.config, "config", signal);
    signal.throwIfAborted();
    if (closed) throw new Error("Speech worker closed");
    const key = JSON.stringify(config);
    if (!worker || key !== identity) { worker?.close(); worker = new ParadeeWorker(config); identity = key; }
    return worker;
  }
  const factory: SpeechFactory = async (text, signal) => {
    if (!text.trim() || text.length > 12000) throw new Error("Invalid speech text");
    const startedAt = performance.now();
    const engine = await ready(signal);
    if (!engine) return legacy(text, signal);
    const token = randomUUID();
    let stopped = false, finished = false, started = false;
    const stop = () => {
      if (stopped) return;
      stopped = true; signal.removeEventListener("abort", stop);
      if (started && !finished) void engine.request("stop", token).catch(() => undefined);
    };
    signal.addEventListener("abort", stop, { once: true });
    if (signal.aborted) stop();
    async function* chunks(): AsyncGenerator<Buffer> {
      try {
        let count = 0;
        while (true) {
          signal.throwIfAborted();
          if (stopped) throw new Error("Read-aloud stopped");
          const op = started ? "next" : "start"; started = true;
          const reply = await engine!.request(op, token, op === "start" ? text : undefined, signal);
          if (stopped) throw new Error("Read-aloud stopped");
          if (typeof reply.done !== "boolean" || typeof reply.pcm !== "string" || reply.pcm.length > 256000
            || !/^(?:[A-Za-z0-9+/]{4})*(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?$/.test(reply.pcm)) throw new Error("Invalid speech audio");
          const pcm = Buffer.from(reply.pcm, "base64");
          if (reply.done) { if (pcm.length || count === 0) throw new Error("Empty speech stream"); finished = true; break; }
          if (!pcm.length || pcm.length > SPEECH_PCM_BYTES || pcm.length % 2 || ++count > 300) throw new Error("Invalid speech frame");
          if (count === 1) console.log(JSON.stringify({ level: "info", message: "readAloud.synthesis.timing", at: Date.now(),
            resident: true, firstPcmMs: Math.round(performance.now() - startedAt) }));
          yield pcm;
        }
      } finally { stop(); }
    }
    return { chunks: chunks(), stop };
  };
  factory.prepare = async () => { const worker = await ready(new AbortController().signal); await worker?.prepare(); };
  factory.close = () => { closed = true; worker?.close(); worker = undefined; };
  return factory;
}

/** Sequential sentence sources share one abort owner and cumulative byte boundaries.
 * The bounded coalescer can pack several short sentences in one network response.
 */
function batchSpeechSource(factory: SpeechFactory, texts: string[], signal: AbortSignal, ends: number[]): SpeechSource {
  let active: SpeechSource | undefined, stopped = false, total = 0;
  const stop = () => {
    if (stopped) return;
    stopped = true;
    active?.stop();
    if (active?.chunks.return) void active.chunks.return().catch(() => undefined);
  };
  async function* chunks(): AsyncGenerator<Buffer> {
    for (const text of texts) {
      signal.throwIfAborted();
      if (stopped) throw new Error("Read-aloud stopped");
      const source = await factory(text, signal);
      active = source;
      let bytes = 0;
      try {
        signal.throwIfAborted();
        if (stopped) throw new Error("Read-aloud stopped");
        while (true) {
          const part = await source.chunks.next();
          signal.throwIfAborted();
          if (stopped) throw new Error("Read-aloud stopped");
          if (part.done) {
            if (!bytes) throw new Error("Empty speech sentence");
            ends.push(total);
            break;
          }
          if (!part.value.length || part.value.length > SPEECH_PCM_BYTES || part.value.length % 2)
            throw new Error("Invalid speech audio");
          bytes += part.value.length; total += part.value.length;
          yield part.value;
        }
      } finally { source.stop(); if (active === source) active = undefined; }
    }
  }
  return { chunks: chunks(), stop };
}

/** One reply of logical PCM plus a frame, including the partially assembled frame.
 * The producer owns the iterator; network requests only remove completed frames.
 */
class BufferedSpeech {
  private readonly queue: Buffer[] = [];
  private partial = Buffer.alloc(0);
  private bufferedBytes = 0;
  private ended = false;
  private failure?: Error;
  private readonly waiters = new Set<() => void>();
  private readonly aborted = () => {
    this.failure = new Error("Read-aloud stopped");
    this.queue.length = 0; this.partial = Buffer.alloc(0); this.bufferedBytes = 0;
    this.source.stop(); this.wake();
  };

  constructor(private readonly source: SpeechSource, private readonly signal: AbortSignal, private readonly room = SPEECH_PCM_BYTES) {
    signal.addEventListener("abort", this.aborted, { once: true });
    if (signal.aborted) this.aborted();
    // pump catches failures and exposes them to next(); it cannot reject in the background.
    void this.pump();
  }

  private wake(): void { for (const resolve of this.waiters) resolve(); this.waiters.clear(); }
  private changed(timeoutMs?: number): Promise<void> {
    return new Promise(resolve => {
      const changed = () => {
        clearTimeout(timer);
        this.waiters.delete(changed);
        resolve();
      };
      const timer = timeoutMs === undefined ? undefined : setTimeout(changed, timeoutMs);
      this.waiters.add(changed);
    });
  }

  private async pump(): Promise<void> {
    try {
      while (!this.signal.aborted) {
        // Reserve room for one maximum-size source frame before pulling it.
        while (this.bufferedBytes > this.room && !this.signal.aborted) await this.changed();
        if (this.signal.aborted) return;
        const result = await this.source.chunks.next();
        if (this.signal.aborted) return;
        if (result.done) {
          this.ended = true;
          if (this.partial.length) this.queue.push(this.partial);
          this.partial = Buffer.alloc(0);
          this.wake(); return;
        }
        const pcm = result.value;
        if (!pcm.length || pcm.length > SPEECH_PCM_BYTES || pcm.length % 2) throw new Error("Invalid speech audio");
        this.bufferedBytes += pcm.length;
        const combined = Buffer.concat([this.partial, pcm]);
        if (combined.length >= SPEECH_PCM_BYTES) {
          this.queue.push(Buffer.from(combined.subarray(0, SPEECH_PCM_BYTES)));
          this.partial = Buffer.from(combined.subarray(SPEECH_PCM_BYTES));
        } else this.partial = combined;
        this.wake();
      }
    } catch (error) {
      this.failure = error instanceof Error ? error : new Error("Speech synthesis failed");
      this.queue.length = 0; this.partial = Buffer.alloc(0); this.bufferedBytes = 0;
      this.source.stop(); this.wake();
    } finally {
      this.signal.removeEventListener("abort", this.aborted);
    }
  }

  /** Only the opening of a large compressed stream briefly collects more PCM before sending. */
  async next(maxBytes = SPEECH_PCM_BYTES, opening = false, fastOpening = false): Promise<{ pcm: Buffer; final: boolean } | undefined> {
    let openingDeadline: number | undefined;
    while (true) {
      if (this.signal.aborted) throw new Error("Read-aloud stopped");
      if (this.failure) throw this.failure;
      if (fastOpening) {
        if (this.bufferedBytes === 0) {
          if (this.ended) return undefined;
          await this.changed();
          continue;
        }
        if (!this.ended && this.bufferedBytes < FAST_OPENING_MIN_PCM_BYTES) {
          openingDeadline ??= performance.now() + FAST_OPENING_COALESCE_MS;
          const remaining = openingDeadline - performance.now();
          if (remaining > 0) {
            await this.changed(remaining);
            continue;
          }
        }
        const cap = (this.ended && this.bufferedBytes <= SPEECH_PCM_BYTES
          ? SPEECH_PCM_BYTES
          : Math.min(maxBytes, FAST_OPENING_MAX_PCM_BYTES)) & ~1;
        const frames: Buffer[] = [];
        let bytes = 0;
        while (this.queue.length && bytes < cap) {
          const head = this.queue[0]!;
          const need = (cap - bytes) & ~1;
          if (head.length <= need) {
            this.queue.shift();
            frames.push(head);
            bytes += head.length;
          } else if (need >= 2) {
            frames.push(head.subarray(0, need));
            this.queue[0] = head.subarray(need);
            bytes += need;
            break;
          } else {
            break;
          }
        }
        if (this.queue.length === 0 && this.partial.length > 0 && bytes < cap) {
          const take = Math.min(this.partial.length, cap - bytes) & ~1;
          if (take > 0) {
            frames.push(this.partial.subarray(0, take));
            this.partial = this.partial.subarray(take);
            bytes += take;
          }
        }
        if (frames.length) {
          const pcm = frames.length === 1 ? frames[0]! : Buffer.concat(frames);
          this.bufferedBytes -= pcm.length;
          const final = this.ended && this.queue.length === 0 && this.partial.length === 0;
          this.wake();
          return { pcm, final };
        }
        if (this.ended) return undefined;
        await this.changed();
        continue;
      }
      if (opening && this.queue.length && !this.ended && this.bufferedBytes < OPENING_TARGET_PCM_BYTES) {
        openingDeadline ??= performance.now() + OPENING_COALESCE_MS;
        const remaining = openingDeadline - performance.now();
        if (remaining > 0) {
          await this.changed(remaining);
          continue;
        }
      }
      const first = this.queue.shift();
      if (first) {
        const frames = [first];
        let bytes = first.length;
        while (this.queue.length && bytes + this.queue[0]!.length <= maxBytes) { const more = this.queue.shift()!; frames.push(more); bytes += more.length; }
        if (this.queue.length && bytes < maxBytes) {
          const take = (maxBytes - bytes) & ~1;
          if (take > 0) {
            const head = this.queue[0]!;
            frames.push(head.subarray(0, take));
            this.queue[0] = head.subarray(take);
            bytes += take;
          }
        }
        // A prefix of the next frame is safe once all earlier frames have been taken.
        // The remaining PCM keeps its order and the same cumulative sentence offsets.
        if (opening && !this.queue.length && this.partial.length && bytes < maxBytes) {
          const take = Math.min(this.partial.length, maxBytes - bytes) & ~1;
          if (take > 0) {
            frames.push(this.partial.subarray(0, take));
            this.partial = this.partial.subarray(take);
          }
        }
        const pcm = frames.length === 1 ? first : Buffer.concat(frames);
        this.bufferedBytes -= pcm.length;
        const final = this.ended && this.queue.length === 0 && this.partial.length === 0;
        this.wake(); return { pcm, final };
      }
      if (this.ended) return undefined;
      await this.changed();
    }
  }
}

type Session = {
  id: string; fingerprint: string; controller: AbortController; source: Promise<SpeechSource>; buffer: Promise<BufferedSpeech>;
  audioEncoding?: "aac-m4a"; packetBytes: number; pushAhead: number; sequence: number; deliveredBytes: number;
  sentenceEnds?: number[]; sentChunks: Map<number, SpeechChunk>; last?: SpeechChunk; pending?: Promise<SpeechChunk>;
  pendingSequence?: number; timer?: NodeJS.Timeout; absolute: NodeJS.Timeout;
};

/** One bounded read at a time. Retries replay the last chunk; they never advance speech twice. */
export class MacReadAloud {
  private session?: Session;
  private latestStart = 0;
  private readonly stopped = new Map<string, number>();
  constructor(private readonly factory: SpeechFactory = residentParadeeFactory(), private readonly now: () => number = Date.now,
    private readonly idleMs = 45_000, private readonly encode: typeof encodeSpeechPcm = encodeSpeechPcm) {}

  async prepare(): Promise<void> { await this.factory.prepare?.(); }
  close(): void { this.stop(); this.factory.close?.(); }

  async start(id: string, text: string, sentAt: number, following?: string[], audioEncoding?: "aac-m4a", packetPcmBytes?: number, pushAhead = 0): Promise<SpeechChunk> {
    const now = this.now();
    for (const [key, expires] of this.stopped) if (expires <= now) this.stopped.delete(key);
    if (!Number.isFinite(sentAt) || now - sentAt > 60_000 || sentAt > now + 5000 || this.stopped.has(id))
      throw new Error("Read-aloud request expired");
    if (following !== undefined && (following.length > 7 || [text, ...following].some(t => !t.trim() || t.length > 480)))
      throw new Error("Invalid speech batch");
    // Larger replies exist only for compressed audio; raw PCM keeps its four-second frames.
    if (packetPcmBytes !== undefined && (!audioEncoding || !Number.isInteger(packetPcmBytes) || packetPcmBytes < SPEECH_PCM_BYTES
      || packetPcmBytes > SPEECH_PACKET_PCM_BYTES || packetPcmBytes % SPEECH_PCM_BYTES)) throw new Error("Invalid speech packet size");
    if (!Number.isInteger(pushAhead) || pushAhead < 0 || pushAhead > 2 || (pushAhead > 0 && !audioEncoding))
      throw new Error("Invalid speech push-ahead");
    const packetBytes = packetPcmBytes ?? SPEECH_PCM_BYTES;
    const fingerprint = createHash("sha256").update(JSON.stringify({ text, following, audioEncoding, packetPcmBytes, pushAhead })).digest("hex");
    if (this.session?.id === id) {
      if (this.session.fingerprint !== fingerprint) throw new Error("Read-aloud identity changed");
      return this.next(id, 0);
    }
    if (sentAt <= this.latestStart) throw new Error("Read-aloud request superseded");
    this.stop(); this.latestStart = sentAt;
    const controller = new AbortController();
    const sentenceEnds = following === undefined ? undefined : [] as number[];
    const source = sentenceEnds ? Promise.resolve(batchSpeechSource(this.factory, [text, ...following!], controller.signal, sentenceEnds))
      : this.factory(text, controller.signal);
    // A later next() reports failures; prevent idle startup rejection from becoming unhandled.
    void source.catch(() => undefined);
    const buffer = source.then(ready => {
      if (controller.signal.aborted) { ready.stop(); throw new Error("Read-aloud stopped"); }
      return new BufferedSpeech(ready, controller.signal, packetBytes);
    });
    void buffer.catch(() => undefined);
    const absolute = setTimeout(() => this.stop(id), 20 * 60_000); absolute.unref();
    this.session = { id, fingerprint, controller, source, buffer, audioEncoding, packetBytes, pushAhead, sequence: 0, deliveredBytes: 0, sentenceEnds, sentChunks: new Map(), absolute };
    return this.next(id, 0);
  }

  async next(id: string, sequence: number): Promise<SpeechChunk> {
    while (true) {
      const s = this.session;
      if (!s || s.id !== id || s.controller.signal.aborted) throw new Error("Read-aloud session ended");
      if (!Number.isInteger(sequence) || sequence < 0 || sequence > 300) throw new Error("Invalid speech sequence");
      const cached = s.sentChunks.get(sequence);
      if (cached) { this.armIdle(s); return cached; }
      if (s.pending) {
        if (s.pendingSequence === sequence) return s.pending;
        await s.pending.catch(() => undefined);
        continue;
      }
      if (sequence !== s.sequence || s.last?.done) throw new Error("Speech sequence is out of order");
      this.armIdle(s);
      const fastOpening = sequence === 0 && s.pushAhead > 0 && s.packetBytes >= 2 * SPEECH_PCM_BYTES;
      const opening = sequence === 0 && s.packetBytes >= 2 * SPEECH_PCM_BYTES;
      const maxBytes = fastOpening
        ? Math.min(s.packetBytes, SPEECH_PCM_BYTES)
        : s.pushAhead > 0 && sequence === 1
          ? Math.min(s.packetBytes, PUSH_SECOND_PACKET_PCM_BYTES)
          : Math.min(s.packetBytes, SPEECH_PCM_BYTES * (opening ? 2 : 1 << Math.min(sequence, 2)));
      const operation = (async () => {
        const buffer = await s.buffer;
        const result = await buffer.next(maxBytes, opening, fastOpening);
        if (s.controller.signal.aborted || this.session !== s) throw new Error("Read-aloud stopped");
        const audio = result && s.audioEncoding ? await this.encode(result.pcm, s.controller.signal) : result?.pcm;
        if (s.controller.signal.aborted || this.session !== s) throw new Error("Read-aloud stopped");
        s.deliveredBytes += result?.pcm.length ?? 0;
        const chunk: SpeechChunk = { sequence, audioBase64: audio ? audio.toString("base64") : "",
          ...(result && s.audioEncoding ? { audioEncoding: s.audioEncoding, pcmBytes: result.pcm.length } : {}), done: !result,
          sampleRate: 24000, ...(result?.final ? { final: true as const } : {}),
          ...(s.sentenceEnds ? { batch: true as const, sentenceEnds: s.sentenceEnds.filter(end => end <= s.deliveredBytes) } : {}) };
        s.sentChunks.set(sequence, chunk);
        while (s.sentChunks.size > 4) s.sentChunks.delete(s.sentChunks.keys().next().value!);
        s.last = chunk; s.sequence++; this.armIdle(s);
        return chunk;
      })();
      s.pending = operation;
      s.pendingSequence = sequence;
      try { return await operation; }
      catch (error) { this.stop(id); throw error; }
      finally { if (s.pending === operation) { s.pending = undefined; s.pendingSequence = undefined; } }
    }
  }

  private armIdle(s: Session): void {
    if (s.timer) clearTimeout(s.timer);
    s.timer = setTimeout(() => this.stop(s.id), this.idleMs); s.timer.unref();
  }

  stop(id = this.session?.id): void {
    if (id) {
      this.stopped.delete(id); this.stopped.set(id, this.now() + 120_000);
      while (this.stopped.size > 128) this.stopped.delete(this.stopped.keys().next().value!);
    }
    const s = this.session;
    if (!s || s.id !== id) return;
    this.session = undefined; clearTimeout(s.absolute); if (s.timer) clearTimeout(s.timer);
    s.controller.abort();
    void s.source.then(source => { source.stop(); }, () => undefined);
  }
}
