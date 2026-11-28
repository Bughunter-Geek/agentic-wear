import { describe,expect,it,vi } from "vitest";
import { WatchElicitationAdapter } from "../src/watch-elicitation.js";
const raw={serverName:"fixture-form",threadId:"chat",turnId:"turn",mode:"form",message:"Choose a colour",
  requestedSchema:{type:"object",properties:{colour:{type:"string",enum:["blue","green"]}},required:["colour"]},_meta:{unknown:{kept:true}}};
const verified = () => new WatchElicitationAdapter(new Map([["fixture-form",(r,d)=>
  JSON.stringify(r.payload.requestedSchema)===JSON.stringify(raw.requestedSchema) &&
  (d.action!=="accept" ? d.content===null : JSON.stringify(d.content)==='{"colour":"blue"}')]]));
const binding=(digest:string)=>({authenticatedOwner:true,generation:1,threadId:"chat",activeTurn:"turn",digest});
describe("separate structured elicitation adapter",()=>{
  it("preserves optional turn, typed request identity, schema and arbitrary metadata",()=>{
    const a=new WatchElicitationAdapter();const r=a.observe("7",1,{...raw,turnId:null},0)!;
    expect(r.rpcId).toBe("7");expect(r.turnId).toBeNull();expect(r.payload).toEqual({...raw,turnId:null});
  });
  it("never infers response authority from native-looking text or metadata",()=>{
    const a=new WatchElicitationAdapter();const r=a.observe(7,1,{...raw,message:"Allow computer use to use Claude",_meta:{codex_approval_kind:"app"}},0)!;
    expect(()=>a.takeResponse(r.token,binding(r.digest),{action:"accept",content:{}},1)).toThrow("not verified");
  });
  it.each(["accept","decline","cancel"] as const)("constructs a single exact %s response only under an explicitly verified test contract",action=>{
    const a=verified(),r=a.observe(7,1,raw,0)!;const d={action,content:action==="accept"?{colour:"blue"}:null};
    expect(a.takeResponse(r.token,binding(r.digest),d,1)).toEqual({id:7,result:d});
    expect(()=>a.takeResponse(r.token,binding(r.digest),d,2)).toThrow();
  });
  it("rejects schema mismatch and mismatched authentication, connection, thread, turn or digest",()=>{
    const a=verified(),r=a.observe(7,1,raw,0)!;const d={action:"accept" as const,content:{colour:"blue"}};
    for(const patch of [{authenticatedOwner:false},{generation:2},{threadId:"elsewhere"},{activeTurn:"next"},{digest:"changed"}])
      expect(()=>a.takeResponse(r.token,{...binding(r.digest),...patch},d,1)).toThrow();
    expect(()=>a.takeResponse(r.token,binding(r.digest),{...d,content:{colour:"red"}},1)).toThrow();
  });
  it("revokes on changed payload, expiration, resolution and disconnect",()=>{
    for(const mode of ["change","expiry","resolved","disconnect"]){const a=verified(),r=a.observe(7,1,raw,0)!;
      if(mode==="change")a.observe(7,1,{...raw,requestedSchema:null},1);
      if(mode==="resolved")a.resolve(1,7,"chat");if(mode==="disconnect")a.clear();
      expect(()=>a.takeResponse(r.token,binding(r.digest),{action:"decline",content:null},mode==="expiry"?120000:2)).toThrow();}
  });
  it("expiry removes response authority but retains identity until authoritative resolution",()=>{
    const cleared=vi.fn(); const a=new WatchElicitationAdapter(new Map(),cleared);
    const r=a.observe(7,1,raw,0)!;
    expect(a.has(r.token,120000)).toBe(false);
    expect(cleared.mock.calls).toEqual([[r.token,"expired"]]);
    expect(()=>a.takeResponse(r.token,binding(r.digest),{action:"decline",content:null},120001)).toThrow();
    expect(a.resolve(1,7,"chat")).toEqual([r.token]);
    expect(cleared.mock.calls).toEqual([[r.token,"expired"],[r.token,"resolved"]]);
    expect(a.resolve(1,7,"chat")).toEqual([]);
  });
  it("consumes before transport without claiming acknowledgement, and retains exact resolution identity",()=>{
    const cleared=vi.fn();
    const a=new WatchElicitationAdapter(new Map([["fixture-form",()=>true]]),cleared);
    const r=a.observe("7",1,raw,0)!;
    a.takeResponse(r.token,binding(r.digest),{action:"decline",content:null},1);
    expect(cleared.mock.calls).toEqual([[r.token,"submitted"]]);
    expect(a.has(r.token,2)).toBe(false);
    expect(()=>a.takeResponse(r.token,binding(r.digest),{action:"accept",content:{colour:"blue"}},2)).toThrow();
    expect(a.resolve(1,7,"chat")).toEqual([]);
    expect(a.resolve(2,"7","chat")).toEqual([]);
    expect(a.resolve(1,"7","other")).toEqual([]);
    expect(a.resolve(1,"7","chat")).toEqual([r.token]);
    expect(cleared.mock.calls).toEqual([[r.token,"submitted"],[r.token,"resolved"]]);
  });
  it("keeps URL and user verification on the authoritative computer",()=>{
    for(const p of [{...raw,mode:"url",url:"https://example.test/verify",elicitationId:"id"},
      {...raw,mode:"openai/userVerification",challenge:"proof-required",title:"Verify",description:"Verify owner"}]){
      const a=verified();
      const r=a.observe(7,1,p,0)!;expect(()=>a.takeResponse(r.token,binding(r.digest),{action:"accept",content:{}},1)).toThrow("computer");}
  });
  it.each(["pending","submitted","resolved"])("cannot mint another capability from a duplicate %s callback",state=>{
    const a=verified(),r=a.observe(7,1,raw,0)!;
    if(state!=="pending")a.takeResponse(r.token,binding(r.digest),{action:"decline",content:null},1);
    if(state==="resolved")a.resolve(1,7,"chat");
    expect(a.observe(7,1,raw,2)).toBeNull();
    expect(a.has(r.token,2)).toBe(false);
    expect(a.observe("7",1,raw,2)).not.toBeNull();
    a.clear();expect(a.observe(7,2,raw,3)).not.toBeNull();a.clear();
  });
});
