import { randomUUID } from "node:crypto";
import { describe, expect, it, vi } from "vitest";
import { NativeCloudTextHistory } from "../src/cloud-text-history.js";
import type { ChatSnapshot } from "../src/app-server-client.js";
it("maps cloud activity batches to the actual displayed message identities",async()=>{
 const threadId=randomUUID();const calls:string[]=[];
 const history=new NativeCloudTextHistory(async()=>({close:()=>{},request:async(method:string)=>{
  calls.push(method);
  if(method==="thread/read")return {thread:{id:threadId,status:{type:"active"}}};
  if(method==="thread/items/list")return {nextCursor:null,data:[
   {turnId:"turn",item:{id:"second-command",type:"webSearch"}},
   {turnId:"turn",item:{id:"update",type:"agentMessage",phase:"commentary",text:"Checking"}},
   {turnId:"turn",completedAtMs:20,item:{id:"first-command",type:"webSearch"}},
   {turnId:"turn",item:{id:"prompt",type:"userMessage",content:[{type:"text",text:"Question"}]}},
  ]};throw Error("Mutation forbidden");
 }}));history.remember(threadId);
 const base:ChatSnapshot={threadId,title:"Cloud",status:"active",paragraphs:[],messages:[
  {id:"user:browser-key",turnId:"turn",role:"user",kind:"message",text:"Question",phase:"unknown",approvalId:null,canControl:false,resolved:true},
  {id:"browser-commentary",turnId:"turn",role:"assistant",kind:"message",text:"Checking",phase:"commentary",approvalId:null,canControl:false,resolved:true},
 ]};
 const view=await history.snapshot(base,true);
 expect(view.activitySteps?.map(s=>s.afterMessageId)).toEqual(["user:browser-key","browser-commentary"]);
 expect(view.activitySteps?.every(s=>view.messages.some(m=>m.id===s.afterMessageId&&m.turnId===s.turnId))).toBe(true);
 expect(calls).toEqual(["thread/read","thread/items/list"]);
});

function setup() {
  const threadId = randomUUID(), turnId = randomUUID();
  let now = 100_000, fail = false, wrongThread = false, active = false;
  let rows = [
    { turnId, item: { id: "reply", type: "agentMessage", phase: "final_answer", text: "Yes, I can see your message." } },
    { turnId, item: { id: "prompt", type: "userMessage", content: [{ type: "text", text: "Hello, can you see this?" }] } },
  ];
  const calls: string[] = [], close = vi.fn();
  const factory = vi.fn(async () => ({ close, request: async (method: string) => {
    calls.push(method); if (fail) throw Error("offline");
    if (method === "thread/read") return { thread: { id: wrongThread ? randomUUID() : threadId, status: { type: active ? "active" : "idle" } } };
    if (method === "thread/items/list") return { data: rows, nextCursor: null };
    throw Error("Mutation forbidden");
  } }));
  const base: ChatSnapshot = { threadId, title: "Cloud", status: "error", historyLoading: true,
    messages: [{ id: "old", turnId: "old-turn", role: "assistant", kind: "message", text: "Earlier history", phase: "final_answer", approvalId: null, canControl: false, resolved: true }],
    paragraphs: [], browserQueue: [{ id: "old-queue", text: "Uncertain old reply", state: "blocked" }] };
  const history = new NativeCloudTextHistory(factory, () => now);
  return { history, base, turnId, calls, factory, close, tick: () => { now += 4_000; }, fail: () => { fail = true; },
    wrongThread: () => { wrongThread = true; }, active: () => { active = true; }, rows: (value: typeof rows) => { rows = value; } };
}

