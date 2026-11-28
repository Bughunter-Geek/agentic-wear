import { validDotRouteDiagnostic } from '../../browser-receiver/dot-route-diagnostic.mjs';
import { openRefusal } from '../../browser-receiver/open-refusal.mjs';
import { readFileSync } from 'node:fs';
import { createHash } from 'node:crypto';
import { EventEmitter } from 'node:events';
import vm from 'node:vm';
import { afterEach, expect, it, vi } from 'vitest';
import { BrowserCloudObservers, browserObservationSchema, browserDirectoryObservationSchema } from '../src/browser-cloud-observer.js';
import { autoCloudChatsEnabled, cloudSendResultSchema, cloudOpenResultSchema } from '../src/desktop-cloud-protocol.js';
import { nativeVoiceEventSchema } from '../src/native-dot-protocol.js';
const source=readFileSync(new URL('../../browser-receiver/native-host.mjs',import.meta.url),'utf8').replace(/^import .* from .*;\n/gm,'');
const pageId='00000000-0000-4000-8000-000000000001',target='00000000-0000-4000-8000-000000000002';
const timers:ReturnType<typeof setInterval>[]=[];
afterEach(()=>{for(const timer of timers.splice(0))clearInterval(timer);vi.useRealTimers();});
async function setup(){
 const manifest={key:Buffer.from('fixture extension').toString('base64'),version:'0.3.65',content_scripts:[{matches:['https://chatgpt.com/dots/fixture'],js:['dot-route-diagnostic.js']}]};
 const writes:{path:string,value:string}[]=[];
 const extensionId=[...createHash('sha256').update(Buffer.from(manifest.key,'base64')).digest('hex').slice(0,32)].map(c=>String.fromCharCode(97+parseInt(c,16))).join('');
 const input=new EventEmitter(),output:Record<string,unknown>[]=[],catalog:unknown[]=[],snapshots:unknown[]=[],voices:unknown[]=[];
 let onOpen:(command:Record<string,unknown>)=>Promise<Record<string,unknown>>=async()=>({});
 class Transport {
  connected=true;
  constructor(_config:unknown,_path:unknown,_log:unknown,_send:unknown,_voice:unknown,_lost:unknown,open:typeof onOpen){onOpen=open;}
  start(){} close(){} reset(){} terminal(){} snapshot(...args:unknown[]){snapshots.push(args);} directory(...args:unknown[]){catalog.push(args);} voiceEvent(value:unknown){voices.push(value);}
 }
 const config={version:1,enabled:true,capability:'a'.repeat(64),pairBinding:'b'.repeat(64),targets:[],reconcileMs:2000};
 const context={validDotRouteDiagnostic,openRefusal,Buffer,URL,Map,Set,Date:{now:()=>Date.now()},Promise,createHash,BrowserCloudObservers,browserObservationSchema,browserDirectoryObservationSchema,DesktopCloudTransport:Transport,
  autoCloudChatsEnabled,cloudSendResultSchema,cloudOpenResultSchema,nativeVoiceEventSchema,
  readDesktopCloudConfig:async()=>config,desktopCloudConfigPath:()=>'/fixture/config',desktopCloudSocketPath:()=>'/fixture/socket',
  readPrivateJson:async()=>null,writePrivateJson:async()=>{},readFileSync:()=>JSON.stringify(manifest),writeFileSync:(path:string,value:string)=>{writes.push({path,value});},renameSync:()=>{},appendFileSync:()=>{},statSync:()=>({size:0}),homedir:()=>'/fixture',join:(...parts:string[])=>parts.join('/'),
  setTimeout,clearTimeout,setInterval:(fn:()=>void,ms:number)=>{const timer=setInterval(fn,ms);timers.push(timer);return timer;},
  process:{argv:['node','fixture',`chrome-extension://${extensionId}/`],pid:123,stdin:input,stderr:{write(){}},stdout:{write:(data:Buffer)=>{output.push(JSON.parse(data.subarray(4).toString()));}},memoryUsage:()=>({rss:0}),exit:(code:number)=>{throw new Error(`Unexpected host exit ${code}`);}}};
 await vm.runInNewContext(`(async()=>{${source.replaceAll('import.meta.url',JSON.stringify('file:///fixture/native-host.mjs'))}})()`,context);
 const write=(value:unknown)=>{const b=Buffer.from(JSON.stringify(value)),header=Buffer.alloc(4);header.writeUInt32LE(b.length);input.emit('data',Buffer.concat([header,b]));};
 const observe=(extra:Record<string,unknown>={})=>write({version:1,kind:'observation',url:`https://chatgpt.com/local/${pageId}`,documentId:pageId,observedAt:Date.now(),extractionMs:0,visibility:'hidden',blocked:false,generationActive:false,turns:[],directory:[{threadId:target,title:'Fixture engineering',working:true}],...extra});
 return {writes,observe,write,output,catalog,snapshots,voices,open:(extra:Record<string,unknown>={})=>onOpen({version:1,kind:'open-cloud-chat',requestId:'select',threadId:target,expiresAt:Date.now()+5000,...extra})};
}
it('native host forwards validated discovery, then correlates a selected-chat open without sends or voice',async()=>{
 const h=await setup();h.observe();expect(h.catalog).toHaveLength(1);expect(h.output.some(x=>x.kind==='open-cloud-chat')).toBe(false);
 const result=h.open();expect(h.output.at(-1)).toMatchObject({kind:'open-cloud-chat',threadId:target,url:`https://chatgpt.com/local/${target}`});
 h.write({kind:'open-result',result:{requestId:'select',threadId:pageId,opened:true}});
 h.write({kind:'open-result',result:{requestId:'select',threadId:target,opened:true}});
 await expect(result).resolves.toEqual({requestId:'select',threadId:target,opened:true});expect(h.voices).toEqual([]);expect(h.output.some(x=>x.kind==='send'||x.kind==='native-voice')).toBe(false);
});
it('forwards the bounded picker lease for the exact live document without sending',async()=>{
 const h=await setup(),url=`https://chatgpt.com/local/${target}`;
 h.observe({url,documentId:target,identity:url});
 const pickerExpiresAt=Date.now()+13000;
 const result=await h.open({refreshPicker:true,pickerExpiresAt});
 expect(result).toMatchObject({opened:true});
 expect(h.output.at(-1)).toMatchObject({kind:'observe',url,documentId:target,latest:true,refreshPicker:true,pickerExpiresAt});
 expect(h.voices).toEqual([]);expect(h.output.some(x=>x.kind==='send'||x.kind==='native-voice')).toBe(false);
});
it('native host accepts homepage metadata as discovery only, with exact route/schema/freshness checks',async()=>{
 const h=await setup();
 const frame={version:1,kind:'directory-observation',url:'https://chatgpt.com/',documentId:pageId,observedAt:Date.now(),visibility:'hidden',blocked:false,directory:[{threadId:target,title:'Fixture engineering',working:true}]};
 for(const extra of [{turns:[]},{inputReady:true},{nativeVoice:true},{url:'https://chatgpt.com/c/anything'},{observedAt:Date.now()-60001},{observedAt:Date.now()+10000}])h.write({...frame,...extra});
 expect(h.catalog).toHaveLength(0);h.write(frame);expect(h.catalog).toHaveLength(1);expect(h.snapshots).toEqual([]);expect(h.voices).toEqual([]);
 const result=h.open();expect(h.output.at(-1)).toMatchObject({kind:'open-cloud-chat',threadId:target});
 h.write({kind:'open-result',result:{requestId:'select',threadId:target,opened:true}});await expect(result).resolves.toMatchObject({opened:true});
 h.write({...frame,documentId:'00000000-0000-4000-8000-000000000099',directory:[]});
 await expect(h.open({requestId:'retired'})).resolves.toMatchObject({opened:false});
 h.write({...frame,blocked:true});await expect(h.open({requestId:'blocked'})).resolves.toMatchObject({opened:false});
});
it('native host rejects unknown, blocked, retired-document and expired discovery without opening anything',async()=>{
 for(const condition of ['unknown','blocked','retired','expired','stale']){
  const h=await setup();h.observe();let request:Record<string,unknown>={};
  if(condition==='unknown')request.threadId='00000000-0000-4000-8000-000000000003';
  if(condition==='blocked')h.observe({blocked:true,directory:[]});
  if(condition==='retired')h.observe({documentId:'00000000-0000-4000-8000-000000000099',directory:[]});
  if(condition==='expired')request.expiresAt=Date.now()-1;
  if(condition==='stale'){vi.useFakeTimers({toFake:['Date']});vi.setSystemTime(Date.now()+60001);}
  await expect(h.open(request)).resolves.toMatchObject({opened:false});expect(h.output.some(x=>x.kind==='open-cloud-chat')).toBe(false);vi.useRealTimers();
 }
});

