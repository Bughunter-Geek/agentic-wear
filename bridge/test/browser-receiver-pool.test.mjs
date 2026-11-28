import {readFileSync} from 'node:fs';
import vm from 'node:vm';
import {it} from 'node:test';
import assert from 'node:assert/strict';
import {JSDOM} from 'jsdom';
const source=readFileSync(new URL('../../browser-receiver/extension/worker.js',import.meta.url),'utf8');
const content=readFileSync(new URL('../../browser-receiver/extension/content.js',import.meta.url),'utf8');
const uuid=n=>`00000000-0000-4000-8000-${String(n).padStart(12,'0')}`;
const url=n=>`https://chatgpt.com/local/${uuid(n)}`;
const settle=()=>new Promise(resolve=>setImmediate(resolve));
// A manual clock for a page's content script: advancing it runs the page's due timers in order, with no real wait.
function manualClock(window){
 assert.notEqual(window.Date,Date,'the page must have its own clock');
 let now=Date.now(),seq=0;const timers=new Map();
 const add=(fn,ms,args,every)=>{const id=++seq;timers.set(id,{fn,at:now+Math.max(0,Number(ms)||0),args,every});return id;};
 window.Date.now=()=>now;
 window.setTimeout=(fn,ms,...args)=>add(fn,ms,args,0);
 window.setInterval=(fn,ms,...args)=>add(fn,ms,args,Math.max(1,Number(ms)||0));
 window.clearTimeout=window.clearInterval=id=>{timers.delete(id);};
 return {async advance(ms){
  const end=now+ms;
  for(;;){
   const next=[...timers].filter(([,timer])=>timer.at<=end).sort((a,b)=>a[1].at-b[1].at||a[0]-b[0])[0];
   if(!next)break;
   const [id,timer]=next;now=timer.at;
   if(timer.every)timer.at+=timer.every;else timers.delete(id);
   timer.fn(...timer.args);await settle();
  }
  now=end;await settle();
 }};
}
function fixture(saved={},local={}){
 const hooks={messages:[],native:[],updated:[],removed:[],startup:[]},posted=[],created=[],navigated=[],blocked=new Set();
 const tabs=[{id:1,url:url(1),active:true},{id:2,url:'https://chatgpt.com/dots/home',active:false}];
 const event=list=>({addListener:fn=>list.push(fn)});
 const chrome={runtime:{id:'ext',onInstalled:event([]),onStartup:event(hooks.startup),onMessage:event(hooks.messages),connectNative:()=>({postMessage:m=>posted.push(m),onMessage:event(hooks.native),onDisconnect:event([])})},
  action:{setBadgeText(){}},storage:{local:{get:async()=>local,set:async value=>Object.assign(local,value)},session:{get:async()=>saved,set:async value=>Object.assign(saved,value)}},
  tabs:{onRemoved:event(hooks.removed),onUpdated:event(hooks.updated),query:async()=>tabs,get:async id=>tabs.find(t=>t.id===id),update:async()=>{},
   create:async options=>{created.push(options);const tab={id:100+created.length,...options};tabs.push(tab);return tab;},
   sendMessage:async(id,command)=>{
    if(command.kind!=='navigate-receiver')return {};
    if(blocked.has(id))return {navigated:false};
    const tab=tabs.find(t=>t.id===id);navigated.push({id,from:tab.url,to:command.targetUrl});tab.url=command.targetUrl;
    hooks.updated[0](id,{url:tab.url});return {navigated:true,documentId:command.documentId};
   }},scripting:{executeScript:async()=>{}}};
 vm.runInNewContext(source,{chrome,JSON,Date,Map,Set,Promise,Number,console,setTimeout});
 function observe(tab,target){
  hooks.messages[0]({version:1,kind:'observation',url:tab.url,documentId:uuid(tab.id),observedAt:Date.now(),visibility:tab.active?'visible':'hidden',blocked:false,inputReady:true,turns:[],
   directory:[{threadId:uuid(target),title:'Fixture',working:false}]},{id:'ext',frameId:0,url:tab.url,tab});
 }
 return {tabs,created,navigated,blocked,posted,saved,observe,hooks,
  async open(n,requestId=`request-${n}`){
   observe(tabs[0],n);hooks.native[0]({version:1,kind:'open-cloud-chat',threadId:uuid(n),url:url(n),requestId,expiresAt:Date.now()+5000});
   await settle();await settle();
   const result=posted.findLast(m=>m.kind==='open-result'&&m.result.requestId===requestId)?.result;
   const tab=tabs.find(t=>t.url===url(n));if(tab)observe(tab,n+1);
   return result;
  }};
}
it('opens 100 successive chats in one owned receiver tab, without navigating a personal or Dot tab',async()=>{
 const f=fixture();for(let n=10;n<110;n++)assert.equal((await f.open(n)).opened,true);
 assert.equal(f.created.length,1);assert.equal(f.navigated.length,99);
 assert.equal(f.tabs[0].url,url(1));assert.equal(f.tabs[1].url,'https://chatgpt.com/dots/home');
 assert.equal(f.navigated.every(x=>x.id===101),true);
 assert.equal(f.posted.filter(x=>x.kind==='page-retired').length,99);
 assert.equal(f.saved.receiverTabs.length,1);
});
it('uses a second owned tab for a protected receiver and refuses a third while both are protected',async()=>{
 const f=fixture();await f.open(10);f.blocked.add(101);await f.open(11);f.blocked.add(102);
 assert.equal((await f.open(12)).opened,false);assert.equal(f.created.length,2);assert.equal(f.navigated.length,0);
 f.blocked.delete(101);assert.equal((await f.open(13)).opened,true);assert.equal(f.created.length,2);
});
it('never navigates an owned tab after the user moves it to another site',async()=>{
 const f=fixture();await f.open(10);f.tabs.find(t=>t.id===101).url='https://example.invalid/';
 f.hooks.updated[0](101,{url:'https://example.invalid/'});
 assert.equal((await f.open(11)).opened,true);assert.equal(f.navigated.length,0);assert.equal(f.tabs.find(t=>t.id===101).url,'https://example.invalid/');
});
it('recovers only matching owned receiver tabs after service worker restart',async()=>{
 const f=fixture({receiverTabs:[{tabId:77,url:url(10)}]});f.tabs.push({id:77,url:url(10),active:false});f.observe(f.tabs.at(-1),11);
 assert.equal((await f.open(11)).opened,true);assert.equal(f.created.length,0);assert.equal(f.navigated[0].id,77);
});
it('serialized concurrent selections stay within two tabs while first navigation is still loading',async()=>{
 const f=fixture();const results=await Promise.all([f.open(10),f.open(11),f.open(12)]);
 assert.equal(f.created.length,2);assert.equal(results.filter(r=>r?.opened).length,2);
});
async function navigationFixture({draft='',active=false,voice=false,visible=false,noOp=false,manual=false}={}){
 const dom=new JSDOM(`<aside><div data-app-action-sidebar-thread-row data-app-action-sidebar-thread-id="local:${uuid(11)}"><a data-interactive-row-link="true" href="/local/${uuid(11)}">Target</a></div></aside><main><div class="ProseMirror" contenteditable="true" data-codex-composer="true">${draft}</div>${active?'<button aria-label="Stop">Stop</button>':''}${voice?'<button aria-label="End voice chat">End voice chat</button>':''}</main>`,{url:url(10),runScripts:'outside-only'});
 const seen=[];let handler,clicks=0;
 Object.defineProperty(dom.window.document,'visibilityState',{value:visible?'visible':'hidden'});
 Object.defineProperty(dom.window.HTMLElement.prototype,'innerText',{get(){return this.textContent;}});
 dom.window.chrome={runtime:{id:'ext',sendMessage:async m=>seen.push(m),onMessage:{addListener:fn=>handler=fn}}};
 dom.window.document.querySelector('a').onclick=e=>{e.preventDefault();clicks++;if(!noOp)dom.window.history.pushState({},'',url(11));};
 const clock=manual?manualClock(dom.window):null;
 dom.window.eval(content);await settle();
 return {dom,seen,clock,clicks:()=>clicks,command(extra={}){let result;handler({kind:'navigate-receiver',url:url(10),documentId:seen.at(-1).documentId,targetUrl:url(11),expiresAt:Date.now()+5000,...extra},{id:'ext'},value=>result=value);return result;}};
}
it('routes a verified idle hidden receiver through the exact sidebar link',async()=>{
 const f=await navigationFixture();try{assert.equal(f.command().navigated,true);assert.equal(f.clicks(),1);assert.equal(f.dom.window.location.href,url(11));}finally{f.dom.window.close();}
});
it('protects drafts, active work, calls, visible tabs, mismatched documents and expired navigation',async()=>{
 for(const scenario of [{draft:'Keep this'},{active:true},{voice:true},{visible:true},{extra:{documentId:'other'}},{extra:{expiresAt:0}},{extra:{targetUrl:'https://example.invalid/'}}]){
  const f=await navigationFixture(scenario);try{assert.equal(f.command(scenario.extra).navigated,false);assert.equal(f.clicks(),0);assert.equal(f.dom.window.location.href,url(10));}finally{f.dom.window.close();}
 }
});

