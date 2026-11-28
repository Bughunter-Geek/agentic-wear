import {spawn, type ChildProcessWithoutNullStreams} from 'node:child_process';
import {createHash,randomUUID} from 'node:crypto';
import {chmod,mkdir,mkdtemp,readFile,rm,stat,writeFile} from 'node:fs/promises';
import {join,resolve} from 'node:path';
import {afterEach,it,expect,vi} from 'vitest';
import {BrowserSendNotSentError,BrowserSendUncertainError,DesktopCloudReceiver} from '../src/desktop-cloud-receiver.js';
import {desktopCloudPairBinding} from '../src/desktop-cloud-protocol.js';
// Child process cold start and the authenticated IPC handshake can exceed the
// default one-second wait. Delivery acknowledgement deadlines stay unchanged.
const cleanup:(()=>Promise<void>)[]=[];
afterEach(async()=>{for(const f of cleanup.reverse())await f();cleanup.length=0;});
it('native host persists send identity, checks uncertainty without resending, and isolates request content',async()=>{
 const home=await mkdtemp('/tmp/aw-native-');cleanup.push(()=>rm(home,{recursive:true,force:true}));
 const dir=join(home,'.agentic-wear');await mkdir(dir,{mode:0o700});await chmod(home,0o700);
 const pairing={pairId:'test',bridgePublicKey:'test',watchPublicKey:'test'},threadId='01a1188b-a850-755b-91ec-717f6182900a';
 const config={version:1,enabled:true,capability:'a'.repeat(64),pairBinding:desktopCloudPairBinding(pairing),targets:[{hostId:'durable',threadId,title:'Test',sendEnabled:true}],reconcileMs:2000};
 const path=join(dir,'desktop-cloud.json');await writeFile(path,JSON.stringify(config),{mode:0o600});
 const receiver=new DesktopCloudReceiver(pairing,vi.fn(),vi.fn(),path,vi.fn());await receiver.start();cleanup.push(()=>receiver.close());
 const key=JSON.parse(await readFile('../browser-receiver/extension/manifest.json','utf8')).key as string;
 const id=createHash('sha256').update(Buffer.from(key,'base64')).digest('hex').slice(0,32).split('').map(c=>String.fromCharCode(97+parseInt(c,16))).join('');
 const commands:Record<string,unknown>[]=[],observations:Record<string,unknown>[]=[];let child:ChildProcessWithoutNullStreams;
 const write=(value:unknown)=>{const b=Buffer.from(JSON.stringify(value)),h=Buffer.alloc(4);h.writeUInt32LE(b.length);child.stdin.write(Buffer.concat([h,b]));};
 const launch=()=>{
  child=spawn(process.execPath,[resolve('../browser-receiver/native-host.bundle.mjs'),`chrome-extension://${id}/`],{env:{...process.env,HOME:home}});
  const owned=child;cleanup.push(async()=>{if(owned.exitCode===null&&owned.signalCode===null){owned.kill();await new Promise<void>(r=>owned.once('exit',()=>r()));}});
  let bytes=Buffer.alloc(0);child.stdout.on('data',(b:Buffer)=>{bytes=Buffer.concat([bytes,b]);while(bytes.length>=4){const n=bytes.readUInt32LE(0);if(bytes.length<n+4)return;const value=JSON.parse(bytes.subarray(4,n+4).toString()) as Record<string,unknown>;bytes=bytes.subarray(n+4);if(value.kind==='observe'&&value.url){observations.push(value);write({...page,observedAt:Date.now()});}if(value.kind==='send'){commands.push(value);write({kind:'send-result',result:{requestId:value.requestId,threadId:value.threadId,outcome:'uncertain',message:'Test lost acknowledgement',verifiedSelection:{model:'GPT-6.1 Sol',effortIndex:2,effortLabel:'Medium'}}});}}});
 };
 const page={version:1,kind:'observation',url:`https://chatgpt.com/local/${threadId}`,documentId:randomUUID(),observedAt:Date.now(),extractionMs:1,visibility:'hidden',blocked:false,inputReady:true,turns:[{id:randomUUID(),prompts:[{id:'old',text:'old prompt',displayText:'> Old question\n\n**Your answer**\nold prompt'}],reply:'old reply',completed:true,evidence:'response-actions-without-stop'}]};
 Object.assign(page,{model:'GPT-6.1 Sol',models:['GPT-6.1 Sol','GPT-6 Astra'],effort:{label:'Medium',index:2,max:4},
  picker:{revision:'fixture:1',model:'GPT-6.1 Sol',modelsObservedAt:Date.now(),effortsObservedAt:Date.now(),modelsComplete:true,effortsComplete:false,
   efforts:[{value:'medium',label:'Medium',index:2}]}});
 const selection={capability:{revision:'fixture:1',scope:{threadId,host:'chatgpt.com' as const,provider:null,sourceId:page.documentId,model:'GPT-6.1 Sol'}},
  model:'GPT-6.1 Sol',effort:{value:'medium',label:'Medium',index:2}};
 launch();write(page);await vi.waitFor(()=>expect(receiver.sessions()[0]?.watchReady).toBe(true), { timeout: 3_000 });
 await receiver.ensureOpen(threadId);await vi.waitFor(()=>expect(observations.at(-1)).toMatchObject({url:page.url,documentId:page.documentId,latest:true}));expect(commands).toHaveLength(0);
 expect(Number(observations.at(-1)?.expiresAt)).toBeGreaterThan(Date.now());
 Object.assign(page,{nativeVoice:true});
 expect(await receiver.refreshNativeVoice(threadId)).toBe(true);
 expect(observations.at(-1)).toMatchObject({url:page.url,documentId:page.documentId,refreshVoice:true});
 expect(observations.at(-1)?.latest).toBeUndefined();expect(commands).toHaveLength(0);
 expect(receiver.snapshot(threadId).messages.find(m=>m.id==='user:old')?.text).toBe('> Old question\n\n**Your answer**\nold prompt');
 await expect(receiver.submitText(threadId,'request-one','Hello')).rejects.toThrow('uncertain');expect(commands).toHaveLength(1);
 await expect(receiver.submitText(threadId,'not-seen','Hello',true)).rejects.toThrow('uncertain');expect(commands).toHaveLength(1);
 write({...page,observedAt:Date.now(),turns:[...page.turns,{...page.turns[0],id:randomUUID(),prompts:[{id:'new',text:'Hello'}]}]});
 await vi.waitFor(()=>expect(receiver.snapshot(threadId).messages.some(m=>m.id==='user:new')).toBe(true));
 await expect(receiver.submitText(threadId,'request-one','Hello',true)).rejects.toBeInstanceOf(BrowserSendUncertainError);
 // Only the exact original request's explicit result may upgrade the receipt.
 write({kind:'send-result',result:{requestId:'request-one',threadId,outcome:'accepted',messageId:'new',nativeTurnId:'exact-turn',message:'Confirmed original request'}});
 await vi.waitFor(async()=>await expect(receiver.submitText(threadId,'request-one','Hello',true)).resolves.toMatchObject({outcome:'accepted',messageId:'new',verifiedSelection:{model:'GPT-6.1 Sol',effortIndex:2,effortLabel:'Medium'}}));expect(commands).toHaveLength(1);
 const previous=child!;previous.kill();await new Promise<void>(r=>previous.once('exit',()=>r()));
 await vi.waitFor(()=>expect(receiver.sessions()[0]?.watchReady).toBe(false));launch();write({...page,observedAt:Date.now()});
 await vi.waitFor(()=>expect(receiver.sessions()[0]?.watchReady).toBe(true), { timeout: 3_000 });
 await expect(receiver.submitText(threadId,'request-one','Hello')).resolves.toMatchObject({outcome:'accepted'});expect(commands).toHaveLength(1);
 await expect(receiver.submitText(threadId,'request-one','Different')).rejects.toThrow('different content');expect(commands).toHaveLength(1);
 // Simulate a result arriving after the first uncertain response removed the
 // in-flight waiter. Never redispatch, create unsolicited receipts, or downgrade.
 await expect(receiver.submitText(threadId,'late-result','Hello late',false,{selection})).rejects.toThrow('uncertain');
 const late={requestId:'late-result',threadId,outcome:'accepted',messageId:'late-message',nativeTurnId:'late-turn',message:'Confirmed late'};
 write({kind:'send-result',result:{...late,threadId:'wrong-thread'}});
 write({kind:'send-result',result:{...late,requestId:'unsolicited'}});
 write({kind:'send-result',result:late});
 write({kind:'send-result',result:{...late,outcome:'uncertain',message:'Stale timeout'}});
 const receiptFile=join(dir,'browser-send-receipts.json');
 await vi.waitFor(async()=>{
  const entries=new Map<string,Record<string,unknown>>((JSON.parse(await readFile(receiptFile,'utf8')) as {entries:[string,Record<string,unknown>][]}).entries);
  expect(entries.has('unsolicited')).toBe(false);
  expect(entries.get('late-result')).toMatchObject({requestedSelection:selection,result:{...late,verifiedSelection:{model:'GPT-6.1 Sol',effortIndex:2,effortLabel:'Medium'}}});
 });
 await expect(receiver.submitText(threadId,'late-result','Hello late',true)).resolves.toMatchObject({outcome:'accepted',messageId:'late-message'});
 await expect(receiver.submitText(threadId,'late-result','Hello late',false,{selection:{capability:selection.capability,model:'GPT-6 Astra'}})).rejects.toThrow('different requested settings');
 expect(commands).toHaveLength(2);
 write({...page,observedAt:Date.now(),turns:[...page.turns,{id:'late-turn',prompts:[{id:'late-message',text:'Hello late'}],reply:'MATCHED_CLOUD_REPLY',completed:true,evidence:'response-actions-without-stop'}]});
 await vi.waitFor(()=>expect(receiver.snapshot(threadId).messages.find(m=>m.role==='assistant'&&m.turnId==='late-turn')).toMatchObject({watchRequestId:'late-result',text:'MATCHED_CLOUD_REPLY'}));
 expect(receiver.snapshot(threadId).messages.filter(m=>m.turnId!== 'late-turn').some(m=>m.watchRequestId==='late-result')).toBe(false);
 const questionId='browser-question:'+randomUUID();
 write({...page,observedAt:Date.now(),inputReady:false,question:{id:questionId,turnId:page.turns[0]!.id,title:'Choose',options:['One','Two']}});
 await vi.waitFor(()=>expect(receiver.snapshot(threadId).messages.at(-1)?.questionItemId).toBe(questionId));
 await expect(receiver.submitText(threadId,'question-first','Two',false,{questionItemId:questionId})).rejects.toThrow('uncertain');
 expect(commands).toHaveLength(3);expect(commands.at(-1)?.questionItemId).toBe(questionId);
 await expect(receiver.submitText(threadId,'question-second','Two',false,{questionItemId:questionId})).rejects.toThrow('already dispatched');
 await expect(receiver.submitText(threadId,'question-first','Two',true,{questionItemId:questionId})).rejects.toThrow('uncertain');
 expect(commands).toHaveLength(3);
 const saved=JSON.parse(await readFile(receiptFile,'utf8')) as {entries:[string,Record<string,unknown>][]};
 expect(new Map(saved.entries).get('question-first')?.questionItemId).toBe(questionId);


});

