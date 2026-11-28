import type { ChatSnapshot } from "./app-server-client.js";

import { boundedHistory } from "./chat-history-window.js";
// Only inline FCM is a tiny preview. The inbox carries the larger complete window.
const INLINE_BYTES=1900; // AES-GCM/base64 plus envelope stays below FCM's 3000 chars.
export function cloudHistoryPayloads(snapshot:ChatSnapshot,generatedAt:number,requestId?:string) {
  const full={version:1 as const,kind:"chat.snapshot",requestId,...snapshot,
    paragraphs:[],messages:boundedHistory(snapshot.messages),generatedAt};
  // Budgeted with `partial` present; dropped again below when nothing was trimmed.
  const inline:Omit<typeof full,"messages">&{messages:(typeof full.messages[number]&{truncated?:true})[];partial?:true;activityTail?:NonNullable<ChatSnapshot["activitySteps"]>}={...full,messages:full.messages.map(m=>({...m})),partial:true};
  const size=()=>Buffer.byteLength(JSON.stringify(inline),"utf8");
  // Activity history is optional preview metadata, not conversation content.
  // Keep the entire list in the inbox; omit, never send [] or a misleading
  // prefix, when it cannot fit inline. Watch209 preserves omitted metadata;
  // earlier Watches ignore the field. This also works with no message rows.
  const omittedActivity=Boolean(inline.activitySteps?.length && size()>INLINE_BYTES);
  // The running turn's latest steps still ride along as a small tail the Watch merges by id, so a step that just
  // started shows at once instead of after the next inbox fetch. Older Watches ignore the field.
  const steps=inline.activitySteps??[];
  const tail=omittedActivity?steps.filter(step=>step.turnId===steps.at(-1)!.turnId).slice(-3):undefined;
  if(omittedActivity){delete inline.activitySteps;if(tail?.length)inline.activityTail=tail;}
  // Missing agents in a partial push means omitted, never finished or cleared.
  // The full inbox snapshot keeps the complete bounded observation.
  const omittedAgents=Boolean(inline.agents?.length && size()>INLINE_BYTES);
  if(omittedAgents)delete inline.agents;
  // A missing queue in a partial push means unknown, never an empty queue.
  // The complete inbox payload retains every observed entry without truncation.
  const omittedQueue=Boolean(inline.browserQueue?.length && size()>INLINE_BYTES);
  if(omittedQueue)delete inline.browserQueue;
  const omittedSavedDrafts=Boolean(inline.savedBrowserDrafts?.length && size()>INLINE_BYTES);
  if(omittedSavedDrafts)delete inline.savedBrowserDrafts;
  // A full native catalog belongs in the inbox, not an oversized wake push.
  // Omit every picker field together so a partial preview preserves the prior picker.
  const omittedPicker=Boolean((inline.cloudCapabilities || inline.cloudModels || inline.cloudEfforts || inline.cloudModel || inline.cloudEffort) && size()>INLINE_BYTES);
  if(omittedPicker){
    delete inline.cloudCapabilities;delete inline.cloudModel;delete inline.cloudModels;delete inline.cloudEffort;delete inline.cloudEfforts;
    // A matching refresh must wait for the full inbox snapshot, not complete
    // against a preview that omitted the requested picker.
    inline.requestId = undefined;
  }
  // Preserve the latest prompt/reply together. Retain more history whenever it
  // fits; normal inbox delivery supplies the complete bounded history window.
  while(size()>INLINE_BYTES && inline.messages.length>2)inline.messages.shift();
  // Never truncate answer choices or send an incomplete question. Oversized cards
  // arrive intact through the inbox; the partial push is only a wake-up hint.
  let omittedQuestion=false;
  if(size()>INLINE_BYTES && inline.messages.some(m=>m.questions?.length || m.kind === "permission")) {
    inline.messages=inline.messages.filter(m=>!m.questions?.length && m.kind !== "permission");omittedQuestion=true;
  }
  if (inline.messages.length === 0 && full.messages.length > 0) inline.historyLoading = true;
  while(size()>INLINE_BYTES && inline.messages.length){
    const longest=inline.messages.reduce((a,b)=>a.text.length>b.text.length?a:b);
    const original=Array.from(longest.text);
    if(original.length<=16)break; // Metadata, rather than text, needs a wake-only preview.
    longest.text=original.slice(0,Math.max(8,Math.floor(original.length*0.75))).join("");
    // Truncation belongs to transport metadata, never the assistant's text.
    longest.truncated=true;
  }
  // The tail is the most optional part: it goes first, before the preview falls back to a wake-only hint.
  if(size()>INLINE_BYTES && inline.activityTail)delete inline.activityTail;
  if(size()>INLINE_BYTES) {
    // Do not let optional or future metadata prevent the complete inbox payload.
    // No request ID: a picker refresh must complete against the full snapshot.
    // historyLoading prevents an empty wake hint from clearing cached messages.
    const wake: typeof inline = {version:1,kind:"chat.snapshot",requestId:undefined,threadId:snapshot.threadId,
      title:Array.from(snapshot.title).slice(0,80).join(""),status:snapshot.status,
      paragraphs:[],messages:[],generatedAt,partial:true,historyLoading:true};
    // Even a wake-only preview keeps the step tail when it fits.
    if(tail?.length && Buffer.byteLength(JSON.stringify({...wake,activityTail:tail}),"utf8")<=INLINE_BYTES)return {full,inline:{...wake,activityTail:tail}};
    return {full,inline:wake};
  }
  const trimmed=omittedActivity||omittedAgents||omittedQueue||omittedSavedDrafts||omittedPicker||omittedQuestion||inline.messages.length<full.messages.length||inline.messages.some(m=>m.truncated===true);
  if(!trimmed)delete inline.partial;
  return {full,inline};
}
