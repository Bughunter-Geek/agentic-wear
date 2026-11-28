import {readFileSync} from 'node:fs';
import vm from 'node:vm';
import {it} from 'node:test';
import assert from 'node:assert/strict';
const source=readFileSync(new URL('../../browser-receiver/extension/worker.js',import.meta.url),'utf8');
const uuid='01a1188b-a850-755b-91ec-717f6182900a';
const seen=w=>w.posted.filter(m=>m.kind!=='dot-drop').length; // frames the host acts on (diagnostics aside)
function load(tabs,saved={},clock={},manifest={}){
 const hooks={installed:[],startup:[],updated:[],message:[],native:[],removed:[],proxy:[],alarm:[]},injected=[],posted=[],created=[],stored=[];
 const proxy={setting:{levelOfControl:'controllable_by_this_extension',value:{mode:'system'}}}; // no VPN extension
 const alarms=new Map();
 const ev=list=>({addListener:f=>list.push(f)});
 const chrome={runtime:{getManifest:()=>manifest,id:'ext',onInstalled:ev(hooks.installed),onStartup:ev(hooks.startup),onMessage:ev(hooks.message),
   connectNative:()=>({postMessage:m=>posted.push(m),onDisconnect:{addListener(){}},onMessage:ev(hooks.native)})},
  alarms:{onAlarm:ev(hooks.alarm),get:async key=>alarms.get(key),create:async(name,{when})=>{alarms.set(name,{name,scheduledTime:when});}},
  action:{setBadgeText(){}},storage:{local:{get:async()=>saved,set:async value=>{stored.push(value);Object.assign(saved,value);},remove:async keys=>{for(const key of [keys].flat())delete saved[key];}}},
  tabs:{onRemoved:ev(hooks.removed),onUpdated:ev(hooks.updated),query:async()=>tabs,create:async opts=>{created.push(opts);const tab={id:100+created.length,...opts};tabs.push(tab);return tab;},get:async id=>tabs.find(tab=>tab.id===id),update:async()=>{},sendMessage:async()=>{}},
  scripting:{executeScript:async o=>{injected.push(o);}},proxy:{settings:{get:async()=>proxy.setting,onChange:ev(hooks.proxy)}}};
 vm.runInNewContext(source,{chrome,JSON,Date:clock.Date||Date,Map,Set,Promise,setTimeout:clock.setTimeout||((fn,ms)=>{const timer=setTimeout(fn,ms);timer.unref();return timer;}),clearTimeout:clock.clearTimeout||clearTimeout});
 return {hooks,injected,posted,chrome,created,stored,proxy,alarms};
}
function createFakeClock(start=Date.now()){
 let now=start,serial=0;
 const timers=new Map();
 class FakeDate extends Date{
  constructor(...args){super(...(args.length?args:[now]));}
  static now(){return now;}
 }
 const flush=async()=>{for(let i=0;i<6;i++)await new Promise(resolve=>setImmediate(resolve));};
 return {
  Date:FakeDate,
  now:()=>now,
  setTimeout(fn,ms=0,...args){const id=++serial;timers.set(id,{at:now+Math.max(0,Number(ms)||0),id,fn,args});return id;},
  clearTimeout(id){timers.delete(id);},
  async advance(ms){
   const target=now+ms;
   await flush();
   while(true){
    let next=null;
    for(const entry of timers.values()){
     if(entry.at<=target&&(!next||entry.at<next.at||(entry.at===next.at&&entry.id<next.id)))next=entry;
    }
    if(!next)break;
    timers.delete(next.id);
    now=Math.max(now,next.at);
    next.fn(...next.args);
    await flush();
   }
   now=target;
   await flush();
  },
 };
}
it('re-attaches content.js to open chat tabs on install and startup, only for matching URLs',async()=>{
 const w=load([{id:1,url:`https://chatgpt.com/local/${uuid}`},{id:2,url:'https://chatgpt.com/dots/home'},{id:3,url:`https://chatgpt.com/c/${uuid}`},{id:4,url:`https://chatgpt.com/local/${uuid}?x=1`}]);
 for(const f of w.hooks.installed)f();await new Promise(r=>setTimeout(r,5));
 assert.deepEqual(w.injected.map(o=>o.target.tabId),[1,2,1,2]);
 assert.equal(JSON.stringify(w.injected[0].files),'["remote-peer.js","voice-timing.js","native-allocation.js","voice-hook.js"]');
 assert.equal(w.injected[0].world,'MAIN');
 assert.equal(JSON.stringify(w.injected[2].files),'["voice-controller.js","content.js"]');
 assert.equal(JSON.stringify(w.injected[3].files),'["voice-controller.js","content.js","directory.js"]');
 for(const f of w.hooks.startup)f();await new Promise(r=>setTimeout(r,5));
 assert.equal(w.injected.length,8);
});
it('injects on in-page navigation to a chat and accepts observations only from valid chat URLs',async()=>{
 const w=load([{id:9,url:`https://chatgpt.com/local/${uuid}`}]);
 w.hooks.updated[0](9,{url:`https://chatgpt.com/local/${uuid}`});w.hooks.updated[0](9,{url:`https://chatgpt.com/c/${uuid}`});
 await new Promise(r=>setTimeout(r,5));assert.deepEqual(w.injected.map(o=>o.target.tabId),[9,9]);
 const obs=url=>({version:1,kind:'observation',url,documentId:'d',turns:[]});
 const send=(url,m)=>w.hooks.message[0](m,{id:'ext',frameId:0,url,tab:{id:5}});
 send(`https://chatgpt.com/local/${uuid}`,obs(`https://chatgpt.com/local/${uuid}`));
 send(`https://chatgpt.com/c/${uuid}`,obs(`https://chatgpt.com/c/${uuid}`));
 assert.equal(w.posted.length,1);
});
it('attaches only the read-only directory script to the exact home route, never voice scripts or other chats',async()=>{
 const w=load([{id:1,url:'https://chatgpt.com/'},{id:2,url:'https://chatgpt.com/?x=1'},{id:3,url:'https://chatgpt.com/c/'+uuid}]);
 w.hooks.installed[0]();await new Promise(r=>setTimeout(r,5));
 assert.equal(w.injected.length,1);assert.equal(w.injected[0].target.tabId,1);assert.deepEqual(Array.from(w.injected[0].files),['directory.js']);
 assert.deepEqual(w.posted,[]);assert.deepEqual(w.created,[]);
});

