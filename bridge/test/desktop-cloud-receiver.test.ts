import { randomUUID } from "node:crypto";
import { chmod, mkdtemp, readFile, rm, stat, writeFile } from "node:fs/promises";
import { createConnection, type Socket } from "node:net";
import { join } from "node:path";
import { afterEach, describe, expect, it, vi } from "vitest";
import { BrowserSendNotSentError, BrowserSendUncertainError, DesktopCloudReceiver } from "../src/desktop-cloud-receiver.js";
import { DesktopCloudTransport } from "../src/desktop-cloud-adapter.js";
import { cloudEventId, desktopCloudPairBinding, desktopCloudSocketPath, readDesktopCloudConfig,
  type CloudTerminal, type DesktopCloudConfig } from "../src/desktop-cloud-protocol.js";

const pairing = { pairId: "test-pair", bridgePublicKey: "bridge-public", watchPublicKey: "watch-public" };
const cleanup: (() => Promise<void>)[] = [];
afterEach(async () => { for (const close of cleanup.splice(0).reverse()) await close(); });
async function setup(sendEnabled=false, scope: Pick<DesktopCloudConfig, "autoCloudChats" | "receiveOnly"> = {}) {
  const directory = await mkdtemp("/tmp/aw-cloud-"); await chmod(directory, 0o700);
  cleanup.push(() => rm(directory, { recursive: true, force: true }));
  const path = join(directory, "desktop-cloud.json");
  const config: DesktopCloudConfig = { version: 1, enabled: true, capability: "a".repeat(64), pairBinding: desktopCloudPairBinding(pairing),
    targets: [{ hostId: "durable", threadId: "cloud-1", title: "Cloud test",sendEnabled }], reconcileMs: 2_000, ...scope };
  await writeFile(path, JSON.stringify(config), { mode: 0o600 });
  const delivered: CloudTerminal[] = [], snapshot = vi.fn(), log = vi.fn();
  const receiver = new DesktopCloudReceiver(pairing, async (event) => { delivered.push(event); }, snapshot, path, log);
  await receiver.start(); cleanup.push(() => receiver.close());
  return { directory, path, config, delivered, snapshot, log, receiver };
}
function terminal(turnId = "turn-1"): CloudTerminal {
  return { eventId: cloudEventId("cloud-1", turnId, "terminal.completed"), threadId: "cloud-1", turnId,
    kind: "terminal.completed", turnScope: "topLevel", title: "Cloud test", detail: "CLOUD WATCH TEST", occurredAt: Date.now(),
    nativeCompletedAt: Date.now(), observedAt: Date.now(), source: "notification" };
}
async function raw(path: string, config: DesktopCloudConfig, changes = {}) {
  const socket = createConnection(desktopCloudSocketPath(path));
  cleanup.push(async () => { socket.destroy(); });
  await new Promise<void>((resolve, reject) => { socket.once("connect", resolve); socket.once("error", reject); });
  const streamId = randomUUID();
  socket.write(`${JSON.stringify({ version: 1, kind: "hello", capability: config.capability, pairBinding: config.pairBinding, streamId, ...changes })}\n`);
  return { socket, streamId };
}
function waitClose(socket: Socket): Promise<void> { return new Promise((resolve) => { socket.on("error", () => {}); socket.once("close", () => resolve()); }); }

