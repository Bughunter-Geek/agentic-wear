import { spawn } from "node:child_process";
import { createHash, randomUUID } from "node:crypto";
import { chmod, mkdir, mkdtemp, readFile, rm, writeFile } from "node:fs/promises";
import { join, resolve } from "node:path";
import { build } from "esbuild";
import { expect, it, vi } from "vitest";
import { DesktopCloudReceiver } from "../src/desktop-cloud-receiver.js";
import { desktopCloudPairBinding } from "../src/desktop-cloud-protocol.js";

it("real native-host source forwards exact feedback and HTTP proof over the authenticated socket without replaying", async () => {
  const home = await mkdtemp("/tmp/aw-feedback-host-"), dir = join(home, ".agentic-wear");
  await mkdir(dir, { mode: 0o700 }); await chmod(home, 0o700);
  const pair = { pairId: "fixture", bridgePublicKey: "bridge", watchPublicKey: "watch" };
  const threadId = randomUUID(), turnId = randomUUID(), itemId = `browser:${turnId}`;
  const config = { version: 1, enabled: true, capability: "b".repeat(64), pairBinding: desktopCloudPairBinding(pair),
    targets: [{ hostId: "durable", threadId, title: "Fixture", sendEnabled: true }], reconcileMs: 2000 };
  const path = join(dir, "desktop-cloud.json"); await writeFile(path, JSON.stringify(config), { mode: 0o600 });
  // Source-only test bundle: no canonical dist, installed shim or runtime process
  // is replaced. The fixture's home is isolated from the real pairing/config.
  const compiled = await build({ entryPoints: [resolve("../browser-receiver/native-host.mjs")], bundle: true, format: "esm", platform: "node", target: "node22", write: false,
    plugins: [{ name: "test-current-typescript", setup(build) {
      build.onResolve({ filter: /bridge\/dist\/.*\.js$/ }, args => ({ path: resolve(args.resolveDir, args.path.replace("/dist/", "/src/").replace(/\.js$/, ".ts")) }));
    } }] });
  const bundle = join(home, "native-host.mjs");
  // Only the manifest lookup moves with the test bundle; production logic is
  // bundled from the canonical source unchanged.
  await writeFile(bundle, compiled.outputFiles[0]!.text.replace("new URL(\"./extension/manifest.json\", import.meta.url)", JSON.stringify(resolve("../browser-receiver/extension/manifest.json"))));
  const manifest = JSON.parse(await readFile("../browser-receiver/extension/manifest.json", "utf8")) as { key: string };
  const extensionId = createHash("sha256").update(Buffer.from(manifest.key, "base64")).digest("hex").slice(0, 32).split("").map(c => String.fromCharCode(97 + parseInt(c, 16))).join("");
  const receiver = new DesktopCloudReceiver(pair, vi.fn(), vi.fn(), path, vi.fn()); await receiver.start();
  const child = spawn(process.execPath, [bundle, `chrome-extension://${extensionId}/`], { env: { ...process.env, HOME: home } });
  const commands: Record<string, unknown>[] = [], errors: string[] = [];
  let bytes = Buffer.alloc(0), acknowledge = true;
  const write = (value: unknown) => { const body = Buffer.from(JSON.stringify(value)), header = Buffer.alloc(4); header.writeUInt32LE(body.length); child.stdin.write(Buffer.concat([header, body])); };
  child.stderr.on("data", value => errors.push(String(value)));
  child.stdout.on("data", (value: Buffer) => {
    bytes = Buffer.concat([bytes, value]);
    while (bytes.length >= 4) {
      const size = bytes.readUInt32LE(0); if (bytes.length < size + 4) return;
      const command = JSON.parse(bytes.subarray(4, size + 4).toString()) as Record<string, unknown>; bytes = bytes.subarray(size + 4);
      if (command.kind !== "feedback") continue;
      commands.push(command);
      const { requestId, threadId, turnId, itemId, rating } = command;
      if (acknowledge) write({ kind: "feedback-result", result: { requestId, threadId, turnId, itemId, rating, outcome: "accepted", message: "Provider accepted", upstream: { kind: "codex-turn-rating", httpStatus: 204 } } });
      else write({ kind: "feedback-result", result: { requestId, threadId, turnId, itemId, rating, outcome: "accepted", message: "Optimistic selection only" } });
    }
  });
  try {
    const url = `https://chatgpt.com/local/${threadId}`, documentId = randomUUID();
    write({ version: 1, kind: "observation", url, identity: url, documentId, observedAt: Date.now(), extractionMs: 1, visibility: "hidden", blocked: false, inputReady: false,
      turns: [{ id: turnId, prompts: [], reply: "Exact response", completed: true, evidence: "response-actions-without-stop" }] });
    await vi.waitFor(() => { expect(child.exitCode, errors.join("")).toBeNull(); expect(receiver.snapshot(threadId).messages, errors.join(" ")).toHaveLength(1); }, { timeout: 5000, interval: 25 });
    await receiver.submitFeedback(threadId, "accepted", turnId, itemId, "liked");
    expect(commands).toHaveLength(1);
    expect(commands[0]).toMatchObject({ threadId, turnId, itemId, browserItemId: itemId, url, documentId,
      responseHash: createHash("sha256").update("Exact response").digest("hex") });
    // Same identity reaches the helper again but returns its old receipt without
    // asking the browser to perform the action again.
    await receiver.submitFeedback(threadId, "accepted", turnId, itemId, "liked");
    expect(commands).toHaveLength(1);
    acknowledge = false;
    const pending = receiver.submitFeedback(threadId, "unconfirmed", turnId, itemId, "disliked");
    const rejected = expect(pending).rejects.toThrow("disconnected");
    await vi.waitFor(async () => expect(await readFile(join(dir, "desktop-cloud-host.log"), "utf8")).toContain("feedback-result"), { timeout: 3000 });
    child.kill(); await rejected;
    expect(commands).toHaveLength(2);
  } finally {
    if (child.exitCode === null && child.signalCode === null) { child.kill(); await new Promise<void>(resolve => child.once("exit", () => resolve())); }
    await receiver.close(); await rm(home, { recursive: true, force: true });
  }
}, 15_000);
