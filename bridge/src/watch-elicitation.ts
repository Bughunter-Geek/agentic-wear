import { createHash, randomUUID } from "node:crypto";
import { z } from "zod";

const identity = z.object({serverName:z.string().min(1).max(200),threadId:z.string().min(1).max(128),
  turnId:z.string().min(1).max(128).nullable().optional(),
  mode:z.enum(["form","openai/form","openaiForm","url","openai/userVerification"]),
}).passthrough();
export type ElicitationRecord = {
  token:string; rpcId:string|number; generation:number; provider:string; threadId:string;
  turnId:string|null; mode:string; payload:Record<string,unknown>; digest:string; expiresAt:number;
};
type Binding = {authenticatedOwner:boolean;generation:number;threadId:string;activeTurn:string|undefined;digest:string};
type Decision = {action:"accept"|"decline"|"cancel";content:unknown;_meta?: {persist:"session"}|null};
// Only a reviewed provider contract may validate an exact form response. Production
// supplies no contracts until real delivery and response authority are established.
export type ElicitationContract = (request:Readonly<ElicitationRecord>,decision:Decision)=>boolean;
export class WatchElicitationAdapter {
  private readonly records = new Map<string,ElicitationRecord>();
  private readonly timers = new Map<string,NodeJS.Timeout>();
  private readonly submitted = new Set<string>();
  private readonly seenRequests = new Set<string>();
  constructor(private readonly contracts:ReadonlyMap<string,ElicitationContract> = new Map(),
    private readonly onClear:(token:string,state:"expired"|"resolved"|"submitted")=>void = () => {}) {}
  observe(rpcId:string|number,generation:number,raw:unknown,now:number,allowIdenticalReplay=false):ElicitationRecord|null {
    this.prune(now);
    if(allowIdenticalReplay) {
      let digest:string|undefined;
      try { const encoded=JSON.stringify(raw); if(Buffer.byteLength(encoded,"utf8")<=32_768)digest=createHash("sha256").update(encoded).digest("hex"); } catch { /* revoke below */ }
      for(const r of this.records.values()) if(r.generation===generation&&r.rpcId===rpcId&&
        !this.submitted.has(r.token)&&now<r.expiresAt&&r.digest===digest)return structuredClone(r);
    }
    // A changed/malformed callback revokes its old capability before validation.
    for(const [token,r] of this.records) if(r.generation===generation && r.rpcId===rpcId) this.remove(token);
    const requestKey=JSON.stringify([generation,typeof rpcId,rpcId]);
    // A duplicate/replaced callback cannot mint a fresh response capability,
    // including after an uncertain write or after its tombstone was evicted.
    if(this.seenRequests.has(requestKey)||this.seenRequests.size>=2_000)return null;
    this.seenRequests.add(requestKey);
    const parsed=identity.safeParse(raw);if(!parsed.success)return null;
    const p=parsed.data;
    if(["form","openai/form","openaiForm"].includes(p.mode) &&
      (typeof p.message!=="string" || !p.requestedSchema || typeof p.requestedSchema!=="object")) return null;
    if(p.mode==="url" && (typeof p.url!=="string" || typeof p.elicitationId!=="string" || typeof p.message!=="string"))return null;
    if(p.mode==="openai/userVerification" && (typeof p.challenge!=="string" || typeof p.title!=="string" || typeof p.description!=="string"))return null;
    let encoded:string;
    try { encoded=JSON.stringify(raw); } catch { return null; }
    if(Buffer.byteLength(encoded,"utf8")>32_768)return null;
    const r:ElicitationRecord={token:randomUUID(),rpcId,generation,provider:p.serverName,threadId:p.threadId,
      turnId:p.turnId??null,mode:p.mode,payload:JSON.parse(encoded) as Record<string,unknown>,
      digest:createHash("sha256").update(encoded).digest("hex"),expiresAt:now+120_000};
    this.records.set(r.token,r);
    const timer=setTimeout(()=>this.expire(r.token),120_000);timer.unref();
    this.timers.set(r.token,timer);
    if(this.records.size>100)this.remove(this.records.keys().next().value!);
    return structuredClone(r);
  }
  takeResponse(token:string,binding:Binding,decision:Decision,now:number) {
    this.prune(now);const r=this.records.get(token);
    if(!r || this.submitted.has(token) || now>=r.expiresAt || !binding.authenticatedOwner || binding.generation!==r.generation || binding.threadId!==r.threadId ||
      !r.turnId || binding.activeTurn!==r.turnId || binding.digest!==r.digest)
      throw new Error("Elicitation is stale, unowned or belongs to another connection.");
    if(r.mode!=="form" && r.mode!=="openai/form" && r.mode!=="openaiForm")
      throw new Error("Complete this verification on your computer.");
    if(decision.action!=="accept" && decision.content!==null)throw new Error("Decline/cancel must not carry a grant.");
    if(!this.contracts.get(r.provider)?.(structuredClone(r),structuredClone(decision)))
      throw new Error("This provider's response authority is not verified; review on your computer.");
    // Consume before transport, retaining identity for authoritative resolution.
    // Sending a response is not proof the server received or accepted it.
    this.submitted.add(token);
    clearTimeout(this.timers.get(token));this.timers.delete(token);
    this.onClear(token,"submitted");
    return {id:r.rpcId,result:structuredClone(decision)};
  }
  limitExpiry(token:string,expiresAt:number,now=Date.now()):void {
    const r=this.records.get(token);if(!r||this.submitted.has(token)||!Number.isFinite(expiresAt))return;
    r.expiresAt=Math.min(r.expiresAt,expiresAt);
    clearTimeout(this.timers.get(token));
    const timer=setTimeout(()=>this.expire(token),Math.max(0,r.expiresAt-now));timer.unref();this.timers.set(token,timer);
    if(now>=r.expiresAt)this.expire(token);
  }
  resolve(generation:number,rpcId:string|number,threadId:string):string[] {
    const tokens:string[]=[];
    for(const [token,r] of this.records) if(r.generation===generation && r.rpcId===rpcId && r.threadId===threadId){this.remove(token);tokens.push(token);}
    return tokens;
  }
  has(token:string,now=Date.now()){this.prune(now);const r=this.records.get(token);return !!r && !this.submitted.has(token) && now<r.expiresAt;}
  endTurn(threadId:string,turnId:string){
    for(const [token,r] of this.records)if(r.threadId===threadId&&r.turnId===turnId)this.remove(token);
  }
  clear(){for(const token of this.records.keys())this.remove(token);this.seenRequests.clear();}
  // Retain bounded identity tombstones so later authoritative resolution can
  // clear the read-only notice. Expiry never means the permission was answered.
  private prune(now:number){for(const [token,r] of this.records)if(now>=r.expiresAt)this.expire(token);}
  private expire(token:string){
    if(!this.records.has(token)||!this.timers.has(token))return;
    clearTimeout(this.timers.get(token));this.timers.delete(token);
    this.onClear(token,"expired");
  }
  private remove(token:string){
    if(!this.records.delete(token))return;
    this.submitted.delete(token);
    clearTimeout(this.timers.get(token));this.timers.delete(token);
    this.onClear(token,"resolved");
  }
}
