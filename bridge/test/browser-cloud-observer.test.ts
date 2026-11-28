import {describe,it,expect,vi} from 'vitest';
import {BrowserCloudObserver, browserObservationSchema, type BrowserObservation} from '../src/browser-cloud-observer.js';
const threadId='01a1188b-a850-755b-91ec-717f6182900a',old='01a1232b-20a8-7037-a8ac-70b3428de53a',next='01a1280c-97b1-7b83-8544-1db158651c55';
function observation(turns:BrowserObservation['turns']):BrowserObservation{return {version:1,kind:'observation',url:`https://chatgpt.com/local/${threadId}`,documentId:'01a1188b-a850-755b-91ec-717f6182900a',observedAt:Date.now(),extractionMs:1,visibility:'hidden',blocked:false,turns};}
const done=(id:string)=>({id,reply:'CLOUD WATCH TEST',completed:true,evidence:'response-actions-without-stop' as const});
describe('voice button observation',()=>{
 it('preserves the compact effort separately from the picker slider',()=>{
  const snapshot=vi.fn(), observer=new BrowserCloudObserver({threadId,title:'Cloud'},snapshot,vi.fn());
  const value=browserObservationSchema.parse({...observation([done(old)]),model:'GPT-6.1 Terra',
    effort:{index:2,label:'Extended'},voiceButtonEffort:'High'});
  observer.accept(value);
  expect(snapshot.mock.calls.at(-1)?.[0]).toMatchObject({cloudModel:'GPT-6.1 Terra',
    cloudEffort:{index:2,label:'Extended'},voiceButtonEffort:'High'});
 });
});
describe('browser cloud provenance and baseline',()=>{
 it('does not replay historical replies that hydrate after the first observation',()=>{
  const terminal=vi.fn(),o=new BrowserCloudObserver({threadId,title:'Cloud'},vi.fn(),terminal);
  o.accept(observation([{id:old,reply:'',completed:false,evidence:null}]));
  o.accept(observation([done(old)]));expect(terminal).not.toHaveBeenCalled();
 });
 it('suppresses history, detects an observed pending turn completing, and deduplicates',()=>{
  const snapshot=vi.fn(),terminal=vi.fn(),o=new BrowserCloudObserver({threadId,title:'Cloud'},snapshot,terminal);
  o.accept(observation([]));o.accept(observation([done(old)]));expect(terminal).not.toHaveBeenCalled();
  o.accept(observation([done(old),{id:next,reply:'',completed:false,evidence:null}]));
  o.accept(observation([done(old),done(next)]));o.accept(observation([done(old),done(next)]));
  expect(terminal).toHaveBeenCalledTimes(1);expect(terminal.mock.calls[0]?.[0]).toMatchObject({turnId:next,source:'browser-ui',nativeCompletedAt:null});
  expect(snapshot.mock.calls.at(-1)?.[0].messages.at(-1)).toMatchObject({text:'CLOUD WATCH TEST',turnId:next});
 });
 it('does not infer completion from quiet time or new historical nodes; rebaselines reload/account loss',()=>{
  const terminal=vi.fn(),o=new BrowserCloudObserver({threadId,title:'Cloud'},vi.fn(),terminal);
  o.accept(observation([done(old)]));o.accept(observation([done(old),done(next)]));expect(terminal).not.toHaveBeenCalled();
  o.accept(observation([{id:next,reply:'',completed:false,evidence:null}]));
  o.accept({...observation([done(next)]),documentId:'01a12312-82d0-7431-99c1-fc53a9a36d83'});expect(terminal).not.toHaveBeenCalled();
  o.accept({...observation([]),blocked:true});o.accept(observation([done(next)]));expect(terminal).not.toHaveBeenCalled();
 });
 it('keeps cloud prompts in order and receives only new Dot messages for the pinned identity',()=>{
  const snapshot=vi.fn(),terminal=vi.fn(),o=new BrowserCloudObserver({threadId,title:'Cloud'},snapshot,terminal);
  o.accept(observation([{...done(old),prompts:[{id:'prompt-1',text:'From Watch or Dot'}]}]));
  expect(snapshot.mock.calls.at(-1)?.[0].messages.map((m:{role:string})=>m.role)).toEqual(['user','assistant']);
  const dot=new BrowserCloudObserver({threadId:'dot:lumen',title:'Lumen',url:'https://chatgpt.com/dots/home',dotNamespace:'abc',sendEnabled:true},snapshot,terminal);
  const d={...observation([{...done(old),role:'user' as const}]),url:'https://chatgpt.com/dots/home',identity:'abc',inputReady:true};
  dot.accept(d);dot.accept({...d,turns:[...d.turns,{...done(next),role:'assistant'}]});
  expect(terminal).toHaveBeenCalledOnce();expect(snapshot.mock.calls.at(-1)?.[0].inputReady).toBe(true);
  dot.accept({...d,documentId:next,turns:[done(old),done(next)]});expect(terminal).toHaveBeenCalledOnce();
  expect(()=>dot.accept({...d,identity:'other'})).toThrow('Wrong Dot');
 });
 it('links Dot replies to their preceding prompt, carries the Watch receipt, and caches history before completion',()=>{
  const order:string[]=[],snapshot=vi.fn((_:unknown)=>{order.push('snapshot');}),terminal=vi.fn((_:unknown)=>{order.push('terminal');});
  const dot=new BrowserCloudObserver({threadId:'dot:lumen',title:'Lumen',url:'https://chatgpt.com/dots/home',dotNamespace:'abc'},snapshot,terminal);
  dot.linkRequest(old,'watch-request');
  const base={...observation([{...done(old),role:'user' as const}]),url:'https://chatgpt.com/dots/home',identity:'abc'};
  dot.accept(base);dot.accept({...base,turns:[...base.turns,{...done(next),role:'assistant'}]});
  const messages=(snapshot.mock.calls.at(-1)?.[0] as import('../src/desktop-cloud-protocol.js').CloudSnapshot).messages;
  expect(messages[0]).toMatchObject({turnId:old,watchRequestId:'watch-request'});
  expect(messages[1]).toMatchObject({turnId:old,phase:'final_answer'});
  expect(terminal.mock.calls.at(-1)?.[0]).toMatchObject({turnId:next,requestId:'watch-request'});
  expect(order.slice(-2)).toEqual(['snapshot','terminal']);
  dot.accept({...base,turns:[{...done('desktop-user'),role:'user'},{...done('desktop-reply'),role:'assistant'}]});
  expect((snapshot.mock.calls.at(-1)?.[0] as import('../src/desktop-cloud-protocol.js').CloudSnapshot).messages.at(-1)?.turnId).toBe('desktop-user');
 });
 it('rejects another chat, old payload, invalid structure',()=>{
  const o=new BrowserCloudObserver({threadId,title:'Cloud'},vi.fn(),vi.fn());
  expect(()=>o.accept({...observation([]),url:'https://example.com'})).toThrow();
  expect(()=>o.accept({...observation([]),observedAt:Date.now()-20000})).toThrow();
  expect(browserObservationSchema.safeParse({...observation([]),command:'send'}).success).toBe(false);
 });
});
it('projects a live question and removes it on resolution without manufacturing a permission',()=>{
 const snap=vi.fn(),o=new BrowserCloudObserver({threadId,title:'Cloud',sendEnabled:true},snap,vi.fn());
 const question={id:'browser-question:00000000-0000-4000-8000-000000000001',turnId:old,title:'Choose',options:['One','Two']};
 const value={...observation([done(old)]),generationActive:true,question};
 expect(browserObservationSchema.safeParse(value).success).toBe(true);o.accept(value);
 expect(snap.mock.calls.at(-1)?.[0].messages.at(-1)).toMatchObject({questionItemId:question.id,questions:[{title:'Choose',options:['One','Two']}],answered:false,canControl:false});
 o.accept(observation([done(old)]));expect(snap.mock.calls.at(-1)?.[0].messages.some((m:{questionItemId?:string})=>m.questionItemId)).toBe(false);
});
it('an initial page shell is loading until actual history is observed',()=>{
 const snapshot=vi.fn(),o=new BrowserCloudObserver({threadId,title:'Cloud',sendEnabled:true},snapshot,vi.fn());
 o.accept({...observation([]),generationActive:true,inputReady:false});
 expect(snapshot.mock.calls.at(-1)?.[0]).toMatchObject({historyLoading:true,status:'notLoaded',messages:[]});
 o.accept({...observation([done(old)]),generationActive:false,inputReady:true});
 expect(snapshot.mock.calls.at(-1)?.[0]).toMatchObject({historyLoading:false,status:'idle'});
 o.accept({...observation([]),generationActive:false,inputReady:false});
 expect(snapshot.mock.calls.at(-1)?.[0]).toMatchObject({historyLoading:true,status:'notLoaded'});
});
it('projects formatted question replies without changing raw receipt text or ordinary prompts',()=>{
 const snapshot=vi.fn(),o=new BrowserCloudObserver({threadId,title:'Cloud'},snapshot,vi.fn());
 const value=observation([{...done(old),prompts:[{id:'answer',text:'Question?Yes',displayText:'> Question?\n\n**Your answer**\nYes'},{id:'normal',text:'Ordinary reply'}]}]);
 expect(browserObservationSchema.safeParse(value).success).toBe(true);o.accept(value);
 expect(snapshot.mock.calls.at(-1)?.[0].messages[0]).toMatchObject({role:'user',text:'> Question?\n\n**Your answer**\nYes'});
 expect(snapshot.mock.calls.at(-1)?.[0].messages[1]).toMatchObject({text:'Ordinary reply'});
 expect(value.turns[0]?.prompts?.[0]?.text).toBe('Question?Yes');
 const question={id:'browser-question:00000000-0000-4000-8000-000000000001',turnId:'browser-question:00000000-0000-4000-8000-000000000001',title:'Choose',options:['Yes']};
 o.accept({...observation([]),question,generationActive:true});
 expect(snapshot.mock.calls.at(-1)?.[0].historyLoading).toBe(false);
 expect(snapshot.mock.calls.at(-1)?.[0].messages.at(-1)).toMatchObject({questionItemId:question.id,answered:false});
});

