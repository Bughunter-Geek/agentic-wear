import { nativeAppFixture } from "./native-app-fixture.js";
import { afterEach, describe, expect, it, vi } from "vitest";
import { chmodSync, mkdtempSync, rmSync } from "node:fs";
import { join } from "node:path";
import { tmpdir } from "node:os";
import { AppServerClient, type ApprovalEvent } from "../src/app-server-client.js";
import { BridgeService } from "../src/bridge-service.js";
import { SharedApprovalLedger } from "../src/shared-approval-authority.js";
type Rpc={id?:string|number;method?:string;params?:Record<string,unknown>;result?:unknown};
type Internal={handleLine(line:string):Promise<void>;write(r:Rpc):void;failAll(e:Error):void;
 sharedIdentity:string;sharedLedger:SharedApprovalLedger;approvals:Map<string,{expiresAt:number}>;
 controlledTurnIds:Map<string,string>;approvalTurnOwners:Map<string,string>;releaseThread(t:string):Promise<boolean>};
const fixture={serverName:"cua-driver",mode:"form",threadId:"chat",turnId:"turn",message:"Allow the no-action fixture?",
 requestedSchema:{type:"object",properties:{}},_meta:{codex_approval_kind:"mcp_tool_call",tool_params:{fixture:true}}};