describe("private receive-only cloud boundary", () => {
  it("keeps the selected chat readable while refusing sends and calls on a receive-only socket", async () => {
    const h = await setup(false, { autoCloudChats: false, receiveOnly: true });
    const transport = new DesktopCloudTransport(h.config, desktopCloudSocketPath(h.path), vi.fn());
    cleanup.push(async () => transport.close());
    transport.start();
    const threadId = "cloud-1", other = "00000000-0000-4000-8000-000000000099";
    transport.snapshot({ threadId, title: "Cloud", status: "idle", nativeVoice: true, inputReady: true, messages: [] }, Date.now());
    await vi.waitFor(() => expect(h.receiver.sessions()[0]?.status).toBe("idle"));
    expect(h.receiver.sessions()[0]?.canAcceptDirectInput).toBe(false);
    expect(h.receiver.owns(other)).toBe(false);
    for (const id of [threadId, other]) {
      expect(h.receiver.nativeVoiceTarget(id)).toBeNull();
      await expect(h.receiver.submitText(id, "request", "Fixture")).rejects.toThrow();
      expect(() => h.receiver.voiceCommand({ version: 1, kind: "native-voice", action: "start", callId: "call", threadId: id,
        sdp: "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111", expiresAt: Date.now() + 45_000 })).toThrow();
    }
  });
  it("sends only on opted-in ready pages and waits for a matched browser result",async()=>{
    const h=await setup(true), onSend=vi.fn(async command=>({requestId:command.requestId,threadId:command.threadId,outcome:"accepted" as const,messageId:"posted",message:"Posted"}));
    const transport=new DesktopCloudTransport(h.config,desktopCloudSocketPath(h.path),vi.fn(),onSend);
    cleanup.push(async()=>{transport.close();});transport.start();
    await expect(h.receiver.submitText("cloud-1","before","hello")).rejects.toThrow("composer");
    transport.snapshot({threadId:"cloud-1",title:"Cloud",status:"idle",inputReady:true,messages:[]},Date.now());
    await vi.waitFor(()=>expect(h.receiver.sessions()[0]?.canAcceptDirectInput).toBe(true));
    await expect(h.receiver.submitText("cloud-1","request-1","Hello Lumen")).resolves.toMatchObject({outcome:"accepted",messageId:"posted"});
    expect(onSend).toHaveBeenCalledOnce();expect(onSend.mock.calls[0]?.[0]).toMatchObject({text:"Hello Lumen",threadId:"cloud-1"});
    transport.snapshot({threadId:"cloud-1",title:"Cloud",status:"idle",inputReady:false,messages:[]},Date.now());
    await vi.waitFor(()=>expect(h.receiver.sessions()[0]?.canAcceptDirectInput).toBe(false));
    await expect(h.receiver.submitText("cloud-1","draft","hello")).rejects.toThrow("composer");
  });
  it("reports uncertainty and never replays a send after socket loss",async()=>{
    const h=await setup(true),onSend=vi.fn(async command=>{transport.close();return {requestId:command.requestId,threadId:command.threadId,outcome:"accepted" as const,message:"lost"};});
    const transport=new DesktopCloudTransport(h.config,desktopCloudSocketPath(h.path),vi.fn(),onSend);cleanup.push(async()=>{transport.close();});transport.start();
    transport.snapshot({threadId:"cloud-1",title:"Cloud",status:"idle",inputReady:true,messages:[]},Date.now());
    await vi.waitFor(()=>expect(h.receiver.sessions()[0]?.canAcceptDirectInput).toBe(true));
    await expect(h.receiver.submitText("cloud-1","request-2","hello")).rejects.toThrow("uncertain");expect(onSend).toHaveBeenCalledOnce();
  });
  it("delivers promptly through a real Unix socket and deduplicates terminal retries across a bridge restart", async () => {
    const h = await setup(), transport = new DesktopCloudTransport(h.config, desktopCloudSocketPath(h.path), vi.fn());
    cleanup.push(async () => { transport.close(); }); transport.start();
    const event = terminal(), start = performance.now(); transport.terminal(event);
    await vi.waitFor(() => expect(h.delivered).toHaveLength(1));
    expect(h.receiver.sessions()[0]?.updatedAt).toBe(event.nativeCompletedAt);
    expect(performance.now() - start).toBeLessThan(1_000);
    await vi.waitFor(async () => expect(JSON.parse(await readFile(`${h.path}.receipts`, "utf8")).eventIds).toContain(event.eventId));
    transport.terminal(event);
    await vi.waitFor(() => expect(h.log).toHaveBeenCalledWith("terminal_relayed", expect.anything()));
    transport.close(); await h.receiver.close();
    const onTerminal = vi.fn().mockResolvedValue(undefined), restartedLog = vi.fn();
    const restarted = new DesktopCloudReceiver(pairing, onTerminal, vi.fn(), h.path, restartedLog);
    await restarted.start(); cleanup.push(() => restarted.close());
    const second = new DesktopCloudTransport(h.config, desktopCloudSocketPath(h.path), vi.fn());
    second.terminal(event); second.start(); cleanup.push(async () => { second.close(); });
    await vi.waitFor(() => expect(restartedLog).toHaveBeenCalledWith("terminal_duplicate", { eventId: event.eventId }));
    expect(onTerminal).not.toHaveBeenCalled(); expect(h.delivered).toHaveLength(1);
    expect((await stat(desktopCloudSocketPath(h.path))).mode & 0o777).toBe(0o600);
  });
  it("uses a browser completion event time without making retries or later snapshots recent", async () => {
    const h = await setup(), transport = new DesktopCloudTransport(h.config, desktopCloudSocketPath(h.path), vi.fn());
    cleanup.push(async () => { transport.close(); }); transport.start();
    const event = { ...terminal(), source: "browser-ui" as const, nativeCompletedAt: null, occurredAt: Date.now() - 5000 };
    transport.terminal(event);
    await vi.waitFor(() => expect(h.delivered).toHaveLength(1));
    expect(h.receiver.sessions()[0]?.updatedAt).toBe(event.occurredAt);
    transport.terminal({ ...event, observedAt: Date.now() });
    transport.snapshot({ threadId: "cloud-1", title: "Cloud test", status: "idle", messages: [] }, Date.now());
    await vi.waitFor(() => expect(h.receiver.sessions()[0]?.status).toBe("idle"));
    expect(h.receiver.sessions()[0]?.updatedAt).toBe(event.occurredAt);
    expect(h.delivered).toHaveLength(1);
  });
  it("rejects an incorrect local capability and never accepts an outbound command", async () => {
    const h = await setup();
    const denied = await raw(h.path, h.config, { capability: "c".repeat(64) });
    await waitClose(denied.socket);
    const command = await raw(h.path, h.config);
    command.socket.write(`${JSON.stringify({ version: 1, id: "send", streamId: command.streamId, kind: "turn.submit", text: "must not send" })}\n`);
    await waitClose(command.socket); expect(h.delivered).toHaveLength(0);
  });
  it("rejects another chat, retired streams, stale alerts and oversized frames", async () => {
    const h = await setup();
    for (const change of ["thread", "stream", "oversize"]) {
      const wire = await raw(h.path, h.config), event = terminal();
      const payload = { version: 1, kind: "terminal", id: event.eventId, streamId: change === "stream" ? randomUUID() : wire.streamId,
        event: { ...event, threadId: change === "thread" ? "not-allowed" : event.threadId } };
      wire.socket.write(change === "oversize" ? "x".repeat(300_000) : `${JSON.stringify(payload)}\n`);
      await waitClose(wire.socket);
    }
    const transport = new DesktopCloudTransport(h.config, desktopCloudSocketPath(h.path), vi.fn());
    transport.start(); transport.terminal({ ...terminal(), observedAt: Date.now() - 120_000 });
    cleanup.push(async () => { transport.close(); });
    expect(h.delivered).toHaveLength(0);
  });
  it("exposes read-only sessions, caches chat snapshots and survives missing desktop state", async () => {
    const h = await setup(), transport = new DesktopCloudTransport(h.config, desktopCloudSocketPath(h.path), vi.fn());
    cleanup.push(async () => { transport.close(); }); transport.start();
    expect(h.receiver.owns("cloud-1")).toBe(true);
    expect(h.receiver.snapshot("cloud-1").status).toBe("notLoaded");
    transport.snapshot({ threadId: "cloud-1", title: "Cloud test", status: "idle", messages: [] }, Date.now());
    await vi.waitFor(() => expect(h.snapshot).toHaveBeenCalledWith("cloud-1"));
    expect(h.receiver.sessions()[0]).toMatchObject({ status: "idle", canAcceptDirectInput: false, watchReady: false });
    transport.reset();
    await vi.waitFor(() => expect(h.receiver.snapshot("cloud-1").status).toBe("notLoaded"));
  });
  it("fails closed on public configuration permissions or a changed watch pairing", async () => {
    const h = await setup(); await chmod(h.path, 0o644);
    await expect(readDesktopCloudConfig(h.path)).rejects.toThrow("private");
    await chmod(h.path, 0o600); await h.receiver.close();
    const wrongPair = new DesktopCloudReceiver({ ...pairing, watchPublicKey: "replacement-watch" }, vi.fn(), vi.fn(), h.path, vi.fn());
    await wrongPair.start(); cleanup.push(() => wrongPair.close());
    expect(wrongPair.owns("cloud-1")).toBe(true);
    expect(wrongPair.sessions()[0]?.status).toBe("notLoaded");
    await expect(stat(desktopCloudSocketPath(h.path))).rejects.toMatchObject({ code: "ENOENT" });
  });
});

