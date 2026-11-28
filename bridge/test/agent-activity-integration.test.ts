import { afterEach, expect, it, vi } from "vitest";
import { AppServerClient } from "../src/app-server-client.js";
type Internal = {
  threadCache: Map<string, unknown>;
  request: (method: string, params: unknown) => Promise<unknown>;
  handleNotification: (method: string, params: unknown) => Promise<void>;
  failAll: (error: Error) => void;
};
const clients: AppServerClient[] = [];
it("anchors bounded local history and late live completions between assistant updates",async()=>{
 const f=fixture();
 const a={id:"update-one",type:"agentMessage",text:"First update",phase:"commentary"};
 const b={id:"update-two",type:"agentMessage",text:"Second update",phase:"commentary"};
 const command={id:"python",type:"commandExecution",command:"python3 PRIVATE"};
 f.turns([{id:"turn",status:"inProgress",items:[a,b]}]);
 f.entries([{turnId:"turn",item:{id:"web",type:"webSearch"}}, {turnId:"turn",item:b},
  {turnId:"turn",completedAtMs:20,item:command},{turnId:"turn",item:a}]);
 const read=await f.client.chatSnapshot("parent",true);
 expect(read.activitySteps?.map(s=>[s.id,s.afterMessageId])).toEqual([["python","update-one"],["web","update-two"]]);
 await f.internal.handleNotification("item/completed",{threadId:"parent",turnId:"turn",completedAtMs:Date.now(),item:command});
 expect((await f.client.chatSnapshot("parent")).activitySteps?.[0]?.afterMessageId).toBe("update-one");
 await f.internal.handleNotification("item/started",{threadId:"parent",turnId:"turn",item:{id:"live",type:"webSearch"}});
 expect((await f.client.chatSnapshot("parent")).activitySteps?.at(-1)?.afterMessageId).toBe("update-two");
});
afterEach(async () => { for (const c of clients.splice(0)) await c.close(); vi.restoreAllMocks(); });
const call = (status = "running", id = "call-original") => ({ type: "collabAgentToolCall", id,
  tool: "sendInput", status: "completed", senderThreadId: "parent", receiverThreadIds: ["child"],
  agentsStates: { child: { status, message: "Never show this raw child reply" } },
  prompt: "Never show these delegated instructions", model: "private-model", reasoningEffort: "xhigh" });
function fixture() {
  const output = vi.fn(async (_id: string) => {});
  const client = new AppServerClient(new Set(), async () => {}, async () => {}, () => {}, output);
  clients.push(client); const internal = client as unknown as Internal;
  internal.threadCache.set("parent", { id: "parent", name: "Parent", preview: "", updatedAt: 1790000000, status: { type: "active" } });
  internal.threadCache.set("child", { id: "child", parentThreadId: "parent", agentNickname: "Pasteur", agentRole: "Testing",
    name: "PRIVATE prompt-derived title", preview: "PRIVATE prompt", updatedAt: 1790000000, status: { type: "active" } });
  let turns: unknown[] = [{ id: "turn", status: "inProgress", items: [] }];
  let entries: unknown[] = [{ turnId: "turn", startedAtMs: 10, completedAtMs: 20, item: call() }];
  internal.request = vi.fn(async (method: string) => {
    if (method === "thread/turns/list") return { data: turns, nextCursor: null, backwardsCursor: null };
    if (method === "thread/items/list") return { data: entries, nextCursor: null };
    if (method === "thread/queue/list") return { data: [], nextCursor: null };
    throw Error(`Unexpected RPC ${method}`);
  });
  return { client, internal, output, turns: (v: unknown[]) => { turns = v; }, entries: (v: unknown[]) => { entries = v; } };
}

it("cold existing history recovers a safe named card without reading any child transcript", async () => {
  const f = fixture(); const snapshot = await f.client.chatSnapshot("parent", true);
  expect(snapshot.agents).toEqual([{ id: "child", name: "Pasteur", task: "Testing", status: "running", updatedAt: 20 }]);
  expect(JSON.stringify(snapshot)).not.toMatch(/Never show|PRIVATE|private-model|xhigh/);
  expect(snapshot.messages).toEqual([]);
  const calls = (f.internal.request as ReturnType<typeof vi.fn>).mock.calls;
  expect(calls.filter(c => c[0] === "thread/items/list")).toHaveLength(1);
  expect(calls.every(c => (c[1] as { threadId?: string }).threadId === "parent")).toBe(true);
});

it("a completed tool still means working child and explicit child completion updates the parent", async () => {
  const f = fixture(); await f.client.chatSnapshot("parent", true);
  await f.internal.handleNotification("turn/completed", { threadId: "child", turn: { id: "child-turn", status: "completed", completedAt: 1790000000 } });
  expect((await f.client.chatSnapshot("parent")).agents?.[0]?.status).toBe("completed");
  expect(f.output).toHaveBeenCalledWith("parent");
  // Re-reading the original completed-tool/running-child item cannot revive it.
  expect((await f.client.chatSnapshot("parent", true)).agents?.[0]?.status).toBe("completed");
});

