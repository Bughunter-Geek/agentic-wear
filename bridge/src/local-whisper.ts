import { childEnvironment } from "./child-environment.js";
import { spawn, type ChildProcessWithoutNullStreams } from "node:child_process";
import { constants, existsSync } from "node:fs";
import { access, mkdir } from "node:fs/promises";
import { homedir } from "node:os";
import { dirname, join, resolve } from "node:path";
import { createInterface } from "node:readline";
import { fileURLToPath } from "node:url";
import { randomUUID } from "node:crypto";
import type { AudioMimeType, Transcriber } from "./transcriber.js";
import { MAX_AUDIO_BYTES, MAX_TRANSCRIPT_CHARS } from "./limits.js";

const defaultModel = "mlx-community/whisper-turbo";
const installDirectory = join(homedir(), ".agentic-wear", "transcription");
const modelCacheDirectory = join(homedir(), ".agentic-wear", "models");
const requestTimeoutMs = 120_000;

type PendingRequest = {
  resolve: (text: string) => void;
  reject: (error: Error) => void;
  timeout: NodeJS.Timeout;
  startedAt: number;
  readyWaitMs: number;
};

export class LocalWhisperTranscriber implements Transcriber {
  private worker: ChildProcessWithoutNullStreams | null = null;
  private ready: Promise<void> | null = null;
  private cancelStartup: ((error: Error) => void) | null = null;
  private readonly pending = new Map<string, PendingRequest>();

  constructor(
    private readonly pythonPath = localWhisperPythonPath(),
    private readonly ffmpegPath = resolveFfmpegPath(),
    private readonly model = localWhisperModel(),
    private readonly workerOptions: {
      path?: string; environment?: NodeJS.ProcessEnv; label?: string;
      command?: { executable: string; args: readonly string[] };
    } = {},
  ) {}

  async prepare(): Promise<void> {
    await this.ensureWorker();
  }

  async transcribe(audio: Uint8Array, mimeType: AudioMimeType): Promise<string> {
    if (!isSupportedAudioMimeType(mimeType) || audio.byteLength < 1_024 || audio.byteLength > MAX_AUDIO_BYTES) {
      throw new Error("Voice recordings must be between 1 KiB and the four-minute limit");
    }
    const beforeReady = performance.now();
    const worker = await this.ensureWorker();
    const readyWaitMs = performance.now() - beforeReady;
    const startedAt = performance.now();
    const id = randomUUID();
    return new Promise<string>((resolveRequest, rejectRequest) => {
      const timeout = setTimeout(() => {
        // A sequential worker may still be stuck on this request. Retire only
        // our child; reject queued callers and never replay their recordings.
        this.retireWorker(worker, new Error(`${this.workerLabel()} took too long to respond. Please retry.`));
      }, requestTimeoutMs);
      this.pending.set(id, { resolve: resolveRequest, reject: rejectRequest, timeout, startedAt, readyWaitMs });
      worker.stdin.write(`${JSON.stringify({ id, audioBase64: Buffer.from(audio).toString("base64"), mimeType })}\n`, (error) => {
        if (!error) return;
        const pending = this.pending.get(id);
        if (!pending) return;
        clearTimeout(pending.timeout);
        this.pending.delete(id);
        pending.reject(new Error(`Could not send audio to ${this.workerLabel()}`));
      });
    });
  }

  async close(): Promise<void> {
    const worker = this.worker;
    this.cancelStartup?.(new Error(`${this.workerLabel()} stopped`));
    this.cancelStartup = null;
    this.worker = null;
    this.ready = null;
    this.failPending(new Error(`${this.workerLabel()} stopped`));
    if (!worker || worker.killed || worker.exitCode !== null) return;
    const cleanExit = await new Promise<boolean>((resolveExit) => {
      const timeout = setTimeout(() => resolveExit(false), 2_000);
      worker.once("exit", () => {
        clearTimeout(timeout);
        resolveExit(true);
      });
      worker.stdin.end();
    });
    if (!cleanExit && !worker.killed && worker.exitCode === null) worker.kill("SIGTERM");
  }

  private workerLabel(): string {
    return this.workerOptions.label ?? "Local Whisper";
  }

  private async ensureWorker(): Promise<ChildProcessWithoutNullStreams> {
    if (!this.worker || !this.ready) this.startWorker();
    const worker = this.worker;
    await this.ready;
    if (!worker || this.worker !== worker) throw new Error(`${this.workerLabel()} is unavailable`);
    return worker;
  }

  private retireWorker(worker: ChildProcessWithoutNullStreams, error: Error): void {
    if (this.worker !== worker) return;
    this.cancelStartup?.(error);
    this.cancelStartup = null;
    this.worker = null;
    this.ready = null;
    this.failPending(error);
    if (worker.exitCode !== null || worker.signalCode !== null) return;
    worker.kill("SIGTERM");
    const force = setTimeout(() => {
      if (worker.exitCode === null && worker.signalCode === null) worker.kill("SIGKILL");
    }, 2_000);
    force.unref();
    worker.once("exit", () => clearTimeout(force));
  }

