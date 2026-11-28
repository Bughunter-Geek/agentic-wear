#!/usr/bin/env node
import { execFile } from "node:child_process";
import { constants, existsSync } from "node:fs";
import { access, stat } from "node:fs/promises";
import { homedir } from "node:os";
import { dirname, isAbsolute, join, resolve } from "node:path";
import { loadEnvFile } from "node:process";
import { fileURLToPath } from "node:url";
import { promisify } from "node:util";
import { BridgeService } from "./bridge-service.js";
import { configPath, readConfig, writeConfig, type BridgeConfig } from "./config.js";
import { generateBridgeKeyPair } from "./crypto-box.js";
import {
  bridgeCredentialAccount,
  deleteKeychainSecret,
  pairingAuthenticatorAccount,
  privateKeyAccount,
  readKeychainSecret,
  relayBootstrapSecret,
  setKeychainSecret,
} from "./keychain.js";
import {
  formatPairingCode,
  generatePairingCode,
  PairingAuthenticator,
} from "./pairing-auth.js";
import { RelayClient, resolveBridgeRelayUrl } from "./relay-client.js";
import { assertLocalPhononRuntimeInstalled, createLocalPhononTranscriber, isLocalPhononConfigured, localPhononRuntime, localPhononRuntimeModel } from "./local-coreml-phonon.js";
import { OpenAITranscriber } from "./transcriber.js";
import type { Transcriber } from "./transcriber.js";
import { LocalBarkTranscriber, assertLocalBarkInstalled, isLocalBarkConfigured } from "./local-bark.js";
import { LocalFluidVoiceTranscriber } from "./local-fluidvoice.js";
import { SelectableTranscriber } from "./selectable-transcriber.js";
import {
  assertLocalWhisperInstalled,
  LocalWhisperTranscriber,
  localWhisperModel,
  resolveTranscriptionProvider,
  setupLocalWhisper,
} from "./local-whisper.js";
import {
  inspectLaunchAgent,
  installLaunchAgent,
  uninstallLaunchAgent,
} from "./launchd.js";
import { uninstallCodexRelayConfig } from "./codex-relay-config.js";
import { inspectWindowsTask, installWindowsTask, uninstallWindowsTask } from "./windows-task.js";
import { resolveWindowsCodexExecutable } from "./windows-codex.js";

const execFileAsync = promisify(execFile);

async function main(): Promise<void> {
  loadLocalEnvironment();
  const [command, ...args] = process.argv.slice(2);
  if (command === "revoke-device") {
    const config = await readConfig();
    if (args.length !== 2 || args[0] !== "--confirm-pair" || args[1] !== config.pairId)
      throw new Error(`To revoke this Watch, repeat revoke-device --confirm-pair ${config.pairId}`);
    const credential = await readKeychainSecret(bridgeCredentialAccount(config.pairId));
    await new RelayClient(config.relayUrl, config.pairId, credential).revokeDevice();
    console.log("Watch and bridge credentials for this pairing were revoked. Pair again to reconnect.");
  } else if (command === "pair") await pair(args);
  else if (command === "start") await start();
  else if (command === "doctor") await doctor();
  else if (command === "service") await service(args);
  else if (command === "transcription") await transcription(args);
  else if (command === "help" || command === "--help" || command === undefined) usage();
  else throw new Error(`Unknown command: ${command}`);
}

async function transcription(args: string[]): Promise<void> {
  const action = args[0];
  if (args.length !== 1 || action !== "setup") throw new Error("Use `agentic-wear transcription setup`");
  console.log(`Preparing free Local Whisper transcription (${localWhisperModel()})…`);
  await setupLocalWhisper();
  console.log("Local Whisper is ready. No OpenAI API key or per-minute transcription billing is required.");
}

