import { mkdtemp, readdir, readFile, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { basename, join } from "node:path";
import { afterEach, describe, expect, it } from "vitest";
import { childEnvironment } from "../src/child-environment.js";
import { powerShellArguments, windowsPowerShellPath, type PowerShellRunner } from "../src/windows-powershell.js";
import {
  deleteWindowsSecret,
  readWindowsSecret,
  setWindowsSecret,
  windowsSecretFile,
} from "../src/windows-secret-store.js";
import {
  generateWindowsTaskXml,
  inspectWindowsTask,
  installWindowsTask,
  parseWindowsTaskArguments,
  parseWindowsTaskXml,
  windowsTaskArguments,
  windowsUserId,
} from "../src/windows-task.js";
import { resolveWindowsCodexExecutable, type WindowsCodexLookup } from "../src/windows-codex.js";

const service = "io.github.sirbughunter.agenticwear.bridge";
const secret = "fixture-secret-value-0123456789";

describe("child environment on Windows", () => {
  const parent = {
    PATH: "C:\\Windows\\System32", SystemRoot: "C:\\Windows", ComSpec: "C:\\Windows\\System32\\cmd.exe",
    LOCALAPPDATA: "C:\\Users\\tester\\AppData\\Local", OPENAI_API_KEY: "fixture", AGENTIC_WEAR_BOOTSTRAP_SECRET: "fixture",
  };

  it("adds the system variables Windows programs need, and still no secrets", () => {
    expect(childEnvironment([], parent, "win32")).toEqual({
      PATH: "C:\\Windows\\System32", SystemRoot: "C:\\Windows", ComSpec: "C:\\Windows\\System32\\cmd.exe",
      LOCALAPPDATA: "C:\\Users\\tester\\AppData\\Local",
    });
  });

  it("leaves macOS children exactly as before", () => {
    expect(childEnvironment([], parent, "darwin")).toEqual({ PATH: "C:\\Windows\\System32" });
  });
});

describe("Windows PowerShell invocation", () => {
  it("uses the absolute system PowerShell and keeps the script out of plain argv", () => {
    expect(windowsPowerShellPath({ SystemRoot: "D:\\Win" })).toBe("D:\\Win\\System32\\WindowsPowerShell\\v1.0\\powershell.exe");
    const args = powerShellArguments("Write-Output 'x'");
    expect(args.slice(0, -1)).toEqual(["-NoLogo", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-EncodedCommand"]);
    expect(Buffer.from(args.at(-1)!, "base64").toString("utf16le")).toBe("Write-Output 'x'");
  });
});

describe("Windows DPAPI secret store", () => {
  let directory = "";
  afterEach(async () => { if (directory) await rm(directory, { recursive: true, force: true }); });

  /** Stands in for DPAPI: reversible, and bound to the scope like DPAPI's optional entropy. */
  const calls: Array<{ script: string; input: string; scope: string | undefined }> = [];
  const fakeDpapi: PowerShellRunner = async (script, input, env) => {
    calls.push({ script, input, scope: env.AGENTIC_WEAR_SECRET_SCOPE });
    const scope = env.AGENTIC_WEAR_SECRET_SCOPE ?? "";
    if (script.includes("::Protect(")) return Buffer.from(`${scope}|${input}`).toString("base64");
    const [boundScope, payload] = Buffer.from(input, "base64").toString().split("|");
    if (boundScope !== scope) throw new Error("Windows could not protect or read the bridge secret (DPAPI)");
    return payload ?? "";
  };

  it("stores one encrypted file per item and reads it back", async () => {
    directory = await mkdtemp(join(tmpdir(), "aw-win-secret-"));
    const env = { LOCALAPPDATA: directory };
    await setWindowsSecret(service, "pair-1:ecdh-private-key", secret, fakeDpapi, env);
    const file = windowsSecretFile(service, "pair-1:ecdh-private-key", env);
    expect(basename(file)).toMatch(/^[0-9a-f]{64}\.dpapi\.json$/u);
    const stored = await readFile(file, "utf8");
    expect(stored).not.toContain(secret);
    expect(calls.at(-1)?.input).toBe(Buffer.from(secret).toString("base64"));
    expect(calls.at(-1)?.script).not.toContain(secret);
    expect(await readWindowsSecret(service, "pair-1:ecdh-private-key", fakeDpapi, env)).toBe(secret);
    expect(await readdir(join(directory, "Agentic Wear", "secrets"))).toHaveLength(1);
  });

  it("refuses short secrets, missing items and files moved to another item", async () => {
    directory = await mkdtemp(join(tmpdir(), "aw-win-secret-"));
    const env = { LOCALAPPDATA: directory };
    await expect(setWindowsSecret(service, "a", "short", fakeDpapi, env)).rejects.toThrow("short secret");
    await expect(readWindowsSecret(service, "missing", fakeDpapi, env)).rejects.toThrow("not stored");
    await setWindowsSecret(service, "pair-1:relay-credential", secret, fakeDpapi, env);
    const moved = JSON.parse(await readFile(windowsSecretFile(service, "pair-1:relay-credential", env), "utf8"));
    await writeFile(windowsSecretFile(service, "pair-2:relay-credential", env), JSON.stringify({ ...moved, account: "pair-2:relay-credential" }));
    await expect(readWindowsSecret(service, "pair-2:relay-credential", fakeDpapi, env)).rejects.toThrow("DPAPI");
  });

  it("deletes an item and reports a missing one", async () => {
    directory = await mkdtemp(join(tmpdir(), "aw-win-secret-"));
    const env = { LOCALAPPDATA: directory };
    await setWindowsSecret(service, "pair-1:pairing-authenticator-v2", secret, fakeDpapi, env);
    await deleteWindowsSecret(service, "pair-1:pairing-authenticator-v2", env);
    await expect(readWindowsSecret(service, "pair-1:pairing-authenticator-v2", fakeDpapi, env)).rejects.toThrow("not stored");
    await expect(deleteWindowsSecret(service, "pair-1:pairing-authenticator-v2", env)).rejects.toMatchObject({ code: "ENOENT" });
  });
});

describe("Windows Task Scheduler service", () => {
  const spec = {
    nodePath: "C:\\Program Files\\nodejs\\node.exe",
    cliPath: "C:\\Users\\tester\\Agentic Wear & Co\\bridge\\dist\\cli.js",
    repoRoot: "C:\\Users\\tester\\Agentic Wear & Co",
    userId: "PC\\tester",
    systemRoot: "C:\\Windows",
  };

  it("generates a per-user sign-in task that runs the bridge without a window and restarts it", () => {
    const xml = generateWindowsTaskXml(spec);
    expect(xml).toContain("<LogonType>InteractiveToken</LogonType>");
    expect(xml).toContain("<RunLevel>LeastPrivilege</RunLevel>");
    expect(xml.match(/<UserId>PC\\tester<\/UserId>/gu)).toHaveLength(2);
    expect(xml).toContain("<Command>C:\\Windows\\System32\\conhost.exe</Command>");
    expect(xml).toContain("<ExecutionTimeLimit>PT0S</ExecutionTimeLimit>");
    expect(xml).toContain("<RestartOnFailure>");
    expect(xml).toContain("<DisallowStartIfOnBatteries>false</DisallowStartIfOnBatteries>");
    expect(xml).toContain("Agentic Wear &amp; Co");
    const action = parseWindowsTaskXml(xml);
    expect(action.workingDirectory).toBe(spec.repoRoot);
    expect(parseWindowsTaskArguments(action.arguments)).toEqual({ nodePath: spec.nodePath, cliPath: spec.cliPath });
  });

  it("rejects paths that would make the command line ambiguous", () => {
    expect(() => windowsTaskArguments("C:\\node\".exe", spec.cliPath)).toThrow("quote");
  });

  it("names the signed-in user with their domain", () => {
    expect(windowsUserId({ USERNAME: "tester", USERDOMAIN: "PC" })).toBe("PC\\tester");
  });

  it("registers the task through stdin and verifies it case-insensitively", async () => {
    let registered = "";
    const run: PowerShellRunner = async (script, input) => {
      if (script.includes("Register-ScheduledTask")) {
        registered = Buffer.from(input, "base64").toString("utf8");
        return "";
      }
      const action = parseWindowsTaskXml(registered);
      return JSON.stringify({ installed: true, state: "Running", execute: action.execute, arguments: action.arguments,
        workingDirectory: action.workingDirectory?.toUpperCase() });
    };
    const env = { USERNAME: "tester", USERDOMAIN: "PC", SystemRoot: "C:\\Windows" };
    await installWindowsTask("C:\\Users\\tester\\aw", "C:\\Program Files\\nodejs\\node.exe", run, env);
    expect(registered).toContain("<WorkingDirectory>C:\\Users\\tester\\aw</WorkingDirectory>");
    const inspection = await inspectWindowsTask("c:\\users\\tester\\aw", run);
    expect(inspection).toMatchObject({ installed: true, running: true, matchesRepo: true, pid: null });
    expect(inspection.cliPath).toBe("C:\\Users\\tester\\aw\\bridge\\dist\\cli.js");
  });

  it("reports a missing task and a task from another checkout", async () => {
    expect(await inspectWindowsTask("C:\\aw", async () => "{\"installed\":false}"))
      .toMatchObject({ installed: false, running: false, matchesRepo: false });
    const other = await inspectWindowsTask("C:\\aw", async () => JSON.stringify({ installed: true, state: "Ready",
      arguments: "--headless \"C:\\node.exe\" \"D:\\old\\bridge\\dist\\cli.js\" start", workingDirectory: "D:\\old" }));
    expect(other).toMatchObject({ installed: true, running: false, matchesRepo: false, workingDirectory: "D:\\old" });
  });
});

describe("Codex lookup on Windows", () => {
  const lookup = (found: string[], files: string[], dirs: Record<string, string[]> = {}): WindowsCodexLookup => ({
    where: async () => found,
    exists: async (path) => files.includes(path),
    list: async (directory) => dirs[directory] ?? [],
  });

  it("accepts only an absolute codex.exe as the configured path", async () => {
    await expect(resolveWindowsCodexExecutable("C:\\tools\\codex.exe", lookup([], ["C:\\tools\\codex.exe"]))).resolves.toBe("C:\\tools\\codex.exe");
    await expect(resolveWindowsCodexExecutable("C:\\npm\\codex.cmd", lookup([], ["C:\\npm\\codex.cmd"]))).rejects.toThrow("codex.exe");
    await expect(resolveWindowsCodexExecutable("codex.exe", lookup([], []))).rejects.toThrow("absolute");
  });

  it("prefers a native codex.exe on PATH", async () => {
    await expect(resolveWindowsCodexExecutable(undefined, lookup(["C:\\npm\\codex.cmd", "C:\\bin\\codex.exe", ""], [])))
      .resolves.toBe("C:\\bin\\codex.exe");
  });

  it("follows the npm shim to the vendored native binary", async () => {
    const vendor = "C:\\Users\\tester\\AppData\\Roaming\\npm\\node_modules\\@openai\\codex\\vendor";
    const target = process.arch === "arm64" ? "aarch64-pc-windows-msvc" : "x86_64-pc-windows-msvc";
    const exe = `${vendor}\\${target}\\codex\\codex.exe`;
    await expect(resolveWindowsCodexExecutable(undefined, lookup(
      ["C:\\Users\\tester\\AppData\\Roaming\\npm\\codex", "C:\\Users\\tester\\AppData\\Roaming\\npm\\codex.cmd"],
      [exe], { [vendor]: [target, "x86_64-unknown-linux-musl"] },
    ))).resolves.toBe(exe);
  });

  it("explains how to fix a missing Codex", async () => {
    await expect(resolveWindowsCodexExecutable(undefined, lookup([], []))).rejects.toThrow("AGENTIC_WEAR_CODEX_PATH");
  });
});
