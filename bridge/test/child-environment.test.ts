import { expect, it } from "vitest";
import { childEnvironment } from "../src/child-environment.js";

it("passes only the settings requested for a local child", () => {
  const parent = { PATH: "/bin", CODEX_HOME: "/local", OPENAI_API_KEY: "fixture", AGENTIC_WEAR_BOOTSTRAP_SECRET: "fixture" };
  expect(childEnvironment([], parent)).toEqual({ PATH: "/bin" });
  expect(childEnvironment(["CODEX_HOME"], parent)).toEqual({ PATH: "/bin", CODEX_HOME: "/local" });
});
