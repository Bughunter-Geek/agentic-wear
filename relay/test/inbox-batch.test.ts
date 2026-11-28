import { describe, expect, it } from "vitest";
import { boundedInboxBatch, WATCH_INBOX_RESPONSE_BYTES as limit } from "../src/inbox-batch";
const size = (messages: unknown[]) => new TextEncoder().encode(JSON.stringify({messages})).byteLength;
describe("Watch126 inbox boundary", () => {
  it("bounds a backlog and leaves the remainder for acknowledgement-driven fetches", () => {
    const backlog = Array.from({length:50}, (_,id)=>({id,ciphertext:"a".repeat(40000)}));
    expect(size(backlog)).toBeGreaterThan(limit);
    const first = boundedInboxBatch(backlog);
    expect(size(first)).toBeLessThanOrEqual(limit);
    expect(first.length).toBeGreaterThan(0);expect(first.length).toBeLessThan(50);
    expect(first).toEqual(backlog.slice(0,first.length));
    const rest = backlog.slice(first.length);
    const second = boundedInboxBatch(rest);
    expect(second[0]).toEqual(backlog[first.length]);expect(backlog).toHaveLength(50);
  });
  it("counts UTF8 and JSON escaping rather than characters", () => {
    const messages = Array.from({length:10},()=>({text:'😀"'.repeat(20000)}));
    expect(size(boundedInboxBatch(messages))).toBeLessThanOrEqual(limit);
  });
  it("includes the exact wrapper and commas", () => {
    const text="a".repeat(limit-size([""]));
    expect(size(boundedInboxBatch([text]))).toBe(limit);
    expect(boundedInboxBatch([text,"x"])).toEqual([text]);
  });
  it("does not discard an individually oversized legacy envelope", () => {
    const messages=["a".repeat(limit),"next"];
    expect(()=>boundedInboxBatch(messages)).toThrow("Queued message exceeds");
    expect(messages).toHaveLength(2);
  });
  it("retains the existing count cap and empty response",()=>{
    expect(boundedInboxBatch([])).toEqual([]);
    expect(boundedInboxBatch(Array(51).fill(1))).toHaveLength(50);
  });
});
