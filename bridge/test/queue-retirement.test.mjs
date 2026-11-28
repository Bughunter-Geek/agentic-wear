import {it} from 'node:test';
import assert from 'node:assert/strict';
import {mkdtemp,readFile,rm,stat} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {eligibleRetirement,QueueDraftArchive,queueTextHash} from '../../browser-receiver/queue-retirement.mjs';
const threadId='00000000-0000-4000-8000-000000000001',now=500000,url=`https://chatgpt.com/local/${threadId}`;
function fixture(){
 const row={id:'queue:doc:1',text:'Original failed reply',state:'uncertain',failed:true,watchRequestId:'watch1'};
 const receipt={hash:queueTextHash(threadId,row.text),issuedAt:now-130000,result:{threadId,outcome:'accepted',messageId:'native-proof',browserQueue:{id:row.id}}};
 return {row,receipt,page:{url,identity:url,documentId:'doc',observedAt:now,browserQueue:[row]},receipts:new Map([['watch1',receipt]])};
}
it('requires exact original Watch provenance, failed state and a quiet old request',()=>{
 const f=fixture();assert.equal(eligibleRetirement(f.page,f.receipts,[],now)?.row,f.row);
 for(const change of [{watchRequestId:undefined},{failed:false},{state:'sending'},{state:'queued'},{text:'Changed text'}]){
  assert.equal(eligibleRetirement({...f.page,browserQueue:[{...f.row,...change}]},f.receipts,[],now),null);
 }
 for(const change of [{blocked:true},{generationActive:true},{compacting:true},{question:{}},{identity:'another'},{observedAt:now-11000}])
  assert.equal(eligibleRetirement({...f.page,...change},f.receipts,[],now),null);
 f.receipt.issuedAt=now-119999;assert.equal(eligibleRetirement(f.page,f.receipts,[],now),null);
});
it('refuses duplicates, foreign receipt identity, archived requests and accepted rows without message proof',()=>{
 const f=fixture();assert.equal(eligibleRetirement({...f.page,browserQueue:[f.row,{...f.row,id:'other'}]},f.receipts,[],now),null);
 assert.equal(eligibleRetirement(f.page,f.receipts,[{requestId:'watch1'}],now),null);
 f.receipt.result.threadId='other';assert.equal(eligibleRetirement(f.page,f.receipts,[],now),null);
 f.receipt.result.threadId=threadId;delete f.receipt.result.messageId;assert.equal(eligibleRetirement(f.page,f.receipts,[],now),null);
 f.receipt.result.messageId='native-proof';assert.ok(eligibleRetirement(f.page,f.receipts,[],now));
 f.receipt.result.message='Previously submitted message found in browser history.';assert.equal(eligibleRetirement(f.page,f.receipts,[],now),null);
});
it('persists recoverable text and one-attempt fence before deletion; exact acknowledgement survives restart',async()=>{
 const dir=await mkdtemp(join(tmpdir(),'wear-queue-'));try{
  const file=join(dir,'archive.json'),archive=new QueueDraftArchive(file,'pair'),f=fixture();
  const item=await archive.save({...f,threadId},'doc');assert.ok(item);
  const stored=JSON.parse(await readFile(file,'utf8'));assert.equal(stored.entries[0].text,f.row.text);assert.equal(stored.entries[0].phase,'saved');
  assert.equal((await stat(file)).mode&0o077,0);assert.equal(await archive.issue(item),true);assert.equal(await archive.issue(item),false);
  const restarted=new QueueDraftArchive(file,'pair',JSON.parse(await readFile(file,'utf8')));
  assert.equal(await restarted.issue(item),false);assert.equal(await restarted.save({...f,threadId},'doc'),null);
  const result={archiveId:item.id,requestId:'watch1',threadId,queueId:f.row.id,documentId:'wrong',removed:true};
  assert.equal(await restarted.acknowledge(result),false);assert.equal(await restarted.acknowledge({...result,documentId:'doc'}),true);
  assert.deepEqual(restarted.visible(threadId),[]);
  assert.equal(f.receipt.result.outcome,'accepted');assert.deepEqual(restarted.visible('other'),[]);
 }finally{await rm(dir,{recursive:true,force:true});}
});
it('archive write failure cannot authorize a deletion or lose the source receipt',async()=>{
 const dir=await mkdtemp(join(tmpdir(),'wear-queue-'));try{
  const archive=new QueueDraftArchive(join(dir,'missing','archive.json'),'pair'),f=fixture();
  await assert.rejects(archive.save({...f,threadId},'doc'));assert.deepEqual(archive.entries,[]);assert.equal(f.receipt.result.outcome,'accepted');
 }finally{await rm(dir,{recursive:true,force:true});}
});
it('rejects a mismatched pairing archive instead of adopting other users drafts',()=>{
 assert.throws(()=>new QueueDraftArchive('/unused','pair',{version:1,pairBinding:'other',entries:[]}));
});

it('uncertain delivery remains visible and never authorizes automatic removal, even with a message ID',async()=>{
 const dir=await mkdtemp(join(tmpdir(),'wear-queue-'));try{
  const f=fixture();f.receipt.result.outcome='uncertain';
  assert.equal(eligibleRetirement(f.page,f.receipts,[],now),null);
  const archive=new QueueDraftArchive(join(dir,'archive.json'),'pair');
  const item=await archive.save({...f,threadId},'doc');assert.ok(item);
  assert.equal(await archive.issue(item),false);
  const reopened=new QueueDraftArchive(join(dir,'archive.json'),'pair',JSON.parse(await readFile(join(dir,'archive.json'),'utf8')));
  assert.equal(reopened.entries[0].phase,'saved');assert.equal(reopened.entries[0].delivery,'uncertain');
  assert.deepEqual(reopened.visible(threadId).map(x=>[x.text,x.delivery]),[[f.row.text,'unconfirmed']]);
  assert.equal(f.receipt.result.outcome,'uncertain');
 }finally{await rm(dir,{recursive:true,force:true});}
});
