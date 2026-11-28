import {validDotRouteDiagnostic} from './dot-route-diagnostic.mjs';
import {readFileSync,writeFileSync,renameSync,appendFileSync,statSync} from 'node:fs';
import {homedir} from 'node:os';
import {join} from 'node:path';
import {createHash} from 'node:crypto';
import {BrowserCloudObservers,browserObservationSchema,browserDirectoryObservationSchema} from '../bridge/dist/browser-cloud-observer.js';
import {DesktopCloudTransport} from '../bridge/dist/desktop-cloud-adapter.js';
import {autoCloudChatsEnabled,readDesktopCloudConfig,desktopCloudConfigPath,desktopCloudSocketPath,cloudSendResultSchema,cloudOpenResultSchema,cloudFeedbackResultSchema,readPrivateJson,writePrivateJson} from '../bridge/dist/desktop-cloud-protocol.js';
import {nativeVoiceEventSchema} from '../bridge/dist/native-dot-protocol.js';
import {eligibleRetirement,isUnprovenHistoryReceipt,QueueDraftArchive} from './queue-retirement.mjs';
import {openRefusal} from './open-refusal.mjs';
const manifest=JSON.parse(readFileSync(new URL('./extension/manifest.json',import.meta.url)));
const extensionId=[...createHash('sha256').update(Buffer.from(manifest.key,'base64')).digest('hex').slice(0,32)].map(c=>String.fromCharCode(97+parseInt(c,16))).join('');
if(process.argv[2]!==`chrome-extension://${extensionId}/`)process.exit(2);
const config=await readDesktopCloudConfig(desktopCloudConfigPath());if(!config?.enabled)process.exit(2);
const logPath=join(homedir(),'.agentic-wear','browser-receiver-status.json'),receiptPath=join(homedir(),'.agentic-wear','browser-send-receipts.json');
function voiceTarget(threadId,url){
 return config.receiveOnly?null:pageTarget(threadId,url);
}
function pageTarget(threadId,url){
 const fixed=config.targets.find(t=>t.threadId===threadId&&(!url||(t.url??`https://chatgpt.com/local/${threadId}`)===url));
 if(fixed)return {...fixed,url:fixed.url??`https://chatgpt.com/local/${threadId}`};
 const localUrl=`https://chatgpt.com/local/${threadId}`;
 return observers.isDynamicThread(threadId)&&(!url||url===localUrl)?{threadId,url:localUrl}:null;
}
const hostLogPath=join(homedir(),'.agentic-wear','desktop-cloud-host.log'),loggedFailures=new Set();
// One line per distinct diagnostic: bounded codes, schema paths, and short
// request fingerprints only; never message text or unvalidated field values.
function hostLog(kind,detail){
 const key=kind+':'+detail;if(loggedFailures.has(key)||loggedFailures.size>200)return;loggedFailures.add(key);
 try{
  let size=0;try{size=statSync(hostLogPath).size;}catch{}
  if(size>200*1024)writeFileSync(hostLogPath,'',{mode:0o600});
  appendFileSync(hostLogPath,JSON.stringify({at:Date.now(),pid:process.pid,kind,detail})+'\n',{mode:0o600});
 }catch{}
}
const issueSummary=error=>(error?.issues??[]).slice(0,6).map(i=>`${(i.path??[]).filter(p=>typeof p==='number'||/^[A-Za-z]{1,32}$/.test(String(p))).join('.')}:${i.code}`).join(',')||'unknown';
const OPTIONAL_MODEL_FIELDS=['model','effort','models','efforts','picker'];
const stored=await readPrivateJson(receiptPath);
const receipts=new Map(stored?.pairBinding===config.pairBinding?stored.entries:[]),waiting=new Map(),pages=new Map();
const savedDraftPath=join(homedir(),'.agentic-wear','browser-queue-saved-drafts.json');
let savedDraftArchive=null;
try{savedDraftArchive=new QueueDraftArchive(savedDraftPath,config.pairBinding,await readPrivateJson(savedDraftPath));}
catch{hostLog('queue-archive','private_store_unavailable');}
const queueRetirementBusy=new Set();
function savedDraftsFor(page){
 if(!savedDraftArchive||page.blocked||page.identity!==page.url)return [];
 const threadId=/^https:\/\/chatgpt\.com\/local\/([0-9a-f-]{36})$/.exec(page.url)?.[1];
 return threadId?savedDraftArchive.visible(threadId):[];
}
async function retireFailedQueue(page){
 if(config.receiveOnly||!savedDraftArchive||queueRetirementBusy.has(page.url))return;
 const candidate=eligibleRetirement(page,receipts,savedDraftArchive.entries);
 if(!candidate||waiting.has(candidate.row.watchRequestId))return;
 queueRetirementBusy.add(page.url);
 try{
  // Reconciled acceptance must be on disk before deleting its obsolete row.
  await persistChain;
  const latest=pages.get(page.url);
  const current=eligibleRetirement(latest,receipts,savedDraftArchive.entries);
  if(latest?.documentId!==page.documentId||latest?.observedAt!==page.observedAt||
    current?.row.id!==candidate.row.id||current?.row.watchRequestId!==candidate.row.watchRequestId)return;
  const item=await savedDraftArchive.save(candidate,page.documentId);
  if(!item||!await savedDraftArchive.issue(item))return;
  reply({version:1,kind:'queue-retire',url:page.url,documentId:page.documentId,
   threadId:candidate.threadId,requestId:item.requestId,queueId:item.queueId,
   textHash:item.hash,archiveId:item.id,confirmedMessageId:item.confirmedMessageId,expiresAt:Date.now()+4000});
  reply({kind:'observe',url:page.url,documentId:page.documentId});
 }catch{hostLog('queue-archive','save_or_dispatch_failed');}
 finally{queueRetirementBusy.delete(page.url);}
}

