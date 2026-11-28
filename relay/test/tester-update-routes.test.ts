import { describe, it, expect } from "vitest";
import { testerUpdateRoute, testerUpdateStoragePrefix } from "../src/private-update.js";

describe("paired tester routes", () => {
  it("retains the existing private route and adds a separate paired public mirror", () => {
    expect(testerUpdateRoute("private-update")).toEqual({ track: "private", kind: "release" });
    expect(testerUpdateRoute("private-update/manifest")).toEqual({ track: "private", kind: "manifest" });
    expect(testerUpdateRoute("private-update/public")).toEqual({ track: "public", kind: "release" });
    expect(testerUpdateRoute("private-update/public/manifest")).toEqual({ track: "public", kind: "manifest" });
    expect(testerUpdateRoute("private-update/public/apk/" + "a".repeat(64))).toEqual({ track: "public", kind: "apk", digest: "a".repeat(64) });
    expect(testerUpdateStoragePrefix("private")).toBe("private-update");
    expect(testerUpdateStoragePrefix("public")).toBe("private-update:public");
  });
  it("rejects traversal, arbitrary channels, alternate spellings and partial hashes", () => {
    for (const action of ["private-update/public/../manifest", "private-update/stable/manifest", "private-update/%70ublic/manifest", "private-update/public/apk/aaa", "private-update/public/manifest/extra"])
      expect(testerUpdateRoute(action)).toBeNull();
    expect(() => testerUpdateStoragePrefix("other" as "public")).toThrow();
  });
});