it('does not keep a ready Dot thinking because a historical reply lacks completion controls',()=>{
 const snapshot=vi.fn(),terminal=vi.fn();
 const dot=new BrowserCloudObserver({threadId:'dot:fixture',title:'Dot',url:'https://chatgpt.com/dots/home',dotNamespace:'fixture',sendEnabled:true},snapshot,terminal);
 const base={...observation([{...done(old),role:'user' as const}]),url:'https://chatgpt.com/dots/home',identity:'fixture',inputReady:true};
 dot.accept(base);
 const incomplete={id:'00000000-0000-4000-8000-000000000099',role:'assistant' as const,reply:'Hydrating history',completed:false,evidence:null};
 dot.accept({...base,turns:[...base.turns,incomplete],observedAt:Date.now()});
 expect(snapshot.mock.calls.at(-1)?.[0].status).toBe('idle');
 expect(terminal).not.toHaveBeenCalled();
 dot.accept({...base,turns:[...base.turns,incomplete],generationActive:true,inputReady:false,observedAt:Date.now()});
 expect(snapshot.mock.calls.at(-1)?.[0].status).toBe('active');
 dot.accept({...base,turns:[...base.turns,incomplete],generationActive:false,inputReady:false,observedAt:Date.now()});
 expect(snapshot.mock.calls.at(-1)?.[0].status).toBe('idle');
});

