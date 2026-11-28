import { chmod, mkdtemp, rm, writeFile } from 'node:fs/promises';
import { join } from 'node:path';
import { randomUUID } from 'node:crypto';
import { afterEach, expect, it, vi } from 'vitest';
import { DesktopCloudReceiver } from '../src/desktop-cloud-receiver.js';
import { DesktopCloudTransport } from '../src/desktop-cloud-adapter.js';
import { CLOUD_MAX_AGE_MS, cloudFrameSchema, desktopCloudPairBinding, desktopCloudSocketPath, type DesktopCloudConfig } from '../src/desktop-cloud-protocol.js';
const target='00000000-0000-4000-8000-000000000002',source=randomUUID();
const cleanup:(()=>Promise<void>)[]=[];
afterEach(async()=>{vi.useRealTimers();for(const close of cleanup.splice(0).reverse())await close();});
async function setup(autoCloudChats=true){
 const directory=await mkdtemp('/tmp/aw-directory-');await chmod(directory,0o700);cleanup.push(()=>rm(directory,{recursive:true,force:true}));
 const pairing={pairId:'fixture',bridgePublicKey:'fixture',watchPublicKey:'fixture'},path=join(directory,'cloud.json');
 const config:DesktopCloudConfig={version:1,enabled:true,capability:'a'.repeat(64),pairBinding:desktopCloudPairBinding(pairing),targets:[{hostId:'durable',threadId:'dot:fixture',title:'Fixture call',dotNamespace:'a'.repeat(32)}],reconcileMs:2000,autoCloudChats};
 await writeFile(path,JSON.stringify(config),{mode:0o600});
 const snapshot=vi.fn(),voice=vi.fn(),send=vi.fn(),open=vi.fn(async(command:{requestId:string;threadId:string})=>{
  transport.snapshot({threadId:command.threadId,title:'Engineering fixture',status:'idle',inputReady:false,messages:[]},Date.now());
  return {requestId:command.requestId,threadId:command.threadId,opened:true};
 });
 const receiver=new DesktopCloudReceiver(pairing,vi.fn(),snapshot,path,vi.fn()),inventory=vi.fn();receiver.setSessionsChangedHandler(inventory);await receiver.start();cleanup.push(()=>receiver.close());
 const transport=new DesktopCloudTransport(config,desktopCloudSocketPath(path),vi.fn(),send,voice,vi.fn(),open);cleanup.push(async()=>transport.close());transport.start();
 const catalog=(working=true,at=Date.now())=>transport.directory([{threadId:target,title:'Engineering fixture',working}],at,source);
 return {receiver,transport,catalog,open,send,voice,snapshot,inventory};
}
it('discovers a working engineering task without a page, with no send, voice or approval authority',async()=>{
 const h=await setup();const now=Date.now();h.catalog(true,now);
 await vi.waitFor(()=>expect(h.receiver.owns(target)).toBe(true));
 expect(h.receiver.sessions().find(s=>s.id===target)).toMatchObject({title:'Engineering fixture',status:'active',source:'cloud',updatedAt:now,ownedByWear:false,canAcceptDirectInput:false,watchReady:false});
 expect(h.receiver.snapshot(target)).toMatchObject({status:'notLoaded',historyLoading:true,messages:[],paragraphs:[]});
 expect(h.receiver.nativeVoiceTarget(target)).toBeNull();
 await expect(h.receiver.submitText(target,'no-page','Hello')).rejects.toThrow();
 expect(h.open).not.toHaveBeenCalled();expect(h.send).not.toHaveBeenCalled();expect(h.voice).not.toHaveBeenCalled();expect(h.snapshot).not.toHaveBeenCalled();
 await h.receiver.ensureOpen(target);expect(h.open).toHaveBeenCalledOnce();expect(h.open.mock.calls[0]?.[0]).toMatchObject({threadId:target});
 expect(h.receiver.sessions().find(s=>s.id===target)?.watchReady).toBe(false);
});
it('an explicit selected chat receives real history after opening while the separate call target remains unchanged',async()=>{
 const h=await setup();h.transport.snapshot({threadId:'dot:fixture',title:'Fixture call',status:'idle',nativeVoice:true,messages:[]},Date.now());h.catalog();
 await vi.waitFor(()=>expect(h.receiver.nativeVoiceAvailable('dot:fixture')).toBe(true));
 await vi.waitFor(()=>expect(h.receiver.owns(target)).toBe(true));
 const call=h.receiver.snapshot('dot:fixture');await h.receiver.ensureOpen(target);
 h.transport.snapshot({threadId:target,title:'Engineering fixture',status:'active',inputReady:false,messages:[{id:'m',turnId:'t',role:'assistant',kind:'message',text:'Working update',phase:'commentary',approvalId:null,canControl:false,resolved:true}]},Date.now());
 await vi.waitFor(()=>expect(h.receiver.snapshot(target).paragraphs[0]?.text).toBe('Working update'));
 expect(h.receiver.snapshot('dot:fixture')).toEqual(call);expect(h.voice).not.toHaveBeenCalled();expect(h.send).not.toHaveBeenCalled();
 await h.receiver.ensureOpen(target);expect(h.open).toHaveBeenCalledTimes(2);
});
it('idle entries do not invent activity, Working ends immediately, and disconnected/expired status is not sticky',async()=>{
 const h=await setup();h.catalog(false);await vi.waitFor(()=>expect(h.receiver.owns(target)).toBe(true));
 expect(h.receiver.sessions().find(s=>s.id===target)).toMatchObject({status:'idle',updatedAt:0});
 const now=Date.now();h.catalog(true,now);await vi.waitFor(()=>expect(h.receiver.sessions().find(s=>s.id===target)?.status).toBe('active'));
 h.catalog(false);await vi.waitFor(()=>expect(h.receiver.sessions().find(s=>s.id===target)?.status).toBe('idle'));
 expect(h.receiver.sessions().find(s=>s.id===target)?.updatedAt).toBe(now);
 vi.useFakeTimers({toFake:['Date']});vi.setSystemTime(Date.now()+CLOUD_MAX_AGE_MS+1);
 expect(h.receiver.sessions().find(s=>s.id===target)?.status).toBe('notLoaded');
 await expect(h.receiver.ensureOpen(target)).rejects.toThrow('discovery');expect(h.open).not.toHaveBeenCalled();
});
it('rejects stale catalog and respects disabled discovery; reset revokes known metadata',async()=>{
 const h=await setup();h.catalog(true,Date.now()-CLOUD_MAX_AGE_MS-1);await new Promise(r=>setTimeout(r,200));expect(h.receiver.owns(target)).toBe(false);
 h.catalog();await vi.waitFor(()=>expect(h.receiver.owns(target)).toBe(true));h.transport.reset();await vi.waitFor(()=>expect(h.receiver.owns(target)).toBe(false),{timeout:2500});
 const disabled=await setup(false);disabled.catalog();await new Promise(r=>setTimeout(r,200));expect(disabled.receiver.owns(target)).toBe(false);
});
it('bounds and validates directory metadata independently of the snapshot/send protocol',()=>{
 const frame={version:1,kind:'directory',id:'fixture',streamId:source,sourceId:source,observedAt:Date.now(),entries:[{threadId:target,title:'Task',working:true}]};
 expect(cloudFrameSchema.safeParse(frame).success).toBe(true);
 for(const entries of [[{...frame.entries[0],threadId:'dot:fixture'}],[{...frame.entries[0],working:'yes'}],Array(65).fill(frame.entries[0]),[{...frame.entries[0],messages:['private']}]] )expect(cloudFrameSchema.safeParse({...frame,entries}).success).toBe(false);
});
it('state transitions outrank stale heartbeats from either the page or sidebar',async()=>{
 const h=await setup();const at=Date.now();h.catalog(false,at);
 await vi.waitFor(()=>expect(h.receiver.owns(target)).toBe(true));
 const page={threadId:target,title:'Engineering fixture',status:'idle' as const,inputReady:true,messages:[]};
 h.transport.snapshot(page,at+1);
 await vi.waitFor(()=>expect(h.receiver.sessions().find(s=>s.id===target)?.watchReady).toBe(true));
 h.transport.directory([{threadId:target,title:'New sidebar heartbeat',working:true}],at+2,source);
 await vi.waitFor(()=>expect(h.receiver.sessions().find(s=>s.id===target)?.title).toBe('New sidebar heartbeat'),{timeout:3000});
 expect(h.receiver.sessions().find(s=>s.id===target)?.status).toBe('active');
 expect(h.receiver.snapshot(target).status).toBe('active');
 h.transport.snapshot(page,at+3);
 await vi.waitFor(()=>expect(h.snapshot).toHaveBeenCalledTimes(2));
 expect(h.receiver.sessions().find(s=>s.id===target)?.status).toBe('active');
 h.transport.snapshot({...page,status:'active'},at+4);
 await vi.waitFor(()=>expect(h.snapshot).toHaveBeenCalledTimes(3));
 h.transport.snapshot(page,at+5);
 await vi.waitFor(()=>expect(h.receiver.snapshot(target).status).toBe('idle'));
 h.transport.directory([{threadId:target,title:'Unchanged stale work',working:true}],at+6,source);
 await vi.waitFor(()=>expect(h.receiver.sessions().find(s=>s.id===target)?.title).toBe('Unchanged stale work'),{timeout:3000});
 expect(h.receiver.sessions().find(s=>s.id===target)?.status).toBe('idle');
 const activity=h.receiver.sessions().find(s=>s.id===target)?.updatedAt;
 h.transport.directory([{threadId:target,title:'Another heartbeat',working:true}],at+7,source);
 await vi.waitFor(()=>expect(h.receiver.sessions().find(s=>s.id===target)?.title).toBe('Another heartbeat'),{timeout:3000});
 expect(h.receiver.sessions().find(s=>s.id===target)?.updatedAt).toBe(activity);
});
it('initial sidebar work cannot override a loaded idle page, but a later transition can',async()=>{
 const h=await setup();const at=Date.now();
 h.transport.snapshot({threadId:target,title:'Engineering fixture',status:'idle',inputReady:true,messages:[]},at);
 await vi.waitFor(()=>expect(h.receiver.owns(target)).toBe(true));
 h.transport.directory([{threadId:target,title:'Initial sidebar',working:true}],at+1,source);
 await vi.waitFor(()=>expect(h.receiver.sessions().find(s=>s.id===target)?.title).toBe('Initial sidebar'),{timeout:3000});
 expect(h.receiver.sessions().find(s=>s.id===target)?.status).toBe('idle');
 h.transport.directory([{threadId:target,title:'Idle observed',working:false}],at+2,source);
 await vi.waitFor(()=>expect(h.receiver.sessions().find(s=>s.id===target)?.title).toBe('Idle observed'),{timeout:3000});
 h.catalog(true,at+3);
 await vi.waitFor(()=>expect(h.receiver.sessions().find(s=>s.id===target)?.status).toBe('active'));
});
it('a directory-only chat has loading history rather than an empty active conversation',async()=>{
 const h=await setup();h.catalog(true);await vi.waitFor(()=>expect(h.receiver.owns(target)).toBe(true));
 expect(h.receiver.sessions().find(s=>s.id===target)?.status).toBe('active');
 expect(h.receiver.snapshot(target)).toMatchObject({historyLoading:true,status:'notLoaded',messages:[]});
});
it('a stale second sidebar cannot restart Thinking or bump activity after the first sidebar finishes',async()=>{
 const h=await setup(),at=Date.now(),other=randomUUID();
 h.catalog(true,at);await vi.waitFor(()=>expect(h.receiver.owns(target)).toBe(true));
 h.catalog(false,at+1);await vi.waitFor(()=>expect(h.receiver.sessions().find(s=>s.id===target)?.status).toBe('idle'));
 const activity=h.receiver.sessions().find(s=>s.id===target)?.updatedAt;
 h.transport.directory([{threadId:target,title:'Stale second tab',working:true}],at+2,other);
 await vi.waitFor(()=>expect(h.receiver.sessions().find(s=>s.id===target)?.title).toBe('Stale second tab'));
 expect(h.receiver.sessions().find(s=>s.id===target)).toMatchObject({status:'idle',updatedAt:activity});
});
it('hydrating older messages cannot make an unchanged active page newer than sidebar completion',async()=>{
 const h=await setup(),at=Date.now();
 const page={threadId:target,title:'Fixture',status:'active' as const,inputReady:true,messages:[]};
 h.transport.snapshot(page,at);await vi.waitFor(()=>expect(h.receiver.owns(target)).toBe(true));
 h.catalog(true,at+1);await vi.waitFor(()=>expect(h.receiver.sessions().find(s=>s.id===target)?.title).toBe('Engineering fixture'));
 h.catalog(false,at+2);await vi.waitFor(()=>expect(h.receiver.sessions().find(s=>s.id===target)?.status).toBe('idle'));
 h.transport.snapshot({...page,messages:[{id:'old',turnId:'old',role:'assistant',kind:'message',text:'Older history',phase:'final_answer',approvalId:null,canControl:false,resolved:true}]},at+3);
 await vi.waitFor(()=>expect(h.snapshot).toHaveBeenCalledTimes(2));
 expect(h.receiver.sessions().find(s=>s.id===target)?.status).toBe('idle');
});
it('keeps simultaneous page sources separate through the coalescing transport',async()=>{
 const h=await setup(),at=Date.now(),a=randomUUID(),b=randomUUID();
 const page={threadId:target,title:'Fixture',status:'active' as const,messages:[]};
 h.transport.snapshot({...page,statusSourceId:a},at);
 h.transport.snapshot({...page,statusSourceId:b},at+1);
 await vi.waitFor(()=>expect(h.snapshot).toHaveBeenCalledTimes(2));
 h.transport.snapshot({...page,statusSourceId:a,status:'idle'},at+2);
 h.transport.snapshot({...page,statusSourceId:b},at+3);
 await vi.waitFor(()=>expect(h.snapshot).toHaveBeenCalledTimes(4));
 expect(h.receiver.sessions().find(s=>s.id===target)?.status).toBe('idle');
 expect(h.receiver.snapshot(target).status).toBe('idle');
});
it('signals live list updates for sidebar and page observations without requiring a Watch refresh',async()=>{
 const h=await setup();h.catalog();await vi.waitFor(()=>expect(h.inventory).toHaveBeenCalledOnce());
 h.catalog(false);await vi.waitFor(()=>expect(h.inventory).toHaveBeenCalledTimes(2));
 h.transport.snapshot({threadId:target,title:'Fixture',status:'idle',messages:[]},Date.now());
 await vi.waitFor(()=>expect(h.inventory).toHaveBeenCalledTimes(3));
});

