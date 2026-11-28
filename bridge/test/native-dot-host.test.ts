import { spawn } from "node:child_process";
import { createHash, randomUUID } from "node:crypto";
import { mkdir, mkdtemp, readFile, rm, writeFile } from "node:fs/promises";
import { join, resolve } from "node:path";
import { it, expect, vi } from "vitest";
import { DesktopCloudReceiver } from "../src/desktop-cloud-receiver.js";
import { desktopCloudPairBinding } from "../src/desktop-cloud-protocol.js";

it.concurrent.each(["https://chatgpt.com/dots/home", "https://chatgpt.com/dots/00000000-0000-4000-8000-000000000001~"+"2".repeat(32)])("the authenticated native host preserves scoped voice/text receipts at %s", async (url) => {
  const home = await mkdtemp("/tmp/aw-dot-native-host-");
  const dir = join(home, ".agentic-wear"); await mkdir(dir, { mode: 0o700 });
  const pairing = { pairId: "fixture", bridgePublicKey: "fixture", watchPublicKey: "fixture" };
  const namespace = "c".repeat(32), threadId = "dot:fixture", documentId = randomUUID();
  const path = join(dir, "desktop-cloud.json");
  await writeFile(path, JSON.stringify({ version: 1, enabled: true, capability: "a".repeat(64), pairBinding: desktopCloudPairBinding(pairing),
    targets: [{ hostId: "durable", threadId, title: "Fixture Dot", url, dotNamespace: namespace, sendEnabled: true }], reconcileMs: 2000 }), { mode: 0o600 });
  const events: string[] = [], commands: Record<string, unknown>[] = [], observations: Record<string, unknown>[] = [], sends: Record<string, unknown>[] = [];
  const receiver = new DesktopCloudReceiver(pairing, async () => {}, () => {}, path, () => {}, { dotReconcileMs: 120, dotReconcilePollMs: 40 });
  receiver.setVoiceHandlers(async event => { events.push(event.state); }, async () => {});
  await receiver.start();
  const manifest = JSON.parse(await readFile("../browser-receiver/extension/manifest.json", "utf8")) as { key: string };
  const id = createHash("sha256").update(Buffer.from(manifest.key, "base64")).digest("hex").slice(0,32).split("").map(c => String.fromCharCode(97+parseInt(c,16))).join("");
  const child = spawn(process.execPath, [resolve("../browser-receiver/native-host.bundle.mjs"), `chrome-extension://${id}/`], { env: { ...process.env, HOME: home } });
  let bytes = Buffer.alloc(0);
  const write = (value: unknown) => { const body = Buffer.from(JSON.stringify(value)), length = Buffer.alloc(4); length.writeUInt32LE(body.length); child.stdin.write(Buffer.concat([length,body])); };
  child.stdout.on("data", (chunk: Buffer) => {
    bytes = Buffer.concat([bytes,chunk]);
    while (bytes.length >= 4) {
      const length = bytes.readUInt32LE(0); if (bytes.length < length+4) return;
      const value = JSON.parse(bytes.subarray(4,length+4).toString()) as Record<string, unknown>; bytes = bytes.subarray(length+4);
      if (value.kind === "native-voice") commands.push(value);
      if (value.kind === "send") sends.push(value);
      if (value.kind === "observe" || value.kind === "open-cloud-chat") observations.push(value);
    }
  });
  try {
    write({ version: 1, kind: "observation", url, documentId, observedAt: Date.now(), extractionMs: 1, identity: namespace,
      visibility: "hidden", blocked: false, inputReady: true, nativeVoice: true,
      turns: [{ id: "fixture-message", role: "user", reply: "Fixture", completed: true, evidence: "response-actions-without-stop" }] });
    await vi.waitFor(() => expect(receiver.nativeVoiceAvailable(threadId)).toBe(true));
    const sdp = "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111";
    receiver.voiceCommand({ version: 1, kind: "native-voice", action: "start", callId: "fixture-call", threadId, sdp, expiresAt: Date.now()+45000 });
    await vi.waitFor(() => expect(commands).toHaveLength(1));
    expect(commands[0]).toMatchObject({ url, documentId, callId: "fixture-call", sdp });
    const frame = (state: string, identity = namespace) => ({ version: 1, kind: "native-voice-event", url, documentId, identity,
      event: { callId: "fixture-call", threadId, state, ...(state === "answer" ? { sdp } : {}) } });
    write(frame("accepted")); write(frame("answer")); write(frame("active"));
    await vi.waitFor(() => expect(events).toEqual(["accepted", "answer", "active"]));
    write(frame("failed", "d".repeat(32)));
    await new Promise(resolve => setTimeout(resolve,30));
    expect(events).toHaveLength(3);
    write({ version: 1, kind: "observation", url, documentId, observedAt: Date.now(), extractionMs: 1, identity: namespace,
      visibility: "hidden", blocked: true, inputReady: false, nativeVoice: false,
      nativeVoiceReadiness: "start-control-unavailable", turns: [] });
    await vi.waitFor(() => expect(receiver.nativeVoiceReadiness(threadId)).toBe("start-control-unavailable"));
    expect(receiver.nativeVoiceAvailable(threadId)).toBe(false);
    const refreshed = receiver.refreshNativeVoice(threadId);
    await vi.waitFor(() => expect(observations).toHaveLength(1));
    expect(observations[0]).toMatchObject({ kind: "observe", url, documentId, refreshVoice: true });
    expect(observations[0]).not.toHaveProperty("latest");
    expect(commands).toHaveLength(1); // Capability recovery must not start/prepare a call.
    write({ version: 1, kind: "observation", url, documentId, observedAt: Date.now(), extractionMs: 1, identity: namespace,
      visibility: "hidden", blocked: false, inputReady: true, nativeVoice: true, nativeVoiceReadiness: "ready", turns: [] });
    await expect(refreshed).resolves.toBe(true);
    expect(receiver.nativeVoiceReadiness(threadId)).toBe("ready");
    // Diagnostic metadata stays private to the local host and carries only
    // bounded codes plus an irreversible request fingerprint.
    write({kind:"receiver-diagnostic",code:"dot-hook",hookVersion:"0.3.61"});
    write({kind:"receiver-diagnostic",code:"dot-hook",hookVersion:"MESSAGE_SECRET"});
    const outcome=receiver.submitText(threadId,"fixture-send","MESSAGE_SECRET").then(()=>"accepted",()=>"uncertain");
    await vi.waitFor(()=>expect(sends).toHaveLength(1));
    write({kind:"send-result",result:{requestId:"fixture-send",threadId,outcome:"uncertain",message:"Delivery uncertain"},
      diagnostic:{hookVersion:"0.3.61",reason:"intervened",interference:"input-synthetic-empty-later"}});
    expect(await outcome).toBe("uncertain");
    const fingerprint=createHash("sha256").update("fixture-send").digest("hex").slice(0,12);
    await vi.waitFor(async()=>expect(await readFile(join(dir,"desktop-cloud-host.log"),"utf8")).toContain(`${fingerprint}:0.3.61:intervened:input-synthetic-empty-later`));
    const log=await readFile(join(dir,"desktop-cloud-host.log"),"utf8");
    expect(log).toContain('"kind":"dot-hook","detail":"0.3.61"');
    expect(log).not.toContain("MESSAGE_SECRET");expect(log).not.toContain("fixture-send");

  } finally {
    if (child.exitCode === null && child.signalCode === null) {
      const exited = new Promise<void>(resolve => child.once("exit", () => resolve()));
      child.stdin.end();
      await exited;
    }
    await receiver.close(); await rm(home, { recursive: true, force: true });
  }
}, 20_000); // Includes the native send reconciliation interval.