it("routes observed cloud native voice through the paired socket without exposing unobserved targets",async()=>{
 const h=await setup(false, { autoCloudChats: true }),id="00000000-0000-4000-8000-000000000001",commands=vi.fn(),events=vi.fn(async()=>{});
 h.receiver.setVoiceHandlers(events,async()=>{});
 const transport=new DesktopCloudTransport(h.config,desktopCloudSocketPath(h.path),vi.fn(),undefined,commands);
 cleanup.push(async()=>{transport.close();});transport.start();
 expect(h.receiver.nativeVoiceTarget(id)).toBeNull();
 transport.snapshot({threadId:id,title:"Cloud voice",status:"idle",nativeVoice:true,messages:[]},Date.now());
 await vi.waitFor(()=>expect(h.receiver.nativeVoiceAvailable(id)).toBe(true));
 h.receiver.voiceCommand({version:1,kind:"native-voice",action:"start",callId:"cloud",threadId:id,sdp:"v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111",expiresAt:Date.now()+45000});
 await vi.waitFor(()=>expect(commands).toHaveBeenCalledWith(expect.objectContaining({threadId:id,action:"start"})));
 transport.voiceEvent({callId:"cloud",threadId:id,state:"accepted"});await vi.waitFor(()=>expect(events).toHaveBeenCalledOnce());
 expect(h.receiver.nativeVoiceAvailable("unobserved")).toBe(false);
 transport.close();await vi.waitFor(()=>expect(h.receiver.nativeVoiceAvailable(id)).toBe(false));
});