it('browser startup registers its restored local chat in the same bounded receiver pool',async()=>{
 const f=fixture({}, {receiverLastLocalUrl:url(10)});f.hooks.startup[0]();await settle();await settle();
 assert.equal(f.created.length,1);assert.equal(f.saved.receiverTabs[0].tabId,101);f.observe(f.tabs.at(-1),11);
 assert.equal((await f.open(11)).opened,true);assert.equal(f.created.length,1);assert.equal(f.navigated.length,1);
});

it('restores input readiness when a router link refuses navigation',async()=>{
 const f=await navigationFixture({noOp:true,manual:true});try{assert.equal(f.command().navigated,true);
 await f.clock.advance(1700);assert.equal(f.dom.window.location.href,url(10));
 assert.equal(f.seen.at(-1).inputReady,true);assert.equal(f.command().navigated,true);
 }finally{f.dom.window.close();}
});

async function resyncFixture({draft='',active=false,voice=false,dot=false,justLoaded=false,visible=false,manual=false}={}){
 const {VirtualConsole}=await import('jsdom');
 const dom=new JSDOM(`<main><div class="ProseMirror" contenteditable="true" data-codex-composer="true">${draft}</div>${active?'<button aria-label="Stop">Stop</button>':''}${voice?'<button aria-label="End voice chat">End voice chat</button>':''}</main>`,
  {url:dot?'https://chatgpt.com/dots/home':url(10),runScripts:'outside-only',virtualConsole:new VirtualConsole()});
 const seen=[];let handler;
 Object.defineProperty(dom.window.document,'visibilityState',{value:visible?'visible':'hidden'});
 Object.defineProperty(dom.window.HTMLElement.prototype,'innerText',{get(){return this.textContent;}});
 Object.defineProperty(dom.window,'performance',{value:{now:()=>justLoaded?14000:60000}});
 dom.window.chrome={runtime:{id:'ext',sendMessage:async m=>seen.push(m),onMessage:{addListener:fn=>handler=fn}}};
 const clock=manual?manualClock(dom.window):null;
 dom.window.eval(content);await settle();
 return {dom,seen,clock,command(extra={}){let result;handler({kind:'observe',url:dom.window.location.href,documentId:seen.at(-1)?.documentId,latest:true,resyncSettings:true,expiresAt:Date.now()+5000,...extra},{id:'ext'},value=>result=value);return result;}};
}
it('reloads an idle chat page, hidden or visible, when its settings changed on the server',async()=>{
 for(const visible of [false,true]){
  const f=await resyncFixture({visible});try{assert.equal(f.command().resyncing,true);
   // The page is leaving: it must not accept a second reload or other work meanwhile.
   assert.notEqual(f.command().resyncing,true);
  }finally{f.dom.window.close();}
 }
});
it('never reloads over a draft, a running response, a call, a fresh page, a mismatched document or without the explicit flag',async()=>{
 for(const scenario of [{draft:'Keep this'},{active:true},{voice:true},{justLoaded:true},{extra:{documentId:'other'}},{extra:{expiresAt:0}},{extra:{resyncSettings:undefined}},{extra:{latest:false}}]){
  const f=await resyncFixture(scenario);try{assert.notEqual(f.command(scenario.extra)?.resyncing,true,JSON.stringify(scenario));}finally{f.dom.window.close();}
 }
});
it('never reloads in the middle of a click or key press, but does once the person is only looking',async()=>{
 const f=await resyncFixture({visible:true,manual:true});try{
  f.dom.window.document.dispatchEvent(new f.dom.window.MouseEvent('pointerdown',{bubbles:true}));
  assert.notEqual(f.command().resyncing,true);
  await f.clock.advance(1700);
  assert.equal(f.command().resyncing,true);
 }finally{f.dom.window.close();}
});
it('the worker passes a settings resync only to a local chat page inside a short lease',()=>{
 const event=()=>({addListener(){}});
 const chrome={runtime:{id:'ext',onInstalled:event(),onStartup:event(),onMessage:event(),connectNative:()=>({postMessage(){},onMessage:event(),onDisconnect:event()})},
  action:{setBadgeText(){}},storage:{local:{get:async()=>({}),set:async()=>{}},session:{get:async()=>({}),set:async()=>{}}},
  tabs:{onRemoved:event(),onUpdated:event(),query:async()=>[],get:async()=>undefined,update:async()=>{},create:async()=>({}),sendMessage:async()=>({})},scripting:{executeScript:async()=>{}}};
 const context={chrome,JSON,Date,Map,Set,Promise,Number,console,setTimeout};
 vm.runInNewContext(source,context);
 const owner={tabId:1,documentId:uuid(1)},lease=()=>Date.now()+5000;
 const command=message=>context.observationCommand(message,owner);
 assert.equal(command({url:url(10),latest:true,resyncSettings:true,expiresAt:lease()}).resyncSettings,true);
 assert.equal(command({url:url(10),latest:true,expiresAt:lease()}).resyncSettings,undefined);
 assert.equal(command({url:url(10),latest:true,resyncSettings:'yes',expiresAt:lease()}).resyncSettings,undefined);
 assert.equal(command({url:url(10),resyncSettings:true,expiresAt:lease()}).resyncSettings,undefined);
 assert.equal(command({url:url(10),latest:true,resyncSettings:true,expiresAt:Date.now()-1}).resyncSettings,undefined);
 assert.equal(command({url:url(10),latest:true,resyncSettings:true,expiresAt:Date.now()+60000}).resyncSettings,undefined);
 assert.equal(command({url:'https://chatgpt.com/dots/home',latest:true,resyncSettings:true,expiresAt:lease()}).resyncSettings,undefined);
});
