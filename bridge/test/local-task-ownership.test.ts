import { afterEach, describe, expect, it, vi } from "vitest";
import { mkdtemp, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { AppServerClient, type SessionView } from "../src/app-server-client.js";
import { BridgeService } from "../src/bridge-service.js";
import { CryptoBox, generateBridgeKeyPair } from "../src/crypto-box.js";
import { ReplayGuard } from "../src/replay-guard.js";
import { mergeSessionInventory } from "../src/session-inventory.js";
import type { WireEnvelope } from "../src/schemas.js";
import { decryptAsWatch, encryptAsWatch, generateTestKeyPair } from "./helpers/paired-watch.js";

type Rpc = { id?: string | number; method?: string; params?: Record<string, unknown>; result?: unknown };
type Internals = {
  initialize(): Promise<void>;
  handleLine(line: string): Promise<void>;
  write(message: Rpc): void;
  failAll(error: Error): void;
  controlledTurnIds: Map<string, string>;
  approvals: Map<string, unknown>;
  pendingPermissionMessages: Map<string, unknown>;
  threadCache: Map<string, unknown>;
};

// Only the transport is replaced. Production RPC correlation, parsing, task
// creation, stream handling, approval lifecycle and Watch dispatch all run.
function host() {
  const writes: Rpc[] = [];
  const events: unknown[] = [];
  const terminals: unknown[] = [];
  const owned = new Set<string>();
  const client = new AppServerClient(owned, async event => { terminals.push(event); }, async event => { events.push(event); });
  const i = client as unknown as Internals;
  let serial = 0;
  let current = "local-1";
  const held = new Map<string, Rpc>();
  const hold = new Set<string>();
  const transportErrors: unknown[] = [];
  const thread = () => ({ id: current, name: "Fixture task", preview: "Fixture", updatedAt: Math.floor(Date.now() / 1000), status: { type: "idle" } });
  const send = (message: Rpc) => i.handleLine(JSON.stringify(message));
  const reply = (request: Rpc, result: unknown) => send({ id: request.id, result });
  i.write = message => {
    writes.push(message);
    if (!message.method || message.method === "initialized") return;
    if (hold.has(message.method)) { held.set(message.method, message); return; }
    let result: unknown;
    switch (message.method) {
      case "initialize": result = { userAgent: "codex/0.200.0" }; break;
      case "thread/start": current = `local-${++serial}`; result = { thread: thread() }; break;
      case "thread/settings/update": result = {}; break;
      case "turn/start": result = { threadId: current, turn: { id: "turn-1" } }; break;
      case "thread/read": result = { thread: thread() }; break;
      case "thread/list": result = { data: [thread()], nextCursor: null }; break;
      case "thread/turns/list": result = { data: [], nextCursor: null }; break;
      case "thread/unsubscribe": result = { status: "unsubscribed" }; break;
      default: throw new Error(`Unexpected fixture RPC: ${message.method}`);
    }
    void reply(message, result).catch(error => transportErrors.push(error));
  };
  const start = () => client.submitTurn(null, "Inspect the fixture", "/tmp", "gpt-6-astra", "medium", "fixture-message", undefined, "default", false);
  const command = (id: string | number = 40, patch: Record<string, unknown> = {}) => send({ id, method: "item/commandExecution/requestApproval", params: {
    threadId: current, turnId: "turn-1", itemId: "command-1", startedAtMs: Date.now(),
    command: "ls /tmp", cwd: "/tmp", availableDecisions: ["accept", "decline"], ...patch,
  } });
  const token = () => [...i.approvals.keys()][0]!;
  const permission = async () => (await client.chatSnapshot(current)).messages.find(message => message.kind === "permission");
  const delta = () => send({ method: "item/agentMessage/delta", params: { threadId: current, turnId: "turn-1", itemId: "answer", delta: "Inspecting fixture." } });
  const disconnect = () => i.failAll(new Error("Fixture disconnect"));
  return { client, i, writes, events, terminals, owned, held, hold, send, reply, start, command, token, permission, delta, disconnect, transportErrors };
}
afterEach(() => { vi.useRealTimers(); vi.restoreAllMocks(); });

describe("local task connection authority", () => {
  it("retries only startup inventory after the initial account notification", async () => {
    const f = host();
    (f.client as unknown as { openStdio(): void }).openStdio = () => {};
    f.hold.add("thread/list");
    const connected = f.client.connect("stdio");
    await vi.waitFor(() => expect(f.held.has("thread/list")).toBe(true));
    f.hold.delete("thread/list");
    await f.send({ method: "account/updated", params: {} });
    await connected;
    expect(f.writes.filter(r => r.method === "thread/list")).toHaveLength(2);
    expect(f.writes.some(r => r.method === "thread/start" || r.method === "turn/start")).toBe(false);
    expect(f.i.approvals.size).toBe(0); f.disconnect();
  });

  it("holds a new submission behind restart readiness without dispatching twice", async () => {
    const f = host(); await f.i.initialize();
    let ready!: () => void;
    (f.client as unknown as {privateRestartTask: Promise<void> | null}).privateRestartTask = new Promise(resolve => { ready = resolve; });
    const started = f.start();
    await Promise.resolve();
    expect(f.writes.some(r => r.method === "thread/start")).toBe(false);
    await f.send({method: "account/updated", params: {}});
    ready(); await started;
    expect(f.writes.filter(r => r.method === "thread/start")).toHaveLength(1);
    expect(f.writes.filter(r => r.method === "turn/start")).toHaveLength(1);
    f.disconnect();
  });

  it("does not dispatch when restart readiness fails", async () => {
    const f = host(); await f.i.initialize();
    (f.client as unknown as {privateRestartTask: Promise<void> | null}).privateRestartTask = Promise.reject(new Error("restart unavailable"));
    await expect(f.start()).rejects.toThrow("restart unavailable");
    expect(f.writes.some(r => r.method === "thread/start" || r.method === "turn/start")).toBe(false);
    f.disconnect();
  });

  it("does not turn persisted provenance or a controlled-turn marker into authority", async () => {
    const f = host(); await f.i.initialize();
    f.owned.add("local-1"); f.i.controlledTurnIds.set("local-1", "turn-1");
    await f.command();
    expect(f.i.approvals.size).toBe(0);
    expect((await f.client.listSessions())[0]).toMatchObject({ ownedByWear: true,
      localCapabilities: { createdOnConnection: false, exactCommandApproval: false, nativeAppAccessApproval: false } });
    f.disconnect();
  });

  it("holds an early command until the exact new turn response establishes authority", async () => {
    const f = host(); await f.i.initialize(); f.hold.add("turn/start");
    const started = f.start();
    await vi.waitFor(() => expect(f.held.has("turn/start")).toBe(true));
    const incoming = f.command();
    expect(f.i.approvals.size).toBe(0);
    await f.reply(f.held.get("turn/start")!, { threadId: "local-1", turn: { id: "turn-1" } });
    await started; await incoming;
    expect(f.i.approvals.size).toBe(1);
    f.disconnect();
  });

  it.each(["thread/start", "thread/settings/update", "turn/start"])("rejects an account change during %s without cleanup on the new account", async method => {
    const f = host(); await f.i.initialize(); f.hold.add(method);
    const starting = f.start(); const rejected = expect(starting).rejects.toThrow("account changed");
    await vi.waitFor(() => expect(f.held.has(method)).toBe(true));
    await f.send({ method: "account/updated", params: { type: "chatgpt" } });
    await f.reply(f.held.get(method)!, method === "thread/start" ? { thread: { id: "old-account", updatedAt: 1, status: { type: "idle" } } } : { turn: { id: "old-turn" } });
    await rejected;
    expect(f.i.controlledTurnIds.size).toBe(0);
    expect(f.i.threadCache.size).toBe(0);
    expect(f.writes.some(rpc => rpc.method === "thread/unsubscribe")).toBe(false);
    await f.command(); expect(f.i.approvals.size).toBe(0);
    f.disconnect();
  });

  it.each(["disconnect", "account"])("revokes pending and in-flight decisions on %s, without replay", async change => {
    const f = host(); await f.i.initialize(); await f.start(); await f.delta(); await f.command();
    const token = f.token(); const session = (await f.client.listSessions())[0]!.localCapabilities!.sessionId;
    const receipt = f.client.respondToApproval(token, "decline", "local-1");
    if (change === "account") await f.send({ method: "account/updated", params: {} }); else f.disconnect();
    await expect(receipt).resolves.toBe("uncertain");
    expect(() => f.client.respondToApproval(token, "decline", "local-1")).toThrow();
    await f.i.initialize();
    const capability = (await f.client.listSessions())[0]!.localCapabilities!;
    expect(capability.sessionId).not.toBe(session);
    expect(capability.exactCommandApproval).toBe(false);
    await f.command(41); expect(f.i.approvals.size).toBe(0);
    expect(f.writes.filter(rpc => rpc.id === 40 && !rpc.method)).toHaveLength(1);
    f.disconnect();
  });

  it("keeps an expired MCP handoff visible on reopen until Codex resolves it", async () => {
    vi.useFakeTimers(); const f = host(); await f.i.initialize(); await f.start();
    await f.send({id: 71, method: "mcpServer/elicitation/request", params: {
      serverName: "fixture", threadId: "local-1", turnId: "turn-1", mode: "form",
      message: "Fixture permission", requestedSchema: {type: "object", properties: {}},
    }});
    expect(await f.permission()).toMatchObject({canControl:false,resolved:false});
    await vi.advanceTimersByTimeAsync(120001);
    expect(await f.permission()).toMatchObject({canControl:false,resolved:false,approvalState:"expired"});
    await f.send({method:"serverRequest/resolved",params:{threadId:"local-1",requestId:71}});
    expect(await f.permission()).toMatchObject({canControl:false,resolved:true});
    expect(f.writes.filter(r => r.id === 71 && !r.method)).toHaveLength(0);
    f.disconnect();
  });

  it("expires without traffic and removes interactive controls", async () => {
    vi.useFakeTimers(); const f = host(); await f.i.initialize(); await f.start(); await f.delta(); await f.command();
    const token = f.token(); expect((await f.permission())?.canControl).toBe(true);
    await vi.advanceTimersByTimeAsync(120_001);
    expect(f.i.approvals.size).toBe(0);
    expect(await f.permission()).toMatchObject({ canControl: false, approvalState: "expired" });
    expect(() => f.client.respondToApproval(token, "accept", "local-1")).toThrow();
    expect(f.writes.filter(rpc => rpc.id === 40 && !rpc.method)).toHaveLength(0);
    f.disconnect();
  });

  it("treats missing acknowledgement as unknown and never resends", async () => {
    vi.useFakeTimers(); const f = host(); await f.i.initialize(); await f.start(); await f.delta(); await f.command();
    const token = f.token(); const result = f.client.respondToApproval(token, "decline", "local-1");
    expect(await f.permission()).toMatchObject({ canControl: false, approvalState: "decisionSent" });
    await vi.advanceTimersByTimeAsync(5_001);
    await expect(result).resolves.toBe("uncertain");
    expect(await f.permission()).toMatchObject({ approvalState: "uncertain" });
    await expect(f.client.respondToApproval(token, "decline", "local-1")).resolves.toBe("uncertain");
    expect(f.writes.filter(rpc => rpc.id === 40 && !rpc.method)).toHaveLength(1);
    f.disconnect();
  });

  it("revokes a request on a different turn and refuses reused typed RPC IDs", async () => {
    const f = host(); await f.i.initialize(); await f.start(); await f.delta(); await f.command(40);
    const old = f.token();
    await f.send({ method: "turn/started", params: { threadId: "local-1", turn: { id: "turn-2" } } });
    expect(() => f.client.respondToApproval(old, "accept", "local-1")).toThrow();
    await f.start(); // A new owned turn cannot reuse an earlier transport request ID.
    await f.command(40, { itemId: "new-item" }); expect(f.i.approvals.size).toBe(0);
    await f.command("40"); expect(f.i.approvals.size).toBe(1);
    f.disconnect();
  });

  it("keeps request clearance distinct from a command result", async () => {
    const f = host(); await f.i.initialize(); await f.start(); await f.delta(); await f.command();
    await f.send({ method: "serverRequest/resolved", params: { threadId: "local-1", requestId: 40 } });
    expect(await f.permission()).toMatchObject({ approvalState: "requestResolved", canControl: false });
    expect((await f.permission())?.commandStatus).toBeUndefined();
    f.disconnect();
  });

  it("rejects a mismatched thread in the turn response", async () => {
    const f = host(); await f.i.initialize(); f.hold.add("turn/start");
    const started = f.start(); const rejected = expect(started).rejects.toThrow();
    await vi.waitFor(() => expect(f.held.has("turn/start")).toBe(true));
    await f.reply(f.held.get("turn/start")!, { threadId: "another-task", turn: { id: "turn-1" } });
    await rejected; await f.command();
    expect(f.i.approvals.size).toBe(0); f.disconnect();
  });

  it("ignores a string response ID for a numeric outbound RPC", async () => {
    const f = host(); f.hold.add("initialize");
    let completed = false;
    const initialized = f.i.initialize().then(() => { completed = true; });
    await vi.waitFor(() => expect(f.held.has("initialize")).toBe(true));
    const request = f.held.get("initialize")!;
    await f.send({ id: String(request.id), result: { userAgent: "wrong" } });
    expect(completed).toBe(false);
    await f.reply(request, { userAgent: "codex/0.200.0" }); await initialized;
    expect(completed).toBe(true); f.disconnect();
  });

  it("records command completion without claiming the decision was acknowledged", async () => {
    const f = host(); await f.i.initialize(); await f.start(); await f.delta(); await f.command();
    const receipt = f.client.respondToApproval(f.token(), "decline", "local-1");
    await f.send({ method: "item/completed", params: { threadId: "local-1", turnId: "turn-1", completedAtMs: Date.now(),
      item: { id: "command-1", type: "commandExecution", status: "declined" } } });
    await expect(receipt).resolves.toBe("uncertain");
    expect(await f.permission()).toMatchObject({ canControl: false, commandStatus: "declined" });
    expect(f.i.approvals.size).toBe(0); f.disconnect();
  });

  it("does not transfer local capabilities to cloud or Dot routes with matching IDs", () => {
    const local: SessionView = { id: "same", title: "Local", status: "idle", updatedAt: 1,
      ownedByWear: true, canAcceptDirectInput: true, watchReady: true,
      localCapabilities: { backend: "app-server", sessionId: "fixture", createdOnConnection: true, exactCommandApproval: true, nativeAppAccessApproval: false } };
    for (const source of ["cloud", "dot"] as const) {
      const { localCapabilities: _local, ...route } = local;
      expect(mergeSessionInventory([local], [{ ...route, source }])[0]!.localCapabilities).toBeUndefined();
    }
  });
});

describe("paired Watch to local task fixture", () => {
  it("creates and streams a task, authenticates a Watch decline, correlates resolution and records the command result", async () => {
    const f = host();
    const directory = await mkdtemp(join(tmpdir(), "aw-local-fixture-"));
    try {
      await f.i.initialize(); await f.start(); await f.delta(); await f.command();
      const token = f.token();
      expect(await f.permission()).toMatchObject({ canControl: true, approvalState: "pending" });
      expect((await f.client.chatSnapshot("local-1")).messages.some(m => m.text === "Inspecting fixture.")).toBe(true);
      expect(f.writes.find(rpc => rpc.method === "turn/start")?.params).toMatchObject({ model: "gpt-6-astra", effort: "medium", serviceTier: "default" });

      const bridge = await generateBridgeKeyPair(); const watch = await generateTestKeyPair();
      const pairId = "synthetic-local-task-fixture-pair";
      const box = new CryptoBox(pairId, bridge.privateKeyMaterial, bridge.publicKeyBase64, watch.publicKeyBase64);
      const received: Record<string, unknown>[] = [];
      const service = Object.create(BridgeService.prototype) as { onEnvelope(envelope: WireEnvelope): Promise<void> };
      Object.assign(service, { appServer: f.client, crypto: box, replayGuard: new ReplayGuard(directory),
        relay: { sendToWatch: async (envelope: WireEnvelope) => { received.push(await decryptAsWatch(pairId, watch.privateKeyBase64, bridge.publicKeyBase64, envelope) as Record<string, unknown>); } } });
      const envelope = await encryptAsWatch(pairId, watch.privateKeyBase64, bridge.publicKeyBase64,
        { version: 1, kind: "approval.respond", requestId: "watch-decline", threadId: "local-1", approvalId: token, decision: "decline" });
      await service.onEnvelope(envelope);
      await vi.waitFor(() => expect(f.writes).toContainEqual({ id: 40, result: { decision: "decline" } }));
      expect(received).toHaveLength(0);
      expect(await f.permission()).toMatchObject({ approvalState: "decisionSent", canControl: false });
      await f.send({ method: "serverRequest/resolved", params: { threadId: "local-1", requestId: 40 } });
      await vi.waitFor(() => expect(received[0]).toMatchObject({ kind: "approval.resolved", approvalId: token }));
      expect(received[0]!.message).toContain("not confirmed");
      expect((await f.permission())?.commandStatus).toBeUndefined();
      await service.onEnvelope(envelope); // Receipt replay, no second native write.
      await vi.waitFor(() => expect(received).toHaveLength(2));
      expect(f.writes.filter(rpc => rpc.id === 40 && !rpc.method)).toHaveLength(1);
      await expect(service.onEnvelope({ ...envelope, ciphertext: "AAAA" })).rejects.toThrow();
      await f.send({ method: "item/completed", params: { threadId: "local-1", turnId: "turn-1", completedAtMs: Date.now(), item: { id: "command-1", type: "commandExecution", status: "declined" } } });
      expect(await f.permission()).toMatchObject({ approvalState: "requestResolved", commandStatus: "declined" });
      await f.send({ method: "item/completed", params: { threadId: "local-1", turnId: "turn-1", completedAtMs: Date.now(), item: { id: "answer", type: "agentMessage", text: "The fixture command was declined.", phase: "final_answer" } } });
      await f.send({ method: "turn/completed", params: { threadId: "local-1", turn: { id: "turn-1", status: "completed", completedAt: Date.now() / 1000 } } });
      expect(f.terminals).toHaveLength(1);
      expect(f.transportErrors).toEqual([]);
      expect((await f.client.listSessions())[0]!.localCapabilities!.nativeAppAccessApproval).toBe(false);
      console.info(JSON.stringify({ fixture: "local-task-command-decline", transport: "synthetic-json-rpc",
        pairedWire: "P256-HKDF-AES-GCM", stages: ["initialize", "thread/start", "turn/start", "stream-delta", "command-request", "authenticated-watch-decline", "one-rpc-response", "request-resolved", "receipt-replay", "tamper-rejected", "command-declined", "turn-completed"],
        liveInference: false, nativeAppAccessProven: false }));
    } finally { f.disconnect(); await rm(directory, { recursive: true, force: true }); }
  });
});

const mcpFixture = {serverName:"cua-driver",mode:"form",threadId:"local-1",turnId:"turn-1",
  message:'Allow the cua-driver MCP server to run tool "inspect"?', requestedSchema:{type:"object",properties:{}},
  _meta:{codex_approval_kind:"mcp_tool_call",persist:["session","always"],tool_description:"Inspect app",tool_params:{app:"Chrome"},tool_params_display:[]}};
describe("Watch MCP confirmation responses",()=>{
 it.each(["accept","decline"] as const)("sends %s once and waits for exact server acknowledgement",async decision=>{
  const f=host();await f.i.initialize();await f.start();
  await f.send({id:"mcp-1",method:"mcpServer/elicitation/request",params:mcpFixture});
  expect((await f.permission())?.canControl).toBe(true);
  const token=f.token(),result=f.client.respondToApproval(token,decision,"local-1");
  expect(f.client.respondToApproval(token,decision,"local-1")).toBe(result);
  expect(f.writes.filter(r=>r.id==="mcp-1")).toEqual([{id:"mcp-1",result:{action:decision,content:decision==="accept"?{}:null,_meta:null}}]);
  expect((await f.permission())?.resolved).not.toBe(true);
  await f.send({method:"serverRequest/resolved",params:{threadId:"wrong",requestId:"mcp-1"}});
  expect((await f.permission())?.resolved).not.toBe(true);
  await f.send({method:"serverRequest/resolved",params:{threadId:"local-1",requestId:"mcp-1"}});
  expect(await result).toBe("resolved");expect((await f.permission())?.resolved).toBe(true);
  expect(f.writes.filter(r=>r.id==="mcp-1")).toHaveLength(1);f.disconnect();
 });
 it.each(["expiry","account","turn","duplicate"])("rejects a grant after %s",async kind=>{
  const f=host();await f.i.initialize();await f.start();
  await f.send({id:90,method:"mcpServer/elicitation/request",params:mcpFixture});const token=f.token();
  if(kind==="expiry"){vi.spyOn(Date,"now").mockReturnValue(Date.now()+120001);}
  if(kind==="account")await f.send({method:"account/updated",params:{}});
  if(kind==="turn")f.i.controlledTurnIds.set("local-1","turn-2");
  if(kind==="duplicate")await f.send({id:90,method:"mcpServer/elicitation/request",params:mcpFixture});
  expect(()=>f.client.respondToApproval(token,"accept","local-1")).toThrow();
  expect(f.writes.filter(r=>r.id===90)).toHaveLength(0);f.disconnect();
 });
 it("does not gain authority from remembered ownership or a steered turn",async()=>{
  const f=host();await f.i.initialize();f.owned.add("local-1");f.i.controlledTurnIds.set("local-1","turn-1");
  await f.send({id:91,method:"mcpServer/elicitation/request",params:mcpFixture});
  expect((await f.permission())?.canControl).toBe(false);expect(f.i.approvals.size).toBe(0);f.disconnect();
 });
 it("can approve a resumed task only after this connection starts the resumed turn",async()=>{
  const f=host();await f.i.initialize();
  const i=f.client as unknown as {request:ReturnType<typeof vi.fn>;startResumedTurn(t:string,text:string,id:string,model:null,effort:string):Promise<void>};
  const original=i.request;i.request=vi.fn().mockResolvedValue({turn:{id:"turn-1"}});
  await i.startResumedTurn("local-1","inspect","watch-1",null,"medium");i.request=original;
  await f.send({id:92,method:"mcpServer/elicitation/request",params:mcpFixture});
  expect((await f.permission())?.canControl).toBe(true);f.disconnect();
 });
});

describe("MCP uncertain response",()=>{
 it("keeps the request visible without replay when acknowledgement is missing",async()=>{
  vi.useFakeTimers();const f=host();await f.i.initialize();await f.start();
  await f.send({id:93,method:"mcpServer/elicitation/request",params:mcpFixture});const token=f.token();
  const result=f.client.respondToApproval(token,"accept","local-1");
  await vi.advanceTimersByTimeAsync(5001);expect(await result).toBe("uncertain");
  expect((await f.permission())?.resolved).not.toBe(true);expect((await f.permission())?.canControl).toBe(false);
  expect(await f.client.respondToApproval(token,"accept","local-1")).toBe("uncertain");
  expect(f.writes.filter(r=>r.id===93)).toHaveLength(1);
  await f.send({method:"serverRequest/resolved",params:{threadId:"local-1",requestId:93}});
  expect((await f.permission())?.resolved).toBe(true);f.disconnect();
 });
});
