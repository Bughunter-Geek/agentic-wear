import {it,expect,vi} from 'vitest';
import {mkdtemp,rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {BridgeService} from '../dist/bridge-service.js';
import {cloudHistoryPayloads} from '../dist/cloud-history-push.js';
import {cloudCapabilitiesSchema} from '../dist/cloud-picker.js';
import {TurnReceipts} from '../dist/turn-receipts.js';
import {NativeCloudText} from '../dist/cloud-text-native.js';
import {RECOVERY_REVISION_PREFIX} from '../dist/cloud-recovery-picker.js';
import {LiveVoice} from '../dist/live-voice.js';
import {ClientOwnedCloudVoice} from '../dist/cloud-client-owned-voice.js';
import {realtimeClosureConfirmed} from '../dist/realtime-closure.js';
import {BrowserCloudObserver} from '../dist/browser-cloud-observer.js';
import {CloudActivity} from '../dist/cloud-activity.js';
const id='11111111-1111-4111-8111-111111111111',threadId='22222222-2222-4222-8222-222222222222';
const offer='v=0\r\nm=audio';
const crypto={sealLocal:async(_id,v)=>v,openLocal:async(_id,v)=>v};
const closed=session=>({data:[{type:'realtime',item:{type:'realtimeSessionClosed',realtimeSessionId:session,outcome:'ended'}}],nextCursor:null});
const tick=()=>new Promise(r=>setImmediate(r));

it('budgets a complete browser catalog with and without messages, retaining full content',()=>{
 const models=Array.from({length:24},(_,i)=>`Catalog model ${i} general purpose`);
 const cap=cloudCapabilitiesSchema.parse({revision:'browser',scope:{threadId,host:'chatgpt.com',provider:null,sourceId:id,model:models[0]},observedAt:1,modelsObservedAt:1,effortsObservedAt:1,modelsComplete:true,effortsComplete:true,models,efforts:[{value:'high',label:'High',index:0}]});
 for(const messages of [[],[{id:'m',turnId:'t',role:'assistant',kind:'message',text:'Test',phase:'final_answer',approvalId:null,canControl:false,resolved:true}]]){
  const {full,inline}=cloudHistoryPayloads({threadId,title:'Chat',status:'idle',cloudModels:models,cloudCapabilities:cap,messages},1,'refresh');
  expect(full.cloudCapabilities).toEqual(cap);expect(full.messages).toEqual(messages);
  expect(inline.cloudCapabilities).toBeUndefined();expect(inline.requestId).toBeUndefined();expect(inline.partial).toBe(true);
  expect(Buffer.byteLength(JSON.stringify(inline))).toBeLessThanOrEqual(1900);
 }
 const messages=[{id:'m'.repeat(1000),turnId:'t'.repeat(1000),role:'assistant',kind:'message',text:'Short',phase:'final_answer',approvalId:null,canControl:false,resolved:true}];
 const {full,inline}=cloudHistoryPayloads({threadId,title:'Chat',status:'active',messages},1,'refresh');
 expect(full.messages).toEqual(messages);expect(inline.historyLoading).toBe(true);expect(inline.partial).toBe(true);
 expect(Buffer.byteLength(JSON.stringify(inline))).toBeLessThanOrEqual(1900);
});

it.each([true,false])('retains explicit speed %s in transient local recovery',async fastMode=>{
 const service=Object.create(BridgeService.prototype),queued=[];
 Object.assign(service,{appServer:{submitTurn:async()=>{throw Error('No rollout found for thread audit');}},config:{defaultCwd:'/tmp'},send:async()=>{},sendSessions:async()=>{},storePendingTurn:async p=>{queued.push(p);}});
 await service.handleWatchPayload({version:1,kind:'turn.submit',requestId:id,threadId,text:'Audit',model:'model',effort:'high',followUpAction:'steer',fastMode});
 expect(queued[0].fastMode).toBe(fastMode);
});

it.each([true,false])('recovers the exact native receipt with explicit speed %s',async fastMode=>{
 const dir=await mkdtemp(join(tmpdir(),'aw-fixed-receipt-'));
 try {
  const ledger=new TurnReceipts(dir,crypto),selection={model:'model',effort:'high'},request={requestId:id,threadId,text:'Audit',selection,fastMode};
  const receipt={version:1,kind:'turn.accepted',requestId:id,threadId,state:'running',nativeTurnId:'turn',selectionApplied:false,message:'Accepted'};
  await ledger.begin(id,request);await ledger.finish(id,receipt);
  const service=Object.create(BridgeService.prototype),send=vi.fn(async()=>{});
  Object.assign(service,{turnReceipts:{get:async()=>null},nativeCloudText:new NativeCloudText(async()=>{throw Error('No network');},ledger),send});
  await service.replayTurnReceipt({version:1,kind:'turn.submit',requestId:id,threadId,text:'Audit',fastMode,cloudSelection:{model:'model',effort:{value:'high'},capability:{revision:RECOVERY_REVISION_PREFIX+'audit',scope:{model:'model'}}}});
  expect(send).toHaveBeenCalledWith(receipt);
 }finally{await rm(dir,{recursive:true,force:true});}
});

it('serializes overlapping receipt completions across ledger instances and retains the first outcome',async()=>{
 const dir=await mkdtemp(join(tmpdir(),'aw-fixed-race-'));
 try {
  const slow={...crypto,sealLocal:async(i,v)=>{if(v.response)await tick();return crypto.sealLocal(i,v);}};
  const first=new TurnReceipts(dir,slow),second=new TurnReceipts(dir,slow),request={text:'Audit'},accepted={kind:'turn.accepted',state:'running'};
  await first.begin(id,request);
  const results=await Promise.all([first.finish(id,accepted),second.finish(id,{kind:'turn.error',message:'late'})]);
  expect(results).toEqual([accepted,accepted]);expect((await first.get(id,request)).response).toEqual(accepted);
 }finally{await rm(dir,{recursive:true,force:true});}
});

it('does not let an earlier terminal hide a newer active browser turn',()=>{
 const activity=new CloudActivity();let snapshot;
 const observer=new BrowserCloudObserver({threadId,title:'Audit',sendEnabled:true},(s,at)=>{snapshot=s;activity.observe('page:a','page',s.status,at,s.activeTurnId);},e=>activity.observe('terminal','terminal','idle',e.occurredAt,e.turnId));
 const now=Date.now(),done=n=>({id:n,reply:'Reply',completed:true,evidence:'response-actions-without-stop'}),pending=n=>({id:n,reply:'',completed:false,evidence:null});
 const base={version:1,kind:'observation',url:'https://chatgpt.com/local/'+threadId,documentId:id,extractionMs:0,visibility:'hidden',blocked:false,inputReady:true};
 observer.accept({...base,observedAt:now,turns:[done('baseline')],generationActive:false});
 observer.accept({...base,observedAt:now+1,turns:[done('baseline'),pending('old')],generationActive:true});
 observer.accept({...base,observedAt:now+2,turns:[done('baseline'),done('old'),pending('new')],generationActive:true});
 expect(snapshot.activeTurnId).toBe('new');expect(activity.status(now+2)).toBe('active');
 observer.accept({...base,observedAt:now+3,turns:[done('baseline'),done('old'),done('new')],generationActive:false});
 expect(activity.status(now+3)).toBe('idle');
});

it('dispatches heartbeat and stop while slow work is pending, preserving ordinary command order',async()=>{
 let release;const blocked=new Promise(r=>{release=r;});const handled=[];
 const service=Object.create(BridgeService.prototype);
 Object.assign(service,{nativeDotVoice:{owns:()=>false},crypto:{decrypt:async e=>e.payload},replayGuard:{claim:async()=>true},
  handleAuthenticatedCommand:async p=>{handled.push(p.kind);if(p.kind==='transcription.create')await blocked;}});
 const receive=payload=>service.onEnvelope({messageId:payload.kind,sentAt:Date.now(),payload:{version:1,requestId:payload.kind,...payload}});
 try{
  await receive({kind:'transcription.create',threadId,audioBase64:Buffer.alloc(1024).toString('base64'),mimeType:'audio/mp4'});await receive({kind:'live.capability',threadId});
  await receive({kind:'live.heartbeat',callId:id});await receive({kind:'live.stop',callId:id});
  expect(handled).toEqual(['transcription.create','live.heartbeat','live.stop']);
  release();await service.commandLane;expect(handled.at(-1)).toBe('live.capability');
 }finally{release();await tick();}
});

it('requires exact canonical closure evidence; missing, foreign, malformed and repeated cursors retain the fence',async()=>{
 expect(await realtimeClosureConfirmed(async()=>closed(id),threadId,id)).toBe(true);
 for(const response of [closed('foreign'),{data:[]},null,{data:[],nextCursor:'repeat'}])
  expect(await realtimeClosureConfirmed(async()=>response,threadId,id)).toBe(false);
 const calls=[];expect(await realtimeClosureConfirmed(async(m,p)=>{calls.push([m,p]);return p.cursor?closed(id):{data:[],nextCursor:'next'};},threadId,id)).toBe(true);
 expect(calls.map(c=>c[0])).toEqual(['thread/timeline/list','thread/timeline/list']);
});

it('ignores late local closure and only reconciles the exact stopped session without retrying stop',async()=>{
 let ended=false,now=0;const delivered=[];
 const server={startRealtime:vi.fn(async()=>{}),stopRealtime:vi.fn(async()=>{}),realtimeSessionClosed:vi.fn(async(_t,session)=>ended&&session==='new')};
 const voice=new LiveVoice(server,async p=>{delivered.push(p);},()=>now,()=>{});
 await voice.start('old',threadId,offer,'sol');await voice.stop('old');await voice.start('new',threadId,offer,'sol');
 expect(server.startRealtime).toHaveBeenLastCalledWith(threadId,offer,'sol',undefined,'new');
 await voice.notification('thread/realtime/closed',{threadId,realtimeSessionId:'old'});
 await voice.notification('thread/realtime/closed',{threadId});expect(voice.owns('new')).toBe(true);
 server.stopRealtime.mockRejectedValue(Error('Lost acknowledgement'));
 await expect(voice.stop('new')).rejects.toThrow('Lost');await voice.expire();expect(voice.active).toBe(true);
 ended=true;now=16_000;await voice.expire();expect(voice.active).toBe(false);
 expect(server.stopRealtime).toHaveBeenCalledTimes(2);expect(delivered.at(-1).callId).toBe('new');
});

it('reconciles a lost native-cloud stop using a fresh same-account read without another stop',async()=>{
 let ended=false,now=0,stopCount=0;const methods=[];
 const rpc=()=>({identity:'audit-account',close(){},request:async method=>{
  methods.push(method);
  if(method==='thread/read')return {thread:{id:threadId,model:'model',reasoningEffort:'high'}};
  if(method==='thread/resume')return {thread:{id:threadId},model:'model',reasoningEffort:'high'};
  if(method==='thread/realtime/listVoices')return {voices:{v1:['sol'],v2:['marin'],defaultV1:'sol',defaultV2:'marin'}};
  if(method==='thread/realtime/stop'){stopCount++;throw Error('Lost acknowledgement');}
  if(method==='thread/timeline/list')return ended?closed(id):closed('another-session');
  return {};
 }});
 const voice=new ClientOwnedCloudVoice({owns:()=>true,snapshot:()=>({status:'idle',title:'Audit'})},async()=>rpc(),async o=>{o.beforeDispatch();return {callId:'rtc',sdp:offer};},{attachVoiceTurn:()=>({close(){},event(){}})},()=>null,async()=>{},()=>{},()=>now);
 await voice.start(id,threadId,offer,'sol');await expect(voice.stop(id)).rejects.toThrow('Lost');const before=methods.length;
 await voice.expire();expect(voice.active).toBe(true);ended=true;now=16_000;await voice.expire();
 expect(voice.active).toBe(false);expect(stopCount).toBe(1);expect(methods.slice(before)).toEqual(['thread/timeline/list','thread/timeline/list']);
});

it('a stop during startup preflight prevents later call creation',async()=>{
 let release;const gate=new Promise(r=>{release=r;});let started=false;
 const service=Object.create(BridgeService.prototype);
 Object.assign(service,{liveVoice:{active:false,tracks:()=>false},nativeDotVoice:{active:false,owns:()=>false},cloudVoice:{active:false,owns:()=>false},
  handleWatchPayload:async(p,_at,wanted=()=>true)=>{if(p.kind==='live.start'){await gate;started=wanted();}}});
 const start=service.handleAuthenticatedCommand({version:1,kind:'live.start',requestId:'start',callId:id,threadId,sdp:offer,voice:'sol'});
 await service.handleAuthenticatedCommand({version:1,kind:'live.stop',requestId:'stop',callId:id});
 release();await start;expect(started).toBe(false);
});
