import { execFile } from "node:child_process";
import { win32 } from "node:path";

/** Runs one PowerShell script. `input` goes to stdin, so secrets and XML never reach a command line. */
export type PowerShellRunner = (script: string, input: string, env: NodeJS.ProcessEnv) => Promise<string>;

/** Windows PowerShell 5.1 ships with every supported Windows; an absolute path avoids PATH lookups. */
export function windowsPowerShellPath(env: NodeJS.ProcessEnv = process.env): string {
  const root = env.SystemRoot?.trim() || env.windir?.trim() || "C:\\Windows";
  return win32.join(root, "System32", "WindowsPowerShell", "v1.0", "powershell.exe");
}

export function powerShellArguments(script: string): string[] {
  return [
    "-NoLogo", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass",
    "-EncodedCommand", Buffer.from(script, "utf16le").toString("base64"),
  ];
}

export function createPowerShellRunner(failure: string): PowerShellRunner {
  return (script, input, env) => new Promise((resolve, reject) => {
    const child = execFile(windowsPowerShellPath(env), powerShellArguments(script), {
      env, encoding: "utf8", maxBuffer: 256 * 1_024, timeout: 30_000, windowsHide: true,
    }, (error, stdout) => {
      // PowerShell diagnostics can quote the input; never pass stderr on.
      if (error) reject(new Error(failure));
      else resolve(stdout);
    });
    child.stdin?.end(input);
  });
}