describe("native cloud recovery history", () => {
  it("returns a completed native reply behind a blocked browser queue without clearing old history or the queue", async () => {
    const s = setup(); const view = await s.history.snapshot(s.base, true);
    expect(view.messages.map(m => m.text)).toEqual(["Earlier history", "Hello, can you see this?", "Yes, I can see your message."]);
    expect(view.browserQueue).toEqual(s.base.browserQueue);
    expect(view.status).toBe("idle"); expect(view.historyLoading).toBe(false);
    expect(s.calls).toEqual(["thread/read", "thread/items/list"]); expect(s.close).toHaveBeenCalledOnce();
  });
  it("coalesces simultaneous refreshes, throttles reads and keeps cached replies when native reading fails", async () => {
    const s = setup(); await Promise.all([s.history.snapshot(s.base, true), s.history.snapshot(s.base, true)]);
    await s.history.snapshot(s.base, true); expect(s.factory).toHaveBeenCalledOnce();
    s.tick(); s.fail(); const view = await s.history.snapshot(s.base, true);
    expect(view.messages.at(-1)?.text).toBe("Yes, I can see your message.");
    expect(s.close).toHaveBeenCalledTimes(2); expect(view.browserQueue).toEqual(s.base.browserQueue);
  });
  it("does not connect for a healthy browser chat or an unwatched uncached chat", async () => {
    const s = setup(); await s.history.snapshot({ ...s.base, browserQueue: [] }, true);
    await s.history.snapshot(s.base, false); expect(s.factory).not.toHaveBeenCalled();
  });
  it("rejects a mismatched native thread and never erases browser history", async () => {
    const s = setup(); s.wrongThread();
    expect(await s.history.snapshot(s.base, true)).toEqual(s.base);
    expect(s.calls).toEqual(["thread/read"]); expect(s.close).toHaveBeenCalledOnce();
  });
  it("keeps recovered replies through stale browser snapshots and deduplicates the browser final answer", async () => {
    const s = setup(); const first = await s.history.snapshot(s.base, true);
    const browser = { ...s.base, browserQueue: [], messages: [...s.base.messages, { ...first.messages[1]!, id: "user:dom-key" }, first.messages[2]!] };
    const again = await s.history.snapshot(browser, false);
    expect(again.messages.map(m => m.id)).toEqual(first.messages.map(m => m.id));
    expect((await s.history.snapshot(s.base, false)).messages).toEqual(first.messages);
  });
  it("does not expose reasoning or tools as messages, and preserves browser question controls", async () => {
    const s = setup(); s.rows([
      { turnId: s.turnId, item: { id: "hidden", type: "reasoning", phase: "analysis", text: "internal" } },
      { turnId: s.turnId, item: { id: "progress", type: "agentMessage", phase: "commentary", text: "Checking the reply." } },
    ]);
    const question = { ...s.base.messages[0]!, id: "question", questions: [{ title: "Choose", options: ["A", "B"] }], questionItemId: "live-question" };
    const view = await s.history.snapshot({ ...s.base, messages: [...s.base.messages, question] }, true);
    expect(view.messages.some(m => m.text === "internal")).toBe(false);
    expect(view.messages.find(m => m.id === "question")).toEqual(question);
    expect(view.messages.at(-1)?.phase).toBe("commentary");
  });
  it("tracks accepted native sends after the browser queue disappears and reports real activity", async () => {
    const s = setup(); s.history.remember(s.base.threadId); s.active();
    const view = await s.history.snapshot({ ...s.base, browserQueue: [] }, true);
    expect(view.status).toBe("active"); expect(view.messages.at(-1)?.text).toBe("Yes, I can see your message.");
  });
  it("preserves an existing browser message identity and its exact receipt through later native reads", async () => {
    const s = setup();
    const user = { ...s.base.messages[0]!, id: "user:old-dom-id", turnId: s.turnId, role: "user" as const,
      phase: "unknown" as const, text: "Hello, can you see this?", watchRequestId: "confirmed-request" };
    const base = { ...s.base, messages: [...s.base.messages, user] };
    expect((await s.history.snapshot(base, true)).messages.filter(m => m.role === "user")).toEqual([user]);
    s.tick();
    expect((await s.history.snapshot(base, true)).messages.filter(m => m.role === "user")).toEqual([user]);
  });
});

it("projects a cloud tool icon from the existing bounded read and clears stale activity", async () => {
  const s = setup(); s.active();
  s.rows([{turnId:s.turnId,item:{id:"search",type:"webSearch",phase:"analysis",text:"PRIVATE tool payload"}}]);
  const view=await s.history.snapshot(s.base,true);
  expect(view.activityHeadline).toEqual({icon:"web",title:"Searching the web"});
  expect(JSON.stringify(view)).not.toContain("PRIVATE");
  expect(s.calls).toEqual(["thread/read","thread/items/list"]);
  for(let i=0;i<4;i++)s.tick();
  expect((await s.history.snapshot(s.base,false)).activityHeadline).toBeUndefined();
});

it("cloud history returns ordered steps without another read and does not glow completed work",async()=>{
 const threadId=randomUUID();const calls:string[]=[];
 const history=new NativeCloudTextHistory(async()=>({close:()=>{},request:async(method:string)=>{
  calls.push(method);
  if(method==="thread/read")return {thread:{id:threadId,status:{type:"active"}}};
  if(method==="thread/items/list")return {nextCursor:null,data:[
   {turnId:"turn",item:{id:"web",type:"webSearch",status:"inProgress"}},
   {turnId:"turn",completedAtMs:20,item:{id:"py",type:"commandExecution",command:"python3 PRIVATE"}},
  ]};throw Error("Unexpected request");
 }}));
 history.remember(threadId);
 const view=await history.snapshot({threadId,title:"Chat",status:"active",messages:[],paragraphs:[]},true);
 expect(view.activitySteps?.map(s=>[s.id,s.state])).toEqual([["py","completed"],["web","running"]]);
 expect(view.activityHeadline?.icon).toBe("web");
 expect(JSON.stringify(view)).not.toContain("PRIVATE");
 expect(calls).toEqual(["thread/read","thread/items/list"]);
});
