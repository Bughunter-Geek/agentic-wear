import { NativeCloudTextNotSent } from "../src/cloud-text-native.js";
import {afterEach,it,expect,vi} from "vitest";
import {CloudVoiceCompanion,CLOUD_VOICE_TOOL,type CompanionHost} from "../src/cloud-voice-companion.js";
import type {ChatSnapshot} from "../src/app-server-client.js";
const offer="v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111";
const settled=async()=>{for(let i=0;i<8;i++)await Promise.resolve();};
function fixture(refreshSnapshot?: (threadId: string) => Promise<ChatSnapshot>){
 let snapshot:ChatSnapshot={threadId:"cloud",title:"Selected cloud",status:"idle",cloudModel:"chosen-model",cloudEffort:{index:2,label:"High"},messages:[],paragraphs:[]};
 const host={connect:vi.fn(async()=>{}),capability:vi.fn(async()=>({realtimeApiAvailable:true,voices:{defaultV1:"sol"}})),create:vi.fn(async()=>"private-proxy"),start:vi.fn(async()=>{}),speak:vi.fn(async(_thread:string,_text:string)=>{}),stop:vi.fn(async()=>{}),release:vi.fn(async()=>{}),close:vi.fn(async()=>{})};
 const send=vi.fn(async(thread:string,requestId:string,_text:string)=>({requestId,threadId:thread,outcome:"accepted" as const,nativeTurnId:"new-turn",message:"Posted"}));
 const deliver=vi.fn(async(_payload:Record<string,unknown>)=>{});
 const factory=vi.fn(()=>host as CompanionHost);
 const voice=new CloudVoiceCompanion({owns:t=>t==="cloud",snapshot:()=>snapshot,submitText:send,refreshSnapshot},factory,deliver,Date.now,refreshSnapshot ? 10_000 : 1000);
 const request=(callId="tool-1",message="Do this in the selected chat")=>({threadId:"private-proxy",callId,turnId:"proxy-turn",tool:CLOUD_VOICE_TOOL,arguments:{message}});
 const reply=(requestId:string,text="Actual cloud reply")=>{snapshot={...snapshot,messages:[{id:"reply",turnId:"new-turn",watchRequestId:requestId,role:"assistant",kind:"message",phase:"final_answer",text,approvalId:null,canControl:false,resolved:true}]};voice.snapshotChanged("cloud");};
 return {voice,host,send,deliver,factory,request,reply,setSnapshot:(s:ChatSnapshot)=>{snapshot=s;},snapshot:()=>snapshot};
}
afterEach(()=>vi.useRealTimers());
it("correlates native handoff and backend stages without logging spoken text or tool results",async()=>{
 const log=vi.spyOn(console,"info").mockImplementation(()=>{});
 const f=fixture();
 try{
  await f.voice.start("watch-call","cloud",offer,"sol");
  await f.voice.notification("thread/realtime/itemAdded",{threadId:"private-proxy",item:{type:"handoff_requested",input_transcript:"PRIVATE spoken prompt"}});
  await f.voice.notification("cloud/companion/backend",{threadId:"private-proxy",method:"turn/started",turnId:"native-turn",text:"PRIVATE backend text"});
  await f.voice.notification("thread/realtime/transcript/done",{threadId:"private-proxy",role:"assistant",text:"PRIVATE spoken prompt"});
  await f.voice.notification("cloud/companion/backend",{threadId:"foreign",method:"turn/completed"});
  const rows=log.mock.calls.map(([s])=>JSON.parse(String(s)) as Record<string,unknown>);
  expect(rows.filter(r=>r.stage==="backend.turn.started")).toEqual([expect.objectContaining({callId:"watch-call",threadId:"cloud",proxyThreadId:"private-proxy",turnId:"native-turn"})]);
  expect(rows.some(r=>r.stage==="backend.turn.completed")).toBe(false);
  expect(rows.some(r=>r.stage==="native.item"&&r.itemType==="handoff_requested")).toBe(true);
  expect(JSON.stringify(rows)).not.toContain("PRIVATE");expect(f.send).not.toHaveBeenCalled();
 }finally{await f.voice.stop("watch-call");log.mockRestore();}
});
it("dispatches a completed spoken question without a model handoff and speaks only its matched real result once",async()=>{
 const f=fixture();await f.voice.start("watch-call","cloud",offer,"sol");
 const utterance={threadId:"private-proxy",role:"user",text:"What is four minus seven?"};
 await f.voice.notification("thread/realtime/transcript/done",{...utterance,threadId:"foreign"});
 await f.voice.notification("thread/realtime/transcript/delta",{...utterance,delta:"What is four"});
 expect(f.send).not.toHaveBeenCalled();
 await f.voice.notification("thread/realtime/transcript/done",utterance);
 await f.voice.notification("thread/realtime/transcript/done",utterance);await settled();
 expect(f.send).toHaveBeenCalledOnce();expect(f.send.mock.calls[0]).toEqual(["cloud",expect.any(String),utterance.text]);
 f.reply("unrelated-request","A plausible but unrelated answer");await settled();expect(f.host.speak).not.toHaveBeenCalled();
 f.reply(f.send.mock.calls[0]![1],"Four minus seven is negative three.");await settled();
 expect(f.host.speak).toHaveBeenCalledExactlyOnceWith("private-proxy","Four minus seven is negative three.");
 await f.voice.notification("thread/realtime/transcript/done",utterance);
 await f.voice.notification("thread/realtime/transcript/done",{...utterance,role:"assistant",text:"Four minus seven is negative three."});
 await settled();expect(f.send).toHaveBeenCalledOnce();expect(f.host.speak).toHaveBeenCalledOnce();
 await f.voice.stop("watch-call");
});
it("does not speak a cancelled request's late result into a later explicit call",async()=>{
 const f=fixture();await f.voice.start("first","cloud",offer,"sol");
 await f.voice.notification("thread/realtime/transcript/done",{threadId:"private-proxy",role:"user",text:"First question"});await settled();
 const firstId=f.send.mock.calls[0]![1];await f.voice.stop("first");await f.voice.start("second","cloud",offer,"sol");
 f.reply(firstId,"Late old answer");await settled();expect(f.host.speak).not.toHaveBeenCalled();
 await f.voice.notification("thread/realtime/transcript/done",{threadId:"private-proxy",role:"user",text:"Second question"});await settled();
 f.reply(f.send.mock.calls[1]![1],"Second answer");await settled();
 expect(f.host.speak).toHaveBeenCalledExactlyOnceWith("private-proxy","Second answer");await f.voice.stop("second");
});
it("speaks the real pending tool permission once and still waits for the matched action result",async()=>{
 const f=fixture();await f.voice.start("call","cloud",offer,"sol");
 await f.voice.notification("thread/realtime/transcript/done",{threadId:"private-proxy",role:"user",text:"Use Cua to open Firefox"});await settled();
 const permission={id:"p",turnId:"other-turn",role:"assistant" as const,kind:"permission" as const,text:"Allow Cua to use Firefox for this conversation?",phase:"unknown" as const,approvalId:"p",canControl:true,resolved:false};
 f.setSnapshot({...f.snapshot(),messages:[permission]});f.voice.snapshotChanged("cloud");await settled();expect(f.host.speak).not.toHaveBeenCalled();
 f.setSnapshot({...f.snapshot(),messages:[{...permission,turnId:"new-turn"}]});f.voice.snapshotChanged("cloud");await settled();
 expect(f.host.speak).toHaveBeenCalledExactlyOnceWith("private-proxy",expect.stringContaining(permission.text));
 f.voice.snapshotChanged("cloud");await settled();expect(f.host.speak).toHaveBeenCalledOnce();
 f.reply(f.send.mock.calls[0]![1],"Cua opened Firefox in the background.");await settled();
 expect(f.host.speak).toHaveBeenLastCalledWith("private-proxy","Cua opened Firefox in the background.");expect(f.send).toHaveBeenCalledOnce();await f.voice.stop("call");
});
it("speaks a bounded honest failure and fences an unconfirmed spoken send without repeating it",async()=>{
 const f=fixture();f.send.mockRejectedValueOnce(new Error("PRIVATE failure"));await f.voice.start("call","cloud",offer,"sol");
 await f.voice.notification("thread/realtime/transcript/done",{threadId:"private-proxy",role:"user",text:"A question"});await settled();
 expect(f.host.speak).toHaveBeenCalledWith("private-proxy",expect.stringContaining("not confirmed"));
 await f.voice.notification("thread/realtime/transcript/done",{threadId:"private-proxy",role:"user",text:"A different question"});await settled();
 expect(f.send).toHaveBeenCalledOnce();expect(JSON.stringify(f.host.speak.mock.calls)).not.toContain("PRIVATE");await f.voice.stop("call");
});
it("recovers from a failed native startup and returns a real result on the next explicit call",async()=>{
 const f=fixture();f.host.start.mockRejectedValueOnce(new Error("startup failed"));
 await expect(f.voice.start("failed","cloud",offer,"sol")).rejects.toThrow("startup failed");expect(f.voice.active).toBe(false);
 await f.voice.start("next","cloud",offer,"sol");
 await f.voice.notification("thread/realtime/transcript/done",{threadId:"private-proxy",role:"user",text:"Next question"});await settled();
 f.reply(f.send.mock.calls[0]![1],"Recovered answer");await settled();
 expect(f.host.speak).toHaveBeenCalledExactlyOnceWith("private-proxy","Recovered answer");await f.voice.stop("next");
});
it("ends only its owned call when a matched answer cannot be appended to speech",async()=>{
 const f=fixture();f.host.speak.mockRejectedValueOnce(new Error("speech unavailable"));await f.voice.start("call","cloud",offer,"sol");
 await f.voice.notification("thread/realtime/transcript/done",{threadId:"private-proxy",role:"user",text:"A question"});await settled();
 f.reply(f.send.mock.calls[0]![1]);await settled();await settled();
 expect(f.voice.active).toBe(false);expect(f.send).toHaveBeenCalledOnce();expect(f.host.stop).toHaveBeenCalledWith("private-proxy");
 expect(f.deliver).toHaveBeenCalledWith(expect.objectContaining({kind:"live.closed",reason:expect.stringContaining("returned to speech")}));
});
it("opens private native WebRTC while preserving the selected cloud's model/effort and task identity",async()=>{
 const f=fixture();expect(await f.voice.capability("cloud")).toMatchObject({cloudCompanion:true,requiresHostReady:true,task:{id:"cloud",model:"chosen-model",effort:"High"}});
 await f.voice.start("watch-call","cloud",offer,"sol");expect(f.host.start).toHaveBeenCalledWith("private-proxy",offer,"sol");expect(f.send).not.toHaveBeenCalled();
 await f.voice.notification("thread/realtime/sdp",{threadId:"other",sdp:offer});expect(f.deliver).not.toHaveBeenCalled();
 await f.voice.notification("thread/realtime/sdp",{threadId:"private-proxy",sdp:offer});expect(f.deliver).toHaveBeenCalledWith({version:1,kind:"live.answer",callId:"watch-call",sdp:offer});
 await f.voice.stop("watch-call");
});
it("waits for owned media and an open channel before its one greeting and Watch readiness",async()=>{
 const f=fixture();await f.voice.start("call","cloud",offer,"sol");
 const state={seq:1,peerState:"connected" as const,iceState:"completed" as const,channelState:"open" as const};
 await f.voice.transport("call",state);
 expect(f.deliver).not.toHaveBeenCalled();expect(f.host.speak).not.toHaveBeenCalled();
 await f.voice.transport("call",{...state,seq:2,channelState:"connecting"});
 await f.voice.notification("thread/realtime/sdp",{threadId:"private-proxy",sdp:offer});
 expect(f.deliver).toHaveBeenCalledExactlyOnceWith({version:1,kind:"live.answer",callId:"call",sdp:offer});
 await f.voice.transport("foreign",{...state,seq:3});
 await f.voice.transport("call",state); // stale open update cannot satisfy readiness
 expect(f.host.speak).not.toHaveBeenCalled();
 await f.voice.transport("call",{...state,seq:3});
 expect(f.host.speak).toHaveBeenCalledExactlyOnceWith("private-proxy",expect.stringContaining("listening"));
 expect(f.deliver).toHaveBeenLastCalledWith({version:1,kind:"live.ready",callId:"call"});
 await f.voice.transport("call",{...state,seq:4});
 expect(f.host.speak).toHaveBeenCalledOnce();expect(f.send).not.toHaveBeenCalled();
 await f.voice.notification("thread/realtime/transcript/done",{threadId:"private-proxy",role:"user",text:"Use my selected chat's actual tool"});await settled();
 f.reply(f.send.mock.calls[0]![1],"The actual tool completed.");await settled();
 expect(f.host.speak).toHaveBeenLastCalledWith("private-proxy","The actual tool completed.");await f.voice.stop("call");
});
it("does not interrupt an already captured first request with a late greeting",async()=>{
 const f=fixture();await f.voice.start("call","cloud",offer,"sol");
 await f.voice.notification("thread/realtime/transcript/done",{threadId:"private-proxy",role:"user",text:"My first request"});await settled();
 await f.voice.notification("thread/realtime/sdp",{threadId:"private-proxy",sdp:offer});
 await f.voice.transport("call",{seq:1,peerState:"connected",iceState:"connected",channelState:"open"});
 expect(f.host.speak).not.toHaveBeenCalled();expect(f.deliver).toHaveBeenLastCalledWith({version:1,kind:"live.ready",callId:"call"});
 f.reply(f.send.mock.calls[0]![1]);await settled();expect(f.host.speak).toHaveBeenCalledExactlyOnceWith("private-proxy","Actual cloud reply");await f.voice.stop("call");
});
it("never greets a cancelled startup and can greet the next explicit call",async()=>{
 const f=fixture();await f.voice.start("cancelled","cloud",offer,"sol");
 await f.voice.notification("thread/realtime/sdp",{threadId:"private-proxy",sdp:offer});await f.voice.stop("cancelled");
 await f.voice.transport("cancelled",{seq:1,peerState:"connected",iceState:"completed",channelState:"open"});
 expect(f.host.speak).not.toHaveBeenCalled();
 await f.voice.start("next","cloud",offer,"sol");await f.voice.notification("thread/realtime/sdp",{threadId:"private-proxy",sdp:offer});
 await f.voice.transport("cancelled",{seq:2,peerState:"connected",iceState:"completed",channelState:"open"});expect(f.host.speak).not.toHaveBeenCalled();
 await f.voice.transport("next",{seq:1,peerState:"connected",iceState:"completed",channelState:"open"});expect(f.host.speak).toHaveBeenCalledOnce();await f.voice.stop("next");
});
it("reports a failed greeting startup once and recovers on the next explicit call",async()=>{
 const f=fixture();f.host.speak.mockRejectedValueOnce(new Error("speech unavailable"));await f.voice.start("failed","cloud",offer,"sol");
 await f.voice.notification("thread/realtime/sdp",{threadId:"private-proxy",sdp:offer});
 await f.voice.transport("failed",{seq:1,peerState:"connected",iceState:"completed",channelState:"open"});
 expect(f.voice.active).toBe(false);expect(f.deliver.mock.calls.some(([p])=>p.kind==="live.ready")).toBe(false);
 await f.voice.transport("failed",{seq:2,peerState:"connected",iceState:"completed",channelState:"open"});expect(f.host.speak).toHaveBeenCalledOnce();
 await f.voice.start("next","cloud",offer,"sol");await f.voice.notification("thread/realtime/sdp",{threadId:"private-proxy",sdp:offer});
 await f.voice.transport("next",{seq:1,peerState:"connected",iceState:"completed",channelState:"open"});expect(f.host.speak).toHaveBeenCalledTimes(2);await f.voice.stop("next");
});
it("cannot publish late readiness from a cancelled greeting into a later call",async()=>{
 const f=fixture();let finish!:()=>void;
 f.host.speak.mockImplementationOnce(()=>new Promise<void>(resolve=>{finish=resolve;}));
 await f.voice.start("cancelled","cloud",offer,"sol");await f.voice.notification("thread/realtime/sdp",{threadId:"private-proxy",sdp:offer});
 const pending=f.voice.transport("cancelled",{seq:1,peerState:"connected",iceState:"completed",channelState:"open"});await settled();
 await f.voice.stop("cancelled");await f.voice.start("next","cloud",offer,"sol");
 await f.voice.notification("thread/realtime/sdp",{threadId:"private-proxy",sdp:offer});
 await f.voice.transport("next",{seq:1,peerState:"connected",iceState:"completed",channelState:"open"});
 finish();await pending;
 expect(f.deliver.mock.calls.filter(([p])=>p.kind==="live.ready").map(([p])=>p.callId)).toEqual(["next"]);
 expect(f.voice.owns("next")).toBe(true);await f.voice.stop("next");
});
it("sends once with no settings overrides, ignores old/unmatched replies and reads only the matched final answer",async()=>{
 const f=fixture();await f.voice.start("watch-call","cloud",offer,"sol");
 const first=f.voice.tool(f.request()),duplicate=f.voice.tool(f.request());await settled();expect(f.send).toHaveBeenCalledOnce();expect(f.send.mock.calls[0]).toEqual(["cloud",expect.any(String),"Do this in the selected chat"]);
 const id=f.send.mock.calls[0]![1];let done=false;void first.then(()=>{done=true;});
 f.reply("old-request","Old reply");await settled();expect(done).toBe(false);
 f.reply(id);expect(await first).toMatchObject({success:true,contentItems:[{text:"Actual cloud reply"}]});expect(await duplicate).toEqual(await first);await f.voice.stop("watch-call");
});
it("never dispatches stale/foreign tool calls or a changed message under a repeated invocation ID",async()=>{
 const f=fixture();await f.voice.start("watch-call","cloud",offer,"sol");
 expect((await f.voice.tool({...f.request(),threadId:"foreign"})).success).toBe(false);
 const pending=f.voice.tool(f.request());await settled();expect((await f.voice.tool(f.request("tool-1","different"))).success).toBe(false);
 await f.voice.stop("watch-call");expect((await pending).success).toBe(false);expect((await f.voice.tool(f.request("late"))).success).toBe(false);expect(f.send).toHaveBeenCalledOnce();
});
it("an uncertain browser delivery is fenced against duplicate dispatch",async()=>{
 const f=fixture();f.send.mockRejectedValueOnce(new Error("PRIVATE_INTERNAL_DIAGNOSTIC"));await f.voice.start("watch-call","cloud",offer,"sol");
 const a=await f.voice.tool(f.request()),b=await f.voice.tool(f.request("new-tool-id"));expect(a.success).toBe(false);expect(b).toEqual(a);expect(JSON.stringify(a)).not.toContain("PRIVATE_");expect(f.send).toHaveBeenCalledOnce();await f.voice.stop("watch-call");
});
it("distinguishes a proven pre-admission failure from an uncertain send",async()=>{
 const f=fixture(); f.send.mockRejectedValueOnce(new NativeCloudTextNotSent("private failure"));
 await f.voice.start("watch-call","cloud",offer,"sol");
 const a=await f.voice.tool(f.request("one","first")); expect(a.success).toBe(false); expect(JSON.stringify(a)).toContain("Nothing was sent");
 f.send.mockRejectedValueOnce(new NativeCloudTextNotSent("private failure"));
 const b=await f.voice.tool(f.request("two","different")); expect(b.success).toBe(false); expect(f.send).toHaveBeenCalledTimes(2);
 await f.voice.stop("watch-call");
});
it("cancellation while the hidden session is being created never starts a late native call",async()=>{
 const f=fixture();let created!:(id:string)=>void;f.host.create.mockImplementationOnce(()=>new Promise(resolve=>{created=resolve;}));
 const start=f.voice.start("watch-call","cloud",offer,"sol");const outcome=start.catch(()=>{});await settled();const stop=f.voice.stop("watch-call");created("private-proxy");await stop;await outcome;
 expect(f.host.start).not.toHaveBeenCalled();expect(f.host.stop).not.toHaveBeenCalled();expect(f.host.release).toHaveBeenCalledWith("private-proxy");expect(f.voice.active).toBe(false);
});
it("failed native cleanup resets only the private companion connection",async()=>{
 const f=fixture();await f.voice.start("watch-call","cloud",offer,"sol");f.host.stop.mockRejectedValueOnce(new Error("lost ack"));await f.voice.stop("watch-call");
 expect(f.host.close).toHaveBeenCalledOnce();expect(f.factory).toHaveBeenCalledTimes(2);expect(f.voice.active).toBe(false);expect(f.send).not.toHaveBeenCalled();
});
it("stale stops cannot close a newer call and reply timeout never repeats cloud work",async()=>{
 vi.useFakeTimers();const f=fixture();await f.voice.start("first","cloud",offer,"sol");await f.voice.stop("first");await f.voice.start("second","cloud",offer,"sol");
 const stopped=f.host.stop.mock.calls.length;await f.voice.stop("first");expect(f.host.stop).toHaveBeenCalledTimes(stopped);
 const result=f.voice.tool(f.request());await settled();await vi.advanceTimersByTimeAsync(1001);expect((await result).success).toBe(false);expect(f.send).toHaveBeenCalledOnce();await f.voice.stop("second");
});
it("serializes distinct cloud requests without blocking the ongoing audio call",async()=>{
 const f=fixture();await f.voice.start("watch-call","cloud",offer,"sol");
 const first=f.voice.tool(f.request("one","First question")),second=f.voice.tool(f.request("two","Second question"));await settled();expect(f.send).toHaveBeenCalledOnce();expect(f.voice.active).toBe(true);
 f.reply(f.send.mock.calls[0]![1],"First answer");await first;await settled();expect(f.send).toHaveBeenCalledTimes(2);f.reply(f.send.mock.calls[1]![1],"Second answer");expect((await second).success).toBe(true);await f.voice.stop("watch-call");
});
it("a failed warmup releases only its owned host and an explicit later call can reconnect",async()=>{
 const f=fixture();f.host.connect.mockRejectedValueOnce(new Error("offline"));await expect(f.voice.capability("cloud")).rejects.toThrow("offline");
 expect(f.host.close).toHaveBeenCalledOnce();expect(f.factory).toHaveBeenCalledTimes(2);expect(await f.voice.capability("cloud")).toMatchObject({cloudCompanion:true});expect(f.host.connect).toHaveBeenCalledTimes(2);
});

