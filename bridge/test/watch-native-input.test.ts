import { afterEach, describe, expect, it, vi } from "vitest";
import { WatchNativeInputHandoffs } from "../src/watch-native-input.js";
import { AppServerClient } from "../src/app-server-client.js";

const params = { threadId: "chat", turnId: "turn", itemId: "input",
  questions: [{ id: "q", header: "App", question: "Private prompt", isOther: false, isSecret: true,
    options: [{ label: "Accept", description: "Private grant" }] }], isBlocking: true, autoResolutionMs: null };
afterEach(() => { vi.useRealTimers(); vi.restoreAllMocks(); });

describe("native input handoff lifecycle", () => {
  it("stores only routing and shape metadata; native-looking options confer no decision capability", () => {
    const tracker = new WatchNativeInputHandoffs(() => {});
    const r = tracker.observe("7", 1, params)!;
    expect(r).toMatchObject({ rpcId: "7", generation: 1, threadId: "chat", hasSecret: true, questionCount: 1 });
    expect(JSON.stringify(r)).not.toMatch(/Private|Accept|questions|options/);
    expect("takeResponse" in tracker).toBe(false); tracker.clear();
  });
  it("resolves only exact typed request, connection generation and thread", () => {
    const clear = vi.fn(), tracker = new WatchNativeInputHandoffs(clear);
    const r = tracker.observe("7", 1, params)!;
    tracker.resolve(1, 7, "chat"); tracker.resolve(2, "7", "chat"); tracker.resolve(1, "7", "other");
    expect(clear).not.toHaveBeenCalled(); expect(tracker.has(r.token)).toBe(true);
    tracker.resolve(1, "7", "chat"); tracker.resolve(1, "7", "chat"); expect(clear).toHaveBeenCalledExactlyOnceWith(r.token);
  });
  it.each([null, 10_000])("expires at the smaller of host deadline and two minutes (%s)", deadline => {
    vi.useFakeTimers(); const clear = vi.fn(), tracker = new WatchNativeInputHandoffs(clear);
    const r = tracker.observe(7, 1, { ...params, autoResolutionMs: deadline })!;
    const ttl = deadline ?? 120_000; vi.advanceTimersByTime(ttl - 1); expect(tracker.has(r.token)).toBe(true);
    vi.advanceTimersByTime(1); expect(tracker.has(r.token)).toBe(false); expect(clear).toHaveBeenCalledOnce();
  });
  it("invalidates malformed replacement and same-item replacement without confusing numeric ids", () => {
    const tracker = new WatchNativeInputHandoffs(() => {});
    const first = tracker.observe(7, 1, params)!;
    expect(tracker.observe(7, 1, {})).toBeNull(); expect(tracker.has(first.token)).toBe(false);
    const second = tracker.observe(7, 1, params)!;
    const third = tracker.observe("7", 1, params)!;
    expect(tracker.has(second.token)).toBe(false); expect(tracker.has(third.token)).toBe(true); tracker.clear();
  });
  it("clears on disconnect/account invalidation; a late old resolution cannot clear the new generation", () => {
    const tracker = new WatchNativeInputHandoffs(() => {}), old = tracker.observe(7, 1, params)!;
    tracker.clear(); const fresh = tracker.observe(7, 2, params)!; tracker.resolve(1, 7, "chat");
    expect(tracker.has(old.token)).toBe(false); expect(tracker.has(fresh.token)).toBe(true); tracker.clear();
  });
  it("bounds retained requests and clears only the completed turn", () => {
    const clear = vi.fn(), tracker = new WatchNativeInputHandoffs(clear);
    for (let i = 0; i < 101; i++) tracker.observe(i, 1, { ...params, turnId: `turn-${i}`, itemId: `item-${i}` });
    expect(clear).toHaveBeenCalledTimes(1); tracker.endTurn("other", "turn-1"); expect(clear).toHaveBeenCalledTimes(1);
    tracker.endTurn("chat", "turn-1"); expect(clear).toHaveBeenCalledTimes(2); tracker.clear(); expect(clear).toHaveBeenCalledTimes(101);
  });
  it("rejects missing scope, invalid schema and already-expired requests", () => {
    const tracker = new WatchNativeInputHandoffs(() => {});
    for (const patch of [{ turnId: "" }, { questions: [] }, { autoResolutionMs: 0 }, { autoResolutionMs: -1 }, { isBlocking: null }]) {
      expect(tracker.observe(1, 1, { ...params, ...patch })).toBeNull();
    }
  });
});

type Internals = {
  handleServerRequest(id: string | number, method: string, params: unknown): Promise<void>;
  handleNotification(method: string, params: unknown): Promise<void>;
  failAll(error: Error): void;
  request: ReturnType<typeof vi.fn>; write: ReturnType<typeof vi.fn>;
  pendingPermissionMessages: Map<string, { message: { canControl: boolean; text: string } }>;
};
function client() {
  const notify = vi.fn().mockResolvedValue(undefined), output = vi.fn().mockResolvedValue(undefined);
  const target = new AppServerClient(new Set(), async () => {}, notify, () => {}, output);
  const internal = target as unknown as Internals;
  internal.request = vi.fn(); internal.write = vi.fn();
  vi.spyOn(console, "info").mockImplementation(() => {});
  return { internal, notify, output };
}
describe("App Server native input delivery", () => {
  it("surfaces same-chat handoff without reading/resuming threads, replying or leaking prompt contents", async () => {
    const { internal, notify } = client();
    await internal.handleServerRequest(7, "item/tool/requestUserInput", params);
    expect(notify).toHaveBeenCalledWith(expect.objectContaining({ threadId: "chat", canControl: false, title: "Input needed on computer" }));
    expect(JSON.stringify(notify.mock.calls)).not.toMatch(/Private|Accept/);
    expect(internal.pendingPermissionMessages.size).toBe(1);
    expect(internal.request).not.toHaveBeenCalled(); expect(internal.write).not.toHaveBeenCalled();
    await internal.handleNotification("serverRequest/resolved", { threadId: "chat", requestId: 7 });
    expect(internal.pendingPermissionMessages.size).toBe(0);
  });
  it.each(["disconnect", "account", "expiry"])("removes stale notices on %s without making a decision", async mode => {
    vi.useFakeTimers(); const { internal } = client();
    await internal.handleServerRequest(7, "item/tool/requestUserInput", params);
    if (mode === "disconnect") internal.failAll(new Error("offline"));
    if (mode === "account") await internal.handleNotification("account/updated", { authMode: null, planType: null });
    if (mode === "expiry") vi.advanceTimersByTime(120_000);
    expect(internal.pendingPermissionMessages.size).toBe(0); expect(internal.write).not.toHaveBeenCalled();
  });
  it("does not emit a late notification after disconnect during delivery", async () => {
    let finish!: () => void;
    const notify = vi.fn().mockResolvedValue(undefined);
    const delivery = new Promise<void>(resolve => { finish = resolve; });
    const output = vi.fn().mockResolvedValue(undefined).mockReturnValueOnce(delivery);
    const target = new AppServerClient(new Set(), async () => {}, notify, () => {}, output);
    const internal = target as unknown as Internals;
    const request = internal.handleServerRequest(7, "item/tool/requestUserInput", params);
    internal.failAll(new Error("offline")); finish(); await request;
    expect(notify).not.toHaveBeenCalled(); expect(internal.pendingPermissionMessages.size).toBe(0);
  });
});