it('only an authenticated not-sent result proves rejection before Send',async()=>{
 const h=await setup(true);
 const transport=new DesktopCloudTransport(h.config,desktopCloudSocketPath(h.path),vi.fn(),async command=>({
   requestId:command.requestId,threadId:command.threadId,outcome:'rejected' as const,message:'Settings unavailable; nothing was sent.',notSent:true as const}));
 cleanup.push(async()=>transport.close());transport.start();
 transport.snapshot({threadId:'cloud-1',title:'Cloud',status:'idle',inputReady:true,messages:[]},Date.now());
 await vi.waitFor(()=>expect(h.receiver.sessions()[0]?.canAcceptDirectInput).toBe(true));
 await expect(h.receiver.submitText('cloud-1','never-clicked','Hello',true)).rejects.toBeInstanceOf(BrowserSendNotSentError);
});
it('routes only the matching live question while the ordinary composer is busy',async()=>{
 const h=await setup(true),sent=vi.fn(async(command)=>({requestId:command.requestId,threadId:command.threadId,outcome:'accepted' as const,message:'Seen',messageId:'answer'}));
 const transport=new DesktopCloudTransport(h.config,desktopCloudSocketPath(h.path),vi.fn(),sent);cleanup.push(async()=>transport.close());transport.start();
 const id='browser-question:00000000-0000-4000-8000-000000000001';
 transport.snapshot({threadId:'cloud-1',title:'Cloud test',status:'active',inputReady:false,messages:[{id,turnId:'t',role:'assistant',kind:'message',text:'Question',phase:'commentary',approvalId:null,canControl:false,resolved:true,questionItemId:id,questions:[{title:'Choose',options:['One','Two']}],answered:false}]},Date.now());
 await vi.waitFor(()=>expect(h.receiver.snapshot('cloud-1').messages.at(-1)?.questionItemId).toBe(id));
 await expect(h.receiver.submitText('cloud-1','q1','Two',false,{questionItemId:id})).resolves.toMatchObject({outcome:'accepted'});
 expect(sent.mock.calls[0]?.[0]).toMatchObject({questionItemId:id,text:'Two'});
 await expect(h.receiver.submitText('cloud-1','q2','Two',false,{questionItemId:id.replace(/1$/,'2')})).rejects.toThrow('changed');
 await expect(h.receiver.submitText('cloud-1','normal','Hello')).rejects.toThrow('empty composer');expect(sent).toHaveBeenCalledOnce();
});
it('refuses a real send while the chat\'s page is in use by a Watch call, as not sent, and leaves checks alone',async()=>{
 const h=await setup(true);const{BrowserSendNotSentError}=await import('../src/desktop-cloud-receiver.js');
 h.receiver.setSendGuard(threadId=>threadId==='cloud-1'?'On a call: nothing was sent.':null);
 await expect(h.receiver.submitText('cloud-1','r1','Hello')).rejects.toBeInstanceOf(BrowserSendNotSentError);
 await expect(h.receiver.submitText('cloud-1','r1','Hello')).rejects.toThrow('On a call: nothing was sent.');
 await expect(h.receiver.submitText('cloud-1','r1','Hello',true)).rejects.not.toThrow('On a call');
});

