import { afterEach, describe, expect, it } from "vitest";
import { chmodSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync, symlinkSync } from "node:fs";
import { join } from "node:path";
import { tmpdir } from "node:os";
import { SharedApprovalLedger, sharedAccountBinding, sharedSocketIdentity } from "../src/shared-approval-authority.js";
import { WatchElicitationAdapter } from "../src/watch-elicitation.js";
import { mcpToolConfirmationContract } from "../src/watch-mcp-tool-approval.js";
const directories: string[]=[];
function directory(){const d=mkdtempSync(join(tmpdir(),"aw-shared-test-"));chmodSync(d,0o700);directories.push(d);return d;}
export const fixtureRequest={serverName:"cua-driver",mode:"form",threadId:"chat",turnId:"turn",message:'Allow no-action fixture?',
 requestedSchema:{type:"object",properties:{}},_meta:{codex_approval_kind:"mcp_tool_call",tool_params:{fixture:true}}};
afterEach(()=>{for(const d of directories.splice(0))rmSync(d,{recursive:true,force:true});});
describe("shared approval durable authority",()=>{
 it("requires stable workspace metadata and does not use email as identity",()=>{
  const account={account:{type:"chatgpt",email:"fixture@example.invalid"},workspaceRouting:{chatgptAccountId:"fixture",backendOrigin:"fixture",accountRoutingOverride:"NO_CONSTRAINT"}};
  expect(sharedAccountBinding(account)).toMatch(/^[a-f0-9]{64}$/u);
  expect(sharedAccountBinding({...account,account:{...account.account,email:"changed@example.invalid"}})).toBe(sharedAccountBinding(account));
  expect(()=>sharedAccountBinding({account:account.account})).toThrow(/binding/);
  expect(()=>sharedAccountBinding({...account,account:{type:"apiKey"}})).toThrow(/binding/);
 });
 it("keeps first expiry across restart and consumes durably before any resend",()=>{
  const path=join(directory(),"ledger");const adapter=new WatchElicitationAdapter();
  const r=adapter.observe(1,1,fixtureRequest,100)!;const scope=["server","pair","account"];
  const first=new SharedApprovalLedger(path).claim(scope,r,100)!;
  const next=new SharedApprovalLedger(path);expect(next.claim(scope,{...r,expiresAt:999999},200)).toEqual(first);
  expect(next.claim(scope,{...r,digest:"0".repeat(64)},200)).toBeNull();
  next.consume(first.key,r.digest,200);
  expect(new SharedApprovalLedger(path).claim(scope,r,201)).toBeNull();
  expect(()=>next.consume(first.key,r.digest,201)).toThrow(/answered/);
  expect(readFileSync(path,"utf8")).not.toContain("cua-driver");adapter.clear();
 });
 it("fails closed for expiry and separates pairing/account/socket incarnations",()=>{
  const l=new SharedApprovalLedger(join(directory(),"ledger"));const a=new WatchElicitationAdapter();const r=a.observe(1,1,fixtureRequest,100)!;
  const first=l.claim(["server","pair","account"],r,100)!;
  expect(l.claim(["server","pair","account"],r,120100)).toBeNull();
  for(const scope of [["new-server","pair","account"],["server","new-pair","account"],["server","pair","new-account"]])expect(l.claim(scope,r,200)?.key).not.toBe(first.key);
  a.clear();
 });
 it("latches storage failure, including when an in-memory claim was mutated",()=>{
  const d=directory();const l=new SharedApprovalLedger(join(d,"ledger"));const a=new WatchElicitationAdapter();const r=a.observe(1,1,fixtureRequest,100)!;
  // Force atomic rename to fail after the entry is mutated, not before the transaction.
  const internals=l as unknown as {persist():void}; const persist=internals.persist.bind(l);
  internals.persist=()=>{mkdirSync(join(d,"ledger"));persist();};
  expect(()=>l.claim(["scope"],r,100)).toThrow();rmSync(join(d,"ledger"),{recursive:true});
  expect(()=>l.claim(["scope"],r,101)).toThrow(/unavailable/);a.clear();
 });
 it("does not resend through a second ledger instance with an old in-memory snapshot",()=>{
  const path=join(directory(),"ledger"),first=new SharedApprovalLedger(path),second=new SharedApprovalLedger(path);
  const adapter=new WatchElicitationAdapter(),r=adapter.observe(1,1,fixtureRequest,100)!;
  const claim=first.claim(["scope"],r,100)!;expect(second.claim(["scope"],r,101)).toEqual(claim);
  first.consume(claim.key,r.digest,102);expect(()=>second.consume(claim.key,r.digest,103)).toThrow(/answered/);
  writeFileSync(`${path}.lock`, "",{mode:0o600});expect(()=>first.claim(["other"],r,104)).toThrow();adapter.clear();
 });
 it("rejects non-private, symlinked and non-socket endpoints and ledgers",()=>{
  const d=directory(),p=join(d,"file");writeFileSync(p,"{}",{mode:0o600});
  expect(()=>sharedSocketIdentity(p)).toThrow(/socket/);
  symlinkSync(p,join(d,"link"));expect(()=>new SharedApprovalLedger(join(d,"link"))).toThrow(/permissions/);
  chmodSync(p,0o644);expect(()=>new SharedApprovalLedger(p)).toThrow(/permissions/);
 });
});
describe("shared exact request replay",()=>{
 it("retains token and expiry only for identical, unanswered shared replay",()=>{
  const a=new WatchElicitationAdapter(new Map([["cua-driver",mcpToolConfirmationContract]]));
  const r=a.observe(1,1,fixtureRequest,100)!;
  expect(a.observe(1,1,fixtureRequest,200,true)).toEqual(r);
  a.limitExpiry(r.token,900);expect(a.observe(1,1,fixtureRequest,201,true)?.expiresAt).toBe(900);
  a.takeResponse(r.token,{authenticatedOwner:true,generation:1,threadId:"chat",activeTurn:"turn",digest:r.digest},{action:"decline",content:null},300);
  expect(a.observe(1,1,fixtureRequest,400,true)).toBeNull();a.clear();
 });
 it("revokes altered replay and preserves strict duplicate handling in private mode",()=>{
  for(const shared of [false,true]){
   const a=new WatchElicitationAdapter();const r=a.observe(1,1,fixtureRequest,100)!;
   expect(a.observe(1,1,shared?{...fixtureRequest,message:"changed"}:fixtureRequest,200,shared)).toBeNull();
   expect(a.has(r.token,200)).toBe(false);a.clear();
  }
 });
});

it("accepts a new approval after 2,000 receipts and never reopens it across restart", () => {
  const path = join(directory(), "ledger");
  const adapter = new WatchElicitationAdapter();
  const r = adapter.observe(1, 1, fixtureRequest, 100)!;
  const entries = Object.fromEntries(Array.from({ length: 2000 }, (_, i) => [
    i.toString(16).padStart(64, "0"), { digest: r.digest, expiresAt: 50, consumed: true },
  ]));
  writeFileSync(path, JSON.stringify({ version: 1, entries }), { mode: 0o600 });
  const first = new SharedApprovalLedger(path).claim(["overflow"], r, 100)!;
  const next = new SharedApprovalLedger(path);
  expect(next.claim(["overflow"], { ...r, expiresAt: r.expiresAt + 100 }, 101)).toEqual(first);
  expect(() => next.consume(first.key, "0".repeat(64), 101)).toThrow();
  next.consume(first.key, r.digest, 102);
  expect(new SharedApprovalLedger(path).claim(["overflow"], r, 103)).toBeNull();
  expect(() => next.consume(first.key, r.digest, 104)).toThrow();
  adapter.clear();
});
