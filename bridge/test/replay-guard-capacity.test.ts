import { mkdtemp, readdir, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { describe, expect, it } from "vitest";
import { ReplayGuard } from "../src/replay-guard.js";

// Kept apart from replay-guard.test.ts so Vitest runs this 10,000-file setup in parallel with the
// 600-claim persistence test instead of after it.
describe("ReplayGuard", () => {
  it("admits a new envelope when 10,000 live claims already exist", async () => {
    const root = await mkdtemp(join(tmpdir(), "agentic-wear-replay-capacity-"));
    try {
      const now = Date.now(), expiry = `${now + 24 * 60 * 60 * 1_000}\n`;
      for (let start = 0; start < 10_000; start += 100) {
        await Promise.all(Array.from({ length: 100 }, (_, offset) =>
          writeFile(join(root, (start + offset).toString(16).padStart(64, "0")), expiry)));
      }
      const guard = new ReplayGuard(root);
      expect(await guard.claim("new-valid-envelope", now, now)).toBe(true);
      expect(await guard.claim("new-valid-envelope", now, now)).toBe(false);
      expect(await readdir(root)).toHaveLength(10_001);
    } finally {
      await rm(root, { recursive: true, force: true });
    }
  }, 60_000);
});
