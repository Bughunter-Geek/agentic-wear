import {readFileSync} from 'node:fs';
import {JSDOM} from 'jsdom';
import {it} from 'node:test';
import assert from 'node:assert/strict';
const script=readFileSync(new URL('../../browser-receiver/extension/content.js',import.meta.url),'utf8');
const url='https://chatgpt.com/local/00000000-0000-4000-8000-000000000001';
const turn='00000000-0000-4000-8000-000000000002';
const settle=()=>new Promise(resolve=>setImmediate(resolve));
async function fixture(){
 const dom=new JSDOM(`<main><div id="history" style="overflow-y:auto"><div data-turn-key="history-content:turn:${turn}"><div data-user-message-bubble="true">Old prompt</div></div></div><div data-codex-composer-root><div class="ProseMirror" contenteditable="true" data-codex-composer="true"></div><button aria-label="Send">Send</button></div></main>`,{url,runScripts:'outside-only'});
 const w=dom.window,d=w.document,seen=[];let listener,top=10,height=900,now=Date.now(),visibility='hidden',moves=0,clicks=0;
 Object.defineProperty(w.HTMLElement.prototype,'innerText',{get(){return this.textContent;}});
 Object.defineProperty(d,'visibilityState',{get:()=>visibility});w.Date.now=()=>now;w.setInterval=()=>1;
 w.chrome={runtime:{id:'test',sendMessage:async m=>seen.push(m),onMessage:{addListener:f=>listener=f}}};
 const history=d.querySelector('#history');
 Object.defineProperties(history,{clientHeight:{get:()=>200},scrollHeight:{get:()=>height},scrollTop:{get:()=>top,set:value=>{top=Math.min(value,height-200);moves++;}}});
 d.addEventListener('click',()=>clicks++);
 w.eval(script);await settle();
 const send=(change={},sender='test')=>listener({kind:'observe',url,documentId:seen.at(-1).documentId,latest:true,expiresAt:now+5000,...change},{id:sender},()=>{});
 return {dom,w,d,history,seen,send,top:()=>top,moves:()=>moves,clicks:()=>clicks,
  moveAway:()=>{top=10;},grow:()=>{height+=300;},advance:ms=>{now+=ms;},visible:value=>{visibility=value;},tick:async()=>{history.setAttribute('aria-busy',String(now));await settle();}};
}
it('Watch selection follows hidden virtualized history and publishes its new content without clicks or edits',async()=>{
 const h=await fixture();try{
  assert.equal(h.moves(),0,'ordinary observation must not move the browser');
  h.history.addEventListener('scroll',()=>{});
  h.send();assert.equal(h.top(),700);assert.equal(h.moves(),1);
  h.history.querySelector('[data-user-message-bubble]').textContent='Newest prompt';h.grow();await settle();
  assert.ok(h.top()>=0&&h.top()<=1000);assert.equal(h.seen.at(-1).turns[0].prompts[0].text,'Newest prompt');
  assert.equal(h.d.querySelector('[data-codex-composer=true]').textContent,'');
  assert.equal(h.d.querySelector('[aria-label="End voice chat"]'),null);assert.equal(h.clicks(),0);
 }finally{h.dom.window.close();}
});
it('foreground pages, recent interaction, wrong document, foreign sender and expired commands never move history',async()=>{
 for(const mode of ['visible','interaction','document','sender','expired','unbounded','ordinary','draft','voice']){
  const h=await fixture();try{
   if(mode==='draft')h.d.querySelector('[data-codex-composer=true]').textContent='Keep this draft';
   if(mode==='voice')h.d.querySelector('main').insertAdjacentHTML('beforeend','<button aria-label="End voice chat">End voice chat</button>');
   if(mode==='visible')h.visible('visible');if(mode==='interaction')h.d.dispatchEvent(new h.w.Event('wheel'));
   const change=mode==='document'?{documentId:'wrong'}:mode==='expired'?{expiresAt:0}:mode==='unbounded'?{expiresAt:Date.now()+60000}:mode==='ordinary'?{latest:false}:{};
   h.send(change,mode==='sender'?'other':'test');assert.equal(h.moves(),0,mode);
  }finally{h.dom.window.close();}
 }
});
it('following stops on expiry, foregrounding or user interaction, even if the tab becomes hidden again',async()=>{
 for(const mode of ['expiry','visibility','interaction']){
  const h=await fixture();try{
   h.send();h.moveAway();
   if(mode==='expiry')h.advance(15000);
   if(mode==='visibility'){h.visible('visible');h.d.dispatchEvent(new h.w.Event('visibilitychange'));await settle();h.visible('hidden');}
   if(mode==='interaction')h.d.dispatchEvent(new h.w.Event('pointerdown'));
   await h.tick();assert.equal(h.top(),mode==='expiry'?700:10,mode);assert.equal(h.moves(),mode==='expiry'?2:1,mode);
  }finally{h.dom.window.close();}
 }
});
it('following tolerates initially empty history, does not touch nested scrollable code, and is bounded',async()=>{
 const h=await fixture();try{
  const row=h.history.firstElementChild;row.remove();h.send();assert.equal(h.moves(),0);
  h.history.append(row);await settle();assert.equal(h.moves(),1);
  row.innerHTML+='<pre style="overflow-y:auto">Code</pre>';let codeMoves=0;
  Object.defineProperty(row.querySelector('pre'),'scrollTop',{set:()=>codeMoves++});
  for(let i=0;i<22;i++){h.grow();h.advance(700);await h.tick();}
  const finished=h.moves();assert.ok(finished>1&&finished<=14);
  for(let i=0;i<5;i++){h.advance(700);await h.tick();}
  assert.equal(h.moves(),finished);assert.equal(codeMoves,0);
 }finally{h.dom.window.close();}
});