  private startWorker(): void {
    const command = this.workerOptions.command;
    const worker = spawn(
      command?.executable ?? this.pythonPath,
      command ? [...command.args] : [this.workerOptions.path ?? workerPath(), "--model", this.model, "--ffmpeg", this.ffmpegPath],
      { env: this.workerOptions.environment ?? localWhisperEnvironment(), stdio: ["pipe", "pipe", "pipe"] },
    );
    this.worker = worker;
    this.ready = new Promise<void>((resolveReady, rejectReady) => {
      let settled = false;
      const startupTimeout = setTimeout(() => {
        this.retireWorker(worker, new Error(`${this.workerLabel()} took too long to start. Please retry.`));
      }, requestTimeoutMs);
      const failStart = (message: string) => {
        if (settled) return;
        settled = true;
        clearTimeout(startupTimeout);
        rejectReady(new Error(message));
      };
      this.cancelStartup = error => failStart(error.message);
      createInterface({ input: worker.stdout }).on("line", (line) => {
        if (this.worker !== worker) return;
        const message = parseWorkerMessage(line);
        if (message?.type === "ready") {
          if (!settled) {
            settled = true;
            clearTimeout(startupTimeout);
            this.cancelStartup = null;
            resolveReady();
          }
          return;
        }
        if (message?.type !== "result" && message?.type !== "error") return;
        const pending = this.pending.get(message.id);
        if (!pending) return;
        clearTimeout(pending.timeout);
        this.pending.delete(message.id);
        if (message.type === "result") {
          if (this.workerLabel() === "Local Phonon-2") {
            const roundTripMs = performance.now() - pending.startedAt;
            const timing = message.timing;
            console.log(JSON.stringify({ level: "info", message: "phonon.worker.timing",
              at: Date.now(),
              readyWaitMs: roundMs(pending.readyWaitMs), workerRoundTripMs: roundMs(roundTripMs),
              ...timing,
              ...(timing ? { ipcAndQueueMs: roundMs(Math.max(0, roundTripMs - timing.decodeMs - timing.inferenceMs)) } : {}),
            }));
          }
          pending.resolve(message.text);
        }
        else pending.reject(new Error(message.message));
      });
      worker.stderr.resume(); // Exit and protocol errors report the stage without retaining arbitrary transcript text.
      worker.once("error", () => this.retireWorker(worker,
        new Error(`${this.workerLabel()} could not start; check the selected transcription runtime`)));
      worker.once("exit", (code, signal) => {
        if (this.worker !== worker) return;
        this.worker = null;
        this.ready = null;
        this.cancelStartup = null;
        failStart(`${this.workerLabel()} stopped before it was ready; check the selected transcription runtime`);
        this.failPending(new Error(`${this.workerLabel()} stopped (${signal ?? code ?? "unknown"})`));
      });
    });
  }

  private failPending(error: Error): void {
    for (const pending of this.pending.values()) {
      clearTimeout(pending.timeout);
      pending.reject(error);
    }
    this.pending.clear();
  }
}

export function isSupportedAudioMimeType(value: string): value is AudioMimeType {
  return value === "audio/mp4" || value === "audio/aac";
}

export function localWhisperModel(): string {
  return process.env.AGENTIC_WEAR_WHISPER_MODEL?.trim() || defaultModel;
}

export function localWhisperPythonPath(): string {
  return process.env.AGENTIC_WEAR_WHISPER_PYTHON?.trim() || join(installDirectory, "bin", "python3");
}

export function localWhisperEnvironment(offline = true): NodeJS.ProcessEnv {
  const environment: NodeJS.ProcessEnv = {
    ...childEnvironment(),
    HF_HOME: process.env.AGENTIC_WEAR_WHISPER_CACHE?.trim() || modelCacheDirectory,
    HF_HUB_DISABLE_PROGRESS_BARS: "1",
    TOKENIZERS_PARALLELISM: "false",
  };
  if (offline) environment.HF_HUB_OFFLINE = "1";
  else delete environment.HF_HUB_OFFLINE;
  return environment;
}

export async function assertLocalWhisperInstalled(): Promise<void> {
  await access(localWhisperPythonPath(), constants.X_OK).catch(() => {
    throw new Error("Local Whisper is not installed; run `agentic-wear transcription setup`");
  });
  await access(resolveFfmpegPath(), constants.X_OK).catch(() => {
    throw new Error("ffmpeg is missing; install it with `brew install ffmpeg`");
  });
}