it('native host ignores unknown pages without exiting and creates dynamic cloud chats from local/<uuid> URLs',async()=>{
 const home=await mkdtemp('/tmp/aw-native-dyn-');cleanup.push(()=>rm(home,{recursive:true,force:true}));
 const dir=join(home,'.agentic-wear');await mkdir(dir,{mode:0o700});await chmod(home,0o700);
 const pairing={pairId:'test',bridgePublicKey:'test',watchPublicKey:'test'},configured='01a1188b-a850-755b-91ec-717f6182900a',dynamic='01a1188b-a850-755b-91ec-717f6182900b';
 const config={version:1,enabled:true,capability:'a'.repeat(64),pairBinding:desktopCloudPairBinding(pairing),targets:[{hostId:'durable',threadId:configured,title:'Test',sendEnabled:true}],reconcileMs:2000};
 const path=join(dir,'desktop-cloud.json');await writeFile(path,JSON.stringify(config),{mode:0o600});
 const receiver=new DesktopCloudReceiver(pairing,vi.fn(),vi.fn(),path,vi.fn());await receiver.start();cleanup.push(()=>receiver.close());
 const key=JSON.parse(await readFile('../browser-receiver/extension/manifest.json','utf8')).key as string;
 const id=createHash('sha256').update(Buffer.from(key,'base64')).digest('hex').slice(0,32).split('').map(c=>String.fromCharCode(97+parseInt(c,16))).join('');
 const child=spawn(process.execPath,[resolve('../browser-receiver/native-host.bundle.mjs'),`chrome-extension://${id}/`],{env:{...process.env,HOME:home}});
 cleanup.push(async()=>{if(child.exitCode===null&&child.signalCode===null){child.kill();await new Promise<void>(r=>child.once('exit',()=>r()));}});
 let exited=false;child.once('exit',()=>{exited=true;});
 const commands:Record<string,unknown>[]=[],opens:Record<string,unknown>[]=[],observes:Record<string,unknown>[]=[],statuses:string[]=[];let bytes=Buffer.alloc(0);
 const write=(value:unknown)=>{const b=Buffer.from(JSON.stringify(value)),h=Buffer.alloc(4);h.writeUInt32LE(b.length);child.stdin.write(Buffer.concat([h,b]));};
 child.stdout.on('data',(b:Buffer)=>{bytes=Buffer.concat([bytes,b]);while(bytes.length>=4){const n=bytes.readUInt32LE(0);if(bytes.length<n+4)return;const value=JSON.parse(bytes.subarray(4,n+4).toString()) as Record<string,unknown>;bytes=bytes.subarray(n+4);
  if(value.kind==='observe'&&value.url)observes.push(value);
  if(value.kind==='send'){commands.push(value);write({kind:'send-result',result:{requestId:value.requestId,threadId:value.threadId,outcome:'accepted',messageId:'m',message:'ok'}});}
  else if(value.kind==='open-cloud-chat'){opens.push(value);write({kind:'open-result',result:{requestId:value.requestId,threadId:value.threadId,opened:true}});write(page(String(value.url)));}
  else if(typeof value.status==='string')statuses.push(value.status);}});
 const page=(url:string,extra:Record<string,unknown>={})=>({version:1,kind:'observation',url,documentId:randomUUID(),observedAt:Date.now(),extractionMs:1,visibility:'hidden',blocked:false,inputReady:true,turns:[{id:randomUUID(),prompts:[{id:'p',text:'hi'}],reply:'r',completed:true,evidence:'response-actions-without-stop'}],...extra});
 write(page(`https://chatgpt.com/c/${dynamic}`));
 await vi.waitFor(()=>expect(statuses).toContain('ignored'));expect(exited).toBe(false);
 write(page(`https://chatgpt.com/local/${dynamic}?x=1`));
 await vi.waitFor(()=>expect(statuses.filter(s=>s==='ignored')).toHaveLength(2));expect(exited).toBe(false);
 const discovered='01a1188b-a850-755b-91ec-717f6182900c';
 write({version:1,kind:'directory-observation',url:'https://chatgpt.com/',documentId:randomUUID(),observedAt:Date.now(),visibility:'hidden',blocked:false,directory:[{threadId:discovered,title:'Homepage task',working:true}]});
 await vi.waitFor(()=>expect(receiver.sessions().find(s=>s.id===discovered)).toMatchObject({title:'Homepage task',status:'active',watchReady:false}));
 expect(receiver.nativeVoiceAvailable(discovered)).toBe(false);expect(receiver.snapshot(discovered).messages).toEqual([]);
 // No page shows this chat, so there is nothing to reload and nothing may be opened for it.
 expect(receiver.pageSource(discovered)).toBeNull();await expect(receiver.resyncSettings(discovered)).resolves.toBe(false);expect(opens).toHaveLength(0);
 await receiver.ensureOpen(discovered);expect(opens).toHaveLength(1);expect(opens[0]?.threadId).toBe(discovered);expect(commands).toHaveLength(0);
 const dotDiscovered='01a1188b-a850-755b-91ec-717f6182900d';
 write({version:1,kind:'directory-observation',url:'https://chatgpt.com/dots/home',documentId:randomUUID(),observedAt:Date.now(),visibility:'hidden',blocked:false,directory:[{threadId:dotDiscovered,title:'Dot sidebar task',working:true}]});
 await vi.waitFor(()=>expect(receiver.sessions().find(s=>s.id===dotDiscovered)).toMatchObject({title:'Dot sidebar task',status:'active',watchReady:false}));
 expect(receiver.nativeVoiceAvailable(dotDiscovered)).toBe(false);
 await receiver.ensureOpen(dotDiscovered);expect(opens).toHaveLength(2);expect(commands).toHaveLength(0);

 write(page(`https://chatgpt.com/local/${dynamic}`,{title:'Dynamic task'}));
 await vi.waitFor(()=>expect(receiver.sessions().find(s=>s.id===dynamic)?.watchReady).toBe(true), { timeout: 3_000 });
 expect(receiver.sessions().find(s=>s.id===dynamic)).toMatchObject({title:'Dynamic task',source:'cloud'});
 await expect(receiver.submitText(dynamic,'req-dyn','Hello')).resolves.toMatchObject({outcome:'accepted'});
 expect(commands).toHaveLength(1);expect(commands[0]).toMatchObject({threadId:dynamic,url:`https://chatgpt.com/local/${dynamic}`});
 // A settings resync reaches only the page already showing the chat, as a flagged observation: never a send or an open.
 expect(observes.some(o=>'resyncSettings' in o)).toBe(false);expect(receiver.pageSource(dynamic)).toMatch(/^[0-9a-f-]{36}$/);
 await expect(receiver.resyncSettings(dynamic)).resolves.toBe(true);
 await vi.waitFor(()=>expect(observes.at(-1)).toMatchObject({url:`https://chatgpt.com/local/${dynamic}`,documentId:receiver.pageSource(dynamic),latest:true,resyncSettings:true}));
 expect(commands).toHaveLength(1);expect(opens).toHaveLength(2);
 expect(exited).toBe(false);
});

