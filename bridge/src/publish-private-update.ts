import { readFile, stat } from "node:fs/promises";
import { createHash } from "node:crypto";
import { execFile } from "node:child_process";
import { promisify } from "node:util";
import { dirname, join, resolve } from "node:path";
import { homedir } from "node:os";
import { readConfig } from "./config.js";
import { resolveBridgeRelayUrl } from "./relay-client.js";
import { bridgeCredentialAccount, readKeychainSecret } from "./keychain.js";
import { z } from "zod";
import { readTesterArtifactStamp, TesterFeedRejection, type TesterTrack } from "./tester-update-artifact.js";
import { updateNotesHeader } from "./update-notes.js";
const expectedSigner = "bc70f367781d453b8dd22eb4daf5b735c291656a0d64137f974094aefdb6cda8";
async function main(): Promise<void> {
  const args = process.argv.slice(2);
  let track: TesterTrack = "private";
  const trackFlag = args.indexOf("--track");
  if (trackFlag >= 0) {
    const value = args[trackFlag + 1];
    if (value !== "private" && value !== "public") throw new Error("Invalid tester track");
    track = value; args.splice(trackFlag, 2);
  }
  if (args.length !== 1 && !(args.length === 2 && args[1] === "--dry-run")) throw new Error("Invalid arguments");
  if (args[0] === "--revoke" && args[1] === "--dry-run") {
    console.log(JSON.stringify({ private: true, track, revokePreview: true, revoked: false })); return;
  }
  // This gate precedes config, credentials, network and every upload/dry-run.
  if (args[0] !== "--revoke") await readTesterArtifactStamp(resolve(args[0]!), track);
  const config = await readConfig(); const relay = new URL(config.relayUrl);
  if (relay.protocol !== "https:" || relay.username || relay.password || relay.search || relay.hash) throw new Error("HTTPS relay required");
  const targetOrigin = resolveBridgeRelayUrl(config.relayUrl);
  const endpoint = `${targetOrigin.replace(/\/$/u, "")}/v1/pairs/${config.pairId}/private-update${track === "public" ? "/public" : ""}`;
  const headers: Record<string, string> = { "User-Agent": "OpenAI File Downloader, XaiImageApiFetch/1.0" }; let body: Buffer | undefined;
  if (args[0] !== "--revoke") {
    const path = resolve(args[0]!);
    // Keep in sync with relay MAX_PRIVATE_APK_BYTES (16 MiB).
    if ((await stat(path)).size > 16 * 1024 * 1024) throw new Error("APK exceeds private limit");
    body = await readFile(path); const digest = createHash("sha256").update(body).digest("hex");
    const release = z.object({ versionCode: z.number().int().positive(), versionName: z.string().max(40), sha256: z.string(), apkSize: z.number().int(), notes: z.unknown().optional() }).parse(JSON.parse(await readFile(join(dirname(path), "update.json"), "utf8")) as unknown);
    if (digest !== release.sha256 || body.byteLength !== release.apkSize) throw new Error("Manifest integrity mismatch");
    const tool = process.env.AGENTIC_WEAR_APKSIGNER ?? join(homedir(), "Library/Android/sdk/build-tools/37.0.0/apksigner");
    const { stdout } = await promisify(execFile)(tool, ["verify", "--print-certs", path], { maxBuffer: 16 * 1024 });
    const signers = [...stdout.matchAll(/certificate SHA-256 digest: ([a-f0-9]{64})/gu)].map(match => match[1]);
    if (signers.length !== 1 || signers[0] !== expectedSigner) throw new Error("Unexpected APK signer");
    Object.assign(headers, { "Content-Type": "application/vnd.android.package-archive", "X-Update-Version-Code": String(release.versionCode), "X-Update-Version-Name": release.versionName, "X-Update-Sha256": digest, "X-Update-Expires-At": String(Date.now() + 24 * 60 * 60 * 1000), "X-Update-Tester-Capable": "true", "X-Update-Track": track });
    const notes = updateNotesHeader(release.notes);
    if (notes) headers["X-Update-Notes"] = notes;
    if (args[1] === "--dry-run") { console.log(JSON.stringify({ validated: true, private: true, testerCapable: true, track, versionCode: release.versionCode, apkBytes: body.byteLength, signerMatches: true, sha256: digest, uploaded: false })); return; }
  }
  // Existing Keychain credential stays in memory; never print it or place it in a URL.
  headers.Authorization = `Bearer ${await readKeychainSecret(bridgeCredentialAccount(config.pairId))}`;
  const response = await fetch(endpoint, { method: args[0] === "--revoke" ? "DELETE" : "PUT", headers, body: body ? new Uint8Array(body).buffer : undefined, redirect: "error", signal: AbortSignal.timeout(60_000) });
  if (!response.ok) throw new Error(`HTTP ${response.status}`);
  console.log(JSON.stringify({ private: true, track, published: args[0] !== "--revoke", revoked: args[0] === "--revoke" }));
}
void main().catch((error: unknown) => {
  if (process.argv.includes("--dry-run") && error instanceof TesterFeedRejection) {
    console.error(JSON.stringify({ rejected: error.reason, uploaded: false }));
    process.exitCode = 1;
    return;
  }
  console.error("Tester update failed. Usage: APK_PATH [--track private|public] [--dry-run] or --revoke [--track private|public]. Check APK capability/track, signer, relay deployment and authorization. No credentials were printed."); process.exitCode = 1; });
