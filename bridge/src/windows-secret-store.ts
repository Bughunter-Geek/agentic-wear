import { createHash } from "node:crypto";
import { mkdir, readFile, rename, unlink, writeFile } from "node:fs/promises";
import { homedir } from "node:os";
import { join } from "node:path";
import { childEnvironment } from "./child-environment.js";
import { createPowerShellRunner, type PowerShellRunner } from "./windows-powershell.js";

/**
 * Windows counterpart of the macOS Keychain items: each secret is encrypted with DPAPI for the
 * current Windows user and stored as one file under %LOCALAPPDATA%\Agentic Wear\secrets.
 * The secret never appears in a command line; PowerShell receives it on stdin as base64.
 */
const SECRET_FILE_VERSION = 1;
const SCOPE_VARIABLE = "AGENTIC_WEAR_SECRET_SCOPE";

export function windowsSecretDirectory(env: NodeJS.ProcessEnv = process.env): string {
  const base = env.LOCALAPPDATA?.trim() || join(homedir(), "AppData", "Local");
  return join(base, "Agentic Wear", "secrets");
}

/** Account names contain ":", which Windows file names cannot, so the file is named by a digest. */
export function windowsSecretFile(service: string, account: string, env: NodeJS.ProcessEnv = process.env): string {
  const digest = createHash("sha256").update(`${service}\u0000${account}`, "utf8").digest("hex");
  return join(windowsSecretDirectory(env), `${digest}.dpapi.json`);
}

/** The scope binds each ciphertext to its own item, so a file copied over another item fails to decrypt. */
function scope(service: string, account: string): string {
  return `${service}\u0000${account}`;
}

const protectScript = [
  "$ErrorActionPreference = 'Stop'",
  "Add-Type -AssemblyName System.Security",
  "$plain = [Convert]::FromBase64String([Console]::In.ReadToEnd().Trim())",
  `$entropy = [Text.Encoding]::UTF8.GetBytes($env:${SCOPE_VARIABLE})`,
  "$cipher = [Security.Cryptography.ProtectedData]::Protect($plain, $entropy, [Security.Cryptography.DataProtectionScope]::CurrentUser)",
  "[Console]::Out.Write([Convert]::ToBase64String($cipher))",
].join("\n");

const unprotectScript = [
  "$ErrorActionPreference = 'Stop'",
  "Add-Type -AssemblyName System.Security",
  "$cipher = [Convert]::FromBase64String([Console]::In.ReadToEnd().Trim())",
  `$entropy = [Text.Encoding]::UTF8.GetBytes($env:${SCOPE_VARIABLE})`,
  "$plain = [Security.Cryptography.ProtectedData]::Unprotect($cipher, $entropy, [Security.Cryptography.DataProtectionScope]::CurrentUser)",
  "[Console]::Out.Write([Convert]::ToBase64String($plain))",
].join("\n");

export const runWindowsPowerShell: PowerShellRunner =
  createPowerShellRunner("Windows could not protect or read the bridge secret (DPAPI)");

type SecretFile = { v: number; service: string; account: string; ciphertext: string };

function powerShellEnvironment(service: string, account: string): NodeJS.ProcessEnv {
  return { ...childEnvironment(), [SCOPE_VARIABLE]: scope(service, account) };
}

export async function setWindowsSecret(service: string, account: string, secret: string,
  run: PowerShellRunner = runWindowsPowerShell, env: NodeJS.ProcessEnv = process.env): Promise<void> {
  if (secret.length < 20) throw new Error("Refusing to store a short secret");
  const ciphertext = (await run(protectScript, Buffer.from(secret, "utf8").toString("base64"),
    powerShellEnvironment(service, account))).trim();
  if (!/^[A-Za-z0-9+/]+={0,2}$/u.test(ciphertext)) throw new Error("Windows returned an invalid protected secret");
  const path = windowsSecretFile(service, account, env);
  await mkdir(windowsSecretDirectory(env), { recursive: true });
  const body: SecretFile = { v: SECRET_FILE_VERSION, service, account, ciphertext };
  const temporary = `${path}.${process.pid}.tmp`;
  await writeFile(temporary, `${JSON.stringify(body)}\n`, { encoding: "utf8", flag: "w" });
  await rename(temporary, path);
}

export async function readWindowsSecret(service: string, account: string,
  run: PowerShellRunner = runWindowsPowerShell, env: NodeJS.ProcessEnv = process.env): Promise<string> {
  const path = windowsSecretFile(service, account, env);
  let parsed: SecretFile;
  try {
    parsed = JSON.parse(await readFile(path, "utf8")) as SecretFile;
  } catch (error) {
    if ((error as NodeJS.ErrnoException).code === "ENOENT") throw new Error("The bridge secret is not stored on this Windows account");
    throw new Error("The stored bridge secret is unreadable");
  }
  if (parsed.v !== SECRET_FILE_VERSION || parsed.service !== service || parsed.account !== account ||
      typeof parsed.ciphertext !== "string") throw new Error("The stored bridge secret does not match its item");
  const plain = Buffer.from((await run(unprotectScript, parsed.ciphertext, powerShellEnvironment(service, account))).trim(),
    "base64").toString("utf8");
  if (plain.length < 20) throw new Error("The stored bridge secret is invalid");
  return plain;
}

export async function deleteWindowsSecret(service: string, account: string, env: NodeJS.ProcessEnv = process.env): Promise<void> {
  // Like `security delete-generic-password`, a missing item is an error the caller may ignore.
  await unlink(windowsSecretFile(service, account, env));
}