it.each([true,false])('keeps receipt reads separate from the exclusive new-send slot (held checkOnly=%s)',async heldCheck=>{
 const h=await setup(true);let finish!: (value: {requestId:string;threadId:string;outcome:"accepted";message:string})=>void;
 const onSend=vi.fn(async command=>command.requestId==='held'?await new Promise<{requestId:string;threadId:string;outcome:"accepted";message:string}>(resolve=>{finish=resolve;}):
   {requestId:command.requestId,threadId:command.threadId,outcome:'accepted' as const,message:'Confirmed'});
 const transport=new DesktopCloudTransport(h.config,desktopCloudSocketPath(h.path),vi.fn(),onSend);
 cleanup.push(async()=>{transport.close();});transport.start();
 transport.snapshot({threadId:'cloud-1',title:'Cloud',status:'idle',inputReady:true,messages:[]},Date.now());
 await vi.waitFor(()=>expect(h.receiver.sessions()[0]?.canAcceptDirectInput).toBe(true));
 const held=h.receiver.submitText('cloud-1','held','Held original',heldCheck);
 try{
  await vi.waitFor(()=>expect(onSend).toHaveBeenCalledOnce());
  if(!heldCheck)await expect(h.receiver.submitText('cloud-1','competing-send','Another prompt')).rejects.toThrow('already in progress');
  await expect(h.receiver.submitText('cloud-1','independent','Other saved original',!heldCheck)).resolves.toMatchObject({outcome:'accepted'});
  expect(onSend).toHaveBeenCalledTimes(2);
 }finally{
  finish({requestId:'held',threadId:'cloud-1',outcome:'accepted',message:'Confirmed'});await held;
 }
});

