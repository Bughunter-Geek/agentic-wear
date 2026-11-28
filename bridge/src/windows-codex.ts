import { execFile } from "node:child_process";
import { access, readdir } from "node:fs/promises";
import { win32 } from "node:path";
import { childEnvironment } from "./child-environment.js";

/**
 * Finds a Codex binary the bridge can start on Windows. Node refuses to spawn .cmd/.bat shims
 * without a shell, so the npm `codex.cmd` shim is followed to the native codex.exe it wraps.
 */
export type WindowsCodexLookup = {
  where: (name: string) => Promise<string[]>;
  exists: (path: string) => Promise<boolean>;
  list: (directory: string) => Promise<string[]>;
};

const defaultLookup: WindowsCodexLookup = {
  where: (name) => new Promise((resolve) => {
    const root = process.env.SystemRoot?.trim() || "C:\\Windows";
    execFile(win32.join(root, "System32", "where.exe"), [name], { env: childEnvironment(), encoding: "utf8", timeout: 10_000,
      maxBuffer: 64 * 1_024, windowsHide: true }, (error, stdout) => resolve(error ? [] : stdout.split(/\r?\n/u)));
  }),
  exists: (path) => access(path).then(() => true, () => false),
  list: (directory) => readdir(directory).catch(() => []),
};

const isExe = (path: string): boolean => path.toLowerCase().endsWith(".exe");
const isShim = (path: string): boolean => /\.(cmd|bat|ps1)$/iu.test(path) || !win32.extname(path);

/** npm installs `codex.cmd` next to node_modules\@openai\codex\vendor\<target>\codex\codex.exe. */
async function vendoredExecutable(shim: string, lookup: WindowsCodexLookup): Promise<string | null> {
  const vendor = win32.join(win32.dirname(shim), "node_modules", "@openai", "codex", "vendor");
  const targets = (await lookup.list(vendor)).filter((name) => name.endsWith("-windows-msvc")).sort();
  // Prefer the binary for this machine's architecture, then any other Windows target.
  const preferred = process.arch === "arm64" ? "aarch64-pc-windows-msvc" : "x86_64-pc-windows-msvc";
  for (const target of [preferred, ...targets.filter((name) => name !== preferred)]) {
    const candidate = win32.join(vendor, target, "codex", "codex.exe");
    if (await lookup.exists(candidate)) return candidate;
  }
  return null;
}

export async function resolveWindowsCodexExecutable(configured: string | undefined,
  lookup: WindowsCodexLookup = defaultLookup): Promise<string> {
  const explicit = configured?.trim();
  if (explicit) {
    if (!win32.isAbsolute(explicit) || !isExe(explicit)) {
      throw new Error("AGENTIC_WEAR_CODEX_PATH must be the absolute path of codex.exe on Windows");
    }
    if (!(await lookup.exists(explicit))) throw new Error("AGENTIC_WEAR_CODEX_PATH does not exist");
    return explicit;
  }
  const found = (await lookup.where("codex")).map((line) => line.trim()).filter((line) => win32.isAbsolute(line));
  const native = found.find(isExe);
  if (native) return native;
  for (const shim of found.filter(isShim)) {
    const vendored = await vendoredExecutable(shim, lookup);
    if (vendored) return vendored;
  }
  throw new Error("Codex was not found. Install it (npm install -g @openai/codex) or set AGENTIC_WEAR_CODEX_PATH to codex.exe in .env.local");
}
