import {readFileSync} from 'node:fs';
import {JSDOM} from 'jsdom';
import {it} from 'node:test';
import assert from 'node:assert/strict';
const script=readFileSync(new URL('../../browser-receiver/extension/content.js',import.meta.url),'utf8');
const url='https://chatgpt.com/local/00000000-0000-4000-8000-000000000001';
const settle=()=>new Promise(r=>setImmediate(r));
async function fixture(){
 const dom=new JSDOM('<main><div data-turn-key="history-content:turn:00000000-0000-4000-8000-000000000003"><div class="group"><p>Reply 😀 漢字</p><div class="turn-action-controls"><button aria-label="Rate response">Rate</button></div></div></div><div class="ProseMirror" contenteditable="true" data-codex-composer="true"></div><button aria-label="Send">Send</button></main>',{url,runScripts:'outside-only'});
 const w=dom.window,seen=[],queries=[];let now=Date.now(),pulse,listener,role=false,reads=0,blobs=0;
 Object.defineProperty(w.HTMLElement.prototype,'innerText',{get(){reads++;return this.textContent;}});
 w.Date.now=()=>now;w.setInterval=f=>{pulse=f;return 1;};
 const Blob=w.Blob;w.Blob=class extends Blob{constructor(...args){super(...args);blobs++;}};
 w.chrome={runtime:{id:'ext',getManifest:()=>({version:'0.3.72'}),sendMessage:m=>{
  if(m.kind==='receiver-role')queries.push(m);else seen.push(m);
  return Promise.resolve({kind:'receiver-role',url,documentId:m.documentId,passive:role});
 },onMessage:{addListener:f=>listener=f,removeListener(){}}}};
 w.eval(script);await settle();
 return {w,dom,seen,queries,counts:()=>({reads,blobs}),role:v=>role=v,advance:async ms=>{now+=ms;pulse();await settle();},command:c=>new Promise(resolve=>listener(c,{id:'ext'},resolve)),close:()=>dom.window.close()};
}
it('reuses unchanged projections for heartbeats without rescanning or constructing Blobs',async()=>{
 const h=await fixture();try{
  const c=h.counts(),first=h.seen[0];
  for(let i=0;i<20;i++)await h.advance(1000);
  assert.equal(h.counts().reads,c.reads);assert.equal(h.counts().blobs,0);
  assert.ok(h.seen.length>=7);assert.ok(h.seen.at(-1).observedAt>first.observedAt);
  assert.equal(h.seen.at(-1).turns,first.turns);
  await h.advance(10000);assert.ok(h.counts().reads>c.reads,'bounded fallback sweep');
 }finally{h.close();}
});
it('mutations and input invalidate cached history and draft readiness immediately',async()=>{
 const h=await fixture();try{
  h.w.document.querySelector('p').textContent='New Watch reply';await settle();
  assert.equal(h.seen.at(-1).turns[0].reply,'New Watch reply');
  h.w.document.querySelector('.ProseMirror').textContent='Desktop draft';await settle();assert.equal(h.seen.at(-1).inputReady,false);
  h.w.document.querySelector('.ProseMirror').textContent='';await settle();assert.equal(h.seen.at(-1).inputReady,true);
  h.w.document.querySelector('.ProseMirror').setAttribute('aria-disabled','true');await settle();assert.equal(h.seen.at(-1).inputReady,false);
 }finally{h.close();}
});
it('an explicit observation bypasses the unchanged projection',async()=>{
 const h=await fixture();try{const before=h.counts().reads;await h.command({kind:'observe',url,documentId:h.seen[0].documentId});assert.ok(h.counts().reads>before);}finally{h.close();}
});
it('duplicate standby skips extraction on mutations and resumes promptly when ownership is free',async()=>{
 const h=await fixture();try{
  h.role(true);await h.advance(3000);const c=h.counts(),count=h.seen.length;
  h.w.document.querySelector('p').textContent='Arrived while standby';await settle();
  for(let i=0;i<8;i++)await h.advance(1000);
  assert.equal(h.counts().reads,c.reads);assert.equal(h.seen.length,count);assert.ok(h.queries.length>0);
  h.role(false);await h.advance(3000);await settle();
  assert.equal(h.seen.at(-1).turns[0].reply,'Arrived while standby');assert.ok(h.seen.length>count);
 }finally{h.close();}
});
it('explicit Watch observe bypasses standby and retirement cancels future work',async()=>{
 const h=await fixture();try{
  h.role(true);await h.advance(3000);const count=h.seen.length;
  await h.command({kind:'observe',url,documentId:h.seen[0].documentId});assert.ok(h.seen.length>count);
  h.w.__agenticWearCloudReceiver.stop();const n=h.seen.length;await h.advance(60000);assert.equal(h.seen.length,n);
 }finally{h.close();}
});
it('UTF-8 sizing matches Blob byte semantics including surrogate edge cases',()=>{
 const source=script.slice(script.indexOf('  function utf8Size('),script.indexOf('  function boundedTurns('));
 const size=new Function(source+';return utf8Size;')();
 for(const s of ['','abc','é漢字','😀','\ud800','\udc00','a\ud800😀\udc00',JSON.stringify({s:'😀漢字'})])assert.equal(size(s),Buffer.byteLength(s));
 for(let n=0;n<500;n++){const s=String.fromCharCode(n*131%65536,n*797%65536,n*1901%65536);assert.equal(size(s),Buffer.byteLength(s));}
});

it('lost standby acknowledgements expire instead of permanently suppressing Watch observations',async()=>{
 const h=await fixture();try{
  h.role(true);await h.advance(3000);const before=h.seen.length;
  h.w.chrome.runtime.sendMessage=m=>{if(m.kind==='observation')h.seen.push(m);return new Promise(()=>{});};
  await h.advance(3000);assert.equal(h.seen.length,before);
  h.w.document.querySelector('p').textContent='Fresh after lost worker ACK';await settle();
  await h.advance(8000);assert.equal(h.seen.at(-1).turns[0].reply,'Fresh after lost worker ACK');
 }finally{h.close();}
});
it('unscoped bridge heartbeats reuse cached data while document-bound Watch reads stay fresh',async()=>{
 const h=await fixture();try{
  const reads=h.counts().reads,n=h.seen.length;
  await h.command({kind:'observe'});assert.equal(h.counts().reads,reads);assert.equal(h.seen.length,n+1);
  await h.command({kind:'observe',url,documentId:h.seen[0].documentId});assert.ok(h.counts().reads>reads);
 }finally{h.close();}
});
