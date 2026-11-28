import { describe, it, expect, vi } from "vitest";
import { BridgeService } from "../src/bridge-service.js";
import { CryptoBox, generateBridgeKeyPair } from "../src/crypto-box.js";
import type { ChatSnapshot } from "../src/app-server-client.js";

const threadId = "01a14f74-dbdd-75a1-a92f-dcb6c761f8de";
function snapshot(text = "A short reply"): ChatSnapshot {
  return { threadId, title: "Request approval for decline test", status: "idle", paragraphs: [],
    messages: Array.from({length: 8}, (_, i) => ({ id: `m${i}`, turnId: `t${Math.floor(i/2)}`,
      role: i % 2 ? "assistant" : "user", kind: "message", text, phase: "final_answer",
      approvalId: null, canControl: false, resolved: true })) };
}
function fixture(initial: ChatSnapshot) {
  let current = initial;
  const service = Object.create(BridgeService.prototype) as Record<string, unknown>;
  Object.assign(service, {
    desktopCloud: { owns: () => false }, cloudTextRoute: async () => null,
    liveVoice: { owns: () => false },
    appServer: { sharedServerEnabled: false, chatSnapshot: async () => current },
    cloudHistorySignatures: new Map(), cloudInlineLastAt: new Map(), cloudInlineTimers: new Map(), cloudTerminalAt: new Map(),
    watchedThreadId: threadId, watchExpiresAt: Date.now() + 90_000,
  });
  return { service, update: (value: ChatSnapshot) => { current = value; },
    push: (requestId?: string) => (service.sendChatSnapshot as (id: string, requestId?: string) => Promise<void>).call(service, threadId, requestId) };
}
describe("native history survives a broken Watch inbox DNS route", () => {
  it("delivers a correlated encrypted preview and preserves the full history in the inbox", async () => {
    const source = snapshot("🥹 A complete native reply. ".repeat(200));
    const f = fixture(source), a = await generateBridgeKeyPair(), b = await generateBridgeKeyPair();
    const bridge = new CryptoBox("pair-test", a.privateKeyMaterial, a.publicKeyBase64, b.publicKeyBase64);
    const encrypted = vi.spyOn(bridge, "encrypt");
    const delivered: Array<{payload: Record<string, unknown>; wake?: boolean; chars: number}> = [];
    Object.assign(f.service, { crypto: bridge, relay: { sendToWatch: async (envelope: Parameters<CryptoBox["decrypt"]>[0] & {wake?: boolean}) => {
      delivered.push({ payload: encrypted.mock.calls.at(-1)![0], wake: envelope.wake,
        chars: JSON.stringify(envelope).length });
    } } });
    await f.push("read-on-watch");
    expect(delivered).toHaveLength(2);
    expect(delivered[0]?.wake).not.toBe(false);
    expect(delivered[0]?.chars).toBeLessThanOrEqual(3000);
    expect(delivered[0]?.payload).toMatchObject({ kind: "chat.snapshot", threadId, requestId: "read-on-watch", partial: true });
    expect((delivered[0]!.payload.messages as Array<{id:string}>).at(-1)?.id).toBe("m7");
    expect(delivered[1]?.wake).toBe(false);
    expect(delivered[1]?.payload.messages).toEqual(source.messages);
    expect(delivered[1]?.payload.requestId).toBe("read-on-watch");
  });
  it("pushes the complete small conversation without needing any inbox fetch", async () => {
    const source = {...snapshot(), messages: snapshot().messages.slice(-2)};
    const f = fixture(source), send = vi.fn(async (_payload: unknown, _reason?: string) => undefined);
    f.service.send = send;
    await f.push("read-small");
    expect(send).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({ messages: source.messages, requestId: "read-small" }), "request");
    expect(send.mock.calls[0]?.[0]).not.toHaveProperty("partial");
  });
  it("coalesces native stream pushes and delivers the latest trailing update only while watched", async () => {
    vi.useFakeTimers(); vi.setSystemTime(1_000_000);
    try {
      const f = fixture(snapshot()), send = vi.fn(async (_payload: unknown, _reason?: string) => undefined); f.service.send = send;
      await f.push("read");
      f.update(snapshot("Latest final reply")); await f.push();
      expect(send.mock.calls.filter(c => c[1] !== undefined)).toHaveLength(1);
      await vi.advanceTimersByTimeAsync(3000);
      const pushed = send.mock.calls.filter(c => c[1] !== undefined);
      expect(pushed).toHaveLength(2);
      expect(pushed[1]?.[0]).toMatchObject({ messages: expect.arrayContaining([expect.objectContaining({text: "Latest final reply"})]) });
      f.service.watchExpiresAt = 0; await f.push(); await vi.advanceTimersByTimeAsync(3000);
      expect(send.mock.calls.filter(c => c[1] !== undefined)).toHaveLength(2);
    } finally { vi.useRealTimers(); }
  });
});


it("delivers an oversized activity history through native and cloud routes instead of rejecting the refresh",async()=>{
 for(const cloud of [false,true]){
  const source={...snapshot(),activitySteps:Array.from({length:48},(_,i)=>({id:`step${i}`,turnId:"turn",icon:"terminal" as const,title:"Ran Python",state:"completed" as const}))};
  const f=fixture(source);if(cloud)Object.assign(f.service,{desktopCloud:{owns:()=>true},cloudChatSnapshot:async()=>source});
  const a=await generateBridgeKeyPair(),b=await generateBridgeKeyPair();
  const box=new CryptoBox("pair-test",a.privateKeyMaterial,a.publicKeyBase64,b.publicKeyBase64);
  const encrypted=vi.spyOn(box,"encrypt"),delivered:Array<{payload:Record<string,unknown>;wake?:boolean;chars:number}>=[];
  Object.assign(f.service,{crypto:box,relay:{sendToWatch:async(envelope:Parameters<CryptoBox["decrypt"]>[0]&{wake?:boolean})=>{
   delivered.push({payload:encrypted.mock.calls.at(-1)![0],wake:envelope.wake,chars:JSON.stringify(envelope).length});
  }}});
  await f.push("read-activity");
  expect(delivered).toHaveLength(2);expect(delivered[0]?.chars).toBeLessThanOrEqual(3000);
  expect(delivered[0]?.payload).toMatchObject({requestId:"read-activity",partial:true});
  expect(delivered[0]?.payload).not.toHaveProperty("activitySteps");
  expect(delivered[1]?.wake).toBe(false);expect(delivered[1]?.payload.activitySteps).toEqual(source.activitySteps);
  expect(delivered[1]?.payload.messages).toEqual(source.messages);
 }
});
