import { chmodSync, mkdtempSync, rmSync, writeFileSync, readFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { createHash } from "node:crypto";
import { describe, expect, it } from "vitest";
import { ParadeeWorker } from "../src/paradee-worker.js";
import { residentParadeeFactory, MacReadAloud } from "../src/local-speech.js";

function fixture(mode = "normal") {
  const dir = mkdtempSync(join(tmpdir(), "resident-paradee-"));
  const python = join(dir, "python");
  writeFileSync(python, `#!/usr/bin/env node
const fs = require('node:fs');
fs.appendFileSync(${JSON.stringify(join(dir, "starts"))}, 'start\\n');
const rl = require('node:readline').createInterface({input:process.stdin});
let active='';
rl.on('line', line => {
 const r=JSON.parse(line);fs.appendFileSync(${JSON.stringify(join(dir, "requests"))},line+'\\n');
 if (${JSON.stringify(mode)}==='hang') return;
 if (${JSON.stringify(mode)}==='crash') {process.exit(1);return;}
 if (${JSON.stringify(mode)}==='oversized') {process.stdout.write('x'.repeat(258000));return;}
 if(r.op==='start') active=r.token;
 if(r.op==='stop'&&active===r.token) active='';
 const result={request:r.request};
 if(r.op==='ping')result.ready=true;
 else if(r.op==='stop')result.stopped=true;
 else if(active!==r.token)result.error='inactive';
 else {result.done=r.op==='next';result.pcm=result.done?'':'AQACAA==';}
 if(${JSON.stringify(mode)}==='wrong')result.request++;
 setTimeout(()=>process.stdout.write(JSON.stringify(result)+'\\n'),${mode === "slow" ? 30 : 0});
});
`);
  chmodSync(python, 0o755);
  const model = join(dir, "model"), config = join(dir, "config"), script = join(dir, "stream.py"), worker = join(dir, "worker.py");
  for (const path of [model, config, script, worker]) writeFileSync(path, "fixture");
  const spec = { python, worker, model, config, voice: "af_heart" };
  const runtime = join(dir, "runtime.json");
  writeFileSync(runtime, JSON.stringify({ ...spec, script, schema: 2, engine: "paradee", workerProtocol: 1 }));
  const sha = createHash("sha256").update("fixture").digest("hex");
  return {dir,spec,runtime,pins:{model:sha,config:sha},done:()=>rmSync(dir,{recursive:true,force:true})};
}

describe("resident Paradee", () => {
  it("warms once and keeps the same process across complete sessions and exact-ID stops", async () => {
    const f=fixture();const factory=residentParadeeFactory(f.runtime,f.pins);const reader=new MacReadAloud(factory,()=>100);
    try {
      await reader.prepare();
      expect((await reader.start("a","hello",100)).audioBase64).toBe("AQACAA==");
      expect((await reader.next("a",1)).done).toBe(true);reader.stop("a");
      expect((await reader.start("b","world",101)).audioBase64).toBe("AQACAA==");
      reader.stop("a");expect((await reader.next("b",1)).done).toBe(true);
      expect(readFileSync(join(f.dir,"starts"),"utf8")).toBe("start\n");
    } finally {reader.close();f.done();}
  });
  it("drains cancelled in-flight audio before a replacement and does not let old stops affect it", async () => {
    const f=fixture("slow");const worker=new ParadeeWorker(f.spec);const abort=new AbortController();
    try {
      await worker.prepare();const a=worker.request("start","a","first",abort.signal);
      await new Promise(resolve=>setTimeout(resolve,5));abort.abort();
      const rejected=expect(a).rejects.toThrow();const stop=worker.request("stop","a");const b=worker.request("start","b","second");
      await rejected;await stop;expect(await b).toMatchObject({done:false,pcm:"AQACAA=="});
      await worker.request("stop","a");expect(await worker.request("next","b")).toMatchObject({done:true});
      expect(readFileSync(join(f.dir,"starts"),"utf8")).toBe("start\n");
    } finally {worker.close();f.done();}
  });
  it.each(["wrong","oversized","crash","hang"])("fails closed and remains bounded for %s", async mode=>{
    const f=fixture(mode);const worker=new ParadeeWorker(f.spec,200);
    try {await expect(worker.prepare()).rejects.toThrow();} finally {worker.close();f.done();}
  });
  it("rejects saturation and releases pending work on shutdown", async()=>{
    const f=fixture("hang");const worker=new ParadeeWorker(f.spec,200);
    const all=Array.from({length:10},()=>worker.request("ping").then(()=>false,()=>true));
    worker.close();expect(await Promise.all(all)).toEqual(Array(10).fill(true));f.done();
  });
  it("does not start after closing during integrity validation",async()=>{
    const f=fixture();const factory=residentParadeeFactory(f.runtime,f.pins);
    const prep=factory.prepare!();factory.close!();
    await expect(prep).rejects.toThrow("closed");expect(()=>readFileSync(join(f.dir,"starts"))).toThrow();f.done();
  });
  it("checks pinned weights again before reusing a resident process",async()=>{
    const f=fixture();const factory=residentParadeeFactory(f.runtime,f.pins);
    try {await factory.prepare!();writeFileSync(f.spec.model,"changed");
      await expect(factory("hello",new AbortController().signal)).rejects.toThrow("model integrity");
    } finally {factory.close!();f.done();}
  });
});