it('shares concurrent selections and waits for matching fresh history rather than tab-open acknowledgement',async()=>{
 const h=await setup();h.catalog(false);await vi.waitFor(()=>expect(h.receiver.owns(target)).toBe(true));
 h.open.mockImplementationOnce(async command=>({requestId:command.requestId,threadId:command.threadId,opened:true}));
 let resolved=false;
 const first=h.receiver.ensureOpen(target),second=h.receiver.ensureOpen(target);
 expect(second).toBe(first);void first.then(()=>{resolved=true;});
 await vi.waitFor(()=>expect(h.open).toHaveBeenCalledOnce());expect(resolved).toBe(false);
 h.transport.snapshot({threadId:target,title:'Fixture',status:'notLoaded',historyLoading:true,messages:[]},Date.now());
 await vi.waitFor(()=>expect(h.snapshot).toHaveBeenCalledOnce());expect(resolved).toBe(false);
 h.transport.snapshot({threadId:target,title:'Fixture',status:'idle',inputReady:true,messages:[]},Date.now());
 await first;expect(resolved).toBe(true);expect(h.receiver.sessions().find(s=>s.id===target)?.watchReady).toBe(true);
});
it('times out missing history within the opening budget without claiming readiness',async()=>{
 const h=await setup();h.catalog(false);await vi.waitFor(()=>expect(h.receiver.owns(target)).toBe(true));
 h.open.mockImplementationOnce(async command=>({requestId:command.requestId,threadId:command.threadId,opened:true}));
 vi.useFakeTimers({toFake:['Date','setTimeout','clearTimeout']});
 const task=h.receiver.ensureOpen(target),rejected=expect(task).rejects.toThrow('within 14 seconds');
 await vi.waitFor(()=>expect(h.open).toHaveBeenCalledOnce());
 await vi.advanceTimersByTimeAsync(14_000);await rejected;
 expect(h.receiver.sessions().find(s=>s.id===target)?.watchReady).toBe(false);
});

