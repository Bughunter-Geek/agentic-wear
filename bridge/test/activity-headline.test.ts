import {describe,it,expect} from "vitest";
import {activityHeadline, ActivityHeadlines} from "../src/activity-headline.js";
it("keeps a late completion in its original batch and learns exact history anchors",()=>{
 const s=new ActivityHeadlines();s.select("chat","turn");
 const first={id:"first",type:"commandExecution",command:"python3 private"};
 s.observe("chat","turn",first,10,false,"update-one");
 s.observe("chat","turn",{id:"second",type:"webSearch"},20,false,"update-two");
 s.observe("chat","turn",first,30,true,"update-two");
 expect(s.history("chat",true).map(x=>[x.id,x.afterMessageId])).toEqual([["first","update-one"],["second","update-two"]]);
 s.observeHistory("chat","turn",first,40,true,false,"native-update");
 expect(s.history("chat",true)[0]?.afterMessageId).toBe("native-update");
 expect(s.snapshot("chat","turn")?.icon).toBe("web");
});
describe("bounded public activity headlines",()=>{
 it("exports only the headline, never detailed reasoning or tool payloads",()=>{
  expect(activityHeadline({type:"reasoning",summary:["**Checking the connection**\nSecret reasoning body"],content:["hidden"]})).toEqual({icon:"thinking",title:"Checking the connection"});
  expect(activityHeadline({type:"reasoning",summary:["Detailed body without headline"]})).toEqual({icon:"thinking",title:"Thinking"});
  expect(activityHeadline({type:"commandExecution",command:"secret",aggregatedOutput:"secret"})).toEqual({icon:"terminal",title:"Running a command"});
 });
 it("uses distinct icons for major work and ignores conversation text",()=>{
  expect(activityHeadline({type:"commandExecution",commandActions:[{type:"read"}]} )?.icon).toBe("file");
  expect(activityHeadline({type:"commandExecution",commandActions:[{type:"search"}]} )?.icon).toBe("search");
  expect(activityHeadline({type:"webSearch"})?.icon).toBe("web");
  expect(activityHeadline({type:"mcpToolCall"})?.icon).toBe("tool");
  expect(activityHeadline({type:"agentMessage",text:"Pretend searching"})).toBeUndefined();
 });
 it("rejects stale turns and observations, suppresses duplicate display updates",()=>{
  const store=new ActivityHeadlines();store.select("chat","turn1");
  expect(store.observe("chat","turn1",{type:"webSearch"},10)).toBe(true);
  expect(store.observe("chat","turn1",{type:"webSearch"},11)).toBe(false);
  expect(store.observe("chat","turn1",{type:"fileChange"},9)).toBe(false);
  store.select("chat","turn2");expect(store.snapshot("chat","turn2")).toBeUndefined();
  expect(store.observe("chat","turn1",{type:"fileChange"},20)).toBe(false);
 });
});

describe("specific safe command headlines",()=>{
 it("names the actual executable without displaying arguments or paths",()=>{
  for (const command of ["python3 - <<'PY'\nprint('secret')\nPY", "/usr/bin/python3.12 private.py", "python -c secret"])
   expect(activityHeadline({type:"commandExecution",command})).toEqual({icon:"terminal",title:"Running Python"});
  expect(activityHeadline({type:"commandExecution",command:"node private.js"})?.title).toBe("Running JavaScript");
  expect(activityHeadline({type:"commandExecution",command:"./gradlew test"})?.title).toBe("Running Gradle");
 });
 it("names many more tools by kind, never their arguments, through wrappers and quoted paths",()=>{
  const title=(command:string)=>activityHeadline({type:"commandExecution",command})?.title;
  expect(title("sqlite3 -readonly secret.db 'select token'")).toBe("Querying a database");
  expect(title("curl -s https://secret.example/token")).toBe("Fetching from the web");
  expect(activityHeadline({type:"commandExecution",command:"curl x"})?.icon).toBe("web");
  expect(title("npx vitest run test/secret.test.ts")).toBe("Running tests");
  expect(title("npx tsc --noEmit")).toBe("Running type checks");
  expect(title("npx some-unknown-tool")).toBe("Running npx");
  expect(title("\"/Volumes/Macintosh HD/secret/gradlew\" assembleRelease")).toBe("Running Gradle");
  expect(title("/Users/me/platform-tools/adb install -r secret.apk")).toBe("Running Android tools");
  expect(title("sudo -n launchctl kickstart -k gui/501/secret")).toBe("Checking processes");
  expect(title("env SECRET=1 TOKEN=2 python3 private.py")).toBe("Running Python");
  expect(title("timeout 30 git status")).toBe("Running Git");
  expect(title("rsync -a secret/ dest/")).toBe("Managing files");
  expect(activityHeadline({type:"commandExecution",command:"rsync -a a b"})?.icon).toBe("file");
  expect(activityHeadline({type:"commandExecution",command:"sqlite3 db",status:"completed"})?.title).toBe("Queried a database");
  for (const command of ["sqlite3 x","curl x","npx vitest","sudo -n launchctl x","rsync a b"])
   expect(JSON.stringify(activityHeadline({type:"commandExecution",command}))).not.toMatch(/secret|token|SECRET|TOKEN|gui\/501|Volumes/u);
 });
 it("does not mistake quoted text or hidden shell arguments for the executable",()=>{
  for (const command of ["echo python3", "sh -c 'python3 secret'", "secret-tool --token private", "python3evil secret", "echo hi; python3 test"])
   expect(activityHeadline({type:"commandExecution",command})?.title).toBe("Running a command");
 });
 it("keeps structured reading and search actions ahead of command fallback",()=>{
  expect(activityHeadline({type:"commandExecution",command:"python3 secret",commandActions:[{type:"read"}]})).toEqual({icon:"file",title:"Reading a file"});
 });
});

