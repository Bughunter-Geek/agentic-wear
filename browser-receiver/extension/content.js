(() => {
  const isDotUrl=url=>/^https:\/\/chatgpt\.com\/dots\/(?:home|[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}~[a-f0-9]{32})$/.test(url);
  let dotSelection=null, selectionLoaded=false, dotSelectionRevision=0;
  const LOCAL=/^https:\/\/chatgpt\.com\/local\/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;
  const TARGET=location.href;
  const VERSION=chrome.runtime.getManifest?.().version || '0.3.20';
  if(!isDotUrl(TARGET)&&!LOCAL.test(TARGET))return;
  // The worker may inject this file into a tab that already has it (extension reload,
  // or an in-page navigation to another chat). Same URL: keep the running instance.
  // Different URL: retire the old instance so only one answers commands.
  const previous=window.__agenticWearCloudReceiver;
  if(previous&&previous.version===VERSION&&previous.url===TARGET&&previous.alive&&chrome.runtime?.id)return;
  if(previous&&previous.stop)previous.stop();
  const isDot=isDotUrl(TARGET), documentId=crypto.randomUUID();
  let scheduled=false,last='',lastSent=0,sending=false,retired=false,navigating=false,pickerRefreshPending=null,loadErrorTimer=null,loadErrorReported=false;
  let latestUntil=0,latestMoves=0,historyUntil=0,historyMoves=0,historyAt=0,historyPhase=0,historyScroll=null,feedbackLease=null,feedbackLeaseTimer;
  let observationDirty=true,cachedObservation=null,cachedBusy=false,cachedUntil=0,passiveUntil=0,lastRoleProbe=0,roleEpoch=0;
  const nativeVoice=window.AgenticWearVoiceController?.create({documentId,url:TARGET,identity:()=>location.href===TARGET?(isDot?(dotIdentity()?dotSelection.namespace:null):TARGET):null,profileLabel:()=>dotSelection?.profileLabel,idlePreparationPolicy:()=>!selectionLoaded?null:!dotSelection?false:dotIdentity()?true:null,changed:()=>schedule()});
  const chatTitle=()=>{
    const text=(document.title||'').replace(/\s*[|\u2013\u2014-]\s*ChatGPT\s*$/i,'').trim().slice(0,200);
    return text&&!/^ChatGPT$/i.test(text)?text:'Codex cloud chat';
  };
  const label=e=>e.getAttribute('aria-label')||(e.innerText||e.textContent||'').trim();
  function displayed(element){
    for(let n=element;n;n=n.parentElement){
      if(n.hidden||n.getAttribute('aria-hidden')==='true')return false;
      const style=window.getComputedStyle(n);
      if(style.display==='none'||style.visibility==='hidden'||style.opacity==='0')return false;
    }
    return true;
  }
  // Read only the app's own sidebar rows, never links or status-like text in a
  // message. The row id must agree with its exact /local/ link. No history is
  // opened here and a voice call is not evidence of generation.
  function cloudDirectory(){
    if(isDot)return [];
    const rows=new Map();
    for(const row of document.querySelectorAll('[data-app-action-sidebar-thread-row]')){
      if(row.closest('main,[data-turn-key],[data-message-id]')||!displayed(row))continue;
      const link=row.querySelector('a[data-interactive-row-link=true]');
      const href=link?.getAttribute('href')||'',match=/^\/local\/([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})$/.exec(href);
      if(!match||row.getAttribute('data-app-action-sidebar-thread-id')!==`local:${match[1]}`)continue;
      const title=(row.getAttribute('data-app-action-sidebar-thread-title')||link.getAttribute('aria-label')||'').trim().slice(0,200);
      if(!title)continue;
      rows.set(match[1],{threadId:match[1],title,working:[...row.querySelectorAll('[role=status][aria-label="Working"]')].some(displayed)});
      if(rows.size>=64)break;
    }
    return [...rows.values()];
  }
  const TEXT_EXCLUDED='.turn-action-controls,.message-inline-actions,[data-markdown-copy="exclude"],button,script,style,svg,[role=tooltip],[aria-hidden=true],[class*=sr-only]';
  // Read the live tree without allocating a detached copy on every observation.
  // A bounded result also bounds text allocation for very large messages.
  const clean=(e,excluded)=>{
    if(!e)return '';
    const editable=e.getAttribute('contenteditable')==='true';
    const skip=n=>n.nodeType===1&&(excluded?.has(n)||n.matches(TEXT_EXCLUDED)||editable&&n.matches('br.ProseMirror-trailingBreak'));
    let text='',overflow=false;
    const append=value=>{
      if(!text)value=value.trimStart();
      const remaining=4000-text.length;
      text+=value.slice(0,remaining);
      overflow=overflow||/\S/.test(value.slice(remaining));
    };
    const stack=[{node:e}];
    while(stack.length&&!overflow){
      const {node,after}=stack.pop();
      if(after){append('\n');continue;}
      if(node.nodeType===3){append(node.textContent||'');continue;}
      if(node!==e&&skip(node))continue;
      if(editable&&node.nodeName==='BR'){append('\n');continue;}
      if(editable&&node!==e&&/^(P|DIV)$/.test(node.nodeName)){
        let next=node.nextSibling;while(next&&skip(next))next=next.nextSibling;
        if(next&&!(next.nodeType===3&&next.textContent.startsWith('\n'))&&next.nodeName!=='BR')stack.push({after:true});
      }
      for(let child=node.lastChild;child;child=child.previousSibling)stack.push({node:child});
    }
    return overflow?text:text.trimEnd();
  };
  // Current native queued-message component: an accessible preview and its
  // Delete action share a row. These rows are NOT posted conversation turns.
  const QUEUE_PREVIEW='[role="group"][aria-label^="Preview queued message "]';
  const queueNodes=new WeakMap();let nextQueueNode=0;
  function nativeQueueRows(){
    if(isDot)return [];
    const root=composerRoot(editor());if(!root)return [];
    const rows=[],seen=new Set();
    const add=(row,body)=>{
      if(!row||row===root||seen.has(row)||!root.contains(row)||row.closest('[data-turn-key],[data-message-id]')||!displayed(row)||
        !row.querySelector('button[aria-label="Delete queued message"]'))return;
      seen.add(row);
      const text=body?clean(body):'';
      let id=queueNodes.get(row);if(!id){id=`browser-queue:${documentId}:${++nextQueueNode}`;queueNodes.set(row,id);}
      const retry=row.querySelector('button[aria-label="Retry"]');
      const pending=[...row.querySelectorAll('[role="status"]')].some(e=>(e.textContent||'').trim()==='Sending');
      const warning=!!row.querySelector('.text-warning');
      const state=retry?(retry.disabled||retry.getAttribute('aria-disabled')==='true'?'uncertain':'blocked'):pending?'sending':
        warning?'uncertain':row.querySelector('button[aria-label="Steer"]')?'queued':'uncertain';
      rows.push({row,id,text,state,failed:Boolean(!pending&&(retry||warning))});
    };
    for(const preview of root.querySelectorAll(QUEUE_PREVIEW)){
      if(preview.closest('[data-turn-key],[data-message-id]')||!displayed(preview))continue;
      let row=preview.parentElement;
      while(row&&row!==root&&row.querySelectorAll(QUEUE_PREVIEW).length===1&&!row.querySelector('button[aria-label="Delete queued message"]'))row=row.parentElement;
      if(row&&row.querySelectorAll(QUEUE_PREVIEW).length===1)add(row,preview.querySelector('[data-tooltip-overflow-target]')||preview);
    }
    // The native shared Row predates accessible preview groups. Its Delete
    // action anchors this fallback to queue chrome, never quoted chat content.
    for(const remove of root.querySelectorAll('button[aria-label="Delete queued message"]')){
      const row=remove.closest('.group.flex.items-center.justify-between');
      add(row,row?.querySelector('.flex-1.overflow-hidden.py-1.leading-5.wrap-anywhere'));
    }
    return rows.slice(0,16);
  }
  function readBrowserQueue(){
    const queue=[];let bytes=2;
    for(const {row:_row,...entry} of nativeQueueRows()){
      const matches=[...sendClaims.entries()].filter(([,claim])=>claim.queuedId===entry.id&&claim.text===entry.text);
      const value=matches.length===1?{...entry,watchRequestId:matches[0][0]}:entry;
      const size=utf8Size(JSON.stringify(value))+1;
      if(bytes+size>64000)break;
      queue.push(value);bytes+=size;
    }
    return queue;
  }
  const stopped=()=>{const queue=nativeQueueRows();return [...document.querySelectorAll('button')].some(b=>{
    const active=/^Stop(?: generating| response)?$/.test(label(b))||(!isDot&&label(b)==='Steer'&&!b.closest('[data-turn-key],[data-message-id]')&&composerRoot(editor())?.contains(b));
    if(!active||b.disabled||b.getAttribute('aria-disabled')==='true'||queue.some(entry=>entry.row.contains(b)))return false;
    for(let n=b;n;n=n.parentElement){
      if(n.hidden||n.getAttribute('aria-hidden')==='true')return false;
      const style=window.getComputedStyle(n);
      if(style.display==='none'||style.visibility==='hidden'||style.opacity==='0')return false;
    }
    return true;
  });};
  const editor=()=>{
    const matches=[...document.querySelectorAll(isDot?'main .ProseMirror[contenteditable=true][aria-label="Message"]':'main .ProseMirror[contenteditable=true][data-codex-composer=true]')];
    return matches.length===1?matches[0]:null;
  };
  const composerRoot=composer=>composer?.closest('[data-codex-composer-root]')||composer?.closest('main');
  const HISTORY_ROW='[data-turn-key],[data-message-id],article.message-row';
  const attachmentScope=composer=>composer?.closest?.('[data-codex-composer-root],form')||composerRoot(composer);
  const composerFileInputs=(composer,mimeType)=>{
    const filterInputs=scope=>scope?[...scope.querySelectorAll('input[type="file"]')].filter(input=>{
      if(input.disabled||input.closest(HISTORY_ROW))return false;
      if(!mimeType)return true;
      const accept=(input.getAttribute('accept')||'').trim().toLowerCase();
      if(!accept)return true;
      const tokens=accept.split(',').map(s=>s.trim()).filter(Boolean);
      const isImg=mimeType==='image/png'||mimeType==='image/jpeg';
      const isVid=mimeType==='video/mp4';
      return tokens.some(t=>t===mimeType||t==='*/*'||(isImg&&t==='image/*')||(isVid&&t==='video/*')||(mimeType==='image/png'&&t==='.png')||(mimeType==='image/jpeg'&&(t==='.jpg'||t==='.jpeg'))||(isVid&&t==='.mp4'));
    }):[];
    const primary=filterInputs(attachmentScope(composer));
    return primary.length?primary:filterInputs(composerRoot(composer));
  };
  const composerRemoveAttachmentButtons=composer=>{
    const scope=attachmentScope(composer);if(!scope)return [];
    return [...scope.querySelectorAll('button')].filter(b=>{
      if(b.closest(HISTORY_ROW)||b.closest('[data-queue-preview],.group.flex.items-center.justify-between,nav,header,[role="menu"],[role="listbox"]'))return false;
      const text=label(b)||(b.getAttribute('title')||'').trim();
      if(!text||text==='Delete queued message')return false;
      return /^(?:Remove(?:\s+.*)?|Delete\s+(?:attachment|file|image|video))$/i.test(text)&&displayed(b);
    });
  };
  const composerAttachmentMarkers=(composer,expectedFilename)=>{
    const scope=attachmentScope(composer);if(!scope)return [];
    const nodes=[...scope.querySelectorAll('img[src^="blob:"],img[src^="data:image/"],video[src^="blob:"],[data-testid*="attachment-tile" i],[data-testid*="attachment-item" i],[data-testid*="attachment-card" i],[data-testid*="attachment-thumbnail" i],[data-testid*="file-tile" i],[data-testid*="image-thumbnail" i],[data-testid*="upload-progress" i]')].filter(el=>
      !el.closest(HISTORY_ROW)&&!el.closest('.ProseMirror')&&displayed(el));
    if(nodes.length||!expectedFilename)return nodes;
    return [...scope.querySelectorAll('div,span')].filter(el=>
      !el.children.length&&!el.closest(HISTORY_ROW)&&!el.closest('.ProseMirror')&&
      (el.textContent||'').trim()===expectedFilename&&displayed(el));
  };
  const composerAttachmentUploading=composer=>{
    const scope=attachmentScope(composer);if(!scope)return false;
    return [...scope.querySelectorAll('[role="progressbar"],[aria-label*="Uploading" i],[data-testid*="upload-progress" i]')].some(el=>
      !el.closest(HISTORY_ROW)&&!el.closest('.ProseMirror')&&displayed(el));
  };
  const hasComposerAttachments=(composer,expectedFilename)=>Boolean(composer&&(composerRemoveAttachmentButtons(composer).length||composerAttachmentMarkers(composer,expectedFilename).length||composerAttachmentUploading(composer)));
  const editorUsable=composer=>Boolean(composer&&displayed(composer)&&!composer.closest('[inert]')&&composer.getAttribute('aria-disabled')!=='true');
  function taskControl(taking){
    if(isDot)return null;
    const name=taking?'Take over':'Return control',pressed=taking?'false':'true';
    const matches=[...document.querySelectorAll('main button')].filter(b=>label(b)===name&&b.getAttribute('aria-pressed')===pressed&&
      !b.closest('[data-turn-key],[data-message-id]')&&displayed(b)&&!b.disabled&&b.getAttribute('aria-disabled')!=='true');
    return matches.length===1?matches[0]:null;
  }
  const voiceBusy=()=>[...document.querySelectorAll('button')].some(b=>/^(Hang up|End voice chat|Stop voice chat|End Voice|Ending voice chat|Cancel voice chat)$/.test(label(b))&&displayed(b));
  function nativeReconnecting(){
    if(isDot)return false;
    // Native composer chrome only: quoted words inside a chat are not a
    // connection signal. Keep readable history while withholding send readiness.
    return [...document.querySelectorAll('main [role=status],main [role=alert],main span,main div')].some(e=>
      !e.children.length&&!e.closest('[data-turn-key],[data-message-id],[data-user-message-bubble=true]')&&
      /^Reconnecting to ChatGPT(?:\.\.\.|…)?$/.test((e.textContent||'').trim())&&displayed(e));
  }
  function compacting(){
    if(isDot)return false;
    return [...document.querySelectorAll('main [role=status],main span,main div')].some(e=>
      !e.children.length&&!e.closest('[data-turn-key],[data-message-id],[data-user-message-bubble=true],.ProseMirror')&&
      /^(?:Compacting chat|Compacting conversation|Optimizing (?:the )?conversation)(?:\s*[·—–-]\s*This can take a few minutes)?(?:\.\.\.|…)?$/i.test((e.textContent||'').trim())&&displayed(e));
  }
  const queuePaused=()=>nativeQueueRows().some(entry=>entry.state==='blocked'||entry.state==='uncertain');
  const canReply=()=>{const composer=editor();return !queuePaused()&&!nativeReconnecting()&&!clean(composer)&&!hasComposerAttachments(composer)&&(editorUsable(composer)||!isDot&&!!taskControl(true)&&!voiceBusy());};
  function submissionButton(composer){
    const root=composerRoot(composer);if(!root)return null;
    const queue=nativeQueueRows();
    // A working Codex chat calls its follow-up action Steer. Never substitute
    // Stop, a transcript button, a hidden control or an arbitrary submit button.
    const buttons=[...root.querySelectorAll(isDot?'button[aria-label="Send"]':'button[aria-label="Send"],button[aria-label="Steer"]')]
      .filter(b=>!b.closest('[data-turn-key],[data-message-id]')&&!queue.some(entry=>entry.row.contains(b))&&displayed(b)&&!b.disabled&&b.getAttribute('aria-disabled')!=='true');
    return buttons.length===1?buttons[0]:null;
  }
  function dotIdentity(){
    const rows=[...document.querySelectorAll('main article.message-row[data-message-id]')];
    if(!dotSelection)return false;
    const namespace=dotSelection.namespace;
    return rows.length>0 && rows.every(e=>e.dataset.messageId.startsWith(`${namespace}~${namespace}~CalpicoMessage~`)) &&
      [...document.querySelectorAll('[data-orbit-profile-trigger=true]')].some(e=>
        ['Open '+dotSelection.profileLabel,'Close '+dotSelection.profileLabel].includes(e.getAttribute('aria-label')));

  }
  // During the original Dot send, absent elements or one newly-rendered
  // provisional user row can be a render gap. A known foreign identity is
  // never treated as a gap, and no post is accepted while the gap exists.
  function dotSendIdentity(expected,revision,baselineRows,text,allowPending=false,attachmentFilename=null){
    if(!expected||!dotSelection||dotSelectionRevision!==revision||
       dotSelection.namespace!==expected.namespace||dotSelection.profileLabel!==expected.profileLabel)return 'selection-changed';
    const rows=[...document.querySelectorAll('main article.message-row[data-message-id]')];
    const other=rows.filter(e=>!e.dataset.messageId.startsWith(`${expected.namespace}~${expected.namespace}~CalpicoMessage~`));
    const profiles=[...document.querySelectorAll('[data-orbit-profile-trigger=true]')];
    const wanted=['Open '+expected.profileLabel,'Close '+expected.profileLabel];
    if(!profiles.some(e=>wanted.includes(e.getAttribute('aria-label'))))
      return profiles.some(e=>e.getAttribute('aria-label'))?'profile-conflict':'profile-missing';
    if(other.length){
      if(!allowPending)return 'rows-conflict';
      const encoded=other.find(e=>e.dataset.messageId.includes('~CalpicoMessage~'));
      let partial=null;
      if(encoded){
        const parts=encoded.dataset.messageId.split('~');
        partial=parts[0]===expected.namespace?'first':parts[1]===expected.namespace?'second':null;
        if(!partial)return 'rows-foreign';
      }
      const ids=new Set(rows.map(e=>e.dataset.messageId));
      if(!baselineRows?.size||[...baselineRows].some(id=>!ids.has(id)))return 'rows-anchor-lost';
      if(other.length!==1||baselineRows.has(other[0].dataset.messageId))return 'rows-multiple';
      if(!other[0].classList.contains('self'))return 'rows-role';
      const bodyEl=other[0].querySelector('.message-body'),body=clean(bodyEl);
      // Some provisional video rows render the verified filename before the caption.
      // This only keeps waiting for the definitive native row and its exact identity.
      const captionAfterFilename=attachmentFilename&&body.startsWith(attachmentFilename)&&
        body.slice(attachmentFilename.length).trim()===text;
      const hasAttachmentBody=Boolean(bodyEl&&(text.includes(body)||body.startsWith(text)||captionAfterFilename)&&bodyEl.querySelector('video,img,[data-testid*="attachment" i],[data-testid*="file" i],[data-testid*="media" i]'));
      if(body&&body!==text&&!hasAttachmentBody)return 'rows-text';
      return partial?`rows-pending-${partial}`:'rows-pending';
    }
    return rows.length?'ready':'rows-missing';
  }
  function questionReplyText(bubble){
    // Completed Question replies are rendered as a muted title span followed
    // by the user's answer. Keep raw text for delivery receipts; only the Watch
    // display uses this separated, quoted representation.
    const rows=[...bubble.querySelectorAll('div.flex.flex-col.gap-1')];
    const parts=[];
    for(const row of rows){
      const titles=[...row.children].filter(e=>e.tagName==='SPAN'&&e.classList.contains('whitespace-pre-wrap')&&e.classList.contains('text-text/60'));
      if(titles.length!==1)return null;
      const title=clean(titles[0]);if(!title||title.length>1000)return null;
      const excluded=new Set([...row.children].filter(e=>e.classList.contains('text-text/60')||e.classList.contains('text-text/30')));
      const answer=clean(row,excluded);if(!answer)return null;
      parts.push(`> ${title.replace(/\n/g,'\n> ')}\n\n**Your answer**\n${answer}`);
    }
    if(!parts.length||parts.length>4)return null;
    // Unknown extra message content must not disappear from the projection.
    return clean(bubble,new Set(rows))?null:parts.join('\n\n').slice(0,4000);
  }
  function cloudReplyForActions(turn, actions) {
    if (actions.closest('[data-turn-key]') !== turn ||
        actions.closest('[data-user-message-bubble="true"], [data-markdown-text-style]')) return '';
    const message = actions.closest('[data-history-message-id]');
    if (message?.closest('[data-local-conversation-final-assistant="true"]') && actions.querySelector('button')) {
      const bodies = [...message.querySelectorAll('[data-markdown-text-style="assistant-message"]')]
        .filter(body => body.closest('[data-history-message-id]') === message);
      if (bodies.length) return bodies.map(body => clean(body)).filter(Boolean).join('\n\n').slice(0, 4000);
    }
    // Earlier cloud pages identify the final answer only by its rating control.
    const rated = [...actions.querySelectorAll('button')].some(button =>
      /^(Rate response|Remove good response feedback|Remove bad response feedback)$/.test(label(button)));
    return rated ? clean(actions.parentElement) : '';
  }
  function readTurns(){
    if(isDot){
      if(!dotIdentity())return [];
      // Dot keeps newest-first DOM order and flips it visually; order by on-screen top (oldest first) so the newest 20 are kept oldest->newest. Ties keep DOM order.
      const rows=[...document.querySelectorAll('main article.message-row[data-message-id]')].map((row,i)=>({row,i,top:row.getBoundingClientRect().top}))
        .sort((a,b)=>(a.top-b.top)||(a.i-b.i)).map(x=>x.row);
      return rows.filter(row=>/~Sentinel_[a-f0-9]{32}$/.test(row.dataset.messageId)).slice(-120).flatMap(row=>{
        const match=/~Sentinel_([a-f0-9]{32})$/.exec(row.dataset.messageId);
        if(!match)return [];
        const body=row.querySelector('.message-body'), user=row.classList.contains('self');
        const complete=user||!!body?.querySelector('[data-action="reply"]');
        return [{id:`dot-${match[1]}`,role:user?'user':'assistant',reply:clean(body),completed:complete,
          evidence:complete?'response-actions-without-stop':null}];
      });
    }
    const roots=[...document.querySelectorAll('[data-turn-key]')].filter(root=>/^history-content:turn:([a-f0-9-]{36})$/.test(root.getAttribute('data-turn-key')));
    const generating=stopped();
    return roots.slice(-60).flatMap(root=>{
      const match=/^history-content:turn:([a-f0-9-]{36})$/.exec(root.getAttribute('data-turn-key'));
      if(!match)return [];
      const prompts=[...root.querySelectorAll('[data-user-message-bubble=true]')].map((e,i)=>{
        const displayText=questionReplyText(e);
        return {id:(e.closest('[data-content-search-unit-key]')?.getAttribute('data-content-search-unit-key')||`${match[1]}:${i}`),text:clean(e),
          ...(displayText?{displayText}:{})};
      }).filter(p=>p.text).slice(-10);
      const replies=[...root.querySelectorAll('.turn-action-controls')]
        .map(actions=>cloudReplyForActions(root,actions)).filter(Boolean);
      // Stop/Steer belongs to the newest turn. Earlier final answers remain
      // history while a desktop reply or Watch follow-up is being processed.
      const complete=(!generating||root!==roots.at(-1))&&replies.length>0;
      return [{id:match[1],prompts,reply:replies.at(-1)||'',completed:complete,evidence:complete?'response-actions-without-stop':null}];
    });
  }
  const loginButtonPresent=()=>[...document.querySelectorAll('button')].some(e=>/^(Log in|Sign in)$/.test(label(e)));
  function pageBlocked(){return location.href!==TARGET || loginButtonPresent() || /Couldn['’]t load (?:messages|your dot)/i.test(document.body?.innerText||'');}
  function blocked(){return pageBlocked() || (isDot&&!dotIdentity());}
  let retriedCloudHistory = false;
  function retryCloudHistory(composer) {
    if (isDot || retriedCloudHistory || retired || navigating || sending || learning ||
        location.href !== TARGET || !editorUsable(composer)) return;
    const footer = composer.closest('[data-thread-scroll-footer]');
    const banners = footer?.querySelectorAll('[data-thread-composer-backdrop] aside[role="alert"]');
    if (banners?.length !== 1) return;
    const banner = banners[0], buttons = banner.querySelectorAll('button');
    if (banner.closest('[data-turn-key],[data-history-message-id],[contenteditable="true"]') ||
        !/^Couldn['’]t load messages$/i.test(clean(banner)) || buttons.length !== 1) return;
    const retry = buttons[0];
    if (retry.type !== 'button' || label(retry) !== 'Retry' || retry.disabled ||
        retry.getAttribute('aria-disabled') === 'true' || !displayed(retry) ||
        loginButtonPresent() || stopped() || voiceBusy() || nativeVoice?.busy?.() ||
        clean(composer) || hasComposerAttachments(composer) || nativeQueueRows().length) return;
    // This footer action reloads history. Leave send controls and unresolved errors alone.
    retriedCloudHistory = true;
    retry.click();
  }
  function dotLoadError(){
    if([...document.querySelectorAll('button')].some(e=>/^(Log in|Sign in)$/.test(label(e))&&displayed(e)))return false;
    return /Couldn['’]t load (?:messages|your dot)/i.test((document.querySelector('main')||document.body)?.innerText||'');
  }
  function checkDotLoadError(){
    if(!isDot||retired||navigating||!selectionLoaded||!dotSelection){
      if(loadErrorTimer){clearTimeout(loadErrorTimer);loadErrorTimer=null;}
      return;
    }
    if(dotIdentity()||voiceBusy()){
      if(loadErrorTimer){clearTimeout(loadErrorTimer);loadErrorTimer=null;}
      if(dotIdentity())loadErrorReported=false;
      return;
    }
    if(!dotLoadError()){
      if(loadErrorTimer){clearTimeout(loadErrorTimer);loadErrorTimer=null;}
      return;
    }
    if(loadErrorReported||loadErrorTimer)return;
    loadErrorTimer=setTimeout(()=>{
      loadErrorTimer=null;
      if(!isDot||retired||navigating||!selectionLoaded||!dotSelection||dotIdentity()||voiceBusy()||!dotLoadError()||loadErrorReported)return;
      if(!chrome.runtime?.id||location.href!==TARGET){handle.stop();return;}
      loadErrorReported=true;
      try{Promise.resolve(chrome.runtime.sendMessage({version:1,kind:'dot-load-error',url:TARGET,documentId})).catch(()=>{loadErrorReported=false;});}
      catch{loadErrorReported=false;}
    },1500);
  }
  // ---- Model / reasoning selection (Codex cloud pages only; Dot never uses any of this) ----
  // Radix menu structure observed on the real page; see the build 89 contract.
  const MODEL_NAME=/^[A-Za-z0-9_.:/ -]{1,64}$/;
  let lastModelControl=null,catalogModel=null,models=[],efforts=[],maxEffort=null,idlePickerReadAttempted=false,lastInteraction=0,selfDriving=false,learning=null,committedEffort=null;
  let modelsObservedAt=0,modelsComplete=false,effortTimes=[],pickerRevision=0,pickerSignature='',pickerRefreshMenu=null;
  const PICKER_AGE_MS=60000;
  const effortValue=label=>norm(label).toLowerCase()==='extra high'?'xhigh':norm(label).toLowerCase().replace(/\s+/g,'-');
  const namedEffort=label=>!!label&&!/^(Unknown|Level \d+)$/i.test(label)&&/^[a-z0-9_.:-]{1,64}$/.test(effortValue(label));
  const LEARN_QUIET_MS=10000;
  // Real user activity in the page (our own synthetic events are ignored via selfDriving).
  const interactionEvents=['pointerdown','pointermove','mousedown','keydown','wheel','touchstart'];
  const onInteraction=event=>{if(!retired&&(!selfDriving||event.isTrusted)){lastInteraction=Date.now();latestUntil=0;historyUntil=0;historyScroll=null;pickerRefreshPending=null;}};
  for(const type of interactionEvents)document.addEventListener(type,onInteraction,{capture:true,passive:true});
  // Explicit Watch opens hydrate virtualized history in a hidden, idle page.
  // Publish its current/latest window first; then traverse older windows with
  // overlap. The host accumulates exact turn identities without replaying alerts.
  // Never reload, click controls, alter an input, focus a tab or start a call.
  function followLatest(){
    if(!historyUntil)return;
    if(retired||location.href!==TARGET||document.visibilityState!=='hidden'||Date.now()-lastInteraction<10000||
       blocked()||voiceBusy()||clean(editor())||stopped()){
      historyUntil=0;historyScroll=null;return;
    }
    if(sending||learning||selfDriving||openMenuEl())return;
    if(Date.now()>=historyUntil){
      if(historyScroll?.isConnected){
        const reverse=window.getComputedStyle(historyScroll).flexDirection==='column-reverse';
        const top=reverse?0:Math.max(0,historyScroll.scrollHeight-historyScroll.clientHeight);
        if(typeof historyScroll.scrollTo==='function')historyScroll.scrollTo({top,behavior:'instant'});else historyScroll.scrollTop=top;
      }
      historyUntil=0;historyScroll=null;return;
    }
    if(Date.now()-historyAt<600)return;
    const roots=[...document.querySelectorAll(isDot?'main article.message-row[data-message-id]':'main [data-turn-key]')]
      .filter(root=>isDot||/^history-content:turn:[a-f0-9-]{36}$/.test(root.getAttribute('data-turn-key')));
    if(!roots.length)return;
    let scroller=null;
    for(let node=roots[0].parentElement;node&&node!==document.body;node=node.parentElement){
      if(!roots.every(root=>node.contains(root)))continue;
      const style=window.getComputedStyle(node);
      if(/^(auto|scroll)$/.test(style.overflowY)&&node.clientHeight>0&&node.scrollHeight>node.clientHeight+2){scroller=node;break;}
    }
    if(!scroller)return;
    const reverse=window.getComputedStyle(scroller).flexDirection==='column-reverse';
    const newest=reverse?0:Math.max(0,scroller.scrollHeight-scroller.clientHeight);
    const move=top=>{if(typeof scroller.scrollTo==='function')scroller.scrollTo({top,behavior:'instant'});else scroller.scrollTop=top;historyAt=Date.now();};
    if(!historyScroll){historyScroll=scroller;historyPhase=0;move(newest);return;}
    if(historyScroll!==scroller){historyUntil=0;historyScroll=null;return;}
    if(historyPhase===0){historyPhase=1;historyAt=Date.now();return;}
    if(historyMoves>=12){move(newest);historyUntil=0;historyScroll=null;return;}
    const oldest=reverse?-Math.max(0,scroller.scrollHeight-scroller.clientHeight):0;
    const next=reverse?Math.max(oldest,scroller.scrollTop-scroller.clientHeight*0.7):Math.max(0,scroller.scrollTop-scroller.clientHeight*0.7);
    if(Math.abs(next-scroller.scrollTop)<2){
      // Wait for lazy history to extend the edge before restoring the latest view.
      if(historyPhase++<4){historyAt=Date.now();return;}
      move(newest);historyUntil=0;historyScroll=null;return;
    }
    historyPhase=1;historyMoves++;move(next);
  }
  const aliases=new Map();
  // Yield a task so React can commit without a chained background-page timer.
  // A frozen page may still resume late; callers must check their deadline.
  const nextTask=()=>new Promise(resolve=>{
    const channel=new MessageChannel();
    channel.port1.onmessage=()=>{channel.port1.close();channel.port2.close();resolve();};
    channel.port2.postMessage(null);
  });
  const norm=s=>(s||'').replace(/\s+/g,' ').trim();
  const text=e=>norm(e.innerText||e.textContent);
  function modelButton(){
    if(isDot)return null;
    if(openMenuEl()&&lastModelControl?.isConnected)return lastModelControl;
    const candidate=b=>{
      const name=b.getAttribute('aria-label')||visiblePair(b)?.model||text(b);
      return /^(Loading model|GPT(?:-|\s)|Daybreak(?:\s|$)|Auto(?:\s|$))/i.test(name)||models.some(m=>name===m||name.startsWith(m+' '));
    };
    // The model popover can be portalled outside main. Permission menus beside
    // the composer are not model controls, even when they are the only menu.
    for(let el=editor();el&&el!==document.body;el=el.parentElement){
      const near=[...el.querySelectorAll('button, [role=button]')].filter(candidate);
      if(near.length===1)return lastModelControl=near[0];if(near.length>1)return null;
    }
    const all=[...document.querySelectorAll('button, [role=button]')].filter(candidate);
    return all.length===1?(lastModelControl=all[0]):null;
  }
  function parseModelText(value){
    const known=[...models].sort((a,b)=>b.length-a.length).find(m=>value===m||value.startsWith(m+' '));
    if(known)return {model:known,label:value.slice(known.length).trim()};
    const i=value.lastIndexOf(' ');
    return i<0?{model:value,label:''}:{model:value.slice(0,i),label:value.slice(i+1)};
  }
  const effortIndexOf=label=>{
    if(!label)return null;
    const key=label.toLowerCase(),i=efforts.findIndex(l=>l&&l.toLowerCase()===key);
    return i>=0?i:(aliases.has(key)?aliases.get(key):null);
  };
  // Hidden = aria-hidden, display:none, visibility:hidden or opacity 0 on the element or any ancestor up to the button.
  function hiddenWithin(el,root){
    for(let n=el;n&&n!==root.parentElement;n=n.parentElement){
      if(n.getAttribute&&n.getAttribute('aria-hidden')==='true')return true;
      const style=window.getComputedStyle(n);
      if(style.display==='none'||style.visibility==='hidden'||Number(style.opacity)===0)return true;
    }
    return false;
  }
  // Real button: the model name is the first visible leaf; the current effort label is a
  // leaf with an sr-only class; the global effort names are hidden leaves. Older shape:
  // a visible element with exactly two leaf children (model, effort).
  function visiblePair(button){
    const leaves=[...button.querySelectorAll('*')].filter(e=>!e.children.length&&norm(e.textContent));
    const srLeaf=leaves.find(e=>e.matches('[class*=sr-only]')&&!hiddenWithin(e,button)&&!e.parentElement.closest('[class*=sr-only]'));
    if(srLeaf){
      const modelLeaf=leaves.find(e=>e!==srLeaf&&!e.closest('[class*=sr-only]')&&!hiddenWithin(e,button));
      if(modelLeaf)return {model:norm(modelLeaf.textContent),label:norm(srLeaf.textContent)};
    }
    for(const el of button.querySelectorAll('*')){
      if(el.children.length!==2||el.closest('[class*=sr-only]'))continue;
      const [a,b]=el.children;
      if(a.children.length||b.children.length)continue;
      const model=norm(a.textContent),label=norm(b.textContent);
      if(model&&label)return {model,label};
    }
    return null;
  }
  function readButtonCurrent(){
    const button=modelButton();if(!button)return null;
    const value=text(button);if(!value||/^(Loading model|Select effort$)/i.test(value))return null;
    const explicit=button.getAttribute('aria-label');
    const pair=explicit&&/^(GPT(?:-|\s)|Daybreak(?:\s|$)|Auto(?:\s|$))/i.test(explicit)?parseModelText(norm(explicit)):visiblePair(button);
    if(pair&&/^Loading/i.test(pair.model))return null;
    const parsed=pair||parseModelText(value);
    if(!MODEL_NAME.test(parsed.model))return null;
    const label=parsed.label.slice(0,64);
    return {model:parsed.model,label,index:catalogModel===parsed.model?effortIndexOf(label):null};
  }
  function readCurrent(){
    const current=readButtonCurrent();if(!current)return null;
    if(committedEffort&&(Date.now()-committedEffort.at>=PICKER_AGE_MS||
      committedEffort.model!==current.model||committedEffort.buttonLabel!==current.label||catalogModel!==current.model))committedEffort=null;
    // The native button can say Medium while its committed slider says
    // Standard at position 2 of 5. This is fresh position/label evidence,
    // never a hardcoded equivalence between those words.
    return committedEffort?{...current,label:committedEffort.label,index:committedEffort.index}:current;
  }
  const openMenuEl=()=>document.querySelector('[role=menu][data-state=open]');
  const radioName=r=>r.getAttribute('aria-label')||text(r);
  function readMenu(menu){
    const slider=menu.querySelector('[role=slider]');
    const sliderState=slider?{min:Number(slider.getAttribute('aria-valuemin')),max:Number(slider.getAttribute('aria-valuemax')),now:Number(slider.getAttribute('aria-valuenow'))}:null;
    const radios=[...menu.querySelectorAll('[role=menuitemradio]')];
    const selected=radios.find(r=>r.getAttribute('aria-checked')==='true'||r.dataset.modelSelected==='true');
    const statusEl=menu.querySelector('span[role=status]');
    const m=statusEl&&/^(.*),\s*(\d+)\s+of\s+(\d+)\.?$/.exec(text(statusEl));
    const status=m?{...parseModelText(m[1]),pos:Number(m[2]),total:Number(m[3])}:null;
    return {slider:sliderState,radios,offeredModels:radios.filter(r=>r.getAttribute('aria-disabled')!=='true'&&!r.hasAttribute('disabled')).map(radioName),model:selected?radioName(selected):(status?status.model:null),status};
  }
  function exactSliderChoice(state,model,index,label){
    return state.model===model&&state.status?.model===model&&state.slider?.now===index&&
      state.status.pos===index+1&&state.status.total===state.slider.max+1&&state.status.label===label&&namedEffort(label);
  }
  function rememberClosedEffort(state){
    const current=readButtonCurrent(),index=state.slider?.now,label=state.status?.label;
    if(openMenuEl()||!current||!Number.isInteger(index)||index<0||index>9||
      !exactSliderChoice(state,current.model,index,label)||catalogModel!==current.model)return false;
    rememberEffort(index,label);
    committedEffort={model:current.model,index,label,buttonLabel:current.label,at:Date.now()};
    return true;
  }
  // Animation leaves contain a global vocabulary, including efforts this model
  // does not offer. Only the menu's observed position/label pair establishes a
  // choice. A fresh observation replaces any older mapping for that label.
  function rememberEffort(index,label){
    if(!Number.isInteger(index)||index<0||index>9||!namedEffort(label))return;
    for(let i=0;i<efforts.length;i++)if(i!==index&&efforts[i]?.toLowerCase()===label.toLowerCase()){efforts[i]='';effortTimes[i]=0;}
    efforts[index]=label;
    effortTimes[index]=Date.now();
    aliases.clear();efforts.forEach((name,i)=>{if(name)aliases.set(name.toLowerCase(),i);});
  }
  // Remember everything an open menu shows. Read-only: never changes a setting.
  function learnFromMenu(menu){
    return learnFromState(readMenu(menu));
  }
  function learnFromState(state){
    if(state.radios.length){
      const names=state.offeredModels.filter(name=>!/^Default/i.test(name));
      models=[...new Set(names.filter(name=>MODEL_NAME.test(name)))].slice(0,24);
      modelsComplete=names.length<=24&&names.every(name=>MODEL_NAME.test(name));modelsObservedAt=Date.now();
    }
    const buttonCurrent=readCurrent();
    // Opening the real menu changes the button label to "Select effort".
    // Its selected radio/status is authoritative while the popover is open.
    const current=state.model?{model:state.model,label:state.status?.label||(buttonCurrent?.model===state.model?buttonCurrent.label:'')}:buttonCurrent;
    if(current&&catalogModel!==current.model){catalogModel=current.model;efforts=[];effortTimes=[];maxEffort=null;aliases.clear();}
    if(state.slider&&Number.isFinite(state.slider.max)&&state.slider.max>=0&&state.slider.max<=9){
      if(maxEffort!==null&&maxEffort!==state.slider.max){efforts=[];effortTimes=[];aliases.clear();}
      maxEffort=state.slider.max;
    }
    if(current?.label&&state.slider&&state.status?.model===current.model&&state.status.pos===state.slider.now+1&&state.status.total===state.slider.max+1)
      rememberEffort(state.slider.now,current.label);
    return state;
  }
  async function openMenu(deadline=Date.now()+2500,canContinue=()=>true){
    if(Date.now()>=deadline||!canContinue())return false;
    if(openMenuEl())return true;
    const button=modelButton();if(!button)return false;
    const fire=(type,Ctor)=>button.dispatchEvent(new (window[Ctor]||MouseEvent)(type,{bubbles:true,cancelable:true,button:0,ctrlKey:false,pointerType:'mouse'}));
    for(const attempt of [()=>fire('pointerdown','PointerEvent'),()=>button.click(),()=>{button.focus();button.dispatchEvent(new KeyboardEvent('keydown',{key:'Enter',bubbles:true}));}]){
      if(Date.now()>=deadline||!canContinue())return false;
      attempt();
      if(await waitFor(()=>!canContinue()||openMenuEl(),Math.min(deadline,Date.now()+450)))return canContinue()&&Date.now()<deadline&&!!openMenuEl();
    }
    return false;
  }
  async function closeMenu(deadline=Date.now()+1500){
    if(!openMenuEl())return true;
    if(Date.now()>=deadline)return false;
    (document.activeElement||document.body).dispatchEvent(new KeyboardEvent('keydown',{key:'Escape',bubbles:true,cancelable:true}));
    document.dispatchEvent(new KeyboardEvent('keydown',{key:'Escape',bubbles:true,cancelable:true}));
    return !!await waitFor(()=>!openMenuEl(),deadline);
  }
  // Refresh only actual DOM evidence; publish it after our menu has closed.
  function learn(expiresAt=Infinity){
    idlePickerReadAttempted=true;
    const interaction=lastInteraction,visibility=document.visibilityState,focused=document.hasFocus(),before=readCurrent();
    const safe=()=>lastInteraction===interaction&&document.visibilityState===visibility&&document.hasFocus()===focused&&pickerIdle();
    learning=(async()=>{
      selfDriving=true;
      const deadline=Math.min(Date.now()+2500,expiresAt);
      try{
        const opened=await openMenu(deadline,safe);
        pickerRefreshMenu=openMenuEl();
        if(!opened||!safe())return;
        let menu=pickerRefreshMenu;
        const initial=menu?readMenu(menu):null;
        if(menu&&!menu.querySelector('[role=menuitemradio]')){
          const toggle=menu.querySelector('[data-model-picker-view-toggle=true]');
          if(toggle&&Date.now()<deadline&&safe()){
            toggle.click();await waitFor(()=>!safe()||openMenuEl()?.querySelector('[role=menuitemradio]'),deadline);menu=openMenuEl()||menu;
          }
        }
        if(!menu||Date.now()>=deadline||!safe())return;
        if(await closeMenu(deadline)&&safe()&&Date.now()<deadline){
          const current=readCurrent();
          if(current?.model===before?.model&&current?.label===before?.label){
            if(initial)learnFromState(initial);
            learnFromMenu(menu);
            rememberClosedEffort(initial||readMenu(menu));
          }
        }
      }catch{}finally{
        // A real user taking over owns the menu from this point onward.
        if(safe())await closeMenu();
        pickerRefreshMenu=null;selfDriving=false;learning=null;scheduled=false;lastSent=0;schedule();
      }
    })();
  }
  async function applySettings(want,deadline){
    selfDriving=true;
    try{return await applySettingsInner(want,deadline);}finally{selfDriving=false;}
  }
  async function applySettingsInner(want,deadline){
    const requestedLabel=want.effortLabel??(want.effortIndex!==undefined&&(want.model===undefined||want.model===catalogModel)?efforts[want.effortIndex]||null:null);
    const active=()=>Date.now()<deadline;
    const fail=async()=>{await closeMenu();return false;};
    try{
      if(!active()||!await openMenu(deadline))return fail();
      let menu=openMenuEl();let state=learnFromMenu(menu);
      if(want.model!==undefined&&state.model!==want.model){
        let radio=state.radios.find(r=>radioName(r)===want.model);
        if(!radio){
          const toggle=menu.querySelector('[data-model-picker-view-toggle=true]');
          if(toggle&&active()){
            toggle.click();
            radio=await waitFor(()=>openMenuEl()&&readMenu(openMenuEl()).radios.find(r=>radioName(r)===want.model),deadline);
          }
        }
        if(!radio||!active())return fail();
        radio.click();
        if(!await waitFor(()=>readCurrent()?.model===want.model||(openMenuEl()&&readMenu(openMenuEl()).model===want.model),deadline)||!active())return fail();
        if(!openMenuEl()&&!await openMenu(deadline))return fail();
        menu=openMenuEl();state=learnFromMenu(menu);
        if(state.model!==want.model)return fail();
        const baselineSlider=state.slider;
        if(!await closeMenu(deadline)||!active())return false;
        const baseline=await waitFor(()=>{const c=readCurrent();return c?.model===want.model&&c.label?c:null;},deadline);
        if(!baseline||!active())return false;
        if(baselineSlider)rememberEffort(baselineSlider.now,baseline.label);
        if(!await openMenu(deadline))return false;
        menu=openMenuEl();state=learnFromMenu(menu);
        if(state.model!==want.model)return fail();
      }
      // Hold the intended label fixed before moving the slider. Learning later
      // observations must never redefine a requested Light as another label.
      const expectedLabel=want.effortIndex===undefined?null:requestedLabel||efforts[want.effortIndex]||null;
      if(want.effortIndex!==undefined){
        if(!expectedLabel)return fail();
        if(!state.slider||want.effortIndex<state.slider.min||want.effortIndex>state.slider.max)return fail();
        for(let step=0;state.slider.now!==want.effortIndex&&step<10;step++){
          if(!active())return fail();
          const slider=openMenuEl()?.querySelector('[role=slider]');if(!slider)return fail();
          const before=state.slider.now,delta=want.effortIndex>before?1:-1;
          // The public keyboard control owns the action. The nested Radix
          // thumb can be aria-hidden and is an observation target only.
          const keyboard=slider.closest('[data-reasoning-slider=true]')||slider;
          keyboard.focus();keyboard.dispatchEvent(new KeyboardEvent('keydown',{key:delta>0?'ArrowRight':'ArrowLeft',bubbles:true,cancelable:true}));
          const changed=await waitFor(()=>{const m=openMenuEl(),v=m&&readMenu(m);return v?.slider?.now===before+delta?v:null;},deadline);
          if(!changed||!active())return fail();
          state=changed;
        }
        if(state.slider.now!==want.effortIndex)return fail();
      }
      const selectedModel=want.model??state.model;
      if(want.effortIndex!==undefined&&!exactSliderChoice(state,selectedModel,want.effortIndex,expectedLabel))return fail();
      if(!await closeMenu(deadline)||!active())return false;
      const current=await waitFor(()=>{const c=readButtonCurrent();return c&&c.model===selectedModel?c:null;},deadline);
      if(!current||!active())return false;
      if(want.effortIndex===undefined)return true;
      // Reopen after committing so a moved but uncommitted slider cannot be
      // mistaken for success. Native status owns the semantic label; the
      // button's display vocabulary is bound only to this exact observation.
      if(!await openMenu(deadline)||!active())return fail();
      const confirmed=readMenu(openMenuEl());
      if(!exactSliderChoice(confirmed,selectedModel,want.effortIndex,expectedLabel))return fail();
      if(!await closeMenu(deadline)||!active()||!rememberClosedEffort(confirmed))return false;
      const committed=readCurrent();
      return committed?.model===selectedModel&&committed.index===want.effortIndex&&committed.label===expectedLabel;
    }catch{return fail();}
  }
  function modelFields(){
    if(isDot||learning)return {};
    const menu=openMenuEl();
    if(pickerRefreshMenu&&menu===pickerRefreshMenu)return {};
    pickerRefreshMenu=null;
    if(menu?.querySelector('[data-reasoning-slider=true] [role=slider]'))learnFromMenu(menu);
    const current=readCurrent();
    const buttonCurrent=readButtonCurrent();
    const voiceButtonEffort=current && buttonCurrent && current.model===buttonCurrent.model && namedEffort(buttonCurrent.label) ? buttonCurrent.label : null;
    const same=current&&catalogModel===current.model;
    // The slider range can arrive before all positions have been observed. Keep
    // reporting the observed current setting, but don't advertise unnamed
    // choices that downstream clients would turn into selectable "Level n".
    const now=Date.now();
    const choices=same&&maxEffort!==null?Array.from({length:maxEffort+1},(_,i)=>now-(effortTimes[i]||0)<PICKER_AGE_MS?efforts[i]||'':''):[];
    const complete=choices.length>0&&choices.every(label=>label.trim());
    const offered=choices.flatMap((label,index)=>namedEffort(label)?[{value:effortValue(label),label,index}]:[]);
    const signature=JSON.stringify([current?.model,models,modelsComplete,offered,complete]);
    if(signature!==pickerSignature){pickerSignature=signature;pickerRevision++;}
    const picker=current?{revision:`${documentId}:${pickerRevision}`,model:current.model,
      modelsObservedAt,effortsObservedAt:offered.length?Math.min(...offered.map(e=>effortTimes[e.index])):0,
      modelsComplete,effortsComplete:complete,efforts:offered}:null;
    return {
      ...(picker?{picker}:{}),
      ...(voiceButtonEffort?{voiceButtonEffort}:{}),
      ...(current?{model:current.model,effort:{label:current.label||'Unknown',...(current.index!==null?{index:current.index}:{}),...(same&&maxEffort!==null?{max:maxEffort}:{})}}:{}),
      ...(models.length?{models:[...models]}:{}),
      ...(complete?{efforts:choices}:{}),
    };
  }
  function requestedSettings(command){
    const request=command.selection,cap=modelFields().picker,scope=request?.capability?.scope;
    const fail=reason=>{throw new Error(reason+' Nothing was sent; your Watch draft and requested settings are kept.');};
    if(!request){if(command.model!==undefined||command.effortIndex!==undefined)fail('Refresh the Watch picker before requesting settings.');return {};}
    if(!cap||!scope||scope.threadId!==command.threadId||scope.threadId!==TARGET.split('/').at(-1)||scope.host!=='chatgpt.com'||scope.provider!==null||scope.sourceId!==documentId||scope.model!==cap.model||request.capability.revision!==cap.revision)
      fail('This chat or its model choices changed. Review the requested settings again.');
    const fresh=at=>at>0&&at<=Date.now()+5000&&Date.now()-at<PICKER_AGE_MS;
    const model=request.model??scope.model;
    if(!fresh(cap.modelsObservedAt)||!models.includes(model))fail('The requested model is unavailable or its observation is stale.');
    if(command.model!==undefined&&command.model!==model)fail('The model request disagrees with its picker selection.');
    if(!request.effort){if(command.effortIndex!==undefined)fail('The reasoning request lacks a semantic choice.');return {model};}
    const effort=cap.efforts.find(e=>e.value===request.effort.value&&e.label===request.effort.label&&e.index===request.effort.index);
    if(model!==cap.model||!fresh(cap.effortsObservedAt)||!effort)fail('The requested reasoning choice is unavailable for this model.');
    if(command.effortIndex!==undefined&&command.effortIndex!==effort.index)fail('The reasoning position changed.');
    return {model,effortIndex:effort.index,effortLabel:effort.label,effortValue:effort.value};
  }
  function pickerIdle(){
    const composer=editor();
    const call=[...document.querySelectorAll('button')].some(button=>
      /^(Hang up|End voice chat|Stop voice chat|End Voice|Ending voice chat|Cancel voice chat)$/.test(label(button))&&displayed(button));
    return !retired&&!navigating&&!sending&&!blocked()&&!stopped()&&!call&&!readQuestion()&&!!composer&&!clean(composer);
  }
  // Bootstrap once per receiver; never keep reopening an idle page’s picker.
  // Watch opens/refreshes explicitly renew evidence, including in a quiet foreground page.
  // Stale evidence still expires normally and cannot authorize a settings change.
  function canLearn(explicit=false,ignoreQuiet=false){
    if(isDot||(!explicit&&idlePickerReadAttempted)||learning||selfDriving||openMenuEl()||!pickerIdle())return false;
    const now=Date.now();
    // A failed bootstrap also needs an explicit request before another UI read.
    if(!explicit&&idlePickerReadAttempted)return false;
    if(!explicit&&!(document.visibilityState==='hidden'||!document.hasFocus()))return false;
    if(!ignoreQuiet&&now-lastInteraction<LEARN_QUIET_MS)return false;
    return !!modelButton()&&!!readCurrent();
  }
  // Only the app's ordinary Question card. Never approvals, verification forms,
  // transcript markup or arbitrary dialogs. Tokens bind the exact live DOM instance.
  let currentQuestion=null;const attemptedQuestions=new Set();
  function readQuestion(){
    const cards=isDot?[]:[...document.querySelectorAll('main [data-codex-composer-request-navigation="true"]')]
      .filter(e=>displayed(e)&&!e.closest('[data-turn-key],[data-message-id]'));
    const root=cards.length===1?cards[0]:null;
    const header=root&&[...root.querySelectorAll('span')].some(e=>e.textContent.trim()==='Question'&&e.querySelector('use[href*="chat-bubble-questionmark"]'));
    const row=root?.querySelector('[data-request-input-other-row="true"]');
    const editors=row?[...row.querySelectorAll('[role="textbox"][contenteditable="true"]')]:[];
    const titles=root?[...root.querySelectorAll('.whitespace-pre-wrap.select-text')].filter(e=>!e.closest('[role="radio"],[role="textbox"]')&&!e.querySelector('.whitespace-pre-wrap.select-text')):[];
    const title=titles.length===1?titles[0].textContent.trim():'';
    const radios=root?[...root.querySelectorAll('[role="radio"]')].filter(displayed):[];
    const options=radios.map(e=>label(e).trim());
    if(!header||!row||editors.length!==1||root.querySelector('input[type="password"]')||!title||title.length>1000||
      options.length>4||options.some(x=>!x||x.length>300)||new Set(options).size!==options.length){currentQuestion=null;return null;}
    const signature=JSON.stringify([title,options]);
    if(!currentQuestion||currentQuestion.root!==root||currentQuestion.signature!==signature){
      const id='browser-question:'+crypto.randomUUID();
      // The ordinary Question card owns its identity. History virtualization
      // must neither hide it nor invalidate a reviewed answer. With no rendered
      // turn, use the opaque card id for grouping, never as server authority.
      currentQuestion={root,signature,id,turnId:readTurns().at(-1)?.id||id};
    }
    return {id:currentQuestion.id,turnId:currentQuestion.turnId,title,options};
  }
  async function sendQuestion(command){
    let clicked=false,inserted=null,intervened=false,composer;
    const result=(outcome,message,posted)=>({requestId:command.requestId,threadId:command.threadId,outcome,message,
      ...(outcome==='rejected'&&!clicked?{notSent:true}:{}),...(posted?{messageId:posted.id,nativeTurnId:posted.turnId}:{})});
    const q=readQuestion(),root=currentQuestion?.root;
    const same=()=>location.href===TARGET&&!retired&&!blocked()&&Date.now()<command.expiresAt&&readQuestion()?.id===q?.id&&currentQuestion?.root===root;
    if(!q||q.id!==command.questionItemId||attemptedQuestions.has(q.id)||!same())return result('rejected','This question changed or was answered. Refresh the chat to review the current question.');
    composer=root.querySelector('[data-request-input-other-row="true"] [role="textbox"][contenteditable="true"]');
    if(clean(composer)||root.querySelector('[role="radio"][aria-checked="true"]'))return result('rejected','There is an answer being edited on the desktop. Your Watch answer is kept.');
    const oldIds=new Set(userMessages().map(m=>m.id));
    const claim={threadId:command.threadId,text:command.text.trim(),questionItemId:command.questionItemId,
      questionTitle:q.title,oldIds,clicked:false,posted:null,verifiedSelection:null};
    sendClaims.set(command.requestId,claim);
    if(sendClaims.size>128)sendClaims.delete(sendClaims.keys().next().value);
    const changed=()=>{intervened=true;};
    const stop=()=>{for(const type of ['beforeinput','input','paste','drop','keydown','pointerdown'])root.removeEventListener(type,changed,true);};
    const reject=async message=>{
      if(!clicked&&!intervened&&inserted!==null&&same()&&composer.innerHTML===inserted){
        stop();composer.focus({preventScroll:true});const r=document.createRange();r.selectNodeContents(composer);
        const sel=window.getSelection();sel.removeAllRanges();sel.addRange(r);document.execCommand('insertText',false,'');await nextTask();
      }
      return result('rejected',message);
    };
    sending=true;
    try{
      if(!insertComposerText(composer,command.text,()=>same()&&!intervened&&Date.now()<command.expiresAt&&!blocked()))
        return result('rejected','The question editor could not insert the answer. Nothing was sent; your Watch answer is kept.');
      inserted=composer.innerHTML;
      for(const type of ['beforeinput','input','paste','drop','keydown','pointerdown'])root.addEventListener(type,changed,true);
      await nextTask();
      const sendButton=()=>{const bs=[...root.querySelectorAll('button')].filter(b=>label(b)==='Send'&&displayed(b)&&!b.disabled&&b.getAttribute('aria-disabled')!=='true');return bs.length===1?bs[0]:null;};
      const button=await waitFor(()=>same()&&!intervened&&clean(composer)===command.text.trim()?sendButton():null,Math.min(command.expiresAt,Date.now()+2500));
      if(!button||!same()||intervened||sendButton()!==button||clean(composer)!==command.text.trim())return await reject('The question changed before sending. Your Watch answer is kept.');
      clicked=true;claim.clicked=true;attemptedQuestions.add(q.id);button.click();
      const compact=t=>t.replace(/\s+/g,'');
      const posted=await waitFor(()=>{
        if(blocked()||location.href!==TARGET||readQuestion()?.id===q.id)return null;
        return userMessages().find(m=>!oldIds.has(m.id)&&compact(m.text)===compact(q.title+command.text));
      },command.expiresAt);
      if(posted)claim.posted=posted;
      return posted?result('accepted','Your answer appeared in the browser chat.',posted):result('uncertain','The answer was submitted but confirmation is still missing. Check the chat; do not send another copy.');
    }catch{return clicked?result('uncertain','The question answer could not be confirmed. Your Watch answer is kept.'):await reject('The question editor refused the answer. Your Watch answer is kept.');}
    finally{stop();sending=false;inspect();}
  }
  // Count UTF-8 bytes without creating native Blob backing stores or byte arrays.
  function utf8Size(text){
    let bytes=0;
    for(let i=0;i<text.length;i++){
      const c=text.charCodeAt(i);
      if(c<0x80)bytes++;else if(c<0x800)bytes+=2;
      else if(c>=0xd800&&c<=0xdbff&&i+1<text.length&&text.charCodeAt(i+1)>=0xdc00&&text.charCodeAt(i+1)<=0xdfff){bytes+=4;i++;}
      else bytes+=3;
    }
    return bytes;
  }
  function boundedTurns(turns){
    let bytes=2;const result=[];
    for(let i=turns.length-1;i>=0;i--){
      const size=utf8Size(JSON.stringify(turns[i]))+1;
      if(result.length&&bytes+size>128000)break;
      result.push(turns[i]);bytes+=size;
    }
    return result.reverse();
  }
  // A hidden Dot page does not refetch its room, so a reply the Watch waits for
  // would stay on the server. Ask the page hook for its native refresh: often
  // while a sent message awaits its reply, then rarely so later messages arrive.
  // Read-only: never focuses the tab, edits the composer or touches a call.
  const REPLY_WAIT_MS=600000,REPLY_WAIT_FAST_MS=60000;
  let replyWaitStarted=0,lastRoomRefresh=0;
  function refreshHiddenRoom(explicit=false){
    if(!isDot||retired||navigating||location.href!==TARGET||document.visibilityState!=='hidden'||
       sending||learning||selfDriving)return;
    const now=Date.now(),age=now-replyWaitStarted,waiting=age>=0&&age<REPLY_WAIT_MS;
    const every=explicit?3000:waiting?(age<REPLY_WAIT_FAST_MS?4000:15000):60000;
    if(now>=lastRoomRefresh&&now-lastRoomRefresh<every)return;
    if(!dotIdentity()||voiceBusy())return;
    lastRoomRefresh=now;
    window.postMessage({type:'aw.native.voice.command',command:{action:'refresh-hidden'}},location.origin);
  }
  function acceptRole(reply,epoch){
    if(retired||isDot||epoch!==roleEpoch||location.href!==TARGET)return;
    if(reply?.kind==='receiver-role'&&reply.url===TARGET&&reply.documentId===documentId&&reply.passive===true)
      passiveUntil=Date.now()+10000;
    else if(passiveUntil){passiveUntil=0;observationDirty=true;schedule();}
  }
  function publish(model,now,extractionMs){
    lastSent=now;const epoch=++roleEpoch;
    try{
      Promise.resolve(chrome.runtime.sendMessage({...model,observedAt:now,extractionMs})).then(reply=>acceptRole(reply,epoch)).catch(()=>{last='';observationDirty=true;});
    }catch(error){
      if(/Extension context invalidated/i.test(String(error&&error.message)))handle.stop();else {last='';observationDirty=true;}
    }
  }
  function inspect(force=true){
    scheduled=false;if(retired)return;
    if(!chrome.runtime?.id||location.href!==TARGET){handle.stop();return;}
    if(isDot&&!selectionLoaded)return;
    const tickNow=Date.now();
    // Standby local duplicates never extract history. Cheap role probes let a
    // replacement owner resume within one heartbeat; leases also expire if a
    // worker is replaced or an acknowledgement is lost. Dot ownership is unchanged.
    if(!force&&!isDot&&tickNow<passiveUntil){
      if(tickNow-lastRoleProbe>=3000){
        lastRoleProbe=tickNow;const epoch=++roleEpoch;
        try{Promise.resolve(chrome.runtime.sendMessage({version:1,kind:'receiver-role',url:TARGET,documentId}))
          .then(reply=>acceptRole(reply,epoch)).catch(()=>{passiveUntil=0;observationDirty=true;});}
        catch{passiveUntil=0;observationDirty=true;}
      }
      return;
    }
    if(force){passiveUntil=0;roleEpoch++;}
    followLatest();
    refreshHiddenRoom();
    checkDotLoadError();
    // Mutations/readiness changes invalidate the projection. Explicit commands,
    // active history reads and sends always inspect live state. A bounded sweep
    // covers CSS-only/property changes and picker expiry without rescanning each tick.
    if(!force&&!observationDirty&&!cachedBusy&&cachedObservation&&tickNow<cachedUntil&&
       !latestUntil&&!historyUntil&&!sending&&!learning&&!pickerRefreshPending){
      if(tickNow-lastSent>=3000)publish(cachedObservation,tickNow,0);
      return;
    }
    observationDirty=false;
    if(pickerRefreshPending){
      if(Date.now()>=pickerRefreshPending.expiresAt||lastInteraction!==pickerRefreshPending.interaction||
        document.visibilityState!==pickerRefreshPending.visibility||document.hasFocus()!==pickerRefreshPending.focused)pickerRefreshPending=null;
      else if(canLearn(true)){const expiresAt=pickerRefreshPending.expiresAt;pickerRefreshPending=null;learn(expiresAt);}
    }
    if(canLearn())learn();
    const started=performance.now(), unavailable=blocked(), composer=editor();
    if(unavailable)retryCloudHistory(composer);
    const model={version:1,kind:'observation',url:TARGET,documentId,visibility:document.visibilityState,blocked:unavailable,
      ...(isDot?{...(dotSelection?{identity:dotSelection.namespace}:{}),nativeVoice:Boolean(nativeVoice?.available()),...(nativeVoice?.readiness?{nativeVoiceReadiness:nativeVoice.readiness()}:{})}:{identity:TARGET,title:chatTitle(),nativeVoice:Boolean(nativeVoice?.available()),...(nativeVoice?.readiness?{nativeVoiceReadiness:nativeVoice.readiness()}:{})}),inputReady:!unavailable&&!sending&&!learning&&!navigating&&(!isDot||!stopped())&&canReply(),...(unavailable?{}:modelFields()),turns:unavailable?[]:boundedTurns(readTurns())};
    model.compacting=!unavailable&&compacting();
    model.generationActive=stopped()||model.compacting;
    if(historyUntil)model.historyRead=true;
    if(!isDot){model.browserQueue=unavailable?[]:readBrowserQueue();model.directory=unavailable?[]:cloudDirectory();const question=unavailable?null:readQuestion();if(question)model.question=question;}
    const encoded=JSON.stringify(model),now=Date.now();
    cachedObservation=model;cachedBusy=Boolean(sending||learning||navigating);
    cachedUntil=Math.min(now+30000,(!isDot&&!idlePickerReadAttempted&&lastInteraction+LEARN_QUIET_MS>now)?lastInteraction+LEARN_QUIET_MS:Infinity,...[modelsObservedAt,...effortTimes].filter(at=>at>0&&at+PICKER_AGE_MS>now).map(at=>at+PICKER_AGE_MS));
    if(encoded===last&&now-lastSent<3000)return;
    last=encoded;
    publish(model,now,Math.round((performance.now()-started)*100)/100);
  }

  const userMessages=()=>readTurns().flatMap(t=>t.role==='user'?[{id:t.id,turnId:t.id,text:t.reply}]:(t.prompts||[]).map(p=>({...p,turnId:t.id})));
  function waitFor(predicate,deadline){return new Promise(resolve=>{
    let done=false,timer;
    const check=()=>{const value=predicate();if(value||Date.now()>=deadline){done=true;observer.disconnect();clearTimeout(timer);resolve(value||null);}};
    const observer=new MutationObserver(check);observer.observe(document.documentElement,{subtree:true,childList:true,characterData:true,attributes:true});
    timer=setTimeout(check,Math.max(0,deadline-Date.now()));check();if(done)observer.disconnect();
  });}
  function insertComposerText(composer,text,stillValid){
    if(!stillValid()||clean(composer))return false;
    composer.focus({preventScroll:true});
    const selection=window.getSelection(),range=document.createRange();
    if(!selection)return false;
    range.selectNodeContents(composer);selection.removeAllRanges();selection.addRange(range);
    // Background extension commands need not have a browser user gesture.
    // The native edit's boolean is not proof of the editor's resulting state.
    try{document.execCommand?.('insertText',false,text);}catch{}
    if(!stillValid())return false;
    if(clean(composer)===text.trim())return true;
    // Feed the editor's own paste handler when native insertion did nothing.
    // This is a synthetic plain-text input, not access to the system clipboard.
    // Never retry over a partial insertion or a concurrent desktop draft.
    if(clean(composer)||typeof DataTransfer!=='function'||typeof ClipboardEvent!=='function')return false;
    const data=new DataTransfer();data.setData('text/plain',text);
    composer.dispatchEvent(new ClipboardEvent('paste',{bubbles:true,cancelable:true,clipboardData:data}));
    return stillValid()&&clean(composer)===text.trim();
  }
  // A durable bridge claim may request confirmation after a lost browser ACK.
  // Only the original send owns a click. Its per-document baseline prevents an
  // older identical message from being mistaken for this Watch request.
  const sendClaims=new Map();
  function inspectSendClaim(command){
    const base={requestId:command.requestId,threadId:command.threadId};
    const claim=sendClaims.get(command.requestId);
    if(!claim||claim.threadId!==command.threadId||typeof command.text!=='string'||claim.text!==command.text.trim()||
       claim.questionItemId!==(command.questionItemId||null))
      return {...base,outcome:'uncertain',message:'No matching browser delivery receipt is available. No new copy was sent.'};
    // A later text match cannot identify the sender of an earlier ambiguous
    // request. Only the original live send may record its posted message.
    return claim.posted?
      {...base,outcome:'accepted',message:'Existing browser message confirmed; no new copy was sent.',
        messageId:claim.posted.id,nativeTurnId:claim.posted.turnId,
        ...(claim.verifiedSelection?{verifiedSelection:claim.verifiedSelection}:{})}:
      {...base,outcome:'uncertain',...(claim.queuedId?queueReceipt(claim):{}),message:queueMessage(claim)};
  }
  function queueReceipt(claim){
    const queued=nativeQueueRows().find(entry=>entry.id===claim.queuedId&&entry.text===claim.text);
    return queued?{browserQueue:{id:queued.id,state:queued.state}}:{};
  }
  function queueMessage(claim){
    const queued=queueReceipt(claim).browserQueue;
    return queued?(queued.state==='blocked'||queued.state==='uncertain'
      ?'The desktop queue needs attention. Delivery is unconfirmed; your message is saved. Check the chat before sending another copy.'
      :'This reply is waiting in the desktop queue. Delivery is not confirmed yet; your message is preserved. Check status will not send another copy.')
      :'The original delivery is still unconfirmed. No new copy was sent.';
  }
  const MEDIA_FILENAME_RE=/^watch-capture-[0-9]{8}-[0-9]{6}-[A-Za-z0-9_-]{1,12}\.(?:png|jpg|mp4)$/;
  const IMAGE_SHA256_RE=/^[a-f0-9]{64}$/;
  const IMAGE_BASE64_RE=/^[A-Za-z0-9+/]+={0,2}$/;
  const ALLOWED_MP4_BRANDS=new Set(['isom','mp41','mp42','avc1','iso2','iso5','iso6','M4V ','qt  ']);
  function hasMp4MagicBytes(bytes){
    if(bytes.byteLength<16)return false;
    const boxSize=((bytes[0]<<24)|(bytes[1]<<16)|(bytes[2]<<8)|bytes[3])>>>0;
    if(boxSize<16||boxSize>256||boxSize>bytes.byteLength)return false;
    if(bytes[4]!==0x66||bytes[5]!==0x74||bytes[6]!==0x79||bytes[7]!==0x70)return false;
    const brand=String.fromCharCode(bytes[8],bytes[9],bytes[10],bytes[11]);
    return ALLOWED_MP4_BRANDS.has(brand);
  }
  function hasMediaMagicBytes(bytes,mimeType){
    if(mimeType==='image/png'){
      return bytes.byteLength>=8&&bytes[0]===0x89&&bytes[1]===0x50&&bytes[2]===0x4e&&bytes[3]===0x47&&
        bytes[4]===0x0d&&bytes[5]===0x0a&&bytes[6]===0x1a&&bytes[7]===0x0a;
    }
    if(mimeType==='image/jpeg'){
      return bytes.byteLength>=3&&bytes[0]===0xff&&bytes[1]===0xd8&&bytes[2]===0xff;
    }
    return mimeType==='video/mp4'&&hasMp4MagicBytes(bytes);
  }
  let stagedMedia=null;
  function clearStagedMedia(){
    if(!stagedMedia)return;
    for(const chunk of stagedMedia.chunks)chunk?.fill?.(0);
    stagedMedia=null;
  }
  function acceptMediaChunk(command){
    if(retired||navigating||location.href!==TARGET||command.url!==TARGET||command.documentId!==documentId)return {ok:false};
    if(!Number.isSafeInteger(command.expiresAt)||Date.now()>=command.expiresAt)return {ok:false};
    if(typeof command.transferId!=='string'||!/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(command.transferId))return {ok:false};
    if(!Number.isSafeInteger(command.chunkIndex)||!Number.isSafeInteger(command.chunkCount)||command.chunkCount<1||command.chunkCount>12||command.chunkIndex<0||command.chunkIndex>=command.chunkCount)return {ok:false};
    if(!Number.isSafeInteger(command.byteLength)||command.byteLength<1||command.byteLength>400000)return {ok:false};
    if(typeof command.dataBase64!=='string'||command.dataBase64.length<4||command.dataBase64.length>533336||command.dataBase64.length%4!==0||!IMAGE_BASE64_RE.test(command.dataBase64))return {ok:false};
    let bin;
    try{bin=atob(command.dataBase64);}catch{return {ok:false};}
    if(bin.length!==command.byteLength||btoa(bin)!==command.dataBase64)return {ok:false};
    const chunkBytes=new Uint8Array(bin.length);
    for(let i=0;i<bin.length;i++)chunkBytes[i]=bin.charCodeAt(i);
    if(command.chunkIndex===0){
      clearStagedMedia();
      if(!hasMp4MagicBytes(chunkBytes)){chunkBytes.fill(0);return {ok:false};}
      stagedMedia={transferId:command.transferId,threadId:command.threadId,chunkCount:command.chunkCount,chunks:[chunkBytes],totalBytes:chunkBytes.byteLength,expiresAt:Math.min(command.expiresAt,Date.now()+40000)};
      return {ok:true};
    }
    if(!stagedMedia||Date.now()>=stagedMedia.expiresAt||stagedMedia.transferId!==command.transferId||stagedMedia.threadId!==command.threadId||stagedMedia.chunkCount!==command.chunkCount||stagedMedia.chunks.length!==command.chunkIndex||stagedMedia.totalBytes+chunkBytes.byteLength>4500000){
      chunkBytes.fill(0);clearStagedMedia();return {ok:false};
    }
    stagedMedia.chunks.push(chunkBytes);
    stagedMedia.totalBytes+=chunkBytes.byteLength;
    return {ok:true};
  }
  async function decodeVerifiedAttachment(raw,threadId){
    if(!raw||typeof raw!=='object'||Array.isArray(raw))return null;
    if(typeof crypto?.subtle?.digest!=='function')return null;
    const keys=Object.keys(raw);
    if(raw.kind==='video'&&typeof raw.stagedTransferId==='string'){
      const current=stagedMedia;
      stagedMedia=null;
      try{
        if(!current||Date.now()>=current.expiresAt)return null;
        if(keys.length!==7||keys.some(k=>!['kind','stagedTransferId','chunkCount','mimeType','filename','byteLength','sha256'].includes(k)))return null;
        if(raw.mimeType!=='video/mp4'||typeof raw.filename!=='string'||!MEDIA_FILENAME_RE.test(raw.filename)||!raw.filename.endsWith('.mp4'))return null;
        if(!Number.isSafeInteger(raw.byteLength)||raw.byteLength<16||raw.byteLength>4500000)return null;
        if(typeof raw.sha256!=='string'||!IMAGE_SHA256_RE.test(raw.sha256))return null;
        if(current.transferId!==raw.stagedTransferId||current.threadId!==threadId||current.chunkCount!==raw.chunkCount||current.chunks.length!==raw.chunkCount||current.totalBytes!==raw.byteLength)return null;
        const bytes=new Uint8Array(raw.byteLength);
        let offset=0;
        for(const part of current.chunks){bytes.set(part,offset);offset+=part.byteLength;}
        if(!hasMp4MagicBytes(bytes)){bytes.fill(0);return null;}
        const digestBuf=await crypto.subtle.digest('SHA-256',bytes);
        const actualSha256=[...new Uint8Array(digestBuf)].map(b=>b.toString(16).padStart(2,'0')).join('');
        if(actualSha256!==raw.sha256){bytes.fill(0);return null;}
        return {kind:'video',mimeType:'video/mp4',filename:raw.filename,byteLength:raw.byteLength,sha256:raw.sha256,bytes};
      }catch{
        return null;
      }finally{
        if(current)for(const part of current.chunks)part?.fill?.(0);
      }
    }
    if(keys.length!==6||keys.some(k=>!['kind','mimeType','filename','byteLength','sha256','dataBase64'].includes(k)))return null;
    const isImage=raw.kind==='image'&&(raw.mimeType==='image/png'||raw.mimeType==='image/jpeg');
    const isVideo=raw.kind==='video'&&raw.mimeType==='video/mp4';
    if(!isImage&&!isVideo)return null;
    if(typeof raw.filename!=='string'||!MEDIA_FILENAME_RE.test(raw.filename))return null;
    const expectedExt=raw.mimeType==='image/png'?'.png':raw.mimeType==='image/jpeg'?'.jpg':'.mp4';
    if(!raw.filename.endsWith(expectedExt))return null;
    const minBytes=isVideo?16:12;
    if(!Number.isSafeInteger(raw.byteLength)||raw.byteLength<minBytes||raw.byteLength>450000)return null;
    if(typeof raw.sha256!=='string'||!IMAGE_SHA256_RE.test(raw.sha256))return null;
    if(typeof raw.dataBase64!=='string'||raw.dataBase64.length<16||raw.dataBase64.length>600000||raw.dataBase64.length%4!==0||!IMAGE_BASE64_RE.test(raw.dataBase64))return null;
    let bin;
    try{bin=atob(raw.dataBase64);}catch{return null;}
    if(bin.length!==raw.byteLength||btoa(bin)!==raw.dataBase64)return null;
    const bytes=new Uint8Array(bin.length);
    for(let i=0;i<bin.length;i++)bytes[i]=bin.charCodeAt(i);
    if(!hasMediaMagicBytes(bytes,raw.mimeType)){bytes.fill(0);return null;}
    try{
      const digestBuf=await crypto.subtle.digest('SHA-256',bytes);
      const actualSha256=[...new Uint8Array(digestBuf)].map(b=>b.toString(16).padStart(2,'0')).join('');
      if(actualSha256!==raw.sha256){bytes.fill(0);return null;}
      return {kind:raw.kind,mimeType:raw.mimeType,filename:raw.filename,byteLength:raw.byteLength,sha256:raw.sha256,bytes};
    }catch{
      bytes.fill(0);
      return null;
    }
  }
  async function attachComposerImage(composer,verified,stillValid){
    const deadline=Date.now()+2000;
    const settleWait=async ms=>{
      const until=Math.min(deadline,Date.now()+ms);
      return Boolean(await waitFor(()=>{
        if(!stillValid())return null;
        return hasComposerAttachments(composer,verified.filename)?true:null;
      },until));
    };
    try{
      if(!stillValid()||hasComposerAttachments(composer)||typeof File!=='function'||typeof DataTransfer!=='function')return false;
      const inputs=composerFileInputs(composer,verified.mimeType);
      if(inputs.length===1){
        const input=inputs[0],file=new File([verified.bytes],verified.filename,{type:verified.mimeType,lastModified:Date.now()});
        const dt=new DataTransfer();dt.items.add(file);
        try{input.files=dt.files;}catch{}
        if(input.files?.length===1&&input.files[0]?.name===verified.filename){
          input.dispatchEvent(new Event('input',{bubbles:true}));
          input.dispatchEvent(new Event('change',{bubbles:true}));
          await nextTask();
          if(!stillValid())return false;
          if(hasComposerAttachments(composer,verified.filename)||await settleWait(500))return true;
          try{input.value='';}catch{}
        }
      }
      if(!stillValid())return false;
      if(typeof ClipboardEvent==='function'){
        const file=new File([verified.bytes],verified.filename,{type:verified.mimeType,lastModified:Date.now()});
        const dt=new DataTransfer();dt.items.add(file);
        composer.focus({preventScroll:true});
        composer.dispatchEvent(new ClipboardEvent('paste',{bubbles:true,cancelable:true,clipboardData:dt}));
        await nextTask();
        if(!stillValid())return false;
        if(hasComposerAttachments(composer,verified.filename)||await settleWait(500))return true;
      }
      if(!stillValid())return false;
      if(typeof DragEvent==='function'){
        const file=new File([verified.bytes],verified.filename,{type:verified.mimeType,lastModified:Date.now()});
        const dt=new DataTransfer();dt.items.add(file);
        for(const type of ['dragenter','dragover','drop']){
          composer.dispatchEvent(new DragEvent(type,{bubbles:true,cancelable:true,dataTransfer:dt}));
        }
        await nextTask();
        if(!stillValid())return false;
        if(hasComposerAttachments(composer,verified.filename)||await settleWait(500))return true;
      }
      return false;
    }finally{
      verified.bytes.fill(0);
    }
  }
  async function send(command){
    let verifiedSelection,clicked=false;
    const result=(outcome,message,messageId,nativeTurnId)=>({requestId:command.requestId,threadId:command.threadId,outcome,message,...(outcome==='rejected'&&!clicked?{notSent:true}:{}),...(messageId?{messageId}:{}),...(nativeTurnId?{nativeTurnId}:{}),...((outcome==='accepted'||outcome==='uncertain')&&verifiedSelection?{verifiedSelection}:{})});
    // A stale/reloaded document or expired confirmation request cannot prove
    // the earlier Send never happened. In particular, never return notSent on
    // checkOnly: the bridge would otherwise discard an uncertain delivery.
    if(command.checkOnly===true||sendClaims.has(command.requestId)){
      if(retired||navigating||location.href!==TARGET||command.url!==TARGET||command.documentId!==documentId||blocked())
        return {requestId:command.requestId,threadId:command.threadId,outcome:'uncertain',
          message:'Browser delivery cannot be checked in this document. No new copy was sent.'};
      return inspectSendClaim(command);
    }
    if(navigating||retired||location.href!==TARGET||command.url!==TARGET||command.documentId!==documentId||Date.now()>=command.expiresAt||blocked())return result('rejected','The browser chat changed or is unavailable.');
    if(nativeReconnecting())return result('rejected','The native chat is reconnecting to ChatGPT. Nothing was sent; your Watch draft is kept.');
    if(queuePaused())return result('rejected','The desktop queue is paused on an earlier reply. Your new draft is kept and nothing was sent. Review the desktop queue before continuing.');
    // Recovery remains read-only while an earlier picker observation finishes.
    if(learning)await learning;
    if(sendClaims.has(command.requestId))return inspectSendClaim(command);
    if(Date.now()>=command.expiresAt)return result('rejected','The send request expired before editing the chat. Your Watch draft is kept.');
    if(sending||(isDot&&stopped()))return result('rejected','The chat is busy. Wait for the current response.');
    if(typeof command.text!=='string'||!command.text.trim()||command.text.length>4000)return result('rejected','Invalid message.');
    if(command.attachment!==undefined&&command.questionItemId)return result('rejected','Image attachments cannot answer prompts directly. Nothing was sent; your Watch draft is kept.');
    if(command.questionItemId)return sendQuestion(command);
    if(isDot&&(command.selection||command.model!==undefined||command.effortIndex!==undefined))return result('rejected','This Dot does not advertise model settings. Nothing was sent; your Watch draft is kept.');
    let verifiedAttachment=null;
    if(command.attachment!==undefined){
      verifiedAttachment=await decodeVerifiedAttachment(command.attachment,command.threadId);
      if(!verifiedAttachment)return result('rejected','The media attachment failed security verification. Nothing was sent; your Watch draft is kept.');
    }
    let composer=editor();
    if(clean(composer)||hasComposerAttachments(composer)){verifiedAttachment?.bytes.fill(0);return result('rejected','The desktop composer has a draft or attachment. Your Watch draft is kept.');}
    const takeover=!isDot?taskControl(true):null;
    if(!editorUsable(composer)&&!takeover){verifiedAttachment?.bytes.fill(0);return result('rejected','The desktop composer is unavailable. Your Watch draft is kept.');}
    if(takeover&&voiceBusy()){verifiedAttachment?.bytes.fill(0);return result('rejected','Wait for the voice call to end before replying to this managed chat. Nothing was sent.');}
    if(typeof command.text!=='string'||!command.text.trim()||command.text.length>4000){verifiedAttachment?.bytes.fill(0);return result('rejected','Invalid message.');}
    const oldIds=new Set(userMessages().map(m=>m.id));
    const oldQueueIds=new Set(nativeQueueRows().map(entry=>entry.id));
    const initialDotSelection=isDot?dotSelection:null,initialDotRevision=dotSelectionRevision;
    const initialDotRows=isDot?new Set([...document.querySelectorAll('main article.message-row[data-message-id]')].map(row=>row.dataset.messageId)):null;
    const claim={threadId:command.threadId,text:command.text.trim(),questionItemId:null,oldIds,clicked:false,posted:null,verifiedSelection:null};
    sendClaims.set(command.requestId,claim);
    if(sendClaims.size>128)sendClaims.delete(sendClaims.keys().next().value);
    let insertedMarkup=null,intervened=false,desktopSubmitted=false,handoffTaken=false,handoffIntervened=false,ownedClick=false;
    // These bounded codes contain no message or page content. They distinguish
    // an editor reset from real competing interaction without relaxing either.
    let interference='none',stopReason='none';
    // Some editors emit their own synthetic input event while the Send click
    // synchronously clears the composer. This is part of that same click,
    // not evidence that a desktop user edited the draft. All other events,
    // including trusted input and any asynchronous edit, keep the old fence.
    const changed=e=>{
      if(isDot&&ownedClick&&e.type==='input'&&!e.isTrusted&&!clean(composer))return;
      if(isDot&&interference==='none')interference=`${e.type}-${e.isTrusted?'trusted':'synthetic'}-${clean(composer)?'filled':'empty'}-${ownedClick?'click':'later'}`;
      intervened=true;
    };
    const keyChanged=e=>{if(isDot&&interference==='none')interference='keydown';intervened=true;if(e.key==='Enter'&&!e.shiftKey)desktopSubmitted=true;};
    const clickedElsewhere=e=>{
      const b=e.target?.closest?.('button');
      if(b&&composerRoot(composer)?.contains(b)&&/^(Send|Steer)$/.test(label(b))&&(!clicked||e.isTrusted)){
        if(isDot&&interference==='none')interference='other-submit';
        intervened=true;desktopSubmitted=true;
      }
    };
    const desktopInteraction=e=>{
      if(isDot&&clicked&&e.isTrusted){if(interference==='none')interference='desktop-interaction';intervened=true;}
    };
    const stopMonitoring=()=>{
      for(const type of ['beforeinput','input','paste','drop'])composer?.removeEventListener(type,changed,true);
      composer?.removeEventListener('keydown',keyChanged,true);document.removeEventListener('click',clickedElsewhere,true);
      document.removeEventListener('pointerdown',desktopInteraction,true);document.removeEventListener('keydown',desktopInteraction,true);
    };
    const rejectInserted=async reason=>{
      if(desktopSubmitted)return result('uncertain','The browser composer was submitted separately. Check this chat before retrying; your Watch draft is kept.');
      let cleared=false;
      // We started with an empty composer. Restore it only when this is still
      // our exact, untouched insertion and neither Send nor Steer was clicked.
      // Never erase a desktop edit, another document, or an uncertain send.
      if(!clicked&&!intervened&&!blocked()&&editor()===composer){
        stopMonitoring();
        if(insertedMarkup!==null&&composer.innerHTML===insertedMarkup&&clean(composer)===command.text.trim()){
          try{
            composer.focus({preventScroll:true});
            const selection=window.getSelection(),range=document.createRange();range.selectNodeContents(composer);selection.removeAllRanges();selection.addRange(range);
            document.execCommand('insertText',false,'');await nextTask();
          }catch{}
        }
        if(verifiedAttachment){
          for(const fileInput of composerFileInputs(composer,verifiedAttachment.mimeType)){
            try{if(fileInput.value)fileInput.value='';}catch{}
          }
          for(const removeBtn of composerRemoveAttachmentButtons(composer).slice(0,4)){
            try{removeBtn.click();}catch{}
          }
          await nextTask();
        }
        cleared=!clean(composer)&&(!verifiedAttachment||!hasComposerAttachments(composer));
      }
      return result('rejected',reason+(cleared?' Nothing was sent. Your Watch draft is kept.':' Check the browser draft; your Watch draft is kept.'));
    };
    const controlInteraction=e=>{if(e.isTrusted)handoffIntervened=true;};
    const controlEvents=['pointerdown','keydown','paste','drop'];
    sending=true;
    try{
      if(takeover){
        for(const type of controlEvents)document.addEventListener(type,controlInteraction,true);
        if(!takeover.isConnected||taskControl(true)!==takeover||clean(editor())||Date.now()>=command.expiresAt)
          return result('rejected','The cloud reply control changed. Nothing was sent; your Watch draft is kept.');
        // A managed task keeps its composer inert. Only an explicit Watch send
        // may borrow this control; history reads and picker inspection never do.
        takeover.click();handoffTaken=true;
        const ready=await waitFor(()=>{
          if(retired||navigating||location.href!==TARGET||handoffIntervened||Date.now()>=command.expiresAt)return {cancelled:true};
          const current=editor();return taskControl(false)&&editorUsable(current)?{composer:current}:null;
        },Math.min(command.expiresAt,Date.now()+3000));
        if(!ready?.composer||clean(ready.composer)||hasComposerAttachments(ready.composer))return result('rejected','The cloud chat did not enable its reply editor. Nothing was sent; your Watch draft is kept.');
        composer=ready.composer;
      }
      let want={};
      if(!isDot){try{want=requestedSettings(command);}catch(error){return result('rejected',error.message);}}
      if(want.model!==undefined||want.effortIndex!==undefined){
        const current=readCurrent();
        const needs=!current||(want.model!==undefined&&current.model!==want.model)||(want.effortIndex!==undefined&&(!committedEffort||current.index!==want.effortIndex));
        if(needs&&!await applySettings(want,command.expiresAt))return result('rejected',"Couldn't switch the cloud chat's model; nothing was sent. Your draft is kept.");
      }
      if(Date.now()>=command.expiresAt)return result('rejected','The send request expired before typing. Your Watch draft is kept.');
      if(blocked()||editor()!==composer||clean(composer)||hasComposerAttachments(composer))return result('rejected','The desktop composer changed before typing. Your Watch draft is kept.');
      const canType=()=>!retired&&!navigating&&!handoffIntervened&&location.href===TARGET&&Date.now()<command.expiresAt&&!blocked()&&editor()===composer&&editorUsable(composer);
      if(verifiedAttachment){
        if(!await attachComposerImage(composer,verifiedAttachment,canType))return await rejectInserted('The browser chat did not accept the image attachment.');
      }
      if(clean(composer))return await rejectInserted('The desktop composer changed before typing.');
      if(!insertComposerText(composer,command.text,canType))return await rejectInserted('The browser editor could not insert the message.');
      if(clean(composer)===command.text.trim())insertedMarkup=composer.innerHTML;
      for(const type of ['beforeinput','input','paste','drop'])composer.addEventListener(type,changed,true);
      composer.addEventListener('keydown',keyChanged,true);document.addEventListener('click',clickedElsewhere,true);
      if(isDot){document.addEventListener('pointerdown',desktopInteraction,true);document.addEventListener('keydown',desktopInteraction,true);}
      // Let ProseMirror and React commit the input transaction before reading
      // Send readiness. A synchronously enabled button can retain the old empty-draft handler.
      await nextTask();
      const uploadWaitMs=verifiedAttachment?(verifiedAttachment.kind==='video'?30000:18000):3000;
      const button=await waitFor(()=>{
        if(intervened||blocked()||editor()!==composer||clean(composer)!==command.text.trim())return null;
        if(verifiedAttachment&&(!hasComposerAttachments(composer,verifiedAttachment.filename)||composerAttachmentUploading(composer)))return null;
        return submissionButton(composer);
      },Math.min(command.expiresAt,Date.now()+uploadWaitMs));
      if(!button||intervened||Date.now()>=command.expiresAt||blocked()||queuePaused()||(verifiedAttachment&&(!hasComposerAttachments(composer,verifiedAttachment.filename)||composerAttachmentUploading(composer)))||(isDot&&(stopped()||dotSendIdentity(initialDotSelection,initialDotRevision,initialDotRows,command.text.trim())!=='ready'))||clean(composer)!==command.text.trim()||submissionButton(composer)!==button)return await rejectInserted(verifiedAttachment&&(!hasComposerAttachments(composer,verifiedAttachment.filename)||composerAttachmentUploading(composer))?'The media attachment did not finish uploading.':'The send control was unavailable.');
      // Re-read immediately before Send: a concurrent desktop change must not
      // turn a verified Watch choice into a send under another configuration.
      if(!isDot){
        const current=readCurrent();
        if((want.model!==undefined&&(current?.model!==want.model||!models.includes(want.model)))||
          (want.effortIndex!==undefined&&(!committedEffort||current?.index!==want.effortIndex||current?.label!==want.effortLabel||effortValue(current?.label)!==want.effortValue)))
          return await rejectInserted('The cloud model settings changed before sending.');
        if(current)verifiedSelection={model:current.model,basis:'browser-ui',backendAcknowledged:null,
          ...(command.selection?{requested:command.selection}:{}),...(current.index!==null?{effortIndex:current.index}:{}),
          ...(current.label?{effortLabel:current.label,...(namedEffort(current.label)?{effortValue:effortValue(current.label)}:{})}:{})};
      }
      clicked=true;claim.clicked=true;claim.verifiedSelection=verifiedSelection;
      try{ownedClick=true;button.click();}finally{ownedClick=false;}
      const observe=()=>{
        const identity=isDot?dotSendIdentity(initialDotSelection,initialDotRevision,initialDotRows,command.text.trim(),true,verifiedAttachment?.filename):null;
        const identityConflict=isDot&&!['ready','profile-missing','rows-missing','rows-pending','rows-pending-first','rows-pending-second'].includes(identity);
        if(retired||navigating||location.href!==TARGET||pageBlocked()||identityConflict||intervened||desktopSubmitted||handoffIntervened){
          if(isDot)stopReason=retired?'retired':navigating?'navigating':location.href!==TARGET?'url-changed':pageBlocked()?'blocked-page':identityConflict?`identity-${identity}`:intervened?'intervened':desktopSubmitted?'desktop-submitted':'handoff';
          return {stopped:true};
        }
        // Only absence is retriable. No posting is accepted until the exact
        // selected identity is back, in this original live document and claim.
        if(isDot&&identity!=='ready'){stopReason=`identity-${identity}`;return null;}
        if(isDot&&['identity-profile-missing','identity-rows-missing','identity-rows-pending','identity-rows-pending-first','identity-rows-pending-second'].includes(stopReason))stopReason='none';
        if(clean(composer)||(verifiedAttachment&&hasComposerAttachments(composer,verifiedAttachment.filename)))return null;
        const rows=nativeQueueRows();
        const posted=userMessages().filter(m=>!oldIds.has(m.id)&&m.text===command.text.trim());
        if(posted.length>1){if(isDot)stopReason='ambiguous-post';return {ambiguous:true};}
        // A queue still present alongside a same-text post is not proof that
        // this exact queued send produced it. Wait for its own transition.
        if(posted.length===1&&(!claim.queuedId||!rows.some(entry=>entry.id===claim.queuedId)))return {posted:posted[0]};
        const queued=rows.filter(entry=>!oldQueueIds.has(entry.id)&&entry.text===command.text.trim());
        if(queued.length>1){if(isDot)stopReason='ambiguous-queue';return {ambiguous:true};}
        if(queued.length===1){
          if(claim.queuedId&&claim.queuedId!==queued[0].id){if(isDot)stopReason='ambiguous-queue';return {ambiguous:true};}
          claim.queuedId=queued[0].id;return {queued:queued[0].state};
        }
        return null;
      };
      let observed=await waitFor(observe,command.expiresAt);
      if(observed?.queued==='sending'||observed?.queued==='queued'){
        // A normal native queue is progress, not a failed send. Keep this
        // original live claim open briefly; never click Send again.
        observed=await waitFor(()=>{
          const next=observe();
          return next?.queued==='sending'||next?.queued==='queued'?null:next;
        },Math.min(command.expiresAt,Date.now()+5000))||observed;
      }
      if(observed?.posted)claim.posted=observed.posted;
      if(claim.posted&&isDot){replyWaitStarted=Date.now();lastRoomRefresh=0;}
      const response=claim.posted?result('accepted','Message appeared in the browser chat.',claim.posted.id,claim.posted.turnId):
        {...result('uncertain',claim.queuedId?queueMessage(claim):'Send was clicked but the posted message could not be verified. Check the chat before retrying.'),...queueReceipt(claim)};
      return isDot?{...response,_receiverDiagnostic:{hookVersion:VERSION,reason:claim.posted?'posted':stopReason==='none'?'deadline':stopReason,interference}}:response;
    }catch{return clicked?result('uncertain','Send outcome is uncertain. Check the chat before retrying.'):await rejectInserted('The editor refused the message.');}
    finally{
      stopMonitoring();
      for(const type of controlEvents)document.removeEventListener(type,controlInteraction,true);
      // Return only the control borrowed by this send, with no desktop edit,
      // navigation, pending draft or separate submission to take ownership of.
      verifiedAttachment?.bytes.fill(0);
      if(handoffTaken&&!handoffIntervened&&!intervened&&!desktopSubmitted&&!retired&&!navigating&&location.href===TARGET&&!blocked()&&!clean(editor())&&!hasComposerAttachments(editor())&&!nativeQueueRows().length){
        const release=taskControl(false);
        if(release){release.click();await waitFor(()=>location.href!==TARGET||taskControl(true),Date.now()+1000);}
      }
      sending=false;inspect();
    }
  }
  // A durable native-host archive and exact original Watch send claim are both
  // required. The page's transient queue id is never transferable to a reload.
  const retiredQueueClaims=new Set();
  async function retireFailedQueue(command){
    const base={requestId:command.requestId,threadId:command.threadId,queueId:command.queueId,
      documentId,archiveId:command.archiveId};
    const fail=()=>({...base,removed:false});
    const safe=()=>!isDot&&!retired&&!navigating&&location.href===TARGET&&command.url===TARGET&&
      command.documentId===documentId&&TARGET.endsWith('/'+command.threadId)&&
      Number.isSafeInteger(command.expiresAt)&&command.expiresAt>Date.now()&&
      command.expiresAt<=Date.now()+5000&&!sending&&!learning&&!selfDriving&&
      !blocked()&&!nativeReconnecting()&&!voiceBusy()&&!stopped()&&!openMenuEl()&&
      !readQuestion()&&!clean(editor())&&Date.now()-lastInteraction>=10000;
    if(!safe()||typeof command.archiveId!=='string'||retiredQueueClaims.has(command.archiveId)||
      !/^[a-f0-9]{64}$/.test(command.textHash))return fail();
    const matching=()=>nativeQueueRows().filter(entry=>entry.id===command.queueId);
    const rows=matching(),entry=rows[0],claim=sendClaims.get(command.requestId);
    if(rows.length!==1||entry.failed!==true||!['blocked','uncertain'].includes(entry.state)||!entry.text||
      !entry.row.querySelector('.text-warning,button[aria-label="Retry"]')||
      !claim||!claim.clicked||claim.questionItemId!==null||claim.threadId!==command.threadId||
      claim.text!==entry.text||claim.queuedId!==entry.id||
      [...sendClaims.values()].filter(value=>value.queuedId===entry.id).length!==1)return fail();
    // A saved copy is not proof that an ambiguous Send reached the chat. Only
    // the original in-document claim plus its exact posted message may retire a row.
    if(typeof command.confirmedMessageId!=='string'||!command.confirmedMessageId)return fail();
    const confirmed=userMessages().filter(message=>message.id===command.confirmedMessageId&&
      message.text===claim.text&&!claim.oldIds.has(message.id));
    if(confirmed.length!==1)return fail();
    const hash=await crypto.subtle.digest('SHA-256',new TextEncoder().encode(JSON.stringify([command.threadId,entry.text])));
    const digest=[...new Uint8Array(hash)].map(byte=>byte.toString(16).padStart(2,'0')).join('');
    if(digest!==command.textHash||!safe()||matching().length!==1||matching()[0].row!==entry.row)return fail();
    const buttons=[...entry.row.querySelectorAll('button[aria-label="Delete queued message"]')]
      .filter(button=>displayed(button)&&!button.disabled&&button.getAttribute('aria-disabled')!=='true');
    if(buttons.length!==1||!entry.row.isConnected)return fail();
    retiredQueueClaims.add(command.archiveId); // at most one native Delete click
    sending=true;
    try{
      buttons[0].click();
      await waitFor(()=>!entry.row.isConnected,Math.min(command.expiresAt,Date.now()+1800));
      const removed=!entry.row.isConnected;
      lastSent=0;inspect();
      return {...base,removed};
    }catch{return fail();}finally{sending=false;}
  }
  const voiceCallShowing=()=>[...document.querySelectorAll('button')].some(button=>
    /^(Hang up|End voice chat|Stop voice chat|End Voice|Ending voice chat|Cancel voice chat)$/.test(label(button))&&displayed(button));
  // A reload loses nothing here: no draft, call, running response, open menu or queued message, and no click or
  // key press in flight. Someone merely looking at the page does not block it; they are who the reload is for.
  // A page that only just loaded is left alone, so one request can never reload it twice.
  const reloadSafe=()=>{const composer=editor();return !isDot&&!retired&&!navigating&&location.href===TARGET&&performance.now()>=15000&&
    !sending&&!learning&&!selfDriving&&!pickerRefreshPending&&!voiceCallShowing()&&!stopped()&&!blocked()&&!openMenuEl()&&
    Date.now()-lastInteraction>=1500&&!!composer&&!clean(composer)&&!nativeQueueRows().length;};
  const onCommand=(command,sender,respond)=>{
    if(sender.id!==chrome.runtime.id)return;
    if(location.href!==TARGET){handle.stop();return;}
    if(command?.kind==='receiver-diagnostic'){
      if(isDot&&!retired&&!navigating&&location.href===TARGET&&command.url===TARGET&&command.documentId===documentId)
        respond({documentId,hookVersion:VERSION,voiceHookVersion:nativeVoice?.hookVersion?.()||null});
      return;
    }
    if(command?.kind==='popup-hook-version'){
      if(!retired&&location.href===TARGET){
        void Promise.resolve(nativeVoice?.probeHook?.()).then(()=>{
          respond({
            contentVersion:VERSION,
            voiceHookVersion:nativeVoice?.hookVersion?.()||null,
            hookAcked:Boolean(nativeVoice?.hookAcked?.()),
            callActive:voiceCallShowing()||Boolean(nativeVoice?.busy?.()),
            sending:Boolean(sending),
            ...(isDot?{
              refreshBusy:voiceBusy()||stopped()||Boolean(clean(editor()))||hasComposerAttachments(editor()),
              dotLoadError:!dotIdentity()&&dotLoadError(),
            }:{}),
          });
        });
        return true;
      }
      return;
    }
    if(command?.kind==='queue-retire'){void retireFailedQueue(command).then(respond,()=>respond({requestId:command.requestId,threadId:command.threadId,queueId:command.queueId,documentId,archiveId:command.archiveId,removed:false}));return true;}
    if(command?.kind==='feedback-lease'||command?.kind==='feedback-release'){
      if(command.url!==TARGET||command.documentId!==documentId||retired||navigating||location.href!==TARGET)return;
      if(command.kind==='feedback-release'){
        if(feedbackLease===command.requestId){clearTimeout(feedbackLeaseTimer);feedbackLease=null;sending=false;inspect();}
        respond({released:true,documentId});return;
      }
      if(isDot||sending||learning||selfDriving||blocked()||!Number.isSafeInteger(command.expiresAt)||command.expiresAt<=Date.now()||command.expiresAt>Date.now()+15000){respond({leased:false,documentId});return;}
      feedbackLease=command.requestId;sending=true;
      feedbackLeaseTimer=setTimeout(()=>{if(feedbackLease===command.requestId){feedbackLease=null;sending=false;inspect();}},Math.max(1,command.expiresAt-Date.now()+500));
      respond({leased:true,documentId});return;
    }
    if(command?.kind==='navigate-receiver'){
      const composer=editor();
      const call=voiceCallShowing();
      const safe=!isDot&&!retired&&!navigating&&location.href===TARGET&&command.url===TARGET&&command.documentId===documentId&&
        LOCAL.test(command.targetUrl)&&Number.isSafeInteger(command.expiresAt)&&command.expiresAt>Date.now()&&command.expiresAt<=Date.now()+10000&&
        document.visibilityState==='hidden'&&!sending&&!learning&&!selfDriving&&!call&&!stopped()&&!blocked()&&!openMenuEl()&&
        Date.now()-lastInteraction>=10000&&!!composer&&!clean(composer)&&!nativeQueueRows().length;
      if(!safe){respond({navigated:false,documentId});return;}
      // Use the app's router when the exact sidebar link is rendered. The
      // destination's own observation, not this acknowledgement, proves ready.
      const link=[...document.querySelectorAll('a[data-interactive-row-link=true]')].find(a=>
        a.getAttribute('href')===new URL(command.targetUrl).pathname&&
        a.closest('[data-app-action-sidebar-thread-row]')?.getAttribute('data-app-action-sidebar-thread-id')===`local:${command.targetUrl.split('/').at(-1)}`&&
        !a.closest('main,[data-turn-key],[data-message-id]')&&displayed(a));
      navigating=true;latestUntil=0;
      if(link)link.click();else location.assign(command.targetUrl);
      // Restore the source's readiness if the app refuses its router click.
      // Never turn a refused navigation into a stuck, permanently busy page.
      setTimeout(()=>{if(!retired&&location.href===TARGET){navigating=false;last='';inspect();}},1500);
      respond({navigated:true,documentId});return;
    }
    if(navigating&&command?.kind==='native-voice-check'){respond({ready:false});return;}
    if(navigating&&command?.kind==='native-voice'){respond(false);return;}
    if(command?.kind==='native-voice-check'){void Promise.resolve(nativeVoice?.refresh()).then(ready=>respond({ready:Boolean(ready)}));return true;}
    if(command?.kind==='native-voice'){void nativeVoice?.command(command).then(respond);return true;}
    if(command?.kind==='native-voice-lost'){nativeVoice?.cancel();respond({closed:true});return;}
    if(command?.kind==='observe'){
      if(command.url!==undefined&&(command.url!==TARGET||command.documentId!==documentId))return;
      if(command.latest===true&&command.url===TARGET&&command.documentId===documentId&&
        Number.isSafeInteger(command.expiresAt)&&command.expiresAt>Date.now()&&command.expiresAt<=Date.now()+10000){
        latestUntil=command.expiresAt;latestMoves=0;
        refreshHiddenRoom(true);
        if(!historyUntil||Date.now()>=historyUntil){historyUntil=Math.min(Date.now()+14000,command.expiresAt+10000);historyMoves=0;historyAt=0;historyPhase=0;historyScroll=null;}
        // Explicit Watch picker refresh: one read-only menu pass, never a setting
        // change. Do not take over a menu or composer the desktop user is using.
        if(command.refreshPicker===true){
          pickerRefreshPending=null;
          // The short opening lease authenticates this command; a separately
          // bounded picker lease allows the existing 10s quiet period to finish.
          const pickerExpiresAt=command.pickerExpiresAt??command.expiresAt;
          if(Number.isSafeInteger(pickerExpiresAt)&&pickerExpiresAt>=command.expiresAt&&pickerExpiresAt>Date.now()&&pickerExpiresAt<=Date.now()+14000){
            if(canLearn(true))learn(pickerExpiresAt);
            else if(canLearn(true,true)||(learning&&selfDriving&&pickerIdle()))
              pickerRefreshPending={expiresAt:pickerExpiresAt,interaction:lastInteraction,visibility:document.visibilityState,focused:document.hasFocus()};
          }
        }
        // A Watch message changed this chat's model, effort or speed on the server.
        // This page reads those only while it loads, so reload it, but only when idle.
        if(command.resyncSettings===true&&reloadSafe()){
          navigating=true;respond({documentId,resyncing:true});
          // If the browser refuses the reload, do not leave the page permanently busy.
          setTimeout(()=>{if(!retired&&location.href===TARGET){navigating=false;last='';inspect();}},1500);
          location.reload();return;
        }
      }
      if(command.refreshVoice===true&&command.url===TARGET&&command.documentId===documentId&&
        Number.isSafeInteger(command.expiresAt)&&command.expiresAt>Date.now()&&command.expiresAt<=Date.now()+10000){
        void Promise.resolve(nativeVoice?.refresh()).then(()=>{if(!retired&&location.href===TARGET){lastSent=0;inspect();}respond({documentId});});return true;
      }
      lastSent=0;inspect(command.url!==undefined);respond({documentId});return;
    }
    if(command?.kind==='send-media-chunk'){
      respond(acceptMediaChunk(command));return;
    }
    if(command?.kind!=='send')return;
    void send(command).then(respond);return true;
  };
  chrome.runtime.onMessage?.addListener(onCommand);
  function schedule(){observationDirty=true;if(!retired&&!scheduled){scheduled=true;queueMicrotask(()=>inspect(false));}}
  // A Dot is enabled only after this browser's user explicitly selects it.
  // Selection stays in extension-local storage, never in the shipped files.
  function selected(value){
    const next=value && /^[a-f0-9]{32}$/.test(value.namespace||'') &&
      typeof value.profileLabel==='string' && value.profileLabel.length<=200 && /.+[’']s profile$/.test(value.profileLabel)
      ? {namespace:value.namespace,profileLabel:value.profileLabel}:null;
    if(JSON.stringify(next)!==JSON.stringify(dotSelection)){dotSelectionRevision++;nativeVoice?.cancel();}
    dotSelection=next;selectionLoaded=true;last='';schedule();
  }
  const selectionChanged=(changes,area)=>{
    if(isDot&&area==='local'&&Object.hasOwn(changes,'dotSelection'))selected(changes.dotSelection.newValue);
  };
  if(isDot){
    try{Promise.resolve(chrome.storage?.local?.get('dotSelection')).then(value=>selected(value?.dotSelection)).catch(()=>selected(null));}catch{selected(null);}
    chrome.storage?.onChanged?.addListener(selectionChanged);
  }
  const pageObserver=new MutationObserver(schedule);
  pageObserver.observe(document.documentElement,{subtree:true,childList:true,characterData:true,attributes:true});
  document.addEventListener('visibilitychange',schedule);
  document.addEventListener('input',schedule,true);document.addEventListener('change',schedule,true);
  const tick=setInterval(()=>inspect(false),1000);
  const handle={url:TARGET,version:VERSION,alive:true,stop(){
    if(retired)return;
    retired=true;handle.alive=false;cachedObservation=null;roleEpoch++;clearStagedMedia();
    nativeVoice?.stop();
    clearTimeout(loadErrorTimer);loadErrorTimer=null;clearTimeout(feedbackLeaseTimer);clearInterval(tick);pageObserver.disconnect();document.removeEventListener('visibilitychange',schedule);
    document.removeEventListener('input',schedule,true);document.removeEventListener('change',schedule,true);
    // Document listeners otherwise retain every retired receiver across SPA navigation.
    for(const type of interactionEvents)document.removeEventListener(type,onInteraction,true);
    try{chrome.runtime.onMessage?.removeListener(onCommand);chrome.storage?.onChanged?.removeListener(selectionChanged);}catch{}
  }};
  window.__agenticWearCloudReceiver=handle;
  schedule();
})();