it('explicit Dot selection refreshes history without voice or send commands',async()=>{
 const h=await setup();h.catalog();await vi.waitFor(()=>expect(h.receiver.owns(target)).toBe(true));
 await h.receiver.ensureOpen('dot:fixture');
 expect(h.open).toHaveBeenCalledOnce();expect(h.receiver.snapshot('dot:fixture').historyLoading).not.toBe(true);
 expect(h.voice).not.toHaveBeenCalled();expect(h.send).not.toHaveBeenCalled();
});
async function openFailure(id:string,reason?:string){
 const h=await setup();h.catalog();await vi.waitFor(()=>expect(h.receiver.owns(target)).toBe(true));
 h.open.mockImplementationOnce(async command=>({requestId:command.requestId,threadId:command.threadId,opened:false,...(reason?{reason}:{})}) as never);
 return h.receiver.ensureOpen(id).then(()=>null,(error:Error)=>error.message);
}
const OPENING='The receiver could not open this chat.';
it.each([
 ['dot:fixture','no-page',`${OPENING} The Dot is not connected. Open it in Chrome and make sure Chrome is online, then retry.`],
 ['dot:fixture','silent',`${OPENING} The Dot has stopped responding. Reload its tab in Chrome, then retry.`],
 ['dot:fixture','blocked',`${OPENING} Your Dot is not showing in Chrome. You may have disconnected it, or Chrome is signed out or offline (or your VPN is off, if you use one). Open your Dot on chatgpt.com, check it is still connected, then retry.`],
 ['dot:fixture','vpn-off',`${OPENING} Your VPN extension is off in Chrome, so ChatGPT will not show your Dot. Turn it on: your Dot reopens by itself, then retry.`],
 ['dot:fixture','vpn-blocked',`${OPENING} Your VPN extension is on, but ChatGPT will not show your Dot from that location. Pick another location in it: your Dot reopens by itself, then retry.`],
 ['dot:fixture',undefined,`${OPENING} The Dot is probably not connected. Open it in Chrome and make sure Chrome is online, then retry.`],
 [target,'no-page',`${OPENING} Codex is not connected. Open the chat's page in Chrome with the receiver extension on, then retry.`],
 [target,'silent',`${OPENING} Codex has stopped responding. Reload its page in Chrome, then retry.`],
 [target,'blocked',`${OPENING} The Codex page is not ready. It may be signed out, offline or still loading. Check that Chrome is online and signed in, reload the page, then retry.`],
 [target,undefined,`${OPENING} Make sure Codex is connected, finish any draft or call in its receiver tabs, then retry.`],
])('a %s chat that cannot be opened (reason %s) tells the user what to do',async(id,reason,message)=>{
 expect(await openFailure(id,reason)).toBe(message);
});
it('never advises a draft or call for a Dot, whose open does not depend on one',async()=>{
 for(const reason of [undefined,'no-page','silent','blocked'])expect(await openFailure('dot:fixture',reason)).not.toMatch(/draft|call/i);
});
it('rejects a reason outside the closed list, and a reason on a chat that opened, instead of showing anything from it',async()=>{
 const{cloudOpenResultSchema}=await import('../src/desktop-cloud-protocol.js');
 const base={requestId:'r1',threadId:'dot:fixture'};
 expect(cloudOpenResultSchema.safeParse({...base,opened:false}).success).toBe(true);
 for(const reason of ['no-page','silent','blocked'])expect(cloudOpenResultSchema.safeParse({...base,opened:false,reason}).success).toBe(true);
 for(const reason of ['The Dot is offline','','x'.repeat(5000),null,7,'NO-PAGE'])expect(cloudOpenResultSchema.safeParse({...base,opened:false,reason}).success).toBe(false);
 expect(cloudOpenResultSchema.safeParse({...base,opened:true,reason:'blocked'}).success).toBe(false);
 expect(cloudOpenResultSchema.safeParse({...base,opened:false,reason:'blocked',message:'free text'}).success).toBe(false);
});

