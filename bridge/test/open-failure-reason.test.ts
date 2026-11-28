import { spawn } from "node:child_process";
import { createHash, randomUUID } from "node:crypto";
import { mkdir, mkdtemp, readFile, rm, writeFile } from "node:fs/promises";
import { join, resolve } from "node:path";
import { expect, it, vi } from "vitest";
import { DesktopCloudReceiver } from "../src/desktop-cloud-receiver.js";
import { desktopCloudPairBinding } from "../src/desktop-cloud-protocol.js";

// End to end with the real native host bundle: the host decides WHY a Dot cannot be opened from the page state it holds, and the
// bridge turns that closed reason into the sentence the Watch shows. A Dot's open never depends on a draft or a call.

/** How the fake extension answers the host's request to bring the Dot back (worker.js recoverDot). */
async function dotHarness(
  recovery: string | ((frame: Record<string, unknown>) => void) = "refused",
  seed?: (threadId: string) => [string, Record<string, unknown>][],
  options: { clockScale?: number; clockOffset?: number } = {},
) {
  const cleanups: (() => Promise<void>)[] = [];
  const close = async () => {
    for (const fn of cleanups.splice(0).reverse()) await fn();
  };
  try {
    const home = await mkdtemp("/tmp/aw-open-reason-");
    cleanups.push(() => rm(home, { recursive: true, force: true }));
    const dir = join(home, ".agentic-wear");
    await mkdir(dir, { mode: 0o700 });
    const pairing = { pairId: "fixture", bridgePublicKey: "fixture", watchPublicKey: "fixture" };
    const namespace = "c".repeat(32), threadId = "dot:fixture", documentId = randomUUID(), url = "https://chatgpt.com/dots/home";
    const path = join(dir, "desktop-cloud.json");
    await writeFile(path, JSON.stringify({
      version: 1, enabled: true, capability: "a".repeat(64), pairBinding: desktopCloudPairBinding(pairing),
      targets: [{ hostId: "durable", threadId, title: "Fixture Dot", url, dotNamespace: namespace, sendEnabled: true }], reconcileMs: 2000,
    }), { mode: 0o600 });
    if (seed) {
      await writeFile(join(dir, "browser-send-receipts.json"),
        JSON.stringify({ pairBinding: desktopCloudPairBinding(pairing), entries: seed(threadId) }), { mode: 0o600 });
    }
    const receiver = new DesktopCloudReceiver(
      pairing, async () => {}, () => {}, path, () => {},
      { openTimeoutMs: 600, dotReconcileMs: 120, dotReconcilePollMs: 40 },
    );
    await receiver.start();
    cleanups.push(() => receiver.close());
    const manifest = JSON.parse(await readFile("../browser-receiver/extension/manifest.json", "utf8")) as { key: string };
    const id = createHash("sha256").update(Buffer.from(manifest.key, "base64")).digest("hex").slice(0, 32).split("").map(c => String.fromCharCode(97 + parseInt(c, 16))).join("");
    const base = Date.now();
    const scale = options.clockScale ?? 1;
    const offset = options.clockOffset ?? 0;
    const vNow = () => base + offset + Math.floor((Date.now() - base) * scale);
    const spawnArgs = options.clockScale
      ? ["--import", resolve("test/helpers/fast-clock.mjs"), resolve("../browser-receiver/native-host.bundle.mjs"), `chrome-extension://${id}/`]
      : [resolve("../browser-receiver/native-host.bundle.mjs"), `chrome-extension://${id}/`];
    const spawnEnv = options.clockScale
      ? { ...process.env, HOME: home, AW_TEST_CLOCK_SCALE: String(scale), AW_TEST_CLOCK_BASE: String(base), AW_TEST_CLOCK_OFFSET: String(offset) }
      : { ...process.env, HOME: home };
    const child = spawn(process.execPath, spawnArgs, { env: spawnEnv });
    cleanups.push(async () => {
      if (child.exitCode === null && child.signalCode === null) {
        child.kill();
        await new Promise<void>(done => child.once("exit", () => done()));
      }
    });
    const sent: Record<string, unknown>[] = [];
    let bytes = Buffer.alloc(0);
    child.stdout.on("data", (chunk: Buffer) => {
      bytes = Buffer.concat([bytes, chunk]);
      while (bytes.length >= 4) {
        const length = bytes.readUInt32LE(0);
        if (bytes.length < length + 4) return;
        const frame = JSON.parse(bytes.subarray(4, length + 4).toString()) as Record<string, unknown>;
        bytes = bytes.subarray(length + 4);
        sent.push(frame);
        if (frame.kind === "recover-dot") {
          if (typeof recovery === "function") recovery(frame);
          else write({ kind: "dot-recover-result", requestId: frame.requestId, action: recovery });
        }
      }
    });
    function write(value: unknown) {
      const body = Buffer.from(JSON.stringify(value)), length = Buffer.alloc(4);
      length.writeUInt32LE(body.length);
      child.stdin.write(Buffer.concat([length, body]));
    }
    const observe = (fields: Record<string, unknown> = {}) => write({
      version: 1, kind: "observation", url, documentId, observedAt: Date.now(), extractionMs: 1,
      identity: namespace, visibility: "hidden", blocked: false, inputReady: true, nativeVoice: true,
      turns: [{ id: "fixture-message", role: "user", reply: "Fixture", completed: true, evidence: "response-actions-without-stop" }], ...fields,
    });
    /** Keeps asking until the host answers (it connects after start) and the refusal carries the expected wording. */
    const refusedWith = (text: string) => vi.waitFor(async () => { await expect(receiver.ensureOpen(threadId)).rejects.toThrow(text); }, { timeout: 15_000, interval: 50 });
    return { receiver, observe, threadId, sent, refusedWith, write, url, vNow, receiptPath: join(dir, "browser-send-receipts.json"), close };
  } catch (error) {
    await close();
    throw error;
  }
}