it('native host survives invalid observations: drops bad model fields, ignores garbage, logs without values',async()=>{
 const home=await mkdtemp('/tmp/aw-native-bad-');cleanup.push(()=>rm(home,{recursive:true,force:true}));
 const dir=join(home,'.agentic-wear');await mkdir(dir,{mode:0o700});await chmod(home,0o700);
 const pairing={pairId:'test',bridgePublicKey:'test',watchPublicKey:'test'},dynamic='01a1188b-a850-755b-91ec-717f6182900b';
 const config={version:1,enabled:true,capability:'a'.repeat(64),pairBinding:desktopCloudPairBinding(pairing),targets:[{hostId:'durable',threadId:'01a1188b-a850-755b-91ec-717f6182900a',title:'Test',sendEnabled:true}],reconcileMs:2000};
 const path=join(dir,'desktop-cloud.json');await writeFile(path,JSON.stringify(config),{mode:0o600});
 const receiver=new DesktopCloudReceiver(pairing,vi.fn(),vi.fn(),path,vi.fn());await receiver.start();cleanup.push(()=>receiver.close());
 const key=JSON.parse(await readFile('../browser-receiver/extension/manifest.json','utf8')).key as string;
 const id=createHash('sha256').update(Buffer.from(key,'base64')).digest('hex').slice(0,32).split('').map(c=>String.fromCharCode(97+parseInt(c,16))).join('');
 const child=spawn(process.execPath,[resolve('../browser-receiver/native-host.bundle.mjs'),`chrome-extension://${id}/`],{env:{...process.env,HOME:home}});
 cleanup.push(async()=>{if(child.exitCode===null&&child.signalCode===null){child.kill();await new Promise<void>(r=>child.once('exit',()=>r()));}});
 let exited=false;child.once('exit',()=>{exited=true;});
 const statuses:string[]=[];let bytes=Buffer.alloc(0);
 child.stdout.on('data',(b:Buffer)=>{bytes=Buffer.concat([bytes,b]);while(bytes.length>=4){const n=bytes.readUInt32LE(0);if(bytes.length<n+4)return;const value=JSON.parse(bytes.subarray(4,n+4).toString()) as Record<string,unknown>;bytes=bytes.subarray(n+4);if(typeof value.status==='string')statuses.push(value.status);}});
 const write=(value:unknown)=>{const b=Buffer.from(JSON.stringify(value)),h=Buffer.alloc(4);h.writeUInt32LE(b.length);child.stdin.write(Buffer.concat([h,b]));};
 const page=(extra:Record<string,unknown>={})=>({version:1,kind:'observation',url:`https://chatgpt.com/local/${dynamic}`,documentId:randomUUID(),observedAt:Date.now(),extractionMs:1,visibility:'hidden',blocked:false,inputReady:true,title:'Task',turns:[{id:randomUUID(),prompts:[{id:'p',text:'hi'}],reply:'r',completed:true,evidence:'response-actions-without-stop'}],...extra});
 const SECRET='SECRET-MODEL-TEXT';
 write(page({model:`${SECRET} ${'x'.repeat(300)}`,models:['A'.repeat(300)],effort:{label:'Medium',index:99}}));
 await vi.waitFor(()=>expect(receiver.sessions().find(s=>s.id===dynamic)?.watchReady).toBe(true), { timeout: 3_000 });
 expect(receiver.sessions().find(s=>s.id===dynamic)?.cloudModel).toBeUndefined();
 write({version:7,kind:'observation',url:`https://chatgpt.com/local/${dynamic}`,junk:SECRET});
 write(page({observedAt:Date.now()-600000}));
 await vi.waitFor(()=>expect(statuses.filter(s=>s==='ignored').length).toBeGreaterThanOrEqual(2));
 write(page({title:'Still alive'}));
 await vi.waitFor(()=>expect(receiver.sessions().find(s=>s.id===dynamic)?.title).toBe('Still alive'));
 expect(exited).toBe(false);
 const log=await readFile(join(dir,'desktop-cloud-host.log'),'utf8');
 expect(log.trim().split('\n').length).toBeGreaterThanOrEqual(2);
 expect(log).not.toContain(SECRET);expect(log).not.toContain('xxxx');expect(log).not.toContain('Task');
 expect((await stat(join(dir,'desktop-cloud-host.log'))).mode&0o777).toBe(0o600);
});

