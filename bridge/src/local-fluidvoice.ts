import { childEnvironment } from "./child-environment.js";
import { execFile } from "node:child_process";
import { localSpeechRequest } from "./local-peer.js";
import { promisify } from "node:util";
import { MAX_AUDIO_BYTES, MAX_TRANSCRIPT_CHARS } from "./limits.js";
import type { AudioMimeType, Transcriber } from "./transcriber.js";
import { cleanupComparable, losesExplicitProhibition, omitsDictationContent, type DraftEdit } from "./draft-editor.js";

const execFileAsync = promisify(execFile);
const modelId = "fluid-parakeet-pro";
const providerName = "Fluid Speech Pro";
/** FluidVoice's on-device cleanup provider (Fluid Intelligence, e.g. Fluid 1.1 Splash) and its prompt selection. */
const cleanupProviderID = "fluid-1";
const fluidIntelligencePromptID = "__FLUID_1__";
const maxResponseBytes = 128 * 1024;

export async function selectedFluidVoiceModel(): Promise<string> {
  try {
    const { stdout } = await execFileAsync("/usr/bin/defaults", ["read", "com.FluidApp.app", "SelectedSpeechModel"],
      { env: childEnvironment(), timeout: 3_000, maxBuffer: 4096 });
    return stdout.trim();
  } catch {
    throw new Error("Could not verify FluidVoice's selected model. Open FluidVoice and select Fluid Speech Pro.");
  }
}

/** Fixed loopback transport: no proxy environment, DNS, redirects, or remote fallback. */
export async function postFluidVoiceAudio(audio: Uint8Array, mimeType: AudioMimeType): Promise<unknown> {
  const response = await localSpeechRequest("fluidvoice", "/v1/transcribe", "POST", {
    "content-type": mimeType, "content-length": String(audio.byteLength),
    "x-filename": mimeType === "audio/aac" ? "watch.aac" : "watch.m4a",
  }, Buffer.from(audio), AbortSignal.timeout(120_000), maxResponseBytes).catch((error: unknown) => {
    if ((error as NodeJS.ErrnoException).code === "ECONNREFUSED")
      throw new Error("FluidVoice's local API is unavailable. Open FluidVoice with its local API enabled.");
    throw error;
  });
  if (response.status !== 200) throw new Error("FluidVoice could not transcribe the recording. Check that the app is ready.");
  try { return await response.json(); } catch { throw new Error("FluidVoice returned an invalid response."); }
}

/** Uses the running desktop app and its selected Pro model; never starts/reconfigures it. */
export class LocalFluidVoiceTranscriber implements Transcriber {
  constructor(
    private readonly selectedModel: () => Promise<string> = selectedFluidVoiceModel,
    private readonly postAudio: (audio: Uint8Array, mime: AudioMimeType) => Promise<unknown> = postFluidVoiceAudio,
  ) {}

  async transcribe(audio: Uint8Array, mimeType: AudioMimeType): Promise<string> {
    if ((mimeType !== "audio/aac" && mimeType !== "audio/mp4") || audio.byteLength < 1024 || audio.byteLength > MAX_AUDIO_BYTES) {
      throw new Error("Voice recordings must be AAC/MP4 between 1 KiB and the four-minute limit");
    }
    if (await this.selectedModel() !== modelId) {
      throw new Error("Select Fluid Speech Pro in FluidVoice before using this dictation option. No audio was sent to the app.");
    }
    const result = await this.postAudio(audio, mimeType);
    if (!result || typeof result !== "object" || !("provider" in result) || result.provider !== providerName) {
      throw new Error("FluidVoice did not confirm Fluid Speech Pro. Check the selected model; no other backend was used as a fallback.");
    }
    if (!("text" in result) || typeof result.text !== "string" || !result.text.trim()) {
      throw new Error("Fluid Speech Pro did not return recognizable speech");
    }
    return result.text.trim().slice(0, MAX_TRANSCRIPT_CHARS);
  }
}

