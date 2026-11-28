import { describe, it, expect } from "vitest";
import { testerArtifactStamp } from "../src/tester-update-artifact.js";

describe("personal tester publication boundary", () => {
  const stamp = (testerCapable: unknown, track: unknown) => JSON.stringify({ schemaVersion: 1, testerCapable, track });
  it("accepts separate tester-capable copies of private and public release tracks", () => {
    expect(testerArtifactStamp(stamp(true, "private"), "private")).toEqual({ testerCapable: true, track: "private" });
    expect(testerArtifactStamp(stamp(true, "public"), "public")).toEqual({ testerCapable: true, track: "public" });
  });
  it("rejects the switchless general-public artifact in BOTH paired tester tracks", () => {
    for (const track of ["private", "public"] as const)
      expect(() => testerArtifactStamp(stamp(false, "public"), track)).toThrow("tester-capable");
  });
  it("rejects missing, string-valued, wrong-track and oversized capability claims", () => {
    for (const encoded of ["{}", stamp("true", "private"), stamp(true, "public"), " ".repeat(2_049)])
      expect(() => testerArtifactStamp(encoded, "private")).toThrow();
  });
});