it('accumulates overlapping older windows without losing latest content or replaying history alerts',()=>{
 const snapshot=vi.fn(),terminal=vi.fn(),o=new BrowserCloudObserver({threadId,title:'Cloud'},snapshot,terminal);
 o.accept(observation([done('t3'),done('t4')]));
 o.accept({...observation([done('t1'),done('t2'),done('t3')]),historyRead:true});
 expect(snapshot.mock.calls.at(-1)?.[0].messages.map((m:{turnId:string})=>m.turnId)).toEqual(['t1','t2','t3','t4']);
 o.accept(observation([done('t4')]));
 expect(snapshot.mock.calls.at(-1)?.[0].messages).toHaveLength(4);
 expect(terminal).not.toHaveBeenCalled();
 o.accept({...observation([done('other')]),documentId:next});
 expect(snapshot.mock.calls.at(-1)?.[0].messages.map((m:{turnId:string})=>m.turnId)).toEqual(['other']);
});
it('preserves the Dot prompt parent across an assistant-only virtual window',()=>{
 const snapshot=vi.fn(),terminal=vi.fn(),o=new BrowserCloudObserver({threadId:'dot:lumen',title:'Dot',url:'https://chatgpt.com/dots/home',dotNamespace:'abc'},snapshot,terminal);
 const base={...observation([]),url:'https://chatgpt.com/dots/home',identity:'abc'};
 o.accept({...base,turns:[{...done('prompt'),role:'user'},{...done('reply'),role:'assistant'}]});
 o.accept({...base,turns:[{...done('reply'),role:'assistant'}],historyRead:true});
 expect(snapshot.mock.calls.at(-1)?.[0].messages.at(-1).turnId).toBe('prompt');
 expect(terminal).not.toHaveBeenCalled();
});

