import { readFileSync } from 'node:fs';
import { createHash, webcrypto } from 'node:crypto';
import { JSDOM } from 'jsdom';
import { describe, it } from 'node:test';
import assert from 'node:assert/strict';
import vm from 'node:vm';

const worker=readFileSync(new URL('../../browser-receiver/extension/worker.js',import.meta.url),'utf8');
const content=readFileSync(new URL('../../browser-receiver/extension/content.js',import.meta.url),'utf8');
const mainFunction=worker.slice(worker.indexOf('async function rateCloudResponse('),worker.indexOf('\nfunction connect(){'));
const threadId='00000000-0000-4000-8000-000000000001',turnId='00000000-0000-4000-8000-000000000002';
const itemId=`browser:${turnId}`,url=`https://chatgpt.com/local/${threadId}`;
const body=`<main><div data-turn-key="history-content:turn:${turnId}"><div><p>Exact response</p><div class="turn-action-controls"><button aria-label="Rate response" aria-controls="rating-menu">Rate</button></div></div></div><div class="ProseMirror" contenteditable="true" data-codex-composer="true">Keep my desktop draft</div></main>`;
const base={requestId:'rating-1',threadId,turnId,itemId,browserItemId:itemId,rating:'liked',url,documentId:'isolated-document',responseHash:createHash('sha256').update('Exact response').digest('hex')};
const delay=ms=>new Promise(resolve=>setTimeout(resolve,ms));

function fixture({status=204,hold=false,wrongTurn=false,extra=false,xhr=false}={}){
 const dom=new JSDOM(body,{url,runScripts:'outside-only'}),w=dom.window,calls=[];
 Object.defineProperty(w.HTMLElement.prototype,'innerText',{get(){return this.textContent;}});
 Object.defineProperty(w.crypto,'subtle',{value:webcrypto.subtle});w.TextEncoder=TextEncoder;
 let release;
 const originalFetch=async(input,init)=>{calls.push({input,body:JSON.parse(init.body)});if(hold)await new Promise(resolve=>{release=resolve;});return {status};};
 w.fetch=originalFetch;
 if(xhr){w.XMLHttpRequest=class extends w.EventTarget{
  open(method,url){this.url=url;this.method=method;}
  send(body){calls.push({input:this.url,body:JSON.parse(body)});this.status=status;queueMicrotask(()=>this.dispatchEvent(new w.Event('load')));}
 };}
 const originalOpen=w.XMLHttpRequest.prototype.open,originalSend=w.XMLHttpRequest.prototype.send;
 const button=w.document.querySelector('.turn-action-controls button');let choices=0;
 button.addEventListener('click',()=>{
  if(button.getAttribute('aria-label')!=='Rate response'){button.setAttribute('aria-label','Rate response');return;}
  button.setAttribute('aria-expanded','true');
  const menu=w.document.createElement('div');menu.id='rating-menu';menu.setAttribute('role','menu');
  for(const [label,rating]of [['Good response','thumbs_up'],['Bad response','thumbs_down']]){
   const choice=w.document.createElement('div');choice.setAttribute('role','menuitem');choice.textContent=label;
   choice.addEventListener('click',()=>{
    choices++;menu.remove();button.setAttribute('aria-expanded','false');button.setAttribute('aria-label',rating==='thumbs_up'?'Remove good response feedback':'Remove bad response feedback');
    const payload={events:[{event_type:'codex_turn_rating_event',event_params:{thread_id:threadId,turn_id:wrongTurn?'other-turn':turnId,session_id:null,rating,created_at:Math.floor(Date.now()/1000),...(extra?{transcript:'must never upload'}:{})}}]};
    if(xhr){const request=new w.XMLHttpRequest();request.open('POST','/backend-api/wham/analytics-events/events');try{request.send(JSON.stringify(payload));}catch{}}
    else void w.fetch('/backend-api/wham/analytics-events/events',{method:'POST',body:JSON.stringify(payload)}).catch(()=>{});
   });menu.append(choice);
  }w.document.body.append(menu);
 });
 const rate=w.eval(`(${mainFunction})`);
 return {dom,w,calls,button,originalFetch,originalOpen,originalSend,choices:()=>choices,release:()=>release?.(),
  run:changes=>rate({...base,expiresAt:Date.now()+12000,...changes})};
}

