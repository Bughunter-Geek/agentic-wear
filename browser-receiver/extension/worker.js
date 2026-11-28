// Diagnostic routes are exact manifest entries, never added to chat/voice owners.
const diagnosticRoutes=chrome.runtime.getManifest?.().content_scripts?.find(x=>x.js?.includes('dot-route-diagnostic.js'))?.matches??[];
const isDiagnosticRoute=url=>diagnosticRoutes.includes(url);
const diagnosticFrames=new Map();
const DOT_URL='https://chatgpt.com/dots/home';
const supportedDotRoutes=chrome.runtime.getManifest?.().content_scripts?.find(x=>x.js?.includes('content.js'))?.matches??[DOT_URL];
const matchesDotRoute=(route,url)=>route===url||(typeof route==='string'&&route.endsWith('/*')&&url.startsWith(route.slice(0,-1)));
const isDotUrl=url=>typeof url==='string'&&supportedDotRoutes.some(route=>matchesDotRoute(route,url))&&/^https:\/\/chatgpt\.com\/dots\/(?:home|[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}~[a-f0-9]{32})$/.test(url);
const HOME_URL='https://chatgpt.com/';
const LOCAL_URL=/^https:\/\/chatgpt\.com\/local\/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;
const isTarget=url=>typeof url==='string'&&(isDotUrl(url)||LOCAL_URL.test(url));
const isDirectoryPage=url=>url===HOME_URL||url===DOT_URL;
const isReceiverPage=url=>url===HOME_URL||isTarget(url);
let native,hostStatus='offline';
const owners=new Map(),protectedTabs=new Set();
const directoryOwners=new Map();
const directory=new Map(),opening=new Map(),openedRequests=new Map();
const historyPulses=new Map();
const voiceMutes=new Map(),voiceMuteQueues=new Map();
const pendingVoiceStarts=new Set();
let startupRestore,lastRememberedLocal;
// Only tabs created by this receiver are eligible for reuse. A personal tab,
// Dot page, draft, pending send or call never becomes an eviction candidate.
const receiverTabs=new Map(),receiverNavigations=new Map(),textTabsInFlight=new Set(),mediaQueues=new Map();
let receiverQueue=Promise.resolve();
const receiverLoaded=(async()=>{
 try{
  const saved=await chrome.storage?.session?.get('receiverTabs');
  for(const entry of saved?.receiverTabs||[])if(Number.isInteger(entry.tabId)&&LOCAL_URL.test(entry.url)&&receiverTabs.size<2)
   receiverTabs.set(entry.tabId,entry.url);
 }catch{}
})();
function saveReceiverTabs(){
 const task=chrome.storage?.session?.set({receiverTabs:[...receiverTabs].map(([tabId,url])=>({tabId,url}))});
 task?.catch(()=>{});
}
function tabLeased(id){return textTabsInFlight.has(id)||[...voiceMutes.values(),...pendingVoiceStarts].some(lease=>lease.tabId===id);}
async function selectReceiverTab(url,expiresAt){
 await receiverLoaded;
 const tabs=await chrome.tabs.query({});
 const existing=tabs.find(tab=>!tab.incognito&&(tab.url===url||tab.pendingUrl===url));
 if(existing)return existing;
 for(const [id,expected] of receiverTabs){
  const tab=tabs.find(candidate=>candidate.id===id);
  if(!tab||tab.incognito||(!receiverNavigations.has(id)&&tab.url!==expected&&tab.pendingUrl!==expected))receiverTabs.delete(id);
 }
 for(const [id,expected] of receiverTabs){
  const tab=tabs.find(candidate=>candidate.id===id),owner=owners.get(expected);
  if(!tab||tab.active||tab.pendingUrl&&tab.pendingUrl!==tab.url||!owner||owner.tabId!==id||tabLeased(id))continue;
  if(Date.now()>=expiresAt)return null;
  receiverNavigations.set(id,url);
  try{
   const result=await chrome.tabs.sendMessage(id,{kind:'navigate-receiver',url:expected,documentId:owner.documentId,targetUrl:url,expiresAt},{frameId:0});
   if(result?.navigated===true&&result.documentId===owner.documentId){
    // A router click can be refused. Keep ownership of the source until Chrome
    // confirms the destination, so a no-op cannot orphan a receiver tab.
    const deadline=Math.min(expiresAt,Date.now()+2000);
    do{
     const current=await chrome.tabs.get(id);
     if(current?.url===url||current?.pendingUrl===url){receiverTabs.set(id,url);saveReceiverTabs();return {id,pendingUrl:url};}
     await new Promise(resolve=>setTimeout(resolve,50));
    }while(Date.now()<deadline);
   }
  }catch{}finally{receiverNavigations.delete(id);}
 }
 saveReceiverTabs();
 if(receiverTabs.size>=2||Date.now()>=expiresAt)return null;
 const tab=await chrome.tabs.create({url,active:false});
 if(!Number.isInteger(tab.id))return null;
 receiverTabs.set(tab.id,url);saveReceiverTabs();return {id:tab.id,pendingUrl:url};
}
function validDotSelection(value){return value&&typeof value.namespace==='string'&&/^[a-f0-9]{32}$/.test(value.namespace)&&typeof value.profileLabel==='string'&&value.profileLabel.length>0&&value.profileLabel.length<=200;}
// Browser startup only: worker wakes/reloads and closing a tab must never reopen
// pages or start calls. Existing/loading tabs win; native identity checks remain.
function restoreStartupTabs(){
 if(startupRestore)return startupRestore;
 startupRestore=(async()=>{
  if(!chrome.storage?.local)return;
  const saved=await chrome.storage.local.get(['dotSelection','receiverLastLocalUrl']);
  const targets=[];
  if(validDotSelection(saved.dotSelection))targets.push(DOT_URL);
  if(typeof saved.receiverLastLocalUrl==='string'&&LOCAL_URL.test(saved.receiverLastLocalUrl))targets.push(saved.receiverLastLocalUrl);
  for(const url of targets){
   // Recheck both browser restore progress and selection immediately before create.
   const current=await chrome.storage.local.get(['dotSelection','receiverLastLocalUrl']);
   if(url===DOT_URL?(!validDotSelection(current.dotSelection)||current.dotSelection.namespace!==saved.dotSelection.namespace):current.receiverLastLocalUrl!==url)continue;
   if(url===DOT_URL)try{connect();}catch{}
   const tabs=await chrome.tabs.query({});
   if(tabs.some(tab=>!tab.incognito&&(tab.url===url||tab.pendingUrl===url||url===DOT_URL&&(isDotUrl(tab.url)||isDotUrl(tab.pendingUrl)))))continue;
   if(LOCAL_URL.test(url)){
    const task=receiverQueue.then(()=>selectReceiverTab(url,Date.now()+5000));
    receiverQueue=task.then(()=>undefined,()=>undefined);await task;
   }else await chrome.tabs.create({url,active:false});
  }
 })().catch(()=>{console.warn('Agentic Wear could not restore its configured page at browser startup.');});
 return startupRestore;
}
function rememberVisibleLocal(message,sender){
 if(sender.tab?.incognito||message.visibility!=='visible'||message.blocked===true||!LOCAL_URL.test(sender.url)||lastRememberedLocal===sender.url||!chrome.storage?.local)return;
 lastRememberedLocal=sender.url;
 chrome.storage.local.set({receiverLastLocalUrl:sender.url}).catch(()=>{if(lastRememberedLocal===sender.url)lastRememberedLocal=undefined;});
}
// Serialize mute changes per tab: an old asynchronous restore must finish
// before a new lease captures and applies its browser-audio mute state.
function withVoiceTab(tabId,operation){
 const previous=voiceMuteQueues.get(tabId)||Promise.resolve();
 const result=previous.then(operation,operation);
 let tail;
 const cleanup=()=>{if(voiceMuteQueues.get(tabId)===tail)voiceMuteQueues.delete(tabId);};
 tail=result.then(cleanup,cleanup);voiceMuteQueues.set(tabId,tail);return result;
}
async function acquireVoiceMute(callId,owner){
 return withVoiceTab(owner.tabId,async()=>{
  const tab=await chrome.tabs.get(owner.tabId);
  const existing=[...voiceMutes.values()].find(lease=>lease.tabId===owner.tabId);
  voiceMutes.set(callId,{tabId:owner.tabId,documentId:owner.documentId,
   wasMuted:existing?existing.wasMuted:tab.mutedInfo?.muted===true});
  if(!tab.mutedInfo?.muted)await chrome.tabs.update(owner.tabId,{muted:true});
 });
}
async function restoreVoiceMute(callId){
 const lease=voiceMutes.get(callId);if(!lease)return;
 try{await withVoiceTab(lease.tabId,async()=>{
  if(voiceMutes.get(callId)!==lease)return;
  voiceMutes.delete(callId);
  if(lease.wasMuted||[...voiceMutes.values()].some(other=>other.tabId===lease.tabId))return;
  const tab=await chrome.tabs.get(lease.tabId);
  if(tab.mutedInfo?.reason==='extension'&&tab.mutedInfo?.extensionId===chrome.runtime.id)
   await chrome.tabs.update(lease.tabId,{muted:false});
 });}catch{}
}
async function voiceCommand(message,port){
 const owner=owners.get(message.url),fail={version:1,kind:'native-voice-event',url:message.url,documentId:message.documentId,
  identity:owner?.identity,event:{callId:message.callId,threadId:message.threadId,state:'failed'}};
 if(!owner||owner.documentId!==message.documentId||!isTarget(message.url)||Date.now()>=message.expiresAt){if((message.action==='start'||message.action==='prepare'))console.warn('Agentic Wear voice startup refused: routing-mismatch');port.postMessage(fail);return;}
 const pending=(message.action==='start'||message.action==='prepare')?{tabId:owner.tabId}:null;
 if(pending)pendingVoiceStarts.add(pending);
 try{
  if((message.action==='start'||message.action==='prepare')){
   const check=await chrome.tabs.sendMessage(owner.tabId,{kind:'native-voice-check'},{frameId:0});
   if(!check?.ready){console.warn('Agentic Wear voice startup refused: page-not-ready');port.postMessage(fail);return;}
   await acquireVoiceMute(message.callId,owner);
  }
  const accepted=await chrome.tabs.sendMessage(owner.tabId,message,{frameId:0});
  if(accepted!==true&&(message.action==='start'||message.action==='prepare')){console.warn('Agentic Wear voice startup refused: page-declined');port.postMessage(fail);await restoreVoiceMute(message.callId);}
  if(message.action==='stop')await restoreVoiceMute(message.callId);
 }catch{if((message.action==='start'||message.action==='prepare'))console.warn('Agentic Wear voice startup refused: content-message-failed');port.postMessage(fail);await restoreVoiceMute(message.callId);}
 finally{if(pending)pendingVoiceStarts.delete(pending);}
}
function voiceLost(){
 for(const owner of owners.values())chrome.tabs.sendMessage(owner.tabId,{kind:'native-voice-lost'},{frameId:0}).catch(()=>{});
 for(const callId of voiceMutes.keys())void restoreVoiceMute(callId);
}
function release(id){
 mediaQueues.delete(id);
 let releasedDot=false;
 for(const map of [owners,directoryOwners])for(const [url,owner] of map)if(owner.tabId===id){
  if(map===owners&&native)try{native.postMessage({version:1,kind:'page-retired',url,documentId:owner.documentId});}catch{}
  if(map===owners&&isDotUrl(url))releasedDot=true;
  map.delete(url);
 }
 if(releasedDot)void refreshActionBadge();
}
function rememberDirectory(message,sender){
 if(sender.tab.incognito||message.blocked||!(isDirectoryPage(sender.url)||LOCAL_URL.test(sender.url))||!Array.isArray(message.directory)||message.directory.length>64)return;
 const at=message.observedAt;
 if(!Number.isSafeInteger(at)||at>Date.now()+5000||Date.now()-at>10000)return;
 for(const entry of message.directory){
  const url=`https://chatgpt.com/local/${entry.threadId}`;
  if(!LOCAL_URL.test(url)||typeof entry.title!=='string'||!entry.title.trim()||entry.title.length>200||typeof entry.working!=='boolean')continue;
  directory.delete(url);directory.set(url,{sourceUrl:sender.url,metadataOnly:message.kind==='directory-observation',tabId:sender.tab.id,documentId:message.documentId,at});
 }
 while(directory.size>256)directory.delete(directory.keys().next().value);
}
// A hidden page's chained timers may be delayed for a minute. The native-
// connected worker drives only this explicit, document-bound14s read lease.
// Pulses observe; they never renew the content lease, focus/reload, or call/send.
function startHistoryPulse(command,owner){
 if(command.latest!==true||!owner||command.documentId!==owner.documentId)return;
 const url=command.url;
 const previous=historyPulses.get(url);if(previous)clearTimeout(previous.timer);
 const pulse={owner,until:Math.min(Date.now()+14000,command.expiresAt+10000),timer:null};
 const stop=()=>{if(historyPulses.get(url)===pulse){clearTimeout(pulse.timer);historyPulses.delete(url);}};
 const schedule=()=>{pulse.timer=setTimeout(tick,700);pulse.timer?.unref?.();};
 function tick(){
  const current=owners.get(url);
  if(historyPulses.get(url)!==pulse)return;
  if(!native||current?.tabId!==owner.tabId||current?.documentId!==owner.documentId){stop();return;}
  chrome.tabs.sendMessage(owner.tabId,{kind:'observe',url,documentId:owner.documentId},{frameId:0}).catch(stop);
  if(Date.now()>=pulse.until){stop();return;}
  schedule();
 }
 historyPulses.set(url,pulse);schedule();
}
function observationCommand(message,owner){
 const command={kind:'observe',url:message.url,documentId:owner.documentId};
 if(message.refreshVoice===true&&isTarget(message.url)&&Number.isSafeInteger(message.expiresAt)&&
   message.expiresAt>Date.now()&&message.expiresAt<=Date.now()+10000){command.refreshVoice=true;command.expiresAt=message.expiresAt;return command;}
 if(message.latest===true&&(LOCAL_URL.test(message.url)||isDotUrl(message.url))&&Number.isSafeInteger(message.expiresAt)&&
   message.expiresAt>Date.now()&&message.expiresAt<=Date.now()+10000){
  command.latest=true;command.expiresAt=message.expiresAt;
  if(message.resyncSettings===true&&LOCAL_URL.test(message.url))command.resyncSettings=true;
  const pickerExpiry=message.pickerExpiresAt;
  if(message.refreshPicker===true&&(pickerExpiry===undefined||Number.isSafeInteger(pickerExpiry)&&pickerExpiry>=message.expiresAt&&pickerExpiry>Date.now()&&pickerExpiry<=Date.now()+14000)){
   command.refreshPicker=true;if(pickerExpiry!==undefined)command.pickerExpiresAt=pickerExpiry;
  }
 }
 return command;
}
async function openCloudChat(message,port){
 const result={requestId:message.requestId,threadId:message.threadId,opened:false};
 const answer=opened=>port.postMessage({kind:'open-result',result:{...result,opened}});
 const url=`https://chatgpt.com/local/${message.threadId}`;
 if(message.version!==1||typeof message.requestId!=='string'||!/^[A-Za-z0-9_.:-]{1,128}$/.test(message.requestId)||
   message.url!==url||!LOCAL_URL.test(url)||!Number.isSafeInteger(message.expiresAt)||message.expiresAt<=Date.now()||message.expiresAt>Date.now()+10000){answer(false);return;}
 const prior=openedRequests.get(message.requestId);
 if(prior){answer(prior.url===url&&prior.opened);return;}
 let task=opening.get(url);
 if(!task){
  task=receiverQueue.then(async()=>{
   const known=directory.get(url),sourceOwners=known?.metadataOnly?directoryOwners:owners,owner=known&&sourceOwners.get(known.sourceUrl);
   if(!known||Date.now()-known.at>=60000||!owner||owner.tabId!==known.tabId||owner.documentId!==known.documentId)return false;
   const source=await chrome.tabs.get(known.tabId);
   if(source?.incognito||source?.url!==known.sourceUrl)return false;
   const current=sourceOwners.get(known.sourceUrl);
   if(message.expiresAt<=Date.now()||current?.tabId!==known.tabId||current?.documentId!==known.documentId)return false;
   const existing=await selectReceiverTab(url,message.expiresAt);
   if(!existing)return false;
   if(existing.url===url){
    const pageOwner=owners.get(url);
    const observe=pageOwner?.tabId===existing.id?observationCommand({...message,latest:true},pageOwner):{kind:'observe'};
    await chrome.tabs.sendMessage(existing.id,observe,{frameId:0}).catch(()=>{});
    if(observe.latest===true)startHistoryPulse(observe,pageOwner);
   }
   return true;
  }).catch(()=>false);
  receiverQueue=task.then(()=>undefined,()=>undefined);
  opening.set(url,task);
 }
 const opened=await task;
 if(opening.get(url)===task)opening.delete(url);
 openedRequests.set(message.requestId,{url,opened});while(openedRequests.size>256)openedRequests.delete(openedRequests.keys().next().value);
 answer(opened);
}
// The Watch asked for a Dot whose page has stopped reporting: Chrome went offline, a
// VPN drop sent ChatGPT elsewhere, or the tab froze. Bring it back instead of refusing:
// a quiet page is first asked to report; one that still does not, or that reports it
// cannot show the Dot, is reloaded; the tab the Dot was redirected out of goes back to
// it; with no Dot tab left, one opens in the background. A tab in a call, playing
// audio or in front of the user is never touched, and a page brought back by a reload
// or navigation is given 20s to load before anything is done to it again.
const DOT_RECOVERY_MS=20000,dotRecoveries=new Map(),tabReports=new Map(); // tab id → reports accepted from it
const tabBlocked=new Map(); // Dot tab id → whether its latest report said it cannot show the Dot
const recoveryTabs=new Set(); // background tabs this receiver opened to bring a Dot back (reused, never multiplied)
let recoveryTabsLoaded;
function loadRecoveryTabs(){
 recoveryTabsLoaded??=(async()=>{try{const saved=await chrome.storage?.local?.get('recoveryTabs');for(const id of saved?.recoveryTabs||[])if(Number.isInteger(id))recoveryTabs.add(id);}catch{}})();
 return recoveryTabsLoaded;
}
function saveRecoveryTabs(){try{chrome.storage?.local?.set({recoveryTabs:[...recoveryTabs]})?.catch(()=>{});}catch{}}
// Which tabs were the Dot's is kept in local storage so an extension reload does not forget them; tab ids start over when
// Chrome starts, so that memory is dropped then.
function forgetDotTabs(){
 rememberedDotTab=undefined;rememberedPinnedTab=undefined;recoveryTabs.clear();recoveryTabsLoaded=Promise.resolve();
 try{chrome.storage?.local?.remove?.(['dotTab','pinnedDotTab','recoveryTabs'])?.catch?.(()=>{});}catch{}
}
let rememberedDotTab;
function rememberDotTab(tabId,url){
 if(rememberedDotTab?.tabId===tabId&&rememberedDotTab?.url===url)return;
 rememberedDotTab={tabId,url};
 try{chrome.storage?.local?.set({dotTab:rememberedDotTab})?.catch(()=>{});}catch{}
}
// A pinned tab that showed the Dot is the user's own tab for it: it is the one brought back, the one kept, and never closed.
let rememberedPinnedTab;
function rememberPinnedDotTab(tabId,url){
 if(rememberedPinnedTab?.tabId===tabId&&rememberedPinnedTab?.url===url)return false;
 rememberedPinnedTab={tabId,url};
 try{chrome.storage?.local?.set({pinnedDotTab:rememberedPinnedTab})?.catch(()=>{});}catch{}
 return true;
}
async function pinnedDotTab(){
 if(rememberedPinnedTab)return rememberedPinnedTab;
 try{const saved=await chrome.storage?.local?.get('pinnedDotTab');if(Number.isInteger(saved?.pinnedDotTab?.tabId)&&isDotUrl(saved.pinnedDotTab.url))return rememberedPinnedTab=saved.pinnedDotTab;}catch{}
 return null;
}
async function lastDotTab(){
 if(rememberedDotTab)return rememberedDotTab;
 try{const saved=await chrome.storage?.local?.get('dotTab');if(Number.isInteger(saved?.dotTab?.tabId)&&isDotUrl(saved.dotTab.url))return saved.dotTab;}catch{}
 return null;
}
// Where ChatGPT sends a Dot page it cannot show: its home, another Dot route or sign-in.
// A tab now on a chat or any other site is the user's, never taken back.
// The tab the Dot was sent out of (or one this receiver opened for it) that still shows where ChatGPT sent it is the Dot's
// own: it is taken back even in front of the user, but never while it is in a call or playing audio.
// ChatGPT only brings a Dot back through its Dots page: the Dot's own address, opened from ChatGPT's home or after the VPN
// was off, sends the tab home again, while https://chatgpt.com/dots/ goes on to the Dot. So a tab is sent there, never to the
// Dot's address directly, and the page that arrives at the Dot reports as usual.
const DOTS_URL='https://chatgpt.com/dots/',onDotsPage=url=>typeof url==='string'&&/^https:\/\/chatgpt\.com\/dots\/?(?:[?#].*)?$/.test(url);
// The Dots page moves on to the Dot inside the page, without loading it, and the receiver's scripts cannot attach to a page
// reached that way. So once the tab arrives at the Dot, it is reloaded there once: a real load of the Dot, which then reports.
const viaDots=new Map(); // tab id → until when its arrival at a Dot is reloaded
async function throughDots(tabId){viaDots.set(tabId,Date.now()+30000);await chrome.tabs.update(tabId,{url:DOTS_URL});markReturning(tabId);}
async function arrivedFromDots(tabId,url){
 const until=viaDots.get(tabId);
 if(until===undefined||!isDotUrl(url))return;
 viaDots.delete(tabId);
 if(Date.now()>=until||dotCallBusy())return;
 const hook=await probeDotHook(tabId);
 const tab=await chrome.tabs.get(tabId);
 if(tab?.url===url&&isDotTabIdle(tab)&&!hookBusy(hook)&&!dotCallBusy())await chrome.tabs.reload?.(tabId);
}
async function dotsTab(){const tab=await chrome.tabs.create({url:DOTS_URL,active:false});if(Number.isInteger(tab?.id)){viaDots.set(tab.id,Date.now()+30000);markReturning(tab.id);}return tab;}
// Only one tab of a Dot stays open. When a tab this receiver brought back reports from the Dot, other tabs on that Dot are
// closed, and so are the tabs it opened earlier that ChatGPT left on its home. A tab in a call or playing audio is never closed.
const returning=new Map(); // tab id → until when its first report from the Dot closes the others
function markReturning(tabId){returning.set(tabId,Date.now()+60000);}
// Runs when a tab this receiver brought back first reports from the Dot, or when a pinned tab first shows it. A pinned tab
// already on the Dot wins over one the receiver brought back, which then closes itself.
async function oneDotTab(tabId,url,pinned){
 const until=returning.get(tabId);returning.delete(tabId);
 if(!pinned&&!(Date.now()<until))return;
 await loadRecoveryTabs();
 const all=(await chrome.tabs.query({})).filter(tab=>!tab.incognito);
 const onDot=tab=>isDotUrl(tab.url)||isDotUrl(tab.pendingUrl);
 const closable=tab=>tab.pinned!==true&&!tabLeased(tab.id)&&tab.audible!==true;
 const self=all.find(tab=>tab.id===tabId);
 const extra=!pinned&&all.some(tab=>tab.id!==tabId&&tab.pinned===true&&onDot(tab))
  ?(self&&closable(self)?[self]:[])
  :all.filter(tab=>tab.id!==tabId&&closable(tab)&&(onDot(tab)||recoveryTabs.has(tab.id)&&redirectedAway(tab.url)));
 for(const tab of extra){recoveryTabs.delete(tab.id);try{await chrome.tabs.remove(tab.id);}catch{}}
 if(extra.length)saveRecoveryTabs();
}
async function sentAwayTab(url,tabs){
 await loadRecoveryTabs();
 const last=await lastDotTab(),pinned=await pinnedDotTab();
 const mine=isDotUrl(pinned?.url)&&tabs.find(candidate=>candidate.id===pinned.tabId&&candidate.pinned===true);
 // A pinned ChatGPT tab left on ChatGPT's home (or the Dots or sign-in page) is the user's own tab for the Dot as well, even
 // before it has shown the Dot to this receiver: it is preferred over any other tab.
 const pinnedHome=tabs.filter(candidate=>candidate.pinned===true&&redirectedAway(candidate.url)).map(candidate=>candidate.id);
 for(const id of [...new Set([...(mine?[mine.id]:[]),...pinnedHome,...(isDotUrl(last?.url)?[last.tabId]:[]),...recoveryTabs])]){
  const left=tabs.find(candidate=>candidate.id===id);
  if(!left){if(recoveryTabs.delete(id))saveRecoveryTabs();continue;}
  if(redirectedAway(left.url)&&!tabLeased(left.id)&&left.audible!==true&&left.status!=='loading')return left;
 }
 return null;
}
function redirectedAway(url){
 return typeof url==='string'&&/^https:\/\/chatgpt\.com\/(?:(?:dots|auth)(?:[/?#]|$)|[?#]|$)/.test(url);
}
async function untouched(tab){
 if(tabLeased(tab.id)||tab.audible===true)return false;
 if(!tab.active)return true;
 try{return (await chrome.windows.get(tab.windowId))?.focused===false;}catch{return false;}
}
async function reportsAgain(tabId,deadline){
 const before=tabReports.get(tabId)??0;
 await chrome.tabs.sendMessage(tabId,{kind:'observe'},{frameId:0}).catch(()=>inject(tabId));
 while(Date.now()<deadline){
  if((tabReports.get(tabId)??0)>before)return true;
  await new Promise(resolve=>setTimeout(resolve,100));
 }
 return false;
}
// After a reload or navigation, ChatGPT may send the page somewhere else again (signed out, offline, VPN off). Seeing
// that within a few seconds lets the Watch say so at once instead of waiting for a report that cannot come.
async function landing(tabId,url,action,deadline){
 const before=tabReports.get(tabId)??0;
 while(Date.now()<deadline){
  await new Promise(resolve=>setTimeout(resolve,200));
  if((tabReports.get(tabId)??0)>before)return action;          // the Dot page itself reported: it is back
  let tab;try{tab=await chrome.tabs.get(tabId);}catch{return 'refused';}
  if(tab&&tab.status==='complete'&&!tab.pendingUrl&&tab.url!==url&&!onDotsPage(tab.url)&&!isDotUrl(tab.url))return 'redirected';
 }
 return action;                                                  // still on its way: the bridge waits for its report
}
// Chrome proxy settings are diagnostic. The selected Dot page determines readiness.
let vpnSeen;
function readProxySetting(){
 if(!chrome.proxy?.settings?.get)return Promise.resolve(null);
 return new Promise(resolve=>{
  let settled=false;
  const done=value=>{if(!settled){settled=true;resolve(value??null);}};
  try{
   const res=chrome.proxy.settings.get({incognito:false},value=>{
    void chrome.runtime?.lastError;
    done(value);
   });
   if(res&&typeof res.then==='function')res.then(done,()=>done(null));
  }catch{
   try{Promise.resolve(chrome.proxy.settings.get({incognito:false})).then(done,()=>done(null));}
   catch{done(null);}
  }
 });
}
function proxySettingActive(value){
 const mode=value?.mode;
 if(!mode||['direct','system','auto_detect'].includes(mode))return false;
 if(mode==='pac_script'){
  const pac=value.pacScript;
  if(typeof pac?.data==='string')return /\b(?:PROXY|HTTPS|HTTP|SOCKS|SOCKS4|SOCKS5|QUIC)\s+[^\s;'"]+/i.test(pac.data);
  return Boolean(pac?.url);
 }
 if(mode==='fixed_servers'){
  const r=value.rules;
  if(!r)return true;
  return Boolean(r.singleProxy||r.proxyForHttp||r.proxyForHttps||r.proxyForFtp||r.fallbackProxy);
 }
 return true;
}
async function proxySummary(){
 const setting=await readProxySetting();
 if(!setting)return 'unavailable';
 const ctrl=typeof setting.levelOfControl==='string'?setting.levelOfControl:'none';
 const mode=typeof setting.value?.mode==='string'?setting.value.mode:'none';
 const pac=mode==='pac_script'?(typeof setting.value?.pacScript?.data==='string'?(proxySettingActive(setting.value)?':proxy':':direct'):setting.value?.pacScript?.url?':url':':empty'):'';
 return `${ctrl}/${mode}${pac}`;
}
async function vpnState(){
 try{
  const setting=await readProxySetting();
  if(!setting)return 'unknown';
  if(proxySettingActive(setting.value)){
   if(!vpnSeen){vpnSeen=true;chrome.storage.local.set({vpnSeen:true})?.catch?.(()=>{});}
   return 'on';
  }
  const mode=setting.value?.mode;
  if(setting.levelOfControl==='controlled_by_other_extensions'||mode==='direct'||mode==='pac_script'){
   if(!vpnSeen){vpnSeen=true;chrome.storage.local.set({vpnSeen:true})?.catch?.(()=>{});}
   return 'off';
  }
  vpnSeen??=(await chrome.storage.local.get('vpnSeen'))?.vpnSeen===true;
  return vpnSeen?'off':'unknown';
 }catch{return 'unknown';}
}
try{chrome.proxy?.settings?.onChange?.addListener(()=>{void refreshActionBadge();});}catch{}

async function handleDotLoadError(tabId,url){
 const {dotSelection}=await chrome.storage.local.get('dotSelection');
 if(!validDotSelection(dotSelection))return 'unselected';
 const tab=await chrome.tabs.get(tabId);
 if(tab?.url!==url)return 'not-dot';
 return refreshDotSafely(tab,{automatic:true,requireHook:true,loadError:true});
}
function pickDotTab(tabs,url){
 const shown=tabs.filter(tab=>isDotUrl(tab.url)||isDotUrl(tab.pendingUrl));
 if(!shown.length)return null;
 const dotOwner=(url?owners.get(url):null)??[...owners.entries()].find(([u])=>isDotUrl(u))?.[1]??null;
 return shown.find(t=>t.pinned===true&&(!url||t.url===url||t.pendingUrl===url))
  ??shown.find(t=>t.pinned===true)
  ??(dotOwner&&shown.find(t=>t.id===dotOwner.tabId))
  ??(url&&shown.find(t=>t.url===url||t.pendingUrl===url))
  ??shown[0];
}
async function bringDotBack(url,reason,expiresAt){
 await loadRecoveryTabs();
 const tabs=(await chrome.tabs.query({})).filter(tab=>!tab.incognito);
 const tab=pickDotTab(tabs,url);
 const watchUntil=Math.min(expiresAt-500,Date.now()+6000);
 if(tab){
  if(tab.status==='loading'||tab.pendingUrl)return 'loading';
  if(!isDotTabIdle(tab)||dotCallBusy())return 'refused';
  if(reason!=='blocked'&&await reportsAgain(tab.id,Math.min(expiresAt,Date.now()+1500))&&tabBlocked.get(tab.id)===false)return 'observed';
  if(!(await untouched(tab))&&!(reason==='blocked'&&tabBlocked.get(tab.id)===true))return 'refused';
  return refreshDotSafely(tab,{automatic:true,deadline:expiresAt,watchUntil});
 }
 if(tabs.some(t=>t.pendingUrl===DOTS_URL||onDotsPage(t.url)))return 'loading';
 const left=await sentAwayTab(url,tabs);
 return refreshDotSafely(left,{automatic:true,deadline:expiresAt,watchUntil,url});
}
async function recoverDot(message,port){
 const answer=action=>port.postMessage({kind:'dot-recover-result',requestId:message.requestId,action});
 const url=message.url;
 if(message.version!==1||typeof message.requestId!=='string'||!/^[A-Za-z0-9_.:-]{1,128}$/.test(message.requestId)||!isDotUrl(url)||
   !['no-page','silent','blocked'].includes(message.reason)||!Number.isSafeInteger(message.expiresAt)||message.expiresAt<=Date.now()||message.expiresAt>Date.now()+10000){answer('refused');return;}
 const recent=dotRecoveries.get(url);
 if(recent?.pending){answer(await recent.pending);return;}
 if(recent&&Date.now()-recent.at<DOT_RECOVERY_MS&&['reloaded','navigated','created'].includes(recent.action)){answer('loading');return;}
 const pending=bringDotBack(url,message.reason,message.expiresAt).catch(()=>'refused');
 dotRecoveries.set(url,{pending});
 const action=await pending;
 dotRecoveries.set(url,{action,at:Date.now()});
 answer(action==='busy'?'refused':action);
}
chrome.tabs.onRemoved.addListener(id=>{protectedTabs.delete(id);tabReports.delete(id);reattached.delete(id);const wasDotTab=tabBlocked.delete(id);returning.delete(id);viaDots.delete(id);if(recoveryTabs.delete(id))saveRecoveryTabs();receiverTabs.delete(id);receiverNavigations.delete(id);saveReceiverTabs();release(id);if(wasDotTab)void refreshActionBadge();});
chrome.tabs.onUpdated.addListener((id,change)=>{if(change.url){
 tabBlocked.delete(id);
 void arrivedFromDots(id,change.url).catch(()=>{});
 if(receiverTabs.has(id)){if(receiverNavigations.get(id)===change.url)receiverTabs.set(id,change.url);else if(receiverTabs.get(id)!==change.url)receiverTabs.delete(id);saveReceiverTabs();}
 release(id);if(isReceiverPage(change.url)||isDiagnosticRoute(change.url))inject(id);if(protectedTabs.has(id)&&!isReceiverPage(change.url)){protectedTabs.delete(id);chrome.tabs.update(id,{autoDiscardable:true}).catch(()=>{});}}});
// Attach content.js to matching tabs that were open before the extension (re)loaded, or that
// navigated in-page to another chat. content.js guards against double injection itself.
function inject(tabId){
 try{return chrome.tabs.get(tabId).then(tab=>{
  if(!tab||tab.incognito)return;
  if(isDiagnosticRoute(tab.url))return chrome.scripting.executeScript({target:{tabId,frameIds:[0]},files:['dot-route-diagnostic.js']});
  if(tab.url===HOME_URL)return chrome.scripting.executeScript({target:{tabId,frameIds:[0]},files:['directory.js']});
  if(!isTarget(tab.url))return;
  const prepare=isTarget(tab.url)?chrome.scripting.executeScript({target:{tabId,frameIds:[0]},world:'MAIN',files:['remote-peer.js','voice-timing.js','native-allocation.js','voice-hook.js']}):Promise.resolve();
  return prepare.then(()=>chrome.scripting.executeScript({target:{tabId,frameIds:[0]},files:tab.url===DOT_URL?['voice-controller.js','content.js','directory.js']:['voice-controller.js','content.js']}));
 }).catch(()=>{});}catch{return Promise.resolve();}
}
function attachOpenTabs(){
 try{return chrome.tabs.query({url:['https://chatgpt.com/local/*',...supportedDotRoutes.filter(route=>isDotUrl(route)||/^https:\/\/chatgpt\.com\/dots\/.*\*$/.test(route)),HOME_URL,...diagnosticRoutes]}).then(tabs=>
  Promise.all((tabs||[]).filter(tab=>tab.id!==undefined&&(isReceiverPage(tab.url)||isDiagnosticRoute(tab.url))).map(tab=>inject(tab.id)))
 ).catch(()=>{});}catch{return Promise.resolve();}
}
const autoRefreshEnabled=saved=>saved?.autoRefreshDotOnUpdate!==false;
function needsDotHookRefresh(hookInfo,extensionVersion,dotOwner){
 if(!extensionVersion)return false;
 const v=typeof hookInfo?.voiceHookVersion==='string'?hookInfo.voiceHookVersion:null;
 if(v&&v===extensionVersion)return false;
 return Boolean((v&&v!==extensionVersion)||(hookInfo?.hookAcked===true&&v!==extensionVersion)||(dotOwner?.nativeVoice===true&&v!==extensionVersion));
}
// Recovery, extension updates and the maintenance alarm share one persisted cooldown.
const DOT_REFRESH_MS=150*60000;
const DOT_MAINTENANCE_ALARM='dot-maintenance';
const dotCallBusy=()=>voiceMutes.size>0||pendingVoiceStarts.size>0;
function isDotTabIdle(tab){
 return Boolean(tab&&!tab.incognito&&tab.status==='complete'&&!tab.pendingUrl&&tab.discarded!==true&&!tabLeased(tab.id)&&tab.audible!==true);
}
function probeDotHook(tabId){return chrome.tabs.sendMessage(tabId,{kind:'popup-hook-version'},{frameId:0}).catch(()=>null);}
function hookBusy(hook){return hook?.callActive===true||hook?.sending===true||hook?.refreshBusy===true;}
function nextDotRefresh(saved){
 const last=saved?.lastDotRefreshAt;
 return Number.isFinite(last)&&last>0&&last<=Date.now()?last+DOT_REFRESH_MS:0;
}
let dotRefreshInFlight=false;
async function refreshDotSafely(tab,{automatic=false,requireHook=false,loadError=false,updateVersion,deadline=Infinity,watchUntil,url=DOT_URL}={}){
 if(dotRefreshInFlight||dotCallBusy())return 'busy';
 dotRefreshInFlight=true;
 let reserved=false,started=false,previous;
 try{
  const saved=await chrome.storage.local.get('lastDotRefreshAt');
  previous=saved?.lastDotRefreshAt;
  if(automatic&&Date.now()<nextDotRefresh(saved))return 'refused';
  const tabs=(await chrome.tabs.query({})).filter(candidate=>!candidate.incognito);
  // The active call can be in a different Dot tab, including a browser-started call.
  for(const other of tabs){
   if(other.id===tab?.id||!isDotUrl(other.url))continue;
   if(other.audible===true||hookBusy(await probeDotHook(other.id)))return 'busy';
  }
  if(tab){
   const current=await chrome.tabs.get(tab.id);
   if(!isDotTabIdle(current)||current.url!==tab.url)return 'busy';
   if(isDotUrl(current.url)){
    const hook=await probeDotHook(tab.id);
    if(loadError&&hook?.dotLoadError!==true)return 'refused';
    if(updateVersion&&!needsDotHookRefresh(hook,updateVersion,null))return 'refused';
    if((requireHook&&!hook)||hookBusy(hook))return 'busy';
   }
  }
  if(Date.now()>=deadline||dotCallBusy())return 'busy';
  await chrome.storage.local.set({lastDotRefreshAt:Date.now()});
  reserved=true;
  const current=tab&&await chrome.tabs.get(tab.id);
  if((tab&&(!isDotTabIdle(current)||current.url!==tab.url))||dotCallBusy()||Date.now()>=deadline)return 'busy';
  started=true;
  if(!tab){
   const created=await dotsTab();
   if(!Number.isInteger(created?.id))return 'refused';
   recoveryTabs.add(created.id);saveRecoveryTabs();
   return watchUntil===undefined?'created':await landing(created.id,url,'created',watchUntil);
  }
  const action=isDotUrl(tab.url)?'reloaded':'navigated';
  await throughDots(tab.id);
  return watchUntil===undefined?action:await landing(tab.id,url,action,watchUntil);
 }finally{
  try{
   if(reserved&&!started){
    if(previous===undefined)await chrome.storage.local.remove('lastDotRefreshAt');
    else await chrome.storage.local.set({lastDotRefreshAt:previous});
   }
  }finally{dotRefreshInFlight=false;}
 }
}
async function scheduleDotMaintenance(){
 if(!chrome.alarms)return;
 if(await chrome.alarms.get(DOT_MAINTENANCE_ALARM))return;
 const saved=await chrome.storage.local.get('lastDotRefreshAt');
 const due=nextDotRefresh(saved);
 await chrome.alarms.create(DOT_MAINTENANCE_ALARM,{when:Math.max(Date.now()+60000,due||Date.now()+DOT_REFRESH_MS)});
}
async function runDotMaintenance(){
 let retry=false;
 try{
  const saved=await chrome.storage.local.get(['dotSelection','lastDotRefreshAt']);
  if(validDotSelection(saved.dotSelection)&&Date.now()>=nextDotRefresh(saved)){
   const tabs=(await chrome.tabs.query({})).filter(tab=>!tab.incognito);
   const known=(await pinnedDotTab())??(await lastDotTab());
   const dot=pickDotTab(tabs.filter(tab=>{
    const owner=owners.get(tab.url);
    if(owner?.identity)return owner.tabId===tab.id&&owner.identity===saved.dotSelection.namespace;
    return known?.tabId===tab.id&&known.url===tab.url;
   }),null);
   const redirected=known&&tabs.find(tab=>tab.id===known.tabId&&redirectedAway(tab.url)&&!isDotUrl(tab.url)&&!onDotsPage(tab.url));
   const target=dot||redirected;
   if(target)retry=await refreshDotSafely(target,{automatic:true,requireHook:Boolean(dot)})==='busy';
  }
 }finally{
  const saved=await chrome.storage.local.get('lastDotRefreshAt');
  const due=nextDotRefresh(saved);
  const now=Date.now();
  await chrome.alarms.create(DOT_MAINTENANCE_ALARM,{when:due>now?due:now+(retry?5*60000:DOT_REFRESH_MS)});
 }
}
chrome.alarms?.onAlarm.addListener(alarm=>{
 if(alarm.name===DOT_MAINTENANCE_ALARM)void runDotMaintenance().catch(()=>{});
});
void scheduleDotMaintenance().catch(()=>{});

async function autoRefreshDotOnUpdate(details,attached){
 if(details?.reason!=='update')return;
 const extensionVersion=chrome.runtime.getManifest?.().version;
 if(!extensionVersion)return;
 const saved=await chrome.storage.local.get(['dotSelection','autoRefreshDotOnUpdate','autoRefreshedUpdateVersion']);
 if(!validDotSelection(saved.dotSelection)||!autoRefreshEnabled(saved)||saved.autoRefreshedUpdateVersion===extensionVersion)return;
 await attached;
 const tabs=(await chrome.tabs.query({})).filter(tab=>!tab.incognito);
 const tab=pickDotTab(tabs,null);
 if(!isDotTabIdle(tab)||!isDotUrl(tab.url))return;
 if(await refreshDotSafely(tab,{automatic:true,requireHook:true,updateVersion:extensionVersion})==='reloaded')
  await chrome.storage.local.set({autoRefreshedUpdateVersion:extensionVersion});
}
function connectIfSelected(){try{Promise.resolve(chrome.storage?.local?.get('dotSelection')).then(saved=>{if(validDotSelection(saved?.dotSelection))try{connect();}catch{}}).catch(()=>{});}catch{}}
chrome.runtime.onInstalled.addListener(details=>{
 const attached=attachOpenTabs();
 connectIfSelected();
 void refreshActionBadge();
 if(details?.reason==='update')void autoRefreshDotOnUpdate(details,attached).catch(()=>{});
});
chrome.runtime.onStartup.addListener(()=>{forgetDotTabs();attachOpenTabs();void restoreStartupTabs().finally(()=>void refreshActionBadge());});
// Runs only in the exact Chrome document already authenticated by its isolated
// content script. No credentials, transcript, arbitrary endpoint or app RPC is
// exposed. Observe the app's own narrowly scoped rating request and its HTTP ACK.
async function rateCloudResponse(command){
 const {requestId,threadId,turnId,itemId,rating}=command,base={requestId,threadId,turnId,itemId,rating};
 const result=(outcome,message,upstream)=>({...base,outcome,message,...(upstream?{upstream}:{})});
 const expected=`https://chatgpt.com/local/${threadId}`;
 if(location.href!==expected||command.url!==expected||command.browserItemId!==`browser:${turnId}`||
   !/^[0-9a-f-]{36}$/.test(threadId)||!/^[0-9a-f-]{36}$/.test(turnId)||!['liked','disliked'].includes(rating)||
   !Number.isSafeInteger(command.expiresAt)||command.expiresAt<=Date.now()||command.expiresAt>Date.now()+15000)
  return result('rejected','The browser feedback target changed. No feedback was sent.');
 const label=e=>e.getAttribute('aria-label')||(e.innerText||e.textContent||'').trim();
 const visible=e=>{for(let n=e;n;n=n.parentElement){const s=getComputedStyle(n);if(n.hidden||n.getAttribute('aria-hidden')==='true'||s.display==='none'||s.visibility==='hidden')return false;}return true;};
 const roots=[...document.querySelectorAll('[data-turn-key]')].filter(e=>e.getAttribute('data-turn-key')===`history-content:turn:${turnId}`);
 if(roots.length!==1)return result('rejected','The exact response is not rendered. Refresh this chat before rating it.');
 const root=roots[0],ratingLabel=/^(Rate response|Remove good response feedback|Remove bad response feedback)$/;
 const controls=[...root.querySelectorAll('.turn-action-controls')].filter(e=>[...e.querySelectorAll('button')].some(b=>ratingLabel.test(label(b))));
 const actions=controls.at(-1);
 const control=()=>{const bs=[...actions?.querySelectorAll('button')||[]].filter(b=>ratingLabel.test(label(b))&&visible(b)&&!b.disabled&&b.getAttribute('aria-disabled')!=='true');return bs.length===1?bs[0]:null;};
 if(!actions||!control()||[...document.querySelectorAll('[role=menu],[role=dialog]')].some(visible))
  return result('rejected','A browser menu is busy or the response rating control is unavailable. No feedback was sent.');
 const replyText=()=>{const copy=actions.parentElement.cloneNode(true);copy.querySelectorAll('.turn-action-controls,.message-inline-actions,[data-markdown-copy="exclude"],button,script,style,svg,[role=tooltip],[aria-hidden=true],[class*=sr-only]').forEach(e=>e.remove());return (copy.innerText||copy.textContent||'').trim().slice(0,4000);};
 const originalText=replyText();
 const digest=[...new Uint8Array(await crypto.subtle.digest('SHA-256',new TextEncoder().encode(originalText)))].map(b=>b.toString(16).padStart(2,'0')).join('');
 if(!originalText||digest!==command.responseHash)return result('rejected','The response content changed. Refresh the chat before rating it.');
 let armed=false,dispatched=false,intervened=false,finished=false,finish,timer;
 const same=()=>!intervened&&location.href===expected&&root.isConnected&&actions.isConnected&&replyText()===originalText&&Date.now()<command.expiresAt;
 const waitFor=predicate=>new Promise(resolve=>{
  let observer,timer;
  const check=()=>{const value=predicate();if(value||!same()){observer?.disconnect();clearTimeout(timer);resolve(value||null);}};
  observer=new MutationObserver(check);observer.observe(document.documentElement,{subtree:true,childList:true,attributes:true});
  timer=setTimeout(()=>{observer.disconnect();resolve(null);},Math.max(1,command.expiresAt-Date.now()));check();
 });
 const interrupted=e=>{if(e.isTrusted){intervened=true;finish?.(result(dispatched?'uncertain':'rejected','Browser interaction interrupted feedback confirmation. No automatic retry was sent.'));}};
 const endpoint=(url,method)=>{try{const u=new URL(typeof url==='string'?url:url.url,location.href);return method==='POST'&&u.origin===location.origin&&['/backend-api/wham/analytics-events/events','/wham/analytics-events/events'].includes(u.pathname);}catch{return false;}};
 const payload=body=>{
  if(!armed||finished||typeof body!=='string')return 0;
  let value;try{value=JSON.parse(body);}catch{return 0;}
  const events=value?.events;
  const target=Array.isArray(events)&&events.find(e=>e?.event_type==='codex_turn_rating_event'&&e.event_params?.thread_id===threadId&&e.event_params?.turn_id===turnId);
  if(!target)return 0;
  const p=target.event_params;
  return events.length===1&&Object.keys(value).every(k=>k==='events')&&Object.keys(target).every(k=>['event_type','event_params'].includes(k))&&
    Object.keys(p).every(k=>['thread_id','turn_id','session_id','rating','created_at'].includes(k))&&
    (p.session_id==null||typeof p.session_id==='string'&&p.session_id.length<=128)&&Number.isSafeInteger(p.created_at)&&
    p.rating===(rating==='liked'?'thumbs_up':'thumbs_down')?1:2;
 };
 const confirm=status=>{
  if(!same()){finish(result('uncertain','The browser changed before feedback was confirmed. No automatic retry was sent.'));return;}
  finish(status>=200&&status<300?result('accepted','The provider accepted this response rating.',{kind:'codex-turn-rating',httpStatus:status}):
   result('rejected','The provider rejected the feedback upload. No automatic retry was sent.'));
 };
 const originalFetch=window.fetch,XHR=window.XMLHttpRequest,originalOpen=XHR?.prototype.open,originalSend=XHR?.prototype.send;
 const xhrTargets=new WeakMap(),xhrListeners=new Set();
 let fetchHook,openHook,sendHook;
 const completion=new Promise(resolve=>{
  finish=value=>{if(finished)return;finished=true;clearTimeout(timer);resolve(value);};
  timer=setTimeout(()=>finish(result('uncertain','The provider did not acknowledge feedback in time. No automatic retry was sent.')),Math.max(1,command.expiresAt-Date.now()));
 });
 if(originalFetch){fetchHook=async function(input,init){
  if(!endpoint(input,(init?.method||input?.method||'GET').toUpperCase()))return originalFetch.apply(this,arguments);
  let body=init?.body;if(body===undefined&&typeof input?.clone==='function')body=await input.clone().text();
  const match=payload(body);
  if(match===2){finish(result('rejected','The app attempted an unexpected feedback payload. Nothing was uploaded.'));throw new Error('Unexpected feedback payload');}
  if(match!==1)return originalFetch.apply(this,arguments);
  if(!same())throw new Error('Feedback target changed');
  dispatched=true;
  try{const response=await originalFetch.apply(this,arguments);confirm(response.status);return response;}
  catch(error){finish(result('uncertain','The feedback connection failed before acknowledgement. No automatic retry was sent.'));throw error;}
 };window.fetch=fetchHook;}
 if(XHR){
  openHook=function(method,url){xhrTargets.set(this,endpoint(url,String(method).toUpperCase()));return originalOpen.apply(this,arguments);};
  sendHook=function(body){
   const match=xhrTargets.get(this)?payload(body):0;
   if(match===2){finish(result('rejected','The app attempted an unexpected feedback payload. Nothing was uploaded.'));throw new Error('Unexpected feedback payload');}
   if(match===1){
    if(!same())throw new Error('Feedback target changed');
    dispatched=true;
    const load=()=>confirm(this.status),fail=()=>finish(result('uncertain','The feedback connection failed before acknowledgement. No automatic retry was sent.'));
    const remove=()=>{this.removeEventListener('load',load);for(const type of ['error','abort','timeout'])this.removeEventListener(type,fail);};
    this.addEventListener('load',load);for(const type of ['error','abort','timeout'])this.addEventListener(type,fail);xhrListeners.add(remove);
   }
   return originalSend.apply(this,arguments);
  };
  XHR.prototype.open=openHook;XHR.prototype.send=sendHook;
 }
 for(const type of ['pointerdown','keydown','input','wheel'])document.addEventListener(type,interrupted,true);
 try{
  let button=control();
  // Existing selections are optimistic too. Clear the local selection, then
  // submit the explicit requested rating once; never claim old UI as an ACK.
  if(label(button)!=='Rate response'){
   button.click();button=await waitFor(()=>{const b=control();return b&&label(b)==='Rate response'?b:null;});
  }
  if(!button||!same())return result('rejected','The response changed before rating. No feedback was sent.');
  button.dispatchEvent(new (window.PointerEvent||MouseEvent)('pointerdown',{bubbles:true,cancelable:true,button:0,ctrlKey:false,pointerType:'mouse'}));
  // Some app menus use click rather than Radix pointerdown.
  await Promise.resolve();
  if(button.getAttribute('aria-expanded')!=='true'&&![...document.querySelectorAll('[role=menu]')].some(visible))button.click();
  const menu=await waitFor(()=>{
   const id=button.getAttribute('aria-controls'),menus=[...document.querySelectorAll('[role=menu]')].filter(visible);
   return id?menus.find(m=>m.id===id):menus.length===1?menus[0]:null;
  });
  const wanted=rating==='liked'?'Good response':'Bad response';
  const choices=menu?[...menu.querySelectorAll('[role=menuitem]')].filter(e=>label(e)===wanted&&visible(e)&&e.getAttribute('aria-disabled')!=='true'):[];
  if(choices.length!==1||!same())return result('rejected','The app response-rating menu changed. No feedback was sent.');
  armed=true;choices[0].click();
  return await completion;
 }catch{return result(dispatched?'uncertain':'rejected','The app could not confirm this feedback. No automatic retry was sent.');}
 finally{
  finished=true;clearTimeout(timer);
  if(window.fetch===fetchHook)window.fetch=originalFetch;
  if(XHR?.prototype.open===openHook)XHR.prototype.open=originalOpen;
  if(XHR?.prototype.send===sendHook)XHR.prototype.send=originalSend;
  for(const remove of xhrListeners)remove();
  for(const type of ['pointerdown','keydown','input','wheel'])document.removeEventListener(type,interrupted,true);
 }
}

// Tells the host, once a minute per reason, why a Dot page's report was not passed on (diagnosis only; no page content).
const dotDrops=new Map(),reattached=new Map(); // reason → last report; tab id → last re-attach
function dotDrop(reason,sender,message){
 const now=Date.now();if(now-(dotDrops.get(reason)??0)<60000)return;dotDrops.set(reason,now);
 try{connect().postMessage({version:1,kind:'dot-drop',reason,pinned:sender.tab?.pinned===true,visible:message?.visibility==='visible'});}catch{}
}
function setBadge(text,color,title){
 try{chrome.action?.setBadgeText?.({text});}catch{}
 try{if(color)chrome.action?.setBadgeBackgroundColor?.({color});}catch{}
 try{if(title)chrome.action?.setTitle?.({title});}catch{}
}
let badgeSeq=0;
async function refreshActionBadge(){
 const seq=++badgeSeq;
 const apply=(text,color,title)=>{if(seq===badgeSeq)setBadge(text,color,title);};
 if(!native||hostStatus==='offline'){
  apply('OFF','#c62828','Agentic Wear: Mac helper disconnected');
  return;
 }
 if(hostStatus!=='ready'){
  apply('…','#d97706',hostStatus==='bridgeDisconnected'?'Agentic Wear: Waiting for Mac bridge app':'Agentic Wear: Connecting to Mac helper');
  return;
 }
 let savedDot=null;
 try{savedDot=(await chrome.storage?.local?.get('dotSelection'))?.dotSelection;}catch{}
 const dotLinked=validDotSelection(savedDot);
 const dotEntry=[...owners.entries()].find(([u,owner])=>isDotUrl(u)&&owner.identity===savedDot?.namespace);
 const dotOwner=dotEntry?.[1]??null;
 const ownerFresh=Boolean(dotOwner&&Date.now()-(dotOwner.observedAt??0)<60000);
 const blocked=ownerFresh&&tabBlocked.get(dotOwner.tabId)===true;
 if(!dotLinked){
  apply('ON','#157347','Agentic Wear: Connected');
  return;
 }
 if(blocked){
  apply('!','#d97706','Agentic Wear: Dot tab needs sign-in or reload');
  return;
 }
 if(!ownerFresh){
  apply('…','#d97706','Agentic Wear: Waiting for Dot tab');
  return;
 }
 if(dotOwner.nativeVoice!==true){
  apply('TXT','#d97706','Agentic Wear: Dot text ready; waiting for voice controls');
  return;
 }
 apply('ON','#157347','Agentic Wear: Connected & ready for Watch calls');
}
function connect(){
 if(native)return native;
 const port=chrome.runtime.connectNative('io.github.sirbughunter.agenticwear.cloud');native=port;
 if(hostStatus==='offline')hostStatus='connecting';
 void refreshActionBadge();
 let lastHookReport='';
 port.onDisconnect.addListener(()=>{void chrome.runtime.lastError;if(native===port){native=undefined;hostStatus='offline';}voiceLost();void refreshActionBadge();});
 port.onMessage.addListener(message=>{
  if(message?.kind==='open-cloud-chat'){void openCloudChat(message,port);return;}
  if(message?.kind==='recover-dot'){void recoverDot(message,port);return;}
  if(message?.kind==='native-voice'){void voiceCommand(message,port);return;}
  if(message?.kind==='native-voice-lost'){voiceLost();return;}
  if(message?.kind==='observe'){
   const selected=message.url?owners.get(message.url):null;
   const targets=message.url?(selected?.documentId===message.documentId?[selected]:[]):[...owners.values(),...directoryOwners.values()];
   for(const owner of targets){
    const command=message.url?observationCommand(message,owner):{kind:'observe'};
    chrome.tabs.sendMessage(owner.tabId,command,{frameId:0}).catch(()=>{});
    if(command.latest===true)startHistoryPulse(command,owner);
   }
   if(!message.url&&targets.length===0){
    void chrome.tabs?.query?.({}).then(tabs=>{
     for(const tab of tabs||[])if(!tab.incognito&&isReceiverPage(tab.url))chrome.tabs.sendMessage(tab.id,{kind:'observe'},{frameId:0}).catch(()=>{});
    }).catch(()=>{});
   }
   // Ask only the current Dot owner for its own content-script version. This
   // reads no page content and causes no navigation, sending or call action.
   // Scoped history or voice refreshes must not touch a different page.
   const dotEntry=!message.url?[...owners.entries()].find(([url])=>isDotUrl(url)):null;
   if(dotEntry){
    const [dotUrl,dotOwner]=dotEntry;
    const report=value=>{
     const fresh=owners.get(dotUrl);
     if(native!==port||fresh?.tabId!==dotOwner.tabId||fresh?.documentId!==dotOwner.documentId)return;
     const version=value?.documentId===dotOwner.documentId&&/^\d{1,3}\.\d{1,3}\.\d{1,3}$/.test(value?.hookVersion||'')?value.hookVersion:'unreported';
     const key=dotOwner.documentId+':'+version;if(key===lastHookReport)return;lastHookReport=key;
     port.postMessage({kind:'receiver-diagnostic',code:'dot-hook',hookVersion:version});
    };
    chrome.tabs.sendMessage(dotOwner.tabId,{kind:'receiver-diagnostic',url:dotUrl,documentId:dotOwner.documentId},{frameId:0}).then(report).catch(()=>report(null));
   }
   return;
  }
  if(message?.kind==='feedback'){
   const owner=owners.get(message.url),{requestId,threadId,turnId,itemId,rating}=message;
   const base={requestId,threadId,turnId,itemId,rating};
   const current=()=>{const value=owners.get(message.url);return value?.tabId===owner?.tabId&&value?.documentId===owner?.documentId&&value?.browserDocumentId===owner?.browserDocumentId;};
   const fail=(outcome,detail)=>({kind:'feedback-result',result:{...base,outcome,message:detail}});
   if(!owner||owner.incognito||owner.documentId!==message.documentId||!owner.browserDocumentId||!LOCAL_URL.test(message.url)||textTabsInFlight.has(owner.tabId)||Date.now()>=message.expiresAt){port.postMessage(fail('rejected','The exact browser document is unavailable. No feedback was sent.'));return;}
   textTabsInFlight.add(owner.tabId);
   void (async()=>{
    const options={documentId:owner.browserDocumentId};
    try{
     const lease=await chrome.tabs.sendMessage(owner.tabId,{...message,kind:'feedback-lease'},options);
     if(!lease?.leased||lease.documentId!==owner.documentId||!current()||Date.now()>=message.expiresAt){port.postMessage(fail('rejected','The browser is busy or changed. No feedback was sent.'));return;}
     const rows=await chrome.scripting.executeScript({target:{tabId:owner.tabId,documentIds:[owner.browserDocumentId]},world:'MAIN',func:rateCloudResponse,args:[message]});
     const value=rows?.length===1&&rows[0].documentId===owner.browserDocumentId&&current()?rows[0].result:null;
     port.postMessage(value?{kind:'feedback-result',result:value}:fail('uncertain','The browser changed during feedback confirmation. No automatic retry was sent.'));
    }catch{port.postMessage(fail('uncertain','The browser disconnected before feedback was confirmed. No automatic retry was sent.'));}
    finally{await chrome.tabs.sendMessage(owner.tabId,{...message,kind:'feedback-release'},options).catch(()=>{});textTabsInFlight.delete(owner.tabId);}
   })();return;
  }
  if(message?.kind==='queue-retire'){
   const owner=owners.get(message.url),base={kind:'queue-retire-result',requestId:message.requestId,
     threadId:message.threadId,queueId:message.queueId,documentId:message.documentId,archiveId:message.archiveId};
   const valid=owner&&!owner.incognito&&LOCAL_URL.test(message.url)&&
     owner.documentId===message.documentId&&owner.browserDocumentId&&
     !textTabsInFlight.has(owner.tabId)&&Date.now()<message.expiresAt;
   if(!valid){port.postMessage({...base,removed:false});return;}
   textTabsInFlight.add(owner.tabId);
   chrome.tabs.sendMessage(owner.tabId,message,{documentId:owner.browserDocumentId}).then(value=>{
     const fresh=owners.get(message.url);
     port.postMessage({...base,removed:Boolean(value?.removed===true&&
       value.requestId===message.requestId&&value.threadId===message.threadId&&
       value.queueId===message.queueId&&value.documentId===message.documentId&&
       value.archiveId===message.archiveId&&fresh?.tabId===owner.tabId&&
       fresh?.documentId===owner.documentId&&fresh?.browserDocumentId===owner.browserDocumentId)});
   }).catch(()=>{port.postMessage({...base,removed:false});}).finally(()=>textTabsInFlight.delete(owner.tabId));
   return;
  }
  const validSendAttachment=att=>{
   if(!att||typeof att!=='object'||Array.isArray(att))return false;
   const keys=Object.keys(att);
   if(att.kind==='video'&&typeof att.stagedTransferId==='string'){
    if(keys.length!==7||keys.some(k=>!['kind','stagedTransferId','chunkCount','mimeType','filename','byteLength','sha256'].includes(k)))return false;
    if(!/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(att.stagedTransferId))return false;
    if(!Number.isSafeInteger(att.chunkCount)||att.chunkCount<1||att.chunkCount>12)return false;
    if(att.mimeType!=='video/mp4'||typeof att.filename!=='string'||!/^watch-capture-[0-9]{8}-[0-9]{6}-[A-Za-z0-9_-]{1,12}\.mp4$/.test(att.filename))return false;
    if(!Number.isSafeInteger(att.byteLength)||att.byteLength<16||att.byteLength>4500000)return false;
    return typeof att.sha256==='string'&&/^[a-f0-9]{64}$/.test(att.sha256);
   }
   if(keys.length!==6||keys.some(k=>!['kind','mimeType','filename','byteLength','sha256','dataBase64'].includes(k)))return false;
   const isImage=att.kind==='image'&&(att.mimeType==='image/png'||att.mimeType==='image/jpeg');
   const isVideo=att.kind==='video'&&att.mimeType==='video/mp4';
   if(!isImage&&!isVideo)return false;
   if(typeof att.filename!=='string'||!/^watch-capture-[0-9]{8}-[0-9]{6}-[A-Za-z0-9_-]{1,12}\.(?:png|jpg|mp4)$/.test(att.filename))return false;
   const expectedExt=att.mimeType==='image/png'?'.png':att.mimeType==='image/jpeg'?'.jpg':'.mp4';
   if(!att.filename.endsWith(expectedExt))return false;
   const minBytes=isVideo?16:12;
   if(!Number.isSafeInteger(att.byteLength)||att.byteLength<minBytes||att.byteLength>450000)return false;
   if(typeof att.sha256!=='string'||!/^[a-f0-9]{64}$/.test(att.sha256))return false;
   return typeof att.dataBase64==='string'&&att.dataBase64.length>=16&&att.dataBase64.length<=600000&&att.dataBase64.length%4===0&&/^[A-Za-z0-9+/]+={0,2}$/.test(att.dataBase64);
  };
  const validMediaChunk=msg=>{
   if(!msg||typeof msg!=='object')return false;
   if(typeof msg.transferId!=='string'||!/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(msg.transferId))return false;
   if(!Number.isSafeInteger(msg.chunkIndex)||!Number.isSafeInteger(msg.chunkCount)||msg.chunkCount<1||msg.chunkCount>12||msg.chunkIndex<0||msg.chunkIndex>=msg.chunkCount)return false;
   if(!Number.isSafeInteger(msg.byteLength)||msg.byteLength<1||msg.byteLength>400000)return false;
   if(!Number.isSafeInteger(msg.expiresAt)||Date.now()>=msg.expiresAt)return false;
   return typeof msg.dataBase64==='string'&&msg.dataBase64.length>=4&&msg.dataBase64.length<=533336&&msg.dataBase64.length%4===0&&/^[A-Za-z0-9+/]+={0,2}$/.test(msg.dataBase64);
  };
  if(message?.kind==='send-media-chunk'){
   const owner=owners.get(message.url);
   if(!owner||owner.documentId!==message.documentId||!validMediaChunk(message))return;
   const prev=mediaQueues.get(owner.tabId)||Promise.resolve();
   const next=prev.then(()=>chrome.tabs.sendMessage(owner.tabId,message,{frameId:0})).catch(()=>{});
   mediaQueues.set(owner.tabId,next);
   return;
  }
  if(message?.kind==='send'){
   const owner=owners.get(message.url);
   const fail={requestId:message.requestId,threadId:message.threadId,outcome:'rejected',message:'The connected browser tab is unavailable.'};
   if(!owner||owner.documentId!==message.documentId||Date.now()>=message.expiresAt){port.postMessage({kind:'send-result',result:fail});return;}
   if(message.attachment!==undefined&&(message.questionItemId||!validSendAttachment(message.attachment))){
    port.postMessage({kind:'send-result',result:{...fail,notSent:true,message:'Invalid media attachment. Nothing was sent; your Watch draft is kept.'}});return;
   }
   textTabsInFlight.add(owner.tabId);
   const waitMedia=message.attachment?.stagedTransferId?(mediaQueues.get(owner.tabId)||Promise.resolve()):Promise.resolve();
   waitMedia.then(()=>chrome.tabs.sendMessage(owner.tabId,message,{frameId:0})).then(result=>{
    // Diagnostic codes stay inside the local receiver; the strict public send
    // result and user-facing error text remain unchanged.
    const {_receiverDiagnostic,...cleanResult}=result&&typeof result==='object'?result:{};
    const delivered=result&&typeof result==='object'?cleanResult:result||{...fail,outcome:'uncertain',message:'No browser acknowledgement. Check the chat before retrying.'};
    port.postMessage({kind:'send-result',result:delivered,...(isDotUrl(message.url)&&_receiverDiagnostic?{diagnostic:_receiverDiagnostic}:{})});
   }).catch(()=>{port.postMessage({kind:'send-result',result:{...fail,outcome:'uncertain',message:'The browser disconnected during send. Check the chat before retrying.'}});}).finally(()=>textTabsInFlight.delete(owner.tabId));
   return;
  }
  if(typeof message?.status==='string'){hostStatus=message.status;void refreshActionBadge();}
 });return port;
}
function onReceiverMessage(message,sender,respond){
 if(sender?.tab?.incognito)return;
 if(message?.kind==='dot-route-diagnostic'){
  if(sender.id!==chrome.runtime.id||sender.frameId!==0||!sender.tab||sender.tab.incognito||
    !isDiagnosticRoute(sender.url)||message.url!==sender.url||JSON.stringify(message).length>4096||
    typeof message.documentId!=='string'||!/^[a-f0-9-]{36}$/.test(message.documentId)||
    !Number.isSafeInteger(message.observedAt)||Math.abs(Date.now()-message.observedAt)>15000)return;
  const key=sender.tab.id+':'+message.documentId,seen=diagnosticFrames.get(key)??0;
  if(seen>=3||diagnosticFrames.size>=32&&!diagnosticFrames.has(key))return;
  diagnosticFrames.set(key,seen+1);connect().postMessage(message);return;
 }
 if(sender.id===chrome.runtime.id&&!sender.tab&&message?.kind==='popup-status'){
  void (async()=>{
   let saved={};
   try{saved=(await chrome.storage?.local?.get(['dotSelection','voiceStartupDiagnostics','autoRefreshDotOnUpdate']))||{};}catch{}
   const dotLinked=validDotSelection(saved.dotSelection);
   const tabs=(await chrome.tabs.query({})).filter(tab=>!tab.incognito);
   let dotEntry=[...owners.entries()].find(([url,owner])=>isDotUrl(url)&&owner.identity===saved.dotSelection?.namespace);
   let dotOwner=dotEntry?.[1]??null;
   let dotTab=(dotOwner&&tabs.find(t=>t.id===dotOwner.tabId))||pickDotTab(tabs,null);
   if(!dotOwner&&dotTab&&dotTab.status==='complete'){
    await chrome.tabs.sendMessage(dotTab.id,{kind:'observe'},{frameId:0}).catch(()=>{});
    dotEntry=[...owners.entries()].find(([url,owner])=>isDotUrl(url)&&owner.identity===saved.dotSelection?.namespace);
    dotOwner=dotEntry?.[1]??null;
    const until=Date.now()+250;
    while(!dotOwner&&Date.now()<until){
     await new Promise(resolve=>setTimeout(resolve,50));
     dotEntry=[...owners.entries()].find(([url,owner])=>isDotUrl(url)&&owner.identity===saved.dotSelection?.namespace);
     dotOwner=dotEntry?.[1]??null;
    }
   }
   const ownerFresh=Boolean(dotOwner&&Date.now()-(dotOwner.observedAt??0)<60000);
   const [vpn,proxy]=await Promise.all([vpnState(),proxySummary()]);
   const dotBlocked=ownerFresh?tabBlocked.get(dotOwner.tabId)===true:(dotTab?tabBlocked.get(dotTab.id)===true:false);
   const hookInfo=dotTab&&dotTab.status!=='loading'
    ?await chrome.tabs.sendMessage(dotTab.id,{kind:'popup-hook-version'},{frameId:0}).catch(()=>null):null;
   const extensionVersion=chrome.runtime.getManifest?.().version||null;
   const voiceHookVersion=typeof hookInfo?.voiceHookVersion==='string'?hookInfo.voiceHookVersion:null;
   const needsTabRefresh=Boolean(dotTab&&dotTab.status==='complete'&&!dotBlocked&&needsDotHookRefresh(hookInfo,extensionVersion,dotOwner));
   const autoRefreshOnUpdate=autoRefreshEnabled(saved);
   const recentVoiceDrops=Array.isArray(saved.voiceStartupDiagnostics)
    ?saved.voiceStartupDiagnostics.slice(-3).map(d=>({at:d?.at??null,code:typeof d?.code==='string'?d.code:'unknown',elapsedMs:typeof d?.elapsedMs==='number'?d.elapsedMs:null,allocationMode:typeof d?.allocationMode==='string'?d.allocationMode:null}))
    :[];
   void refreshActionBadge();
   respond?.({
    nativeConnected:Boolean(native),
    hostStatus,
    dotLinked,
    dotOpen:Boolean(dotTab||ownerFresh),
    dotTextReady:Boolean(ownerFresh&&!dotBlocked),
    dotVoiceReady:Boolean(ownerFresh&&!dotBlocked&&dotOwner?.nativeVoice===true),
    dotBlocked,
    vpn,
    proxySummary:proxy,
    extensionVersion,
    voiceHookVersion,
    needsTabRefresh,
    autoRefreshOnUpdate,
    recentVoiceDrops,
   });
  })().catch(()=>respond?.(null));
  return true;
 }
 if(sender.id===chrome.runtime.id&&!sender.tab&&message?.kind==='popup-refresh-dot'){
  void (async()=>{
   const tabs=(await chrome.tabs.query({})).filter(tab=>!tab.incognito);
   const openDot=pickDotTab(tabs,null);
   const left=openDot?null:await sentAwayTab(DOT_URL,tabs);
   const target=openDot||left;
   if(!target){respond?.({action:'missing'});return;}
   const action=await refreshDotSafely(target,{requireHook:Boolean(openDot)});
   respond?.({action:['reloaded','navigated'].includes(action)?'refreshed':action});
  })().catch(()=>respond?.({action:'failed'}));
  return true;
 }
 if(sender.id===chrome.runtime.id&&!sender.tab&&message?.kind==='popup-open-dot'){
  void (async()=>{
   try{connect();}catch{}
   const tabs=(await chrome.tabs.query({})).filter(tab=>!tab.incognito);
   const dotEntry=[...owners.entries()].find(([url])=>isDotUrl(url));
   const dotOwner=dotEntry?.[1]??null;
   const openDot=(dotOwner&&tabs.find(t=>t.id===dotOwner.tabId))||tabs.find(t=>t.pinned===true&&isDotUrl(t.url))||tabs.find(t=>isDotUrl(t.url)||isDotUrl(t.pendingUrl));
   if(openDot){
    try{
     if(openDot.windowId!==undefined)await chrome.windows?.update?.(openDot.windowId,{focused:true});
     await chrome.tabs.update(openDot.id,{active:true});
    }catch{}
    if(openDot.status==='loading'){respond?.({action:'loading'});return;}
    const reported=await reportsAgain(openDot.id,Date.now()+1500);
    if(reported&&tabBlocked.get(openDot.id)===false){respond?.({action:'focused'});return;}
    const action=await refreshDotSafely(openDot,{requireHook:true});
    respond?.({action:action==='busy'?'focused':action});return;
   }
   const pinnedHome=tabs.find(t=>t.pinned===true&&redirectedAway(t.url)&&!tabLeased(t.id)&&t.audible!==true);
   if(pinnedHome){
    try{
     if(pinnedHome.windowId!==undefined)await chrome.windows?.update?.(pinnedHome.windowId,{focused:true});
     await chrome.tabs.update(pinnedHome.id,{active:true});
    }catch{}
    respond?.({action:await refreshDotSafely(pinnedHome)});return;
   }
   if(dotCallBusy()){respond?.({action:'busy'});return;}
   const tab=await chrome.tabs.create({url:DOTS_URL,active:true});
   if(Number.isInteger(tab?.id)){
    viaDots.set(tab.id,Date.now()+30000);
    markReturning(tab.id);
    await loadRecoveryTabs();
    recoveryTabs.add(tab.id);saveRecoveryTabs();
    respond?.({action:'created'});return;
   }
   respond?.({action:'failed'});
  })().catch(()=>respond?.({action:'failed'}));
  return true;
 }
 if(sender.id===chrome.runtime.id&&sender.frameId===0&&sender.tab&&!sender.tab.incognito&&
   isDotUrl(sender.url)&&message?.version===1&&message?.kind==='dot-load-error'&&
   message.url===sender.url&&typeof message.documentId==='string'&&message.documentId.length<=100){
  void handleDotLoadError(sender.tab.id,sender.url)
   .then(outcome=>respond?.({kind:'dot-load-error',outcome}))
   .catch(()=>respond?.({kind:'dot-load-error',outcome:'failed'}));
  return true;
 }

 // A Dot page whose script started on ChatGPT home, /dots/, or another Dot address (ChatGPT moves between routes
 // in-page after loading) keeps reporting its old sender.url. Forward observations, voice events, and load-error notices to the
 // tab's live Dot route, or re-inject when the script itself is stale.
 if(sender.id===chrome.runtime.id&&sender.frameId===0&&sender.tab&&!sender.tab.incognito&&
   (message?.kind==='observation'||message?.kind==='native-voice-event'||message?.kind==='dot-load-error')&&
   message.url!==sender.url&&(isDotUrl(sender.url)||isDotUrl(message.url))){
  if(message.kind==='observation'&&isDotUrl(sender.url))dotDrop('url-mismatch',sender,message);
  void chrome.tabs.get(sender.tab.id).then(tab=>{
   if(!tab||tab.incognito){if(message.kind==='dot-load-error')respond?.({kind:'dot-load-error',outcome:'gone'});return;}
   // The page moved to this Dot address inside the page and Chrome still names the address it was loaded at: the tab's
   // own address decides, so the report, voice event, or error notice is taken as coming from where the tab is now.
   if(isDotUrl(message.url)&&tab.url===message.url){onReceiverMessage(message,{...sender,url:tab.url,tab},respond);return;}
   if(message.kind==='dot-load-error'){respond?.({kind:'dot-load-error',outcome:'ignored'});return;}
   const at=reattached.get(tab.id)??0;
   if(message.kind==='observation'&&isDotUrl(tab.url)&&tab.url===sender.url&&Date.now()-at>10000){reattached.set(tab.id,Date.now());inject(tab.id);}
  }).catch(()=>{if(message.kind==='dot-load-error')respond?.({kind:'dot-load-error',outcome:'failed'});});
  return message.kind==='dot-load-error';
 }
 if(sender.id!==chrome.runtime.id||sender.frameId!==0||!isReceiverPage(sender.url)||!sender.tab||message?.url!==sender.url)return;
 if(isDirectoryPage(sender.url)&&message.kind==='directory-observation'){
  // Metadata frames cannot replace the same page's independent chat/voice owner.
  const allowed=['version','kind','url','documentId','observedAt','visibility','blocked','directory'];
  if(sender.tab.incognito||message.version!==1||message.kind!=='directory-observation'||Object.keys(message).some(key=>!allowed.includes(key))||
    !/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/.test(message.documentId)||typeof message.blocked!=='boolean'||
    !['visible','hidden'].includes(message.visibility)||!Number.isSafeInteger(message.observedAt)||message.observedAt>Date.now()+5000||Date.now()-message.observedAt>10000||
    !Array.isArray(message.directory)||message.directory.length>64||JSON.stringify(message).length>30000)return;
  const owner=directoryOwners.get(sender.url);
  if(owner&&owner.tabId!==sender.tab.id&&message.visibility!=='visible')return;
  directoryOwners.set(sender.url,{tabId:sender.tab.id,documentId:message.documentId});
  rememberDirectory(message,sender);
  if(!protectedTabs.has(sender.tab.id)){protectedTabs.add(sender.tab.id);chrome.tabs.update(sender.tab.id,{autoDiscardable:false}).catch(()=>protectedTabs.delete(sender.tab.id));}
  connect().postMessage(message);return;
 }
 if(!isTarget(sender.url))return;
 // Standby local receivers ask only about routing; no transcript or native
 // bridge message is needed. A missing owner asks the receiver to re-observe.
 if(message.version===1&&message.kind==='receiver-role'){
  if(!LOCAL_URL.test(sender.url)||typeof message.documentId!=='string'||message.documentId.length>100)return;
  const owner=owners.get(sender.url);
  respond?.({kind:'receiver-role',url:sender.url,documentId:message.documentId,passive:Boolean(owner&&owner.tabId!==sender.tab.id)});
  return;
 }

 const utf8Bytes=value=>{const s=JSON.stringify(value);return typeof TextEncoder==='function'?new TextEncoder().encode(s).byteLength:s.length*3;};
 if(message.version===1&&message.kind==='native-voice-event'){
  const owner=owners.get(sender.url);
  if(!owner||owner.tabId!==sender.tab.id||owner.documentId!==message.documentId||owner.identity!==message.identity||utf8Bytes(message)>80000)return;
  connect().postMessage(message);
  if(['failed','closed'].includes(message.event?.state))void restoreVoiceMute(message.event.callId);
  return;
 }
 if(message.version!==1||message.kind!=='observation')return;
 if(utf8Bytes(message)>220000){dotDrop('too-large',sender,message);return;}
 // A Dot tab is never a receiver tab for a local chat: a stale claim on it is dropped instead of silencing the Dot.
 if(receiverTabs.has(sender.tab.id)&&receiverTabs.get(sender.tab.id)!==sender.url){
  if(!isDotUrl(sender.url))return;
  dotDrop('receiver-tab',sender,message);receiverTabs.delete(sender.tab.id);saveReceiverTabs();
 }
 const owner=owners.get(sender.url);
 if(owner&&owner.tabId!==sender.tab.id&&LOCAL_URL.test(sender.url)){
  respond?.({kind:'receiver-role',url:sender.url,documentId:message.documentId,passive:true});return;
 }
 if(owner&&owner.tabId!==sender.tab.id){
  // A pinned tab showing the same Dot, or one this receiver just brought back, keeps only one tab of it open (oneDotTab);
  // once the other tab is closed, this one's next report takes over.
  if(isDotUrl(sender.url)&&message.identity&&message.identity===owner.identity&&message.blocked!==true&&sender.tab.incognito!==true&&
    (sender.tab.pinned===true||returning.has(sender.tab.id))){
   if(sender.tab.pinned===true)rememberPinnedDotTab(sender.tab.id,sender.url);
   void oneDotTab(sender.tab.id,sender.url,sender.tab.pinned===true).catch(()=>{});
  }
  // Duplicate Dot tabs used to pin routing to whichever observation arrived
  // first, even when that stale tab could not start voice or went silent. Follow
  // a visible ready tab, a healthy pinned tab, or a healthy fresh tab when the
  // previous owner stopped reporting, only while no Watch lease owns it.
  const leased=[...voiceMutes.values(),...pendingVoiceStarts].some(lease=>lease.tabId===owner.tabId);
  const ownerStale=Date.now()-(owner.observedAt??0)>25000;
  const pinnedTakeover=sender.tab.pinned===true&&message.blocked!==true&&(owner.pinned!==true||ownerStale);
  const staleTakeover=ownerStale&&message.blocked!==true;
  const readyTakeover=message.visibility==='visible'&&message.nativeVoice===true&&owner.nativeVoice!==true;
  if(!isDotUrl(sender.url)||!message.identity||message.identity!==owner.identity||leased||
    !(readyTakeover||pinnedTakeover||staleTakeover)){if(isDotUrl(sender.url))dotDrop('duplicate',sender,message);return;}
 }
 owners.set(sender.url,{tabId:sender.tab.id,documentId:message.documentId,browserDocumentId:message.documentId,incognito:sender.tab.incognito===true,identity:message.identity,nativeVoice:message.nativeVoice===true,pinned:sender.tab.pinned===true,observedAt:Date.now()});
 tabReports.set(sender.tab.id,(tabReports.get(sender.tab.id)??0)+1);
 if(isDotUrl(sender.url)){tabBlocked.set(sender.tab.id,message.blocked===true);void refreshActionBadge();}
 if(isDotUrl(sender.url)&&message.identity&&sender.tab.incognito!==true&&message.blocked!==true)rememberDotTab(sender.tab.id,sender.url);
 const pinnedNow=isDotUrl(sender.url)&&message.identity&&message.blocked!==true&&sender.tab.pinned===true&&sender.tab.incognito!==true&&rememberPinnedDotTab(sender.tab.id,sender.url);
 if(isDotUrl(sender.url)&&message.blocked!==true&&(pinnedNow||returning.has(sender.tab.id)))void oneDotTab(sender.tab.id,sender.url,pinnedNow).catch(()=>{});
 rememberDirectory(message,sender);
 rememberVisibleLocal(message,sender);
 if(LOCAL_URL.test(sender.url))respond?.({kind:'receiver-role',url:sender.url,documentId:message.documentId,passive:false});
 if(!protectedTabs.has(sender.tab.id)){protectedTabs.add(sender.tab.id);chrome.tabs.update(sender.tab.id,{autoDiscardable:false}).catch(()=>{protectedTabs.delete(sender.tab.id);chrome.action.setBadgeText({text:'TAB'});});}
 connect().postMessage(message);
}
chrome.runtime.onMessage.addListener(onReceiverMessage);