it('a rehydrating Dot never reports authoritative empty history',()=>{
 const snapshot=vi.fn(),o=new BrowserCloudObserver({threadId:'dot:lumen',title:'Lumen',url:'https://chatgpt.com/dots/home',dotNamespace:'abc',sendEnabled:true},snapshot,vi.fn());
 const base={...observation([{...done(old),role:'user' as const}]),url:'https://chatgpt.com/dots/home',identity:'abc',generationActive:false,inputReady:true};
 o.accept(base);expect(snapshot.mock.calls.at(-1)?.[0].messages).toHaveLength(1);
 o.accept({...base,documentId:next,turns:[]});
 expect(snapshot.mock.calls.at(-1)?.[0]).toMatchObject({historyLoading:true,messages:[]});
 o.accept({...base,documentId:next,turns:[{...done(old),completed:false,reply:''}]});
 expect(snapshot.mock.calls.at(-1)?.[0]).toMatchObject({historyLoading:true,messages:[]});
 o.accept({...base,documentId:next});
 expect(snapshot.mock.calls.at(-1)?.[0]).toMatchObject({historyLoading:false,status:'idle',inputReady:true});
});

describe('native browser queue snapshots',()=>{
 const queue={id:'browser-queue:doc:1',text:'Preserved queued reply',state:'uncertain' as const,watchRequestId:'original-request'};
 it('projects queue state independently and clears it without mutating canonical history',()=>{
  const snapshot=vi.fn(),terminal=vi.fn(),o=new BrowserCloudObserver({threadId,title:'Cloud',sendEnabled:true},snapshot,terminal);
  o.accept({...observation([done(old)]),browserQueue:[queue],generationActive:false});
  expect(snapshot.mock.calls.at(-1)?.[0]).toMatchObject({status:'idle',browserQueue:[queue]});
  expect(snapshot.mock.calls.at(-1)?.[0].messages).toHaveLength(1);
  expect(snapshot.mock.calls.at(-1)?.[0].messages[0]).not.toHaveProperty('watchRequestId');
  o.accept({...observation([done(old)]),browserQueue:[],generationActive:false});
  expect(snapshot.mock.calls.at(-1)?.[0].browserQueue).toEqual([]);expect(terminal).not.toHaveBeenCalled();
 });
 it('keeps an observable queue while full history is hydrating and clears it on account loss',()=>{
  const snapshot=vi.fn(),o=new BrowserCloudObserver({threadId,title:'Cloud'},snapshot,vi.fn());
  o.accept({...observation([]),browserQueue:[queue]});
  expect(snapshot.mock.calls.at(-1)?.[0]).toMatchObject({historyLoading:true,browserQueue:[queue],messages:[]});
  o.accept({...observation([]),browserQueue:[queue],blocked:true});
  expect(snapshot.mock.calls.at(-1)?.[0].browserQueue).toEqual([]);
 });
 it('bounds queue fields and cannot carry retry commands or claim server-accepted status',()=>{
  expect(browserObservationSchema.safeParse({...observation([]),browserQueue:[queue]}).success).toBe(true);
  for(const bad of [{...queue,state:'accepted'},{...queue,retry:true},{...queue,text:'x'.repeat(4001)}])
   expect(browserObservationSchema.safeParse({...observation([]),browserQueue:[bad]}).success).toBe(false);
  expect(browserObservationSchema.safeParse({...observation([]),browserQueue:Array(17).fill(queue)}).success).toBe(false);
 });
});

