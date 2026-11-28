import {describe,it,expect} from "vitest";
import {cloudHistoryPayloads} from "../src/cloud-history-push.js";
import {CryptoBox,generateBridgeKeyPair} from "../src/crypto-box.js";
import type {ChatSnapshot} from "../src/app-server-client.js";
function snapshot(text="hello"):ChatSnapshot{return {threadId:"dot:lumen",title:"Lumen · Dot",status:"idle",paragraphs:[],
 messages:Array.from({length:20},(_,i)=>({id:`browser:message-${i}`,turnId:`turn-${Math.floor(i/2)}`,role:i%2?"assistant":"user",kind:"message",text,
 phase:i%2?"final_answer":"unknown",approvalId:null,canControl:false,resolved:true}))};}
describe("cloud history delivery",()=>{
 it("sends older inbox history while keeping the inline latest prompt and reply small",()=>{
  const source=snapshot(),{full,inline}=cloudHistoryPayloads(source,123,"request-1");
  expect(full.messages).toHaveLength(20);expect(full.messages[0]?.id).toBe("browser:message-0");
  expect(inline.messages.slice(-2)).toEqual(source.messages.slice(-2));
  expect(full.paragraphs).toEqual([]);expect(inline.generatedAt).toBe(full.generatedAt);
 });
 it("marks only a trimmed inline snapshot as partial",()=>{
  const small={...snapshot(),messages:snapshot().messages.slice(-2)};
  const a=cloudHistoryPayloads(small,1);expect(a.inline).not.toHaveProperty("partial");expect(a.full).not.toHaveProperty("partial");
  const dropped=cloudHistoryPayloads(snapshot("x".repeat(300)),1);
  expect(dropped.inline.messages.length).toBeLessThan(dropped.full.messages.length);expect(dropped.inline.partial).toBe(true);expect(dropped.full).not.toHaveProperty("partial");
  const shortened=cloudHistoryPayloads({...snapshot(),messages:[{...snapshot().messages[0]!,text:"y".repeat(4000)}]},1);
  expect(shortened.inline.messages[0]!.text).not.toBe("y".repeat(4000));expect(shortened.inline.partial).toBe(true);
  expect(shortened.inline.messages[0]?.truncated).toBe(true);
  expect(shortened.inline.messages[0]!.text).not.toContain("continues on desktop");
  expect(shortened.full.messages[0]).not.toHaveProperty("truncated");
 });
 it("fits real encrypted FCM envelopes including multibyte long replies, without altering full history",async()=>{
  const a=await generateBridgeKeyPair(),b=await generateBridgeKeyPair();
  const box=new CryptoBox("pair-test",a.privateKeyMaterial,a.publicKeyBase64,b.publicKeyBase64);
  for(const text of ["short reply","🥹\"\\\n".repeat(650)]){
   const source=snapshot(text),{full,inline}=cloudHistoryPayloads(source,Date.now(),"r".repeat(128));
   const wire=await box.encrypt(inline);
   expect(JSON.stringify(wire).length).toBeLessThanOrEqual(3000);
   expect(inline.messages.at(-1)?.id).toBe("browser:message-19");
   expect(inline.messages.at(-2)?.turnId).toBe(inline.messages.at(-1)?.turnId);
   expect(full.messages.at(-1)?.text).toBe(text);expect(source.messages.at(-1)?.text).toBe(text);
  }
 });
});
it('keeps oversized question choices intact in inbox and never sends truncated controls via push',()=>{
 const source=snapshot();source.messages=[{...source.messages[0]!,role:'assistant',text:'Question',questionItemId:'browser-question:00000000-0000-4000-8000-000000000001',answered:false,
  questions:[{title:'🥹'.repeat(400),options:Array.from({length:4},(_,i)=>String(i)+'x'.repeat(299))}]}];
 const {full,inline}=cloudHistoryPayloads(source,123);
 expect(full.messages[0]?.questions).toEqual(source.messages[0]?.questions);expect(inline.partial).toBe(true);
 expect(inline.messages).toHaveLength(0);expect(Buffer.byteLength(JSON.stringify(inline))).toBeLessThanOrEqual(1900);
});

