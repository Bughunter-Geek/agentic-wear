import { userInfo } from "node:os";
import { win32 } from "node:path";
import { childEnvironment } from "./child-environment.js";
import type { LaunchAgentInspection } from "./launchd.js";
import { createPowerShellRunner, type PowerShellRunner } from "./windows-powershell.js";

/**
 * Windows counterpart of the launchd agent: a per-user Task Scheduler task that starts the bridge
 * at sign-in and restarts it after a failure. `conhost.exe --headless` gives Node a console without
 * a window, so nothing flashes at sign-in. The task runs only for the user who installed it.
 */
export const windowsTaskName = "Agentic Wear Bridge";
const TASK_PATH = "\\";

export type WindowsTaskSpec = {
  nodePath: string;
  cliPath: string;
  repoRoot: string;
  userId: string;
  systemRoot: string;
};

export type WindowsTaskAction = { execute: string | null; arguments: string | null; workingDirectory: string | null };

export const runTaskPowerShell: PowerShellRunner = createPowerShellRunner("Windows Task Scheduler refused the bridge task");

export function windowsUserId(env: NodeJS.ProcessEnv = process.env): string {
  const user = env.USERNAME?.trim() || userInfo().username;
  const domain = env.USERDOMAIN?.trim();
  return domain ? `${domain}\\${user}` : user;
}

/** Windows paths cannot contain quotes; rejecting them keeps the quoted command line unambiguous. */
function quotedArgument(value: string): string {
  if (value.includes("\"")) throw new Error("A bridge path contains a quote character");
  return `"${value}"`;
}

function escapeXml(value: string): string {
  return value
    .replaceAll("&", "&amp;")
    .replaceAll("<", "&lt;")
    .replaceAll(">", "&gt;")
    .replaceAll("\"", "&quot;")
    .replaceAll("'", "&apos;");
}

function unescapeXml(value: string): string {
  return value
    .replaceAll("&lt;", "<")
    .replaceAll("&gt;", ">")
    .replaceAll("&quot;", "\"")
    .replaceAll("&apos;", "'")
    .replaceAll("&amp;", "&");
}

export function windowsTaskArguments(nodePath: string, cliPath: string): string {
  return `--headless ${quotedArgument(nodePath)} ${quotedArgument(cliPath)} start`;
}

export function generateWindowsTaskXml(spec: WindowsTaskSpec): string {
  const conhost = win32.join(spec.systemRoot, "System32", "conhost.exe");
  const user = escapeXml(spec.userId);
  return `<?xml version="1.0" encoding="UTF-16"?>
<Task version="1.2" xmlns="http://schemas.microsoft.com/windows/2004/02/mit/task">
  <RegistrationInfo>
    <Description>Agentic Wear bridge: connects this computer to your watch.</Description>
  </RegistrationInfo>
  <Triggers>
    <LogonTrigger>
      <Enabled>true</Enabled>
      <UserId>${user}</UserId>
    </LogonTrigger>
  </Triggers>
  <Principals>
    <Principal id="Author">
      <UserId>${user}</UserId>
      <LogonType>InteractiveToken</LogonType>
      <RunLevel>LeastPrivilege</RunLevel>
    </Principal>
  </Principals>
  <Settings>
    <MultipleInstancesPolicy>IgnoreNew</MultipleInstancesPolicy>
    <DisallowStartIfOnBatteries>false</DisallowStartIfOnBatteries>
    <StopIfGoingOnBatteries>false</StopIfGoingOnBatteries>
    <AllowHardTerminate>true</AllowHardTerminate>
    <StartWhenAvailable>true</StartWhenAvailable>
    <RunOnlyIfNetworkAvailable>false</RunOnlyIfNetworkAvailable>
    <IdleSettings>
      <StopOnIdleEnd>false</StopOnIdleEnd>
      <RestartOnIdle>false</RestartOnIdle>
    </IdleSettings>
    <AllowStartOnDemand>true</AllowStartOnDemand>
    <Enabled>true</Enabled>
    <Hidden>false</Hidden>
    <RunOnlyIfIdle>false</RunOnlyIfIdle>
    <WakeToRun>false</WakeToRun>
    <ExecutionTimeLimit>PT0S</ExecutionTimeLimit>
    <Priority>7</Priority>
    <RestartOnFailure>
      <Interval>PT1M</Interval>
      <Count>999</Count>
    </RestartOnFailure>
  </Settings>
  <Actions Context="Author">
    <Exec>
      <Command>${escapeXml(conhost)}</Command>
      <Arguments>${escapeXml(windowsTaskArguments(spec.nodePath, spec.cliPath))}</Arguments>
      <WorkingDirectory>${escapeXml(spec.repoRoot)}</WorkingDirectory>
    </Exec>
  </Actions>
</Task>
`;
}