export async function setupLocalWhisper(): Promise<void> {
  if (process.platform !== "darwin" || process.arch !== "arm64") {
    throw new Error("Automatic Local Whisper setup currently requires an Apple-silicon Mac");
  }
  const ffmpeg = resolveFfmpegPath();
  await access(ffmpeg, constants.X_OK).catch(() => {
    throw new Error("ffmpeg is required; install it with `brew install ffmpeg`, then run setup again");
  });
  const bootstrapPython = await resolveBootstrapPython();
  await mkdir(dirname(installDirectory), { recursive: true, mode: 0o700 });
  if (!existsSync(localWhisperPythonPath())) {
    await runVisible(bootstrapPython, ["-m", "venv", installDirectory]);
  }
  await runVisible(localWhisperPythonPath(), [
    "-m",
    "pip",
    "install",
    "--disable-pip-version-check",
    "--require-hashes", "--only-binary=:all:", "-r",
    resolve(dirname(fileURLToPath(import.meta.url)), "../whisper-requirements.txt"),
  ]);
  await runVisible(
    localWhisperPythonPath(),
    [workerPath(), "--model", localWhisperModel(), "--ffmpeg", ffmpeg, "--prepare"],
    localWhisperEnvironment(false),
  );
}

export function resolveTranscriptionProvider(value = process.env.AGENTIC_WEAR_TRANSCRIPTION_PROVIDER): "local" | "phonon" | "bark" | "fluidvoice" | "openai" {
  const normalized = value?.trim().toLowerCase() || "local";
  if (normalized === "local" || normalized === "phonon" || normalized === "bark" || normalized === "fluidvoice" || normalized === "openai") return normalized;
  throw new Error("AGENTIC_WEAR_TRANSCRIPTION_PROVIDER must be `local`, `phonon`, `bark`, `fluidvoice` or `openai`");
}

export function resolveFfmpegPath(): string {
  const configured = process.env.AGENTIC_WEAR_FFMPEG_PATH?.trim();
  if (configured) return configured;
  for (const candidate of ["/opt/homebrew/bin/ffmpeg", "/usr/local/bin/ffmpeg", "/usr/bin/ffmpeg"]) {
    if (existsSync(candidate)) return candidate;
  }
  return "/opt/homebrew/bin/ffmpeg";
}

async function resolveBootstrapPython(): Promise<string> {
  const configured = process.env.AGENTIC_WEAR_WHISPER_BOOTSTRAP_PYTHON?.trim();
  const candidates = [configured, "/opt/homebrew/bin/python3.11", "/usr/local/bin/python3.11", "/opt/homebrew/bin/python3", "/usr/local/bin/python3", "/usr/bin/python3"];
  for (const candidate of candidates) {
    if (!candidate) continue;
    try {
      await access(candidate, constants.X_OK);
      return candidate;
    } catch {
      // Try the next well-known absolute path.
    }
  }
  throw new Error("Python 3 is required to install Local Whisper");
}

function workerPath(): string {
  return resolve(dirname(fileURLToPath(import.meta.url)), "../whisper_worker.py");
}

function runVisible(executable: string, args: string[], env: NodeJS.ProcessEnv = childEnvironment()): Promise<void> {
  return new Promise((resolveRun, rejectRun) => {
    const child = spawn(executable, args, { env, stdio: "inherit" });
    child.once("error", rejectRun);
    child.once("exit", (code, signal) => {
      if (code === 0) resolveRun();
      else rejectRun(new Error(`${executable} failed (${signal ?? code ?? "unknown"})`));
    });
  });
}

type WorkerMessage =
  | { type: "ready" }
  | { type: "result"; id: string; text: string; timing?: WorkerTiming }
  | { type: "error"; id: string; message: string };

function parseWorkerMessage(line: string): WorkerMessage | null {
  try {
    const value: unknown = JSON.parse(line);
    if (typeof value !== "object" || value === null) return null;
    const type = Reflect.get(value, "type");
    if (type === "ready") return { type };
    const id = Reflect.get(value, "id");
    if (typeof id !== "string" || !id) return null;
    if (type === "result") {
      const text = Reflect.get(value, "text");
      // An empty/malformed completion is terminal, not a reason to wait for
      // the full request timeout after the worker has already answered.
      return typeof text === "string" && text.trim()
        ? { type, id, text: text.trim().slice(0, MAX_TRANSCRIPT_CHARS), timing: parseWorkerTiming(Reflect.get(value, "timing")) }
        : { type: "error", id, message: "No speech was recognized. Please try recording again." };
    }
    if (type === "error") {
      const message = Reflect.get(value, "message");
      return typeof message === "string" && message.trim()
        ? { type, id, message: message.trim().slice(0, 240) }
        : null;
    }
    return null;
  } catch {
    return null;
  }
}

function roundMs(value: number): number { return Math.round(value * 1000) / 1000; }
type WorkerTiming = { decodeMs: number; inferenceMs: number; audioDurationMs: number };
function parseWorkerTiming(value: unknown): WorkerTiming | undefined {
  if (typeof value !== "object" || value === null) return undefined;
  const decodeMs = Reflect.get(value, "decodeMs"), inferenceMs = Reflect.get(value, "inferenceMs"), audioDurationMs = Reflect.get(value, "audioDurationMs");
  if (![decodeMs, inferenceMs, audioDurationMs].every(n => typeof n === "number" && Number.isFinite(n) && n >= 0 && n <= 1_000_000)) return undefined;
  return { decodeMs: decodeMs as number, inferenceMs: inferenceMs as number, audioDurationMs: audioDurationMs as number };
}