async function service(args: string[]): Promise<void> {
  const action = args[0];
  if (args.length !== 1 || !action) throw new Error("Use `agentic-wear service install|uninstall|status`");
  const windows = process.platform === "win32";
  if (action === "install") {
    const root = resolve(dirname(fileURLToPath(import.meta.url)), "../..");
    const builtCli = resolve(root, "bridge", "dist", "cli.js");
    if (!existsSync(builtCli)) throw new Error("Build the bridge first with `npm --prefix bridge run build`");
    const codexPath = await resolveCodexExecutable();
    // Current releases submit canonical user turns through the shared App
    // Server. Remove the legacy native-tool relay block during upgrade so no
    // background MCP process can recreate tool-context-only prompts.
    await uninstallCodexRelayConfig();
    const path = windows
      ? await installWindowsTask(root, process.execPath)
      : await installLaunchAgent(root, process.execPath, codexPath);
    const verification = windows ? await inspectWindowsTask(root) : await inspectLaunchAgent(root);
    if (!verification.matchesRepo) {
      throw new Error(`Service installation failed verification: ${windows ? "the task" : "plist"} points to ${verification.workingDirectory ?? "unknown"} instead of ${root}`);
    }
    console.log(`Background bridge installed and verified: ${path} (PID ${verification.pid ?? "active"})`);
    return;
  }
  if (action === "uninstall") {
    if (windows) await uninstallWindowsTask();
    else await uninstallLaunchAgent();
    await uninstallCodexRelayConfig();
    console.log(windows
      ? "Background bridge removed. Pairing and protected secrets were preserved."
      : "Background bridge removed. Pairing and Keychain data were preserved.");
    return;
  }
  if (action === "status") {
    const root = resolve(dirname(fileURLToPath(import.meta.url)), "../..");
    const inspection = windows ? await inspectWindowsTask(root) : await inspectLaunchAgent(root);
    if (!inspection.installed) {
      console.log("Background bridge is not installed.");
      if (process.platform === "darwin" || windows) process.exitCode = 1;
      return;
    }
    if (!inspection.matchesRepo) {
      console.warn(`WARNING: Background bridge is installed from a different checkout: ${inspection.workingDirectory ?? "unknown"} (current repo: ${root})`);
      console.warn("Run `agentic-wear service install` to migrate to this checkout.");
      process.exitCode = 1;
      return;
    }
    console.log(
      inspection.running
        ? `Background bridge is running (PID ${inspection.pid ?? "active"}). Working directory: ${inspection.workingDirectory}`
        : "Background bridge is loaded but not running.",
    );
    if (!inspection.running) process.exitCode = 1;
    return;
  }
  throw new Error("Use `agentic-wear service install|uninstall|status`");
}

