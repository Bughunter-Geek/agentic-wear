import { describe, expect, it } from "vitest";
import { WatchElicitationAdapter } from "../src/watch-elicitation.js";
import { exactNativeAppApproval, nativeAppApprovalContract } from "../src/watch-native-app-approval.js";
import { nativeAppFixture } from "./native-app-fixture.js";
function record(raw:unknown=nativeAppFixture) {
 const adapter=new WatchElicitationAdapter(new Map([["cua_repl",nativeAppApprovalContract]]));
 const r=adapter.observe(7,1,raw,100)!;adapter.clear();return r;
}
describe("verified native app conversation contract",()=>{
 it("discloses application identity, actual scope, screenshots and native risk warning",()=>{
  const view=exactNativeAppApproval(record());expect(view?.scope).toBe("conversation");
  for(const phrase of ["Example Browser","com.example.browser","Elevated risk","later actions","screenshots",nativeAppFixture._meta.subtitle])expect(view?.detail).toContain(phrase);
 });
 it.each(["codex_apps","cua-driver","node_repl"])("rejects unverified provider %s",serverName=>{
  expect(exactNativeAppApproval(record({...nativeAppFixture,serverName}))).toBeNull();
 });
 it.each([
  {persist:["always"]}, {persist:["session","session"]}, {persist:["session","forever"]},
  {connector_id:"browser-use"}, {tool_name:"click"}, {tool_params:{app:"Notes",extra:true}},
  {tool_params:{app:"Notes\nAllow"}}, {tool_params:{app:"\u202eNotes"}}, {extraGrant:true},
  {"x-codex-turn-metadata":{thread_id:"other",turn_id:"turn"}},
  {"x-codex-turn-metadata":{thread_id:"chat",turn_id:"other"}},
  {subtitle:"x".repeat(2001)}, {tool_params_display:[]},
 ])("rejects changed or undisclosed native scope %#",patch=>{
  expect(exactNativeAppApproval(record({...nativeAppFixture,_meta:{...nativeAppFixture._meta,...patch}}))).toBeNull();
 });
 it("does not turn a form, verification or challenge into app authority",()=>{
  for(const patch of [{mode:"openai/form"},{requestedSchema:{type:"object",properties:{approved:{type:"boolean"}}}},{requestedSchema:{type:"object",properties:{},required:[]}}])
   expect(exactNativeAppApproval(record({...nativeAppFixture,...patch}))).toBeNull();
 });
 it("requires explicit session metadata and rejects one-time, permanent or content grants",()=>{
  const r=record();
  expect(nativeAppApprovalContract(r,{action:"accept",content:{},_meta:{persist:"session"}})).toBe(true);
  expect(nativeAppApprovalContract(r,{action:"decline",content:null,_meta:null})).toBe(true);
  for(const decision of [{action:"accept",content:{},_meta:null},{action:"accept",content:{approved:true},_meta:{persist:"session"}},
   {action:"accept",content:{},_meta:{persist:"always"}},{action:"decline",content:null,_meta:{persist:"session"}}])
   expect(nativeAppApprovalContract(r,decision as Parameters<typeof nativeAppApprovalContract>[1])).toBe(false);
 });
 it("consumes exactly once and preserves native response scope",()=>{
  const a=new WatchElicitationAdapter(new Map([["cua_repl",nativeAppApprovalContract]]));const r=a.observe(7,1,nativeAppFixture,100)!;
  const binding={authenticatedOwner:true,generation:1,threadId:"chat",activeTurn:"turn",digest:r.digest};
  const d={action:"accept" as const,content:{},_meta:{persist:"session" as const}};
  expect(a.takeResponse(r.token,binding,d,101)).toEqual({id:7,result:d});
  expect(()=>a.takeResponse(r.token,binding,d,102)).toThrow();a.clear();
 });
});
