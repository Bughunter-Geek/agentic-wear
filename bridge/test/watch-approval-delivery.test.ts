import { describe, expect, it, vi } from "vitest";
import { BridgeService } from "../src/bridge-service.js";
const payload = {version:1,kind:"approval.respond",requestId:"watch-r",threadId:"chat",approvalId:"token",decision:"decline"};
function service() {
  const value = Object.create(BridgeService.prototype) as Record<string, unknown>;
  const send = vi.fn().mockResolvedValue(undefined);
  Object.assign(value, {send});
  return {value,send,handle:()=> (value.handleWatchPayload as (p:unknown)=>Promise<void>).call(value,payload)};
}
describe("approval delivery status",()=>{
  it("does not report success before a host resolution notification",async()=>{
    const f=service(); let settle!:(s:string)=>void;
    f.value.appServer={respondToApproval:vi.fn(()=>new Promise(r=>{settle=r;}))};
    const pending=f.handle(); expect(f.send).not.toHaveBeenCalled();
    settle("resolved"); await pending;
    expect(f.send).toHaveBeenCalledWith(expect.objectContaining({kind:"approval.resolved",requestId:"watch-r",threadId:"chat",approvalId:"token"}));
    expect(f.send.mock.calls[0]?.[0].message).toContain("not confirmed");
  });
  it("reports uncertainty instead of acceptance on a missing host acknowledgement",async()=>{
    const f=service();f.value.appServer={respondToApproval:vi.fn().mockResolvedValue("uncertain")};
    await f.handle();expect(f.send).toHaveBeenCalledWith(expect.objectContaining({kind:"approval.uncertain"}));
  });
  it.each([true,false])("keeps approval waits off the ordered voice stream (new envelope: %s)",async fresh=>{
    const f=service();let finish!:()=>void;const wait=new Promise<void>(r=>{finish=r;});
    Object.assign(f.value,{crypto:{decrypt:vi.fn().mockResolvedValue(payload)},replayGuard:{claim:vi.fn().mockResolvedValue(fresh)},
      handleWatchPayload:vi.fn(()=>wait)});
    await (f.value.onEnvelope as (p:unknown)=>Promise<void>).call(f.value,{messageId:"env",sentAt:Date.now()});
    expect(f.value.handleWatchPayload).toHaveBeenCalledWith(payload);finish();
  });
  it("rejects unauthenticated responses before either fresh or duplicate dispatch",async()=>{
    const f=service();const claim=vi.fn();const handle=vi.fn();
    Object.assign(f.value,{crypto:{decrypt:vi.fn().mockRejectedValue(new Error("authentication failed"))},replayGuard:{claim},handleWatchPayload:handle});
    await expect((f.value.onEnvelope as (p:unknown)=>Promise<void>).call(f.value,{messageId:"env",sentAt:Date.now()})).rejects.toThrow("authentication failed");
    expect(claim).not.toHaveBeenCalled();expect(handle).not.toHaveBeenCalled();
  });
});