const dot='https://chatgpt.com/dots/home';
const DOTS='https://chatgpt.com/dots/'; // ChatGPT brings a Dot back only through its Dots page
const settle=()=>new Promise(resolve=>setImmediate(resolve));
it('probes the exact current Dot hook without changing a page or sending a message',async()=>{
 const w=load([{id:1,url:dot}]),sent=[];
 w.chrome.tabs.sendMessage=async(id,command)=>{sent.push({id,command});return command.kind==='receiver-diagnostic'?{documentId:'d',hookVersion:'0.3.61'}:undefined;};
 w.hooks.message[0]({version:1,kind:'observation',url:dot,documentId:'d',identity:'selected',turns:[]},
  {id:'ext',frameId:0,url:dot,tab:{id:1}});
 w.hooks.native[0]({kind:'observe'});await settle();
 assert.equal(sent.filter(x=>x.command.kind==='receiver-diagnostic').length,1);
 assert.equal(sent.find(x=>x.command.kind==='receiver-diagnostic').command.documentId,'d');
 assert.deepEqual(JSON.parse(JSON.stringify(w.posted.at(-1))),{kind:'receiver-diagnostic',code:'dot-hook',hookVersion:'0.3.61'});
 assert.equal(sent.some(x=>x.command.kind==='send'),false);
});
it('keeps private Dot diagnostic codes out of the strict send result',async()=>{
 const w=load([{id:1,url:dot}]);
 w.chrome.tabs.sendMessage=async()=>({requestId:'r',threadId:'dot:fixture',outcome:'uncertain',message:'uncertain',
  _receiverDiagnostic:{hookVersion:'0.3.61',reason:'intervened',interference:'input-synthetic-empty-later'}});
 w.hooks.message[0]({version:1,kind:'observation',url:dot,documentId:'d',identity:'selected',turns:[]},
  {id:'ext',frameId:0,url:dot,tab:{id:1}});
 w.hooks.native[0]({kind:'send',url:dot,documentId:'d',requestId:'r',threadId:'dot:fixture',expiresAt:Date.now()+1000});await settle();
 const frame=w.posted.at(-1);assert.equal(frame.kind,'send-result');assert.equal(frame.result._receiverDiagnostic,undefined);
 assert.equal(frame.diagnostic.reason,'intervened');assert.equal(frame.result.outcome,'uncertain');
});
it('restores the selected Dot once in the background on browser startup without voice commands',async()=>{
 const w=load([],{dotSelection:{namespace:'a'.repeat(32),profileLabel:'Fixture profile'}});
 w.hooks.startup[0]();w.hooks.startup[0]();await settle();
 assert.equal(w.created.length,1);assert.equal(w.created[0].url,dot);assert.equal(w.created[0].active,false);assert.deepEqual(w.posted,[]);
});
it('does not duplicate restored or still-loading Dot tabs and does not navigate another tab',async()=>{
 for(const tab of [{id:1,url:dot},{id:1,pendingUrl:dot}]){
  const w=load([tab,{id:2,url:'https://example.invalid'}],{dotSelection:{namespace:'a'.repeat(32),profileLabel:'Fixture'}});
  w.hooks.startup[0]();await settle();assert.equal(w.created.length,0);
 }
});
it('install/reload and absent or invalid selection never open the Dot page',async()=>{
 for(const saved of [{},{dotSelection:{namespace:'wrong',profileLabel:'Fixture'}}]){
  const w=load([],saved);w.hooks.startup[0]();await settle();assert.equal(w.created.length,0);
 }
 const w=load([],{dotSelection:{namespace:'a'.repeat(32),profileLabel:'Fixture'}});w.hooks.installed[0]();await settle();assert.equal(w.created.length,0);
});
it('a selection revoked during startup is not reopened',async()=>{
 const w=load([]);let reads=0;w.chrome.storage.local.get=async()=>++reads===1?{dotSelection:{namespace:'a'.repeat(32),profileLabel:'Fixture'}}:{};
 w.hooks.startup[0]();await settle();assert.equal(w.created.length,0);
});
it('remembers only a validated visible normal-profile cloud receiver URL and restores it',async()=>{
 const url=`https://chatgpt.com/local/${uuid}`,saved={},w=load([],saved);
 const send=(visibility,incognito=false,blocked=false)=>w.hooks.message[0]({version:1,kind:'observation',url,documentId:'d',visibility,blocked,turns:[]},{id:'ext',frameId:0,url,tab:{id:5,incognito}});
 send('hidden');send('visible',true);send('visible',false,true);assert.equal(w.stored.length,0);
 send('visible');send('visible');await settle();assert.equal(w.stored.length,1);
 const next=load([],saved);next.hooks.startup[0]();await settle();assert.equal(next.created[0].url,url);assert.equal(next.created[0].active,false);
});
it('rejects arbitrary or query-bearing saved restore URLs',async()=>{
 for(const url of ['https://example.invalid',`https://chatgpt.com/local/${uuid}?x=1`,'https://chatgpt.com/c/'+uuid]){
  const w=load([],{receiverLastLocalUrl:url});w.hooks.startup[0]();await settle();assert.equal(w.created.length,0);
 }
});
it('a visible ready duplicate Dot replaces an unavailable owner without setup changes or stale-tab takeover',()=>{
 const w=load([{id:1,url:dot},{id:2,url:dot}]);
 const observe=(id,nativeVoice,visibility='hidden',identity='selected')=>w.hooks.message[0](
  {version:1,kind:'observation',url:dot,documentId:'d'+id,identity,visibility,nativeVoice,turns:[]},
  {id:'ext',frameId:0,url:dot,tab:{id}});
 observe(1,false); observe(2,true); assert.equal(seen(w),1,'hidden duplicate cannot take ownership');
 observe(2,true,'visible','other'); assert.equal(seen(w),1,'a different Dot cannot take ownership');
 observe(2,true,'visible'); assert.equal(w.posted.at(-1).documentId,'d2');
 const count=seen(w);observe(1,false,'visible');assert.equal(seen(w),count,'stale tab cannot overwrite ready state');
});
function voiceFixture(){
 const w=load([{id:2,url:dot}]); let muted=false; const updates=[];
 w.chrome.tabs.get=async()=>({id:2,mutedInfo:{muted,reason:muted?'extension':'user',extensionId:'ext'}});
 w.chrome.tabs.update=async(id,change)=>{if(change.muted!==undefined){muted=change.muted;updates.push(muted);}};
 w.chrome.tabs.sendMessage=async(id,command)=>command.kind==='native-voice-check'?{ready:true}:true;
 const sender={id:'ext',frameId:0,url:dot,tab:{id:2}};
 w.hooks.message[0]({version:1,kind:'observation',url:dot,documentId:'d',identity:'lumen',turns:[]},sender);
 return {...w,updates,sender,muted:()=>muted,
  start(callId){w.hooks.native[0]({kind:'native-voice',action:'start',callId,threadId:'dot',documentId:'d',url:dot,expiresAt:Date.now()+30000});},
  close(callId){w.hooks.message[0]({version:1,kind:'native-voice-event',url:dot,documentId:'d',identity:'lumen',event:{callId,state:'closed'}},sender);}};
}
it('a duplicate Dot cannot replace a tab with an active Watch voice lease',async()=>{
 const w=voiceFixture();w.start('first');await settle();
 const count=seen(w);
 w.hooks.message[0]({version:1,kind:'observation',url:dot,documentId:'other',identity:'lumen',visibility:'visible',nativeVoice:true,turns:[]},
  {id:'ext',frameId:0,url:dot,tab:{id:3}});
 assert.equal(seen(w),count);w.close('first');await settle();
});
it('duplicate-tab ownership cannot change while a Watch start is awaiting readiness',async()=>{
 const w=voiceFixture();let ready;
 w.chrome.tabs.sendMessage=async(id,command)=>command.kind==='native-voice-check'?new Promise(resolve=>ready=resolve):true;
 w.start('first');const count=seen(w);
 w.hooks.message[0]({version:1,kind:'observation',url:dot,documentId:'other',identity:'lumen',visibility:'visible',nativeVoice:true,turns:[]},
  {id:'ext',frameId:0,url:dot,tab:{id:3}});
 assert.equal(seen(w),count);ready({ready:false});await settle();
});
it('a previous-call mute restoration cannot unmute a newly starting Watch call',async()=>{
 const w=voiceFixture();w.start('first');await settle();assert.equal(w.muted(),true);
 const get=w.chrome.tabs.get;let release, reads=0;
 w.chrome.tabs.get=async()=>{reads++;const tab=await get();if(reads===1)await new Promise(resolve=>release=resolve);return tab;};
 w.close('first');await settle();w.start('second');await settle();
 release();await settle();await settle();
 assert.equal(w.muted(),true,'the second Watch call must keep all browser call audio muted');
 w.close('second');await settle();assert.equal(w.muted(),false,'the original unmuted state must be restored');
});

it('overlapping mute leases preserve the original user setting until the last call closes',async()=>{
 for(const originalMuted of [false,true]){
  const w=voiceFixture();if(originalMuted)await w.chrome.tabs.update(2,{muted:true});
  w.start('first');await settle();w.start('second');await settle();
  w.close('first');await settle();assert.equal(w.muted(),true);
  w.close('second');await settle();assert.equal(w.muted(),originalMuted);
 }
});
it('a rejected second start cannot release the first call’s mute lease',async()=>{
 const w=voiceFixture();w.start('first');await settle();
 w.chrome.tabs.sendMessage=async(id,command)=>command.kind==='native-voice-check'?{ready:true}:false;
 w.start('second');await settle();await settle();assert.equal(w.muted(),true);
 w.close('first');await settle();assert.equal(w.muted(),false);
});
it('restoration respects a user-owned mute change made during the Watch call',async()=>{
 const w=voiceFixture();w.start('first');await settle();
 w.chrome.tabs.get=async()=>({id:2,mutedInfo:{muted:true,reason:'user'}});
 w.close('first');await settle();assert.equal(w.muted(),true);
});

it('cloud voice commands and events stay bound to the observed cloud document and mute lease',async()=>{
 const url=`https://chatgpt.com/local/${uuid}`,w=load([{id:3,url}]);let muted=false;const sent=[];
 w.chrome.tabs.get=async()=>({id:3,url,mutedInfo:{muted,reason:muted?'extension':'user',extensionId:'ext'}});
 w.chrome.tabs.update=async(id,change)=>{if(change.muted!==undefined)muted=change.muted;};
 w.chrome.tabs.sendMessage=async(id,command)=>{sent.push({id,command});return command.kind==='native-voice-check'?{ready:true}:true;};
 const sender={id:'ext',frameId:0,url,tab:{id:3}};
 w.hooks.message[0]({version:1,kind:'observation',url,documentId:'cloud-doc',identity:url,turns:[]},sender);
 w.hooks.native[0]({kind:'native-voice',action:'start',callId:'cloud',threadId:uuid,documentId:'cloud-doc',url,expiresAt:Date.now()+30000});
 await settle();await settle();assert.equal(muted,true);assert.equal(sent.at(-1).id,3);
 const event={version:1,kind:'native-voice-event',url,documentId:'cloud-doc',identity:url,event:{callId:'cloud',threadId:uuid,state:'closed'}};
 const count=w.posted.length;w.hooks.message[0]({...event,documentId:'foreign'},sender);assert.equal(w.posted.length,count);
 w.hooks.message[0](event,sender);await settle();await settle();assert.equal(muted,false);
});

it('opening a sidebar cloud chat preserves the separate Dot owner for the next explicit call',async()=>{
 const w=load([{id:1,url:dot,mutedInfo:{muted:false}}]);
 const sender={id:'ext',frameId:0,url:dot,tab:{id:1}},doc='00000000-0000-4000-8000-000000000001',directoryDoc='00000000-0000-4000-8000-000000000002';
 w.hooks.message[0]({version:1,kind:'observation',url:dot,documentId:doc,identity:'selected-dot',nativeVoice:true,visibility:'visible',turns:[]},sender);
 w.hooks.message[0]({version:1,kind:'directory-observation',url:dot,documentId:directoryDoc,observedAt:Date.now(),visibility:'visible',blocked:false,directory:[{threadId:uuid,title:'Cloud chat',working:true}]},sender);
 const sent=[];w.chrome.tabs.sendMessage=async(id,cmd)=>{sent.push({id,cmd});return cmd.kind==='native-voice-check'?{ready:true}:true;};
 w.hooks.native[0]({version:1,kind:'open-cloud-chat',threadId:uuid,url:`https://chatgpt.com/local/${uuid}`,requestId:'select',expiresAt:Date.now()+5000});
 await settle();await settle();assert.equal(w.created.length,1);assert.equal(w.created[0].active,false);assert.equal(sent.length,0);
 w.hooks.native[0]({kind:'native-voice',action:'start',url:dot,documentId:doc,threadId:'configured-dot',callId:'next-call',expiresAt:Date.now()+5000});
 await settle();await settle();
 assert.deepEqual(sent.map(x=>x.id),[1,1]);assert.equal(sent[1].cmd.documentId,doc);assert.equal(sent[1].cmd.callId,'next-call');
 assert.equal(w.posted.some(x=>x.kind==='native-voice-event'&&x.event?.state==='failed'),false);
});
it('selection observation targets only the exact cloud owner and never the separate call page',async()=>{
 const url=`https://chatgpt.com/local/${uuid}`,w=load([{id:1,url},{id:2,url:dot}]),sent=[];
 w.chrome.tabs.sendMessage=async(id,command)=>{sent.push({id,command});};
 for(const [id,at,doc] of [[1,url,'cloud-document'],[2,dot,'dot-document']])w.hooks.message[0]({version:1,kind:'observation',url:at,documentId:doc,turns:[],visibility:'visible'}, {id:'ext',frameId:0,url:at,tab:{id}});
 w.hooks.native[0]({kind:'observe',url,documentId:'stale'});await settle();assert.equal(sent.length,0);
 w.hooks.native[0]({kind:'observe',url,documentId:'cloud-document'});await settle();assert.deepEqual(sent.map(s=>s.id),[1]);
 assert.equal(sent[0].command.kind,'observe');assert.equal(w.created.length,0);
});
it('only fresh scoped selections can request history; heartbeats stay read-only observations',async()=>{
 const url=`https://chatgpt.com/local/${uuid}`,w=load([{id:1,url},{id:2,url:dot}]),sent=[];
 w.chrome.tabs.sendMessage=async(id,command)=>{sent.push({id,command});};
 for(const [id,at,doc] of [[1,url,'cloud'],[2,dot,'dot']])w.hooks.message[0]({version:1,kind:'observation',url:at,documentId:doc,turns:[]},{id:'ext',frameId:0,url:at,tab:{id}});
 const expiry=Date.now()+5000;
 w.hooks.native[0]({kind:'observe',url,documentId:'cloud',latest:true,refreshPicker:true,expiresAt:expiry});await settle();
 assert.equal(sent[0].command.latest,true);assert.equal(sent[0].command.expiresAt,expiry);assert.equal(sent[0].command.documentId,'cloud');
 assert.equal(sent[0].command.refreshPicker,true);
 sent.length=0;const pickerExpiry=Date.now()+13000;
 w.hooks.native[0]({kind:'observe',url,documentId:'cloud',latest:true,refreshPicker:true,expiresAt:expiry,pickerExpiresAt:pickerExpiry});await settle();
 assert.equal(sent[0].command.pickerExpiresAt,pickerExpiry);assert.equal(sent[0].command.refreshPicker,true);
 for(const bad of [expiry-1,Date.now()+15000]){
  sent.length=0;w.hooks.native[0]({kind:'observe',url,documentId:'cloud',latest:true,refreshPicker:true,expiresAt:expiry,pickerExpiresAt:bad});await settle();
  assert.equal(sent[0].command.refreshPicker,undefined);assert.equal(sent[0].command.pickerExpiresAt,undefined);
 }
 sent.length=0;w.hooks.native[0]({kind:'observe',url:dot,documentId:'dot',latest:true,expiresAt:expiry});await settle();
 assert.equal(sent[0].command.latest,true);assert.equal(sent[0].command.documentId,'dot');
 for(const message of [{kind:'observe'}, {kind:'observe',url,documentId:'cloud',latest:true,expiresAt:0}, {kind:'observe',url:dot,documentId:'wrong',latest:true,expiresAt:expiry}]){
  sent.length=0;w.hooks.native[0]({...message,refreshPicker:true});await settle();assert.equal(sent.some(x=>x.command.latest),false);assert.equal(sent.some(x=>x.command.refreshPicker),false);
 }
});