async function pair(args: string[]): Promise<void> {
  const options = parseOptions(args);
  const relayUrl = option(options, "relay") ?? process.env.AGENTIC_WEAR_RELAY_URL;
  if (!relayUrl) throw new Error("Pass --relay https://your-relay.example or set AGENTIC_WEAR_RELAY_URL");
  const bootstrapSecret = await relayBootstrapSecret(relayUrl);
  if (!bootstrapSecret || bootstrapSecret.length < 20) throw new Error("AGENTIC_WEAR_BOOTSTRAP_SECRET is missing");
  if (existsSync(configPath()) && !options.has("replace")) {
    throw new Error("Agentic Wear is already configured. Pass --replace to intentionally create a new pairing.");
  }
  const defaultCwd = resolve(option(options, "cwd") ?? process.cwd());
  if (!(await stat(defaultCwd)).isDirectory()) throw new Error("--cwd must point to a directory");

  const code = generatePairingCode();
  const authenticator = await PairingAuthenticator.fromCode(code);
  const keyPair = await generateBridgeKeyPair();
  const relay = new RelayClient(relayUrl);
  const result = await relay.startPairing(authenticator.pairId, keyPair.publicKeyBase64, bootstrapSecret);
  await setKeychainSecret(privateKeyAccount(result.pairId), keyPair.privateKeyMaterial);
  await setKeychainSecret(bridgeCredentialAccount(result.pairId), result.bridgeCredential);
  await setKeychainSecret(pairingAuthenticatorAccount(result.pairId), authenticator.encodedSecret);
  const config: BridgeConfig = {
    version: 2,
    relayUrl,
    pairId: result.pairId,
    bridgePublicKey: keyPair.publicKeyBase64,
    watchPublicKey: null,
    defaultCwd,
    watchOwnedThreadIds: [],
  };
  await writeConfig(config);
  console.log(`Pairing code: ${formatPairingCode(code)}`);
  console.log(`Expires in: ${Math.ceil(result.expiresInSeconds / 60)} minutes`);
  console.log("Open Agentic Wear on the watch and enter this code and your relay URL. Waiting for mutual authentication…");
  const pairedRelay = new RelayClient(relayUrl, result.pairId, result.bridgeCredential);
  config.watchPublicKey = await completeAuthenticatedPairing(
    config,
    pairedRelay,
    authenticator,
    result.expiresInSeconds * 1_000,
  );
  await writeConfig(config);
  await deleteKeychainSecret(pairingAuthenticatorAccount(result.pairId));
  console.log("Authenticated pairing complete. Run `agentic-wear start` or install the background service.");
}

async function start(): Promise<void> {
  process.env.AGENTIC_WEAR_CODEX_PATH ||= await resolveCodexExecutable();
  const config = await readConfig();
  const [privateKey, credential] = await Promise.all([
    readKeychainSecret(privateKeyAccount(config.pairId)),
    readKeychainSecret(bridgeCredentialAccount(config.pairId)),
  ]);
  const relay = new RelayClient(resolveBridgeRelayUrl(config.relayUrl), config.pairId, credential);
  if (!config.watchPublicKey) {
    const authenticator = await PairingAuthenticator.fromEncodedSecret(
      await readKeychainSecret(pairingAuthenticatorAccount(config.pairId)),
    );
    config.watchPublicKey = await completeAuthenticatedPairing(config, relay, authenticator, 10 * 60 * 1_000);
    await writeConfig(config);
    await deleteKeychainSecret(pairingAuthenticatorAccount(config.pairId));
  }
  const provider = resolveTranscriptionProvider();
  const selectedTranscriber: Transcriber = provider === "local"
    ? new LocalWhisperTranscriber()
    : provider === "phonon" ? createLocalPhononTranscriber()
      : provider === "bark" ? new LocalBarkTranscriber()
        : provider === "fluidvoice" ? new LocalFluidVoiceTranscriber() : openAiTranscriber();
  const transcriber = new SelectableTranscriber(selectedTranscriber, {
    ...(isLocalBarkConfigured() ? { bark: provider === "bark" ? selectedTranscriber : new LocalBarkTranscriber() } : {}),
    whisper: provider === "local" ? selectedTranscriber : new LocalWhisperTranscriber(),
    fluidvoice: provider === "fluidvoice" ? selectedTranscriber : new LocalFluidVoiceTranscriber(),
    ...(provider === "phonon" ? { phonon: selectedTranscriber }
      : isLocalPhononConfigured()
        ? { phonon: createLocalPhononTranscriber() } : {}),
  }, provider === "phonon" ? "phonon" : provider === "bark" ? "bark" : provider === "fluidvoice" ? "fluidvoice" : provider === "local" ? "whisper" : undefined);
  if (provider === "local") await assertLocalWhisperInstalled();
  if (provider === "phonon") await assertLocalPhononRuntimeInstalled();
  if (provider === "bark") await assertLocalBarkInstalled();
  // BridgeService prepares local models after opening its network transport.
  // Phonon compilation/loading must not prevent cloud text and native voice.
  const service = new BridgeService(
    config,
    relay,
    privateKey,
    transcriber,
  );
  const stop = () => service.stop();
  process.once("SIGINT", stop);
  process.once("SIGTERM", stop);
  console.log(JSON.stringify({ level: "info", message: "Agentic Wear bridge starting" }));
  await service.run();
}

