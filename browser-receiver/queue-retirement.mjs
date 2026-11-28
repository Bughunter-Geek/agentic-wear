import {createHash, randomUUID} from 'node:crypto';
import {constants} from 'node:fs';
import {open, rename, unlink} from 'node:fs/promises';
import {dirname} from 'node:path';

const GRACE_MS=120_000, MAX_ARCHIVED=16;
export const queueTextHash=(threadId,text)=>createHash('sha256').update(JSON.stringify([threadId,text])).digest('hex');
export const isUnprovenHistoryReceipt=receipt=>receipt?.result?.outcome==='accepted'&&
  receipt.result.message==='Previously submitted message found in browser history.';

// Age is only a quiet-period fence. The exact original Watch request, live
// in-document queue claim, content hash, posted message proof, and failed native row are mandatory.
// An uncertain delivery must never authorize automatic removal.
export function eligibleRetirement(page,receipts,archived,now=Date.now()){
  if(!page||page.blocked||page.compacting||page.generationActive||page.question||
    page.observedAt>now+5000||now-page.observedAt>10000)return null;
  const match=/^https:\/\/chatgpt\.com\/local\/([0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12})$/.exec(page.url);
  if(!match||page.identity!==page.url||!Array.isArray(page.browserQueue))return null;
  const threadId=match[1],rows=page.browserQueue;
  for(const row of rows){
    if(!row.watchRequestId||row.failed!==true||!['blocked','uncertain'].includes(row.state)||!row.text||
      rows.filter(other=>other.id===row.id||other.watchRequestId===row.watchRequestId).length!==1||
      archived.some(entry=>entry.requestId===row.watchRequestId))continue;
    const receipt=receipts.get(row.watchRequestId);
    if(!receipt||receipt.questionItemId||receipt.result?.threadId!==threadId||
      receipt.result.outcome!=='accepted'||isUnprovenHistoryReceipt(receipt)||typeof receipt.result.messageId!=='string'||!receipt.result.messageId||
      !Number.isSafeInteger(receipt.issuedAt)||now-receipt.issuedAt<GRACE_MS||
      receipt.hash!==queueTextHash(threadId,row.text)||
      receipt.result.browserQueue?.id&&receipt.result.browserQueue.id!==row.id)continue;
    return {row,receipt,threadId};
  }
  return null;
}

// Use an fsynced, owner-private journal. The native Delete command must only
// be issued after the record AND its one-attempt fence are acknowledged by disk.
async function durableWrite(path,value){
  const temp=`${path}.${randomUUID()}.tmp`;
  let handle;
  try{
    handle=await open(temp,constants.O_WRONLY|constants.O_CREAT|constants.O_EXCL|constants.O_NOFOLLOW,0o600);
    await handle.writeFile(`${JSON.stringify(value)}\n`);await handle.sync();await handle.close();handle=null;
    await rename(temp,path);
    const directory=await open(dirname(path),constants.O_RDONLY|constants.O_DIRECTORY);
    try{await directory.sync();}finally{await directory.close();}
  }finally{
    if(handle)await handle.close();
    await unlink(temp).catch(error=>{if(error.code!=='ENOENT')throw error;});
  }
}
export class QueueDraftArchive {
  constructor(path,pairBinding,stored=null){
    this.path=path;this.pairBinding=pairBinding;
    if(stored!==null&&(!stored||stored.version!==1||stored.pairBinding!==pairBinding||!Array.isArray(stored.entries)||
      stored.entries.length>MAX_ARCHIVED||stored.entries.some(row=>
        !row||typeof row.requestId!=='string'||typeof row.threadId!=='string'||typeof row.text!=='string'||row.text.length>4000||
        !['uncertain','accepted'].includes(row.delivery)||!['saved','issued','retired'].includes(row.phase))))
      throw new Error('The private saved-draft journal cannot be verified');
    this.entries=stored?.entries??[];this.chain=Promise.resolve();
  }
  serialize(work){
    const task=this.chain.then(work);
    this.chain=task.then(()=>{},()=>{});
    return task;
  }
  visible(threadId){return this.entries.filter(e=>e.threadId===threadId&&e.delivery==='uncertain').map(e=>({
    id:e.id,watchRequestId:e.requestId,text:e.text,delivery:'unconfirmed',retired:e.phase==='retired',savedAt:e.savedAt,
  }));}
  async save(candidate,documentId){return this.serialize(async()=>{
    const {row,receipt,threadId}=candidate;
    if(this.entries.length>=MAX_ARCHIVED||this.entries.some(e=>e.requestId===row.watchRequestId))return null;
    const item={id:randomUUID(),requestId:row.watchRequestId,threadId,documentId,
      queueId:row.id,text:row.text,hash:queueTextHash(threadId,row.text),
      delivery:receipt.result.outcome,...(receipt.result.outcome==='accepted'&&receipt.result.messageId?{confirmedMessageId:receipt.result.messageId}:{}),phase:'saved',savedAt:Date.now()};
    const next=[...this.entries,item];
    await durableWrite(this.path,{version:1,pairBinding:this.pairBinding,entries:next});
    this.entries=next;
    return item;
  });}
  async issue(item){return this.serialize(async()=>{
    const current=this.entries.find(e=>e.id===item.id);
    if(!current||current.phase!=='saved'||current.delivery!=='accepted'||typeof current.confirmedMessageId!=='string'||!current.confirmedMessageId)return false;
    const next=this.entries.map(e=>e.id===item.id?{...e,phase:'issued'}:e);
    await durableWrite(this.path,{version:1,pairBinding:this.pairBinding,entries:next});
    this.entries=next;return true;
  });}
  async acknowledge(result){return this.serialize(async()=>{
    const item=this.entries.find(e=>e.id===result.archiveId);
    if(!item||item.phase!=='issued'||item.requestId!==result.requestId||
      item.queueId!==result.queueId||item.documentId!==result.documentId||
      item.threadId!==result.threadId||result.removed!==true)return false;
    const next=this.entries.map(e=>e.id===item.id?{...e,phase:'retired',removedAt:Date.now()}:e);
    await durableWrite(this.path,{version:1,pairBinding:this.pairBinding,entries:next});
    this.entries=next;return true;
  });}
}
