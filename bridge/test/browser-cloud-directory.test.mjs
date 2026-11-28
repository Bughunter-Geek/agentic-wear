import {readFileSync} from 'node:fs';
import {JSDOM} from 'jsdom';
import {it} from 'node:test';
import assert from 'node:assert/strict';
import vm from 'node:vm';
const content=readFileSync(new URL('../../browser-receiver/extension/content.js',import.meta.url),'utf8');
const worker=readFileSync(new URL('../../browser-receiver/extension/worker.js',import.meta.url),'utf8');
const homeContent=readFileSync(new URL('../../browser-receiver/extension/directory.js',import.meta.url),'utf8');
const sourceId='00000000-0000-4000-8000-000000000001', target='00000000-0000-4000-8000-000000000002';
const sourceUrl=`https://chatgpt.com/local/${sourceId}`, targetUrl=`https://chatgpt.com/local/${target}`;
const row=(id=target,status='<div role="status" aria-label="Working"></div>',extra='')=>`<div data-app-action-sidebar-thread-row data-app-action-sidebar-thread-id="local:${id}" data-app-action-sidebar-thread-title="Fixture task" ${extra}><a data-interactive-row-link="true" href="/local/${id}" aria-label="Fixture task">Fixture task</a>${status}</div>`;
async function observe(body,url=sourceUrl){
 const dom=new JSDOM(body,{url,runScripts:'outside-only'}),seen=[];
 try{Object.defineProperty(dom.window.HTMLElement.prototype,'innerText',{get(){return this.textContent;}});dom.window.chrome={runtime:{id:'ext',sendMessage:async value=>seen.push(value)}};dom.window.setInterval=()=>1;dom.window.eval(content);await new Promise(r=>setImmediate(r));return JSON.parse(JSON.stringify(seen.at(-1)));}finally{dom.window.close();}
}
it('discovers exact sidebar IDs, titles and live Working state without reading or opening history',async()=>{
 const result=await observe(`<aside>${row()}</aside><main></main>`);
 assert.deepEqual(result.directory,[{threadId:target,title:'Fixture task',working:true}]);assert.deepEqual(result.turns,[]);assert.equal(result.generationActive,false);
});
it('does not infer work from a call, user text, unknown labels or hidden Working controls',async()=>{
 const result=await observe(`<aside>${row(target,'<span>Voice call active</span><div role="status" aria-label="Working" hidden></div>')}</aside><main>${row(sourceId)}</main>`);
 assert.deepEqual(result.directory,[{threadId:target,title:'Fixture task',working:false}]);
 assert.deepEqual((await observe(row(target,'', 'hidden'))).directory,[]);
 assert.deepEqual((await observe(row().replace(`local:${target}`,'local:wrong'))).directory,[]);
});
it('caps and deduplicates directory entries, rejects wrong routes, and excludes Dot discovery',async()=>{
 const rows=Array.from({length:70},(_,i)=>row(`00000000-0000-4000-8000-${String(i+10).padStart(12,'0')}`,''));
 assert.equal((await observe(rows.join(''))).directory.length,64);
 assert.equal((await observe(row()+row())).directory.length,1);
 assert.deepEqual((await observe(row().replace('/local/','/c/'))).directory,[]);
 assert.equal((await observe(row(),'https://chatgpt.com/dots/home')).directory,undefined);
});
function fixture(pageUrl=sourceUrl){
 const incoming=[],native=[],posted=[],created=[],sent=[],updates=[],removed=[],tabs=[{id:1,url:pageUrl},{id:2,url:'https://chatgpt.com/dots/home'}];
 const event=list=>({addListener:fn=>list.push(fn)});
 const chrome={runtime:{id:'ext',onInstalled:event([]),onStartup:event([]),onMessage:event(incoming),connectNative:()=>({postMessage:value=>posted.push(value),onDisconnect:event([]),onMessage:event(native)})},action:{setBadgeText(){}},
 tabs:{onRemoved:event(removed),onUpdated:event([]),get:async id=>tabs.find(tab=>tab.id===id),query:async()=>tabs,create:async options=>{created.push(options);const tab={id:100+created.length,...options};tabs.push(tab);return tab;},update:async(...args)=>updates.push(args),sendMessage:async(...args)=>sent.push(args)},scripting:{executeScript:async()=>{}}};
 vm.runInNewContext(worker,{chrome,JSON,Date,Map,Set,Promise,console});
 const observe=(extra={})=>incoming[0]({version:1,kind:['https://chatgpt.com/','https://chatgpt.com/dots/home'].includes(pageUrl)?'directory-observation':'observation',url:pageUrl,documentId:sourceId,observedAt:Date.now(),blocked:false,visibility:'visible',...(['https://chatgpt.com/','https://chatgpt.com/dots/home'].includes(pageUrl)?{}:{turns:[]}),directory:[{threadId:target,title:'Fixture',working:true}],...extra},{id:'ext',frameId:0,url:pageUrl,tab:{id:1}});
 observe();
 return {created,posted,sent,updates,tabs,observe,removed,open:extra=>native[0]({version:1,kind:'open-cloud-chat',url:targetUrl,threadId:target,requestId:'select-1',expiresAt:Date.now()+5000,...extra})};
}
const settle=()=>new Promise(r=>setImmediate(r));
it('explicit selection opens one background tab, coalesces concurrent requests, and never touches call or send controls',async()=>{
 const f=fixture();assert.equal(f.created.length,0);f.open();f.open({requestId:'select-2'});await settle();await settle();
 assert.deepEqual(f.created.map(x=>JSON.parse(JSON.stringify(x))),[{url:targetUrl,active:false}]);
 assert.equal(f.sent.length,0);assert.equal(f.updates.filter(([,v])=>v.muted!==undefined).length,0);
 assert.equal(f.posted.filter(x=>x.kind==='open-result'&&x.result.opened).length,2);
 f.open();await settle();assert.equal(f.created.length,1);
});
async function observeHome(body,url='https://chatgpt.com/'){
 const dom=new JSDOM(body,{url,runScripts:'outside-only'}),seen=[],handlers=[];
 try{
  dom.window.chrome={runtime:{id:'ext',getManifest:()=>({version:'0.3.26'}),sendMessage:async value=>seen.push(value),onMessage:{addListener:fn=>handlers.push(fn),removeListener(){}}}};
  dom.window.AgenticWearVoiceController={create(){throw Error('Homepage must never create voice');}};
  dom.window.setInterval=()=>1;dom.window.eval(homeContent);await settle();
  for(const kind of ['send','native-voice','native-voice-check'])for(const fn of handlers)fn({kind,text:'never send'},{id:'ext'},()=>{throw Error('Homepage must not handle chat commands');});
  return JSON.parse(JSON.stringify(seen));
 }finally{dom.window.close();}
}
it('homepage reports sidebar metadata only and has no send, content, model or voice capability',async()=>{
 const seen=await observeHome(`<aside>${row()}</aside><main><div contenteditable="true">PRIVATE DRAFT</div>${row(sourceId)}</main>`);
 assert.equal(seen.length,1);const frame=seen[0];
 assert.equal(frame.kind,'directory-observation');assert.deepEqual(frame.directory,[{threadId:target,title:'Fixture task',working:true}]);
 assert.deepEqual(Object.keys(frame).sort(),['blocked','directory','documentId','kind','observedAt','url','version','visibility']);
 assert.equal(JSON.stringify(frame).includes('PRIVATE DRAFT'),false);
 assert.deepEqual(await observeHome(row(),'https://chatgpt.com/?other=1'),[]);
 assert.deepEqual((await observeHome(`<button>Log in</button>${row()}`))[0].directory,[]);
});
it('homepage discovery uses the same row boundary, hiding, deduplication and size limits',async()=>{
 const rows=Array.from({length:70},(_,i)=>row(`00000000-0000-4000-8000-${String(i+10).padStart(12,'0')}`,''));
 assert.equal((await observeHome(rows.join('')))[0].directory.length,64);
 assert.equal((await observeHome(row()+row()))[0].directory.length,1);
 for(const bad of [row(target,'','hidden'),row().replace(`local:${target}`,'local:wrong'),row().replace('/local/','/c/')])
  assert.deepEqual((await observeHome(bad))[0].directory,[]);
 assert.equal((await observeHome(row(target,'<span>Voice call active</span>')))[0].directory[0].working,false);
});
it('homepage-owned discovery opens a selected chat in the background but rejects content/voice frames',async()=>{
 const f=fixture('https://chatgpt.com/');assert.equal(f.posted[0].kind,'directory-observation');
 for(const extra of [{turns:[]},{inputReady:true},{nativeVoice:true},{kind:'observation'},{observedAt:Date.now()-60001}])f.observe(extra);
 assert.equal(f.posted.length,1);
 f.open();await settle();await settle();assert.deepEqual(f.created.map(x=>JSON.parse(JSON.stringify(x))),[{url:targetUrl,active:false}]);
 assert.equal(f.sent.length,0);assert.equal(f.updates.some(([,v])=>v.muted!==undefined),false);
 const retired=fixture('https://chatgpt.com/');retired.tabs[0].url='https://example.invalid';retired.open();await settle();assert.equal(retired.created.length,0);
});
it('existing or restoring chat tabs are reused without navigation, focus changes or duplicate tabs',async()=>{
 for(const key of ['url','pendingUrl']){const f=fixture();f.tabs.push({id:3,[key]:targetUrl});f.open();await settle();assert.equal(f.created.length,0);assert.equal(f.posted.at(-1).result.opened,true);}
});
it('expired, unrelated, unknown and retired-source selections cannot open a tab',async()=>{
 for(const scenario of ['expired','unrelated','unknown','removed','retired','navigated']){
  const f=fixture();let command={};
  if(scenario==='expired')command.expiresAt=Date.now()-1;
  if(scenario==='unrelated')command.url='https://example.invalid';
  if(scenario==='unknown')command={threadId:sourceId,url:sourceUrl};
  if(scenario==='removed')f.removed[0](1);
  if(scenario==='retired')f.observe({documentId:'00000000-0000-4000-8000-000000000099',directory:[]});
  if(scenario==='navigated')f.tabs[0].url='https://example.invalid';
  f.open(command);await settle();assert.equal(f.created.length,0,scenario);assert.equal(f.posted.at(-1).result.opened,false,scenario);
 }
});

it('Dot sidebar metadata discovers and opens a cloud chat independently of the voice page',async()=>{
 const url='https://chatgpt.com/dots/home';
 const frames=await observeHome(`<aside>${row()}</aside><main><div contenteditable="true">PRIVATE DOT DRAFT</div></main>`,url);
 assert.equal(frames[0].url,url);assert.equal(frames[0].kind,'directory-observation');assert.equal(frames[0].directory[0].threadId,target);
 assert.equal(JSON.stringify(frames).includes('PRIVATE DOT DRAFT'),false);
 const f=fixture(url);f.open();await settle();await settle();
 assert.equal(f.created.length,1);assert.equal(f.created[0].active,false);assert.equal(f.created[0].url,targetUrl);
 assert.equal(f.tabs[0].url,url);assert.equal(f.sent.length,0);assert.equal(f.updates.some(([,v])=>v.muted!==undefined),false);
 for(const bad of [url+'?x=1',url+'/extra'])assert.deepEqual(await observeHome(row(),bad),[]);
});
