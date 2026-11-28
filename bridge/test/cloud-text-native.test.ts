import { mkdtemp, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { randomUUID } from "node:crypto";
import { afterEach, describe, expect, it, vi } from "vitest";
import { NativeCloudText, NativeCloudTextUncertain } from "../src/cloud-text-native.js";
import { TurnReceipts } from "../src/turn-receipts.js";
import { CloudVoiceRpcRejected, type CloudVoiceRpc } from "../src/cloud-realtime-voice.js";
import { BridgeService, browserQueueProgress } from "../src/bridge-service.js";
import { BrowserSendUncertainError } from "../src/desktop-cloud-receiver.js";
import type { CloudVoiceActions } from "../src/cloud-voice-actions.js";

const paths: string[] = [];
afterEach(async () => { await Promise.all(paths.splice(0).map(path => rm(path, { recursive: true, force: true }))); });
async function setup() {
  const path = await mkdtemp(join(tmpdir(), "native-cloud-text-")); paths.push(path);
  const receipts = new TurnReceipts(path, { sealLocal: async (_id: string, value: unknown) => value, openLocal: async (_id: string, value: unknown) => value } as never);
  const request = { requestId: randomUUID(), threadId: randomUUID(), text: "new user reply" };
  const calls: { method: string; params: Record<string, unknown> }[] = [];
  let fail: string | undefined, mismatch = false, wrongThread = false;
  const close = vi.fn();
  const rpc: CloudVoiceRpc = { close, request: async (method, params) => {
    calls.push({ method, params });
    if (method === fail) throw Error("lost connection");
    const thread = { id: wrongThread ? randomUUID() : request.threadId, model: "gpt-6.1-sol", reasoningEffort: "high" };
    if (method === "thread/read") return { thread };
    if (method === "thread/resume") return { thread, model: thread.model, reasoningEffort: mismatch ? "max" : "high" };
    if (method === "model/list") return { data: [{displayName:"GPT-6.1 Terra",model:"gpt-6.1-terra",supportedReasoningEfforts:[{reasoningEffort:"high"},{reasoningEffort:"xhigh"}]}],nextCursor:null };
    if (method === "turn/start") return { turn: { id: "native-turn" } };
    throw Error("Unexpected mutation or read");
  } };
  const factory = vi.fn(async () => rpc);
  return { request, receipts, calls, close, factory, rpc, client: new NativeCloudText(factory, receipts),
    fail: (method: string) => { fail = method; }, mismatch: () => { mismatch = true; }, wrongThread: () => { wrongThread = true; } };
}
describe("native cloud text recovery", () => {
  it("reports a settings change only when the accepted turn uses a different model, effort or speed", async () => {
    const run = async (resumed: Record<string, unknown>, selection: { model: string; effort: string }, fastMode?: boolean) => {
      const s = await setup(), original = s.rpc.request.bind(s.rpc), changed = vi.fn();
      s.rpc.request = async (m, p) => m === "model/list" ? { data: [{ displayName: "GPT-6.1 Terra", model: "gpt-6.1-terra",
        supportedReasoningEfforts: [{ reasoningEffort: "high" }, { reasoningEffort: "xhigh" }], serviceTiers: [{ id: "priority" }] }], nextCursor: null }
        : m === "thread/resume" ? { thread: { id: s.request.threadId }, ...resumed } : original(m, p);
      await s.client.submitSelected({ ...s.request, selection, ...(fastMode === undefined ? {} : { fastMode }) }, undefined, changed);
      return changed.mock.calls.length;
    };
    const terraHigh = { model: "gpt-6.1-terra", reasoningEffort: "high" };
    expect(await run(terraHigh, { model: "GPT-6.1 Terra", effort: "high" })).toBe(0);
    expect(await run({ ...terraHigh, serviceTier: "fast" }, { model: "GPT-6.1 Terra", effort: "high" }, true)).toBe(0);
    expect(await run(terraHigh, { model: "GPT-6.1 Terra", effort: "high" }, false)).toBe(0);
    expect(await run(terraHigh, { model: "GPT-6.1 Terra", effort: "xhigh" })).toBe(1);
    expect(await run({ model: "gpt-6.1-sol", reasoningEffort: "high" }, { model: "GPT-6.1 Terra", effort: "high" })).toBe(1);
    expect(await run(terraHigh, { model: "GPT-6.1 Terra", effort: "high" }, true)).toBe(1);
    expect(await run({ ...terraHigh, serviceTier: "fast" }, { model: "GPT-6.1 Terra", effort: "high" }, false)).toBe(1);
  });
  it("treats an invalid-request answer to turn/start as not sent and lets the same message go out again", async () => {
    const s = await setup(), original = s.rpc.request.bind(s.rpc);
    let code: number | undefined = -32602;
    s.rpc.request = async (m, p) => { if (m === "turn/start" && code !== undefined) { s.calls.push({ method: m, params: p as Record<string, unknown> }); throw new CloudVoiceRpcRejected(code); } return original(m, p); };
    const selected = { ...s.request, selection: { model: "GPT-6.1 Terra", effort: "xhigh" } };
    await expect(s.client.submitSelected(selected)).rejects.toThrow("Codex refused this message before starting it. Nothing was sent");
    await expect(s.client.check(selected)).resolves.toBeNull();
    // Any other failure after the claim may still have started a turn: it stays uncertain and is never retried.
    code = -32603;
    await expect(s.client.submitSelected(selected)).rejects.toThrow(NativeCloudTextUncertain);
    code = undefined;
    await expect(s.client.submitSelected(selected)).rejects.toThrow(NativeCloudTextUncertain);
    expect(s.calls.filter(c => c.method === "turn/start")).toHaveLength(2);
    const other = await setup(), send = other.rpc.request.bind(other.rpc);
    let refuse = true;
    other.rpc.request = async (m, p) => { if (m === "turn/start" && refuse) throw new CloudVoiceRpcRejected(-32602); return send(m, p); };
    const again = { ...other.request, selection: { model: "GPT-6.1 Terra", effort: "xhigh" } };
    await expect(other.client.submitSelected(again)).rejects.toThrow("Nothing was sent");
    refuse = false;
    await expect(other.client.submitSelected(again)).resolves.toMatchObject({ nativeTurnId: "native-turn" });
  });
  it("keeps an accepted turn accepted when the settings observer throws, and does not report replays or failures", async () => {
    const s = await setup(), changed = vi.fn(() => { throw Error("observer failed"); });
    const selected = { ...s.request, selection: { model: "GPT-6.1 Terra", effort: "xhigh" } };
    const result = await s.client.submitSelected(selected, undefined, changed);
    expect(result.nativeTurnId).toBe("native-turn");
    expect(await s.client.submitSelected(selected, undefined, changed)).toEqual(result);
    expect(changed).toHaveBeenCalledTimes(1);
    const failed = await setup(), never = vi.fn();
    failed.fail("turn/start");
    await expect(failed.client.submitSelected({ ...failed.request, selection: { model: "GPT-6.1 Terra", effort: "xhigh" } }, undefined, never)).rejects.toThrow(NativeCloudTextUncertain);
    expect(never).not.toHaveBeenCalled();
  });
  it.each([true, false])("applies explicit speed without changing model/effort and fences replay (%s)", async fastMode => {
    const s = await setup(), original = s.rpc.request.bind(s.rpc);
    s.rpc.request = async (m,p) => m === "model/list" ? {data:[{displayName:"GPT-6.1 Terra", model:"gpt-6.1-terra",supportedReasoningEfforts:[{reasoningEffort:"high"}],serviceTiers:[{id:"priority"}]}],nextCursor:null} : original(m,p);
    const req = {...s.request,selection:{model:"GPT-6.1 Terra",effort:"high"},fastMode};
    const result = await s.client.submitSelected(req);
    expect(s.calls.find(c=>c.method==="turn/start")?.params).toMatchObject({model:"gpt-6.1-terra",effort:"high",serviceTier:fastMode?"priority":null});
    expect(await s.client.submitSelected(req)).toEqual(result);
    await expect(s.client.submitSelected({...req,fastMode:!fastMode})).rejects.toThrow("identity");
    expect(s.calls.filter(c=>c.method==="turn/start")).toHaveLength(1);
  });
  it("rejects Fast after capability withdrawal before admission", async () => {
    const s=await setup();const req={...s.request,selection:{model:"GPT-6.1 Terra",effort:"high"},fastMode:true};
    await expect(s.client.submitSelected(req)).rejects.toThrow("no longer advertises Fast");
    expect(s.calls.some(c=>c.method==="turn/start")).toBe(false);
    expect(await s.receipts.get(req.requestId,req)).toBeNull();
  });
  it("sends a fresh explicitly selected model and effort once and fences changes to its identity", async () => {
    const s = await setup();
    const selected = {...s.request, selection: {model:"GPT-6.1 Terra", effort:"high"}};
    const result = await s.client.submitSelected(selected);
    expect(result.selectionApplied).toBe(false);
    expect(s.calls.find(c => c.method === "turn/start")!.params).toMatchObject({model:"gpt-6.1-terra",effort:"high"});
    expect(await s.client.submitSelected(selected)).toEqual(result);
    await expect(s.client.submitSelected({...selected, selection:{...selected.selection,effort:"xhigh"}})).rejects.toThrow("identity");
    expect(s.calls.filter(c=>c.method==="turn/start")).toHaveLength(1);
  });
  it("rejects an unadvertised effort without admitting or sending", async () => {
    const s = await setup(); const request = {...s.request,selection:{model:"GPT-6.1 Terra",effort:"extended"}};
    await expect(s.client.submitSelected(request)).rejects.toThrow("Nothing was sent");
    expect(s.calls.some(c=>c.method==="turn/start")).toBe(false);
    expect(await s.receipts.get(request.requestId,request)).toBeNull();
  });
  it.each(["duplicate", "partial"]) ("rejects a %s catalog without sending", async mode => {
    const s = await setup();
    const original = s.rpc.request.bind(s.rpc);
    const model = {displayName:"GPT-6.1 Terra",model:"gpt-6.1-terra",supportedReasoningEfforts:[{reasoningEffort:"high"}]};
    s.rpc.request = async (method, params) => method === "model/list" ? {data: mode === "duplicate" ? [model,model] : [model], nextCursor: mode === "partial" ? "more" : null} : original(method, params);
    const request = {...s.request,selection:{model:"GPT-6.1 Terra",effort:"high"}};
    await expect(s.client.submitSelected(request)).rejects.toThrow("Nothing was sent");
    expect(s.calls.some(c=>c.method==="turn/start")).toBe(false);
    expect(await s.receipts.get(request.requestId,request)).toBeNull();
  });
  it("does not treat the browser Extended label or a different model as the native default", async () => {
    const s=await setup();
    expect(await s.client.matchingSettings(s.request.threadId,"GPT-6.1 Terra","Extended")).toBeNull();
    expect(s.factory).not.toHaveBeenCalled();
    expect(await s.client.matchingSettings(s.request.threadId,"GPT-6.1 Terra","High")).toBeNull();
  });
  it("rechecks expected defaults at admission before a native send", async () => {
    const s=await setup();
    await expect(s.client.submit(s.request,{model:"gpt-6.1-terra",effort:"high"})).rejects.toThrow("conflicting settings");
    expect(s.calls.some(c=>c.method==="turn/start")).toBe(false);
  });
  it("fences an uncertain selected send and never retries it", async () => {
    const s=await setup(); const req={...s.request,selection:{model:"GPT-6.1 Terra",effort:"high"}}; s.fail("turn/start");
    await expect(s.client.submitSelected(req)).rejects.toBeInstanceOf(NativeCloudTextUncertain);
    await expect(s.client.submitSelected(req)).rejects.toBeInstanceOf(NativeCloudTextUncertain);
    expect(s.calls.filter(c=>c.method==="turn/start")).toHaveLength(1);
  });
  it("preserves the exact revalidate error message instead of masking it as a connection error", async () => {
    const s = await setup(), req = { ...s.request, selection: { model: "GPT-6.1 Terra", effort: "high" } };
    const reason = "Wait until the current call or response ends. Nothing was sent; your draft is kept.";
    await expect(s.client.submitSelected(req, async () => { throw new Error(reason); })).rejects.toThrow(reason);
    expect(s.calls.some(c => c.method === "turn/start")).toBe(false);
  });
  it("rechecks browser scope before durable admission and never sends when it changed", async () => {
    const s=await setup(), req={...s.request,selection:{model:"GPT-6.1 Terra",effort:"high"}};
    await expect(s.client.submitSelected(req,async()=>{throw Error("changed");})).rejects.toThrow("Nothing was sent");
    expect(s.calls.some(c=>c.method==="turn/start")).toBe(false); expect(await s.receipts.get(req.requestId,req)).toBeNull();
  });
  it("does not admit a default send when the browser changed after the comparison", async () => {
    const s=await setup();
    await expect(s.client.submit(s.request,{model:"gpt-6.1-sol",effort:"high"},async()=>{throw Error("changed");})).rejects.toThrow("Nothing was sent");
    expect(s.calls.some(c=>c.method==="turn/start")).toBe(false); expect(await s.receipts.get(s.request.requestId,s.request)).toBeNull();
  });
  it("sends an explicit verified choice when historical and resumed defaults differ", async () => {
    const s=await setup(), original=s.rpc.request.bind(s.rpc), req={...s.request,selection:{model:"GPT-6.1 Terra",effort:"high"}};
    s.rpc.request=async (method,params)=>method==="thread/resume" ? {thread:{id:req.threadId},model:"gpt-6.1-terra",reasoningEffort:"high"} : original(method,params);
    const result=await s.client.submitSelected(req);
    expect(result.nativeTurnId).toBe("native-turn");
    expect(s.calls.find(c=>c.method==="turn/start")?.params).toMatchObject({model:"gpt-6.1-terra",effort:"high"});
  });
  it("sends an exact cloud model ID for a unique browser Luna alias", async () => {
    const s=await setup(); const original=s.rpc.request.bind(s.rpc);
    s.rpc.request=async(method,params)=>method==="model/list"?{data:[{displayName:"GPT-6-Luna",model:"gpt-6-luna",supportedReasoningEfforts:[{reasoningEffort:"low"}]}],nextCursor:null}:original(method,params);
    const req={...s.request,selection:{model:"GPT-6 Luna",effort:"low"}};
    await s.client.submitSelected(req);expect(s.calls.find(c=>c.method==="turn/start")?.params).toMatchObject({model:"gpt-6-luna",effort:"low"});
  });
  it("refuses an ambiguous browser alias before dispatch", async () => {
    const s=await setup(),original=s.rpc.request.bind(s.rpc);const model={displayName:"GPT-6-Luna",model:"gpt-6-luna",supportedReasoningEfforts:[{reasoningEffort:"low"}]};
    s.rpc.request=async(method,params)=>method==="model/list"?{data:[model,{...model,displayName:"GPT 6 Luna"}],nextCursor:null}:original(method,params);
    const req={...s.request,selection:{model:"GPT-6 Luna",effort:"low"}};
    await expect(s.client.submitSelected(req)).rejects.toThrow("Nothing was sent");expect(s.calls.some(c=>c.method==="turn/start")).toBe(false);
  });
  it("retains only the voice action connection after durable acceptance and never resends its receipt", async () => {
    const s = await setup(), accept = vi.fn(), close = vi.fn();
    const actions = { connect: vi.fn(async () => ({ rpc: s.rpc, accept, close })) };
    const client = new NativeCloudText(s.factory, s.receipts, actions as unknown as CloudVoiceActions);
    const result = await client.submitVoice(s.request);
    expect(accept).toHaveBeenCalledExactlyOnceWith("native-turn"); expect(close).not.toHaveBeenCalled(); expect(s.close).not.toHaveBeenCalled();
    expect(await client.submitVoice(s.request)).toEqual(result); expect(actions.connect).toHaveBeenCalledOnce();
    expect(s.calls.find(c => c.method === "turn/start")!.params).toEqual({ threadId: s.request.threadId,
      clientUserMessageId: s.request.requestId, input: [{ type: "text", text: s.request.text, text_elements: [] }] });
  });
  it("admits a voice request only when fresh selected settings match the resumed chat and catalog", async () => {
    const s = await setup(), original = s.rpc.request.bind(s.rpc), revalidate = vi.fn();
    s.rpc.request = async (method, params) => method === "thread/resume"
      ? { thread: { id: s.request.threadId }, model: "gpt-6.1-terra", reasoningEffort: "high" }
      : original(method, params);
    await s.client.submitVoice(s.request, { model: "GPT-6.1 Terra", effort: "high", revalidate });
    expect(revalidate).toHaveBeenCalledOnce();
    expect(s.calls.find(c => c.method === "turn/start")?.params).toEqual({ threadId: s.request.threadId,
      clientUserMessageId: s.request.requestId, input: [{ type: "text", text: s.request.text, text_elements: [] }] });
    await s.client.submitVoice(s.request, { model: "GPT-6.1 Terra", effort: "high", revalidate });
    expect(s.calls.filter(c => c.method === "turn/start")).toHaveLength(1);
  });
  it.each(["model", "effort", "changed"])("rejects unverified or changed voice settings before dispatch: %s", async bad => {
    const s = await setup(), original = s.rpc.request.bind(s.rpc);
    s.rpc.request = async (method, params) => method === "thread/resume"
      ? { thread: { id: s.request.threadId }, model: "gpt-6.1-terra", reasoningEffort: "high" }
      : original(method, params);
    await expect(s.client.submitVoice(s.request, { model: bad === "model" ? "other" : "GPT-6.1 Terra",
      effort: bad === "effort" ? "low" : "high", revalidate: async () => { if (bad === "changed") throw Error("changed"); } }))
      .rejects.toThrow("Nothing was sent");
    expect(s.calls.some(c => c.method === "turn/start")).toBe(false);
    expect(await s.receipts.get(s.request.requestId, s.request)).toBeNull();
  });
  it("closes an unaccepted voice action connection and keeps an uncertain send fenced", async () => {
    const s = await setup(), accept = vi.fn(), close = vi.fn(); s.fail("turn/start");
    const actions = { connect: vi.fn(async () => ({ rpc: s.rpc, accept, close })) };
    const client = new NativeCloudText(s.factory, s.receipts, actions as unknown as CloudVoiceActions);
    await expect(client.submitVoice(s.request)).rejects.toBeInstanceOf(NativeCloudTextUncertain);
    await expect(client.submitVoice(s.request)).rejects.toBeInstanceOf(NativeCloudTextUncertain);
    expect(accept).not.toHaveBeenCalled(); expect(close).toHaveBeenCalledOnce(); expect(actions.connect).toHaveBeenCalledOnce();
  });
  it("preserves native settings, sends once and replays the durable acknowledgement after restart", async () => {
    const s = await setup(); const result = await s.client.submit(s.request);
    expect(result.nativeTurnId).toBe("native-turn");
    const dispatch = s.calls.find(call => call.method === "turn/start")!;
    expect(dispatch.params).toEqual({ threadId: s.request.threadId, clientUserMessageId: s.request.requestId,
      input: [{ type: "text", text: s.request.text, text_elements: [] }] });
    expect(await new NativeCloudText(s.factory, s.receipts).submit(s.request)).toEqual(result);
    expect(s.calls.filter(call => call.method === "turn/start")).toHaveLength(1);
    expect(s.close).toHaveBeenCalledOnce();
  });
  it("keeps a new native text request attached to real tool callbacks after admission", async () => {
    const s = await setup();
    const accept = vi.fn(), close = vi.fn();
    const actions = { connect: vi.fn().mockResolvedValue({ rpc: s.rpc, accept, close }) };
    const client = new NativeCloudText(s.factory, s.receipts, actions as unknown as CloudVoiceActions);
    await client.submit(s.request);
    expect(actions.connect).toHaveBeenCalledExactlyOnceWith(s.request.threadId);
    expect(accept).toHaveBeenCalledExactlyOnceWith("native-turn");
    expect(close).not.toHaveBeenCalled(); expect(s.close).not.toHaveBeenCalled();
    await client.submit(s.request);
    expect(actions.connect).toHaveBeenCalledOnce();
    expect(s.calls.filter(call=>call.method==="turn/start")).toHaveLength(1);
  });
  it("retains an ambiguous admission across restart without resending, while allowing a different reply", async () => {
    const s = await setup(); s.fail("turn/start");
    await expect(s.client.submit(s.request)).rejects.toBeInstanceOf(NativeCloudTextUncertain);
    const restarted = new NativeCloudText(s.factory, s.receipts);
    await expect(restarted.check(s.request)).rejects.toBeInstanceOf(NativeCloudTextUncertain);
    await expect(restarted.submit(s.request)).rejects.toBeInstanceOf(NativeCloudTextUncertain);
    expect(s.calls.filter(call => call.method === "turn/start")).toHaveLength(1);
    s.fail("");
    await expect(restarted.submit({ ...s.request, requestId: randomUUID(), text: "different reply" })).resolves.toMatchObject({ kind: "turn.accepted" });
  });
  it("does not take ownership of an old browser request during Check status", async () => {
    const s = await setup(); expect(await s.client.check(s.request)).toBeNull();
    expect(s.factory).not.toHaveBeenCalled(); expect(await s.receipts.get(s.request.requestId, s.request)).toBeNull();
  });
  it("rejects reused identity with changed text", async () => {
    const s = await setup(); await s.client.submit(s.request);
    await expect(s.client.submit({ ...s.request, text: "replacement" })).rejects.toThrow("identity");
    expect(s.calls.filter(call => call.method === "turn/start")).toHaveLength(1);
  });
  it.each(["thread/read", "thread/resume"])("fails before dispatch when %s is unavailable", async method => {
    const s = await setup(); s.fail(method);
    await expect(s.client.submit(s.request)).rejects.toThrow("Nothing was sent");
    expect(s.calls.some(call => call.method === "turn/start")).toBe(false);
    expect(await s.receipts.get(s.request.requestId, s.request)).toBeNull();
  });
  it("does not guess between conflicting historical and resumed settings", async () => {
    const s = await setup(); s.mismatch();
    await expect(s.client.submit(s.request)).rejects.toThrow("conflicting settings");
    expect(s.calls.some(call => call.method === "turn/start")).toBe(false);
  });
  it("rejects a different native thread", async () => {
    const s = await setup(); s.wrongThread();
    await expect(s.client.submit(s.request)).rejects.toThrow("Nothing was sent");
    expect(s.calls.some(call => call.method === "turn/start")).toBe(false);
  });
  it("fences simultaneous submissions before the native mutation", async () => {
    const s = await setup();
    const results = await Promise.allSettled([s.client.submit(s.request), s.client.submit(s.request)]);
    expect(results.some(result => result.status === "fulfilled")).toBe(true);
    expect(s.calls.filter(call => call.method === "turn/start")).toHaveLength(1);
  });
});

describe("cloud recovery routing", () => {
  it("classifies only the exact live sending or queued browser claim as progress", () => {
    const base = {requestId:"request",threadId:"chat",outcome:"uncertain" as const,message:"Waiting"};
    for (const state of ["queued", "sending"] as const) {
      const error = new BrowserSendUncertainError({...base,browserQueue:{id:"row",state}});
      expect(browserQueueProgress(error,"request","chat")).toBe(state);
      expect(browserQueueProgress(error,"different","chat")).toBeUndefined();
      expect(browserQueueProgress(error,"request","different")).toBeUndefined();
    }
    for (const state of ["blocked", "uncertain"] as const)
      expect(browserQueueProgress(new BrowserSendUncertainError({...base,browserQueue:{id:"row",state}}),"request","chat")).toBeUndefined();
    expect(browserQueueProgress(new BrowserSendUncertainError(base),"request","chat")).toBeUndefined();
    expect(browserQueueProgress(new Error("not a browser receipt"),"request","chat")).toBeUndefined();
  });
  it("sends queue progress for a new browser turn while retaining its uncertain receipt", async () => {
    const h = routing(false);
    h.service.nativeCloudText = null;
    h.browser.mockRejectedValue(new BrowserSendUncertainError({requestId:h.request.requestId,threadId:h.request.threadId,
      outcome:"uncertain",message:"Waiting in the desktop queue",browserQueue:{id:"row",state:"sending"}}));
    h.service.sendSessions = vi.fn().mockResolvedValue(undefined);
    await (h.service.handleWatchPayload as (p: unknown) => Promise<void>).call(h.service,h.request);
    expect(h.browser).toHaveBeenCalledOnce();
    expect(h.send).toHaveBeenCalledWith(expect.objectContaining({kind:"turn.error",deliveryUncertain:true,browserQueueState:"sending"}));
    expect(h.send).not.toHaveBeenCalledWith(expect.objectContaining({kind:"turn.accepted"}));
  });
  function routing(paused = true) {
    const service = Object.create(BridgeService.prototype) as Record<string, unknown>;
    const request = { version: 1, kind: "turn.submit", requestId: randomUUID(), threadId: randomUUID(),
      text: "different reply", effort: "medium", followUpAction: "default" };
    const response = { version: 1, kind: "turn.accepted", requestId: request.requestId, threadId: request.threadId,
      state: "running", nativeTurnId: "native-turn", selectionApplied: false, message: "accepted" };
    const dispatch = vi.fn().mockResolvedValue(response);
    const native = { submit: dispatch, submitSelected: vi.fn(), submitVoice: dispatch, check: vi.fn().mockResolvedValue(response), matchingSettings: vi.fn().mockResolvedValue({model:"gpt-6.1-sol",effort:"high"}) };
    const browser = vi.fn().mockResolvedValue({ outcome: "accepted", nativeTurnId: "browser-turn" });
    const send = vi.fn().mockResolvedValue(undefined);
    Object.assign(service, { nativeCloudText: native, desktopCloud: { owns: () => true, configuredDot: () => false,
      voiceButtonSelection: () => ({model:"GPT-6.1 Sol",effort:"High",sourceId:"source",observedAt:Date.now()}),
      snapshot: () => ({ threadId:request.threadId, cloudModel:"GPT-6.1 Sol", cloudEffort:{label:"High",index:2}, cloudCapabilities:{scope:{threadId:request.threadId,model:"GPT-6.1 Sol"},modelsObservedAt:Date.now(),effortsObservedAt:Date.now()}, browserQueue: paused ? [{ state: "uncertain" }] : [] }), submitText: browser },
      turnReceipts: { get: vi.fn().mockResolvedValue({ response: null }) },
      send, keepChatWatched: vi.fn(), sendChatSnapshot: vi.fn().mockResolvedValue(undefined) });
    const submit = (value: unknown = request) => (service.submitTurn as (p: unknown) => Promise<void>).call(service, value);
    const check = () => (service.replayTurnReceipt as (p: unknown) => Promise<void>).call(service, request);
    return { service, request, response, native, browser, send, submit, check };
  }
  it("does not guess a model when the browser queue is uncertain", async () => {
    const h = routing(); await expect(h.submit()).rejects.toThrow("Choose this chat's model and reasoning level");
    expect(h.native.submit).not.toHaveBeenCalled(); expect(h.browser).not.toHaveBeenCalled();
  });
  it("routes a new explicit recovery choice once, without touching the earlier queue", async () => {
    const h = routing();
    const capability = {revision:"native-recovery:test",scope:{threadId:h.request.threadId,model:"GPT-6.1 Terra"}};
    const cloudSelection = {capability,model:"GPT-6.1 Terra",effort:{value:"high",label:"High",index:2}};
    const selected={model:"GPT-6.1 Terra",effort:"high"};
    const select=vi.fn().mockResolvedValue(selected); h.service.recoveryPicker={selected:select};
    h.native.submitSelected=vi.fn().mockImplementation(async (_req, revalidate)=>{await revalidate();return h.response;});
    await h.submit({...h.request,browserOnly:true,cloudSelection});
    expect(h.native.submitSelected).toHaveBeenCalledOnce(); expect(h.native.submit).not.toHaveBeenCalled();
    expect(h.browser).not.toHaveBeenCalled(); expect(select).toHaveBeenCalledTimes(2);
    expect(h.send).toHaveBeenCalledWith(h.response);
  });
  it("allows an explicit cloud model switch while a Dot voice call is active on another thread, while still blocking a call on the same cloud chat", async () => {
    const h = routing(false);
    const capability = { revision: "native-recovery:test", scope: { threadId: h.request.threadId, model: "GPT-6.1 Terra" } };
    const cloudSelection = { capability, model: "GPT-6.1 Terra", effort: { value: "high", label: "High", index: 2 } };
    const selected = { model: "GPT-6.1 Terra", effort: "high" };
    h.service.recoveryPicker = { selected: vi.fn().mockResolvedValue(selected) };
    h.native.submitSelected = vi.fn().mockImplementation(async (_req, revalidate) => { await revalidate(); return h.response; });
    h.service.liveCallThreadsInstance = new Map([["dot-call", "dot:fa24"]]);
    h.service.nativeDotVoice = { owns: (id: string) => id === "dot-call" };
    await h.submit({ ...h.request, cloudSelection });
    expect(h.native.submitSelected).toHaveBeenCalledOnce();
    expect(h.send).toHaveBeenCalledWith(h.response);

    const sameChat = routing(false);
    const cap2 = { revision: "native-recovery:test", scope: { threadId: sameChat.request.threadId, model: "GPT-6.1 Terra" } };
    const sel2 = { capability: cap2, model: "GPT-6.1 Terra", effort: { value: "high", label: "High", index: 2 } };
    sameChat.service.recoveryPicker = { selected: vi.fn().mockResolvedValue(selected) };
    sameChat.native.submitSelected = vi.fn().mockImplementation(async (_req, revalidate) => { await revalidate(); return sameChat.response; });
    sameChat.service.liveCallThreadsInstance = new Map([["cloud-call", sameChat.request.threadId]]);
    sameChat.service.cloudVoice = { owns: (id: string) => id === "cloud-call" };
    await expect(sameChat.submit({ ...sameChat.request, cloudSelection: sel2 })).rejects.toThrow("Wait until the current call or response ends");
    expect(sameChat.native.submitSelected).not.toHaveBeenCalled();
  });
  it("never dispatches an explicit recovery choice when its settings change before admission", async () => {
    const h = routing(); const capability={revision:"native-recovery:test",scope:{threadId:h.request.threadId,model:"GPT-6.1 Terra"}};
    const cloudSelection={capability,model:"GPT-6.1 Terra",effort:{value:"high",label:"High",index:2}};
    const select=vi.fn().mockResolvedValueOnce({model:"GPT-6.1 Terra",effort:"high"}).mockRejectedValueOnce(new Error("changed"));
    h.service.recoveryPicker={selected:select};
    h.native.submitSelected=vi.fn().mockImplementation(async (_req,revalidate)=>{await revalidate();return h.response;});
    await expect(h.submit({...h.request,browserOnly:true,cloudSelection})).rejects.toThrow("changed");
    expect(h.browser).not.toHaveBeenCalled(); expect(h.send).not.toHaveBeenCalled();
  });
  it("keeps the browser route when the native recovery gate is off", async () => {
    const h = routing(false); h.service.nativeCloudText = null;
    await h.submit(); expect(h.browser).toHaveBeenCalledOnce(); expect(h.native.submit).not.toHaveBeenCalled();
  });
  it("admits a new default text reply natively before a stale healthy browser can make it uncertain", async () => {
    const h = routing(false); await h.submit();
    expect(h.native.submit).toHaveBeenCalledExactlyOnceWith({ requestId: h.request.requestId, threadId: h.request.threadId, text: h.request.text }, {model:"gpt-6.1-sol",effort:"high"}, expect.any(Function));
    expect(h.browser).not.toHaveBeenCalled(); expect(h.send).toHaveBeenCalledWith(h.response);
  });
  it("uses the browser rather than the wrong native default when settings do not match", async () => {
    const h=routing(false); h.native.matchingSettings.mockResolvedValue(null); await h.submit();
    expect(h.native.submit).not.toHaveBeenCalled(); expect(h.browser).toHaveBeenCalledOnce();
  });
  it("stops a default native send if the browser model changes during preparation", async () => {
    const h=routing(false); const desktop=h.service.desktopCloud as {snapshot:()=>Record<string,unknown>};
    h.native.submit.mockImplementation(async (_request,_expected,revalidate)=>{desktop.snapshot=()=>({status:"idle",cloudModel:"changed"}); await revalidate();return h.response;});
    await expect(h.submit()).rejects.toThrow("settings changed"); expect(h.browser).not.toHaveBeenCalled();
  });
  it("never falls back to browser sending after native admission fails or becomes uncertain", async () => {
    for (const error of [new Error("Nothing was sent; draft kept"), new NativeCloudTextUncertain()]) {
      const h = routing(false); h.native.submit.mockRejectedValue(error);
      await expect(h.submit()).rejects.toBe(error);
      expect(h.browser).not.toHaveBeenCalled();
    }
  });
  it("keeps an old browser request on read-only browser checks when no native receipt exists", async () => {
    const h = routing(false); h.native.check.mockResolvedValue(null); await h.check();
    expect(h.native.submit).not.toHaveBeenCalled();
    expect(h.browser).toHaveBeenCalledExactlyOnceWith(h.request.threadId,h.request.requestId,h.request.text,true);
  });
  it("reports an existing queued browser claim without accepting or resending it", async () => {
    const h = routing(false); h.native.check.mockResolvedValue(null);
    h.browser.mockRejectedValue(new BrowserSendUncertainError({requestId:h.request.requestId,threadId:h.request.threadId,
      outcome:"uncertain",message:"Waiting in the desktop queue",browserQueue:{id:"row",state:"queued"}}));
    await h.check();
    expect(h.browser).toHaveBeenCalledExactlyOnceWith(h.request.threadId,h.request.requestId,h.request.text,true);
    expect(h.native.submit).not.toHaveBeenCalled();
    expect(h.send).toHaveBeenCalledWith(expect.objectContaining({kind:"turn.error",deliveryUncertain:true,browserQueueState:"queued"}));
    expect(h.send).not.toHaveBeenCalledWith(expect.objectContaining({kind:"turn.accepted"}));
  });
  it("never migrates an explicit picker request or a Dot reply to native recovery", async () => {
    const h = routing();
    await h.submit({ ...h.request, cloudSelection: { model: "chosen" } });
    expect(h.browser).toHaveBeenCalledOnce(); expect(h.native.submit).not.toHaveBeenCalled();
    const dot = routing(); (dot.service.desktopCloud as { configuredDot: () => boolean }).configuredDot = () => true;
    await dot.submit(); expect(dot.browser).toHaveBeenCalledOnce(); expect(dot.native.submit).not.toHaveBeenCalled();
  });
  it("keeps a confirmed saved review on the browser route even with native recovery enabled", async () => {
    const h = routing(false); await h.submit({ ...h.request, browserOnly: true });
    expect(h.native.submit).not.toHaveBeenCalled();
    expect(h.browser).toHaveBeenCalledExactlyOnceWith(h.request.threadId, h.request.requestId, h.request.text, false, {});
  });
  it("does not pretend a native send implements explicit steer or queue", async () => {
    for (const followUpAction of ["steer", "queue"]) {
      const h=routing(false), cloudSelection={capability:{revision:"native-recovery:test",scope:{threadId:h.request.threadId,model:"GPT-6.1 Terra"}},model:"GPT-6.1 Terra",effort:{value:"high",label:"High",index:2}};
      await expect(h.submit({...h.request,cloudSelection,followUpAction})).rejects.toThrow("Nothing was sent");
      expect(h.native.submitSelected).not.toHaveBeenCalled(); expect(h.browser).not.toHaveBeenCalled();
    }
  });
  it("does not switch routes when a confirmed browser attempt is uncertain", async () => {
    const h = routing(false); h.browser.mockRejectedValue(new Error("Delivery uncertain"));
    await expect(h.submit({ ...h.request, browserOnly: true })).rejects.toThrow("Delivery uncertain");
    expect(h.browser).toHaveBeenCalledOnce(); expect(h.native.submit).not.toHaveBeenCalled();
  });
  it("does not fall back to a different route if the original browser chat is unavailable or a Dot", async () => {
    for (const dot of [false, true]) {
      const h = routing(false);
      (h.service.desktopCloud as { owns: () => boolean }).owns = () => dot;
      (h.service.desktopCloud as { configuredDot: () => boolean }).configuredDot = () => dot;
      await expect(h.submit({ ...h.request, browserOnly: true })).rejects.toThrow("Nothing was sent");
      expect(h.browser).not.toHaveBeenCalled(); expect(h.native.submit).not.toHaveBeenCalled();
    }
  });
  it("checks a saved browser request read-only without checking or submitting it through native recovery", async () => {
    const h = routing(false);
    await (h.service.replayTurnReceipt as (p: unknown) => Promise<void>).call(h.service, { ...h.request, browserOnly: true });
    expect(h.native.check).not.toHaveBeenCalled(); expect(h.native.submit).not.toHaveBeenCalled();
    expect(h.browser).toHaveBeenCalledExactlyOnceWith(h.request.threadId, h.request.requestId, h.request.text, true);
  });
  it("checks native receipts read-only, with no browser dispatch", async () => {
    const h = routing(); await h.check(); expect(h.send).toHaveBeenCalledWith(h.response);
    expect(h.browser).not.toHaveBeenCalled(); expect(h.native.submit).not.toHaveBeenCalled();
  });
  it("keeps an ambiguous native receipt uncertain instead of falling back into the browser", async () => {
    const h = routing(); h.native.check.mockRejectedValue(new NativeCloudTextUncertain()); await h.check();
    expect(h.send).toHaveBeenCalledWith(expect.objectContaining({ kind: "turn.error", deliveryUncertain: true }));
    expect(h.browser).not.toHaveBeenCalled(); expect(h.native.submit).not.toHaveBeenCalled();
  });
  it("recovers a spoken cloud request through the same native gate without browser queue mutation", async () => {
    const h = routing();
    const result = await (h.service.submitCloudVoiceText as (thread: string, id: string, text: string) => Promise<unknown>)
      .call(h.service, h.request.threadId, h.request.requestId, h.request.text);
    expect(h.native.submit).toHaveBeenCalledExactlyOnceWith({ requestId: h.request.requestId, threadId: h.request.threadId, text: h.request.text }, expect.objectContaining({ model: "GPT-6.1 Sol", effort: "high", revalidate: expect.any(Function) }));
    expect(result).toMatchObject({ outcome: "accepted", requestId: h.request.requestId, nativeTurnId: "native-turn" });
    expect(h.browser).not.toHaveBeenCalled();
  });
  it("admits new voice requests natively even before a stale healthy browser reports its failed send", async () => {
    const h = routing(false);
    await (h.service.submitCloudVoiceText as (thread: string, id: string, text: string) => Promise<unknown>)
      .call(h.service, h.request.threadId, h.request.requestId, h.request.text);
    expect(h.native.submit).toHaveBeenCalledExactlyOnceWith({requestId:h.request.requestId,threadId:h.request.threadId,text:h.request.text}, expect.objectContaining({ model: "GPT-6.1 Sol", effort: "high", revalidate: expect.any(Function) }));
    expect(h.browser).not.toHaveBeenCalled();
    const blocked = routing(); blocked.native.submit.mockRejectedValue(new NativeCloudTextUncertain());
    await expect((blocked.service.submitCloudVoiceText as (thread: string, id: string, text: string) => Promise<unknown>)
      .call(blocked.service, blocked.request.threadId, blocked.request.requestId, blocked.request.text)).rejects.toThrow("not confirmed");
    expect(blocked.browser).not.toHaveBeenCalled();
  });
  it("does not supply a stale observed picker to the voice handoff", async () => {
    const h = routing(), desktop = h.service.desktopCloud as {voiceButtonSelection: () => unknown};
    desktop.voiceButtonSelection = () => null;
    await (h.service.submitCloudVoiceText as (thread: string, id: string, text: string) => Promise<unknown>)
      .call(h.service, h.request.threadId, h.request.requestId, h.request.text);
    expect(h.native.submit).toHaveBeenCalledWith(expect.any(Object), undefined);
  });
  it("rejects a changed browser selection before the voice handoff", async () => {
    const h = routing(), desktop = h.service.desktopCloud as {voiceButtonSelection: () => unknown};
    h.native.submit.mockImplementation(async (_request, observed) => {
      desktop.voiceButtonSelection = () => ({model:"changed",effort:"High",sourceId:"source",observedAt:Date.now()});
      await observed.revalidate(); return h.response;
    });
    await expect((h.service.submitCloudVoiceText as (thread: string, id: string, text: string) => Promise<unknown>)
      .call(h.service, h.request.threadId, h.request.requestId, h.request.text)).rejects.toThrow("settings changed");
    expect(h.browser).not.toHaveBeenCalled();
  });
  it("keeps the existing browser route when native recovery is disabled and excludes Dot voice", async()=>{
    const h=routing(false);h.service.nativeCloudText=null;
    await (h.service.submitCloudVoiceText as (thread:string,id:string,text:string)=>Promise<unknown>)
      .call(h.service,h.request.threadId,h.request.requestId,h.request.text);
    expect(h.browser).toHaveBeenCalledExactlyOnceWith(h.request.threadId,h.request.requestId,h.request.text);
    const dot=routing();(dot.service.desktopCloud as {configuredDot:()=>boolean}).configuredDot=()=>true;
    await expect((dot.service.submitCloudVoiceText as (thread:string,id:string,text:string)=>Promise<unknown>)
      .call(dot.service,dot.request.threadId,dot.request.requestId,dot.request.text)).rejects.toThrow("ordinary cloud chat");
    expect(dot.browser).not.toHaveBeenCalled();expect(dot.native.submit).not.toHaveBeenCalled();
  });

  it("keeps new text and spoken requests on recovery after safe queue archival", async () => {
    for (const voice of [false, true]) {
      const h = routing(false);
      const desktop=h.service.desktopCloud as { snapshot: () => Record<string,unknown> }; const prior=desktop.snapshot;
      desktop.snapshot = () => ({ ...prior(), browserQueue: [], savedBrowserDrafts: [{ retired: true }] });
      if (voice) await (h.service.submitCloudVoiceText as (thread: string, id: string, text: string) => Promise<unknown>)
        .call(h.service, h.request.threadId, h.request.requestId, h.request.text);
      else await h.submit();
      expect(h.native.submit).toHaveBeenCalledOnce(); expect(h.browser).not.toHaveBeenCalled();
    }
  });

});
