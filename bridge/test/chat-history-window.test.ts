import {describe,it,expect} from "vitest";
import {boundedHistory,mergeHistoryWindow} from "../src/chat-history-window.js";
describe("bounded full chat history",()=>{
 it("merges earlier overlapping windows and refreshes identities without losing newer history",()=>{
  const items=(ids:string[])=>ids.map(id=>({id,text:id}));
  const merged=mergeHistoryWindow(items(["c","d","e"]),items(["a","b","c"]));
  expect(merged.map(m=>m.id)).toEqual(["a","b","c","d","e"]);
  const fresh=mergeHistoryWindow(merged,[{id:"b",text:"updated"},{id:"c",text:"c"}]);
  expect(fresh.map(m=>m.id)).toEqual(["a","b","c","d","e"]);expect(fresh[1]?.text).toBe("updated");
 });
 it("retains more than twelve messages and caps actual UTF-8 serialized bytes",()=>{
  const messages=Array.from({length:160},(_,i)=>({id:String(i),text:"history"}));
  const count=boundedHistory(messages);expect(count).toHaveLength(120);expect(count[0]?.id).toBe("40");
  const large=messages.map(m=>({...m,text:"🥹".repeat(1000)}));
  const bytes=boundedHistory(large);expect(Buffer.byteLength(JSON.stringify(bytes))).toBeLessThanOrEqual(128000);
  expect(bytes.at(-1)?.id).toBe("159");expect(large).toHaveLength(160);
 });
});