export function parseWindowsTaskXml(xml: string): WindowsTaskAction {
  const field = (name: string): string | null => {
    const match = new RegExp(`<${name}>([^<]*)</${name}>`, "u").exec(xml);
    return match?.[1] === undefined ? null : unescapeXml(match[1].trim());
  };
  return { execute: field("Command"), arguments: field("Arguments"), workingDirectory: field("WorkingDirectory") };
}

/** Node and CLI paths from `--headless "node.exe" "cli.js" start`. */
export function parseWindowsTaskArguments(value: string | null): { nodePath: string | null; cliPath: string | null } {
  const quoted = [...(value ?? "").matchAll(/"([^"]*)"/gu)].map((match) => match[1] ?? "");
  return { nodePath: quoted[0] ?? null, cliPath: quoted[1] ?? null };
}

const samePath = (left: string | null, right: string): boolean =>
  left !== null && win32.resolve(left).toLowerCase() === win32.resolve(right).toLowerCase();

const taskSelector = `-TaskName '${windowsTaskName}' -TaskPath '${TASK_PATH}'`;

const installScript = [
  "$ErrorActionPreference = 'Stop'",
  "$xml = [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String([Console]::In.ReadToEnd().Trim()))",
  `Register-ScheduledTask -Xml $xml ${taskSelector} -Force | Out-Null`,
  `Start-ScheduledTask ${taskSelector}`,
].join("\n");

const uninstallScript = [
  "$ErrorActionPreference = 'Stop'",
  `$task = Get-ScheduledTask ${taskSelector} -ErrorAction SilentlyContinue`,
  "if ($task) {",
  `  Stop-ScheduledTask ${taskSelector} -ErrorAction SilentlyContinue`,
  `  Unregister-ScheduledTask ${taskSelector} -Confirm:$false`,
  "}",
].join("\n");

const inspectScript = [
  "$ErrorActionPreference = 'Stop'",
  `$task = Get-ScheduledTask ${taskSelector} -ErrorAction SilentlyContinue`,
  "if (-not $task) { [Console]::Out.Write('{\"installed\":false}'); exit 0 }",
  "$action = $task.Actions | Select-Object -First 1",
  "[Console]::Out.Write(([pscustomobject]@{ installed = $true; state = [string]$task.State; execute = $action.Execute;"
    + " arguments = $action.Arguments; workingDirectory = $action.WorkingDirectory } | ConvertTo-Json -Compress))",
].join("\n");

type TaskQuery = { installed: boolean; state?: string; execute?: string | null; arguments?: string | null; workingDirectory?: string | null };

export async function installWindowsTask(repoRoot: string, nodePath: string,
  run: PowerShellRunner = runTaskPowerShell, env: NodeJS.ProcessEnv = process.env): Promise<string> {
  const xml = generateWindowsTaskXml({
    nodePath,
    cliPath: win32.resolve(repoRoot, "bridge", "dist", "cli.js"),
    repoRoot: win32.resolve(repoRoot),
    userId: windowsUserId(env),
    systemRoot: env.SystemRoot?.trim() || env.windir?.trim() || "C:\\Windows",
  });
  await run(installScript, Buffer.from(xml, "utf8").toString("base64"), childEnvironment());
  return `Task Scheduler: ${windowsTaskName}`;
}

export async function uninstallWindowsTask(run: PowerShellRunner = runTaskPowerShell): Promise<void> {
  await run(uninstallScript, "", childEnvironment());
}

export async function inspectWindowsTask(expectedRepoRoot: string,
  run: PowerShellRunner = runTaskPowerShell): Promise<LaunchAgentInspection> {
  const location = `Task Scheduler: ${windowsTaskName}`;
  const query = JSON.parse(await run(inspectScript, "", childEnvironment())) as TaskQuery;
  if (!query.installed) {
    return { installed: false, running: false, plistPath: location, workingDirectory: null, cliPath: null,
      codexPath: null, matchesRepo: false, pid: null };
  }
  const workingDirectory = query.workingDirectory ?? null;
  const { cliPath } = parseWindowsTaskArguments(query.arguments ?? null);
  const matchesRepo = samePath(workingDirectory, expectedRepoRoot) &&
    samePath(cliPath, win32.resolve(expectedRepoRoot, "bridge", "dist", "cli.js"));
  return {
    installed: true,
    running: query.state === "Running",
    plistPath: location,
    workingDirectory,
    cliPath,
    // The task does not pin Codex: the bridge resolves it at start from the user's PATH or .env.local.
    codexPath: null,
    matchesRepo,
    pid: null,
  };
}
