import { describe, expect, it } from "vitest";
import { snapshotReplacementKey as key } from "../src/snapshot-replacement.js";
describe("replaceable encrypted state", () => {
  it("bounds repeated snapshots while isolating pairs, chats, read receipts and previews", () => {
    const full = {kind:"chat.snapshot",threadId:"chat-a",generatedAt:1,messages:[{text:"private"}]};
    const slot = key("pair-a",full);
    expect(slot).toMatch(/^[a-f0-9]{64}$/u);
    expect(key("pair-a",{...full,generatedAt:2,messages:[]})).toBe(slot);
    for (const candidate of [key("pair-b",full),key("pair-a",{...full,threadId:"chat-b"}),
      key("pair-a",{...full,partial:true}),key("pair-a",{...full,historyLoading:true}),
      key("pair-a",{...full,requestId:"read"})]) expect(candidate).not.toBe(slot);
    expect(key("pair-a",{...full,requestId:"next"})).toBe(key("pair-a",{...full,requestId:"read"}));
    expect(key("pair-a",{kind:"sessions.snapshot",models:[]})).not.toBe(key("pair-a",{kind:"sessions.snapshot"}));
    const unchanged = key("pair-a", { kind: "chat.unchanged", threadId: "chat-a", requestId: "r1" });
    expect(unchanged).toMatch(/^[a-f0-9]{64}$/u);
    expect(key("pair-a", { kind: "chat.unchanged", threadId: "chat-a", requestId: "r2" })).toBe(unchanged);
    expect(key("pair-a", { kind: "chat.unchanged", threadId: "chat-b", requestId: "r1" })).not.toBe(unchanged);
    expect(unchanged).not.toBe(slot);
    expect(key("pair-a", { kind: "chat.unchanged" })).toBeUndefined();
  });
  it("never replaces commands, delivery or feedback receipts, errors, approvals or calls", () => {
    for (const kind of ["turn.accepted","turn.error","turn.started","terminal.completed","approval.request",
      "question.request","feedback.accepted","live.capability","live.answer","live.closed","transcription.result"])
      expect(key("pair",{kind,threadId:"chat",requestId:"request"})).toBeUndefined();
    expect(key("pair",{kind:"chat.snapshot"})).toBeUndefined();
  });
});
