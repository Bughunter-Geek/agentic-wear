import { spawn } from 'node:child_process';
import { createHash } from 'node:crypto';
import { mkdtempSync, mkdirSync, writeFileSync, readFileSync, existsSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { expect, it } from 'vitest';
import { digest } from '../src/t3-approval.js';

it.each(['command','CommandLine','metadata','unknown','invalidMetadata','array'])('lossless ACP observer with simulated native process (supported string: %s)',async field=>{
  const supported=['command','CommandLine','metadata'].includes(field);
  const home=mkdtempSync(join(tmpdir(),'aw-capture-')), base=join(home,'.agentic-wear');mkdirSync(base);
  const upstream=join(home,'native.mjs');
  const command="printf '%s\\n' 'alpha beta'\n# final line  ";
  const update={jsonrpc:'2.0',method:'session/update',params:{sessionId:'session',update:{sessionUpdate:'tool_call',toolCallId:'native',kind:'execute',rawInput:{[field==='array'?'command':['metadata','unknown','invalidMetadata'].includes(field)?'CommandLine':field]:field==='array'?['printf','alpha beta']:command,...(field==='metadata'?{WaitMsBeforeAsync:1000,toolSummary:'Test',toolAction:'run_command',SafeToAutoRun:true}:field==='unknown'?{executable:'other'}:field==='invalidMetadata'?{WaitMsBeforeAsync:'invalid'}:{})}}}};
  const request={jsonrpc:'2.0',id:9,method:'session/request_permission',params:{sessionId:'session',toolCall:{toolCallId:'native',kind:'execute'},options:[{kind:'allow_once',optionId:'allow1'},{kind:'reject_once',optionId:'deny1'}]}};
  const program=`#!/usr/bin/env node\nimport {createInterface} from 'node:readline';createInterface({input:process.stdin}).on('line',line=>{const m=JSON.parse(line);if(m.method==='session/new'){process.stdout.write(JSON.stringify({jsonrpc:'2.0',id:m.id,result:{sessionId:'session'}})+'\\n');process.stdout.write(${JSON.stringify(JSON.stringify(update)+'\n'+JSON.stringify(request)+'\n')});}else process.stdout.write(JSON.stringify({echo:line})+'\\n');});`;
  writeFileSync(upstream,program,{mode:0o700});writeFileSync(join(base,'antigravity-command-capture.json'),JSON.stringify({upstream,sha256:createHash('sha256').update(program).digest('hex')}));
  const captures = join(base, "antigravity-command-capture"); mkdirSync(captures, { mode: 0o700 });
  const stale = join(captures, "a".repeat(64) + ".json");
  const live = join(captures, "b".repeat(64) + ".json");
  for (const [path, pid] of [[stale, 2147483647], [live, process.pid]] as const) {
    writeFileSync(path, JSON.stringify({ version: 1, pid, heartbeat: Date.now() - 300_000, command: "private fixture" }), { mode: 0o600 });
  }
  const child=spawn(process.execPath,[resolve('scripts/antigravity-command-capture.mjs')],{env:{...process.env,AW_CAPTURE_HOME:home},stdio:['pipe','pipe','pipe']});
  let output='',errors='';child.stdout.on('data',b=>output+=b);child.stderr.on('data',b=>errors+=b);
  async function until(f:()=>boolean) {const end=Date.now()+3000;while(!f()&&Date.now()<end)await new Promise(r=>setTimeout(r,10));expect(f(),errors).toBe(true);}
  try {
    child.stdin.write(JSON.stringify({jsonrpc:'2.0',id:1,method:'session/new',params:{cwd:'/tmp'}})+'\n');
    await until(()=>output.includes(JSON.stringify(request)));
    expect(output).toContain(JSON.stringify(update)+'\n'+JSON.stringify(request)+'\n');
    expect(existsSync(stale)).toBe(false);
    expect(existsSync(live)).toBe(true);
    const receipt=join(base,'antigravity-command-capture',digest(['session','native'])+'.json');
    expect(existsSync(receipt)).toBe(supported);
    if(supported) expect(JSON.parse(readFileSync(receipt,'utf8'))).toMatchObject({command,cwd:'/tmp',nativeId:'native',sessionId:'session'});
    const response=JSON.stringify({jsonrpc:'2.0',id:9,result:{outcome:{outcome:'selected',optionId:'allow1'}}});
    child.stdin.write(response+'\n');await until(()=>output.includes('echo'));
    expect(JSON.parse(output.trim().split('\n').at(-1)!).echo).toBe(response);expect(existsSync(receipt)).toBe(false);
  } finally {child.kill();await new Promise<void>(r=>child.once('exit',()=>r()));rmSync(home,{recursive:true,force:true});}
});
