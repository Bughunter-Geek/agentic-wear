import {readFileSync} from 'node:fs';
import {JSDOM} from 'jsdom';
import {it} from 'node:test';
import assert from 'node:assert/strict';
const script=readFileSync(new URL('../../browser-receiver/extension/content.js',import.meta.url),'utf8');
async function observe(button=''){
 const dom=new JSDOM(`<main><div data-turn-key="history-content:turn:00000000-0000-4000-8000-000000000002">Old unfinished turn</div><div class="ProseMirror" contenteditable="true" data-codex-composer="true"></div>${button}</main>`,{url:'https://chatgpt.com/local/00000000-0000-4000-8000-000000000001',runScripts:'outside-only'}),rows=[];
 try{Object.defineProperty(dom.window.HTMLElement.prototype,'innerText',{get(){return this.textContent;}});dom.window.chrome={runtime:{id:'ext',sendMessage:async x=>rows.push(x)}};dom.window.setInterval=()=>1;dom.window.eval(script);await new Promise(r=>setImmediate(r));return rows.at(-1);}finally{dom.window.close();}
}
it('an unfinished historical row is not current generation',async()=>{const r=await observe();assert.equal(r.generationActive,false);assert.equal(r.inputReady,true);assert.equal(r.turns[0].completed,false);});
it('a visible enabled Stop control proves current generation without disabling its follow-up composer',async()=>{const r=await observe('<button aria-label="Stop generating"></button>');assert.equal(r.generationActive,true);assert.equal(r.inputReady,true);});
it('hidden or disabled Stop controls do not keep a cloud chat working',async()=>{const r=await observe('<div hidden><button aria-label="Stop generating"></button></div><button aria-label="Stop response" disabled></button>');assert.equal(r.generationActive,false);assert.equal(r.inputReady,true);});
it('the working composer stays active when typing changes Stop to Steer',async()=>{const r=await observe('<button aria-label="Steer"></button>');assert.equal(r.generationActive,true);assert.equal(r.turns[0].completed,false);});
it('hidden, disabled or transcript Steer buttons are not working evidence',async()=>{const r=await observe('<div hidden><button aria-label="Steer"></button></div><button aria-label="Steer" disabled></button><section data-turn-key="example"><button aria-label="Steer"></button></section>');assert.equal(r.generationActive,false);});

it('native compaction chrome marks the actual activity even without a Stop button',async()=>{const r=await observe('<div><span>Optimizing the conversation · This can take a few minutes</span></div>');assert.equal(r.compacting,true);assert.equal(r.generationActive,true);});
it('the exact Compacting chat status is supported',async()=>{const r=await observe('<span role="status">Compacting chat</span>');assert.equal(r.compacting,true);});
it('quoted, drafted and hidden compaction text cannot claim current activity',async()=>{const r=await observe('<section data-turn-key="example"><span>Compacting chat</span></section><div hidden><span>Compacting chat</span></div><div class="ProseMirror"><span>Compacting chat</span></div>');assert.equal(r.compacting,false);assert.equal(r.generationActive,false);});
it('normal thinking has no invented compaction phase',async()=>{const r=await observe('<button aria-label="Stop generating"></button>');assert.equal(r.compacting,false);assert.equal(r.generationActive,true);});