const cleanups:(()=>void)[]=[];
function host(){
 const dir=mkdtempSync(join(tmpdir(),"aw-shared-client-"));chmodSync(dir,0o700);
 const writes:Rpc[]=[],events:ApprovalEvent[]=[],errors:unknown[]=[];
 const c=new AppServerClient(new Set(),async()=>{},async e=>{events.push(e);},()=>{},undefined,undefined,null,undefined,
  {socketPath:join(dir,"socket"),ledgerPath:join(dir,"ledger"),pairingBinding:"fixture-pair"});
 const i=c as unknown as Internal;i.sharedIdentity="fixture-socket";i.sharedLedger=new SharedApprovalLedger(join(dir,"ledger"));
 const state={account:{account:{type:"chatgpt"},workspaceRouting:{chatgptAccountId:"fixture-account",backendOrigin:"fixture",accountRoutingOverride:"NO_CONSTRAINT"}},turn:"turn",status:"inProgress",hold:new Set<string>(),held:new Map<string,Rpc>()};
 const send=(r:Rpc)=>i.handleLine(JSON.stringify(r));const reply=(r:Rpc,result:unknown)=>send({id:r.id,result});
 i.write=r=>{writes.push(r);if(!r.method)return;if(state.hold.has(r.method)){state.held.set(r.method,r);return;}
  let result:unknown;
  switch(r.method){
   case "account/read":result=state.account;break;
   case "thread/resume":result={thread:{id:r.params?.threadId,name:"Fixture",preview:"Fixture",updatedAt:1,status:{type:"idle"}}};break;
   case "thread/turns/list":result={data:[{id:state.turn,status:state.status}],nextCursor:null,backwardsCursor:null};break;
   case "thread/unsubscribe":result={status:"unsubscribed"};break;
   default:throw new Error(`Unexpected RPC ${r.method}`);
  }
  void reply(r,result).catch(e=>errors.push(e));
 };
 cleanups.push(()=>{i.failAll(new Error("fixture end"));rmSync(dir,{recursive:true,force:true});expect(errors).toEqual([]);});
 return {c,i,state,writes,events,send,reply,request:(patch={},id:string|number=71)=>send({id,method:"mcpServer/elicitation/request",params:{...fixture,...patch}}),token:()=>[...i.approvals.keys()][0]!};
}
afterEach(()=>{for(const cleanup of cleanups.splice(0))cleanup();vi.useRealTimers();vi.unstubAllEnvs();});
describe("shared server selected-chat authority",()=>{
 it("revokes outstanding controls when relay pairing identity changes",async()=>{
  const f=host();await f.c.watchSharedThread("chat");await f.request();const token=f.token();
  const service=Object.create(BridgeService.prototype) as {appServer:AppServerClient;config:{watchPublicKey:string};assertWatchPublicKey(key:string):void};
  service.appServer=f.c;service.config={watchPublicKey:"paired-fixture"};
  expect(()=>service.assertWatchPublicKey("another-watch")).toThrow(/pairing/);
  expect(()=>f.c.respondToApproval(token,"decline","chat")).toThrow();
 });
 it("retires Watch controls when the desktop resolves the same request",async()=>{
  const f=host();await f.c.watchSharedThread("chat");await f.request();const token=f.token();
  await f.send({method:"serverRequest/resolved",params:{threadId:"chat",requestId:71}});
  expect(()=>f.c.respondToApproval(token,"decline","chat")).toThrow();
  expect(f.writes.some(r=>r.id===71)).toBe(false);
 });
 it("revokes the previous local selection immediately when the Watch switches to a cloud chat",async()=>{
  const f=host();await f.c.watchSharedThread("chat");await f.request();const token=f.token();
  const service=Object.create(BridgeService.prototype) as {appServer:AppServerClient;watchedThreadId:string;keepChatWatched(id:string):void};
  service.appServer=f.c;service.watchedThreadId="chat";service.keepChatWatched("cloud-chat");
  expect(()=>f.c.respondToApproval(token,"decline","chat")).toThrow();
 });
 it("answers a desktop-started request once and waits for authoritative resolution",async()=>{
  const f=host();await f.c.watchSharedThread("chat");await f.request();const token=f.token();
  expect(token).toBeTruthy();expect(f.i.controlledTurnIds.size).toBe(0);expect(f.i.approvalTurnOwners.size).toBe(0);
  const result=f.c.respondToApproval(token,"decline","chat");expect(f.writes.filter(r=>r.id===71)).toEqual([{id:71,result:{action:"decline",content:null,_meta:null}}]);
  expect(f.c.respondToApproval(token,"decline","chat")).toBe(result);
  await f.send({method:"serverRequest/resolved",params:{threadId:"chat",requestId:71}});
  expect(await result).toBe("resolved");expect(f.writes.filter(r=>r.id===71)).toHaveLength(1);
 });
 it("makes unselected, wrong-turn and arbitrary-form requests display-only",async()=>{
  const f=host();await f.request();expect(f.i.approvals.size).toBe(0);
  await f.c.watchSharedThread("chat");await f.request({turnId:"other"},72);
  await f.request({requestedSchema:{type:"object",properties:{grant:{type:"boolean"}}}},73);
  expect(f.i.approvals.size).toBe(0);expect(f.events.every(e=>e.canControl===false)).toBe(true);
 });
 it("waits for the resume acknowledgement before enabling an early replay",async()=>{
  const f=host();f.state.hold.add("thread/resume");const selected=f.c.watchSharedThread("chat");
  await vi.waitFor(()=>expect(f.state.held.has("thread/resume")).toBe(true));
  const delivered=f.request();await Promise.resolve();expect(f.i.approvals.size).toBe(0);
  await f.reply(f.state.held.get("thread/resume")!,{thread:{id:"chat",preview:"Fixture",updatedAt:1,status:{type:"idle"}}});
  await selected;await delivered;expect(f.i.approvals.size).toBe(1);
 });
 it("revokes on unwatch and restores only the identical token with its original expiry",async()=>{
  const f=host();await f.c.watchSharedThread("chat");await f.request();const token=f.token(),expiry=f.i.approvals.get(token)!.expiresAt;
  await f.c.unwatchSharedThread("chat");expect(()=>f.c.respondToApproval(token,"decline","chat")).toThrow();
  await f.c.watchSharedThread("chat");await f.request();expect(f.token()).toBe(token);expect(f.i.approvals.get(token)?.expiresAt).toBe(expiry);
 });
 it("revokes on lease expiry, account change and replacement turn",async()=>{
  vi.useFakeTimers();const f=host();await f.c.watchSharedThread("chat",100);await f.request();const token=f.token();
  await vi.advanceTimersByTimeAsync(101);expect(()=>f.c.respondToApproval(token,"decline","chat")).toThrow();
  await f.c.watchSharedThread("chat");await f.request({},72);const next=f.token();
  await f.send({method:"turn/started",params:{threadId:"chat",turn:{id:"new-turn",status:"inProgress"}}});
  expect(()=>f.c.respondToApproval(next,"decline","chat")).toThrow();
  f.state.turn="new-turn";await f.request({turnId:"new-turn"},73);const last=f.token();
  await f.send({method:"account/updated",params:{}});expect(()=>f.c.respondToApproval(last,"decline","chat")).toThrow();
 });
 it("ignores desktop dynamic tool calls and retains a selected subscription after terminal release",async()=>{
  const f=host();await f.c.watchSharedThread("chat");await f.send({id:90,method:"item/tool/call",params:{threadId:"chat",tool:"fixture"}});
  expect(f.writes.some(r=>r.id===90)).toBe(false);
  await f.request();const token=f.token();
  await f.i.releaseThread("chat");expect(f.writes.some(r=>r.method==="thread/unsubscribe")).toBe(false);
  expect(f.i.approvals.has(token)).toBe(true);
 });
 it("does not mint controls if a new turn starts while the live-turn read is pending",async()=>{
  const f=host();await f.c.watchSharedThread("chat");f.state.hold.add("thread/turns/list");const delivered=f.request();
  await vi.waitFor(()=>expect(f.state.held.has("thread/turns/list")).toBe(true));
  await f.send({method:"turn/started",params:{threadId:"chat",turn:{id:"new-turn",status:"inProgress"}}});
  await f.reply(f.state.held.get("thread/turns/list")!,{data:[{id:"turn",status:"inProgress"}],nextCursor:null,backwardsCursor:null});
  await delivered;expect(f.i.approvals.size).toBe(0);
 });
 it("fails closed rather than starting stdio when the shared socket is missing",async()=>{
  const f=host();await expect(f.c.connect()).rejects.toThrow();await expect(f.c.connect("stdio")).rejects.toThrow(/fall back/);
 });
});