async function staleReceiptHost(issuedAgoMs:number, priorResult?:Record<string,unknown>){
 const home=await mkdtemp('/tmp/aw-native-stale-');cleanup.push(()=>rm(home,{recursive:true,force:true}));
 const dir=join(home,'.agentic-wear');await mkdir(dir,{mode:0o700});await chmod(home,0o700);
 const pairing={pairId:'test',bridgePublicKey:'test',watchPublicKey:'test'},threadId='01a1188b-a850-755b-91ec-717f6182900a';
 const pairBinding=desktopCloudPairBinding(pairing);
 const config={version:1,enabled:true,capability:'a'.repeat(64),pairBinding,targets:[{hostId:'durable',threadId,title:'Test',sendEnabled:true}],reconcileMs:2000};
 const path=join(dir,'desktop-cloud.json');await writeFile(path,JSON.stringify(config),{mode:0o600});
 const hash=createHash('sha256').update(JSON.stringify([threadId,'Hello'])).digest('hex');
 const uncertain={requestId:'req-stale',threadId,outcome:'uncertain',message:'A prior send may have happened. Check the chat before retrying.',...priorResult};
 await writeFile(join(dir,'browser-send-receipts.json'),JSON.stringify({pairBinding,entries:[['req-stale',{hash,baseline:['old'],result:uncertain,issuedAt:Date.now()-issuedAgoMs}]]}),{mode:0o600});
 const onSnapshot=vi.fn();
 const receiver=new DesktopCloudReceiver(pairing,vi.fn(),onSnapshot,path,vi.fn());await receiver.start();cleanup.push(()=>receiver.close());
 const key=JSON.parse(await readFile('../browser-receiver/extension/manifest.json','utf8')).key as string;
 const id=createHash('sha256').update(Buffer.from(key,'base64')).digest('hex').slice(0,32).split('').map(c=>String.fromCharCode(97+parseInt(c,16))).join('');
 const child=spawn(process.execPath,[resolve('../browser-receiver/native-host.bundle.mjs'),`chrome-extension://${id}/`],{env:{...process.env,HOME:home}});
 cleanup.push(async()=>{if(child.exitCode===null&&child.signalCode===null){child.kill();await new Promise<void>(r=>child.once('exit',()=>r()));}});
 const commands:Record<string,unknown>[]=[];let bytes=Buffer.alloc(0);
 const write=(value:unknown)=>{const b=Buffer.from(JSON.stringify(value)),h=Buffer.alloc(4);h.writeUInt32LE(b.length);child.stdin.write(Buffer.concat([h,b]));};
 child.stdout.on('data',(b:Buffer)=>{bytes=Buffer.concat([bytes,b]);while(bytes.length>=4){const n=bytes.readUInt32LE(0);if(bytes.length<n+4)return;const value=JSON.parse(bytes.subarray(4,n+4).toString()) as Record<string,unknown>;bytes=bytes.subarray(n+4);
  if(value.kind==='send'){commands.push(value);write({kind:'send-result',result:{requestId:value.requestId,threadId:value.threadId,outcome:'accepted',messageId:'m1',nativeTurnId:'t1',message:'ok'}});}}});
 const page=(extra:Record<string,unknown>={},prompts:{id:string;text:string}[]=[])=>({version:1,kind:'observation',url:`https://chatgpt.com/local/${threadId}`,documentId:randomUUID(),observedAt:Date.now(),extractionMs:1,visibility:'hidden',blocked:false,inputReady:true,turns:[{id:randomUUID(),prompts:[{id:'old',text:'older'},...prompts],reply:'r',completed:true,evidence:'response-actions-without-stop'}],...extra});
 return {receiver,threadId,write,page,commands,onSnapshot,receiptFile:join(dir,'browser-send-receipts.json')};
}
it('stale uncertain receipt: stays uncertain inside the 120 s grace',async()=>{
 const h=await staleReceiptHost(30_000);h.write(h.page());
 await vi.waitFor(()=>expect(h.receiver.sessions()[0]?.watchReady).toBe(true), { timeout: 3_000 });
 await expect(h.receiver.submitText(h.threadId,'req-stale','Hello',true)).rejects.toThrow('uncertain');
 expect(h.commands).toHaveLength(0);
});
it('absence from a virtualized history window never authorizes redispatch, even after two minutes',async()=>{
 const h=await staleReceiptHost(200_000);h.write(h.page());
 await vi.waitFor(()=>expect(h.receiver.sessions()[0]?.watchReady).toBe(true), { timeout: 3_000 });
 await expect(h.receiver.submitText(h.threadId,'req-stale','Hello',true)).rejects.toThrow('uncertain');
 await expect(h.receiver.submitText(h.threadId,'req-stale','Hello')).rejects.toThrow('uncertain');
 expect(h.commands).toHaveLength(0);
});
it('ambiguous duplicate text does not borrow another native message as confirmation',async()=>{
 const h=await staleReceiptHost(200_000);h.write(h.page({},[{id:'new-a',text:'Hello'},{id:'new-b',text:'Hello'}]));
 await vi.waitFor(()=>expect(h.receiver.sessions()[0]?.watchReady).toBe(true), { timeout: 3_000 });
 await expect(h.receiver.submitText(h.threadId,'req-stale','Hello',true)).rejects.toThrow('uncertain');
 expect(h.commands).toHaveLength(0);
});
it('loading older identical history cannot confirm a newer send',async()=>{
 const h=await staleReceiptHost(200_000);
 h.write(h.page({turns:[{id:'turn-old',prompts:[{id:'older-identical',text:'Hello'},{id:'old',text:'older'}],reply:'r',completed:true,evidence:'response-actions-without-stop'}]}));
 await vi.waitFor(()=>expect(h.receiver.sessions()[0]?.watchReady).toBe(true), { timeout: 3_000 });
 await expect(h.receiver.submitText(h.threadId,'req-stale','Hello',true)).rejects.toThrow('uncertain');
 expect(h.commands).toHaveLength(0);
});
it('a unique later matching message alone never confirms a stale uncertain request',async()=>{
 const h=await staleReceiptHost(200_000);h.write(h.page({},[{id:'new',text:'Hello'}]));
 await vi.waitFor(()=>expect(h.receiver.sessions()[0]?.watchReady).toBe(true), { timeout: 3_000 });
 await vi.waitFor(()=>expect(h.receiver.snapshot(h.threadId).messages.some(m=>m.id==='user:new')).toBe(true));
 expect(h.receiver.snapshot(h.threadId).messages.some(m=>m.watchRequestId==='req-stale')).toBe(false);
 await expect(h.receiver.submitText(h.threadId,'req-stale','Hello',true)).rejects.toBeInstanceOf(BrowserSendUncertainError);
 expect(h.commands).toHaveLength(0);
});
it('historical text-only acceptance is presented as uncertain without rewriting its receipt',async()=>{
 const old={outcome:'accepted',message:'Previously submitted message found in browser history.',messageId:'new',nativeTurnId:'turn-new'};
 const h=await staleReceiptHost(200_000,old);const before=await readFile(h.receiptFile,'utf8');
 h.write(h.page({},[{id:'new',text:'Hello'}]));
 await vi.waitFor(()=>expect(h.receiver.sessions()[0]?.watchReady).toBe(true),{timeout:3_000});
 await vi.waitFor(()=>expect(h.receiver.snapshot(h.threadId).messages.some(m=>m.id==='user:new')).toBe(true));
 expect(h.receiver.snapshot(h.threadId).messages.some(m=>m.watchRequestId==='req-stale')).toBe(false);
 h.write({kind:'send-result',result:{requestId:'req-stale',threadId:h.threadId,outcome:'accepted',message:'No message identity'}});
 await expect(h.receiver.submitText(h.threadId,'req-stale','Hello',true)).rejects.toBeInstanceOf(BrowserSendUncertainError);
 expect(await readFile(h.receiptFile,'utf8')).toBe(before);expect(h.commands).toHaveLength(0);
 h.write({kind:'send-result',result:{requestId:'req-stale',threadId:h.threadId,outcome:'accepted',messageId:'exact-id',nativeTurnId:'exact-turn',message:'Exact request result'}});
 await vi.waitFor(async()=>await expect(h.receiver.submitText(h.threadId,'req-stale','Hello',true)).resolves.toMatchObject({outcome:'accepted',messageId:'exact-id'}));
 expect(h.commands).toHaveLength(0);
});

