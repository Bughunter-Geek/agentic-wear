import { describe, expect, it, vi } from "vitest";
import { execFile } from "node:child_process";
import { mkdtemp, writeFile, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
import { promisify } from "node:util";
import { BrowserCloudObservers } from "../src/browser-cloud-observer.js";
import { relayBootstrapAccount, relayBootstrapSecret } from "../src/keychain.js";
import { desktopCloudConfigSchema, autoCloudChatsEnabled, readDesktopCloudConfig } from "../src/desktop-cloud-protocol.js";

describe("pairing origin and receiver consent", () => {
  it("loads a project environment file only when explicitly selected", async () => {
    const dir = await mkdtemp(join(tmpdir(), "watch-env-"));
    try {
      const path = join(dir, ".env.local");
      await writeFile(path, "AGENTIC_WEAR_RELAY_URL=invalid-fixture-url\n");
      const cli = fileURLToPath(new URL("../src/cli.ts", import.meta.url));
      const args = ["--import", import.meta.resolve("tsx"), cli, "pair"];
      const env = { HOME: dir, PATH: process.env.PATH };
      const run = (extra: NodeJS.ProcessEnv) => promisify(execFile)(process.execPath, args, { cwd: dir, env: { ...env, ...extra } });
      await expect(run({})).rejects.toMatchObject({ stderr: expect.stringContaining("Pass --relay") });
      await expect(run({ AGENTIC_WEAR_ENV_FILE: path })).rejects.toMatchObject({ stderr: expect.stringContaining("Invalid URL") });
    } finally { await rm(dir, { recursive: true, force: true }); }
  });
  it("uses the configured credential only for its normalized origin", async () => {
    const env = { AGENTIC_WEAR_RELAY_URL: "https://relay.example:443/path", AGENTIC_WEAR_BOOTSTRAP_SECRET: "fixture" };
    const read = vi.fn(async () => "other scoped fixture");
    expect(await relayBootstrapSecret("https://RELAY.example", env, read)).toBe("fixture");
    expect(read).not.toHaveBeenCalled();
    expect(await relayBootstrapSecret("https://relay.example:444", env, read)).toBe("other scoped fixture");
    expect(read).toHaveBeenCalledWith(relayBootstrapAccount("https://relay.example:444"));
    await relayBootstrapSecret("https://different.example", { AGENTIC_WEAR_BOOTSTRAP_SECRET: "fixture" }, read);
    expect(read).toHaveBeenLastCalledWith("relay-bootstrap-v2:https://different.example");
  });
  it("limits a receive-only receiver to its configured targets", async () => {
    const config = { version: 1, enabled: true, capability: "a".repeat(64), pairBinding: "b".repeat(64),
      targets: [{ hostId: "durable", threadId: "known", title: "Known" }] };
    const scoped = { ...config, receiveOnly: true, autoCloudChats: false };
    expect(autoCloudChatsEnabled(desktopCloudConfigSchema.parse(scoped))).toBe(false);
    expect(desktopCloudConfigSchema.safeParse({ ...scoped, autoCloudChats: true }).success).toBe(false);
    expect(desktopCloudConfigSchema.safeParse({ ...scoped, targets: [{ ...config.targets[0], sendEnabled: true }] }).success).toBe(false);
    const dir = await mkdtemp(join(tmpdir(), "watch-receiver-"));
    try {
      const path = join(dir, "config.json");
      await writeFile(path, JSON.stringify(config), { mode: 0o600 });
      const oldSetup = await readDesktopCloudConfig(path);
      expect(oldSetup?.receiveOnly).toBe(true);
      const observers = new BrowserCloudObservers(oldSetup!.targets, autoCloudChatsEnabled(oldSetup), () => {}, () => {});
      const observation = { title: "Fixture", observedAt: Date.now() };
      expect(observers.resolve({ ...observation, url: "https://chatgpt.com/local/known" })).not.toBeNull();
      expect(observers.resolve({ ...observation, url: "https://chatgpt.com/local/12345678-1234-1234-1234-123456789abc" })).toBeNull();
      await writeFile(path, JSON.stringify({ ...config, autoCloudChats: true }));
      expect(autoCloudChatsEnabled(await readDesktopCloudConfig(path))).toBe(true);
    } finally { await rm(dir, { recursive: true, force: true }); }
  });
});
