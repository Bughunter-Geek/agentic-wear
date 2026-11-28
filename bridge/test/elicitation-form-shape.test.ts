import { it, expect } from "vitest";
import { elicitationFormShape } from "../src/app-server-client.js";
it("keeps explicit choices but drops defaults, descriptions, metadata and tool arguments", () => {
  const shape = elicitationFormShape({ type: "object", required: ["decision"], properties: {
    decision: { type: "string", enum: ["once", "decline"], default: "private-default", description: "private-description" },
  }, _meta: { secret: "private-meta" }, toolArguments: "private-arguments" });
  expect(shape).toEqual({type:"object",required:["decision"],properties:{decision:{type:"string",enum:["once","decline"]}}});
  expect(JSON.stringify(shape)).not.toContain("private-");
});
