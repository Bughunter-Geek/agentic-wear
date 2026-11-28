import { execFile } from "node:child_process";
import { promisify } from "node:util";

export type TesterTrack = "private" | "public";
export class TesterFeedRejection extends Error {
  constructor(readonly reason: "public-distribution" | "wrong-tester-track") {
    super("Paired tester feeds require a tester-capable APK for the selected track");
  }
}
export function testerArtifactStamp(encoded: string, expectedTrack: TesterTrack): { testerCapable: true; track: TesterTrack } {
  if (Buffer.byteLength(encoded) > 2_048) throw new Error("Invalid update capability stamp");
  const stamp: unknown = JSON.parse(encoded);
  if (stamp && typeof stamp === "object" && "schemaVersion" in stamp && stamp.schemaVersion === 1 &&
      "testerCapable" in stamp && "track" in stamp) {
    if (stamp.testerCapable === false && stamp.track === "public") throw new TesterFeedRejection("public-distribution");
    if (stamp.testerCapable === true && (stamp.track === "private" || stamp.track === "public") && stamp.track !== expectedTrack)
      throw new TesterFeedRejection("wrong-tester-track");
  }
  if (!stamp || typeof stamp !== "object" || !("schemaVersion" in stamp) || stamp.schemaVersion !== 1 ||
      !("testerCapable" in stamp) || stamp.testerCapable !== true || !("track" in stamp) || stamp.track !== expectedTrack)
    throw new Error("Paired tester feeds require a tester-capable APK for the selected track");
  return { testerCapable: true, track: expectedTrack };
}
export async function readTesterArtifactStamp(apk: string, track: TesterTrack): Promise<{ testerCapable: true; track: TesterTrack }> {
  // Inspect the APK itself, not its filename, version label or caller's receipt.
  // No Keychain, relay, network, installation or publication is involved.
  const { stdout } = await promisify(execFile)("/usr/bin/unzip", ["-p", apk, "assets/agentic-wear-update.json"], { maxBuffer: 2_048 });
  return testerArtifactStamp(stdout, track);
}