it("does not label a completed Python command as still running",()=>{
 expect(activityHeadline({type:"commandExecution",command:"python3 secret",status:"completed"})).toEqual({icon:"terminal",title:"Ran Python"});
});

describe("activity history and truthful terminal states",()=>{
 it("retains ordered actions and does not let late completion steal a newer active icon",()=>{
  const s=new ActivityHeadlines();s.select("chat","turn");
  s.observe("chat","turn",{id:"a",type:"commandExecution",command:"python3 secret"},10);
  s.observe("chat","turn",{id:"b",type:"webSearch"},20);
  s.observe("chat","turn",{id:"a",type:"commandExecution",command:"python3 secret",status:"completed"},30);
  expect(s.snapshot("chat","turn")).toEqual({icon:"web",title:"Searching the web"});
  expect(s.history("chat",true).map(x=>[x.id,x.state])).toEqual([["a","completed"],["b","running"]]);
  expect(s.observe("chat","turn",{id:"a",type:"commandExecution",command:"python3 secret",status:"inProgress"},40)).toBe(false);
  expect(s.history("chat",false).every(x=>x.state!=="running")).toBe(true);
 });
 it("labels failure cancellation and structured completion instead of pretending they run",()=>{
  expect(activityHeadline({type:"commandExecution",command:"python3 secret",status:"failed"})).toEqual({icon:"terminal",title:"Ran Python"});
  expect(activityHeadline({type:"commandExecution",command:"python3 secret",exitCode:1})).toEqual({icon:"terminal",title:"Ran Python"});
  expect(activityHeadline({type:"commandExecution",commandActions:[{type:"search"}],status:"completed"})).toEqual({icon:"search",title:"Searched files"});
  expect(activityHeadline({type:"commandExecution",commandActions:[{type:"read"}],status:"completed"})).toEqual({icon:"file",title:"Read a file"});
  expect(activityHeadline({type:"webSearch"},true)).toEqual({icon:"web",title:"Searched the web"});
  expect(activityHeadline({type:"fileChange",status:"failed"})?.title).toBe("Edited files");
  expect(activityHeadline({type:"commandExecution",command:"python3 secret",status:"interrupted"})?.title).toContain("stopped");
 });
 it("keeps fallback icons consistent with executable labels",()=>{
  expect(activityHeadline({type:"commandExecution",command:"rg needle"})?.icon).toBe("search");
  expect(activityHeadline({type:"commandExecution",command:"cat private"})?.icon).toBe("file");
 });
 it("keeps previous turn history without leaking threads or accepting obsolete turn events",()=>{
  const s=new ActivityHeadlines();s.select("chat","one");
  s.observe("chat","one",{id:"a",type:"webSearch"},10,true);
  s.select("chat","two");s.observe("chat","two",{id:"a",type:"fileChange"},20);
  expect(s.history("chat",true).map(x=>x.turnId)).toEqual(["one","two"]);
  expect(s.history("other",true)).toEqual([]);
  expect(s.observe("chat","one",{id:"a",type:"fileChange"},30)).toBe(false);
 });
 it("caps metadata and never serializes command arguments or reasoning bodies",()=>{
  const s=new ActivityHeadlines();s.select("chat","turn");
  for(let i=0;i<60;i++)s.observe("chat","turn",{id:String(i),type:"commandExecution",command:"python3 secret-argument",aggregatedOutput:"secret-output"},i,true);
  expect(s.history("chat",true)).toHaveLength(48);
  expect(JSON.stringify(s.history("chat",true))).not.toContain("secret");
 });
});

it("unknown historical steps stay visible without pretending to run or overriding live evidence",()=>{
 const s=new ActivityHeadlines();s.select("chat","turn");
 const item={id:"old",type:"commandExecution",command:"python3 private"};
 s.observeHistory("chat","turn",item,10,false,false);
 expect(s.history("chat",true)[0]?.state).toBe("stopped");
 expect(s.history("chat",true)[0]?.title).toContain("status unavailable");
 expect(s.observe("chat","turn",item,15)).toBe(true);
 expect(s.history("chat",true)[0]?.state).toBe("running");
 const running={id:"live",type:"webSearch"};s.observe("chat","turn",running,20);
 s.observeHistory("chat","turn",running,30,false,false);
 expect(s.snapshot("chat","turn")?.icon).toBe("web");
 s.clear(); expect(s.history("chat",true)).toEqual([]);
});