it('picker refresh waits for advertised current reasoning, not a fresh model-only intermediate snapshot',async()=>{
 const h=await setup();h.catalog(false);await vi.waitFor(()=>expect(h.receiver.owns(target)).toBe(true));
 h.open.mockImplementationOnce(async command=>({requestId:command.requestId,threadId:command.threadId,opened:true}));
 let resolved=false;const task=h.receiver.ensureOpen(target,true);void task.then(()=>{resolved=true;});
 await vi.waitFor(()=>expect(h.open).toHaveBeenCalledOnce());
 const command=h.open.mock.calls[0]![0] as unknown as {expiresAt:number;pickerExpiresAt:number;refreshPicker:boolean};
 expect(command.refreshPicker).toBe(true);expect(command.pickerExpiresAt-command.expiresAt).toBeGreaterThan(7000);
 expect(command.pickerExpiresAt-Date.now()).toBeLessThanOrEqual(13000);
 const now=Date.now(),effort={value:'high',label:'High',index:2};
 const capabilities={revision:'fresh-models',scope:{threadId:target,host:'chatgpt.com' as const,provider:null,sourceId:source,model:'Fixture model'},observedAt:now,
  modelsObservedAt:now,effortsObservedAt:now-60_001,modelsComplete:true,effortsComplete:false,models:['Fixture model'],efforts:[effort]};
 const page={threadId:target,title:'Fixture',status:'idle' as const,inputReady:true,messages:[],cloudModel:'Fixture model',cloudEffort:{label:'High',index:2}};
 h.transport.snapshot({...page,cloudCapabilities:capabilities},Date.now());
 await vi.waitFor(()=>expect(h.snapshot).toHaveBeenCalledTimes(1));expect(resolved).toBe(false);
 h.transport.snapshot({...page,cloudCapabilities:{...capabilities,efforts:[],effortsObservedAt:0}},Date.now());
 await vi.waitFor(()=>expect(h.snapshot).toHaveBeenCalledTimes(2));expect(resolved).toBe(false);
 h.transport.snapshot({...page,cloudCapabilities:{...capabilities,efforts:[{value:'low',label:'Low',index:0}],effortsObservedAt:Date.now()}},Date.now());
 await vi.waitFor(()=>expect(h.snapshot).toHaveBeenCalledTimes(3));expect(resolved).toBe(false);
 h.transport.snapshot({...page,cloudCapabilities:{...capabilities,revision:'fresh-reasoning',effortsObservedAt:Date.now()-1_000}},Date.now());
 await task;expect(resolved).toBe(true);expect(h.send).not.toHaveBeenCalled();expect(h.voice).not.toHaveBeenCalled();
});
it('picker refresh accepts a fresh model without reasoning choices when the browser offers none',async()=>{
 const h=await setup();h.catalog(false);await vi.waitFor(()=>expect(h.receiver.owns(target)).toBe(true));
 h.open.mockImplementationOnce(async command=>({requestId:command.requestId,threadId:command.threadId,opened:true}));
 const task=h.receiver.ensureOpen(target,true);await vi.waitFor(()=>expect(h.open).toHaveBeenCalledOnce());
 const now=Date.now();h.transport.snapshot({threadId:target,title:'Fixture',status:'idle',inputReady:true,messages:[],cloudModel:'Fixture model',cloudCapabilities:{
  revision:'model-only',scope:{threadId:target,host:'chatgpt.com',provider:null,sourceId:source,model:'Fixture model'},observedAt:now,
  modelsObservedAt:now,effortsObservedAt:0,modelsComplete:true,effortsComplete:false,models:['Fixture model'],efforts:[]}},now);
 await task;expect(h.send).not.toHaveBeenCalled();expect(h.voice).not.toHaveBeenCalled();
});