it.concurrent("a Dot the receiver has no page for is reported as not connected", async () => {
  const h = await dotHarness();
  try {
    await h.refusedWith("The Dot is not connected. Open it in Chrome and make sure Chrome is online, then retry.");
    expect(h.sent.some(frame => frame.kind === "open-cloud-chat")).toBe(false); // there was no page to ask to open the chat
    // The extension was asked to bring the Dot back first, and the refusal stands only because it could not.
    expect(h.sent.find(frame => frame.kind === "recover-dot")).toMatchObject({ version: 1, url: h.url, reason: "no-page" });
  } finally { await h.close(); }
}, 40_000);

it.concurrent("a Dot page that is signed out, offline or not showing the Dot is reported as not ready", async () => {
  const h = await dotHarness();
  try {
    h.observe({ blocked: true, inputReady: false, nativeVoice: false, turns: [] });
    await h.refusedWith("Your Dot is not showing in Chrome. You may have disconnected it, or Chrome is signed out or offline");
  } finally { await h.close(); }
}, 40_000);

// "Silent" (a page quiet for a minute) is covered branch by branch in open-refusal.test.ts: the host drops observations older than
// ten seconds, so a real page can only get there by waiting a full minute.

it.concurrent("a Dot that is connected and healthy is still opened, never refused", async () => {
  const h = await dotHarness();
  try {
    h.observe();
    await vi.waitFor(() => expect(h.receiver.nativeVoiceAvailable(h.threadId)).toBe(true), { timeout: 15_000 }); // the host is connected and its page known
    let settled = false;
    const opening = h.receiver.ensureOpen(h.threadId);
    void opening.then(() => { settled = true; }, () => { settled = true; });
    await vi.waitFor(() => expect(h.sent.some(frame => frame.kind === "observe" && frame.latest === true)).toBe(true), { timeout: 5_000 });
    expect(settled).toBe(false); // the host asked the page to refresh instead of refusing
    h.observe(); // the page answers with fresh history
    await expect(opening).resolves.toBeUndefined();
  } finally { await h.close(); }
}, 40_000);

