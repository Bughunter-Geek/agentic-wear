import {readFileSync} from 'node:fs';
import {MessageChannel} from 'node:worker_threads';
import {JSDOM} from 'jsdom';
import {describe,it} from 'node:test';
import assert from 'node:assert/strict';
const script=readFileSync(new URL('../../browser-receiver/extension/content.js',import.meta.url),'utf8');
const url='https://chatgpt.com/local/00000000-0000-4000-8000-000000000001';
const dotUrl='https://chatgpt.com/dots/home',ns='11111111111111111111111111111111';
const MODELS=['GPT-6.1 Sol','GPT-6 Astra','GPT-6 Sol','Daybreak Blue'],LABELS=['Minimal','Low','Medium','High','Max'];
const tick=ms=>new Promise(r=>setTimeout(r,ms));
// A fake Radix-like model menu built from the structure observed on the real page.
function harness({nativeVocabulary=false,splitView=false,closeDelay=0,onOpen=()=>{},missingStatus=false,labels=LABELS,animationLabels=labels,catalogReady=true,timersStalled=false,expireOnFirstStep=false,postMissing=false,openButtonLabel=false,noPopupAttribute=false,outsideMain=false,realButton=false,longButton=false,hidden=false,focused=true,interact=false,freezeClock=false,dot=false,stuck=false,buttonStuck=false,model='GPT-6.1 Sol',effort=2}={}){
 const LABELS=labels;
 const state={model,effort,opens:0,clicks:0,sliderKeys:[]};
 const composerHtml=dot?'<div class="ProseMirror" contenteditable="true" aria-label="Message"></div>':'<div class="ProseMirror" contenteditable="true" data-codex-composer="true"></div>';
 const dotRow=(id,role,text)=>`<article class="message-row ${role==='user'?'self':''}" data-message-id="${ns}~${ns}~CalpicoMessage~Sentinel_${id}"><div class="message-body">${text}<div class="message-inline-actions"><button data-action="reply">Reply</button></div></div></article>`;
 const pre=dot?`<button data-orbit-profile-trigger="true" aria-label="Open Lumen’s profile"></button>${dotRow('a'.repeat(32),'assistant','hello')}`:'';
 const dom=new JSDOM(`<main>${pre}${composerHtml}<button aria-label="Send">Send</button><button aria-haspopup="menu" id="mb"></button></main>`,{url:dot?dotUrl:url,runScripts:'outside-only'});
 const w=dom.window,d=w.document,seen=[];let listener;
 w.MessageChannel=MessageChannel;
 if(timersStalled){w.setTimeout=()=>1;w.clearTimeout=()=>{};w.setInterval=()=>1;w.clearInterval=()=>{};}
 Object.defineProperty(w.HTMLElement.prototype,'innerText',{get(){return this.textContent;}});
 if(hidden)Object.defineProperty(d,'visibilityState',{get:()=>'hidden'});
 d.hasFocus=()=>focused;
 let skew=0;const realNow=w.Date.now.bind(w.Date),frozen=freezeClock?realNow():null;w.Date.now=()=>(frozen??realNow())+skew;
 w.chrome={storage:{local:{get:async()=>({dotSelection:{namespace:'1'.repeat(32),profileLabel:'Lumen’s profile'}})}},runtime:{id:'ext',sendMessage:x=>{seen.push(JSON.parse(JSON.stringify(x)));return Promise.resolve();},onMessage:{addListener:x=>{listener=x;},removeListener(){}}}};
 d.execCommand=(_n,_u,t)=>{d.querySelector('.ProseMirror').textContent=t;return true;};
 const button=d.getElementById('mb');
 if(noPopupAttribute)button.removeAttribute('aria-haspopup');
 if(outsideMain){d.body.append(button);const permission=d.createElement('button');permission.setAttribute('aria-haspopup','menu');permission.textContent='Ask for approval';d.querySelector('main').append(permission);}
 const buttonLabel=()=>nativeVocabulary&&state.effort===1?'Medium':LABELS[state.effort];
 const paint=()=>{
  if(realButton){const H='style="opacity:0"';button.innerHTML=`<span><span><span><span><span><span ${H}><span ${H}>Select effort</span></span><span><span><span><span><span>${state.model}</span></span></span></span></span><span><span class="sr-only">${buttonLabel()}</span><span><span><span>${(catalogReady?['None',...animationLabels,'Persistent']:[]).map(l=>`<span ${H}>${l}</span>`).join('')}</span></span></span></span></span></span></span></span><svg ${H}><use></use></svg>`;return;}
  if(longButton){button.textContent=`${state.model} ${'Very long label '.repeat(8)}`;return;}
  button.textContent=buttonStuck?`${MODELS[0]} ${LABELS[2]}`:`${state.model} ${buttonLabel()}`;};paint();
 const menu=()=>d.querySelector('[role=menu]');
 const close=()=>{menu()?.remove();if(openButtonLabel)paint();};
 const open=()=>{
  if(menu())return;state.opens++;
  if(openButtonLabel)button.textContent='Select effort';
  const m=d.createElement('div');m.setAttribute('role','menu');m.dataset.state='open';
  const radios=MODELS.map(n=>`<div role="menuitemradio" aria-checked="${n===state.model}" ${n===state.model?'data-model-selected="true"':''}>${n}</div>`).join('');
  m.innerHTML=`<div role="menuitem" aria-label="Select model" data-model-picker-view-toggle="true">${state.model}${LABELS[state.effort]}</div>
   <div role="menuitemcheckbox" aria-label="Enable fast mode" aria-checked="false"></div><div role="menuitem" aria-label="Reset to default"></div>
   <span role="status">${state.model} ${state.effort===1?'Standard':LABELS[state.effort]}, ${state.effort+1} of 5.</span>
   <div role="menuitem" data-reasoning-slider="true"><span role="slider" tabindex="0" aria-valuemin="0" aria-valuemax="4" aria-valuenow="${state.effort}"></span></div>
   <div role="menuitemradio" aria-checked="false">Default (Recommended)</div>${radios}`;
  if(missingStatus)m.querySelector('[role=status]').remove();
  d.body.append(m);onOpen(w,d,state);
  for(const r of m.querySelectorAll('[role=menuitemradio]'))r.addEventListener('click',()=>{const n=r.textContent;if(MODELS.includes(n)){state.model=n;paint();close();}});
  if(splitView){
   const radios=[...m.querySelectorAll('[role=menuitemradio]')];radios.forEach(r=>r.remove());
   m.querySelector('[data-model-picker-view-toggle=true]').onclick=()=>{
    m.querySelector('[data-reasoning-slider=true]').remove();m.querySelector('[role=status]')?.remove();m.append(...radios);
   };
  }
  const slider=m.querySelector('[role=slider]');
  m.querySelector('[data-reasoning-slider=true]').addEventListener('keydown',e=>{
   state.sliderKeys.push(e.key);if(expireOnFirstStep)skew+=10000;if(stuck)return;
   if(e.key==='ArrowRight')state.effort=Math.min(4,state.effort+1);else if(e.key==='ArrowLeft')state.effort=Math.max(0,state.effort-1);else if(e.key==='Home')state.effort=0;
   slider.setAttribute('aria-valuenow',String(state.effort));m.querySelector('[role=status]').textContent=`${state.model} ${nativeVocabulary&&state.effort===1?'Standard':LABELS[state.effort]}, ${state.effort+1} of 5.`;paint();
  });
 };
 button.addEventListener('pointerdown',open);
 d.addEventListener('keydown',e=>{if(e.key==='Escape'){if(closeDelay)setTimeout(close,closeDelay);else close();}});
 d.querySelector('[aria-label=Send]').onclick=()=>{
  state.clicks++;if(postMissing)return;const editor=d.querySelector('.ProseMirror'),text=editor.textContent;editor.textContent='';
  const main=d.querySelector('main');
  if(dot){main.insertAdjacentHTML('beforeend',dotRow('b'.repeat(32),'user',text));}
  else{const t=d.createElement('div');t.dataset.turnKey=`history-content:turn:01a1188b-a850-755b-91ec-71790000000${state.clicks}`;const b=d.createElement('div');b.dataset.userMessageBubble='true';b.textContent=text;t.append(b);main.prepend(t);}
 };
 w.eval(script);
 if(interact)d.dispatchEvent(new w.KeyboardEvent('keydown',{key:'a',bubbles:true}));
 const observeChoices=async indices=>{
  const original=state.effort;
  for(const index of [...indices,original]){if(index<0||index>=LABELS.length)continue;state.effort=index;paint();open();await tick(15);close();await tick(15);}
 };
 const requestFor=changes=>{const observed=seen.at(-1),picker=observed.picker;
  return {capability:{revision:picker.revision,scope:{threadId:url.split('/').at(-1),host:'chatgpt.com',provider:null,sourceId:observed.documentId,model:picker.model}},
   ...(changes.model?{model:changes.model}:{}),...(changes.effortIndex!==undefined?{effort:picker.efforts.find(e=>e.index===changes.effortIndex)??{value:'unknown',label:'Unknown',index:changes.effortIndex}}:{})};
 };
 return {observeChoices,requestFor,hydrateCatalog:()=>{catalogReady=true;paint();},skewTime:ms=>{skew+=ms;},w,d,state,seen,last:()=>seen.at(-1),menuOpen:()=>Boolean(menu()),editorText:()=>d.querySelector('.ProseMirror').textContent,
  refresh:async changes=>{await tick(30);listener({kind:'observe',url,documentId:seen.at(-1).documentId,latest:true,refreshPicker:true,expiresAt:w.Date.now()+5000,...changes},{id:'ext'},()=>{});},
  pulse:()=>listener({kind:'observe',url,documentId:seen.at(-1).documentId},{id:'ext'},()=>{}),
  send:async changes=>{if(!dot&&!changes.selection&&!changes.legacy&&(changes.model!==undefined||changes.effortIndex!==undefined)){await observeChoices(changes.effortIndex===undefined?[]:[changes.effortIndex]);changes={...changes,selection:requestFor(changes)};}delete changes.legacy;await tick(30);return new Promise(resolve=>listener({kind:'send',requestId:'req',threadId:dot?'dot:fixture':url.split('/').at(-1),url:dot?dotUrl:url,documentId:seen.at(-1).documentId,text:'Hello',expiresAt:Date.now()+6000,...changes},{id:'ext'},resolve));},
  stop:()=>w.close()};
}
it('does not retry mismatched idle picker reads without an explicit refresh',async()=>{
 const h=harness({hidden:true,freezeClock:true,model:'GPT-6.1 Terra',onOpen:(_w,d,state)=>{
  d.querySelector('[role=menu] [role=status]').textContent='GPT-6.1 Terra preview Medium, 3 of 5.';
  if(state.opens>=10)d.querySelector('.ProseMirror').textContent='fixture runaway guard';
 }});
 try{
  let clones=0;const clone=h.w.Node.prototype.cloneNode;
  h.w.Node.prototype.cloneNode=function(...args){clones++;return clone.apply(this,args);};
  await tick(150);assert.equal(h.state.opens,1);
  for(let i=0;i<30;i++)h.pulse();await tick(50);assert.equal(h.state.opens,1);
  h.skewTime(45001);h.pulse();await tick(100);assert.equal(h.state.opens,1);
  await h.refresh();await tick(100);assert.equal(h.state.opens,2);
  assert.equal(clones,0);assert.equal(h.state.clicks,0);assert.equal(h.editorText(),'');
 }finally{h.stop();}
});
describe('cloud model and reasoning selection',()=>{
 it('retains an explicit refresh until a recent desktop interaction becomes quiet',async()=>{
  const h=harness({interact:true,freezeClock:true});try{
   const started=h.w.Date.now();await h.refresh({pickerExpiresAt:started+13000});await tick(30);assert.equal(h.state.opens,0);
   h.skewTime(10050);h.pulse();await tick(150);
   assert.equal(h.state.opens,1);assert.ok(h.last().picker.modelsObservedAt>=started);
   assert.equal(h.state.clicks,0);assert.equal(h.editorText(),'');
  }finally{h.stop();}
 });
 it('rechecks the picker when an explicit refresh overlaps an idle picker read',async()=>{
  const h=harness({hidden:true,closeDelay:250,freezeClock:true});try{
   await tick(40);assert.equal(h.state.opens,1);assert.equal(h.menuOpen(),true);
   const started=h.w.Date.now();await h.refresh({pickerExpiresAt:started+13000});
   await tick(800);assert.equal(h.state.opens,2);assert.equal(h.menuOpen(),false);
   assert.ok(h.last().picker.modelsObservedAt>=started);assert.equal(h.state.clicks,0);assert.equal(h.editorText(),'');
  }finally{h.stop();}
 });
 it('rejects invalid extended picker leases',async()=>{
  for(const offset of [-1,14001]){
   const h=harness({interact:true,freezeClock:true});try{
    const started=h.w.Date.now();await h.refresh({pickerExpiresAt:started+offset});
    h.skewTime(10050);h.pulse();await tick(100);assert.equal(h.state.opens,0);assert.equal(h.state.clicks,0);
   }finally{h.stop();}
  }
 });
 it('cancels an extended picker lease for new user activity, a draft, a call, or expiry',async()=>{
  for(const reason of ['interaction','draft','call','expiry']){
   const h=harness({interact:true,freezeClock:true});try{
    const started=h.w.Date.now();await h.refresh({pickerExpiresAt:started+13000});
    if(reason==='interaction')h.d.dispatchEvent(new h.w.KeyboardEvent('keydown',{key:'a',bubbles:true}));
    if(reason==='draft')h.d.querySelector('.ProseMirror').textContent='Keep desktop draft';
    if(reason==='call'){const b=h.d.createElement('button');b.setAttribute('aria-label','Hang up');h.d.body.append(b);}
    h.skewTime(reason==='expiry'?13100:10050);h.pulse();await tick(100);
    assert.equal(h.state.opens,0,reason);assert.equal(h.state.clicks,0);
    assert.equal(h.editorText(),reason==='draft'?'Keep desktop draft':'');
   }finally{h.stop();}
  }
 });
 it('completes a pending explicit picker refresh when the existing quiet period ends',async()=>{
  const h=harness({interact:true,freezeClock:true});try{
   h.skewTime(9500);const started=h.w.Date.now();await h.refresh({});await tick(30);assert.equal(h.state.opens,0);
   h.skewTime(600);h.pulse();await tick(120);
   assert.equal(h.state.opens,1);assert.equal(h.menuOpen(),false);assert.ok(h.last().picker.modelsObservedAt>=started);
   assert.equal(h.state.model,MODELS[0]);assert.equal(h.state.effort,2);assert.equal(h.state.clicks,0);assert.equal(h.editorText(),'');
  }finally{h.stop();}
 });
 it('does not resume a pending refresh after new user activity or the request expires',async()=>{
  for(const reason of ['interaction','expiry']){
   const h=harness({interact:true,freezeClock:true});try{
    h.skewTime(9500);await h.refresh({});assert.equal(h.state.opens,0);
    if(reason==='interaction'){h.d.dispatchEvent(new h.w.KeyboardEvent('keydown',{key:'a',bubbles:true}));h.skewTime(10001);}
    else h.skewTime(6000);
    h.pulse();await tick(100);assert.equal(h.state.opens,0,reason);assert.equal(h.state.clicks,0);
   }finally{h.stop();}
  }
 });
 it('does not act on a pending refresh when a draft or call appears before quiet time',async()=>{
  for(const reason of ['draft','call']){
   const h=harness({interact:true,freezeClock:true});try{
    h.skewTime(9500);await h.refresh({});
    if(reason==='draft')h.d.querySelector('.ProseMirror').textContent='Keep desktop draft';
    else{const b=h.d.createElement('button');b.setAttribute('aria-label','Hang up');h.d.body.append(b);}
    h.skewTime(600);h.pulse();await tick(100);
    assert.equal(h.state.opens,0,reason);assert.equal(h.state.clicks,0);
    assert.equal(h.editorText(),reason==='draft'?'Keep desktop draft':'');
   }finally{h.stop();}
  }
 });
 it('does not publish evidence when the explicit refresh expires while opening the menu',async()=>{
  const h=harness({onOpen:w=>{const now=w.Date.now();w.Date.now=()=>now+6000;}});try{
   await h.refresh({});await tick(120);
   assert.equal(h.state.opens,1);assert.equal(h.menuOpen(),false);assert.equal(h.state.clicks,0);
   assert.ok(!h.last().picker||h.last().picker.modelsObservedAt===0);assert.equal(h.editorText(),'');
  }finally{h.stop();}
 });
 it('Watch picker refresh reads the current menu without changing settings or sending',async()=>{
  const h=harness();try{
   const started=Date.now();await h.refresh({});await tick(180);
   assert.equal(h.state.opens,1);assert.equal(h.menuOpen(),false);
   assert.equal(h.state.model,MODELS[0]);assert.equal(h.state.effort,2);
   assert.deepEqual(h.state.sliderKeys,[]);assert.equal(h.state.clicks,0);assert.equal(h.editorText(),'');
   assert.ok(h.last().picker.modelsObservedAt>=started);assert.ok(h.last().models.includes('GPT-6 Astra'));
  }finally{h.stop();}
 });
 it('refreshes expired evidence with the same exact current semantic choice, then sends once',async()=>{
  const h=harness({timersStalled:true,realButton:true});try{
   await h.refresh({});await tick(80);
   const before=h.last().picker,original=h.requestFor({model:MODELS[0],effortIndex:2});
   h.skewTime(61000);const started=h.w.Date.now();await h.refresh({});await tick(80);
   const after=h.last().picker;
   assert.equal(h.state.opens,2);assert.equal(h.menuOpen(),false);
   assert.ok(after.modelsObservedAt>=started);assert.ok(after.effortsObservedAt>=started);
   assert.deepEqual(after.efforts,before.efforts);assert.equal(after.revision,before.revision);
   const selection=h.requestFor({model:MODELS[0],effortIndex:2});assert.deepEqual(selection,original);
   assert.equal(h.state.model,MODELS[0]);assert.equal(h.state.effort,2);
   assert.equal(h.state.clicks,0);assert.equal(h.editorText(),'');assert.deepEqual(h.state.sliderKeys,[]);
   const result=await h.send({selection,expiresAt:h.w.Date.now()+6000});
   assert.equal(result.outcome,'accepted',result.message);assert.equal(h.state.clicks,1);
   assert.equal(result.verifiedSelection.effortLabel,'Medium');assert.equal(result.verifiedSelection.model,MODELS[0]);
  }finally{h.stop();}
 });
 it('publishes refreshed capabilities only after the refresh menu closes',async()=>{
  const h=harness({closeDelay:80});try{
   await h.refresh({});await tick(25);assert.equal(h.menuOpen(),true);
   assert.ok(h.seen.every(o=>!o.picker||o.picker.modelsObservedAt===0));assert.equal(h.last().inputReady,false);
   await tick(140);assert.equal(h.menuOpen(),false);
   assert.ok(h.last().picker.modelsObservedAt>0);assert.ok(h.last().picker.effortsObservedAt>0);
   assert.equal(h.last().inputReady,true);assert.equal(h.state.clicks,0);
  }finally{h.stop();}
 });
 it('refreshes reasoning and model evidence when they occupy separate menu views',async()=>{
  const h=harness({splitView:true,openButtonLabel:true});try{
   await h.refresh({});await tick(80);h.skewTime(61000);const started=h.w.Date.now();await h.refresh({});await tick(80);
   const picker=h.last().picker;
   assert.ok(picker.modelsObservedAt>=started);assert.ok(picker.effortsObservedAt>=started);
   assert.deepEqual(picker.efforts,[{value:'medium',label:'Medium',index:2}]);assert.deepEqual(h.last().models,MODELS);
   assert.equal(h.menuOpen(),false);assert.equal(h.state.model,MODELS[0]);assert.equal(h.state.effort,2);
   assert.deepEqual(h.state.sliderKeys,[]);assert.equal(h.state.clicks,0);assert.equal(h.editorText(),'');
  }finally{h.stop();}
 });
 it('does not claim fresh reasoning when the refresh has no actual position label',async()=>{
  const h=harness({missingStatus:true});try{
   await h.refresh({});await tick(80);h.skewTime(61000);await h.refresh({});await tick(80);
   assert.ok(h.last().picker.modelsObservedAt>0);assert.equal(h.last().picker.effortsObservedAt,0);
   assert.deepEqual(h.last().picker.efforts,[]);assert.equal(h.state.effort,2);assert.equal(h.state.clicks,0);
   const result=await h.send({selection:h.requestFor({effortIndex:2}),expiresAt:h.w.Date.now()+6000});
   assert.equal(result.outcome,'rejected');assert.equal(h.editorText(),'');
  }finally{h.stop();}
 });
 it('defers explicit and idle refresh for a draft, voice call, or active generation',async()=>{
  for(const protection of ['draft','call','generation']){
   const h=harness({hidden:true,interact:true});try{
    if(protection==='draft')h.d.querySelector('.ProseMirror').textContent='Desktop draft';
    else{const b=h.d.createElement('button');b.setAttribute('aria-label',protection==='call'?'Hang up':'Stop');h.d.body.append(b);}
    h.skewTime(61000);await h.refresh({});await tick(100);
    assert.equal(h.state.opens,0,protection);assert.equal(h.state.clicks,0);
    assert.equal(h.editorText(),protection==='draft'?'Desktop draft':'');
   }finally{h.stop();}
  }
 });
 it('leaves the menu with the user when foreground focus changes during refresh',async()=>{
  const h=harness({onOpen:(_w,d)=>{d.hasFocus=()=>false;}});try{
   await h.refresh({});await tick(100);
   assert.equal(h.state.opens,1);assert.equal(h.menuOpen(),true);
   assert.deepEqual(h.state.sliderKeys,[]);assert.equal(h.state.model,MODELS[0]);assert.equal(h.state.effort,2);
   assert.equal(h.state.clicks,0);assert.equal(h.editorText(),'');
  }finally{h.stop();}
 });
 it('Watch picker refresh cannot act on an expired command or a different document',async()=>{
  const h=harness();try{
   await h.refresh({expiresAt:0});await h.refresh({documentId:'different-document'});await tick(100);
   assert.equal(h.state.opens,0);assert.equal(h.state.clicks,0);
  }finally{h.stop();}
 });
 it('rejects legacy index-only requests before typing or changing settings',async()=>{
  const h=harness();try{const r=await h.send({effortIndex:4,legacy:true});
   assert.equal(r.outcome,'rejected');assert.equal(r.notSent,true);assert.equal(h.state.clicks,0);assert.equal(h.state.opens,0);assert.equal(h.editorText(),'');
  }finally{h.stop();}
 });
 it('keeps a removed model out of the fresh catalog and rejects the old request',async()=>{
  const h=harness();try{await h.observeChoices([]);const selection=h.requestFor({model:'GPT-6 Astra'});
   h.d.getElementById('mb').dispatchEvent(new h.w.MouseEvent('pointerdown',{bubbles:true}));
   [...h.d.querySelectorAll('[role=menuitemradio]')].find(r=>r.textContent==='GPT-6 Astra').remove();await tick(30);
   assert.equal(h.last().models.includes('GPT-6 Astra'),false);
   h.d.dispatchEvent(new h.w.KeyboardEvent('keydown',{key:'Escape',bubbles:true}));await tick(30);
   const r=await h.send({selection});assert.equal(r.outcome,'rejected');assert.equal(r.notSent,true);assert.equal(h.state.clicks,0);
   assert.equal(selection.model,'GPT-6 Astra');assert.equal(h.editorText(),'');
  }finally{h.stop();}
 });
 it('rejects stale, reordered-revision and other-document requests',async()=>{
  const h=harness();try{await h.observeChoices([4]);const selection=h.requestFor({effortIndex:4});
   for(const mutate of [r=>r.capability.revision+='-old',r=>r.capability.scope.sourceId='00000000-0000-4000-8000-000000000002',r=>r.effort.index=3]){
    const request=structuredClone(selection);mutate(request);const result=await h.send({requestId:crypto.randomUUID(),selection:request});assert.equal(result.outcome,'rejected');assert.equal(h.state.clicks,0);
   }
   h.skewTime(61000);const stale=await h.send({requestId:'stale-request',selection,expiresAt:Date.now()+120000});assert.equal(stale.outcome,'rejected');assert.equal(h.editorText(),'');
  }finally{h.stop();}
 });
 it('switches an advertised model without borrowing another models effort choices',async()=>{
  const h=harness();try{const result=await h.send({model:'GPT-6 Astra'});
   assert.equal(result.outcome,'accepted',result.message);assert.equal(result.verifiedSelection.model,'GPT-6 Astra');assert.equal(result.verifiedSelection.backendAcknowledged,null);
  }finally{h.stop();}
 });
 it('applies Light instead of Ultra even when all background timers are stalled',async()=>{
  const h=harness({labels:['Light','Medium','High','Max','Ultra'],timersStalled:true,realButton:true,effort:4});try{
   const r=await Promise.race([h.send({model:'GPT-6.1 Sol',effortIndex:0}),tick(1500).then(()=>{throw new Error('Page timer stalled settings');})]);
   assert.equal(r.outcome,'accepted',r.message);assert.equal(h.state.effort,0);assert.equal(h.state.clicks,1);
   assert.equal(r.verifiedSelection.effortLabel,'Light');
  }finally{h.stop();}
 });
 it('never keeps stepping or types after the command deadline expires',async()=>{
  const h=harness({expireOnFirstStep:true,effort:4});try{
   const r=await h.send({effortIndex:0});
   assert.equal(r.outcome,'rejected');assert.deepEqual(h.state.sliderKeys.filter(k=>k.startsWith('Arrow')),['ArrowLeft']);assert.equal(h.state.effort,3);assert.equal(h.state.clicks,0);assert.equal(h.editorText(),'');
  }finally{h.stop();}
 });

 it('retains verified UI settings when Send is clicked but delivery cannot be confirmed',async()=>{
  const h=harness({postMissing:true});try{
   await tick(120);
   const r=await h.send({model:'GPT-6.1 Sol',expiresAt:Date.now()+600});
   assert.equal(r.outcome,'uncertain');assert.equal(h.state.clicks,1);
   assert.equal(r.verifiedSelection.model,'GPT-6.1 Sol');
   assert.equal(r.verifiedSelection.effortLabel,'Medium');
  }finally{h.stop();}
 });

 it('reads the current model and effort from the composer button without opening the menu',async()=>{
  const h=harness();try{await tick(120);
   assert.equal(h.last().model,'GPT-6.1 Sol');assert.equal(h.last().effort.label,'Medium');
   assert.equal(h.state.opens,0);
  }finally{h.stop();}
 });
 it('learns models, effort range and index once while hidden, changing nothing',async()=>{
  const h=harness({hidden:true});try{await tick(900);
   assert.equal(h.state.opens,1);assert.equal(h.menuOpen(),false);
   assert.equal(h.state.model,'GPT-6.1 Sol');assert.equal(h.state.effort,2);assert.deepEqual(h.state.sliderKeys,[]);
   const o=h.last();
   assert.deepEqual(o.models,MODELS);assert.equal('efforts' in o,false);assert.equal(o.effort.max,4);assert.equal(o.effort.index,2);assert.equal(o.effort.label,'Medium');
   assert.equal(o.inputReady,true);
   await tick(1300);assert.equal(h.state.opens,1);
  }finally{h.stop();}
 });
 it('never opens the menu to learn while the page is visible and focused',async()=>{
  const h=harness();try{await tick(1200);assert.equal(h.state.opens,0);}finally{h.stop();}
 });
 it('learns from a visible page that is not focused (background window), read-only',async()=>{
  const h=harness({focused:false});try{await tick(900);
   assert.equal(h.state.opens,1);assert.equal(h.menuOpen(),false);assert.deepEqual(h.state.sliderKeys,[]);assert.equal(h.state.effort,2);
   assert.deepEqual(h.last().models,MODELS);
  }finally{h.stop();}
 });
 it('waits while the user interacted in the last 10 seconds',async()=>{
  const h=harness({focused:false,interact:true});try{await tick(1300);assert.equal(h.state.opens,0);
   h.skewTime(11000);await tick(1300);assert.equal(h.state.opens,1);
  }finally{h.stop();}
 });
 it('does not learn while the user already has the menu open',async()=>{
  const h=harness({focused:false});try{h.d.getElementById('mb').dispatchEvent(new h.w.MouseEvent('pointerdown',{bubbles:true}));
   await tick(1300);assert.equal(h.state.opens,1);assert.equal(h.menuOpen(),true);
  }finally{h.stop();}
 });
 it('stays passive over 48 hours of idle observations and refreshes only on request',async()=>{
  const h=harness({hidden:true,freezeClock:true});try{
   await tick(150);assert.equal(h.state.opens,1);
   const prior=h.last().picker;
   for(let i=0;i<192;i++){
    h.skewTime(15*60*1000);h.pulse();
    await new Promise(resolve=>setImmediate(resolve));
    assert.equal(h.state.opens,1,`unexpected background menu open in interval ${i}`);
   }
   assert.equal(h.last().picker.modelsObservedAt,prior.modelsObservedAt);
   assert.equal(h.last().picker.effortsObservedAt,0);
   assert.deepEqual(h.last().picker.efforts,[]);
   await h.refresh();await tick(150);
   assert.equal(h.state.opens,2);assert.equal(h.menuOpen(),false);
   assert.ok(h.last().picker.modelsObservedAt>prior.modelsObservedAt);
   assert.ok(h.last().picker.effortsObservedAt>prior.effortsObservedAt);
   assert.deepEqual(h.last().picker.efforts,prior.efforts);
   assert.deepEqual(h.state.sliderKeys,[]);assert.equal(h.state.clicks,0);assert.equal(h.editorText(),'');
  }finally{h.stop();}
 });
 it('applies an observed effort for the selected model and records only UI evidence',async()=>{
  const h=harness({model:'GPT-6 Astra'});try{
   const r=await h.send({model:'GPT-6 Astra',effortIndex:4});
   assert.equal(r.outcome,'accepted',r.message);assert.equal(r.verifiedSelection.model,'GPT-6 Astra');assert.equal(r.verifiedSelection.effortLabel,'Max');assert.equal(r.verifiedSelection.effortValue,'max');assert.equal(r.verifiedSelection.backendAcknowledged,null);assert.equal(r.verifiedSelection.basis,'browser-ui');assert.equal(h.state.model,'GPT-6 Astra');assert.equal(h.state.effort,4);
   assert.equal(h.state.clicks,1);assert.equal(h.menuOpen(),false);
  }finally{h.stop();}
 });
 it('rejects a disagreement between the advertised and selected reasoning labels',async()=>{
  const h=harness({model:'GPT-6 Astra',realButton:true,openButtonLabel:true});try{
   const r=await h.send({model:'GPT-6 Astra',effortIndex:1});
   assert.equal(r.outcome,'rejected',r.message);assert.equal(h.state.clicks,0);assert.equal(r.notSent,true);
  }finally{h.stop();}
 });
 it('only changes the effort when the model already matches, and changes nothing when already matching',async()=>{
  const h=harness();try{
   assert.equal((await h.send({model:'GPT-6.1 Sol',effortIndex:2,requestId:'a'})).outcome,'accepted');
   // The effort index is unknown until learned, so the menu is read once; nothing is changed.
   assert.equal(h.state.effort,2);assert.deepEqual(h.state.sliderKeys,[]);
   h.state.opens=0;
   assert.equal((await h.send({effortIndex:0,requestId:'b'})).outcome,'accepted');
   assert.equal(h.state.effort,0);assert.equal(h.state.model,'GPT-6.1 Sol');
  }finally{h.stop();}
 });
 it('rejects without typing when the reasoning slider does not move',async()=>{
  const h=harness({stuck:true});try{
   const r=await h.send({effortIndex:4});
   assert.equal(r.outcome,'rejected');assert.match(r.message,/nothing was sent/i);
   assert.equal(r.notSent,true);assert.equal(h.state.clicks,0);assert.equal(h.editorText(),'');assert.equal(h.menuOpen(),false);
  }finally{h.stop();}
 });
 it('rejects without typing when the composer button does not show the new model',async()=>{
  const h=harness({buttonStuck:true});try{
   const r=await h.send({model:'GPT-6 Sol'});
   assert.equal(r.outcome,'rejected');assert.equal(h.state.clicks,0);assert.equal(h.editorText(),'');assert.equal(h.menuOpen(),false);
  }finally{h.stop();}
 });
 it('rejects a model the page does not offer and an out-of-range effort',async()=>{
  const h=harness();try{
   assert.equal((await h.send({model:'GPT-9 Nope'})).outcome,'rejected');
   assert.equal((await h.send({effortIndex:7,requestId:'x'})).outcome,'rejected');
   assert.equal(h.state.clicks,0);assert.equal(h.state.model,'GPT-6.1 Sol');assert.equal(h.state.effort,2);
  }finally{h.stop();}
 });
 it('reads the real nested button structure (hidden label list + visible model/effort pair)',async()=>{
  const h=harness({realButton:true});try{await tick(150);
   assert.equal(h.last().model,'GPT-6.1 Sol');assert.equal(h.last().effort.label,'Medium');
  }finally{h.stop();}
 });
 it('does not mistake the global animation catalogue for supported reasoning choices',async()=>{
  const h=harness({realButton:true,hidden:true});try{await tick(900);
   assert.equal('efforts' in h.last(),false);assert.deepEqual(h.state.sliderKeys,[]);
   assert.equal(h.state.effort,2);assert.equal(h.last().effort.index,2);
  }finally{h.stop();}
 });
 it('waits for actual reasoning labels instead of advertising numbered placeholders',async()=>{
  const labels=['Medium','High','xHigh','Max','Ultra'];
  const h=harness({model:'GPT-6 Astra',labels,effort:3,realButton:true,hidden:true,catalogReady:false});try{
   await tick(900);
   assert.equal(h.last().effort.label,'Max');assert.equal(h.last().effort.index,3);
   assert.equal('efforts' in h.last(),false);
   h.hydrateCatalog();await tick(350);
   assert.equal('efforts' in h.last(),false);assert.equal(h.last().effort.label,'Max');assert.equal(h.last().effort.index,3);
   assert.ok(h.seen.every(o=>!o.efforts||o.efforts.every(Boolean)));
   assert.deepEqual(h.state.sliderKeys,[]);assert.equal(h.state.effort,3);assert.equal(h.state.clicks,0);
  }finally{h.stop();}
 });
 it('does not offer Max when only animation leaves name it, and uses the actual keyboard row',async()=>{
  const labels=['Light','Medium','High','Extra High','Ultra'];
  const h=harness({model:'GPT-6 Astra',labels,animationLabels:['Minimal','Light','Medium','High','Extra High','Max','Ultra'],effort:3,realButton:true,hidden:true});try{
   await tick(900);
   assert.equal(h.last().effort.label,'Extra High');assert.equal(h.last().effort.index,3);assert.equal('efforts' in h.last(),false);
   const result=await h.send({effortIndex:4});
   assert.equal(result.outcome,'accepted',result.message);assert.equal(result.verifiedSelection.effortLabel,'Ultra');
   assert.deepEqual(h.state.sliderKeys,['ArrowRight']);assert.equal(h.state.clicks,1);
   assert.ok(h.seen.every(o=>!o.efforts?.includes('Max')));
  }finally{h.stop();}
 });
 it('uses the reopened exact native choice when the button retains its old display label',async()=>{
  const h=harness({buttonStuck:true});try{
   const result=await h.send({effortIndex:4});
   assert.equal(result.outcome,'accepted',result.message);assert.equal(h.state.clicks,1);
   assert.equal(result.verifiedSelection.effortIndex,4);assert.equal(result.verifiedSelection.effortLabel,'Max');
   assert.equal(result.verifiedSelection.backendAcknowledged,null);
  }finally{h.stop();}
 });
 it('finds a portalled model control and never treats Ask for approval as the model',async()=>{
  const h=harness({openButtonLabel:true,noPopupAttribute:true,outsideMain:true,realButton:true,hidden:true});try{await tick(900);
   assert.equal(h.last().model,'GPT-6.1 Sol');assert.equal('efforts' in h.last(),false);
  }finally{h.stop();}
 });
 it('never emits a model that is long or multi-line when the structure is not recognised',async()=>{
  const h=harness({longButton:true});try{await tick(150);
   assert.equal('model' in h.last(),false);
  }finally{h.stop();}
 });
 it('Dot never reports, learns or applies a model selection',async()=>{
  const h=harness({dot:true,hidden:true});try{
   await tick(300);assert.equal('model' in h.last(),false);assert.equal('models' in h.last(),false);assert.equal(h.state.opens,0);
   const r=await h.send({model:'GPT-6 Astra',effortIndex:4});
   assert.equal(r.outcome,'rejected',r.message);assert.equal(h.state.clicks,0);assert.equal(h.state.opens,0);assert.equal(h.state.model,'GPT-6.1 Sol');
  }finally{h.stop();}
 });
});