it('Dot directory and voice documents remain separate when opening a discovered cloud chat',async()=>{
 const h=await setup(),url='https://chatgpt.com/dots/home';
 h.observe({url,documentId:'00000000-0000-4000-8000-000000000088',directory:undefined});
 h.write({version:1,kind:'directory-observation',url,documentId:pageId,observedAt:Date.now(),visibility:'hidden',blocked:false,directory:[{threadId:target,title:'Dot sidebar task',working:true}]});
 expect(h.catalog).toHaveLength(1);
 const result=h.open();expect(h.output.at(-1)).toMatchObject({kind:'open-cloud-chat',threadId:target});
 h.write({kind:'open-result',result:{requestId:'select',threadId:target,opened:true}});
 await expect(result).resolves.toMatchObject({opened:true});expect(h.voices).toEqual([]);
});

it('retires only the exact browser document and immediately revokes readiness while preserving history',async()=>{
 const h=await setup(),url=`https://chatgpt.com/local/${pageId}`;
 const turn={id:target,reply:'Visible answer',completed:true,evidence:'response-actions-without-stop'};
 h.observe({inputReady:true,turns:[turn]});
 const count=h.snapshots.length;
 h.write({version:1,kind:'page-retired',url,documentId:'00000000-0000-4000-8000-000000000099'});
 expect(h.snapshots).toHaveLength(count);
 h.write({version:1,kind:'page-retired',url,documentId:pageId});
 expect(h.snapshots.at(-1)).toEqual([expect.objectContaining({status:'notLoaded',historyLoading:true,inputReady:false,nativeVoice:false,
  messages:[expect.objectContaining({role:'assistant',text:'Visible answer'})]}),expect.any(Number)]);
 await expect(h.open({threadId:pageId,requestId:'retired-page'})).resolves.toMatchObject({opened:false});
 const next='00000000-0000-4000-8000-000000000077';h.observe({documentId:next,inputReady:true,turns:[turn]});
 const restored=h.snapshots.length;h.write({version:1,kind:'page-retired',url,documentId:pageId});
 expect(h.snapshots).toHaveLength(restored);
});

it('persists only bounded diagnostic metadata without creating sessions or forwarding actions',async()=>{
 const h=await setup();
 const raw={kind:'dot-route-diagnostic',version:1,url:'https://chatgpt.com/dots/fixture',documentId:pageId,observedAt:Date.now(),rowIds:[],profiles:[],counts:{rows:0,otherRows:0,editor:1,send:1,startCall:1,hangUp:0}};
 const before=h.writes.length;
 h.write({...raw,text:'must not persist'});h.write({...raw,url:raw.url+'?other'});
 expect(h.writes).toHaveLength(before);
 h.write(raw);
 expect(h.writes.at(-1)?.path).toBe('/fixture/.agentic-wear/dot-route-diagnostic.json.tmp');
 expect(JSON.parse(h.writes.at(-1)!.value)).toMatchObject({receiverVersion:'0.3.65',...raw});
 expect(h.snapshots).toEqual([]);expect(h.voices).toEqual([]);expect(h.catalog).toEqual([]);
 expect(h.output.some(x=>x.kind==='send'||x.kind==='native-voice')).toBe(false);
});