it.concurrent("a Dot with no page is brought back in Chrome and opens once it reports", async () => {
  const h = await dotHarness("created");
  try {
    // Keep asking until the host has connected; the open then waits for the reopened page instead of failing.
    const { attempt: opening } = await vi.waitFor(async () => {
      const attempt = h.receiver.ensureOpen(h.threadId); attempt.catch(() => {});
      await vi.waitFor(() => expect(h.sent.some(frame => frame.kind === "recover-dot")).toBe(true), { timeout: 400, interval: 20 });
      return { attempt }; // wrapped: waitFor would otherwise wait for the open itself
    }, { timeout: 15_000, interval: 50 });
    expect(h.sent.filter(frame => frame.kind === "recover-dot").at(-1)).toMatchObject({ url: h.url, reason: "no-page" });
    h.observe(); // the reopened Dot reports
    await expect(opening).resolves.toBeUndefined();
  } finally { await h.close(); }
}, 40_000);

it.concurrent("a Dot page that cannot show the Dot is reloaded rather than refused", async () => {
  const h = await dotHarness("reloaded");
  try {
    h.observe({ blocked: true, inputReady: false, nativeVoice: false, turns: [] });
    await vi.waitFor(() => expect(["receiver-disconnected", "page-unobserved"]).not.toContain(h.receiver.nativeVoiceReadiness(h.threadId)), { timeout: 15_000 });
    const { attempt: opening } = await vi.waitFor(async () => {
      const attempt = h.receiver.ensureOpen(h.threadId); attempt.catch(() => {});
      await vi.waitFor(() => expect(h.sent.some(frame => frame.kind === "recover-dot")).toBe(true), { timeout: 400, interval: 20 });
      return { attempt }; // wrapped: waitFor would otherwise wait for the open itself
    }, { timeout: 15_000, interval: 50 });
    expect(h.sent.find(frame => frame.kind === "recover-dot")).toMatchObject({ reason: "blocked" });
    h.observe(); // the reloaded page shows the Dot again
    await expect(opening).resolves.toBeUndefined();
  } finally { await h.close(); }
}, 40_000);

it.concurrent("a quiet Dot page that answers when asked is opened on that answer", async () => {
  let h!: Awaited<ReturnType<typeof dotHarness>>;
  h = await dotHarness(frame => { h.observe(); h.write({ kind: "dot-recover-result", requestId: frame.requestId, action: "observed" }); });
  try {
    const { attempt: opening } = await vi.waitFor(async () => {
      const attempt = h.receiver.ensureOpen(h.threadId); attempt.catch(() => {});
      await vi.waitFor(() => expect(h.sent.some(frame => frame.kind === "observe" && frame.latest === true)).toBe(true), { timeout: 400, interval: 20 });
      return { attempt }; // wrapped: waitFor would otherwise wait for the open itself
    }, { timeout: 15_000, interval: 50 });
    h.observe();
    await expect(opening).resolves.toBeUndefined();
  } finally { await h.close(); }
}, 40_000);

it.concurrent("a Dot brought back that never reports is explained by the bridge, not blamed on Codex", async () => {
  const h = await dotHarness("reloaded");
  try {
    const { attempt: opening } = await vi.waitFor(async () => {
      const attempt = h.receiver.ensureOpen(h.threadId); attempt.catch(() => {});
      await vi.waitFor(() => expect(h.sent.some(frame => frame.kind === "recover-dot")).toBe(true), { timeout: 400, interval: 20 });
      return { attempt }; // wrapped: waitFor would otherwise wait for the open itself
    }, { timeout: 15_000, interval: 50 });
    await expect(opening).rejects.toThrow("The Dot did not report back from Chrome within 14 seconds.");
  } finally { await h.close(); }
}, 40_000);