it('retains native queue evidence without treating it as provider acceptance',async()=>{
 const h=await setup(true),queue={id:'browser-queue:doc:1',state:'sending' as const};
 const transport=new DesktopCloudTransport(h.config,desktopCloudSocketPath(h.path),vi.fn(),async command=>({requestId:command.requestId,threadId:command.threadId,
  outcome:'uncertain' as const,browserQueue:queue,message:'This reply is waiting in the desktop queue. Delivery is unconfirmed.'}));
 cleanup.push(async()=>transport.close());transport.start();
 transport.snapshot({threadId:'cloud-1',title:'Cloud',status:'idle',inputReady:true,messages:[],browserQueue:[{...queue,text:'Hello'}]},Date.now());
 await vi.waitFor(()=>expect(h.receiver.sessions()[0]?.watchReady).toBe(true));
 await expect(h.receiver.submitText('cloud-1','original','Hello')).rejects.toMatchObject({result:{outcome:'uncertain',browserQueue:queue}});
 await expect(h.receiver.submitText('cloud-1','original','Hello',true)).rejects.toBeInstanceOf(BrowserSendUncertainError);
 expect(h.receiver.snapshot('cloud-1').browserQueue).toEqual([{...queue,text:'Hello'}]);
});

it("reports native readiness without treating stale or disconnected observations as ready", async () => {
  const h = await setup(false, { autoCloudChats: true }), transport = new DesktopCloudTransport(h.config, desktopCloudSocketPath(h.path), vi.fn());
  cleanup.push(async () => transport.close());
  expect(h.receiver.nativeVoiceReadiness("cloud-1")).toBe("receiver-disconnected");
  transport.start();
  transport.snapshot({ threadId: "cloud-1", title: "Cloud", status: "idle", nativeVoice: false,
    nativeVoiceReadiness: "previous-call-closing", messages: [] }, Date.now());
  await vi.waitFor(() => expect(h.receiver.nativeVoiceReadiness("cloud-1")).toBe("previous-call-closing"));
  expect(h.receiver.nativeVoiceAvailable("cloud-1")).toBe(false);
  expect(h.receiver.nativeVoiceReadiness("unobserved")).toBe("page-unobserved");
  const realNow = Date.now(); const clock = vi.spyOn(Date, "now").mockReturnValue(realNow + 120_000);
  try {
    expect(h.receiver.nativeVoiceReadiness("cloud-1")).toBe("stale-observation");
    expect(h.receiver.nativeVoiceAvailable("cloud-1")).toBe(false);
  } finally { clock.mockRestore(); }
  transport.close();
  await vi.waitFor(() => expect(h.receiver.nativeVoiceReadiness("cloud-1")).toBe("receiver-disconnected"));
});


describe("voice compact picker evidence", () => {
  it("keeps compact effort separate from the slider and rejects stale or disconnected observations", () => {
    const receiver = Object.create(DesktopCloudReceiver.prototype) as DesktopCloudReceiver & Record<string, unknown>;
    const now=Date.now(), threadId="00000000-0000-4000-8000-000000000001";
    const snapshot={status:"idle",statusSourceId:"source",cloudModel:"GPT-6.1 Terra",cloudEffort:{index:2,label:"Extended"},voiceButtonEffort:"High"};
    Object.assign(receiver,{active:{},snapshots:new Map([[threadId,{snapshot,observedAt:now}]])});
    expect(receiver.voiceButtonSelection(threadId)).toEqual({model:"GPT-6.1 Terra",effort:"High",sourceId:"source",observedAt:now});
    Object.assign(receiver,{snapshots:new Map([[threadId,{snapshot,observedAt:now-10_001}]])});
    expect(receiver.voiceButtonSelection(threadId)).toBeNull();
    Object.assign(receiver,{active:null,snapshots:new Map([[threadId,{snapshot,observedAt:now}]])});
    expect(receiver.voiceButtonSelection(threadId)).toBeNull();
  });
});