it('accepts cold history at twelve seconds without requiring another Watch refresh',async()=>{
 const h=await setup();h.catalog(false);await vi.waitFor(()=>expect(h.receiver.owns(target)).toBe(true));
 h.open.mockImplementationOnce(async command=>({requestId:command.requestId,threadId:command.threadId,opened:true}));
 vi.useFakeTimers({toFake:['Date','setTimeout','clearTimeout']});
 let resolved=false;const task=h.receiver.ensureOpen(target);void task.then(()=>{resolved=true;});
 await vi.waitFor(()=>expect(h.open).toHaveBeenCalledOnce());
 await vi.advanceTimersByTimeAsync(12_000);expect(resolved).toBe(false);
 const latest={id:'browser:latest',turnId:'latest',role:'assistant' as const,kind:'message' as const,text:'The newest complete reply',phase:'final_answer' as const,approvalId:null,canControl:false as const,resolved:true as const};
 h.transport.snapshot({threadId:target,title:'Fixture',status:'idle',inputReady:true,messages:[latest]},Date.now());
 await task;expect(resolved).toBe(true);expect(h.receiver.snapshot(target).messages.at(-1)?.text).toBe(latest.text);
 expect(h.voice).not.toHaveBeenCalled();expect(h.send).not.toHaveBeenCalled();
});