async function completeAuthenticatedPairing(
  config: { pairId: string; bridgePublicKey: string },
  relay: RelayClient,
  authenticator: PairingAuthenticator,
  timeoutMs: number,
): Promise<string> {
  if (authenticator.pairId !== config.pairId) throw new Error("Stored pairing authenticator does not match this pairing");
  const deadline = Date.now() + timeoutMs;
  let lastConfirmationError: unknown;
  while (Date.now() < deadline) {
    const status = await relay.status();
    if (status.watchPublicKey && status.watchProof) {
      const valid = await authenticator.verifyProof(
        "watch",
        config.bridgePublicKey,
        status.watchPublicKey,
        status.watchProof,
      );
      if (!valid) throw new Error("Pairing authentication failed: the relay presented an invalid watch proof");
      if (status.paired) return status.watchPublicKey;
      const bridgeProof = await authenticator.createProof(
        "bridge",
        config.bridgePublicKey,
        status.watchPublicKey,
      );
      try {
        await relay.confirmPairing(status.watchPublicKey, status.watchProof, bridgeProof);
        return status.watchPublicKey;
      } catch (error) {
        lastConfirmationError = error;
      }
    }
    await wait(500);
  }
  const detail = lastConfirmationError instanceof Error ? `: ${lastConfirmationError.message}` : "";
  throw new Error(`Authenticated pairing timed out${detail}`);
}

function wait(milliseconds: number): Promise<void> {
  return new Promise((resolve) => setTimeout(resolve, milliseconds));
}

async function doctor(): Promise<void> {
  const checks: Array<{ check: string; ok: boolean; detail: string }> = [];
  try {
    const executable = await resolveCodexExecutable();
    const { stdout } = await execFileAsync(executable, ["--version"], {
      timeout: 10_000,
      maxBuffer: 64 * 1_024,
    });
    checks.push({ check: "codex", ok: true, detail: `${stdout.trim().slice(0, 100)} · ${executable}` });
  } catch {
    checks.push({ check: "codex", ok: false, detail: "Codex CLI was not found" });
  }
  try {
    const config = await readConfig();
    checks.push({ check: "config", ok: true, detail: configPath() });
    await Promise.all([
      readKeychainSecret(privateKeyAccount(config.pairId)),
      readKeychainSecret(bridgeCredentialAccount(config.pairId)),
    ]);
    checks.push({ check: "keychain", ok: true, detail: "Bridge credentials are present" });
    const status = await new RelayClient(
      config.relayUrl,
      config.pairId,
      await readKeychainSecret(bridgeCredentialAccount(config.pairId)),
    ).status();
    checks.push({ check: "relay", ok: status.paired, detail: status.paired ? "Watch is paired" : "Waiting for watch pairing" });
  } catch (error) {
    checks.push({ check: "configuration", ok: false, detail: safeMessage(error) });
  }
  try {
    const provider = resolveTranscriptionProvider();
    if (provider === "local") {
      await assertLocalWhisperInstalled();
      checks.push({ check: "transcription", ok: true, detail: `Local Whisper · ${localWhisperModel()} · no API billing` });
    } else if (provider === "phonon") {
      await assertLocalPhononRuntimeInstalled();
      checks.push({ check: "transcription", ok: true, detail: `Experimental local Phonon-2 (${localPhononRuntime()}) · ${localPhononRuntimeModel()} · English only · no API billing` });
    } else if (provider === "fluidvoice") {
      checks.push({ check: "transcription", ok: true, detail: "Fluid Speech Pro via desktop app local API · actual readiness checked per recording" });
    } else if (provider === "bark") {
      await assertLocalBarkInstalled();
      checks.push({ check: "transcription", ok: true, detail: "Bark 3.0 Clean · local · loads on demand" });
    } else {
      openAiTranscriber();
      checks.push({ check: "transcription", ok: true, detail: "OpenAI API · paid opt-in" });
    }
  } catch (error) {
    checks.push({ check: "transcription", ok: false, detail: safeMessage(error) });
  }
  for (const check of checks) console.log(`${check.ok ? "✓" : "✗"} ${check.check}: ${check.detail}`);
  if (checks.some((check) => !check.ok)) process.exitCode = 1;
}