it("never truncates a native approval into actionable incomplete instructions", () => {
 const source = snapshot();
 source.messages = [{...source.messages[0]!, kind: "permission", approvalId: "approval-1", canControl: true,
  resolved: false, text: "Important command detail ".repeat(300)}];
 const {full,inline} = cloudHistoryPayloads(source,123,"read");
 expect(full.messages).toEqual(source.messages);
 expect(inline.messages).toEqual([]);
 expect(inline.partial).toBe(true);
 expect(inline.historyLoading).toBe(true);
});

 it("keeps an assistant-authored continuation phrase untouched in the full payload",()=>{
  const text="A quoted marker: \n[…continues on desktop]";
  const source={...snapshot(),messages:[{...snapshot().messages[1]!,text}]};
  const {full,inline}=cloudHistoryPayloads(source,123);
  expect(full.messages[0]?.text).toBe(text);
  expect(inline.messages[0]?.text).toBe(text);
  expect(inline.messages[0]).not.toHaveProperty("truncated");
 });

it('keeps a complete native queue in inbox while omitting it from an oversized partial push',async()=>{
 const source=snapshot();source.messages=source.messages.slice(-2);
 source.browserQueue=Array.from({length:16},(_,i)=>({id:`browser-queue:doc:${i}`,text:'😀'.repeat(1000),state:'uncertain' as const}));
 const {full,inline}=cloudHistoryPayloads(source,123,'queue-refresh');
 expect(full.browserQueue).toEqual(source.browserQueue);expect(inline).not.toHaveProperty('browserQueue');
 expect(inline.partial).toBe(true);expect(Buffer.byteLength(JSON.stringify(inline))).toBeLessThanOrEqual(1900);
 const a=await generateBridgeKeyPair(),b=await generateBridgeKeyPair(),box=new CryptoBox('pair-test',a.privateKeyMaterial,a.publicKeyBase64,b.publicKeyBase64);
 expect(JSON.stringify(await box.encrypt(inline)).length).toBeLessThanOrEqual(3000);
 const empty=cloudHistoryPayloads({...source,browserQueue:[]},124);
 expect(empty.inline.browserQueue).toEqual([]);
});

it('keeps the recoverable archive in full history while omitting an oversized inline copy',()=>{
 const source=snapshot();source.savedBrowserDrafts=[{id:'00000000-0000-4000-8000-000000000001',watchRequestId:'old',text:'x'.repeat(4000),delivery:'unconfirmed',retired:true,savedAt:1}];
 const {full,inline}=cloudHistoryPayloads(source,123);
 expect(full.savedBrowserDrafts).toEqual(source.savedBrowserDrafts);expect(inline.savedBrowserDrafts).toBeUndefined();
 expect(inline.partial).toBe(true);expect(Buffer.byteLength(JSON.stringify(inline))).toBeLessThanOrEqual(1900);
});

it("keeps a large native model catalog in inbox while the encrypted preview fits",async()=>{
 const source=snapshot();const values=["low","medium","high","xhigh","max","ultra"];
 const scope={threadId:source.threadId,host:"chatgpt.com" as const,provider:null,sourceId:"00000000-0000-4000-8000-000000000001",model:"Model 0"};
 source.cloudCapabilities={revision:"native-recovery:"+"a".repeat(64),scope,observedAt:1,modelsObservedAt:1,effortsObservedAt:1,modelsComplete:true,effortsComplete:true,
  models:Array.from({length:9},(_,i)=>`Model ${i}`),efforts:values.map((value,index)=>({value,label:value,index})),modelEfforts:Array.from({length:9},(_,i)=>({model:`Model ${i}`,values}))};
 source.cloudModel="Model 0";source.cloudModels=source.cloudCapabilities.models;source.cloudEfforts=values;
 const {full,inline}=cloudHistoryPayloads(source,123,"request");
 expect(full.cloudCapabilities?.modelEfforts).toHaveLength(9);expect(inline.cloudCapabilities).toBeUndefined();expect(inline.cloudModel).toBeUndefined();expect(inline.requestId).toBeUndefined();expect(full.requestId).toBe("request");expect(inline.partial).toBe(true);
 expect(Buffer.byteLength(JSON.stringify(inline))).toBeLessThanOrEqual(1900);
 const a=await generateBridgeKeyPair(),b=await generateBridgeKeyPair(),box=new CryptoBox("pair-test",a.privateKeyMaterial,a.publicKeyBase64,b.publicKeyBase64);
 expect(JSON.stringify(await box.encrypt(inline)).length).toBeLessThanOrEqual(3000);
});


