// Reject unexpected fields, stale frames and unscoped routes before persistence.
export function validDotRouteDiagnostic(raw,manifest,now=Date.now()){
  const routes=manifest.content_scripts?.find(x=>x.js?.includes('dot-route-diagnostic.js'))?.matches??[];
  const exact=(value,keys)=>value&&typeof value==='object'&&!Array.isArray(value)&&Object.keys(value).length===keys.length&&keys.every(k=>Object.hasOwn(value,k));
  return !!(exact(raw,['kind','version','url','documentId','observedAt','rowIds','profiles','counts'])&&
    raw.kind==='dot-route-diagnostic'&&raw.version===1&&routes.includes(raw.url)&&
    typeof raw.documentId==='string'&&/^[a-f0-9-]{36}$/.test(raw.documentId)&&
    Number.isSafeInteger(raw.observedAt)&&raw.observedAt<=now+5000&&now-raw.observedAt<=15000&&
    Array.isArray(raw.rowIds)&&raw.rowIds.length<=3&&raw.rowIds.every(x=>typeof x==='string'&&/^[A-Za-z0-9_~:-]{1,240}$/.test(x))&&
    Array.isArray(raw.profiles)&&raw.profiles.length<=3&&raw.profiles.every(x=>exact(x,['tag','label','orbit'])&&
      typeof x.tag==='string'&&/^[A-Z]{1,20}$/.test(x.tag)&&typeof x.label==='string'&&x.label.length<=96&&!/[\x00-\x1f]/.test(x.label)&&typeof x.orbit==='boolean')&&
    exact(raw.counts,['rows','otherRows','editor','send','startCall','hangUp'])&&Object.values(raw.counts).every(x=>Number.isSafeInteger(x)&&x>=0&&x<=1000));
}
