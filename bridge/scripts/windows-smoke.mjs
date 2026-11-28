#!/usr/bin/env node
// Real-Windows smoke test for the bridge's Windows layer. Run from bridge/ after `npm run build`.
// It uses a throwaway task name and secret scope, and removes both afterwards. It never touches
// an installed "Agentic Wear Bridge" task or real bridge secrets.
import { mkdir, mkdtemp, readFile, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";

if (process.platform !== "win32") {
  console.error("windows-smoke.mjs runs only on Windows.");
  process.exit(2);
}

const dist = new URL("../dist/", import.meta.url);
const secrets = await import(new URL("windows-secret-store.js", dist));
const task = await import(new URL("windows-task.js", dist));
const { createPowerShellRunner } = await import(new URL("windows-powershell.js", dist));
const results = [];
const check = (name, ok, detail = "") => { results.push({ name, ok, detail }); console.log(`${ok ? "PASS" : "FAIL"} ${name}${detail ? ` · ${detail}` : ""}`); };

// 1. DPAPI round trip in an isolated LOCALAPPDATA.
const scratch = await mkdtemp(join(tmpdir(), "aw-windows-smoke-"));
try {
  const env = { ...process.env, LOCALAPPDATA: scratch };
  const service = "io.github.sirbughunter.agenticwear.smoke";
  const secret = `smoke-${"x".repeat(32)}-${Date.now()}`;
  await secrets.setWindowsSecret(service, "smoke:ecdh-private-key", secret, undefined, env);
  const file = secrets.windowsSecretFile(service, "smoke:ecdh-private-key", env);
  check("DPAPI file does not contain the secret", !(await readFile(file, "utf8")).includes(secret));
  check("DPAPI round trip", (await secrets.readWindowsSecret(service, "smoke:ecdh-private-key", undefined, env)) === secret);
  let wrongScope = false;
  try {
    await writeFile(secrets.windowsSecretFile(service, "smoke:other", env),
      (await readFile(file, "utf8")).replace("smoke:ecdh-private-key", "smoke:other"));
    await secrets.readWindowsSecret(service, "smoke:other", undefined, env);
  } catch { wrongScope = true; }
  check("DPAPI refuses a file moved to another item", wrongScope);
  await secrets.deleteWindowsSecret(service, "smoke:ecdh-private-key", env);
} catch (error) {
  check("DPAPI", false, error instanceof Error ? error.message : String(error));
}

// 2. Register, start, inspect and remove a task built by generateWindowsTaskXml.
const name = `Agentic Wear Smoke ${process.pid}`;
const run = createPowerShellRunner("Task Scheduler smoke step failed");
const selector = `-TaskName '${name}' -TaskPath '\\'`;
const repo = join(scratch, "repo");
const marker = join(scratch, "started.txt");
try {
  await mkdir(join(repo, "bridge", "dist"), { recursive: true });
  await writeFile(join(repo, "bridge", "dist", "cli.js"),
    `require("node:fs").writeFileSync(${JSON.stringify(marker)}, String(process.argv[2]) + " " + process.cwd()); setTimeout(() => {}, 120000);\n`);
  const xml = task.generateWindowsTaskXml({
    nodePath: process.execPath, cliPath: join(repo, "bridge", "dist", "cli.js"), repoRoot: repo,
    userId: task.windowsUserId(), systemRoot: process.env.SystemRoot ?? "C:\\Windows",
  });
  await run([
    "$ErrorActionPreference = 'Stop'",
    "$xml = [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String([Console]::In.ReadToEnd().Trim()))",
    `Register-ScheduledTask -Xml $xml ${selector} -Force | Out-Null`,
    `Start-ScheduledTask ${selector}`,
  ].join("\n"), Buffer.from(xml, "utf8").toString("base64"), process.env);
  check("Task Scheduler accepts the generated XML without elevation", true);
  let started = "";
  for (let attempt = 0; attempt < 30 && !started; attempt += 1) {
    await new Promise((resolve) => setTimeout(resolve, 1_000));
    started = await readFile(marker, "utf8").catch(() => "");
  }
  check("conhost --headless starts node with `start` in the repo directory",
    started.startsWith("start ") && started.toLowerCase().endsWith(repo.toLowerCase()), started);
  const state = (await run(`[Console]::Out.Write([string](Get-ScheduledTask ${selector}).State)`, "", process.env)).trim();
  check("task reports Running", state === "Running", state);
} catch (error) {
  check("Task Scheduler", false, error instanceof Error ? error.message : String(error));
} finally {
  await run([`Stop-ScheduledTask ${selector} -ErrorAction SilentlyContinue`,
    `Unregister-ScheduledTask ${selector} -Confirm:$false -ErrorAction SilentlyContinue`].join("\n"), "", process.env).catch(() => {});
  await rm(scratch, { recursive: true, force: true }).catch(() => {});
}

const failed = results.filter((result) => !result.ok);
console.log(`${results.length - failed.length}/${results.length} Windows smoke checks passed.`);
process.exit(failed.length ? 1 : 0);