it('stale uncertain receipt: without a usable fresh observation it stays uncertain',async()=>{
 const h=await staleReceiptHost(200_000);h.write(h.page({blocked:true,turns:[]}));
 await vi.waitFor(()=>expect(h.onSnapshot).toHaveBeenCalledWith(h.threadId));
 // Receiving a blocked/empty page is not genuine chat activity.
 expect(h.receiver.sessions()[0]?.updatedAt).toBe(0);
 await expect(h.receiver.submitText(h.threadId,'req-stale','Hello',true)).rejects.toThrow('uncertain');
 expect(h.commands).toHaveLength(0);
});

it('a 0.3.28 settings rejection recovers as proven not sent without dispatch',async()=>{
 const h=await staleReceiptHost(20_000,{outcome:'rejected',message:"Couldn't switch the cloud chat's model; nothing was sent. Your draft is kept."});
 h.write(h.page());await vi.waitFor(()=>expect(h.receiver.sessions()[0]?.watchReady).toBe(true), { timeout: 3_000 });
 await expect(h.receiver.submitText(h.threadId,'req-stale','Hello',true)).rejects.toBeInstanceOf(BrowserSendNotSentError);
 expect(h.commands).toHaveLength(0);
});
it('an unproven legacy rejection never gains not-sent authority',async()=>{
 const h=await staleReceiptHost(20_000,{outcome:'rejected',message:'Not delivered — safe to send again. Nothing was sent by this check.'});
 h.write(h.page());await vi.waitFor(()=>expect(h.receiver.sessions()[0]?.watchReady).toBe(true), { timeout: 3_000 });
 const error=await h.receiver.submitText(h.threadId,'req-stale','Hello',true).catch(e=>e);
 expect(error).toBeInstanceOf(Error);expect(error).not.toBeInstanceOf(BrowserSendNotSentError);expect(h.commands).toHaveLength(0);
});