it('voice capability refresh gets current readiness without a history read or native call', async()=>{
 const h=await setup();const threadId='dot:fixture';
 h.transport.snapshot({threadId,title:'Fixture call',status:'idle',nativeVoice:false,messages:[]},Date.now());
 await vi.waitFor(()=>expect(h.receiver.snapshot(threadId).status).toBe('idle'));
 h.open.mockImplementation(async command=>{
  h.transport.snapshot({threadId,title:'Fixture call',status:'notLoaded',historyLoading:true,nativeVoice:true,messages:[]},Date.now());
  return {requestId:command.requestId,threadId,opened:true};
 });
 expect(await h.receiver.refreshNativeVoice(threadId)).toBe(true);
 expect(h.open.mock.calls[0]?.[0]).toMatchObject({threadId,refreshVoice:true});
 expect(h.send).not.toHaveBeenCalled();expect(h.voice).not.toHaveBeenCalled();
});
it('missing selected voice page cannot become ready or start a call by capability refresh',async()=>{
 const h=await setup();h.transport.snapshot({threadId:'dot:fixture',title:'Fixture call',status:'idle',nativeVoice:false,messages:[]},Date.now());
 await vi.waitFor(()=>expect(h.receiver.snapshot('dot:fixture').status).toBe('idle'));
 h.open.mockImplementation(async command=>({requestId:command.requestId,threadId:command.threadId,opened:false}));
 expect(await h.receiver.refreshNativeVoice('dot:fixture')).toBe(false);
 expect(h.send).not.toHaveBeenCalled();expect(h.voice).not.toHaveBeenCalled();
});

