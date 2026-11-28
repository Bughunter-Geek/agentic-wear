// Temporary, metadata-only diagnostic. Does not grant chat/voice ownership.
(() => {
  const manifest=chrome.runtime.getManifest();
  const routes=manifest.content_scripts?.find(x=>x.js?.includes('dot-route-diagnostic.js'))?.matches??[];
  const url=location.href;
  if(!routes.includes(url)||globalThis.__awDotRouteDiagnostic===manifest.version)return;
  globalThis.__awDotRouteDiagnostic=manifest.version;
  const documentId=crypto.randomUUID();
  const count=selector=>Math.min(1000,document.querySelectorAll(selector).length);
  async function observe(){
    if(location.href!==url)return;
    const ids=[...document.querySelectorAll('main [data-message-id]')].slice(0,3)
      .map(e=>e.getAttribute('data-message-id')).filter(x=>typeof x==='string'&&/^[A-Za-z0-9_~:-]{1,240}$/.test(x));
    // Only profile controls; never message content, composer values or HTML.
    const profiles=[...document.querySelectorAll('[data-orbit-profile-trigger=true],button[aria-label="Toggle profile"]')]
      .slice(0,3).map(e=>({tag:e.tagName,label:(e.getAttribute('aria-label')??'').slice(0,96),orbit:e.getAttribute('data-orbit-profile-trigger')==='true'}));
    try{await chrome.runtime.sendMessage({kind:'dot-route-diagnostic',version:1,url,documentId,observedAt:Date.now(),
      rowIds:ids,profiles,counts:{rows:count('main article.message-row[data-message-id]'),otherRows:count('main [data-message-id]'),
        editor:count('main .ProseMirror[contenteditable=true][aria-label="Message"]'),send:count('button[aria-label="Send"]'),
        startCall:count('button[aria-label="Start call"]'),hangUp:count('button[aria-label="Hang up"]')}});}catch{}
  }
  void observe();setTimeout(observe,2000);setTimeout(observe,10000);
})();