it('drives only a short exact-document history lease from the worker, without renewing page actions',async()=>{
 const url=`https://chatgpt.com/local/${uuid}`,sent=[],timers=new Map();let now=Date.now(),serial=0;
 class Clock extends Date {static now(){return now;}}
 const clock={Date:Clock,setTimeout:fn=>{const id=++serial;timers.set(id,fn);return id;},clearTimeout:id=>timers.delete(id)};
 const w=load([{id:1,url}],{},clock);w.chrome.tabs.sendMessage=async(id,command)=>sent.push({id,command});
 const register=doc=>w.hooks.message[0]({version:1,kind:'observation',url,documentId:doc,turns:[]},{id:'ext',frameId:0,url,tab:{id:1}});
 const advance=async ms=>{now+=ms;const queued=[...timers.values()];timers.clear();queued.forEach(fn=>fn());await settle();};
 register('first');w.hooks.native[0]({kind:'observe',url,documentId:'first',latest:true,expiresAt:now+5000});await settle();
 assert.equal(sent[0].command.latest,true);await advance(700);
 assert.deepEqual(JSON.parse(JSON.stringify(sent.at(-1))),{id:1,command:{kind:'observe',url,documentId:'first'}});
 register('new-document');const count=sent.length;await advance(700);assert.equal(sent.length,count);assert.equal(timers.size,0);
 w.hooks.native[0]({kind:'observe',url,documentId:'new-document',latest:true,expiresAt:now+5000});await settle();
 const restarted=sent.length;await advance(15000);assert.equal(sent.length,restarted+1);assert.equal(sent.at(-1).command.latest,undefined);assert.equal(timers.size,0);
 w.hooks.native[0]({kind:'observe'});await settle();assert.equal(timers.size,0,'ordinary heartbeat cannot start history traversal');
});


it('fresh voice-only readiness observation never starts a history scroll lease',async()=>{
 const url='https://chatgpt.com/dots/home',w=load([{id:1,url}]),sent=[];
 w.chrome.tabs.sendMessage=async(id,command)=>{sent.push({id,command});return true;};
 w.hooks.message[0]({version:1,kind:'observation',url,documentId:'dot',turns:[]},{id:'ext',frameId:0,url,tab:{id:1}});
 w.hooks.native[0]({kind:'observe',url,documentId:'dot',refreshVoice:true,latest:true,refreshPicker:true,expiresAt:Date.now()+2000});await settle();
 assert.equal(sent.length,1);assert.equal(sent[0].command.refreshVoice,true);
 assert.equal(sent[0].command.latest,undefined);assert.equal(sent[0].command.refreshPicker,undefined);
 sent.length=0;w.hooks.native[0]({kind:'observe',url,documentId:'dot',refreshVoice:true,expiresAt:0});await settle();
 assert.equal(sent.some(x=>x.command.refreshVoice),false);
 sent.length=0;w.hooks.native[0]({kind:'observe',url,documentId:'stale-document',refreshVoice:true,expiresAt:Date.now()+2000});await settle();
 assert.equal(sent.length,0);
});

it('exact diagnostic route attaches metadata only and refuses foreign, private, subframe, stale and repeated frames',async()=>{
 const url='https://chatgpt.com/dots/test-diagnostic';
 const manifest={content_scripts:[{matches:[url],js:['dot-route-diagnostic.js']}]};
 const w=load([{id:80,url},{id:81,url:url+'?other'},{id:82,url,incognito:true}],{}, {},manifest);
 w.hooks.installed[0]();await new Promise(r=>setTimeout(r,5));
 assert.equal(w.injected.length,1);assert.deepEqual(Array.from(w.injected[0].files),['dot-route-diagnostic.js']);
 const message={kind:'dot-route-diagnostic',url,documentId:'00000000-0000-4000-a000-000000000001',observedAt:Date.now()};
 const sender={id:'ext',frameId:0,url,tab:{id:80}};
 for(const bad of [{...sender,frameId:1},{...sender,id:'foreign'},{...sender,url:url+'?other'},{...sender,tab:{id:80,incognito:true}}])w.hooks.message[0](message,bad);
 w.hooks.message[0]({...message,observedAt:Date.now()-16000},sender);assert.equal(w.posted.length,0);
 for(let i=0;i<4;i++)w.hooks.message[0](message,sender);assert.equal(w.posted.length,3);
 assert.deepEqual(w.created,[]);assert.deepEqual(w.stored,[]);
});

it('attaches direct Dot chat and voice hooks without opening tabs or granting malformed routes',async()=>{
 const url='https://chatgpt.com/dots/00000000-0000-4000-8000-000000000001~'+'2'.repeat(32);
 const w=load([{id:90,url},{id:91,url:url+'?x=1'},{id:92,url:url+'/other'},{id:93,url:url.replace('00000001~','00000002~')}],{}, {},{content_scripts:[{matches:[url],js:['content.js']}]});
 w.hooks.installed[0]();await new Promise(r=>setTimeout(r,5));
 assert.equal(w.injected.length,2);assert.ok(w.injected.every(x=>x.target.tabId===90));
 assert.deepEqual(Array.from(w.injected[1].files),['voice-controller.js','content.js']);
 assert.deepEqual(w.created,[]);assert.deepEqual(w.posted,[]);
});


it('standby local receivers probe ownership without forwarding and recover after owner removal',()=>{
 const url=`https://chatgpt.com/local/${uuid}`,w=load([{id:1,url},{id:2,url}]);
 const sender=id=>({id:'ext',frameId:0,url,tab:{id}});
 const probe=id=>{let reply;w.hooks.message[0]({version:1,kind:'receiver-role',url,documentId:'d'+id},sender(id),r=>reply=r);return reply;};
 assert.equal(probe(2).passive,false);assert.equal(w.posted.length,0);
 w.hooks.message[0]({version:1,kind:'observation',url,documentId:'d1',visibility:'hidden',turns:[]},sender(1));
 let reply;w.hooks.message[0]({version:1,kind:'observation',url,documentId:'d2',visibility:'hidden',turns:[]},sender(2),r=>reply=r);
 assert.equal(reply.passive,true);assert.equal(probe(2).passive,true);assert.equal(probe(1).passive,false);
 assert.equal(w.posted.length,1);
 w.hooks.removed[0](1);assert.equal(probe(2).passive,false);
 w.hooks.message[0]({version:1,kind:'observation',url,documentId:'d2',visibility:'hidden',turns:[]},sender(2));
 assert.equal(w.posted.at(-1).documentId,'d2');
 let invalid=false;w.hooks.message[0]({version:1,kind:'receiver-role',url,documentId:'d2'},{...sender(2),id:'foreign'},()=>invalid=true);
 assert.equal(invalid,false);
});