it('updates the legacy occupied-queue message without changing its receipt or resending',async()=>{
 const queue={id:'browser-queue:doc:1',state:'uncertain'};
 const old='The desktop queue is paused with this reply. Delivery is unconfirmed; your message is preserved. Check status will not send another copy.';
 const h=await staleReceiptHost(200_000,{browserQueue:queue,message:old});
 const entry={...queue,text:'Hello',watchRequestId:'req-stale'};
 h.write(h.page({browserQueue:[entry]}));
 await vi.waitFor(()=>expect(h.receiver.snapshot(h.threadId).browserQueue).toEqual([entry]));
 await expect(h.receiver.submitText(h.threadId,'req-stale','Hello',true)).rejects.toMatchObject({result:{outcome:'uncertain',browserQueue:queue,message:expect.stringContaining('desktop queue needs attention')}});
 expect(h.commands).toHaveLength(0);
});

it('replaces the old clear instruction without changing an uncertain receipt',async()=>{
 const queue={id:'browser-queue:doc:1',state:'uncertain'};
 const old="The desktop queue is occupied. Please check and clear it before sending another message. This reply's delivery is unconfirmed; your message is saved.";
 const h=await staleReceiptHost(200_000,{browserQueue:queue,message:old});
 const entry={...queue,text:'Hello',watchRequestId:'req-stale'};
 h.write(h.page({browserQueue:[entry]}));
 await vi.waitFor(()=>expect(h.receiver.snapshot(h.threadId).browserQueue).toEqual([entry]));
 await expect(h.receiver.submitText(h.threadId,'req-stale','Hello',true)).rejects.toMatchObject({result:{outcome:'uncertain',browserQueue:queue,message:expect.stringContaining('desktop queue needs attention')}});
 expect(h.commands).toHaveLength(0);
});