describe('native closed-button and slider vocabulary',()=>{
 it('reports the exact committed Standard choice while the button displays Medium',async()=>{
  const h=harness({nativeVocabulary:true,effort:1});try{
   await h.refresh({});await tick(100);
   assert.equal(h.d.getElementById('mb').textContent,'GPT-6.1 Sol Medium');
   assert.equal(h.last().effort.label,'Standard');assert.equal(h.last().effort.index,1);
   assert.equal(h.last().voiceButtonEffort,'Medium');
   const selection=h.requestFor({model:MODELS[0],effortIndex:1});
   assert.equal(selection.effort.label,'Standard');
   const result=await h.send({selection});
   assert.equal(result.outcome,'accepted',result.message);assert.equal(result.verifiedSelection.effortLabel,'Standard');
   assert.equal(result.verifiedSelection.effortIndex,1);assert.equal(h.state.clicks,1);assert.deepEqual(h.state.sliderKeys,[]);
  }finally{h.stop();}
 });
 it('changes to an exactly verified native position without equating button words',async()=>{
  const h=harness({nativeVocabulary:true});try{
   const result=await h.send({model:MODELS[0],effortIndex:1});
   assert.equal(result.outcome,'accepted',result.message);assert.equal(result.verifiedSelection.effortValue,'standard');
   assert.equal(h.state.effort,1);assert.equal(h.state.clicks,1);assert.equal(h.menuOpen(),false);
   assert.equal(h.d.getElementById('mb').textContent,'GPT-6.1 Sol Medium');
  }finally{h.stop();}
 });
 it('requires the same committed position when the menu is reopened',async()=>{
  const h=harness({nativeVocabulary:true,onOpen(w,d,state){
   if(!state.sliderKeys.length)return;
   d.querySelector('[role=slider]').setAttribute('aria-valuenow','2');
   d.querySelector('[role=status]').textContent=state.model+' Medium, 3 of 5.';
  }});try{
   const result=await h.send({model:MODELS[0],effortIndex:1});
   assert.equal(result.outcome,'rejected',result.message);assert.equal(result.notSent,true);
   assert.equal(h.state.clicks,0);assert.equal(h.editorText(),'');assert.equal(h.menuOpen(),false);
  }finally{h.stop();}
 });
 it('invalidates the position proof after the native button changes',async()=>{
  const h=harness({nativeVocabulary:true,effort:1});try{
   await h.refresh({});await tick(100);assert.equal(h.last().effort.label,'Standard');
   h.state.effort=3;h.hydrateCatalog();await tick(50);
   assert.equal(h.last().effort.label,'High');assert.notEqual(h.last().effort.index,1);assert.equal(h.state.clicks,0);
  }finally{h.stop();}
 });
});