// Bringing a Dot back (recoverDot): asked by the native host only when the Dot's page is not reporting or cannot show the Dot.
const recovered=async(w,clock=w.clock)=>{for(let i=0;i<(clock?240:60);i++){const frame=w.posted.find(x=>x.kind==='dot-recover-result');if(frame){w.posted.splice(w.posted.indexOf(frame),1);return frame.action;}if(clock)await clock.advance(25);else await new Promise(r=>setTimeout(r,50));}return 'none';};
const recover=(w,reason,requestId='r1')=>w.hooks.native[0]({version:1,kind:'recover-dot',requestId,url:dot,reason,expiresAt:(w.clock?.now()??Date.now())+5000});
// A Dot page is brought back by sending its tab through the Dots page (a reload of its own address would go home).
const backTo=w=>w.updates.filter(u=>u.opts.url===DOTS).map(u=>u.id);
function dotWorker(tabs,{focused=false,saved={},clock}={}){
 const w=load(tabs,saved,clock||{}),reloads=[],updates=[],nudges=[],session={};
 // How a page lands after a reload, navigation or new tab: 'reports' (the Dot is back) or a redirect elsewhere.
 const land={mode:'reports'};
 const scheduleArrive=clock?.setTimeout||setTimeout;
 const arrive=id=>scheduleArrive(()=>{
  const tab=tabs.find(t=>t.id===id);
  if(land.mode==='reports'){if(tab){tab.url=dot;tab.status='complete';}observe(id);}
  else if(tab){tab.url='https://chatgpt.com/';tab.status='complete';}
 },20);
 w.chrome.tabs.reload=async id=>{reloads.push(id);arrive(id);};
 w.chrome.tabs.update=async(id,opts)=>{if('url' in opts){updates.push({id,opts});arrive(id);}}; // navigations only, not tab protection
 const create=w.chrome.tabs.create;w.chrome.tabs.create=async opts=>{const tab=await create(opts);arrive(tab.id);return tab;};
 w.chrome.tabs.sendMessage=async(id,command)=>{nudges.push({id,command});if(command.kind==='popup-hook-version')return {callActive:false,sending:false};};
 const removed=[];w.chrome.tabs.remove=async id=>{removed.push(id);const i=tabs.findIndex(t=>t.id===id);if(i>=0)tabs.splice(i,1);for(const f of w.hooks.removed)f(id);};
 w.chrome.windows={get:async()=>({focused})};
 w.chrome.storage.session={get:async key=>({[key]:session[key]}),set:async value=>{Object.assign(session,value);},remove:async key=>{delete session[key];}};
 // The native port opens with the first accepted report; a separate cloud chat page provides it.
 w.hooks.message[0]({version:1,kind:'observation',url:`https://chatgpt.com/local/${uuid}`,documentId:'local',turns:[]},{id:'ext',frameId:0,url:`https://chatgpt.com/local/${uuid}`,tab:{id:50}});
 function observe(tabId,url=dot){w.hooks.message[0]({version:1,kind:'observation',url,documentId:'d'+tabId,identity:saved.dotSelection?.namespace??'selected',turns:[]},{id:'ext',frameId:0,url,tab:{id:tabId}});}
 return {...w,reloads,updates,nudges,land,observe,removed,clock};
}
it('reloads a Dot page that stays silent when asked to report, then lets it load before touching it again',async()=>{
 const clock=createFakeClock();
 const w=dotWorker([{id:1,url:dot,status:'complete',active:false}],{clock});
 w.observe(1);recover(w,'silent');
 assert.equal(await recovered(w),'reloaded');
 assert.deepEqual(backTo(w),[1]);assert.equal(w.nudges.filter(x=>x.command.kind==='observe').length,1);
 recover(w,'silent','r2');
 assert.equal(await recovered(w),'loading');assert.deepEqual(backTo(w),[1]);
});
it('leaves a quiet Dot page alone when it reports as soon as it is asked',async()=>{
 const w=dotWorker([{id:1,url:dot,status:'complete',active:false}]);
 w.chrome.tabs.sendMessage=async(id,command)=>{if(command.kind==='observe')w.observe(id);};
 recover(w,'no-page');
 assert.equal(await recovered(w),'observed');assert.deepEqual(w.reloads,[]);
});
it('reloads a Dot page that cannot show the Dot without waiting, but never one in front of the user, in a call or playing audio',async()=>{
 let w=dotWorker([{id:1,url:dot,status:'complete',active:false}]);
 recover(w,'blocked');assert.equal(await recovered(w),'reloaded');assert.equal(w.nudges.some(nudge=>nudge.command.kind==='observe'),false);
 w=dotWorker([{id:1,url:dot,status:'complete',active:true,windowId:1}],{focused:true});
 recover(w,'blocked');assert.equal(await recovered(w),'refused');
 w=dotWorker([{id:1,url:dot,status:'complete',active:false,audible:true}]);
 recover(w,'blocked');assert.equal(await recovered(w),'refused');
 assert.deepEqual(w.reloads,[]);
 w=dotWorker([{id:1,url:dot,status:'complete',active:true,windowId:1}],{focused:false}); // Chrome is in the background
 recover(w,'blocked');assert.equal(await recovered(w),'reloaded');
});
it('takes back only the tab ChatGPT redirected the Dot out of, and otherwise opens the Dot in the background',async()=>{
 const tabs=[{id:7,url:dot,status:'complete',active:false}];
 let w=dotWorker(tabs);w.observe(7);
 tabs[0].url='https://chatgpt.com/';w.hooks.updated[0](7,{url:tabs[0].url});
 recover(w,'no-page');assert.equal(await recovered(w),'navigated');
 assert.deepEqual(JSON.parse(JSON.stringify(w.updates)),[{id:7,opts:{url:DOTS}}]);assert.equal(w.created.length,0);
 const chat=[{id:7,url:dot,status:'complete',active:false}];
 w=dotWorker(chat);w.observe(7);chat[0].url=`https://chatgpt.com/c/${uuid}`;w.hooks.updated[0](7,{url:chat[0].url}); // as Chrome reports it
 recover(w,'no-page');assert.equal(await recovered(w),'created');
 assert.deepEqual(w.updates,[]);assert.equal(w.created[0].url,DOTS);assert.equal(w.created[0].active,false);
});
it('refuses to bring back anything that is not the configured Dot route',async()=>{
 const w=dotWorker([]);
 w.hooks.native[0]({version:1,kind:'recover-dot',requestId:'r1',url:`https://chatgpt.com/local/${uuid}`,reason:'no-page',expiresAt:Date.now()+5000});
 assert.equal(await recovered(w),'refused');
 w.hooks.native[0]({version:1,kind:'recover-dot',requestId:'r2',url:dot,reason:'whatever',expiresAt:Date.now()+5000});
 assert.equal(await recovered(w),'refused');assert.equal(w.created.length,0);
});
const VPN_ON={levelOfControl:'controlled_by_other_extensions',value:{mode:'fixed_servers'}};
const VPN_OFF={levelOfControl:'controlled_by_other_extensions',value:{mode:'direct'}};
const refreshMs=150*60000,alarmName='dot-maintenance';
const dotSelection={namespace:'a'.repeat(32),profileLabel:'Fixture profile'};
async function fireMaintenance(w){
 w.alarms.delete(alarmName);
 w.hooks.alarm[0]({name:alarmName});
 await settle();
}
it('uses redirects as availability evidence, throttles Watch recovery, and returns through the same tab without a VPN',async()=>{
 const clock=createFakeClock(),saved={dotSelection},tabs=[];
 let w=dotWorker(tabs,{clock,saved});w.land.mode='redirect';
 w.proxy.setting=VPN_ON;recover(w,'no-page');
 assert.equal(await recovered(w),'redirected');
 const at=saved.lastDotRefreshAt;
 assert.equal(w.created.length,1);
 w=dotWorker(tabs,{clock,saved});
 w.proxy.setting=VPN_OFF;w.hooks.proxy[0]();
 recover(w,'no-page','r2');assert.equal(await recovered(w),'refused');
 assert.deepEqual(backTo(w),[]);assert.equal(saved.lastDotRefreshAt,at);
 await clock.advance(refreshMs);
 recover(w,'no-page','r3');assert.equal(await recovered(w),'navigated');
 assert.deepEqual(backTo(w),[101]);assert.deepEqual(w.created,[]);
});
it('schedules idle maintenance every 150 minutes and retries a due check after a call',async()=>{
 const clock=createFakeClock(),saved={dotSelection};
 const tabs=[{id:4,url:dot,status:'complete',active:false}];
 const w=dotWorker(tabs,{clock,saved});w.observe(4);
 w.proxy.setting=VPN_OFF;
 let callActive=true;
 w.chrome.tabs.sendMessage=async(id,command)=>command.kind==='popup-hook-version'?{callActive,sending:false}:undefined;
 await settle();
 assert.equal(w.alarms.get(alarmName).scheduledTime,clock.now()+refreshMs);
 await clock.advance(refreshMs);
 await fireMaintenance(w);
 assert.deepEqual(backTo(w),[]);assert.equal(saved.lastDotRefreshAt,undefined);
 assert.equal(w.alarms.get(alarmName).scheduledTime,clock.now()+5*60000);
 callActive=false;
 await clock.advance(5*60000);
 await fireMaintenance(w);
 assert.deepEqual(backTo(w),[4]);
 assert.equal(w.alarms.get(alarmName).scheduledTime,clock.now()+refreshMs);
 await fireMaintenance(w);
 w.hooks.proxy[0]();
 await clock.advance(1000);
 assert.deepEqual(backTo(w),[4]);
});
it('never opens an unattended tab for periodic maintenance or navigates a different site',async()=>{
 const clock=createFakeClock(),saved={dotSelection,dotTab:{tabId:5,url:dot}};
 const w=dotWorker([{id:5,url:'https://example.invalid/',status:'complete'}],{clock,saved});
 await clock.advance(refreshMs);
 await fireMaintenance(w);
 assert.deepEqual(backTo(w),[]);assert.deepEqual(w.created,[]);
});
it('reloads a Dot page in front of the user when the Watch asks and the page itself reports it cannot show the Dot',async()=>{
 const w=dotWorker([{id:6,url:dot,status:'complete',active:true,windowId:1}],{focused:true});
 w.hooks.message[0]({version:1,kind:'observation',url:dot,documentId:'d6',identity:'selected',blocked:true,turns:[]},{id:'ext',frameId:0,url:dot,tab:{id:6}});
 recover(w,'blocked');assert.equal(await recovered(w),'reloaded');assert.deepEqual(backTo(w),[6]);
});
it('takes the Dot tab ChatGPT sent away back even in front of the user, and still knows it after the extension reloads',async()=>{
 const saved={},tabs=[{id:8,url:dot,status:'complete',active:true,windowId:1}];
 let w=dotWorker(tabs,{focused:true,saved});w.observe(8);
 tabs[0].url='https://chatgpt.com/';
 w=dotWorker(tabs,{focused:true,saved});                      // the extension was reloaded: a new worker, same local storage
 recover(w,'no-page');assert.equal(await recovered(w),'navigated');
 assert.deepEqual(JSON.parse(JSON.stringify(w.updates)),[{id:8,opts:{url:DOTS}}]);assert.equal(w.created.length,0);
 for(const f of w.hooks.startup)f();await new Promise(r=>setTimeout(r,5)); // Chrome restarted: tab ids start over
 assert.equal(saved.dotTab,undefined);
});
it('recovers a known redirected Dot in place on the maintenance alarm',async()=>{
 const clock=createFakeClock(),saved={dotSelection};
 const tabs=[{id:9,url:dot,status:'complete',active:true,windowId:1,pinned:true}];
 const w=dotWorker(tabs,{focused:true,clock,saved});w.observe(9);
 tabs[0].url='https://chatgpt.com/';w.hooks.updated[0](9,{url:tabs[0].url});
 w.proxy.setting=VPN_OFF;w.hooks.proxy[0]();
 await settle();assert.deepEqual(backTo(w),[]);
 await clock.advance(refreshMs);
 await fireMaintenance(w);
 assert.deepEqual(backTo(w),[9]);assert.deepEqual(w.created,[]);
});
it('leaves one tab of the Dot open: the one it brought back closes the other Dot tabs and its own leftovers on ChatGPT home',async()=>{
 const clock=createFakeClock();
 const tabs=[{id:20,url:'https://chatgpt.com/',status:'complete',active:false},{id:21,url:dot,status:'complete',active:false},
  {id:22,url:dot,status:'complete',active:false,pinned:true}];
 const w=dotWorker(tabs,{saved:{recoveryTabs:[20]},clock});
 tabs[2].audible=true;
 recover(w,'silent','busy');assert.equal(await recovered(w),'refused');
 assert.deepEqual(backTo(w),[]);
 tabs[2].audible=false;tabs[2].pinned=false;
 recover(w,'silent');
 assert.equal(await recovered(w),'reloaded');
 assert.deepEqual(backTo(w),[21]);
 assert.deepEqual(w.removed,[20,22]);
 assert.deepEqual(tabs.map(t=>t.id),[21]);
});
it('treats a pinned tab that shows the Dot as its tab: keeps it, closes the other Dot tab, and brings that pinned tab back first',async()=>{
 const tabs=[{id:30,url:dot,status:'complete',active:false,pinned:true},{id:31,url:dot,status:'complete',active:false}];
 const w=dotWorker(tabs);
 w.observe(31);                                               // an ordinary Dot tab reported first
 w.hooks.message[0]({version:1,kind:'observation',url:dot,documentId:'d30',identity:'selected',turns:[]},{id:'ext',frameId:0,url:dot,tab:{id:30,pinned:true}});
 for(let i=0;i<40&&!w.removed.length;i++)await new Promise(r=>setTimeout(r,25));
 assert.deepEqual(w.removed,[31]);assert.deepEqual(tabs.map(t=>t.id),[30]);
 tabs[0].url='https://chatgpt.com/';w.hooks.updated[0](30,{url:tabs[0].url});   // as Chrome reports it
 tabs.push({id:32,url:dot,status:'complete',active:false});w.observe(32);           // another tab was the last to show it
 tabs[1].url='https://chatgpt.com/';w.hooks.updated[0](32,{url:tabs[1].url});   // and was sent home too
 recover(w,'no-page');assert.equal(await recovered(w),'navigated');
 assert.equal(w.updates[0].id,30,'the pinned tab is brought back first');
});
it('reloads a tab once it reaches the Dot through the Dots page, so the Dot really loads and reports',async()=>{
 const tabs=[{id:40,url:dot,status:'complete',active:false}];const w=dotWorker(tabs);w.observe(40);
 tabs[0].url='https://chatgpt.com/';w.hooks.updated[0](40,{url:tabs[0].url});
 w.land.mode='none';w.chrome.tabs.update=async(id,opts)=>{if('url' in opts)w.updates.push({id,opts});};
 recover(w,'no-page');for(let i=0;i<40&&!w.updates.length;i++)await new Promise(r=>setTimeout(r,25));
 assert.deepEqual(w.reloads,[]);
 tabs[0].url=dot;w.hooks.updated[0](40,{url:dot});await settle(); // the Dots page moved on to the Dot inside the page
 assert.deepEqual(w.reloads,[40]);
 w.hooks.updated[0](40,{url:dot});assert.deepEqual(w.reloads,[40],'only once');
});
it('brings the Dot back in a pinned ChatGPT tab on ChatGPT home before opening another, even before that tab showed it',async()=>{
 const tabs=[{id:50,url:'https://chatgpt.com/',status:'complete',active:true,windowId:1,pinned:true}];const w=dotWorker(tabs,{focused:true});
 recover(w,'no-page');assert.equal(await recovered(w),'navigated');
 assert.deepEqual(JSON.parse(JSON.stringify(w.updates)),[{id:50,opts:{url:DOTS}}]);assert.equal(w.created.length,0);
});
it('tells the host why it ignores a Dot report from a second tab, once a minute, without page content',async()=>{
 const tabs=[{id:60,url:dot,status:'complete',active:false},{id:61,url:dot,status:'complete',active:false}];const w=dotWorker(tabs);
 w.observe(60);
 const second=()=>w.hooks.message[0]({version:1,kind:'observation',url:dot,documentId:'d61',identity:'selected',visibility:'hidden',turns:[{id:'secret'}]},{id:'ext',frameId:0,url:dot,tab:{id:61}});
 second();second();
 const drops=w.posted.filter(m=>m.kind==='dot-drop');
 assert.deepEqual(JSON.parse(JSON.stringify(drops)),[{version:1,kind:'dot-drop',reason:'duplicate',pinned:false,visible:false}]);
});
it('takes a Dot report from where the tab is now when ChatGPT moved it between Dot addresses inside the page',async()=>{
 const lumen='https://chatgpt.com/dots/11111111-2222-3333-4444-555555555555~'+'b'.repeat(32);
 const manifest={content_scripts:[{js:['content.js'],matches:[dot,lumen]}]};
 const tabs=[{id:70,url:lumen,status:'complete',active:true,pinned:true}];const w=load(tabs,{},{},manifest);
 const report=url=>w.hooks.message[0]({version:1,kind:'observation',url,documentId:'d70',identity:'selected',visibility:'visible',turns:[]},{id:'ext',frameId:0,url:dot,tab:{id:70,pinned:true}});
 report(lumen);await new Promise(r=>setTimeout(r,10));        // Chrome still names /dots/home, where the page was loaded
 assert.ok(w.posted.some(m=>m.kind==='observation'&&m.url===lumen),'the report counts for the address the tab is on');
 assert.ok(w.posted.some(m=>m.kind==='dot-drop'&&m.reason==='url-mismatch'));
 tabs[0].url=dot;const before=w.injected.length;report(lumen);await new Promise(r=>setTimeout(r,10)); // a stale script instead
 assert.ok(w.injected.length>before,'a stale script is started again for the address the tab is on');
});
it('forwards observations from chatgpt.com/ or /dots/ and voice events across SPA Dot navigation',async()=>{
 const lumen='https://chatgpt.com/dots/11111111-2222-3333-4444-555555555555~'+'b'.repeat(32);
 const manifest={content_scripts:[{js:['content.js'],matches:[dot,lumen]}]};
 const tabs=[{id:71,url:lumen,status:'complete',active:true,pinned:true}];const w=load(tabs,{},{},manifest);
 w.hooks.message[0]({version:1,kind:'observation',url:lumen,documentId:'d71',identity:'selected',visibility:'visible',nativeVoice:true,turns:[]},
  {id:'ext',frameId:0,url:'https://chatgpt.com/dots/',tab:{id:71,pinned:true}});
 await new Promise(r=>setTimeout(r,10));
 assert.ok(w.posted.some(m=>m.kind==='observation'&&m.url===lumen));
 w.hooks.message[0]({version:1,kind:'native-voice-event',url:lumen,documentId:'d71',identity:'selected',event:{callId:'c1',state:'accepted'}},
  {id:'ext',frameId:0,url:dot,tab:{id:71,pinned:true}});
 await new Promise(r=>setTimeout(r,10));
 assert.ok(w.posted.some(m=>m.kind==='native-voice-event'&&m.event.callId==='c1'));
});
it('lets a pinned or fresh Dot tab supersede a silent/unpinned owner and closes stray /dots/home tabs',async()=>{
 const lumen='https://chatgpt.com/dots/11111111-2222-3333-4444-555555555555~'+'b'.repeat(32);
 const manifest={content_scripts:[{js:['content.js'],matches:[dot,lumen]}]};
 let now=1000000;
 class Clock extends Date{static now(){return now;}}
 const tabs=[{id:1,url:lumen,status:'complete',pinned:false},{id:2,url:lumen,status:'complete',pinned:true},{id:3,url:dot,status:'complete',pinned:false}];
 const w=load(tabs,{},{Date:Clock},manifest);
 const removed=[];w.chrome.tabs.remove=async id=>{removed.push(id);};
 w.hooks.message[0]({version:1,kind:'observation',url:lumen,documentId:'d1',identity:'selected',visibility:'hidden',nativeVoice:true,turns:[]},{id:'ext',frameId:0,url:lumen,tab:{id:1,pinned:false}});
 assert.equal(w.posted.at(-1).documentId,'d1');
 w.hooks.message[0]({version:1,kind:'observation',url:lumen,documentId:'d2',identity:'selected',visibility:'hidden',nativeVoice:false,turns:[]},{id:'ext',frameId:0,url:lumen,tab:{id:2,pinned:true}});
 await settle();
 assert.equal(w.posted.at(-1).documentId,'d2','pinned tab takes ownership immediately');
 assert.ok(removed.includes(1)&&removed.includes(3),'closes unpinned Dot tabs across both /dots/home and direct route');
 now+=30000;
 w.hooks.message[0]({version:1,kind:'observation',url:lumen,documentId:'d4',identity:'selected',visibility:'hidden',nativeVoice:false,turns:[]},{id:'ext',frameId:0,url:lumen,tab:{id:4,pinned:false}});
 assert.equal(w.posted.at(-1).documentId,'d4','fresh tab supersedes stale silent owner');
});
it('probes dot-hook diagnostic on a direct Dot route in owners',async()=>{
 const lumen='https://chatgpt.com/dots/11111111-2222-3333-4444-555555555555~'+'b'.repeat(32);
 const manifest={content_scripts:[{js:['content.js'],matches:[dot,lumen]}]};
 const w=load([{id:1,url:lumen}],[],{},manifest),sent=[];
 w.chrome.tabs.sendMessage=async(id,command)=>{sent.push({id,command});return command.kind==='receiver-diagnostic'?{documentId:'d1',hookVersion:'0.3.87'}:undefined;};
 w.hooks.message[0]({version:1,kind:'observation',url:lumen,documentId:'d1',identity:'selected',turns:[]},{id:'ext',frameId:0,url:lumen,tab:{id:1}});
 w.hooks.native[0]({kind:'observe'});await settle();
 assert.equal(sent.find(x=>x.command.kind==='receiver-diagnostic')?.command.url,lumen);
 assert.deepEqual(JSON.parse(JSON.stringify(w.posted.at(-1))),{kind:'receiver-diagnostic',code:'dot-hook',hookVersion:'0.3.87'});
});
it('answers popup-status and popup-open-dot only for extension popup senders',async()=>{
 const w=dotWorker([{id:1,url:dot,status:'complete',active:false,pinned:true}],{saved:{dotSelection:{namespace:'a'.repeat(32),profileLabel:'Fixture profile'}}});
 w.hooks.message[0]({version:1,kind:'observation',url:dot,documentId:'d1',identity:dotSelection.namespace,turns:[]},{id:'ext',frameId:0,url:dot,tab:{id:1}});w.hooks.native[0]({status:'ready'});
 let tabReply=null;w.hooks.message[0]({kind:'popup-status'},{id:'ext',frameId:0,url:dot,tab:{id:1}},r=>tabReply=r);
 assert.equal(tabReply,null);
 const popupRes=await new Promise(resolve=>w.hooks.message[0]({kind:'popup-status'},{id:'ext'},resolve));
 assert.equal(popupRes.nativeConnected,true);assert.equal(popupRes.hostStatus,'ready');assert.equal(popupRes.dotLinked,true);assert.equal(popupRes.dotOpen,true);
 w.chrome.tabs.sendMessage=async(id,command)=>{if(command.kind==='observe')w.observe(id);};
 const focusedRes=await new Promise(resolve=>w.hooks.message[0]({kind:'popup-open-dot'},{id:'ext'},resolve));
 assert.equal(focusedRes.action,'focused');
 w.chrome.tabs.sendMessage=async(id,command)=>{if(command.kind==='popup-hook-version')return {callActive:false};if(command.kind==='observe')w.hooks.message[0]({version:1,kind:'observation',url:dot,documentId:'d'+id,identity:'selected',blocked:true,turns:[]},{id:'ext',frameId:0,url:dot,tab:{id}});};
 const reloadedRes=await new Promise(resolve=>w.hooks.message[0]({kind:'popup-open-dot'},{id:'ext'},resolve));
 assert.equal(reloadedRes.action,'reloaded');
});
it('shares the maintenance cooldown with load errors and rechecks the error before navigating',async()=>{
 const clock=createFakeClock(),saved={dotSelection},tabs=[{id:1,url:dot,status:'complete',pinned:true}];
 const w=dotWorker(tabs,{clock,saved});
 let callActive=false,loadError=false;
 w.chrome.tabs.sendMessage=async(id,command)=>command.kind==='popup-hook-version'?{callActive,dotLoadError:loadError}:undefined;
 const sendError=(senderUrl=dot)=>new Promise(resolve=>w.hooks.message[0](
  {version:1,kind:'dot-load-error',url:dot,documentId:'d1'},
  {id:'ext',frameId:0,url:senderUrl,tab:tabs[0]},
  resolve,
 ));
 assert.equal((await sendError()).outcome,'refused','ignore an error from an earlier document');
 loadError=true;callActive=true;
 assert.equal((await sendError()).outcome,'busy');
 assert.equal(saved.lastDotRefreshAt,undefined);
 callActive=false;
 assert.equal((await sendError('https://chatgpt.com/')).outcome,'reloaded','accept the same live Dot after an in-page route change');
 await clock.advance(30);
 assert.equal((await sendError()).outcome,'refused');
 recover(w,'blocked','r2');assert.equal(await recovered(w),'refused');
 assert.deepEqual(backTo(w),[1]);
 await clock.advance(refreshMs);
 await fireMaintenance(w);
 assert.deepEqual(backTo(w),[1,1]);
});
it('reuses a pinned /dots/home tab without creating duplicates when recovering another Dot route',async()=>{
 const lumen='https://chatgpt.com/dots/00000000-0000-4000-8000-000000000001~'+'a'.repeat(32);
 const manifest={content_scripts:[{js:['content.js'],matches:[dot,lumen]}]};
 const tabs=[{id:10,url:dot,status:'complete',active:false,pinned:true}];
 const clock=createFakeClock();
 const w=load(tabs,{dotSelection:{namespace:'a'.repeat(32),profileLabel:'Lumen’s profile'}},clock,manifest);
 const updates=[];
 w.chrome.tabs.update=async(id,opts)=>{if('url'in opts){updates.push({id,opts});const t=tabs.find(x=>x.id===id);if(t)t.url=opts.url;clock.setTimeout(()=>{if(t){t.url=dot;t.status='complete';}w.hooks.message[0]({version:1,kind:'observation',url:dot,documentId:'d10b',identity:'selected',turns:[]},{id:'ext',frameId:0,url:dot,tab:{id,pinned:true}});},20);}};
 w.hooks.message[0]({version:1,kind:'observation',url:`https://chatgpt.com/local/${uuid}`,documentId:'loc',turns:[]},{id:'ext',frameId:0,url:`https://chatgpt.com/local/${uuid}`,tab:{id:50}});
 w.chrome.tabs.sendMessage=async(id,command)=>{if(command.kind==='observe')w.hooks.message[0]({version:1,kind:'observation',url:dot,documentId:'d10',identity:'selected',turns:[]},{id:'ext',frameId:0,url:dot,tab:{id,pinned:true}});};
 w.hooks.native[0]({version:1,kind:'recover-dot',requestId:'reuse-obs',url:lumen,reason:'no-page',expiresAt:clock.now()+5000});
 assert.equal(await recovered(w,clock),'observed');
 assert.equal(w.created.length,0);
 w.chrome.tabs.sendMessage=async()=>{};
 w.hooks.native[0]({version:1,kind:'recover-dot',requestId:'reuse-rel',url:lumen,reason:'silent',expiresAt:clock.now()+5000});
 assert.equal(await recovered(w,clock),'reloaded');
 assert.deepEqual(updates.map(u=>u.id),[10]);
 assert.equal(w.created.length,0);
});
it('nudges open receiver tabs on worker wake when owners is empty without reloading',async()=>{
 const nudged=[];
 const w=load([{id:11,url:dot,status:'complete',pinned:true},{id:12,url:'https://example.com/',status:'complete'}],{dotSelection:{namespace:'a'.repeat(32),profileLabel:'Lumen’s profile'}});
 w.hooks.startup[0]();
 await new Promise(r=>setTimeout(r,15));
 w.chrome.tabs.sendMessage=async(id,command)=>{nudged.push({id,kind:command.kind});};
 w.hooks.native[0]({kind:'observe'});
 await new Promise(r=>setTimeout(r,15));
 assert.deepEqual(nudged,[{id:11,kind:'observe'}]);
 assert.equal(w.created.length,0);
});
it('reports needsTabRefresh in popup-status, refreshes on popup-refresh-dot, and updates color-coded badge',async()=>{
 const tabs=[{id:1,url:dot,status:'complete',pinned:true,audible:false}];
 const badges=[],colors=[];let onDisc=null;
 const w=load(tabs,{dotSelection:{namespace:'a'.repeat(32),profileLabel:'Lumen’s profile'},voiceStartupDiagnostics:[{at:100,code:'abandoned-after-cleanup-idle',elapsedMs:1100,allocationMode:'standard'}]},{},{version:'0.3.90'});
 const origConnect=w.chrome.runtime.connectNative;
 w.chrome.runtime.connectNative=()=>{const p=origConnect();p.onDisconnect={addListener(fn){onDisc=fn;}};return p;};
 w.chrome.action.setBadgeText=o=>badges.push(o.text);
 w.chrome.action.setBadgeBackgroundColor=o=>colors.push(o.color);
 w.chrome.action.setTitle=()=>{};
 w.hooks.message[0]({version:1,kind:'observation',url:dot,documentId:'d1',visibility:'hidden',blocked:false,identity:'a'.repeat(32),nativeVoice:true,turns:[]},{id:'ext',frameId:0,url:dot,tab:tabs[0]});
 w.hooks.native[0]({status:'ready'});
 await new Promise(r=>setTimeout(r,20));
 assert.equal(badges.at(-1),'ON');
 assert.equal(colors.at(-1),'#157347');
 let hookVersionReply={contentVersion:'0.3.90',voiceHookVersion:'0.3.89'};
 w.chrome.tabs.sendMessage=async(id,command)=>command.kind==='popup-hook-version'?hookVersionReply:undefined;
 const staleRes=await new Promise(resolve=>w.hooks.message[0]({kind:'popup-status'},{id:'ext'},resolve));
 assert.equal(staleRes.needsTabRefresh,true);
 assert.equal(staleRes.recentVoiceDrops.length,1);
 hookVersionReply={contentVersion:'0.3.90',voiceHookVersion:'0.3.90'};
 const freshRes=await new Promise(resolve=>w.hooks.message[0]({kind:'popup-status'},{id:'ext'},resolve));
 assert.equal(freshRes.needsTabRefresh,false);
 tabs[0].audible=true;
 const busyRes=await new Promise(resolve=>w.hooks.message[0]({kind:'popup-refresh-dot'},{id:'ext'},resolve));
 assert.equal(busyRes.action,'busy');
 tabs[0].audible=false;hookVersionReply={contentVersion:'0.3.90',voiceHookVersion:'0.3.90',callActive:true,sending:false};
 const callBusyRes=await new Promise(resolve=>w.hooks.message[0]({kind:'popup-refresh-dot'},{id:'ext'},resolve));
 assert.equal(callBusyRes.action,'busy');
 hookVersionReply={contentVersion:'0.3.90',voiceHookVersion:'0.3.90',callActive:false,sending:true};
 const sendBusyRes=await new Promise(resolve=>w.hooks.message[0]({kind:'popup-refresh-dot'},{id:'ext'},resolve));
 assert.equal(sendBusyRes.action,'busy');
 hookVersionReply={contentVersion:'0.3.90',voiceHookVersion:'0.3.90',callActive:false,sending:false};
 w.proxy.setting={levelOfControl:'controlled_by_other_extensions',value:{mode:'direct'}};
 const updates=[];let reloadedId=null;
 w.chrome.tabs.update=async(id,opts)=>{if('url' in opts){updates.push({id,opts});tabs[0].url=opts.url;}};
 w.chrome.tabs.reload=async id=>{reloadedId=id;};
 const refRes=await new Promise(resolve=>w.hooks.message[0]({kind:'popup-refresh-dot'},{id:'ext'},resolve));
 assert.equal(refRes.action,'refreshed');
 assert.deepEqual(JSON.parse(JSON.stringify(updates)),[{id:1,opts:{url:DOTS}}]);
 assert.equal(reloadedId,null);
 tabs[0].url=dot;w.hooks.updated[0](1,{url:dot});await settle();
 assert.equal(reloadedId,1);
 w.proxy.setting={levelOfControl:'controlled_by_other_extensions',value:{mode:'direct'}};
 w.hooks.message[0]({version:1,kind:'observation',url:dot,documentId:'d1',visibility:'hidden',blocked:true,identity:'a'.repeat(32),nativeVoice:false,turns:[]},{id:'ext',frameId:0,url:dot,tab:tabs[0]});
 await new Promise(r=>setTimeout(r,20));
 assert.equal(badges.at(-1),'!');
 assert.equal(colors.at(-1),'#d97706');
 onDisc?.();
 await new Promise(r=>setTimeout(r,10));
 assert.equal(badges.at(-1),'OFF');
 assert.equal(colors.at(-1),'#c62828');
});
it('refreshes a stale Dot hook after an extension update with the VPN off',async()=>{
 const tabs=[{id:1,url:dot,status:'complete',pinned:true,audible:false}];
 const saved={dotSelection:{namespace:'a'.repeat(32),profileLabel:'Lumen’s profile'}};
 const w=load(tabs,saved,{},{version:'0.3.91'});
 w.proxy.setting=VPN_OFF;
 const updates=[],reloads=[];
 w.chrome.tabs.update=async(id,opts)=>{if('url' in opts){updates.push({id,opts});tabs[0].url=opts.url;}};
 w.chrome.tabs.reload=async id=>{reloads.push(id);};
 w.chrome.tabs.sendMessage=async(id,command)=>command.kind==='popup-hook-version'
  ?{contentVersion:'0.3.91',voiceHookVersion:'0.3.90',hookAcked:true,callActive:false,sending:false}:undefined;
 w.hooks.installed[0]({reason:'update',previousVersion:'0.3.90'});
 await new Promise(r=>setTimeout(r,30));
 assert.deepEqual(JSON.parse(JSON.stringify(updates)),[{id:1,opts:{url:DOTS}}]);
 assert.equal(saved.autoRefreshedUpdateVersion,'0.3.91');
 tabs[0].url=dot;w.hooks.updated[0](1,{url:dot});await settle();
 assert.deepEqual(reloads,[1]);
 w.hooks.installed[0]({reason:'update',previousVersion:'0.3.90'});
 await new Promise(r=>setTimeout(r,30));
 assert.equal(updates.length,1);
 assert.equal(reloads.length,1);
});
it('skips auto-refresh on extension update when voice handler already matches current version, when manual mode is enabled, or when a call/send is active',async()=>{
 for(const scenario of [
  {name:'already-fresh',saved:{dotSelection:{namespace:'a'.repeat(32),profileLabel:'Lumen’s profile'}},hook:{contentVersion:'0.3.91',voiceHookVersion:'0.3.91',hookAcked:true,callActive:false,sending:false}},
  {name:'manual-mode',saved:{dotSelection:{namespace:'a'.repeat(32),profileLabel:'Lumen’s profile'},autoRefreshDotOnUpdate:false},hook:{contentVersion:'0.3.91',voiceHookVersion:'0.3.90',hookAcked:true,callActive:false,sending:false}},
  {name:'active-call',saved:{dotSelection:{namespace:'a'.repeat(32),profileLabel:'Lumen’s profile'}},hook:{contentVersion:'0.3.91',voiceHookVersion:'0.3.90',hookAcked:true,callActive:true,sending:false}},
  {name:'active-send',saved:{dotSelection:{namespace:'a'.repeat(32),profileLabel:'Lumen’s profile'}},hook:{contentVersion:'0.3.91',voiceHookVersion:'0.3.90',hookAcked:true,callActive:false,sending:true}},
 ]){
  const tabs=[{id:2,url:dot,status:'complete',pinned:true,audible:false}];
  const w=load(tabs,scenario.saved,{},{version:'0.3.91'});
  w.proxy.setting=VPN_ON;
  const updates=[];
  w.chrome.tabs.update=async(id,opts)=>{if('url' in opts)updates.push({id,opts});};
  w.chrome.tabs.sendMessage=async(id,command)=>command.kind==='popup-hook-version'?scenario.hook:undefined;
  w.hooks.installed[0]({reason:'update',previousVersion:'0.3.90'});
  await new Promise(r=>setTimeout(r,30));
  assert.deepEqual(updates,[],scenario.name);
 }
});
it('keeps a working Dot ready when Chrome VPN turns off',async()=>{
 const tabs=[{id:1,url:dot,status:'complete',pinned:true,audible:false}];
 const badges=[],colors=[],titles=[];
 const w=load(tabs,{dotSelection:{namespace:'a'.repeat(32),profileLabel:'Lumen’s profile'}},{},{version:'0.3.92'});
 w.proxy.setting=VPN_ON;
 w.chrome.action.setBadgeText=o=>badges.push(o.text);
 w.chrome.action.setBadgeBackgroundColor=o=>colors.push(o.color);
 w.chrome.action.setTitle=o=>titles.push(o.title);
 w.hooks.message[0]({version:1,kind:'observation',url:dot,documentId:'d1',visibility:'visible',blocked:false,identity:'a'.repeat(32),nativeVoice:true,turns:[]},{id:'ext',frameId:0,url:dot,tab:tabs[0]});
 w.hooks.native[0]({status:'ready'});
 await new Promise(r=>setTimeout(r,20));
 assert.equal(badges.at(-1),'ON');
 assert.equal(colors.at(-1),'#157347');
 w.proxy.setting={levelOfControl:'controlled_by_other_extensions',value:{mode:'direct'}};
 for(const f of w.hooks.proxy)f();
 await new Promise(r=>setTimeout(r,20));
 assert.equal(badges.at(-1),'ON');
 assert.equal(colors.at(-1),'#157347');
 assert.match(titles.at(-1),/ready for Watch calls/);
 w.proxy.setting=VPN_ON;
 for(const f of w.hooks.proxy)f();
 await new Promise(r=>setTimeout(r,20));
 assert.equal(badges.at(-1),'ON');
 assert.equal(colors.at(-1),'#157347');
});
it('keeps proxy diagnostics independent of readiness with callback-only chrome.proxy.settings.get',async()=>{
 const tabs=[{id:1,url:dot,status:'complete',pinned:true,audible:false}];
 const saved={dotSelection:{namespace:'a'.repeat(32),profileLabel:'Lumen’s profile'}};
 const badges=[],colors=[];let onDisc=null;
 const w=load(tabs,saved,{},{version:'0.3.93'});
 w.chrome.action.setBadgeText=o=>badges.push(o.text);
 w.chrome.action.setBadgeBackgroundColor=o=>colors.push(o.color);
 w.chrome.action.setTitle=()=>{};
 const origConnect=w.chrome.runtime.connectNative;
 w.chrome.runtime.connectNative=()=>{const p=origConnect();p.onDisconnect={addListener(fn){onDisc=fn;}};return p;};
 // Callback-only Chrome Proxy API (returns undefined, not a Promise)
 let currentProxy={levelOfControl:'controlled_by_other_extensions',value:{mode:'pac_script',pacScript:{data:'function FindProxyForURL(){return "HTTPS proxy.example:443";}'}}};
 w.chrome.proxy.settings.get=(details,cb)=>{if(typeof cb==='function'){setTimeout(()=>cb(currentProxy),0);return undefined;}return undefined;};
 // Before Lumen reports, native {status:'ready'} MUST NOT flash green ON
 w.hooks.message[0]({version:1,kind:'directory-observation',url:'https://chatgpt.com/',documentId:'00000000-0000-4000-8000-000000000001',observedAt:Date.now(),visibility:'hidden',blocked:false,directory:[]},{id:'ext',frameId:0,url:'https://chatgpt.com/',tab:{id:99}});
 w.hooks.native[0]({status:'ready'});
 await new Promise(r=>setTimeout(r,25));
 assert.equal(badges.includes('ON'),false);
 assert.equal(badges.at(-1),'…');
 assert.equal(colors.at(-1),'#d97706');
 // Bridge disconnected also stays amber …
 w.hooks.native[0]({status:'bridgeDisconnected'});
 await new Promise(r=>setTimeout(r,25));
 assert.equal(badges.at(-1),'…');
 // Now Lumen reports voice-ready and host becomes ready -> green ON
 w.hooks.message[0]({version:1,kind:'observation',url:dot,documentId:'d1',visibility:'visible',blocked:false,identity:'a'.repeat(32),nativeVoice:true,turns:[]},{id:'ext',frameId:0,url:dot,tab:tabs[0]});
 w.hooks.native[0]({status:'ready'});
 await new Promise(r=>setTimeout(r,25));
 assert.equal(badges.at(-1),'ON');
 assert.equal(colors.at(-1),'#157347');
 // DIRECT-only proxy mode remains visible in diagnostics.
 currentProxy={levelOfControl:'controlled_by_other_extensions',value:{mode:'pac_script',pacScript:{data:'function FindProxyForURL(){return "DIRECT";}'}}};
 for(const f of w.hooks.proxy)f();
 await new Promise(r=>setTimeout(r,25));
 assert.equal(badges.at(-1),'ON');
 assert.equal(colors.at(-1),'#157347');
 const st=await new Promise(resolve=>w.hooks.message[0]({kind:'popup-status'},{id:'ext'},resolve));
 assert.equal(st.vpn,'off');
 assert.equal(st.proxySummary,'controlled_by_other_extensions/pac_script:direct');
 // Cleared proxy after vpnSeen still reports vpn off
 currentProxy={levelOfControl:'controllable_by_this_extension',value:{mode:'system'}};
 for(const f of w.hooks.proxy)f();
 await new Promise(r=>setTimeout(r,25));
 assert.equal(badges.at(-1),'ON');
 // Re-enabled PAC script returns to green ON; closing Lumen tab drops green ON immediately to amber …
 currentProxy={levelOfControl:'controlled_by_other_extensions',value:{mode:'pac_script',pacScript:{data:'function FindProxyForURL(){return "HTTPS proxy.example:443";}'}}};
 for(const f of w.hooks.proxy)f();
 await new Promise(r=>setTimeout(r,25));
 assert.equal(badges.at(-1),'ON');
 w.hooks.removed.forEach(fn=>fn(1));
 await new Promise(r=>setTimeout(r,25));
 assert.equal(badges.at(-1),'…');
 // A disconnected native helper takes precedence over a recent Dot report.
 w.hooks.message[0]({version:1,kind:'observation',url:dot,documentId:'d2',visibility:'visible',blocked:false,identity:'a'.repeat(32),nativeVoice:true,turns:[]},{id:'ext',frameId:0,url:dot,tab:tabs[0]});
 await new Promise(r=>setTimeout(r,10));
 onDisc?.();
 await new Promise(r=>setTimeout(r,15));
 assert.equal(badges.at(-1),'OFF');
 assert.equal(colors.at(-1),'#c62828');
});
it('detects PIA direct and pac_script VPN states even when Chrome reports controllable_by_this_extension precedence',async()=>{
 const tabs=[{id:1,url:dot,status:'complete',pinned:true,audible:false}];
 const saved={dotSelection:{namespace:'a'.repeat(32),profileLabel:'Lumen’s profile'}};
 const badges=[],colors=[],updates=[];
 const clock=createFakeClock();
 const w=load(tabs,saved,clock,{version:'0.3.94'});
 w.chrome.action.setBadgeText=o=>badges.push(o.text);
 w.chrome.action.setBadgeBackgroundColor=o=>colors.push(o.color);
 w.chrome.action.setTitle=()=>{};
 w.chrome.tabs.update=async(id,opts)=>{if('url'in opts){updates.push({id,opts});tabs[0].url=opts.url;}};
 // Plain system proxy without any VPN history still stays unknown
 let currentProxy={levelOfControl:'controllable_by_this_extension',value:{mode:'system'}};
 w.chrome.proxy.settings.get=(details,cb)=>{cb?.(currentProxy);};
 w.hooks.message[0]({version:1,kind:'observation',url:dot,documentId:'d1',visibility:'visible',blocked:false,identity:'a'.repeat(32),nativeVoice:true,turns:[]},{id:'ext',frameId:0,url:dot,tab:tabs[0]});
 w.hooks.native[0]({status:'ready'});
 await new Promise(r=>setTimeout(r,20));
 assert.equal(badges.at(-1),'ON');
 const plainSt=await new Promise(resolve=>w.hooks.message[0]({kind:'popup-status'},{id:'ext'},resolve));
 assert.equal(plainSt.vpn,'unknown');
 // Fresh install / higher precedence than PIA with PIA OFF (controllable_by_this_extension + mode:'direct') -> immediately vpn 'off'
 delete saved.vpnSeen;
 currentProxy={levelOfControl:'controllable_by_this_extension',value:{mode:'direct'}};
 for(const f of w.hooks.proxy)f();
 await new Promise(r=>setTimeout(r,20));
 assert.equal(badges.at(-1),'ON');
 assert.equal(colors.at(-1),'#157347');
 const offSt=await new Promise(resolve=>w.hooks.message[0]({kind:'popup-status'},{id:'ext'},resolve));
 assert.equal(offSt.vpn,'off');
 assert.equal(offSt.proxySummary,'controllable_by_this_extension/direct');
 // Changing proxy settings leaves the existing Dot page alone.
 currentProxy={levelOfControl:'controllable_by_this_extension',value:{mode:'pac_script',pacScript:{data:'function FindProxyForURL(){return "HTTPS proxy.example:443";}'}}};
 for(const f of w.hooks.proxy)f();
 await clock.advance(2000);
 assert.deepEqual(updates,[]);
 assert.equal(badges.at(-1),'ON');
 const onSt=await new Promise(resolve=>w.hooks.message[0]({kind:'popup-status'},{id:'ext'},resolve));
 assert.equal(onSt.vpn,'on');
 assert.equal(onSt.proxySummary,'controllable_by_this_extension/pac_script:proxy');
 // Turning PIA off keeps the observed Dot readiness.
 currentProxy={levelOfControl:'controllable_by_this_extension',value:{mode:'direct'}};
 for(const f of w.hooks.proxy)f();
 await new Promise(r=>setTimeout(r,20));
 assert.equal(badges.at(-1),'ON');
 assert.equal(colors.at(-1),'#157347');
});