it('projects the observed compaction phase and clears it with the next normal observation',()=>{
 const snap=vi.fn(),o=new BrowserCloudObserver({threadId,title:'Cloud',sendEnabled:true},snap,vi.fn());
 const base={...observation([done(old)]),generationActive:false,compacting:true};
 expect(browserObservationSchema.safeParse(base).success).toBe(true);
 o.accept(base);expect(snap.mock.calls.at(-1)?.[0]).toMatchObject({status:'active',compacting:true});
 o.accept({...base,compacting:false});expect(snap.mock.calls.at(-1)?.[0]).toMatchObject({status:'idle'});
 expect(snap.mock.calls.at(-1)?.[0].compacting).not.toBe(true);
 o.accept({...base,blocked:true});expect(snap.mock.calls.at(-1)?.[0].compacting).not.toBe(true);
});

it('projects host-owned saved drafts separately from queue and messages',()=>{
 const sink=vi.fn(),observer=new BrowserCloudObserver({threadId,title:'Cloud'},sink,vi.fn());
 const drafts=[{id:'00000000-0000-4000-8000-000000000001',watchRequestId:'old',text:'preserved',delivery:'unconfirmed' as const,retired:true,savedAt:1}];
 observer.accept({...observation([done(old)]),browserQueue:[]},drafts);
 const value=sink.mock.calls.at(-1)?.[0];expect(value.savedBrowserDrafts).toEqual(drafts);expect(value.browserQueue).toEqual([]);
 expect(value.messages.some((m:{text:string})=>m.text==='preserved')).toBe(false);
 observer.accept({...observation([]),blocked:true},drafts);expect(sink.mock.calls.at(-1)?.[0].savedBrowserDrafts).toEqual([]);
});

it('emits terminal completion for a new Dot reply at the tail even while historyRead is active',()=>{
 const snapshot=vi.fn(),terminal=vi.fn();
 const dot=new BrowserCloudObserver({threadId:'dot:lumen',title:'Lumen',url:'https://chatgpt.com/dots/home',dotNamespace:'abc',sendEnabled:true},snapshot,terminal);
 dot.linkRequest(old,'watch-req-1');
 const base={...observation([{...done(old),role:'user' as const}]),url:'https://chatgpt.com/dots/home',identity:'abc',historyRead:true,inputReady:true};
 dot.accept(base);
 dot.accept({...base,turns:[...base.turns,{...done(next),role:'assistant' as const}]});
 expect(terminal).toHaveBeenCalledOnce();
 expect(terminal.mock.calls[0]?.[0]).toMatchObject({turnId:next,requestId:'watch-req-1',kind:'terminal.completed'});
});