it("reads a native accepted turn without an open Watch chat or browser refresh", async()=>{
 vi.useFakeTimers();
 let latest:ChatSnapshot={threadId:"cloud",title:"Cloud",status:"idle",messages:[],paragraphs:[]};
 const refresh=vi.fn(async()=>latest);const f=fixture(refresh);await f.voice.start("call","cloud",offer,"sol");
 const pending=f.voice.tool(f.request());await settled();expect(refresh).toHaveBeenCalledOnce();
 latest={...latest,messages:[{id:"native-final",turnId:"new-turn",role:"assistant",kind:"message",phase:"final_answer",text:"Native answer",approvalId:null,canControl:false,resolved:true}]};
 // First poll returned an empty snapshot; a transient browser view cannot manufacture an answer.
 await vi.advanceTimersByTimeAsync(2_000);
 expect(await pending).toMatchObject({success:true,contentItems:[{text:"Native answer"}]});
 const count=refresh.mock.calls.length;await vi.advanceTimersByTimeAsync(5_000);expect(refresh).toHaveBeenCalledTimes(count);
 await f.voice.stop("call");
});
it("ignores a foreign native history and stops polling immediately when the explicit call ends", async()=>{
 vi.useFakeTimers();let resolve!:(snapshot:ChatSnapshot)=>void;
 const refresh=vi.fn(()=>new Promise<ChatSnapshot>(r=>{resolve=r;}));const f=fixture(refresh);
 await f.voice.start("call","cloud",offer,"sol");const result=f.voice.tool(f.request());await settled();
 await f.voice.stop("call");expect((await result).success).toBe(false);
 resolve({threadId:"other",title:"Other",status:"idle",messages:[],paragraphs:[]});await settled();
 await vi.advanceTimersByTimeAsync(10_000);expect(refresh).toHaveBeenCalledOnce();expect(f.send).toHaveBeenCalledOnce();
});
