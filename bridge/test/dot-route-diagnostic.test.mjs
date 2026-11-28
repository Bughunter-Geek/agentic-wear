import {it} from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import vm from 'node:vm';
import {validDotRouteDiagnostic} from '../../browser-receiver/dot-route-diagnostic.mjs';
const manifest=JSON.parse(readFileSync(new URL('../../browser-receiver/extension/manifest.json',import.meta.url)));
const source=readFileSync(new URL('../../browser-receiver/extension/dot-route-diagnostic.js',import.meta.url),'utf8');
manifest.content_scripts.push({matches:['https://chatgpt.com/dots/fixture-diagnostic'],js:['dot-route-diagnostic.js']});
const url=manifest.content_scripts.find(x=>x.js.includes('dot-route-diagnostic.js')).matches[0];
const id='00000000-0000-4000-a000-000000000001';
const sample=()=>({kind:'dot-route-diagnostic',version:1,url,documentId:id,observedAt:Date.now(),rowIds:['namespace~message~Sentinel_abc'],profiles:[{tag:'BUTTON',label:'Toggle profile',orbit:false}],counts:{rows:1,otherRows:1,editor:1,send:1,startCall:1,hangUp:0}});
it('accepts bounded metadata only and rejects wrong route, extra contents, stale frames and oversized identifiers',()=>{
 assert.equal(validDotRouteDiagnostic(sample(),manifest),true);
 for(const patch of [{url:url+'?x=1'},{url:'https://chatgpt.com/dots/home'},{text:'secret'},{observedAt:Date.now()-16000},{rowIds:['x'.repeat(241)]},{rowIds:[null]},{profiles:[{tag:'BUTTON',label:'x',orbit:false,text:'secret'}]},{counts:{...sample().counts,rows:1001}}])assert.equal(validDotRouteDiagnostic({...sample(),...patch},manifest),false);
});
it('collector never reads message text, editor value, clicks, storage or audio; only three bounded samples and no duplicate injection',async()=>{
 const sent=[],timers=[];let calls=0;
 const row={getAttribute:name=>name==='data-message-id'?'namespace~message~Sentinel_abc':null,get textContent(){throw Error('text read');}};
 const profile={tagName:'BUTTON',getAttribute:name=>name==='aria-label'?'Toggle profile':null};
 const context=vm.createContext({chrome:{runtime:{getManifest:()=>manifest,sendMessage:async m=>sent.push(m)}},location:{href:url},crypto:{randomUUID:()=>id},document:{querySelectorAll:s=>{calls++;return s==='main [data-message-id]'?[row]:s.includes('data-orbit-profile-trigger')?[profile]:[];}},setTimeout:f=>timers.push(f),Date});
 vm.runInContext(source,context);vm.runInContext(source,context);assert.equal(timers.length,2);
 for(const f of timers)await f();assert.equal(sent.length,3);assert.ok(sent.every(m=>validDotRouteDiagnostic(m,manifest)));
 assert.equal(JSON.stringify(sent).includes('textContent'),false);
 context.location.href=url+'?other';await timers[0]();assert.equal(sent.length,3);
 const prior=calls;vm.runInContext(source,context);assert.equal(calls,prior);
});