const directory=new Map(),directoryPages=new Map(),opening=new Map();
function openChat(command){
 const fallback={requestId:command.requestId,threadId:command.threadId,opened:false};
 // Selection follows the newest history in an already observed hidden page,
 // then reads it immediately. Ordinary heartbeats remain read-only observations.
 if(config.receiveOnly&&(command.refreshVoice||command.resyncSettings))return Promise.resolve(fallback);
 const existing=pageTarget(command.threadId),live=existing&&pages.get(existing.url);
 // A prior blocked snapshot is exactly what a voice refresh needs to recheck.
 // Observing the same known document grants no sending, navigation or call
 // authority; fresh page identity and controls must still prove readiness.
 if(live&&(command.refreshVoice===true||!live.blocked&&Date.now()-live.observedAt<60000)&&command.expiresAt>Date.now()&&command.expiresAt<=Date.now()+10000){
  reply({kind:'observe',url:existing.url,documentId:live.documentId,expiresAt:command.expiresAt,
   ...(command.refreshVoice?{refreshVoice:true}:{latest:true,...(command.resyncSettings===true?{resyncSettings:true}:{}),...(command.refreshPicker?{refreshPicker:true,...(command.pickerExpiresAt!==undefined?{pickerExpiresAt:command.pickerExpiresAt}:{})}:{})})});
  return Promise.resolve({...fallback,opened:true});
 }
 // A capability check observes only its existing selected page. Never navigate,
 // scroll history, reveal menus or place a call merely to discover readiness.
 // A settings resync reloads only the page already showing this chat; it never opens or navigates one.
 if(command.refreshVoice||command.resyncSettings)return Promise.resolve(fallback);
 const dot=config.targets.find(t=>t.threadId===command.threadId&&t.dotNamespace);
 if(dot)return recoverDot(command,{...dot,url:existing.url},fallback);
 const known=directory.get(command.threadId),page=known&&(known.metadataOnly?directoryPages:pages).get(known.sourceUrl);
 if(!autoCloudChatsEnabled(config)||!known||!page||page.blocked||page.documentId!==known.documentId||
   Date.now()-known.at>=60000||command.expiresAt<=Date.now()||command.expiresAt>Date.now()+10000||opening.size>=8){
  const reason=openRefusal({threadId:command.threadId,live,known,page,autoChats:autoCloudChatsEnabled(config),now:Date.now()});
  return Promise.resolve(reason?{...fallback,reason}:fallback);
 }
 return new Promise(resolve=>{
  const timer=setTimeout(()=>{opening.delete(command.requestId);resolve(fallback);},Math.max(1,command.expiresAt-Date.now()));
  opening.set(command.requestId,{threadId:command.threadId,resolve,timer});
  reply({...command,url:`https://chatgpt.com/local/${command.threadId}`});
 });
}
// A Dot whose page stopped reporting (or reports it cannot show the Dot) is brought back by the extension instead of refused
// (recoverDot in worker.js). Reloaded or reopened, it is reported open, and the bridge then waits for its first fresh report as for
// any open. Asked to report and answering, it is judged again on that report. Anything else keeps the refusal and its reason.
const recoveries=new Map();
function recoverDot(command,target,fallback){
 const refusal=()=>{
  const reason=openRefusal({threadId:command.threadId,live:pages.get(target.url),autoChats:autoCloudChatsEnabled(config),now:Date.now()});
  return reason?{...fallback,reason}:fallback;
 };
 const reason=refusal().reason;
 if(!reason||command.expiresAt<=Date.now()||command.expiresAt>Date.now()+10000||recoveries.size>=8)return Promise.resolve(refusal());
 return new Promise(resolve=>{
  const finish=action=>{
   clearTimeout(timer);recoveries.delete(command.requestId);hostLog('dot-recover',`${reason}:${action}`);
   if(['reloaded','navigated','created','loading'].includes(action)){resolve({...fallback,opened:true});return;}
   // ChatGPT sent the page away again (signed out, offline, VPN off): say so now, not after waiting for a report. With a VPN
   // extension in Chrome, the receiver also says whether it is off or on (and then the location cannot show the Dot).
   if(action==='redirected'){resolve({...fallback,reason:'blocked'});return;}
   if(action==='vpn-off'||action==='vpn-blocked'){resolve({...fallback,reason:action});return;}
   const live=pages.get(target.url);
   if(action==='observed'&&live&&!live.blocked&&Date.now()-live.observedAt<60000&&command.expiresAt>Date.now()){
    reply({kind:'observe',url:target.url,documentId:live.documentId,expiresAt:command.expiresAt,latest:true});
    resolve({...fallback,opened:true});return;
   }
   resolve(refusal());
  };
  const timer=setTimeout(()=>finish('timeout'),Math.max(1,command.expiresAt-Date.now()));
  recoveries.set(command.requestId,finish);
  reply({version:1,kind:'recover-dot',requestId:command.requestId,url:target.url,reason,expiresAt:command.expiresAt});
 });
}
const sessionStates=new Map(),lastSnapshots=new Map();
const sessionStatusCounts=()=>[...sessionStates.values()].reduce((out,state)=>{out[state]=(out[state]??0)+1;return out;},{});
let persistChain=Promise.resolve();
function persist(){const value={pairBinding:config.pairBinding,entries:[...receipts].slice(-1024)};persistChain=persistChain.then(()=>writePrivateJson(receiptPath,value));return persistChain;}
// A delayed response still belongs to its persisted request after the timer
// expires. Keep terminal outcomes monotonic and retain pre-Send UI evidence.
function settleReceipt(receipt,result){
 if(receipt.result.outcome==='rejected'||receipt.result.outcome==='accepted'&&!isUnprovenHistoryReceipt(receipt))return receipt.result;
 if(isUnprovenHistoryReceipt(receipt)&&(result.outcome!=='accepted'||typeof result.messageId!=='string'||!result.messageId))return receipt.result;
 receipt.result={...result,...(result.verifiedSelection?{}:receipt.result.verifiedSelection?{verifiedSelection:receipt.result.verifiedSelection}:{})};
 receipt.resultAt=Date.now();return receipt.result;
}
function status(fields){const tmp=logPath+'.'+process.pid+'.tmp';writeFileSync(tmp,JSON.stringify({pid:process.pid,at:Date.now(),sessionStatusCounts:sessionStatusCounts(),directorySourceCount:directoryPages.size,directoryEntryCount:directory.size,...fields}),{mode:0o600});renameSync(tmp,logPath);}
function publishDirectory(d){
 if(!autoCloudChatsEnabled(config)||d.blocked)return;
 for(const entry of d.directory){directory.delete(entry.threadId);directory.set(entry.threadId,{sourceUrl:d.url,metadataOnly:d.kind==='directory-observation',documentId:d.documentId,at:d.observedAt});}
 while(directory.size>256)directory.delete(directory.keys().next().value);
 transport.directory(d.directory,d.observedAt,d.documentId);
}
function reply(x){const b=Buffer.from(JSON.stringify(x)),h=Buffer.alloc(4);if(b.byteLength>=900000)throw new Error('Native host message exceeds 900000-byte safety limit');h.writeUInt32LE(b.length);process.stdout.write(Buffer.concat([h,b]));}
function reconcilePageReceipts(page){
 if(page.blocked||page.observedAt>Date.now()+5000||Date.now()-page.observedAt>10000)return false;
 const target=config.targets.find(t=>(t.url??`https://chatgpt.com/local/${t.threadId}`)===page.url);
 const threadId=target?.threadId??/^https:\/\/chatgpt\.com\/local\/([0-9a-f-]{36})$/.exec(page.url)?.[1];
 if(!threadId||(target?.dotNamespace&&page.identity!==target.dotNamespace))return false;
 let changed=false;
 const queue=page.browserQueue??[];
 for(const receipt of receipts.values()){
  if(receipt.result.threadId!==threadId||receipt.result.outcome!=='uncertain'||receipt.questionItemId)continue;
  const matched=queue.filter(entry=>entry.watchRequestId===receipt.result.requestId&&
   createHash('sha256').update(JSON.stringify([threadId,entry.text])).digest('hex')===receipt.hash);
  const current=matched.length===1?matched[0]:null;
  const hint=current?{id:current.id,state:current.state}:undefined;
  const legacyPaused='The desktop queue is paused with this reply. Delivery is unconfirmed; your message is preserved. Check status will not send another copy.';
  const occupiedNotice='The desktop queue is occupied. Please check and clear it before sending another message. This reply\'s delivery is unconfirmed; your message is saved.';
  const migrateMessage=hint&&(hint.state==='blocked'||hint.state==='uncertain')&&[legacyPaused,occupiedNotice].includes(receipt.result.message);
  if(JSON.stringify(receipt.result.browserQueue)===JSON.stringify(hint)&&!migrateMessage)continue;
  const {browserQueue:_previousQueue,...rest}=receipt.result;
  receipt.result={...rest,...(hint?{browserQueue:hint}:{}),message:hint?
   (hint.state==='blocked'||hint.state==='uncertain'?'The desktop queue needs attention. Delivery is unconfirmed; your message is saved. Check the chat before sending another copy.':
    'This reply is waiting in the desktop queue. Delivery is not confirmed yet; your message is preserved. Check status will not send another copy.'):
   'This reply is no longer in the visible desktop queue. Delivery remains unconfirmed; no new copy was sent.'};
  receipt.resultAt=Date.now();changed=true;
 }
 // A Dot has no desktop queue to prove a send, so an unconfirmed Dot send (Send was clicked, then the page changed before
 // the post could be verified) is confirmed by the chat itself: exactly one user message with its exact text, newer
 // than every message that was in the chat when the send began (so loading older history can never count), within two
 // hours, and no other unconfirmed Watch send with the same text waiting. The doubt that remains, the same text typed
 // in the browser meanwhile, was accepted on 18 Nov 2026: the message is in the chat either way. Codex cloud chats keep
 // their queue and exact-result proof only; questions and sends still in flight keep their own.
 if(!target?.dotNamespace)return changed;
 const textHash=text=>createHash('sha256').update(JSON.stringify([threadId,text])).digest('hex');
 const rows=(page.turns??[]).flatMap(t=>t.role==='user'?[{id:t.id,texts:[t.reply]}]:(t.prompts??[]).map(p=>({id:p.id,texts:[p.text,p.displayText].filter(Boolean)})));
 const claimed=new Set([...receipts.values()].map(r=>r.result.messageId).filter(Boolean));
 const open=[...receipts.entries()].filter(([requestId,r])=>r.result.threadId===threadId&&r.result.outcome==='uncertain'&&
  !r.questionItemId&&!r.result.browserQueue&&Array.isArray(r.baseline)&&!waiting.has(requestId)&&
  Number.isSafeInteger(r.issuedAt)&&Date.now()-r.issuedAt<2*60*60*1000);
 const matchHash=r=>r.textOnlyHash??r.hash;
 for(const [,receipt] of open){
  const expectedHash=matchHash(receipt);
  if(open.some(([,other])=>other!==receipt&&matchHash(other)===expectedHash))continue;
  // The newest message the chat had when the send began must still be on the page, so "after it" means something.
  const anchor=rows.reduce((last,row,index)=>receipt.baseline.includes(row.id)?index:last,-1);
  if(receipt.baseline.length&&anchor<0)continue;
  const posted=rows.filter((row,index)=>index>anchor&&!receipt.baseline.includes(row.id)&&!claimed.has(row.id)&&
   row.texts.some(text=>textHash(text)===expectedHash||textHash(text.trim())===expectedHash));
  if(posted.length===0){
   // The other way round: the Dot is back (its own page, empty composer, nothing generating) and the message is not in
   // the chat after the send began. Once that has held for 20 s, at least a minute after the send, it was not
   // delivered: the Watch shows "Not sent" with Edit & resend instead of an unconfirmed message nothing can resolve.
   const healthy=!page.blocked&&page.inputReady===true&&page.generationActive!==true&&(!receipt.baseline.length||anchor>=0);
   if(!healthy){if(receipt.absentSince){delete receipt.absentSince;changed=true;}continue;}
   if(!Number.isSafeInteger(receipt.absentSince)){receipt.absentSince=page.observedAt;changed=true;continue;}
   if(page.observedAt-receipt.absentSince<20000||page.observedAt-receipt.issuedAt<60000)continue;
   const {browserQueue:_queue,...rest}=receipt.result;
   receipt.result={...rest,outcome:'rejected',notSent:true,
    message:'Your Dot is back and this message is not in its chat, so it was not sent. Nothing else was sent.'};
   receipt.resultAt=Date.now();delete receipt.absentSince;changed=true;continue;
  }
  if(posted.length!==1)continue;
  const {browserQueue:_queue,...rest}=receipt.result;
  receipt.result={...rest,outcome:'accepted',messageId:posted[0].id,message:'Your message is in the browser chat.'};
  receipt.resultAt=Date.now();delete receipt.absentSince;claimed.add(posted[0].id);changed=true;
 }
 return changed;
}
const ALLOWED_MP4_BRANDS=new Set(['isom','mp41','mp42','avc1','iso2','iso5','iso6','M4V ','qt  ']);
function hasMp4Magic(buf){
 if(buf.byteLength<16)return false;
 const boxSize=buf.readUInt32BE(0);
 if(boxSize<16||boxSize>256||boxSize>buf.byteLength)return false;
 if(buf[4]!==0x66||buf[5]!==0x74||buf[6]!==0x79||buf[7]!==0x70)return false;
 return ALLOWED_MP4_BRANDS.has(buf.toString('ascii',8,12));
}
const stagedTransfers=new Map();
function pruneStagedTransfers(){
 const now=Date.now();
 for(const [id,entry] of stagedTransfers)if(now>=entry.expiresAt)stagedTransfers.delete(id);
}
function onMediaChunk(chunk){
 pruneStagedTransfers();
 if(!chunk||typeof chunk!=='object'||chunk.kind!=='send-media-chunk')return;
 if(typeof chunk.transferId!=='string'||!/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(chunk.transferId))return;
 if(!Number.isSafeInteger(chunk.chunkIndex)||!Number.isSafeInteger(chunk.chunkCount)||chunk.chunkCount<1||chunk.chunkCount>12||chunk.chunkIndex<0||chunk.chunkIndex>=chunk.chunkCount)return;
 if(!Number.isSafeInteger(chunk.byteLength)||chunk.byteLength<1||chunk.byteLength>400000)return;
 if(typeof chunk.dataBase64!=='string'||chunk.dataBase64.length<4||chunk.dataBase64.length>533336||chunk.dataBase64.length%4!==0||!/^[A-Za-z0-9+/]+={0,2}$/.test(chunk.dataBase64))return;
 if(!Number.isSafeInteger(chunk.expiresAt)||Date.now()>=chunk.expiresAt)return;
 const target=config.targets.find(t=>t.threadId===chunk.threadId),url=target?.url??`https://chatgpt.com/local/${chunk.threadId}`,page=pages.get(url);
 const sendEnabled=target?target.sendEnabled:observers.isDynamicThread(chunk.threadId);
 if(!sendEnabled||!page||page.blocked||!page.inputReady||Date.now()-page.observedAt>60000)return;
 const decoded=Buffer.from(chunk.dataBase64,'base64');
 try{
  if(decoded.byteLength!==chunk.byteLength||decoded.toString('base64')!==chunk.dataBase64)return;
  if(chunk.chunkIndex===0){
   if(!hasMp4Magic(decoded)){stagedTransfers.delete(chunk.transferId);return;}
   stagedTransfers.clear();
   const hash=createHash('sha256');
   hash.update(decoded);
   stagedTransfers.set(chunk.transferId,{
    threadId:chunk.threadId,
    url,
    documentId:page.documentId,
    chunkCount:chunk.chunkCount,
    nextIndex:1,
    totalBytes:decoded.byteLength,
    hash,
    expiresAt:Math.min(chunk.expiresAt,Date.now()+40000),
   });
  }else{
   const entry=stagedTransfers.get(chunk.transferId);
   if(!entry||entry.threadId!==chunk.threadId||entry.documentId!==page.documentId||entry.chunkCount!==chunk.chunkCount||entry.nextIndex!==chunk.chunkIndex||entry.totalBytes+decoded.byteLength>4500000){
    stagedTransfers.delete(chunk.transferId);return;
   }
   entry.hash.update(decoded);
   entry.totalBytes+=decoded.byteLength;
   entry.nextIndex+=1;
  }
  const outbound={...chunk,url,documentId:page.documentId};
  if(Buffer.byteLength(JSON.stringify(outbound),'utf8')>=900000){stagedTransfers.delete(chunk.transferId);return;}
  reply(outbound);
 }finally{decoded.fill(0);}
}
function validAttachment(raw,expectedThreadId,expectedDocId){
 pruneStagedTransfers();
 if(!raw||typeof raw!=='object'||Array.isArray(raw))return null;
 const keys=Object.keys(raw);
 if(raw.kind==='video'&&typeof raw.stagedTransferId==='string'){
  if(keys.length!==7||keys.some(k=>!['kind','stagedTransferId','chunkCount','mimeType','filename','byteLength','sha256'].includes(k)))return null;
  if(raw.mimeType!=='video/mp4'||typeof raw.filename!=='string'||!/^watch-capture-[0-9]{8}-[0-9]{6}-[A-Za-z0-9_-]{1,12}\.mp4$/.test(raw.filename))return null;
  if(!Number.isSafeInteger(raw.chunkCount)||raw.chunkCount<1||raw.chunkCount>12)return null;
  if(!Number.isSafeInteger(raw.byteLength)||raw.byteLength<16||raw.byteLength>4500000)return null;
  if(typeof raw.sha256!=='string'||!/^[a-f0-9]{64}$/.test(raw.sha256))return null;
  const staged=stagedTransfers.get(raw.stagedTransferId);
  stagedTransfers.delete(raw.stagedTransferId);
  if(!staged||staged.threadId!==expectedThreadId||(expectedDocId&&staged.documentId!==expectedDocId)||staged.chunkCount!==raw.chunkCount||staged.nextIndex!==raw.chunkCount||staged.totalBytes!==raw.byteLength)return null;
  if(staged.hash.digest('hex')!==raw.sha256)return null;
  return {kind:'video',stagedTransferId:raw.stagedTransferId,chunkCount:raw.chunkCount,mimeType:'video/mp4',filename:raw.filename,byteLength:raw.byteLength,sha256:raw.sha256};
 }
 if(keys.length!==6||keys.some(k=>!['kind','mimeType','filename','byteLength','sha256','dataBase64'].includes(k)))return null;
 const isImage=raw.kind==='image'&&(raw.mimeType==='image/png'||raw.mimeType==='image/jpeg');
 const isVideo=raw.kind==='video'&&raw.mimeType==='video/mp4';
 if(!isImage&&!isVideo)return null;
 if(typeof raw.filename!=='string'||!/^watch-capture-[0-9]{8}-[0-9]{6}-[A-Za-z0-9_-]{1,12}\.(?:png|jpg|mp4)$/.test(raw.filename))return null;
 const expectedExt=raw.mimeType==='image/png'?'.png':raw.mimeType==='image/jpeg'?'.jpg':'.mp4';
 if(!raw.filename.endsWith(expectedExt))return null;
 const minBytes=isVideo?16:12;
 if(!Number.isSafeInteger(raw.byteLength)||raw.byteLength<minBytes||raw.byteLength>450000)return null;
 if(typeof raw.sha256!=='string'||!/^[a-f0-9]{64}$/.test(raw.sha256))return null;
 if(typeof raw.dataBase64!=='string'||raw.dataBase64.length<16||raw.dataBase64.length>600000||raw.dataBase64.length%4!==0||!/^[A-Za-z0-9+/]+={0,2}$/.test(raw.dataBase64))return null;
 const decoded=Buffer.from(raw.dataBase64,'base64');
 try{
  if(decoded.byteLength!==raw.byteLength||decoded.toString('base64')!==raw.dataBase64)return null;
  if(raw.mimeType==='image/png'){
   if(decoded.byteLength<8||decoded[0]!==0x89||decoded[1]!==0x50||decoded[2]!==0x4e||decoded[3]!==0x47||decoded[4]!==0x0d||decoded[5]!==0x0a||decoded[6]!==0x1a||decoded[7]!==0x0a)return null;
  }else if(raw.mimeType==='image/jpeg'){
   if(decoded.byteLength<3||decoded[0]!==0xff||decoded[1]!==0xd8||decoded[2]!==0xff)return null;
  }else if(!hasMp4Magic(decoded)){return null;}
  const digest=createHash('sha256').update(decoded).digest('hex');
  if(digest!==raw.sha256)return null;
  return {kind:raw.kind,mimeType:raw.mimeType,filename:raw.filename,byteLength:raw.byteLength,sha256:raw.sha256,dataBase64:raw.dataBase64};
 }finally{decoded.fill(0);}
}
async function send(command){
 const target=config.targets.find(t=>t.threadId===command.threadId),url=target?.url??`https://chatgpt.com/local/${command.threadId}`,page=pages.get(url);
 const base={requestId:command.requestId,threadId:command.threadId};
 const attMeta=command.attachment&&typeof command.attachment==='object'?{mimeType:command.attachment.mimeType??null,filename:command.attachment.filename??null,byteLength:command.attachment.byteLength??null,sha256:command.attachment.sha256??null}:null;
 const textOnlyHash=createHash('sha256').update(JSON.stringify([command.threadId,command.text])).digest('hex');
 const hash=createHash('sha256').update(JSON.stringify(command.questionItemId?[command.threadId,command.text,command.questionItemId]:attMeta?[command.threadId,command.text,attMeta]:[command.threadId,command.text])).digest('hex');let old=receipts.get(command.requestId);
 const selectionHash=createHash('sha256').update(JSON.stringify([command.model??null,command.effortIndex??null,command.selection??null])).digest('hex');
 if(old){
  const hashMatches=old.hash===hash||(command.checkOnly===true&&!command.questionItemId&&!attMeta&&old.textOnlyHash===textOnlyHash);
  if(!hashMatches)return {...base,outcome:'rejected',message:'Request identity was reused with different content.'};
  if(!command.checkOnly&&old.selectionHash&&old.selectionHash!==selectionHash)return {...base,outcome:'rejected',message:'Request identity was reused with different requested settings.'};
  // Compatibility for the installed 0.3.28 contract: this exact terminal
  // failure is emitted only before typing/clicking Send. Do not upgrade
  // generic rejection, timeout, or absence-from-history into proof of no send.
  if(old.result.outcome==='rejected'&&!old.result.notSent&&old.result.message==="Couldn't switch the cloud chat's model; nothing was sent. Your draft is kept."){
   old.result={...old.result,notSent:true};await persist();
  }
  if(page && reconcilePageReceipts(page))await persist();
  // Preserve the historical bytes, but never present text-only recovery as proof.
  if(isUnprovenHistoryReceipt(old))return {...base,outcome:'uncertain',message:'A prior send may have happened. Check the chat before retrying.',
    ...(old.result.verifiedSelection?{verifiedSelection:old.result.verifiedSelection}:{})};
  await persistChain.catch(()=>{});
  if(old)return old.result;
 }
if(command.questionItemId&&[...receipts.values()].some(r=>r.questionItemId===command.questionItemId&&!(r.result.outcome==='rejected'&&r.result.notSent)))return {...base,outcome:'uncertain',message:'An answer for this question was already dispatched. Check the chat; no second answer was sent.'};

 if(command.checkOnly)return {...base,outcome:'uncertain',message:'No browser receipt is available. Nothing was sent by this status check.'};
 let verifiedAttachment=null;
 if(command.attachment!==undefined){
  if(command.questionItemId)return {...base,outcome:'rejected',notSent:true,message:'Media attachments cannot answer prompts directly. Nothing was sent; your Watch draft is kept.'};
  verifiedAttachment=validAttachment(command.attachment,command.threadId,page?.documentId);
  if(!verifiedAttachment)return {...base,outcome:'rejected',notSent:true,message:'The media attachment failed validation. Nothing was sent; your Watch draft is kept.'};
 }
 if(page?.browserQueue?.some(entry=>entry.state==='blocked'||entry.state==='uncertain'))return {...base,outcome:'rejected',notSent:true,message:'The desktop queue is paused on an earlier reply. Your new draft is kept and nothing was sent. Review the desktop queue before continuing.'};
 const sendEnabled=target?target.sendEnabled:observers.isDynamicThread(command.threadId);
 if(!sendEnabled||!page||page.blocked||(command.questionItemId?page.question?.id!==command.questionItemId:!page.inputReady)||Date.now()-page.observedAt>60000||Date.now()>=command.expiresAt)return {...base,outcome:'rejected',message:'The browser chat is unavailable or its composer is busy.'};
 const outbound={...command,url,documentId:page.documentId,...(verifiedAttachment?{attachment:verifiedAttachment}:{})};
 if(Buffer.byteLength(JSON.stringify(outbound),'utf8')>=900000){
  return {...base,outcome:'rejected',notSent:true,message:'The image attachment exceeds Chrome native messaging limits. Nothing was sent; your Watch draft is kept.'};
 }
 const uncertain={...base,outcome:'uncertain',message:'A prior send may have happened. Check the chat before retrying.'};
 const baseline=page.turns.flatMap(t=>t.role==='user'?[t.id]:(t.prompts||[]).map(p=>p.id));
 const receipt={hash,...(attMeta?{textOnlyHash}:{}),selectionHash,...(command.questionItemId?{questionItemId:command.questionItemId}:{}),baseline,result:uncertain,issuedAt:Date.now(),requestedSelection:command.selection??{...(command.model!==undefined?{model:command.model}:{}),...(command.effortIndex!==undefined?{effortIndex:command.effortIndex}:{})}};
 receipts.set(command.requestId,receipt);await persist();
 const result=await new Promise(resolve=>{
  const timer=setTimeout(()=>{waiting.delete(command.requestId);resolve(uncertain);},Math.max(1,command.expiresAt-Date.now()+500));
  waiting.set(command.requestId,{resolve,timer,threadId:command.threadId});
  reply(outbound);
 });
 const settled=settleReceipt(receipt,result);await persist();return settled;
}
// The bridge claims feedback durably before dispatch. This helper additionally
// shares duplicate in-process commands and never replays them after socket loss.
const feedbackRequests=new Map(),feedbackWaiting=new Map();
function feedback(command){
 const {requestId,threadId,turnId,itemId,rating}=command,base={requestId,threadId,turnId,itemId,rating};
 const hash=createHash('sha256').update(JSON.stringify([threadId,turnId,itemId,command.browserItemId,rating])).digest('hex');
 const previous=feedbackRequests.get(requestId);
 if(previous)return previous.hash===hash?previous.task:Promise.resolve({...base,outcome:'rejected',message:'Feedback request identity was reused with different content.'});
 const target=config.targets.find(t=>t.threadId===threadId),url=target?.url??`https://chatgpt.com/local/${threadId}`,page=pages.get(url);
 const message=lastSnapshots.get(threadId)?.messages.find(m=>m.id===command.browserItemId&&m.turnId===turnId&&m.role==='assistant'&&m.phase==='final_answer');
 if(!(target?target.sendEnabled:observers.isDynamicThread(threadId))||target?.dotNamespace||!page||page.blocked||!message||
   command.browserItemId!==`browser:${turnId}`||page.identity!==url||Date.now()-page.observedAt>=60000||
   command.expiresAt<=Date.now()||command.expiresAt>Date.now()+15000||feedbackRequests.size>=1024)
  return Promise.resolve({...base,outcome:'rejected',message:'The exact browser response is unavailable. Refresh the chat before rating it.'});
 const task=new Promise(resolve=>{
  const timer=setTimeout(()=>{feedbackWaiting.delete(requestId);resolve({...base,outcome:'uncertain',message:'Feedback acknowledgement timed out. No automatic retry was sent.'});},Math.max(1,command.expiresAt-Date.now()+500));
  feedbackWaiting.set(requestId,{base,resolve,timer});
  reply({...command,url,documentId:page.documentId,responseHash:createHash('sha256').update(message.text).digest('hex')});
 });
 feedbackRequests.set(requestId,{hash,task});return task;
}
const transport=new DesktopCloudTransport(config,desktopCloudSocketPath(desktopCloudConfigPath()),(event,fields)=>{
 process.stderr.write(JSON.stringify({event,at:Date.now(),...fields})+'\n');
},send,command=>{
 const target=voiceTarget(command.threadId),page=target&&pages.get(target.url);
 if(!target||!page||page.blocked||Date.now()-page.observedAt>60000||Date.now()>=command.expiresAt){
  transport.voiceEvent({callId:command.callId,threadId:command.threadId,state:'failed'});return;
 }
 reply({...command,url:target.url,documentId:page.documentId});
},()=>reply({kind:'native-voice-lost'}),openChat,feedback,onMediaChunk);
// Config targets plus, unless autoCloudChats is false, one observer per open chatgpt.com/local/<uuid> tab (max 8).
const observers=new BrowserCloudObservers(config.targets,autoCloudChatsEnabled(config),(s,t)=>{if(config.receiveOnly)s={...s,inputReady:false,nativeVoice:false,nativeVoiceReadiness:'unavailable'};lastSnapshots.set(s.threadId,s);if(lastSnapshots.size>32)lastSnapshots.delete(lastSnapshots.keys().next().value);sessionStates.set(s.threadId,s.status);if(sessionStates.size>32)sessionStates.delete(sessionStates.keys().next().value);transport.snapshot(s,t);},e=>transport.terminal(e),url=>pages.delete(url));
transport.start();let input=Buffer.alloc(0);
// Native-clock observations are not subject to hidden page timer throttling.
const heartbeat=setInterval(()=>reply({kind:'observe'}),10000);heartbeat.unref();
// Keeps each configured Dot reachable without waiting for the Watch to ask: while its page is missing, silent or cannot show the Dot,
// the extension is asked to bring it back (through chatgpt.com/dots/; recoverDot in worker.js). The extension never does that while
// the VPN extension is off, and never touches a tab in a call or playing audio. The first check waits for open pages to report after
// the host starts; tries that keep failing back off from 30 s to 10 min, and a Dot that reports again starts over.
const DOT_KEEP_FIRST_MS=15000,DOT_KEEP_MIN_MS=30000,DOT_KEEP_MAX_MS=600000,dotKeep=new Map(),hostStartedAt=Date.now();
let dotKeepCount=0;
function keepDotsReachable(){
 if(Date.now()-hostStartedAt<DOT_KEEP_FIRST_MS||recoveries.size)return;
 for(const target of config.targets){
  if(!target.dotNamespace||!target.url)continue;
  const reason=openRefusal({threadId:target.threadId,live:pages.get(target.url),autoChats:false,now:Date.now()});
  if(!reason){dotKeep.delete(target.threadId);continue;}
  const state=dotKeep.get(target.threadId)??{next:0,delay:DOT_KEEP_MIN_MS};
  if(Date.now()<state.next)continue;
  dotKeep.set(target.threadId,{next:Date.now()+state.delay,delay:Math.min(state.delay*2,DOT_KEEP_MAX_MS)});
  const requestId=`keep-${hostStartedAt.toString(36)}-${++dotKeepCount}`;
  void recoverDot({threadId:target.threadId,requestId,expiresAt:Date.now()+9000},target,{requestId,threadId:target.threadId,opened:false});
  return; // one Dot at a time
 }
}
const dotKeeper=setInterval(keepDotsReachable,5000);dotKeeper.unref();
process.stdin.on('data',b=>{
 input=Buffer.concat([input,b]);
 while(input.length>=4){const n=input.readUInt32LE(0);if(n>1000000)process.exit(3);if(input.length<n+4)return;
  if(n>240000){input=input.subarray(4+n);hostLog('frame','oversized_frame');status({status:'ignored_observation'});reply({status:'ignored'});continue;}
  let raw;
  try{raw=JSON.parse(input.subarray(4,4+n));}catch{hostLog('frame','invalid_json');status({status:'invalid_frame'});transport.reset();process.exit(4);}
  input=input.subarray(4+n);
  try{
   if(raw?.kind==='dot-route-diagnostic'){
    if(validDotRouteDiagnostic(raw,manifest)){
     const target=join(homedir(),'.agentic-wear','dot-route-diagnostic.json');
     const tmp=target+'.tmp';
     writeFileSync(tmp,JSON.stringify({receiverVersion:manifest.version,pid:process.pid,...raw}),{mode:0o600});renameSync(tmp,target);
    }
    continue;
   }
   if(raw?.kind==='receiver-diagnostic'){
    if(raw.code==='dot-hook'&&typeof raw.hookVersion==='string'&&/^(?:\d{1,3}\.\d{1,3}\.\d{1,3}|unreported)$/.test(raw.hookVersion))
     hostLog('dot-hook',raw.hookVersion);
    continue;
   }
   if(raw?.kind==='directory-observation'){
    if(!autoCloudChatsEnabled(config))continue;
    const parsed=browserDirectoryObservationSchema.safeParse(raw);
    if(!parsed.success||parsed.data.observedAt>Date.now()+5000||Date.now()-parsed.data.observedAt>=60000)continue;
    const d=parsed.data;
    directoryPages.set(d.url,{url:d.url,documentId:d.documentId,blocked:d.blocked,observedAt:d.observedAt});
    publishDirectory(d);
    status({status:transport.connected?'directoryReady':'bridgeDisconnected',bridgeConnected:transport.connected,observedAt:d.observedAt});
    reply({status:transport.connected?'ready':'bridgeDisconnected'});continue;
   }
   if(raw?.version===1&&raw.kind==='page-retired'){
    const page=pages.get(raw.url);
    if(!page||page.documentId!==raw.documentId)continue;
    pages.delete(raw.url);
    const threadId=/^https:\/\/chatgpt\.com\/local\/([0-9a-f-]{36})$/.exec(raw.url)?.[1];
    const previous=threadId&&lastSnapshots.get(threadId);
    if(previous){
     const snapshot={...previous,status:'notLoaded',historyLoading:true,inputReady:false,nativeVoice:false,statusSourceId:raw.documentId};
     lastSnapshots.set(threadId,snapshot);sessionStates.set(threadId,'notLoaded');transport.snapshot(snapshot,Date.now());
    }
    continue;
   }
   // Why the extension ignored a Dot page's report (closed set, no page content): logged once per reason for diagnosis.
   if(raw?.kind==='dot-drop'){
    if(['url-mismatch','too-large','receiver-tab','duplicate'].includes(raw.reason))hostLog('dot-drop',`${raw.reason}:${raw.pinned===true?'pinned':'unpinned'}:${raw.visible===true?'visible':'hidden'}`);
    continue;
   }
   if(raw?.kind==='dot-recover-result'){
    const finish=typeof raw.requestId==='string'&&recoveries.get(raw.requestId);
    if(finish)finish(['observed','reloaded','navigated','created','loading','redirected','vpn-off','vpn-blocked'].includes(raw.action)?raw.action:'refused');continue;
   }
   if(raw?.kind==='open-result'){
    const parsed=cloudOpenResultSchema.safeParse(raw.result);
    if(!parsed.success)continue;
    const result=parsed.data,pending=opening.get(result.requestId);
    if(pending&&pending.threadId===result.threadId){clearTimeout(pending.timer);opening.delete(result.requestId);pending.resolve(result);}continue;
   }
   if(raw?.kind==='native-voice-event'){
    const target=voiceTarget(raw.event?.threadId,raw.url),page=pages.get(raw.url);
    if(!target||!page||raw.documentId!==page.documentId||raw.identity!==(target.dotNamespace??target.url))continue;
    const parsed=nativeVoiceEventSchema.safeParse({...raw.event,threadId:target.threadId});
    if(parsed.success)transport.voiceEvent(parsed.data);
    else hostLog('native-voice',issueSummary(parsed.error));
    continue;
   }
   if(raw?.kind==='queue-retire-result'){
    if(!savedDraftArchive||raw.removed!==true)continue;
    void savedDraftArchive.acknowledge(raw).then(done=>{
      if(done)reply({kind:'observe',url:`https://chatgpt.com/local/${raw.threadId}`,documentId:raw.documentId});
    }).catch(()=>hostLog('queue-archive','ack_failed'));
    continue;
   }
   if(raw?.kind==='feedback-result'){
    const parsed=cloudFeedbackResultSchema.safeParse(raw.result);
    if(!parsed.success){hostLog('feedback-result',issueSummary(parsed.error));continue;}
    const result=parsed.data,pending=feedbackWaiting.get(result.requestId);
    if(pending&&['threadId','turnId','itemId','rating'].every(key=>result[key]===pending.base[key])){
     clearTimeout(pending.timer);feedbackWaiting.delete(result.requestId);pending.resolve(result);
    }continue;
   }
   if(raw?.kind==='send-result'){
    const parsed=cloudSendResultSchema.safeParse(raw.result);
    if(!parsed.success){hostLog('send-result',issueSummary(parsed.error));continue;}
    const result=parsed.data,pending=waiting.get(result.requestId);
    const receipt=receipts.get(result.requestId);
    if(!receipt||receipt.result.threadId!==result.threadId)continue;
    // Trace only bounded codes for the exact in-flight Dot request. A short
    // one-way request fingerprint permits correlation without storing text.
    const d=raw.diagnostic;
    if(pending&&pending.threadId===result.threadId&&result.threadId.startsWith('dot:')&&d&&
      /^\d{1,3}\.\d{1,3}\.\d{1,3}$/.test(d.hookVersion||'')&&
      /^(posted|deadline|retired|navigating|url-changed|blocked-page|intervened|desktop-submitted|handoff|ambiguous-post|ambiguous-queue|identity-(selection-changed|rows-conflict|rows-foreign|rows-anchor-lost|rows-multiple|rows-role|rows-text|rows-pending|rows-pending-first|rows-pending-second|profile-conflict|profile-missing|rows-missing))$/.test(d.reason||'')&&
      /^(none|keydown|other-submit|desktop-interaction|(beforeinput|input|paste|drop)-(trusted|synthetic)-(filled|empty)-(click|later))$/.test(d.interference||'')){
     const requestHash=createHash('sha256').update(result.requestId).digest('hex').slice(0,12);
     hostLog('dot-send',`${requestHash}:${d.hookVersion}:${d.reason}:${d.interference}`);
    }
    const previous=receipt.result;
    const settled=settleReceipt(receipt,result);
    if(settled!==previous)void persist().catch(()=>hostLog('receipt','persist_failed'));
    if(pending&&pending.threadId===result.threadId){clearTimeout(pending.timer);waiting.delete(result.requestId);pending.resolve(settled);}continue;
   }
   // A bad observation is never fatal: drop optional model fields and retry, else ignore it.
   let parsed=browserObservationSchema.safeParse(raw);
   if(!parsed.success){
    hostLog('observation',issueSummary(parsed.error));
    if(raw&&typeof raw==='object'){
     const stripped={...raw};for(const key of OPTIONAL_MODEL_FIELDS)delete stripped[key];
     parsed=browserObservationSchema.safeParse(stripped);
     if(!parsed.success)hostLog('observation-stripped',issueSummary(parsed.error));
    }
    if(!parsed.success){status({status:'ignored_observation'});reply({status:'ignored'});continue;}
   }
   const d=parsed.data,observer=observers.resolve(d);
   if(!observer){status({status:'ignored_observation'});reply({status:'ignored'});continue;}
   if(reconcilePageReceipts(d))void persist().catch(()=>hostLog('receipt','persist_failed'));
   for(const [requestId,receipt] of receipts){if(receipt.result.outcome==='accepted'&&!isUnprovenHistoryReceipt(receipt)&&receipt.result.messageId){observer.linkRequest(receipt.result.messageId,requestId);if(receipt.result.nativeTurnId)observer.linkRequest(receipt.result.nativeTurnId,requestId);}}
   let result;
   try{result=observer.accept(d,savedDraftsFor(d));}
   catch(error){hostLog('accept',String(error?.message??'error').slice(0,80));status({status:'ignored_observation'});reply({status:'ignored'});continue;}
   pages.set(d.url,d);
   if(d.browserQueue?.length)void retireFailedQueue(d);
   if(autoCloudChatsEnabled(config)&&d.directory&&!d.blocked&&/^https:\/\/chatgpt\.com\/local\//.test(d.url)){
    publishDirectory(d);
   }
   const hostStatus=transport.connected?(d.blocked?'blocked':'ready'):'bridgeDisconnected';
   status({status:hostStatus,bridgeConnected:transport.connected,...result,observedAt:d.observedAt,visibility:d.visibility,extractionMs:d.extractionMs,
    pages:[...pages].map(([url,p])=>({url,documentId:p.documentId,blocked:p.blocked,inputReady:p.inputReady,nativeVoice:p.nativeVoice===true,observedAt:p.observedAt,messages:p.turns.length,userMessages:p.turns.reduce((n,t)=>n+(t.role==='user'?1:(t.prompts?.length||0)),0),browserQueueCount:p.browserQueue?.length??0,browserQueueStates:(p.browserQueue??[]).reduce((counts,item)=>{counts[item.state]=(counts[item.state]??0)+1;return counts;},{}),lastTurnId:p.turns.at(-1)?.id,model:p.model??null,effort:p.effort??null,efforts:p.efforts??[]})),rssBytes:process.memoryUsage().rss});reply({status:hostStatus});
  }catch(error){hostLog('handler',String(error?.message??'error').slice(0,80));status({status:'ignored_observation'});}
 }
});
process.stdin.on('end',()=>{transport.close();process.exit(0);});