/** Splash writes numbers as digits and drops fillers; neither may count as lost content (shared with the local polish). */
const comparable = cleanupComparable;

async function readFluidVoiceSetting(key: string): Promise<string | undefined> {
  try {
    const { stdout } = await execFileAsync("/usr/bin/defaults", ["read", "com.FluidApp.app", key],
      { env: childEnvironment(), timeout: 3_000, maxBuffer: 4096 });
    return stdout.trim();
  } catch {
    return undefined;
  }
}

/**
 * FluidVoice cleans dictation on this Mac only when its dictation cleanup is on and set to Fluid Intelligence.
 * Any other choice can route the text to a cloud provider, so the bridge then leaves the transcript as it is.
 */
export async function fluidVoiceLocalCleanupSelected(): Promise<boolean> {
  const [prompt, off] = await Promise.all([readFluidVoiceSetting("SelectedDictationPromptID"), readFluidVoiceSetting("DictationPromptOff")]);
  return prompt === fluidIntelligencePromptID && off !== "1";
}

/** FluidVoice's own dictation cleanup over the same verified loopback transport as transcription. */
export async function postFluidVoiceCleanup(text: string): Promise<unknown> {
  const body = Buffer.from(JSON.stringify({ text }), "utf8");
  const response = await localSpeechRequest("fluidvoice", "/v1/postprocess", "POST", {
    "content-type": "application/json", "content-length": String(body.byteLength),
  }, body, AbortSignal.timeout(10_000), maxResponseBytes);
  if (response.status !== 200) throw new Error("FluidVoice could not clean up the dictation.");
  try { return await response.json(); } catch { throw new Error("FluidVoice returned an invalid cleanup response."); }
}

/**
 * Cleans a Fluid Speech Pro transcript with FluidVoice's on-device cleanup model (Fluid 1.1 Splash): fillers,
 * repeats and spoken self-corrections. The raw transcript stays the result whenever cleanup is off, fails,
 * did not come from Fluid Intelligence, or changed or dropped part of the message.
 */
export class FluidVoiceCleanup {
  constructor(
    private readonly selected: () => Promise<boolean> = fluidVoiceLocalCleanupSelected,
    private readonly post: (text: string) => Promise<unknown> = postFluidVoiceCleanup,
  ) {}

  async clean(raw: string): Promise<DraftEdit> {
    if (!await this.selected()) return { text: raw, outcome: "fluid_cleanup_off" };
    let result: unknown;
    try {
      result = await this.post(raw);
    } catch {
      return { text: raw, notice: "FluidVoice cleanup unavailable. The transcript is unedited.", outcome: "fluid_cleanup_unavailable" };
    }
    const fields = result && typeof result === "object" ? result as { provider?: unknown; text?: unknown } : {};
    if (fields.provider !== cleanupProviderID) {
      return { text: raw, notice: "FluidVoice didn't clean this up on your Mac. The transcript is unedited.", outcome: "fluid_cleanup_unverified" };
    }
    const cleaned = typeof fields.text === "string" ? fields.text.trim().slice(0, MAX_TRANSCRIPT_CHARS) : "";
    if (!cleaned) return { text: raw, outcome: "fluid_cleanup_empty" };
    if (cleaned === raw) return { text: raw, outcome: "fluid_cleanup_unchanged" };
    if (losesExplicitProhibition(comparable(raw), comparable(cleaned))) {
      return { text: raw, notice: "Cleanup changed a do-not instruction. The transcript is unedited.", outcome: "fluid_cleanup_prohibition_guard" };
    }
    if (omitsDictationContent(comparable(raw), comparable(cleaned))) {
      return { text: raw, notice: "Cleanup left out part of the message. The transcript is unedited.", outcome: "fluid_cleanup_content_guard" };
    }
    return { text: cleaned, outcome: "fluid_cleanup" };
  }
}