describe("native app approval through selected shared connection",()=>{
 it("requires activation and a scope-aware Watch before exposing native controls",async()=>{
  const f=host();await f.c.watchSharedThread("chat",90_000,true);await f.request(nativeAppFixture);expect(f.token()).toBeUndefined();
  vi.stubEnv("AGENTIC_WEAR_NATIVE_APP_APPROVALS","1");
  await f.c.watchSharedThread("chat",90_000,false);await f.request(nativeAppFixture,72);expect(f.token()).toBeUndefined();
  await f.c.watchSharedThread("chat",90_000,true);await f.request(nativeAppFixture,73);expect(f.token()).toBeTruthy();
  expect(f.events.every(e=>!e.canControl)).toBe(true); // Legacy alert quick action remains read-only.
 });
 it.each(["accept","decline"] as const)("sends native %s once with exact scope and authoritative acknowledgement",async decision=>{
  vi.stubEnv("AGENTIC_WEAR_NATIVE_APP_APPROVALS","1");const f=host();await f.c.watchSharedThread("chat",90_000,true);await f.request(nativeAppFixture);const token=f.token();
  expect(()=>f.c.respondToApproval(token,decision,"chat")).toThrow(/scope/);
  expect(f.writes.some(r=>r.id===71)).toBe(false);
  const result=f.c.respondToApproval(token,decision,"chat","conversation");
  expect(f.writes.filter(r=>r.id===71)).toEqual([{id:71,result:{action:decision,content:decision==="accept"?{}:null,_meta:decision==="accept"?{persist:"session"}:null}}]);
  expect(f.c.respondToApproval(token,decision,"chat","conversation")).toBe(result);
  expect(()=>f.c.respondToApproval(token,decision,"chat")).toThrow();
  await f.send({method:"serverRequest/resolved",params:{threadId:"chat",requestId:71}});expect(await result).toBe("resolved");
 });
 it("revokes a native request when a legacy Watch renews the subscription",async()=>{
  vi.stubEnv("AGENTIC_WEAR_NATIVE_APP_APPROVALS","1");const f=host();await f.c.watchSharedThread("chat",90_000,true);await f.request(nativeAppFixture);const token=f.token();
  await f.c.watchSharedThread("chat",90_000,false);
  expect(()=>f.c.respondToApproval(token,"accept","chat","conversation")).toThrow();expect(f.writes.some(r=>r.id===71)).toBe(false);
 });
 it("rejects native scope on an ordinary one-request tool approval",async()=>{
  const f=host();await f.c.watchSharedThread("chat");await f.request();
  expect(()=>f.c.respondToApproval(f.token(),"accept","chat","conversation")).toThrow(/scope/);expect(f.writes.some(r=>r.id===71)).toBe(false);
 });
});