it("a new accepted task updates the same card while repeated reads retain it", async () => {
  const f = fixture(); await f.client.chatSnapshot("parent", true);
  await f.internal.handleNotification("item/completed", { threadId: "parent", turnId: "turn", item: call("completed", "wait-finished") });
  expect((await f.client.chatSnapshot("parent")).agents?.[0]?.status).toBe("completed");
  vi.spyOn(Date, "now").mockReturnValue(Date.now() + 10);
  await f.internal.handleNotification("item/completed", { threadId: "parent", turnId: "turn", item: call("running", "new-task") });
  expect((await f.client.chatSnapshot("parent")).agents).toHaveLength(1);
  expect((await f.client.chatSnapshot("parent")).agents?.[0]?.status).toBe("running");
  f.entries([]);
  expect((await f.client.chatSnapshot("parent", true)).agents?.[0]?.status).toBe("running");
});

it("a newer parent turn clears old cards and a stale summary cannot restore their scope", async () => {
  const f = fixture(); await f.client.chatSnapshot("parent", true);
  const at = Date.now(); vi.spyOn(Date, "now").mockReturnValue(at + 10);
  await f.internal.handleNotification("turn/started", { threadId: "parent", turn: { id: "new-turn" } });
  expect((await f.client.chatSnapshot("parent")).agents).toEqual([]);
  vi.mocked(Date.now).mockReturnValue(at + 20);
  expect((await f.client.chatSnapshot("parent", true)).agents).toEqual([]);
});

it("a history response started before a new parent turn cannot import old agents", async () => {
  const f = fixture(); const original = f.internal.request;
  let release!: (value: unknown) => void;
  const pending = new Promise(resolve => { release = resolve; });
  f.internal.request = (method, params) => method === "thread/turns/list" ? pending : original(method, params);
  const read = f.client.chatSnapshot("parent", true);
  await f.internal.handleNotification("turn/started", { threadId: "parent", turn: { id: "new-turn" } });
  release({ data: [{ id: "turn", status: "inProgress", items: [] }], nextCursor: null, backwardsCursor: null });
  expect((await read).agents).toEqual([]);
});

it("authority loss clears the projected agent metadata", async () => {
  const f = fixture(); await f.client.chatSnapshot("parent", true);
  f.internal.failAll(Error("Disconnected"));
  expect(await f.client.chatSnapshot("parent")).not.toHaveProperty("agents");
});

it("projects headline and icon from the existing read without transmitting reasoning or adding RPCs", async () => {
  const f = fixture();
  f.entries([{turnId:"turn",item:{type:"reasoning",id:"reason",summary:["**Checking the connection**\nPRIVATE reasoning body"],content:["PRIVATE content"]}}]);
  const snapshot=await f.client.chatSnapshot("parent",true);
  expect(snapshot.activityHeadline).toEqual({icon:"thinking",title:"Checking the connection"});
  expect(JSON.stringify(snapshot)).not.toContain("PRIVATE");
  expect((f.internal.request as ReturnType<typeof vi.fn>).mock.calls.filter(c=>c[0]==="thread/items/list")).toHaveLength(1);
  await f.internal.handleNotification("item/started",{threadId:"parent",turnId:"turn",item:{type:"commandExecution",id:"cmd",command:"PRIVATE command"}});
  expect((await f.client.chatSnapshot("parent")).activityHeadline?.icon).toBe("terminal");
  f.turns([{id:"turn",status:"completed",completedAt:Date.now()/1000,items:[]}]);
  expect((await f.client.chatSnapshot("parent",true)).activityHeadline).toBeUndefined();
});

it("retains ordered native actions through late completion and idle history", async()=>{
 const f=fixture(); f.entries([]); await f.client.chatSnapshot("parent",true);
 const python={id:"python",type:"commandExecution",command:"python3 PRIVATE"};
 const web={id:"web",type:"webSearch"};
 await f.internal.handleNotification("item/started",{threadId:"parent",turnId:"turn",item:python});
 await f.internal.handleNotification("item/started",{threadId:"parent",turnId:"turn",item:web});
 await f.internal.handleNotification("item/completed",{threadId:"parent",turnId:"turn",completedAtMs:Date.now(),item:python});
 const active=await f.client.chatSnapshot("parent");
 expect(active.activityHeadline?.icon).toBe("web");
 expect(active.activitySteps?.map(s=>[s.id,s.state])).toEqual([["python","completed"],["web","running"]]);
 expect(JSON.stringify(active.activitySteps)).not.toContain("PRIVATE");
 await f.internal.handleNotification("item/completed",{threadId:"parent",turnId:"turn",completedAtMs:Date.now(),item:web});
 f.turns([{id:"turn",status:"completed",completedAt:Date.now()/1000,items:[]}]);
 const idle=await f.client.chatSnapshot("parent",true);
 expect(idle.activitySteps).toHaveLength(2);
 expect(idle.activitySteps?.every(s=>s.state==="completed")).toBe(true);
 expect(idle.activityHeadline).toBeUndefined();
});