it('native queue state is durable read-only evidence and disappears without authorizing a resend',async()=>{
 const h=await staleReceiptHost(200_000),entry={id:'browser-queue:doc:1',text:'Hello',state:'sending',watchRequestId:'req-stale'};
 h.write(h.page({browserQueue:[entry]}));
 await vi.waitFor(()=>expect(h.receiver.snapshot(h.threadId).browserQueue).toEqual([entry]));
 await expect(h.receiver.submitText(h.threadId,'req-stale','Hello',true)).rejects.toMatchObject({result:{outcome:'uncertain',browserQueue:{id:entry.id,state:'sending'}}});
 h.write(h.page({browserQueue:[{...entry,state:'uncertain'}]}));
 await vi.waitFor(()=>expect(h.receiver.snapshot(h.threadId).browserQueue?.[0]?.state).toBe('uncertain'));
 await expect(h.receiver.submitText(h.threadId,'req-stale','Hello',true)).rejects.toThrow('desktop queue needs attention');
 h.write(h.page({browserQueue:[]}));await vi.waitFor(()=>expect(h.receiver.snapshot(h.threadId).browserQueue).toEqual([]));
 await expect(h.receiver.submitText(h.threadId,'req-stale','Hello',true)).rejects.toThrow('no longer in the visible desktop queue');
 expect(h.commands).toHaveLength(0);
});
it('a queue hint never borrows a different prompt and canonical history is still required for confirmation',async()=>{
 const h=await staleReceiptHost(200_000),entry={id:'browser-queue:doc:1',text:'Different prompt',state:'uncertain',watchRequestId:'req-stale'};
 h.write(h.page({browserQueue:[entry]}));await vi.waitFor(()=>expect(h.receiver.sessions()[0]?.watchReady).toBe(true), { timeout: 3_000 });
 const firstFailure:unknown=await h.receiver.submitText(h.threadId,'req-stale','Hello',true).catch((error:unknown)=>error);
 expect(firstFailure).toBeInstanceOf(BrowserSendUncertainError);
 if(!(firstFailure instanceof BrowserSendUncertainError))throw new Error('Expected uncertain browser delivery');
 expect(firstFailure.result.outcome).toBe('uncertain');expect(firstFailure.result).not.toHaveProperty('browserQueue');
 h.write(h.page({browserQueue:[{...entry,text:'Hello'}]}));
 await vi.waitFor(()=>expect(h.receiver.snapshot(h.threadId).browserQueue?.[0]?.text).toBe('Hello'));
 await expect(h.receiver.submitText(h.threadId,'req-stale','Hello',true)).rejects.toThrow('desktop queue needs attention');
 h.write(h.page({browserQueue:[]},[{id:'new-posted-message',text:'Hello'}]));
 await vi.waitFor(()=>expect(h.receiver.snapshot(h.threadId).messages.some(m=>m.id==='user:new-posted-message')).toBe(true));
 const error:unknown=await h.receiver.submitText(h.threadId,'req-stale','Hello',true).catch((e:unknown)=>e);
 expect(error).toBeInstanceOf(BrowserSendUncertainError);
 if(!(error instanceof BrowserSendUncertainError))throw new Error('Expected uncertain browser delivery');
 expect(error.result.outcome).toBe('uncertain');expect(error.result).not.toHaveProperty('browserQueue');expect(h.commands).toHaveLength(0);
});
