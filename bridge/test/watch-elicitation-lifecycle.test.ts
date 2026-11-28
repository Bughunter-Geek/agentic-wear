import { afterEach, describe, expect, it, vi } from "vitest";
import { WatchElicitationAdapter } from "../src/watch-elicitation.js";
import { AppServerClient } from "../src/app-server-client.js";

// Source-derived synthetic fixture; provider identity/delivery remain unverified.
const params = { mode: "form", serverName: "fixture-computer-use", threadId: "chat", turnId: "turn",
  message: "Private original prompt", requestedSchema: { type: "object", properties: {} },
  _meta: { codex_approval_kind: "mcp_tool_call", connector_id: "computer-use",
    tool_params: { app: "com.example.notes" }, persist: ["session", "always"] } };
afterEach(() => { vi.useRealTimers(); vi.restoreAllMocks(); });

describe("elicitation invalidation", () => {
  it("expires without receiving a later request and retains a read-only notice until cleared", () => {
    vi.useFakeTimers(); const clear = vi.fn(), adapter = new WatchElicitationAdapter(new Map(), clear);
    const r = adapter.observe(7, 1, params, Date.now())!;
    vi.advanceTimersByTime(119_999); expect(adapter.has(r.token)).toBe(true);
    vi.advanceTimersByTime(1); expect(adapter.has(r.token)).toBe(false);
    expect(clear.mock.calls).toEqual([[r.token,"expired"]]);
    adapter.clear(); expect(clear.mock.calls).toEqual([[r.token,"expired"],[r.token,"resolved"]]);
  });
  it("revokes malformed replacements and evicted notices through the same callback", () => {
    vi.useFakeTimers(); const clear = vi.fn(), adapter = new WatchElicitationAdapter(new Map(), clear);
    const first = adapter.observe(7, 1, params, Date.now())!;
    adapter.observe(7, 1, {}, Date.now()); expect(clear).toHaveBeenCalledWith(first.token,"resolved");
    const oldest = adapter.observe(1000, 1, params, Date.now())!;
    for (let id = 1001; id <= 1100; id++) adapter.observe(id, 1, params, Date.now());
    expect(adapter.has(oldest.token)).toBe(false); expect(clear).toHaveBeenCalledTimes(2);
    adapter.clear(); expect(vi.getTimerCount()).toBe(0);
  });
  it("uses exact typed RPC id, generation and thread for resolution", () => {
    vi.useFakeTimers(); const clear = vi.fn(), adapter = new WatchElicitationAdapter(new Map(), clear);
    const r = adapter.observe("7", 2, params, Date.now())!;
    adapter.resolve(2, 7, "chat"); adapter.resolve(1, "7", "chat"); adapter.resolve(2, "7", "other");
    expect(adapter.has(r.token)).toBe(true);
    expect(adapter.resolve(2, "7", "chat")).toEqual([r.token]);
    expect(clear).toHaveBeenCalledExactlyOnceWith(r.token,"resolved"); expect(vi.getTimerCount()).toBe(0);
  });
  it("clears only the exact completed turn", () => {
    vi.useFakeTimers(); const adapter = new WatchElicitationAdapter();
    const first = adapter.observe(1, 1, params, Date.now())!;
    const next = adapter.observe(2, 1, { ...params, turnId: "next" }, Date.now())!;
    adapter.endTurn("other", "turn"); expect(adapter.has(first.token)).toBe(true);
    adapter.endTurn("chat", "turn"); expect(adapter.has(first.token)).toBe(false);
    expect(adapter.has(next.token)).toBe(true); adapter.clear();
  });
  it("bounds UTF-8 bytes and rejects unserializable payloads without retaining a notice", () => {
    const adapter = new WatchElicitationAdapter();
    expect(adapter.observe(1, 1, { ...params, message: "😀".repeat(10_000) }, Date.now())).toBeNull();
    const cycle: Record<string, unknown> = { ...params }; cycle.cycle = cycle;
    expect(adapter.observe(1, 1, cycle, Date.now())).toBeNull();
  });
  it.each(["accept", "decline", "cancel"] as const)("native-looking metadata does not authorize %s", action => {
    vi.useFakeTimers(); const adapter = new WatchElicitationAdapter();
    const r = adapter.observe(7, 1, params, Date.now())!;
    expect(() => adapter.takeResponse(r.token, { authenticatedOwner: true, generation: 1,
      threadId: "chat", activeTurn: "turn", digest: r.digest }, { action, content: action === "accept" ? {} : null }, Date.now()))
      .toThrow("not verified");
    adapter.clear();
  });
});

