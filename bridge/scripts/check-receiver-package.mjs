import { execFileSync } from "node:child_process";
import { readFileSync, readdirSync } from "node:fs";
import { createHash } from "node:crypto";
import { resolve } from "node:path";
import { fileURLToPath } from "node:url";

const root = fileURLToPath(new URL("../../", import.meta.url));
const extensionPath = "browser-receiver/extension/";

// Reader errors and diagnostics never include file contents or discovered IDs.
export function validateReceiverPackage(read) {
  function required(path) {
    let value;
    try { value = read(path); } catch { throw new Error(`Missing receiver file: ${path}`); }
    if (!value.trim()) throw new Error(`Empty receiver file: ${path}`);
    return value;
  }
  const manifest = JSON.parse(required("manifest.json"));
  if (!manifest.permissions?.includes("storage")) throw new Error("Receiver requires storage permission for explicit Dot selection");
  if (manifest.action?.default_popup !== "popup.html") throw new Error("Receiver must declare popup.html for explicit Dot selection");
  const manifestPatterns = [
    ...(manifest.content_scripts ?? []).flatMap(entry => entry.matches ?? []),
    ...(manifest.host_permissions ?? []),
    ...(manifest.optional_host_permissions ?? []),
  ];
  for (const pattern of manifestPatterns) {
    if (typeof pattern === "string" && /(?<![a-f0-9])[a-f0-9]{32}(?![a-f0-9])/i.test(pattern)) {
      throw new Error("Hardcoded identifier in receiver manifest");
    }
  }
  const popup = required("popup.html");
  if (!/<script\b[^>]*\bsrc=["']popup\.js["']/i.test(popup)) throw new Error("Receiver popup must load popup.js");
  const scripts = new Set(["popup.js", "content.js", "voice-controller.js", manifest.background?.service_worker]);
  for (const entry of manifest.content_scripts ?? []) for (const script of entry.js ?? []) scripts.add(script);
  for (const script of scripts) {
    if (typeof script !== "string" || !/^[\w./-]+\.js$/.test(script) || script.split("/").includes("..")) throw new Error("Invalid receiver script path");
    const source = required(script);
    // Dot namespaces are 32 hex characters. Receiver code must obtain them from
    // explicit per-user selection, never carry a literal default in a package.
    if (/(?<![a-f0-9])[a-f0-9]{32}(?![a-f0-9])/i.test(source)) throw new Error(`Hardcoded identifier in receiver script: ${script}`);
  }
}

export function validateReceiverSnapshot(extensionDir, manifestFile, expectedDigest) {
  if (!/^[a-f0-9]{64}$/.test(expectedDigest ?? "")) throw new Error("Pinned source manifest SHA-256 required");
  const bytes = readFileSync(manifestFile);
  if (createHash("sha256").update(bytes).digest("hex") !== expectedDigest) throw new Error("Source manifest digest mismatch");
  const fingerprints = JSON.parse(bytes);
  const expected = Object.keys(fingerprints).filter(path => path.startsWith(extensionPath));
  if (!expected.includes(extensionPath + "manifest.json")) throw new Error("Source manifest has no receiver snapshot");
  const actual = [];
  function visit(dir, prefix = "") {
    for (const entry of readdirSync(dir, { withFileTypes: true })) {
      const path = prefix + entry.name;
      if (entry.isSymbolicLink()) throw new Error("Receiver snapshot contains a symbolic link");
      if (entry.isDirectory()) visit(resolve(dir, entry.name), path + "/");
      else if (entry.isFile()) actual.push(path);
      else throw new Error("Receiver snapshot contains a non-regular file");
    }
  }
  visit(extensionDir);
  if (actual.length !== expected.length) throw new Error("Receiver snapshot file set mismatch");
  for (const path of actual) {
    const wanted = fingerprints[extensionPath + path];
    if (!/^[a-f0-9]{64}$/.test(wanted ?? "") || createHash("sha256").update(readFileSync(resolve(extensionDir, path))).digest("hex") !== wanted)
      throw new Error(`Receiver snapshot mismatch: ${path}`);
  }
}

export function checkReceiverPackage({ extensionDir = resolve(root, extensionPath), checkHead = true,
  sourceManifest = process.env.AGENTIC_WEAR_SOURCE_MANIFEST,
  sourceManifestSha256 = process.env.AGENTIC_WEAR_SOURCE_MANIFEST_SHA256 } = {}) {
  if (sourceManifest || sourceManifestSha256) {
    validateReceiverSnapshot(extensionDir, sourceManifest, sourceManifestSha256);
  } else if (checkHead) {
    validateReceiverPackage(path => execFileSync("git", ["show", `HEAD:${extensionPath}${path}`], { cwd: root, encoding: "utf8", stdio: ["ignore", "pipe", "ignore"] }));
  }
  validateReceiverPackage(path => readFileSync(resolve(extensionDir, path), "utf8"));
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  try {
    const args = process.argv.slice(2);
    const options = {}, flags = { "--extension-dir": "extensionDir", "--source-manifest": "sourceManifest", "--source-manifest-sha256": "sourceManifestSha256" };
    for (let i = 0; i < args.length; i += 2) {
      const key = flags[args[i]];
      if (!key || !args[i + 1] || options[key] !== undefined) throw new Error("Invalid receiver packaging guard arguments");
      options[key] = key === "sourceManifestSha256" ? args[i + 1] : resolve(args[i + 1]);
    }
    checkReceiverPackage(options);
    console.log("Receiver packaging guard passed for pinned source and candidate extension.");
  } catch (error) {
    // JSON parse errors may echo input; only emit our own predictable diagnostics.
    console.error(error instanceof SyntaxError ? "Invalid receiver manifest JSON" : error.message);
    process.exitCode = 1;
  }
}
