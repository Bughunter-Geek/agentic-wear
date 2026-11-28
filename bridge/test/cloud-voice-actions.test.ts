import { mkdtemp, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { afterEach, expect, it, vi } from "vitest";
import { CloudVoiceActions } from "../src/cloud-voice-actions.js";
import type { CloudVoiceRpc, CloudVoiceRpcFactory } from "../src/cloud-realtime-voice.js";
import { SharedApprovalLedger } from "../src/shared-approval-authority.js";
import { nativeAppFixture } from "./native-app-fixture.js";
import { BridgeService } from "../src/bridge-service.js";
import { LiveApprovalView } from "../src/live-approval-view.js";

const paths: string[] = [], managers: CloudVoiceActions[] = [];
afterEach(async () => { managers.splice(0).forEach(m => m.close()); vi.useRealTimers(); await Promise.all(paths.splice(0).map(p => rm(p, { recursive: true, force: true }))); });
async function setup(path?: string) {
  const directory = path ?? await mkdtemp(join(tmpdir(), "cloud-voice-actions-"));
  if (!path) paths.push(directory);
  let controls = true;
  const channels: { rpc: CloudVoiceRpc; request: (id: number, raw?: unknown) => void;
    notify: (method: string, params: unknown) => void; disconnect: () => void }[] = [];
  const ledger = new SharedApprovalLedger(join(directory, "approvals"));
  const consume = vi.spyOn(ledger, "consume");
  const factory: CloudVoiceRpcFactory = async (notify, disconnect, request) => {
    const rpc: CloudVoiceRpc = { identity: "same-native-account", close: vi.fn(), request: vi.fn(),
      respondElicitation: vi.fn(() => expect(consume).toHaveBeenCalled()) };
    channels.push({ rpc, notify, disconnect, request: (id, raw = nativeAppFixture) => request!(id, "mcpServer/elicitation/request", raw) });
    return rpc;
  };
  const changed = vi.fn(async () => {});
  const manager = new CloudVoiceActions(factory, { ledger, pairingBinding: ["pair", "watch-key"], canControl: () => controls, changed });
  managers.push(manager);
  return { manager, channels, directory, changed, consume, controls: (value: boolean) => { controls = value; } };
}
it("native voice permission expiry/completion closes only its turn adapter, not the owning voice socket", async () => {
  const s = await setup();
  const rpc: CloudVoiceRpc = { identity: "same-native-account", request: vi.fn(), close: vi.fn(), respondElicitation: vi.fn() };
  const turn = s.manager.attachVoiceTurn("chat", "turn", rpc);
  turn.event({ id: 7, method: "mcpServer/elicitation/request", params: nativeAppFixture });
  const permission = s.manager.messages("chat")[0]!;
  expect(permission.canControl).toBe(true);
  expect(rpc.respondElicitation).not.toHaveBeenCalled();
  turn.event({ method: "turn/completed", params: { threadId: "chat", turn: { id: "turn" } } });
  expect(s.manager.messages("chat")[0]!.canControl).toBe(false);
  expect(rpc.close).not.toHaveBeenCalled();
  turn.close(); expect(rpc.close).not.toHaveBeenCalled();
});
it("native voice cards retain exact-turn and explicit user-decision requirements across turns", async () => {
  const s = await setup();
  const rpc: CloudVoiceRpc = { identity: "same-native-account", request: vi.fn(), close: vi.fn(),
    respondElicitation: vi.fn(() => expect(s.consume).toHaveBeenCalled()) };
  const turn = s.manager.attachVoiceTurn("chat", "turn", rpc);
  turn.event({ id: 7, method: "mcpServer/elicitation/request", params: { ...nativeAppFixture, turnId: "foreign" } });
  expect(s.manager.messages("chat")).toHaveLength(0);
  turn.event({ id: 8, method: "mcpServer/elicitation/request", params: nativeAppFixture });
  const permission = s.manager.messages("chat")[0]!.approvalId!;
  const response = s.manager.respond(permission, "accept", "chat", "conversation");
  expect(rpc.respondElicitation).toHaveBeenCalledExactlyOnceWith(8, { action: "accept", content: {}, _meta: { persist: "session" } });
  turn.event({ method: "serverRequest/resolved", params: { threadId: "chat", requestId: 8 } });
  expect(await response).toBe("resolved"); turn.close();
  expect(rpc.close).not.toHaveBeenCalled();
});

it("holds a replayed native prompt until the exact selected turn is accepted, then exposes its real scope without approving", async () => {
  const s = await setup(), connection = await s.manager.connect("chat"), channel = s.channels[0]!;
  channel.request(7); expect(s.manager.messages("chat")).toEqual([]);
  connection.accept("turn");
  expect(s.manager.messages("chat")).toEqual([expect.objectContaining({ kind: "permission", canControl: true, approvalScope: "conversation", resolved: false })]);
  const text = s.manager.messages("chat")[0]!.text;
  expect(text).toContain("later actions"); expect(text).toContain("screenshots");
  channel.request(7); expect(s.manager.messages("chat")).toHaveLength(1);
  expect(channel.rpc.respondElicitation).not.toHaveBeenCalled();
  channel.request(8, { ...nativeAppFixture, turnId: "foreign" });
  expect(s.manager.messages("chat")).toHaveLength(1);
});
it("binds approval to chat and conversation scope, consumes durably before sending, and replays only its resolution receipt", async () => {
  const s = await setup(), connection = await s.manager.connect("chat"), channel = s.channels[0]!;
  connection.accept("turn"); channel.request(7);
  const id = s.manager.messages("chat")[0]!.approvalId!;
  expect(() => s.manager.respond(id, "accept", "foreign", "conversation")).toThrow();
  expect(() => s.manager.respond(id, "accept", "chat")).toThrow();
  const first = s.manager.respond(id, "accept", "chat", "conversation");
  expect(s.manager.respond(id, "accept", "chat", "conversation")).toBe(first);
  expect(channel.rpc.respondElicitation).toHaveBeenCalledExactlyOnceWith(7, { action: "accept", content: {}, _meta: { persist: "session" } });
  expect(() => s.manager.respond(id, "decline", "chat", "conversation")).toThrow();
  channel.notify("serverRequest/resolved", { threadId: "foreign", requestId: 7 });
  expect(s.manager.messages("chat")[0]!.resolved).toBe(false);
  channel.notify("serverRequest/resolved", { threadId: "chat", requestId: 7 });
  expect(await first).toBe("resolved");
  expect(await s.manager.respond(id, "accept", "chat", "conversation")).toBe("resolved");
  expect(channel.rpc.respondElicitation).toHaveBeenCalledOnce();
});
it("declines without any grant content or persistence metadata", async () => {
  const s = await setup(), c = await s.manager.connect("chat"); c.accept("turn"); s.channels[0]!.request(7);
  const id = s.manager.messages("chat")[0]!.approvalId!;
  const response = s.manager.respond(id, "decline", "chat", "conversation");
  expect(s.channels[0]!.rpc.respondElicitation).toHaveBeenCalledWith(7, { action: "decline", content: null, _meta: null });
  s.channels[0]!.notify("serverRequest/resolved", { threadId: "chat", requestId: 7 }); expect(await response).toBe("resolved");
});
it("leaves unknown forms and an older Watch read-only, and never executes a tool callback", async () => {
  const s = await setup(), c = await s.manager.connect("chat"); c.accept("turn");
  s.channels[0]!.request(7, { ...nativeAppFixture, serverName: "unreviewed-provider" });
  s.controls(false); s.channels[0]!.request(8);
  for (const m of s.manager.messages("chat")) {
    expect(m.canControl).toBe(false);
    expect(() => s.manager.respond(m.approvalId!, "accept", "chat", m.approvalScope)).toThrow();
  }
  expect(s.channels[0]!.rpc.respondElicitation).not.toHaveBeenCalled();
});
it("revokes callback authority on disconnect and ignores a different turn's completion", async () => {
  const s = await setup(), c = await s.manager.connect("chat"); c.accept("turn"); s.channels[0]!.request(7);
  const id = s.manager.messages("chat")[0]!.approvalId!;
  s.channels[0]!.notify("turn/completed", { threadId: "chat", turn: { id: "other" } });
  expect(s.channels[0]!.rpc.close).not.toHaveBeenCalled();
  s.channels[0]!.disconnect();
  expect(s.manager.messages("chat")[0]).toMatchObject({ canControl: false, resolved: false, approvalState: "unavailable" });
  expect(() => s.manager.respond(id, "accept", "chat", "conversation")).toThrow();
  expect(s.channels[0]!.rpc.respondElicitation).not.toHaveBeenCalled();
});
it("retains a consumed decision across process restart and changed transport request ID after a lost acknowledgement", async () => {
  vi.useFakeTimers(); const s = await setup(), c = await s.manager.connect("chat"); c.accept("turn"); s.channels[0]!.request(7);
  const id = s.manager.messages("chat")[0]!.approvalId!;
  const pending = s.manager.respond(id, "accept", "chat", "conversation");
  await vi.advanceTimersByTimeAsync(5001); expect(await pending).toBe("uncertain"); s.manager.close();
  const restarted = await setup(s.directory), again = await restarted.manager.connect("chat"); again.accept("turn"); restarted.channels[0]!.request(99);
  expect(restarted.manager.messages("chat")[0]!.canControl).toBe(false);
  expect(() => restarted.manager.respond(restarted.manager.messages("chat")[0]!.approvalId!, "accept", "chat", "conversation")).toThrow();
  expect(restarted.channels[0]!.rpc.respondElicitation).not.toHaveBeenCalled();
});
it("does not extend permission expiry by reconnecting the same native call", async () => {
  vi.useFakeTimers(); const s = await setup(), c = await s.manager.connect("chat"); c.accept("turn"); s.channels[0]!.request(7);
  await vi.advanceTimersByTimeAsync(120001);
  const next = await s.manager.connect("chat"); next.accept("turn"); s.channels[1]!.request(99);
  expect(s.manager.messages("chat").at(-1)!.canControl).toBe(false);
  expect(s.channels[1]!.rpc.respondElicitation).not.toHaveBeenCalled();
});
it("routes a cloud voice permission into the existing live card without reading a local chat or changing the cloud model", async () => {
  const service = Object.create(BridgeService.prototype) as Record<string, unknown>;
  const permission = { id: "permission", turnId: "turn", role: "assistant", kind: "permission", text: "Actual native permission scope",
    phase: "unknown", approvalId: "permission", canControl: true, resolved: false, approvalState: "pending", approvalScope: "conversation" };
  const send = vi.fn(async () => {});
  Object.assign(service, { liveSnapshotSequence: 0, liveCallThreadsInstance: new Map([["call", "chat"]]), liveVoice: { owns: () => false },
    cloudVoice: { owns: () => true }, liveApprovalViewInstance: new LiveApprovalView(), desktopCloud: { owns: () => true, configuredDot: () => false,
      snapshot: () => ({ threadId: "chat", title: "Cloud", cloudModel: "selected", status: "active", messages: [], paragraphs: [] }) },
    cloudVoiceActions: { messages: () => [permission] }, nativeCloudHistory: null, cloudHistorySignatures: new Map(),
    cloudInlineReason: () => undefined, send });
  await (service.sendChatSnapshot as (id: string) => Promise<void>).call(service, "chat");
  expect(send).toHaveBeenCalledWith(expect.objectContaining({ kind: "live.task", callId: "call", phase: "approval", canControl: true,
    approvalId: "permission", approvalScope: "conversation", approvalDetail: permission.text }));
  expect(send).toHaveBeenCalledWith(expect.objectContaining({ kind: "chat.snapshot", cloudModel: "selected", messages: expect.arrayContaining([permission]) }));
});
