import {MessageChannel} from 'node:worker_threads';
import {readFileSync} from 'node:fs';
import {JSDOM} from 'jsdom';
import {it} from 'node:test';
import assert from 'node:assert/strict';
const script=readFileSync(new URL('../../browser-receiver/extension/content.js',import.meta.url),'utf8');
const url='https://chatgpt.com/local/00000000-0000-4000-8000-000000000001';
const turn='00000000-0000-4000-8000-000000000002';
const card=`<div data-codex-composer-request-navigation="true"><span><svg><use href="#chat-bubble-questionmark-light-16"/></svg>Question</span><span class="whitespace-pre-wrap select-text">Which direction?</span><div role="radiogroup"><button role="radio" aria-checked="false" aria-label="Left">Left</button><button role="radio" aria-checked="false" aria-label="Right">Right</button></div><div data-request-input-other-row="true"><div contenteditable="true" role="textbox" class="ProseMirror"></div><button>Send</button></div></div>`;
async function harness(html=card){
 const dom=new JSDOM(`<main><div data-turn-key="history-content:turn:${turn}"></div><div data-codex-composer-root>${html}<div contenteditable="true" class="ProseMirror" data-codex-composer="true">Desktop draft</div></div></main>`,{url,runScripts:'outside-only'}),seen=[];let listener,clicks=0;
 Object.defineProperty(dom.window.HTMLElement.prototype,'innerText',{get(){return this.textContent;}});
 dom.window.MessageChannel=MessageChannel;dom.window.setInterval=()=>1;
 dom.window.chrome={runtime:{id:'test',sendMessage:async m=>seen.push(m),onMessage:{addListener:f=>listener=f}}};
 dom.window.document.execCommand=(_a,_b,text)=>{const e=dom.window.document.querySelector('[role=textbox]');e.textContent=text;return true;};
 const root=()=>dom.window.document.querySelector('[data-codex-composer-request-navigation]');
 const b=root()?.querySelector('[data-request-input-other-row] button');
 if(b)b.onclick=()=>{clicks++;const answer=dom.window.document.querySelector('[role=textbox]').textContent;root().remove();const p=dom.window.document.createElement('div');p.dataset.contentSearchUnitKey='answer';p.innerHTML='<div data-user-message-bubble="true"></div>';p.firstChild.textContent='Which direction?'+answer;dom.window.document.querySelector('[data-turn-key]').append(p);};
 dom.window.eval(script);await new Promise(r=>setImmediate(r));
 return {dom,seen,root,clicks:()=>clicks,send:(changes={})=>new Promise(resolve=>listener({kind:'send',url,documentId:seen.at(-1).documentId,requestId:'r',threadId:url.split('/').at(-1),questionItemId:seen.at(-1).question?.id,text:'Right',expiresAt:Date.now()+1000,...changes},{id:'test'},resolve))};
}
it('extracts the live ordinary question without clicking, stable until replaced',async()=>{const h=await harness();try{
 const q=h.seen.at(-1).question;assert.match(q.id,/^browser-question:/);assert.deepEqual([...q.options],['Left','Right']);assert.equal(q.title,'Which direction?');assert.equal(h.clicks(),0);
 h.root().querySelector('[role=radio]').setAttribute('aria-checked','false');await new Promise(r=>setImmediate(r));assert.equal(h.seen.at(-1).question.id,q.id);
 h.root().outerHTML=card;await new Promise(r=>setImmediate(r));assert.notEqual(h.seen.at(-1).question.id,q.id);
 assert.equal((await h.send({questionItemId:q.id})).outcome,'rejected');assert.equal(h.clicks(),0);
}finally{h.dom.window.close();}});
it('answers the exact question once, leaving the ordinary composer alone',async()=>{const h=await harness();try{const q=h.seen.at(-1).question.id;assert.equal((await h.send()).outcome,'accepted');assert.equal(h.clicks(),1);assert.equal(h.dom.window.document.querySelector('[data-codex-composer=true]').textContent,'Desktop draft');assert.equal((await h.send({questionItemId:q})).outcome,'accepted');assert.equal(h.clicks(),1);}finally{h.dom.window.close();}});
it('rejects permission, transcript, hidden, ambiguous and oversized cards',async()=>{for(const html of [card.replace('>Question<','>Permission<'),`<div data-turn-key="example">${card}</div>`,`<div hidden>${card}</div>`,card+card,card.replace('Which direction?','x'.repeat(1001))]){const h=await harness(html);try{assert.equal(h.seen.at(-1).question,undefined);assert.equal(h.clicks(),0);}finally{h.dom.window.close();}}});
it('preserves desktop answer edits and rejects wrong document or expiry',async()=>{for(const kind of ['draft','selected','document','expiry']){const h=await harness();try{let change={};if(kind==='draft')h.dom.window.document.querySelector('[role=textbox]').textContent='Keep this';if(kind==='selected')h.root().querySelector('[role=radio]').setAttribute('aria-checked','true');if(kind==='document')change.documentId='other';if(kind==='expiry')change.expiresAt=Date.now()-1;assert.equal((await h.send(change)).outcome,'rejected');assert.equal(h.clicks(),0);}finally{h.dom.window.close();}}});
it('card disappearance without a new matching message is uncertain, never an acknowledgement',async()=>{const h=await harness();try{h.root().querySelector('[data-request-input-other-row] button').onclick=()=>h.root().remove();assert.equal((await h.send()).outcome,'uncertain');}finally{h.dom.window.close();}});
it('unchanged pending card cannot be sent a second time after an uncertain click',async()=>{const h=await harness();try{let clicks=0;h.root().querySelector('[data-request-input-other-row] button').onclick=()=>clicks++;assert.equal((await h.send()).outcome,'uncertain');assert.equal((await h.send()).outcome,'uncertain');assert.equal((await h.send({checkOnly:true})).outcome,'uncertain');assert.equal(clicks,1);}finally{h.dom.window.close();}});
it('question recovery confirms its original rendered answer without repeating submission',async()=>{const h=await harness();try{
 const questionItemId=h.seen.at(-1).question.id;
 const first=await h.send({questionItemId});assert.equal(first.outcome,'accepted');assert.equal(h.clicks(),1);
 const second=await h.send({checkOnly:true,questionItemId});assert.equal(second.outcome,'accepted');
 assert.equal(second.messageId,first.messageId);assert.equal(second.nativeTurnId,first.nativeTurnId);
 assert.equal(h.clicks(),1);assert.equal(h.dom.window.document.querySelector('[data-codex-composer=true]').textContent,'Desktop draft');
}finally{h.dom.window.close();}});
it('shows a pending question before history loads and keeps its identity as virtualized turns change',async()=>{
 const h=await harness();try{
  h.root().remove();h.dom.window.document.querySelector('[data-turn-key]').remove();
  h.dom.window.document.querySelector('main').insertAdjacentHTML('beforeend',card.replace('<span class="whitespace-pre-wrap select-text">Which direction?</span>','<div class="whitespace-pre-wrap select-text">Which direction?</div>'));
  await new Promise(r=>setImmediate(r));
  const question=h.seen.at(-1).question;assert.equal(question.title,'Which direction?');assert.equal(question.turnId,question.id);
  h.dom.window.document.querySelector('main').insertAdjacentHTML('afterbegin',`<div data-turn-key="history-content:turn:${turn}"></div>`);
  await new Promise(r=>setImmediate(r));assert.equal(h.seen.at(-1).question.id,question.id);
  h.dom.window.document.querySelector('[data-turn-key]').remove();await new Promise(r=>setImmediate(r));assert.equal(h.seen.at(-1).question.id,question.id);
  assert.equal(h.clicks(),0);
 }finally{h.dom.window.close();}
});
it('next question part has its own token and old reviewed answers cannot submit it',async()=>{
 const h=await harness();try{
  const first=h.seen.at(-1).question.id;h.root().querySelector('.select-text').textContent='Second question?';
  await new Promise(r=>setImmediate(r));assert.notEqual(h.seen.at(-1).question.id,first);
  assert.equal((await h.send({questionItemId:first})).outcome,'rejected');assert.equal(h.clicks(),0);
 }finally{h.dom.window.close();}
});
it('completed answers retain raw receipt text and get a distinct quoted question in Watch display',async()=>{
 const h=await harness();try{
  const d=h.dom.window.document,row=d.querySelector('[data-turn-key]');
  row.innerHTML='<div data-user-message-bubble="true"><div class="flex flex-col gap-3"><div class="flex flex-col gap-1"><span class="text-size-chat whitespace-pre-wrap text-text/60">Did the Watch catch up?</span><span class="text-size-chat whitespace-pre-wrap text-text/30">→</span><span>Yes—the Watch catches up</span></div></div></div>';
  await new Promise(r=>setImmediate(r));
  const p=h.seen.at(-1).turns[0].prompts[0];
  assert.equal(p.text,'Did the Watch catch up?→Yes—the Watch catches up');
  assert.equal(p.displayText,'> Did the Watch catch up?\n\n**Your answer**\nYes—the Watch catches up');
  row.querySelector('[data-user-message-bubble]').append('Unrelated extra text');await new Promise(r=>setImmediate(r));
  assert.equal(h.seen.at(-1).turns[0].prompts[0].displayText,undefined,'unknown extra content must be preserved');
 }finally{h.dom.window.close();}
});