it('validates image attachments before forwarding send commands to the owning tab', async () => {
 const w = load([{ id: 1, url: dot }]);
 const sent = [];
 w.chrome.tabs.sendMessage = async (id, command, options) => {
  sent.push({ id, command, options });
  return { requestId: command.requestId, threadId: command.threadId, outcome: 'accepted', messageId: 'm1', message: 'Posted' };
 };
 w.hooks.message[0]({ version: 1, kind: 'observation', url: dot, documentId: 'd', identity: 'selected', turns: [] }, { id: 'ext', frameId: 0, url: dot, tab: { id: 1 } });
 const pngBytes = Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0x00, 0x00, 0x00, 0x0d]);
 const validAtt = {
  kind: 'image',
  mimeType: 'image/png',
  filename: 'watch-capture-20261120-210000-abcd12.png',
  byteLength: pngBytes.byteLength,
  sha256: 'a'.repeat(64),
  dataBase64: pngBytes.toString('base64'),
 };
 const badAttachments = [
  { ...validAtt, mimeType: 'image/svg+xml' },
  { ...validAtt, filename: '../../secret.png' },
  { ...validAtt, filename: 'watch-capture-20261120-210000-abcd12.jpg' },
  { ...validAtt, byteLength: 450001 },
  { ...validAtt, sha256: 'not-hex' },
  { ...validAtt, extra: 1 },
 ];
 for (const attachment of badAttachments) {
  w.posted.length = 0;
  w.hooks.native[0]({ kind: 'send', url: dot, documentId: 'd', requestId: 'bad', threadId: 'dot:fixture', text: 'hi', expiresAt: Date.now() + 5000, attachment });
  await settle();
  assert.equal(sent.length, 0);
  assert.equal(w.posted.at(-1)?.kind, 'send-result');
  assert.equal(w.posted.at(-1)?.result?.outcome, 'rejected');
  assert.equal(w.posted.at(-1)?.result?.notSent, true);
 }
 // Also reject combining questionItemId with attachment
 w.posted.length = 0;
 w.hooks.native[0]({ kind: 'send', url: dot, documentId: 'd', requestId: 'qbad', threadId: 'dot:fixture', text: 'hi', questionItemId: 'browser-question:00000000-0000-4000-8000-000000000001', expiresAt: Date.now() + 5000, attachment: validAtt });
 await settle();
 assert.equal(sent.length, 0);
 assert.equal(w.posted.at(-1)?.result?.notSent, true);

 // Valid attachment forwards to frameId 0 of the owning tab
 w.posted.length = 0;
 w.hooks.native[0]({ kind: 'send', url: dot, documentId: 'd', requestId: 'ok-1', threadId: 'dot:fixture', text: 'Screenshot', expiresAt: Date.now() + 5000, attachment: validAtt });
 await settle();
 assert.equal(sent.length, 1);
 assert.equal(sent[0].id, 1);
 assert.equal(sent[0].options?.frameId, 0);
 assert.deepEqual(sent[0].command.attachment, validAtt);
 assert.equal(w.posted.at(-1)?.kind, 'send-result');
 assert.equal(w.posted.at(-1)?.result?.outcome, 'accepted');

 // Staged video chunks are validated and ordered strictly ahead of send
 sent.length = 0;
 w.posted.length = 0;
 const transferId = '00000000-0000-4000-8000-000000000099';
 // Invalid chunk (bad base64) is ignored without calling tabs.sendMessage
 w.hooks.native[0]({ kind: 'send-media-chunk', url: dot, documentId: 'd', transferId, threadId: 'dot:fixture', chunkIndex: 0, chunkCount: 1, byteLength: 12, dataBase64: '!!!', expiresAt: Date.now() + 5000 });
 await settle();
 assert.equal(sent.length, 0);

 // Valid chunk followed by staged video send arrives in exact order
 w.hooks.native[0]({ kind: 'send-media-chunk', url: dot, documentId: 'd', transferId, threadId: 'dot:fixture', chunkIndex: 0, chunkCount: 1, byteLength: pngBytes.byteLength, dataBase64: pngBytes.toString('base64'), expiresAt: Date.now() + 5000 });
 const stagedVideo = {
  kind: 'video',
  stagedTransferId: transferId,
  chunkCount: 1,
  mimeType: 'video/mp4',
  filename: 'watch-capture-20261120-215440-clip01.mp4',
  byteLength: 64,
  sha256: 'b'.repeat(64),
 };
 w.hooks.native[0]({ kind: 'send', url: dot, documentId: 'd', requestId: 'ok-vid', threadId: 'dot:fixture', text: 'Video clip', expiresAt: Date.now() + 5000, attachment: stagedVideo });
 await settle();
 await settle();
 assert.deepEqual(sent.map(s => s.command.kind), ['send-media-chunk', 'send']);
 assert.equal(w.posted.at(-1)?.result?.outcome, 'accepted');
});