describe("activity history respects the push transport budget",()=>{
 const steps=(count:number)=>Array.from({length:count},(_,i)=>({id:`step-${i}-`+"a".repeat(128),turnId:"turn-"+"b".repeat(128),
  icon:"terminal" as const,title:"🥹".repeat(48),state:"completed" as const}));
 it("carries the running turn's latest three real-size steps in a preview that omits the full list",()=>{
  const real=Array.from({length:48},(_,i)=>({id:`turn-item:provider:claudeAgent:native-item:toolu_${String(i).padStart(24,"0")}`,turnId:i<40?"run-old":"run-new",
   icon:"terminal" as const,title:i===47?"Running Gradle":"Ran Python",state:i===47?"running" as const:"completed" as const}));
  const source={...snapshot("x".repeat(1200)),activitySteps:real};
  const {full,inline}=cloudHistoryPayloads(source,123);
  expect(full.activitySteps).toEqual(real);expect(inline).not.toHaveProperty("activitySteps");
  expect((inline as {activityTail?:unknown[]}).activityTail).toEqual(real.slice(-3));
  expect(Buffer.byteLength(JSON.stringify(inline),"utf8")).toBeLessThanOrEqual(1900);
 });
 it("keeps all48 steps and messages in inbox while omitting only oversized activity preview",async()=>{
  const a=await generateBridgeKeyPair(),b=await generateBridgeKeyPair();
  const box=new CryptoBox("pair-test",a.privateKeyMaterial,a.publicKeyBase64,b.publicKeyBase64);
  for(const messages of [[], snapshot().messages.slice(-2),snapshot("🥹".repeat(1000)).messages]){
   const source={...snapshot(),messages,activitySteps:steps(48),activityHeadline:{icon:"web" as const,title:"Searching the web"}};
   const before=JSON.stringify(source);const {full,inline}=cloudHistoryPayloads(source,123,"request");
   expect(full.activitySteps).toEqual(source.activitySteps);expect(full.messages).toEqual(source.messages);
   expect(inline.activitySteps).toBeUndefined();expect(inline).not.toHaveProperty("activitySteps");
   // Oversized steps: a tail rides along only when it fits; it is then exactly the newest turn's last three.
   const tail=(inline as {activityTail?:unknown[]}).activityTail;
   if(tail!==undefined)expect(tail).toEqual(source.activitySteps.filter(s=>s.turnId===source.activitySteps.at(-1)!.turnId).slice(-3));
   expect(inline.partial).toBe(true);expect(inline.activityHeadline).toEqual(source.activityHeadline);
   expect(Buffer.byteLength(JSON.stringify(inline))).toBeLessThanOrEqual(1900);
   expect(JSON.stringify(await box.encrypt(inline)).length).toBeLessThanOrEqual(3000);
   expect(JSON.stringify(source)).toBe(before);
  }
 });
 it("does not omit small histories or explicit empty clearing observations",()=>{
  for(const activitySteps of [[],[{id:"s",turnId:"t",icon:"terminal" as const,title:"Ran Python",state:"completed" as const}]]){
   const source={...snapshot(),messages:[],activitySteps};const {full,inline}=cloudHistoryPayloads(source,123);
   expect(inline.activitySteps).toEqual(activitySteps);expect(inline).not.toHaveProperty("partial");expect(full.activitySteps).toEqual(activitySteps);
  }
 });
 it("preserves draft queue and permission controls in full history alongside large activity",()=>{
  const source={...snapshot(),activitySteps:steps(48),browserQueue:[{id:"uncertain",text:"keep",state:"uncertain" as const}],
   savedBrowserDrafts:[{id:"draft",watchRequestId:"old",text:"keep draft",delivery:"unconfirmed" as const,retired:true,savedAt:1}]};
  source.messages=[{...source.messages[0]!,kind:"permission",approvalId:"permission",canControl:true,resolved:false,text:"Full instruction ".repeat(300)}];
  const {full,inline}=cloudHistoryPayloads(source,123);
  expect(full.messages).toEqual(source.messages);expect(full.browserQueue).toEqual(source.browserQueue);expect(full.savedBrowserDrafts).toEqual(source.savedBrowserDrafts);
  expect(full.activitySteps).toEqual(source.activitySteps);expect(inline.messages).toEqual([]);expect(inline.historyLoading).toBe(true);
  expect(Buffer.byteLength(JSON.stringify(inline))).toBeLessThanOrEqual(1900);
 });
});