async function resolveCodexExecutable(): Promise<string> {
  if (process.platform === "win32") return resolveWindowsCodexExecutable(process.env.AGENTIC_WEAR_CODEX_PATH);
  const configured = process.env.AGENTIC_WEAR_CODEX_PATH?.trim();
  const desktopCandidates = [
    "/Applications/ChatGPT.app/Contents/Resources/codex",
    join(homedir(), "Applications", "ChatGPT.app", "Contents", "Resources", "codex"),
  ];
  let candidate = configured;
  if (!candidate) {
    for (const desktopCandidate of desktopCandidates) {
      try {
        await access(desktopCandidate, constants.X_OK);
        candidate = desktopCandidate;
        break;
      } catch {
        // Keep looking for a current desktop-bundled Codex runtime.
      }
    }
  }
  candidate ||= (await execFileAsync("/usr/bin/which", ["codex"], {
    timeout: 10_000,
    maxBuffer: 64 * 1_024,
  })).stdout.trim().split(/\r?\n/u)[0];
  if (!candidate || !isAbsolute(candidate)) {
    throw new Error("Codex executable could not be resolved to an absolute path");
  }
  await access(candidate, constants.X_OK);
  return candidate;
}

function loadLocalEnvironment(): void {
  const path = process.env.AGENTIC_WEAR_ENV_FILE ?? fileURLToPath(new URL("../../.env.local", import.meta.url));
  if (existsSync(path)) loadEnvFile(path);
}

function parseOptions(args: string[]): Map<string, string | true> {
  const options = new Map<string, string | true>();
  for (let index = 0; index < args.length; index += 1) {
    const current = args[index];
    if (!current?.startsWith("--")) throw new Error(`Unexpected argument: ${current ?? ""}`);
    const name = current.slice(2);
    if (["replace"].includes(name)) {
      options.set(name, true);
      continue;
    }
    const value = args[index + 1];
    if (!value || value.startsWith("--")) throw new Error(`Missing value for --${name}`);
    options.set(name, value);
    index += 1;
  }
  return options;
}

function option(options: Map<string, string | true>, name: string): string | undefined {
  const value = options.get(name);
  return typeof value === "string" ? value : undefined;
}

function usage(): void {
  console.log(`Agentic Wear bridge

Usage:
  agentic-wear revoke-device --confirm-pair <pair-id>
  agentic-wear pair --relay <https-url> [--cwd <directory>] [--replace]
  agentic-wear start
  agentic-wear doctor
  agentic-wear transcription setup
  agentic-wear service install|uninstall|status`);
}

function openAiTranscriber(): OpenAITranscriber {
  const apiKey = process.env.OPENAI_API_KEY;
  if (!apiKey) throw new Error("OPENAI_API_KEY is required only when AGENTIC_WEAR_TRANSCRIPTION_PROVIDER=openai");
  return new OpenAITranscriber(apiKey, process.env.AGENTIC_WEAR_TRANSCRIPTION_MODEL ?? "gpt-transcribe");
}

function safeMessage(error: unknown): string {
  return (error instanceof Error ? error.message : "Unknown error").trim().replace(/\s+/gu, " ").slice(0, 260);
}

void main().catch((error: unknown) => {
  console.error(`Agentic Wear: ${safeMessage(error)}`);
  process.exitCode = 1;
});
