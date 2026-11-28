import { describe, expect, it } from "vitest";
import type { SessionView } from "../src/app-server-client.js";
import { mergeSessionInventory } from "../src/session-inventory.js";

const id = "01a1466f-94e8-76b3-a018-b414be2fd000";
const task = (overrides: Partial<SessionView> = {}): SessionView => ({ id,
  title: "Prepare Agentic Wear reliability", updatedAt: 100, status: "active",
  ownedByWear: false, canAcceptDirectInput: false, watchReady: false, ...overrides });

describe("session inventory and route capabilities", () => {
  it("keeps one route for the same native chat and preserves actionable T3 requests", () => {
    const original = task();
    const alias = task({ id: "t3:wear-codex:" + id, source: "t3" });
    expect(mergeSessionInventory([original], [alias], 1000)).toEqual([original]);
    const pending = { ...alias, attention: "question" as const };
    expect(mergeSessionInventory([original], [pending], 1000)).toEqual([pending]);
    expect(mergeSessionInventory([], [alias], 1000)).toEqual([alias]);
    expect(mergeSessionInventory([original], [{ ...pending, source: "cloud" }], 1000)).toHaveLength(2);
  });
  it("retains the exact native task without any browser tab", () => {
    expect(mergeSessionInventory([task()], [], 1000)).toEqual([task()]);
  });
  it("deduplicates without losing native title, pins, attention or activity to stale metadata", () => {
    const native = task({ pinned: true, attention: "approval" });
    const browser = task({ title: "Old title", updatedAt: 0, pinned: false, status: "notLoaded", source: "cloud" });
    expect(mergeSessionInventory([native], [browser], 1000)).toEqual([
      { ...native, source: "cloud" },
    ]);
  });
  it("keeps activity separate from route availability and respects an explicit unpin", () => {
    const result = mergeSessionInventory([task({ pinned: false, status: "idle" })],
      [task({ source: "cloud", pinned: true, canAcceptDirectInput: true, watchReady: true, updatedAt: 200 })], 1000);
    expect(result).toHaveLength(1);
    expect(result[0]).toMatchObject({ status: "active", pinned: false, canAcceptDirectInput: true, updatedAt: 200 });
  });
  it("uses current cloud activity over a persisted native idle copy without granting local authority", () => {
    const result = mergeSessionInventory([task({ status: "idle" })],
      [task({ source: "cloud", status: "active", updatedAt: 0 })], 1000);
    expect(result[0]).toMatchObject({ status: "active", updatedAt: 100, canAcceptDirectInput: false, watchReady: false });
    expect(result[0]?.localCapabilities).toBeUndefined();
    expect(mergeSessionInventory([task()], [task({ source: "cloud", status: "idle" })], 1000)[0]?.status).toBe("idle");
  });
  it("sorts newest first, ignores future timestamps and preserves unknown browser records", () => {
    const result = mergeSessionInventory([task()], [task({ id: "new", updatedAt: 200 }),
      task({ id: "future", updatedAt: 1001 }), task({ id: "unknown", updatedAt: 0, status: "notLoaded" })], 1000);
    expect(result.map(item => item.id)).toEqual(["new", id, "future", "unknown"]);
    expect(result.at(-1)?.status).toBe("notLoaded");
  });
});
