// Sidebar discovery only: no history/composer reads, sends, model changes or voice controller.
(() => {
  const sourceUrl=location.href;
  if(!['https://chatgpt.com/','https://chatgpt.com/dots/home'].includes(sourceUrl))return;
  const version=chrome.runtime.getManifest().version;
  const previous=window.__agenticWearCloudDirectory;
  if(previous?.alive&&previous.version===version)return;
  previous?.stop();
  const documentId=crypto.randomUUID();
  let retired=false,scheduled=false,last='',lastSent=0;
  function displayed(element){
    for(let n=element;n;n=n.parentElement){
      if(n.hidden||n.getAttribute('aria-hidden')==='true')return false;
      const style=window.getComputedStyle(n);
      if(style.display==='none'||style.visibility==='hidden'||style.opacity==='0')return false;
    }
    return true;
  }
  function entries(){
    const rows=new Map();
    for(const row of document.querySelectorAll('[data-app-action-sidebar-thread-row]')){
      if(row.closest('main,[data-turn-key],[data-message-id]')||!displayed(row))continue;
      const link=row.querySelector('a[data-interactive-row-link=true]');
      const match=/^\/local\/([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})$/.exec(link?.getAttribute('href')||'');
      if(!match||row.getAttribute('data-app-action-sidebar-thread-id')!==`local:${match[1]}`)continue;
      const title=(row.getAttribute('data-app-action-sidebar-thread-title')||link.getAttribute('aria-label')||'').trim().slice(0,200);
      if(!title)continue;
      rows.set(match[1],{threadId:match[1],title,working:[...row.querySelectorAll('[role=status][aria-label="Working"]')].some(displayed)});
      if(rows.size===64)break;
    }
    return [...rows.values()];
  }
  function inspect(){
    scheduled=false;
    if(retired)return;
    if(location.href!==sourceUrl||!chrome.runtime?.id){handle.stop();return;}
    const blocked=[...document.querySelectorAll('button')].some(e=>
      /^(Log in|Sign in)$/.test(e.getAttribute('aria-label')||(e.innerText||e.textContent||'').trim())&&displayed(e));
    const payload={version:1,kind:'directory-observation',url:sourceUrl,documentId,blocked,
      visibility:document.visibilityState,directory:blocked?[]:entries()};
    const encoded=JSON.stringify(payload),now=Date.now();
    if(encoded===last&&now-lastSent<3000)return;
    last=encoded;lastSent=now;
    try{Promise.resolve(chrome.runtime.sendMessage({...payload,observedAt:now})).catch(()=>{last='';});}
    catch{handle.stop();}
  }
  function schedule(){if(!retired&&!scheduled){scheduled=true;queueMicrotask(inspect);}}
  const onCommand=(command,sender,respond)=>{
    if(sender.id!==chrome.runtime.id||command?.kind!=='observe')return;
    lastSent=0;inspect();respond({documentId});
  };
  chrome.runtime.onMessage?.addListener(onCommand);
  const observer=new MutationObserver(schedule);
  observer.observe(document.documentElement,{subtree:true,childList:true,attributes:true,
    attributeFilter:['aria-hidden','aria-label','hidden','style','class','data-app-action-sidebar-thread-title']});
  document.addEventListener('visibilitychange',schedule);
  const tick=setInterval(inspect,1000);
  const handle={alive:true,version,stop(){
    if(retired)return;
    retired=true;handle.alive=false;observer.disconnect();clearInterval(tick);
    document.removeEventListener('visibilitychange',schedule);
    try{chrome.runtime.onMessage?.removeListener(onCommand);}catch{}
  }};
  window.__agenticWearCloudDirectory=handle;
  schedule();
})();
