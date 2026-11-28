import { expect, it, vi } from "vitest";
import { CloudVoiceDiagnostics } from "../src/cloud-voice-diagnostics.js";

it("correlates observed turns without leaking text, raw identifiers, tools or credentials", () => {
  const rows: Record<string, unknown>[] = [];
  const d = new CloudVoiceDiagnostics("call", () => 123, row => rows.push(row));
  d.observe("turn/started", { turn: { id: "private-turn" }, token: "secret-token" });
  d.observe("mcpServer/elicitation/request", { turnId: "private-turn", arguments: "private-tool-args" });
  d.observe("thread/realtime/transcript/done", { role: "user", text: "private greeting", itemId: "private-item" });
  d.observe("thread/realtime/itemAdded", { item: { type: "private-arbitrary-text", id: "private-item", transcript: "private transcript" } });
  d.finish();
  const encoded = JSON.stringify(rows);
  expect(encoded).not.toMatch(/private|secret-token/);
  expect(rows[0]!.turn).toBe(rows[1]!.turn);
  expect(rows[2]!.item).toBe(rows[3]!.item);
  expect(rows[2]).toMatchObject({ event: "transcript.user.done", lengthBucket: "1-16", at: 123 });
  expect(rows[3]).toMatchObject({ itemType: "other" });
});
it("bounds per-call output, ignores deltas, and emits one accurate summary", () => {
  const write = vi.fn(); const d = new CloudVoiceDiagnostics("call", () => 0, write);
  for (let i = 0; i < 500; i++) {
    d.observe("thread/realtime/transcript/delta", { text: "never log" });
    d.observe("thread/realtime/transcript/done", { role: "user", text: "Hi" });
  }
  expect(write).toHaveBeenCalledTimes(96);
  d.finish(); d.finish(); d.observe("turn/completed", { turn: { id: "late" } });
  expect(write).toHaveBeenCalledTimes(97);
  expect(write.mock.calls.at(-1)![0]).toMatchObject({ counts: { "transcript.user.done": 500 }, emitted: 96, suppressed: 404 });
});
it("does not let a failed diagnostic sink change call behavior", () => {
  const d = new CloudVoiceDiagnostics("call", Date.now, () => { throw new Error("disk failure"); });
  expect(() => { d.observe("thread/realtime/error", { message: "secret error payload" }); d.finish(); }).not.toThrow();
});