describe('real browser feedback action and upstream capture',()=>{
 for(const rating of ['liked','disliked'])it(`${rating} waits for the exact provider ACK and preserves a draft`,async()=>{
  const h=fixture({hold:true});
  try{
   let settled=false;const task=h.run({rating}).then(value=>{settled=true;return value;});
   for(let i=0;i<500&&!h.calls.length;i++)await delay(10);
   assert.equal(h.calls.length,1);assert.equal(h.choices(),1);assert.equal(settled,false,'optimistically selected thumb is not confirmation');
   assert.equal(h.w.document.querySelector('[contenteditable]').textContent,'Keep my desktop draft');
   h.release();const value=await task;
   assert.equal(value.outcome,'accepted');assert.deepEqual(JSON.parse(JSON.stringify(value.upstream)),{kind:'codex-turn-rating',httpStatus:204});
   assert.equal(h.calls[0].body.events[0].event_params.rating,rating==='liked'?'thumbs_up':'thumbs_down');
   assert.equal(h.calls[0].body.events[0].event_params.turn_id,turnId);
   assert.equal(h.w.fetch,h.originalFetch);assert.equal(h.w.XMLHttpRequest.prototype.open,h.originalOpen);
  }finally{h.dom.window.close();}
 });
 for(const status of [401,403,500])it(`provider HTTP ${status} remains a failure`,async()=>{
  const h=fixture({status});try{const value=await h.run();assert.equal(value.outcome,'rejected');assert.equal(value.upstream,undefined);assert.equal(h.calls.length,1);}finally{h.dom.window.close();}
 });
 it('an unrelated successful upload never confirms the selected response',async()=>{
  const h=fixture({wrongTurn:true});try{const value=await h.run({expiresAt:Date.now()+1500});assert.equal(value.outcome,'uncertain');assert.equal(value.upstream,undefined);assert.equal(h.calls.length,1);}finally{h.dom.window.close();}
 });
 it('blocks an unexpected transcript-bearing rating before upload',async()=>{
  const h=fixture({extra:true});try{const value=await h.run();assert.equal(value.outcome,'rejected');assert.match(value.message,/unexpected feedback payload/);assert.equal(h.calls.length,0);}finally{h.dom.window.close();}
 });
 it('requires exact document URL, turn, item and unchanged reply hash before any action',async()=>{
  for(const changes of [{url:url+'?x=1'},{turnId:'other-turn'},{browserItemId:'other-item'},{responseHash:'0'.repeat(64)}]){
   const h=fixture();try{const value=await h.run(changes);assert.equal(value.outcome,'rejected');assert.equal(h.calls.length,0);assert.equal(h.choices(),0);}finally{h.dom.window.close();}
  }
 });
 it('uses HTTP acknowledgement for XHR as well as fetch and restores its hooks',async()=>{
  const h=fixture({xhr:true});try{const value=await h.run();assert.equal(value.outcome,'accepted');assert.equal(h.calls.length,1);assert.equal(h.w.XMLHttpRequest.prototype.open,h.originalOpen);assert.equal(h.w.XMLHttpRequest.prototype.send,h.originalSend);}finally{h.dom.window.close();}
 });
 it('re-rates an existing optimistic thumb with a new acknowledged request',async()=>{
  const h=fixture();h.button.setAttribute('aria-label','Remove bad response feedback');
  try{const value=await h.run();assert.equal(value.outcome,'accepted');assert.equal(h.calls.length,1);assert.equal(h.choices(),1);}finally{h.dom.window.close();}
 });
 it('does not take over an existing menu or duplicate turn roots',async()=>{
  for(const extra of ['<div role="menu"></div>',`<div data-turn-key="history-content:turn:${turnId}"></div>`]){
   const h=fixture();h.w.document.body.insertAdjacentHTML('beforeend',extra);
   try{const value=await h.run();assert.equal(value.outcome,'rejected');assert.equal(h.calls.length,0);}finally{h.dom.window.close();}
  }
 });
});