it.concurrent("a Dot that could not be opened shows as failed in the chat list at once, until its page reports again", async () => {
  const h = await dotHarness();
  try {
    const dot = () => h.receiver.sessions().find(session => session.id === h.threadId);
    await h.refusedWith("The Dot is not connected.");
    expect(dot()).toMatchObject({ status: "error", openFailed: true });
    h.observe(); // the Dot's page is back with fresh history
    await vi.waitFor(() => expect(dot()?.openFailed).toBeUndefined(), { timeout: 10_000 });
    expect(dot()?.status).not.toBe("error");
  } finally { await h.close(); }
}, 40_000);

it.concurrent("an unconfirmed Dot message is confirmed once it shows up in the chat, and only when that is unambiguous", async () => {
  const h = await dotHarness();
  try {
    const turn = (id: string, reply: string) => ({ id, role: "user", reply, completed: true, evidence: "response-actions-without-stop" });
    const unconfirmed = async (requestId: string, text: string) => {
      const sending = h.receiver.submitText(h.threadId, requestId, text); sending.catch(() => {});
      await vi.waitFor(() => expect(h.sent.some(frame => frame.kind === "send" && frame.requestId === requestId)).toBe(true));
      // Send was clicked, then the page changed before the post could be verified.
      h.write({
        kind: "send-result", result: {
          requestId, threadId: h.threadId, outcome: "uncertain",
          message: "Send was clicked but the posted message could not be verified. Check the chat before retrying.",
        },
      });
      await expect(sending).rejects.toThrow(/uncertain/);
    };
    const check = (requestId: string, text: string) => h.receiver.submitText(h.threadId, requestId, text, true).then(r => r.outcome, () => "uncertain");
    // An older message with the same text is already in the chat when the send begins: it proves nothing.
    h.observe({ turns: [turn("u0", "Does this work?"), turn("u1", "Earlier")] });
    await vi.waitFor(() => expect(h.receiver.nativeVoiceAvailable(h.threadId)).toBe(true), { timeout: 15_000 });
    await unconfirmed("watch-1", "Does this work?");
    h.observe({ turns: [turn("u0", "Does this work?"), turn("u1", "Earlier")] });
    await new Promise(done => setTimeout(done, 80));
    expect(await check("watch-1", "Does this work?")).toBe("uncertain");
    h.observe({ turns: [turn("u0", "Does this work?"), turn("u1", "Earlier"), turn("u2", "Does this work?")] });
    await vi.waitFor(async () => expect(await check("watch-1", "Does this work?")).toBe("accepted"), { timeout: 5_000 });
    // Two new messages with the same text cannot tell which one was the watch's: it stays unconfirmed.
    await unconfirmed("watch-2", "Twice");
    h.observe({ turns: [turn("u2", "Does this work?"), turn("u3", "Twice"), turn("u4", "Twice")] });
    await vi.waitFor(() => expect(h.receiver.snapshot(h.threadId).messages.some(m => m.id === "browser:u4")).toBe(true), { timeout: 5_000 });
    expect(await check("watch-2", "Twice")).toBe("uncertain");
    // Older history that loads later (above the messages the chat had when the send began) never counts either.
    await unconfirmed("watch-3", "From long ago");
    h.observe({ turns: [turn("u-1", "From long ago"), turn("u2", "Does this work?"), turn("u3", "Twice"), turn("u4", "Twice")] });
    await vi.waitFor(() => expect(h.receiver.snapshot(h.threadId).messages.some(m => m.id === "browser:u-1")).toBe(true), { timeout: 5_000 });
    expect(await check("watch-3", "From long ago")).toBe("uncertain");
  } finally { await h.close(); }
}, 60_000);

