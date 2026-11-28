import { describe, expect, it } from "vitest";
import { applyApprovalWaitNotice, materializeChat } from "../src/app-server-client.js";
type Cache = Parameters<typeof applyApprovalWaitNotice>[0];
const cache = (): Cache => ({threadId:"external-task",title:"Approval test",status:"active",messages:[]});
const waiting = {type:"active",activeFlags:["waitingOnApproval"]};
describe("observed approval waiting status",()=>{
  it("shows a read-only permission card compatible with Watch126",()=>{
    const c=cache();applyApprovalWaitNotice(c,waiting);
    expect(materializeChat(c).messages[0]).toMatchObject({kind:"permission",canControl:false,approvalId:null,resolved:false});
    expect(c.messages[0]!.text).toContain("waiting for approval");
  });
  it("removes stale notices when approval clears and never duplicates them",()=>{
    const c=cache();applyApprovalWaitNotice(c,waiting);applyApprovalWaitNotice(c,waiting);
    expect(c.messages).toHaveLength(1);applyApprovalWaitNotice(c,{type:"idle"});expect(c.messages).toHaveLength(0);
  });
  it("does not replace an authenticated request card or invent a grant",()=>{
    const c=cache();applyApprovalWaitNotice(c,waiting);
    c.messages[0]={...c.messages[0]!,id:"real-request",approvalId:"opaque",canControl:true};
    applyApprovalWaitNotice(c,waiting);expect(c.messages).toHaveLength(1);expect(c.messages[0]!.id).toBe("real-request");
  });
  it("does not infer an approval from prose or malformed flags",()=>{
    for (const status of [{type:"active"},{type:"active",activeFlags:"waitingOnApproval"},{type:"idle",activeFlags:["waitingOnApproval"]}]) {
      const c=cache();applyApprovalWaitNotice(c,status);expect(c.messages).toHaveLength(0);
    }
  });
});