describe('content projection preserves rated replies and truthful Dot activity',()=>{
 async function observe(body,url,storage={}){
  const dom=new JSDOM(body,{url,runScripts:'outside-only'}),seen=[];
  try{
   Object.defineProperty(dom.window.HTMLElement.prototype,'innerText',{get(){return this.textContent;}});
   dom.window.chrome={storage:{local:{get:async()=>storage}},runtime:{id:'ext',sendMessage:async value=>{seen.push(value);}}};
   dom.window.eval(content);await delay(30);return seen.at(-1);
  }finally{dom.window.close();}
 }
 it('keeps completed history after the rating control becomes selected',async()=>{
  for(const label of ['Rate response','Remove good response feedback','Remove bad response feedback']){
   const value=await observe(body.replace('aria-label="Rate response"',`aria-label="${label}"`),url);
   assert.equal(value.turns[0].reply,'Exact response');assert.equal(value.turns[0].completed,true);
  }
 });
 it('Dot generation recognizes text Stop controls and excludes voice controls',async()=>{
  const ns='a'.repeat(32),storage={dotSelection:{namespace:ns,profileLabel:'Fixture’s profile'}};
  const dot=`<main><button data-orbit-profile-trigger="true" aria-label="Open Fixture’s profile"></button><article class="message-row" data-message-id="${ns}~${ns}~CalpicoMessage~Sentinel_${'b'.repeat(32)}"><div class="message-body">Reply<button data-action="reply">Reply</button></div></article><div class="ProseMirror" contenteditable="true" aria-label="Message"></div>`;
  for(const label of ['Stop generating','Stop response','Stop','Stop voice chat','Hang up']){
   const value=await observe(dot+`<button aria-label="${label}"></button></main>`,'https://chatgpt.com/dots/home',storage);
   assert.equal(value.generationActive,['Stop generating','Stop response','Stop'].includes(label),label);
  }
 });
});

it('background feedback executes only in the bound Chrome document and tolerates fresh observations of that document',async()=>{
 const hooks={message:[],native:[]},posted=[],injected=[],leases=[];
 const ev=list=>({addListener:f=>list.push(f)});
 const chrome={runtime:{id:'ext',onInstalled:ev([]),onStartup:ev([]),onMessage:ev(hooks.message),connectNative:()=>({postMessage:m=>posted.push(m),onDisconnect:ev([]),onMessage:ev(hooks.native)})},
  action:{setBadgeText(){}},storage:{local:{get:async()=>({}),set:async()=>{}}},
  tabs:{onRemoved:ev([]),onUpdated:ev([]),update:async()=>{},sendMessage:async(id,command,options)=>{leases.push({id,command,options});return {leased:true,documentId:base.documentId};}},
  scripting:{executeScript:async value=>{injected.push(value);await delay(5);observe();return [{documentId:'chrome-document',result:{...base,outcome:'accepted',message:'accepted',upstream:{kind:'codex-turn-rating',httpStatus:204}}}];}}};
 vm.runInNewContext(worker,{chrome,JSON,Date,Map,Set,Promise});
 const observe=()=>hooks.message[0]({version:1,kind:'observation',url,documentId:base.documentId,identity:url,turns:[]},{id:'ext',frameId:0,documentId:'chrome-document',url,tab:{id:7}});
 observe();hooks.native[0]({...base,kind:'feedback',expiresAt:Date.now()+1000});await delay(30);
 assert.equal(injected.length,1);assert.deepEqual(Array.from(injected[0].target.documentIds),['chrome-document']);assert.equal(injected[0].world,'MAIN');
 assert.equal(posted.at(-1).kind,'feedback-result');assert.equal(posted.at(-1).result.outcome,'accepted');
 assert.deepEqual(leases.map(value=>value.command.kind),['feedback-lease','feedback-release']);
});
