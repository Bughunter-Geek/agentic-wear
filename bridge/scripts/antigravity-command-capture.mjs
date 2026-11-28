#!/usr/bin/env node
// Transparent ACP observer. Never creates decisions or edits the original JSON-RPC bytes.
import { spawn } from 'node:child_process';
import { createHash, randomUUID } from 'node:crypto';
import { mkdirSync, readdirSync, lstatSync, linkSync, readFileSync, writeFileSync, renameSync, unlinkSync } from 'node:fs';
import { homedir } from 'node:os';
import { join } from 'node:path';
const home = process.env.AW_CAPTURE_HOME || homedir();
const dir = join(home, '.agentic-wear', 'antigravity-command-capture');
const config = JSON.parse(readFileSync(join(home, '.agentic-wear', 'antigravity-command-capture.json'), 'utf8'));
if (createHash('sha256').update(readFileSync(config.upstream)).digest('hex') !== config.sha256) throw Error('Antigravity upstream changed; capture requires revalidation');
mkdirSync(dir, { recursive: true, mode: 0o700 });
const epoch = randomUUID(), pending = new Map(), calls = new Map(), sessionCwds = new Map(), setupRequests = new Map(), ambiguous = new Set();
const hash = value => createHash('sha256').update(JSON.stringify(value)).digest('hex');
const file = (sessionId, nativeId) => join(dir, hash([sessionId, nativeId])+'.json');
const atom = (path, value) => { const temp=path+'.'+epoch; writeFileSync(temp, JSON.stringify(value), { mode:0o600 }); renameSync(temp,path); };
// Only collect old files written by a process the OS confirms is gone.
function abandoned(path) {
  const stat = lstatSync(path);
  if (!stat.isFile() || stat.uid !== process.getuid() || (stat.mode & 0o077) || stat.size > 64000) return false;
  const value = JSON.parse(readFileSync(path, 'utf8'));
  if (value.version !== 1 || !Number.isSafeInteger(value.pid) || value.pid <= 0 ||
      !Number.isFinite(value.heartbeat) || Date.now() - value.heartbeat < 120000) return false;
  try { process.kill(value.pid, 0); } catch (err) { return err.code === 'ESRCH'; }
  return false;
}
function clearAbandoned() {
  for (const name of readdirSync(dir)) {
    if (!/^[a-f0-9]{64}\.json(?:\.[a-f0-9-]{36})?$/u.test(name)) continue;
    const path = join(dir, name);
    const moved = path + '.' + randomUUID();
    try {
      if (!abandoned(path)) continue;
      renameSync(path, moved);
      if (!abandoned(moved)) {
        // A live writer replaced the original between the check and rename.
        // Restore its inode only if no newer witness has taken its place.
        try { linkSync(moved, path); } catch (error) { if (error.code !== 'EEXIST') throw error; }
      }
      unlinkSync(moved);
    } catch { /* A competing writer or unreadable witness cannot authorize a decision. */ }
  }
}
clearAbandoned();
const own = value => value && typeof value === 'object' && !Array.isArray(value);
const key = (s,n) => JSON.stringify([s,n]);
const save = () => { for (const p of pending.values()) atom(file(p.sessionId,p.nativeId), {...p, heartbeat:Date.now()}); };
function remove(rpcId) { const p=pending.get(JSON.stringify(rpcId)); if (!p) return; pending.delete(JSON.stringify(rpcId)); try { const path=file(p.sessionId,p.nativeId); if(JSON.parse(readFileSync(path,'utf8')).epoch===epoch) unlinkSync(path); } catch {} }
function observe(message, fromAgent) {
  if (!own(message)) return;
  if (!fromAgent) {
    if (['session/new','session/load','session/resume'].includes(message.method) && own(message.params) && typeof message.params.cwd==='string') {
      setupRequests.set(JSON.stringify(message.id),message.params.cwd);
      if(typeof message.params.sessionId==='string') sessionCwds.set(message.params.sessionId,message.params.cwd);
    }
    if ('id' in message && !message.method) remove(message.id); return;
  }
  if ('id' in message && own(message.result) && typeof message.result.sessionId==='string') {
    const cwd=setupRequests.get(JSON.stringify(message.id)); if(cwd)sessionCwds.set(message.result.sessionId,cwd);setupRequests.delete(JSON.stringify(message.id));
  }
  const p=message.params;
  if (!own(p) || typeof p.sessionId !== 'string') return;
  if (message.method==='session/update' && own(p.update) && ['tool_call','tool_call_update'].includes(p.update.sessionUpdate)) {
    const u=p.update;
    if (typeof u.toolCallId!=='string') return;
    const k=key(p.sessionId,u.toolCallId), prior=calls.get(k) || {};
    calls.set(k,{...prior,...u});
    if (['completed','failed'].includes(u.status)) calls.delete(k);
    if(calls.size>2000) calls.clear();
  }
  if (message.method!=='session/request_permission' || !('id' in message) || !own(p.toolCall) || typeof p.toolCall.toolCallId!=='string') return;
  const nativeKey=key(p.sessionId,p.toolCall.toolCallId);
  if(ambiguous.has(nativeKey)) return;
  const duplicates=[...pending].filter(([,v])=>key(v.sessionId,v.nativeId)===nativeKey);
  if(duplicates.length) {ambiguous.add(nativeKey);for(const [k] of duplicates)remove(JSON.parse(k));return;}
  const c={...calls.get(key(p.sessionId,p.toolCall.toolCallId)),...p.toolCall};
  const raw=c.rawInput;
  const commandKeys=['CommandLine','command_line','commandLine','command'];
  const cwdKeys=['Cwd','WorkingDirectory','working_dir','workingDir','cwd'];
  const metadataKeys=['WaitMsBeforeAsync','toolSummary','toolAction','SafeToAutoRun'];
  const metadataValid=own(raw) && Object.entries(raw).every(([k,v])=>!metadataKeys.includes(k) || (k==='WaitMsBeforeAsync' ? Number.isFinite(v) && v>=0 : k==='SafeToAutoRun' ? typeof v==='boolean' : typeof v==='string' && v.length<=4000));
  const commands=own(raw)?commandKeys.filter(k=>k in raw):[];
  const directories=own(raw)?cwdKeys.filter(k=>k in raw):[];
  const command=commands.length===1?raw[commands[0]]:undefined;
  const cwd=directories.length===1?raw[directories[0]]:sessionCwds.get(p.sessionId);
  // Only the lossless string command form is supported; argv, executable/title guesses and extensions fail closed.
  if ((c.kind!==undefined && c.kind!=='execute') || !own(raw) || typeof command!=='string' || directories.length>1 || (!metadataValid || Object.keys(raw).some(k=>![...commandKeys,...cwdKeys,...metadataKeys].includes(k))) ||
      command.length<1 || command.length>4000 || typeof cwd!=='string' || !cwd.startsWith('/') || cwd.length>500 ||
      /[\p{Cf}\p{Cs}\u0000-\u0008\u000b-\u001f\u007f]/u.test(command+cwd) ||
      !Array.isArray(p.options) || p.options.filter(o=>o.kind==='allow_once').length!==1 || p.options.filter(o=>o.kind==='reject_once').length!==1) return;
  const createdAt=Date.now();
  pending.set(JSON.stringify(message.id),{version:1,epoch,pid:process.pid,sessionId:p.sessionId,nativeId:c.toolCallId,command,cwd,createdAt,heartbeat:createdAt});save();
}
function relay(input, output, fromAgent) {
  let buffer=Buffer.alloc(0), disabled=false;
  input.on('data',chunk=>{
    if (!disabled) {
      buffer=Buffer.concat([buffer,chunk]);
      if (buffer.length>4*1024*1024) { disabled=true; buffer=Buffer.alloc(0); for(const k of [...pending.keys()])remove(JSON.parse(k)); }
      let end;
      while (!disabled && (end=buffer.indexOf(10))>=0) { const line=buffer.subarray(0,end);buffer=buffer.subarray(end+1);try { observe(JSON.parse(line.toString('utf8')),fromAgent); } catch { /* malformed/unsupported input is not actionable */ } }
    }
    if(!output.write(chunk)) input.pause(),output.once('drain',()=>input.resume());
  });
  input.on('end',()=>output.end());
}
const child=spawn(config.upstream,process.argv.slice(2),{stdio:['pipe','pipe','inherit']});
relay(process.stdin,child.stdin,false);relay(child.stdout,process.stdout,true);
const timer=setInterval(()=>{try { for(const [k,p] of pending) if(Date.now()-p.createdAt>=120000)remove(JSON.parse(k)); save(); } catch { /* stale heartbeat disables controls */ }},2000);timer.unref();
const cleanup=()=>{clearInterval(timer);for(const k of [...pending.keys()])remove(JSON.parse(k));};
child.on('error',()=>{cleanup();process.exitCode=1;});
child.on('exit',(code)=>{cleanup();process.exit(code??1);});
for(const sig of ['SIGINT','SIGTERM','SIGHUP']) process.on(sig,()=>{cleanup();child.kill(sig);});
