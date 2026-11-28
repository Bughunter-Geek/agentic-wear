import { childEnvironment } from "./child-environment.js";
import { dirname, isAbsolute, resolve } from "node:path";
import { constants } from "node:fs";
import { access } from "node:fs/promises";
import { fileURLToPath } from "node:url";
import { LocalWhisperTranscriber, resolveFfmpegPath } from "./local-whisper.js";
import type { AudioMimeType } from "./transcriber.js";

export function isLocalBarkConfigured(): boolean {
  return Boolean(process.env.AGENTIC_WEAR_BARK_TRIAL_DIR?.trim());
}

function trialDirectory(): string {
  const path = process.env.AGENTIC_WEAR_BARK_TRIAL_DIR?.trim();
  if (!path || !isAbsolute(path)) {
    throw new Error("Bark Clean is not configured: AGENTIC_WEAR_BARK_TRIAL_DIR must name the absolute isolated trial directory");
  }
  return path;
}

export async function assertLocalBarkInstalled(): Promise<void> {
  const root = trialDirectory();
  await access(resolve(root, ".venv/bin/python"), constants.X_OK);
  await access(resolveFfmpegPath(), constants.X_OK);
  for (const name of ["model.safetensors", "config.json", "tokenizer.model"]) {
    await access(resolve(root, "cache/bark_mlx_fp16", name), constants.R_OK);
  }
}

/** Lazy, optional fp16 worker. Never replaces, prepares, or closes another backend. */
export class LocalBarkTranscriber extends LocalWhisperTranscriber {
  private idleTimer?: NodeJS.Timeout;
  private activeRequests = 0;

  constructor(root = trialDirectory(), private readonly idleMs = 60_000) {
    super(resolve(root, ".venv/bin/python"), resolveFfmpegPath(), root, {
      path: resolve(dirname(fileURLToPath(import.meta.url)), "../bark_worker.py"),
      label: "Local Bark Clean",
      environment: {
        ...childEnvironment(),
        HF_HOME: resolve(root, "cache/huggingface"),
        XDG_CACHE_HOME: resolve(root, "cache/xdg"),
        TMPDIR: resolve(root, "tmp"),
        HF_HUB_OFFLINE: "1", TRANSFORMERS_OFFLINE: "1",
        HF_HUB_DISABLE_TELEMETRY: "1", HF_HUB_DISABLE_IMPLICIT_TOKEN: "1",
        DO_NOT_TRACK: "1", TOKENIZERS_PARALLELISM: "false", PYTHONDONTWRITEBYTECODE: "1",
      },
    });
  }

  override async transcribe(audio: Uint8Array, mimeType: AudioMimeType): Promise<string> {
    clearTimeout(this.idleTimer);
    this.activeRequests++;
    try { return await super.transcribe(audio, mimeType); }
    finally {
      this.activeRequests--;
      if (this.activeRequests === 0) {
        this.idleTimer = setTimeout(() => { void this.close(); }, this.idleMs);
        this.idleTimer.unref();
      }
    }
  }

  override async close(): Promise<void> {
    clearTimeout(this.idleTimer);
    this.idleTimer = undefined;
    await super.close();
  }
}