it.concurrent("an unconfirmed Dot message that is not in the chat once the Dot is back becomes not sent", async () => {
  const text = "Lost on the way";
  const hash = (threadId: string) => createHash("sha256").update(JSON.stringify([threadId, text])).digest("hex");
  const turn = (id: string, reply: string) => ({ id, role: "user", reply, completed: true, evidence: "response-actions-without-stop" });

  // First check records absentSince and remains uncertain; a message absent just under 20 s stays uncertain, then becomes not sent once 20 s pass.
  const h1 = await dotHarness("refused", threadId => [["watch-gone", {
    hash: hash(threadId), baseline: ["u1"], issuedAt: Date.now() - 90_000,
    result: { requestId: "watch-gone", threadId, outcome: "uncertain", message: "Send was clicked but the posted message could not be verified." },
  }]]);
  try {
    h1.observe({ turns: [turn("u1", "Earlier")] });
    await vi.waitFor(() => expect(h1.receiver.nativeVoiceAvailable(h1.threadId)).toBe(true), { timeout: 15_000 });
    const check1 = () => h1.receiver.submitText(h1.threadId, "watch-gone", text, true).then(r => r.outcome, (e: Error) => e.constructor.name);
    expect(await check1()).toBe("BrowserSendUncertainError");
    await vi.waitFor(async () => {
      const saved = JSON.parse(await readFile(h1.receiptPath, "utf8")) as { entries: [string, { absentSince?: number }][] };
      expect(typeof new Map(saved.entries).get("watch-gone")?.absentSince).toBe("number");
    }, { timeout: 5_000 });
  } finally { await h1.close(); }

  const h2 = await dotHarness("refused", threadId => [["watch-gone", {
    hash: hash(threadId), baseline: ["u1"], issuedAt: Date.now() - 90_000, absentSince: Date.now() - 19_500,
    result: { requestId: "watch-gone", threadId, outcome: "uncertain", message: "Send was clicked but the posted message could not be verified." },
  }]]);
  try {
    h2.observe({ turns: [turn("u1", "Earlier")] });
    await vi.waitFor(() => expect(h2.receiver.nativeVoiceAvailable(h2.threadId)).toBe(true), { timeout: 15_000 });
    const check2 = () => h2.receiver.submitText(h2.threadId, "watch-gone", text, true).then(r => r.outcome, (e: Error) => e.constructor.name);
    expect(await check2()).toBe("BrowserSendUncertainError");
    await new Promise(done => setTimeout(done, 600));
    h2.observe({ turns: [turn("u1", "Earlier"), turn("u2", "Something else")] });
    await vi.waitFor(async () => expect(await check2()).toBe("BrowserSendNotSentError"), { timeout: 5_000 });
  } finally { await h2.close(); }
}, 60_000);

it.concurrent.each([
  ["vpn-off", "Your VPN extension is off in Chrome, so ChatGPT will not show your Dot."],
  ["vpn-blocked", "Your VPN extension is on, but ChatGPT will not show your Dot from that location."],
])("a Dot sent away while Chrome's VPN extension is %s says so", async (action, text) => {
  const h = await dotHarness(action);
  try {
    await h.refusedWith(text);
  } finally { await h.close(); }
}, 40_000);

it.concurrent("a Dot that ChatGPT sends away again is reported at once, not after waiting for it", async () => {
  const h = await dotHarness("redirected");
  try {
    const started = Date.now();
    await h.refusedWith("Your Dot is not showing in Chrome");
    expect(Date.now() - started).toBeLessThan(8_000);
  } finally { await h.close(); }
}, 40_000);

it.concurrent("brings a Dot that is not reachable back by itself, without the Watch asking, and leaves a reporting one alone", async () => {
  const h = await dotHarness("refused", undefined, { clockScale: 50, clockOffset: -30_000 });
  try {
    const keeps = () => h.sent.filter(frame => frame.kind === "recover-dot" && String(frame.requestId).startsWith("keep-"));
    await vi.waitFor(() => expect(keeps().length).toBe(1), { timeout: 5_000, interval: 25 });
    expect(keeps()[0]).toMatchObject({ version: 1, url: h.url, reason: "no-page" });
    expect(h.sent.some(frame => frame.kind === "open-cloud-chat")).toBe(false);
    // While it keeps failing, it backs off instead of asking every few seconds (260 ms = 13 s virtual).
    await new Promise(done => setTimeout(done, 260));
    expect(keeps().length).toBe(1);
  } finally { await h.close(); }
}, 60_000);