it('sends a settings resync only to a receiver host that announced it, because an older host drops unknown commands',async()=>{
 const {connect}=await import('node:net');
 for(const features of [undefined,['resync-settings']]){
  const directory=await mkdtemp('/tmp/aw-resync-');await chmod(directory,0o700);cleanup.push(()=>rm(directory,{recursive:true,force:true}));
  const pairing={pairId:'fixture',bridgePublicKey:'fixture',watchPublicKey:'fixture'},path=join(directory,'cloud.json');
  const config:DesktopCloudConfig={version:1,enabled:true,capability:'a'.repeat(64),pairBinding:desktopCloudPairBinding(pairing),targets:[{hostId:'durable',threadId:'dot:fixture',title:'Fixture call',dotNamespace:'a'.repeat(32)}],reconcileMs:2000,autoCloudChats:true};
  await writeFile(path,JSON.stringify(config),{mode:0o600});
  const receiver=new DesktopCloudReceiver(pairing,vi.fn(),vi.fn(),path,vi.fn());await receiver.start();cleanup.push(()=>receiver.close());
  const socket=connect(desktopCloudSocketPath(path)),streamId=randomUUID(),lines:Record<string,unknown>[]=[];cleanup.push(async()=>{socket.destroy();});
  let input='';socket.on('data',chunk=>{input+=String(chunk);let n;while((n=input.indexOf('\n'))>=0){lines.push(JSON.parse(input.slice(0,n)) as Record<string,unknown>);input=input.slice(n+1);}});
  await new Promise<void>(resolve=>socket.once('connect',()=>resolve()));
  socket.write(JSON.stringify({version:1,kind:'hello',capability:config.capability,pairBinding:config.pairBinding,streamId,...(features?{features}:{})})+'\n');
  const page=randomUUID();
  socket.write(JSON.stringify(cloudFrameSchema.parse({version:1,id:`snapshot:${target}:${page}`,streamId,kind:'snapshot',observedAt:Date.now(),
   snapshot:{threadId:target,title:'Engineering fixture',status:'idle',inputReady:true,messages:[],statusSourceId:page}}))+'\n');
  await vi.waitFor(()=>expect(receiver.pageSource(target)).toBe(page));
  const asked=receiver.resyncSettings(target);
  if(!features){await expect(asked).resolves.toBe(false);expect(lines.some(line=>line.kind==='open-cloud-chat')).toBe(false);continue;}
  await vi.waitFor(()=>expect(lines.find(line=>line.kind==='open-cloud-chat')).toMatchObject({threadId:target,resyncSettings:true}));
  const command=lines.find(line=>line.kind==='open-cloud-chat')!;
  expect(command).not.toHaveProperty('refreshPicker');
  socket.write(JSON.stringify(cloudFrameSchema.parse({version:1,id:randomUUID(),streamId,kind:'open-result',result:{requestId:command.requestId,threadId:target,opened:true}}))+'\n');
  await expect(asked).resolves.toBe(true);
 }
});