type Internals = {
  handleServerRequest(id: string | number, method: string, params: unknown): Promise<void>;
  handleNotification(method: string, params: unknown): Promise<void>;
  failAll(error: Error): void;
  request: ReturnType<typeof vi.fn>; write: ReturnType<typeof vi.fn>;
  pendingPermissionMessages: Map<string, { message: { canControl: boolean; text: string } }>;
};
function client(output = vi.fn().mockResolvedValue(undefined)) {
  const notify = vi.fn().mockResolvedValue(undefined);
  const target = new AppServerClient(new Set(), async () => {}, notify, () => {}, output);
  const internal = target as unknown as Internals;
  internal.request = vi.fn().mockResolvedValue({ thread: { id: "chat", name: "Fixture chat", updatedAt: 1,
    status: { type: "idle" }, turns: [] } });
  internal.write = vi.fn();
  vi.spyOn(console, "info").mockImplementation(() => {});
  return { internal, notify };
}
describe("native-shaped elicitation delivery", () => {
  it("shows accurate scope without native replies, control buttons or private prompt contents", async () => {
    vi.useFakeTimers(); const { internal, notify } = client();
    await internal.handleServerRequest(7, "mcpServer/elicitation/request", params);
    expect(notify).toHaveBeenCalledWith(expect.objectContaining({ threadId: "chat", canControl: false,
      detail: expect.stringContaining("access for this conversation") }));
    expect(JSON.stringify(notify.mock.calls)).not.toContain("Private original prompt");
    expect(internal.write).not.toHaveBeenCalled(); expect(internal.request).not.toHaveBeenCalled();
    internal.failAll(new Error("finished"));
  });
  it.each(["disconnect", "account", "expiry", "turn", "resolved", "replacement"])("clears cached handoffs on %s", async mode => {
    vi.useFakeTimers(); const { internal } = client();
    await internal.handleServerRequest("7", "mcpServer/elicitation/request", params);
    if (mode === "disconnect") internal.failAll(new Error("offline"));
    if (mode === "account") await internal.handleNotification("account/updated", { authMode: null });
    if (mode === "expiry") vi.advanceTimersByTime(120_000);
    if (mode === "turn") await internal.handleNotification("turn/completed", { threadId: "chat", turn: { id: "turn", status: "interrupted", items: [] } });
    if (mode === "resolved") await internal.handleNotification("serverRequest/resolved", { threadId: "chat", requestId: "7" });
    if (mode === "replacement") await internal.handleServerRequest("7", "mcpServer/elicitation/request", {});
    expect(internal.pendingPermissionMessages.size).toBe(mode === "expiry" ? 1 : 0); expect(internal.write).not.toHaveBeenCalled();
  });
  it.each(["disconnect", "resolved", "replacement"])("suppresses late alert after %s during output delivery", async mode => {
    vi.useFakeTimers(); let finish!: () => void;
    const delivery = new Promise<void>(resolve => { finish = resolve; });
    const output = vi.fn().mockResolvedValue(undefined).mockReturnValueOnce(delivery);
    const { internal, notify } = client(output);
    const request = internal.handleServerRequest(7, "mcpServer/elicitation/request", params);
    if (mode === "disconnect") internal.failAll(new Error("offline"));
    if (mode === "resolved") await internal.handleNotification("serverRequest/resolved", { threadId: "chat", requestId: 7 });
    if (mode === "replacement") await internal.handleServerRequest(7, "mcpServer/elicitation/request", {});
    finish(); await request;
    expect(notify).not.toHaveBeenCalled(); expect(internal.pendingPermissionMessages.size).toBe(0);
    expect(internal.write).not.toHaveBeenCalled();
  });
});