it.concurrent("does not ask to bring back a Dot whose page reports", async () => {
  const h = await dotHarness("refused", undefined, { clockScale: 50, clockOffset: -30_000 });
  try {
    const timer = setInterval(() => h.observe({ observedAt: h.vNow() }), 40);
    try {
      h.observe({ observedAt: h.vNow() });
      await new Promise(done => setTimeout(done, 500)); // 500 ms = 25 s virtual (> 22 s)
      expect(h.sent.some(frame => frame.kind === "recover-dot")).toBe(false);
    } finally { clearInterval(timer); }
  } finally { await h.close(); }
}, 60_000);

it.concurrent("a send to a Dot that stopped reporting first brings it back, and says why it cannot be reached instead of asking for the chat", async () => {
  const h = await dotHarness("vpn-off");
  try {
    await h.refusedWith("Your VPN extension is off in Chrome"); // the host is connected
    const sent = h.receiver.submitText(h.threadId, "watch-send", "Hello", false);
    await expect(sent).rejects.toThrow("Your VPN extension is off in Chrome, so ChatGPT will not show your Dot.");
    await expect(h.receiver.submitText(h.threadId, "watch-send-2", "Hello", false)).rejects.toThrow("Your Watch draft is kept.");
    expect(h.sent.some(frame => frame.kind === "send-text" || frame.kind === "cloud-send")).toBe(false);
  } finally { await h.close(); }
}, 40_000);

it("retains the 8-second default dotReconcileMs ceiling on DesktopCloudReceiver", async () => {
  const home = await mkdtemp("/tmp/aw-dot-default-reconcile-");
  try {
    const dir = join(home, ".agentic-wear");
    await mkdir(dir, { mode: 0o700 });
    const pairing = { pairId: "fixture", bridgePublicKey: "fixture", watchPublicKey: "fixture" };
    const path = join(dir, "desktop-cloud.json");
    await writeFile(path, JSON.stringify({
      version: 1, enabled: true, capability: "a".repeat(64), pairBinding: desktopCloudPairBinding(pairing),
      targets: [{ hostId: "durable", threadId: "dot:fixture", title: "Fixture", url: "https://chatgpt.com/dots/home", dotNamespace: "c".repeat(32), sendEnabled: true }],
      reconcileMs: 2000,
    }), { mode: 0o600 });
    const receiver = new DesktopCloudReceiver(pairing, async () => {}, () => {}, path, () => {});
    expect((receiver as unknown as { timing?: unknown }).timing).toBeUndefined();
    vi.useFakeTimers();
    try {
      const internal = receiver as unknown as {
        active: object | null;
        closed: boolean;
        waitForSnapshot: (threadId: string, since: number, deadline: number, picker: boolean) => Promise<void>;
        submitText: (threadId: string, requestId: string, text: string, checkOnly?: boolean) => Promise<{ outcome: string }>;
        reconcileDotUncertainSend: (threadId: string, requestId: string, text: string, commandExpiresAt: number) => Promise<unknown>;
      };
      internal.active = {};
      internal.closed = false;
      const waits: number[] = [];
      internal.waitForSnapshot = (_t, since, deadline) => {
        waits.push(deadline - since);
        return new Promise(resolve => setTimeout(resolve, deadline - since));
      };
      internal.submitText = async () => ({ outcome: "uncertain" });
      const running = internal.reconcileDotUncertainSend("dot:fixture", "req-1", "Hello", Date.now() + 20_000);
      await vi.advanceTimersByTimeAsync(7_999);
      let done = false;
      void running.then(() => { done = true; });
      await Promise.resolve();
      expect(done).toBe(false);
      await vi.advanceTimersByTimeAsync(1);
      expect(await running).toBeNull();
      expect(waits).toEqual([2_500, 2_500, 2_500, 500]);
    } finally {
      vi.useRealTimers();
      await receiver.close();
    }
  } finally {
    await rm(home, { recursive: true, force: true });
  }
});