it('accepts direct Dot routes through manifest wildcard https://chatgpt.com/dots/* while still rejecting arbitrary /dots/ paths', async () => {
 const directDot = 'https://chatgpt.com/dots/11111111-2222-3333-4444-555555555555~' + 'b'.repeat(32);
 const nonDot = 'https://chatgpt.com/dots/settings';
 const manifest = { content_scripts: [{ js: ['content.js'], matches: ['https://chatgpt.com/dots/home', 'https://chatgpt.com/dots/*'] }] };
 const w = load([{ id: 1, url: directDot }, { id: 2, url: nonDot }], {}, {}, manifest);
 w.hooks.installed[0]();
 await new Promise(r => setTimeout(r, 5));
 assert.equal(w.injected.every(x => x.target.tabId === 1), true);
 assert.equal(w.injected.some(x => x.target.tabId === 1), true);
 w.hooks.message[0]({ version: 1, kind: 'observation', url: directDot, documentId: 'd-wild', identity: 'selected', turns: [] }, { id: 'ext', frameId: 0, url: directDot, tab: { id: 1 } });
 w.hooks.message[0]({ version: 1, kind: 'observation', url: nonDot, documentId: 'd-bad', identity: 'selected', turns: [] }, { id: 'ext', frameId: 0, url: nonDot, tab: { id: 2 } });
 assert.equal(w.posted.length, 1);
 assert.equal(w.posted[0].url, directDot);
});
