import { describe, expect, it, vi } from "vitest";
import { randomUUID } from "node:crypto";
import { CloudRecoveryPicker, RECOVERY_REVISION_PREFIX } from "../src/cloud-recovery-picker.js";
import type { ChatSnapshot } from "../src/app-server-client.js";

const now = 1_800_000_000_000, threadId = randomUUID(), sourceId = randomUUID();
const scope = { threadId, host:"chatgpt.com" as const, provider:null, sourceId, model:"GPT-6.1 Terra" };
const cap = { revision:"browser:1", scope, observedAt:now, modelsObservedAt:now, effortsObservedAt:now,
  modelsComplete:true, effortsComplete:false, models:["GPT-6.1 Terra", "GPT-6.1 Sol"],
  efforts:[{value:"extended",label:"Extended",index:3}] };
const base = { threadId, title:"Bark", status:"idle", cloudModel:scope.model, cloudCapabilities:cap,
  cloudEffort:{index:3,label:"Extended"}, browserQueue:[{id:"q",state:"uncertain"}], messages:[], paragraphs:[] } as unknown as ChatSnapshot;
const model = {displayName:scope.model,model:"gpt-6.1-terra",supportedReasoningEfforts:["low","medium","high","xhigh","max","ultra"].map(reasoningEffort=>({reasoningEffort}))};
function fixture(data:unknown = [model], nextCursor:string|null=null) {
  const close=vi.fn(), request=vi.fn().mockResolvedValue({data,nextCursor});
  const picker = new CloudRecoveryPicker(async()=>({request,close}) as never,()=>now);
  return { picker, request, close };
}
describe("same-chat native recovery picker", () => {
  it("advertises Fast only from current catalog tiers and binds it to the capability revision", async () => {
    const fast=fixture([{...model,serviceTiers:[{id:"priority"}]}]);
    const a=(await fast.picker.project(base)).cloudCapabilities!;
    const b=(await fixture().picker.project(base)).cloudCapabilities!;
    expect(a.fastModels).toEqual([scope.model]);expect(b.fastModels).toEqual([]);
    expect(a.revision).not.toBe(b.revision);
  });
  it("advertises catalog efforts, never maps Extended, and validates explicit semantic selection", async () => {
    const f=fixture(), projected=await f.picker.project(base), c=projected.cloudCapabilities!;
    expect(c.revision).toMatch(new RegExp(`^${RECOVERY_REVISION_PREFIX}`));
    expect(c.efforts.map(x=>x.value)).toEqual(["low","medium","high","xhigh","max","ultra"]);
    expect(projected.cloudEffort).toBeUndefined(); expect(f.close).toHaveBeenCalledOnce();
    const high=c.efforts.find(x=>x.value==="high")!;
    await expect(f.picker.selected(base,{capability:{revision:c.revision,scope:c.scope},model:scope.model,effort:high})).resolves.toEqual({model:scope.model,effort:"high"});
    expect(f.request).toHaveBeenCalledOnce();
  });
  it("exposes every unambiguous backend model and verifies that model's own effort list", async () => {
    const second={displayName:"GPT-6.1-Sol",model:"gpt-6.1-sol",supportedReasoningEfforts:[{reasoningEffort:"low"},{reasoningEffort:"high"}]};
    const f=fixture([model,second]), c=(await f.picker.project(base)).cloudCapabilities!;
    expect(c.models).toEqual([scope.model,"GPT-6.1-Sol"]);
    expect(c.modelEfforts?.find(m=>m.model==="GPT-6.1-Sol")?.values).toEqual(["low","high"]);
    const req={capability:{revision:c.revision,scope:c.scope},model:"GPT-6.1-Sol",effort:{value:"high",label:"High",index:1}};
    await expect(f.picker.selected(base,req)).resolves.toEqual({model:"GPT-6.1-Sol",effort:"high"});
    await expect(f.picker.selected(base,{...req,effort:{value:"ultra",label:"Ultra",index:5}})).rejects.toThrow();
  });
  it("binds a uniquely verified Luna browser alias to the actual cloud model", async () => {
    const luna={displayName:"GPT-6-Luna",model:"gpt-6-luna",supportedReasoningEfforts:[{reasoningEffort:"low"},{reasoningEffort:"high"}]};
    const f=fixture([luna]); const browserScope={...scope,model:"GPT-6 Luna"};
    const browser={...base,cloudModel:"GPT-6 Luna",cloudCapabilities:{...cap,scope:browserScope,models:["GPT-6 Luna"]}};
    const projected=await f.picker.project(browser), c=projected.cloudCapabilities!;
    expect(projected.cloudModel).toBe("GPT-6 Luna");expect(c.scope.model).toBe("GPT-6 Luna");
    expect(c.models).toEqual(["GPT-6 Luna"]);
    const request={capability:{revision:c.revision,scope:c.scope},model:"GPT-6 Luna",effort:{value:"high",label:"High",index:1}};
    await expect(f.picker.selected(browser,request)).resolves.toEqual({model:"GPT-6 Luna",effort:"high"});
  });
  it("refuses an ambiguous or nonmatching Luna alias", async () => {
    const luna={displayName:"GPT-6-Luna",model:"gpt-6-luna",supportedReasoningEfforts:[{reasoningEffort:"high"}]};
    const browserScope={...scope,model:"GPT-6 Luna"}; const browser={...base,cloudModel:"GPT-6 Luna",cloudCapabilities:{...cap,scope:browserScope,models:["GPT-6 Luna"]}};
    const ambiguous=fixture([luna,{...luna,displayName:"GPT 6 Luna"}]);expect(await ambiguous.picker.project(browser)).toEqual(browser);
    const wrongId=fixture([{...luna,model:"gpt-6-luna-other"}]);expect(await wrongId.picker.project(browser)).toEqual(browser);
  });
  it("offers real catalog choices in a healthy ordinary cloud chat as well", async () => {
    const f=fixture(), clean={...base,browserQueue:[]}; expect((await f.picker.project(clean)).cloudCapabilities?.efforts.map(e=>e.value)).toContain("high");
  });
  it("keeps projecting native recovery choices when the browser picker observation is older than 60s, while still rejecting unrefreshed sends", async () => {
    const f = fixture([model, { displayName: "GPT-6-Astra", model: "gpt-6-astra", supportedReasoningEfforts: [{ reasoningEffort: "low" }, { reasoningEffort: "medium" }] }]);
    const staleBase = { ...base, cloudCapabilities: { ...cap, modelsObservedAt: now - 61_000, effortsObservedAt: now - 61_000 } };
    const projected = await f.picker.project(staleBase);
    const c = projected.cloudCapabilities!;
    expect(c.revision).toMatch(new RegExp(`^${RECOVERY_REVISION_PREFIX}`));
    expect(c.models).toEqual([scope.model, "GPT-6-Astra"]);
    expect(c.modelsObservedAt).toBe(now - 61_000);
    await expect(f.picker.selected(staleBase, { capability: { revision: c.revision, scope: c.scope }, model: "GPT-6-Astra", effort: { value: "medium", label: "Medium", index: 1 } })).rejects.toThrow("stale");
  });
  it("keeps an admission valid across a multi-second handshake using the admission timestamp", async () => {
    let clock = now;
    const close = vi.fn(), request = vi.fn().mockResolvedValue({ data: [model], nextCursor: null });
    const picker = new CloudRecoveryPicker(async () => ({ request, close }) as never, () => clock);
    const nearExpiryBase = { ...base, cloudCapabilities: { ...cap, modelsObservedAt: now - 58_000, effortsObservedAt: now - 58_000 } };
    const projected = await picker.project(nearExpiryBase);
    const c = projected.cloudCapabilities!;
    const req = { capability: { revision: c.revision, scope: c.scope }, model: scope.model, effort: c.efforts[2]! };
    const verifiedAt = clock;
    await expect(picker.selected(nearExpiryBase, req, verifiedAt)).resolves.toEqual({ model: scope.model, effort: "high" });
    clock = now + 3_500;
    await expect(picker.selected(nearExpiryBase, req, verifiedAt)).resolves.toEqual({ model: scope.model, effort: "high" });
  });
  it("does not advertise when the browser chat is disconnected", async () => {
    const f=fixture(), closed={...base,status:"notLoaded" as const}; expect(await f.picker.project(closed)).toEqual(closed); expect(f.request).not.toHaveBeenCalled();
  });
  it("rejects stale, different-thread, changed-document and fabricated effort selections", async () => {
    const f=fixture(), c=(await f.picker.project(base)).cloudCapabilities!;
    const selected={capability:{revision:c.revision,scope:c.scope},model:scope.model,effort:c.efforts[2]!};
    await expect(f.picker.selected({...base,threadId:randomUUID()},selected)).rejects.toThrow();
    await expect(f.picker.selected({...base,cloudCapabilities:{...cap,modelsObservedAt:now-61_000}},selected)).rejects.toThrow();
    await expect(f.picker.selected({...base,cloudCapabilities:{...cap,scope:{...scope,sourceId:randomUUID()}}},selected)).rejects.toThrow();
    await expect(f.picker.selected(base,{...selected,effort:{...selected.effort,value:"extended"}})).rejects.toThrow();
    await expect(f.picker.selected(base,{...selected,effort:undefined})).rejects.toThrow("Select a model and reasoning level");
  });
  it.each([[ [model,model],null ],[[model],"next"],[[{...model,supportedReasoningEfforts:[{reasoningEffort:"NOT VALID"}]}],null]])
    ("does not advertise ambiguous, partial or unknown catalog data", async (data,cursor) => {
      const f=fixture(data,cursor as string|null); expect(await f.picker.project(base)).toEqual(base);
    });
});
