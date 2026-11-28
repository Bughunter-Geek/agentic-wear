import { afterEach, describe, expect, it, vi } from "vitest";
import { AppServerClient, type SessionView } from "../src/app-server-client.js";

type Internals = {
  threadCache: Map<string, unknown>;
  request: (method: string, params: unknown) => Promise<unknown>;
  handleNotification: (method: string, params: unknown) => Promise<void>;
  sessionView: (thread: unknown) => SessionView;
  scanRunningTurnQuestions: (session: SessionView, turnId: string) => Promise<void>;
  emitRecentTerminals: (session: SessionView, newerThanMs: number) => Promise<void>;
  failAll: (error: Error) => void;
};
const clients: AppServerClient[] = [];
afterEach(async () => { for (const client of clients.splice(0)) await client.close(); vi.restoreAllMocks(); });

const thread = { id: "chat", name: "Chat", preview: "", updatedAt: 1790000000, status: { type: "active" } };
const compaction = (id: string, completedAtMs: number | null | "missing" = null, completed?: boolean) => ({
  turnId: "turn", startedAtMs: 123, ...(completedAtMs !== "missing" ? { completedAtMs } : {}),
  item: { id, type: "contextCompaction", ...(completed === undefined ? {} : { completed }) },
});

function fixture() {
  const output = vi.fn(async (_threadId: string) => {});
  const client = new AppServerClient(new Set(), async () => {}, async () => {}, () => {}, output);
  clients.push(client);
  const internals = client as unknown as Internals;
  internals.threadCache.set("chat", thread);
  let items: unknown[] = [];
  let turns: unknown[] = [{ id: "turn", status: "inProgress", items: [] }];
  let inventory = thread;
  internals.request = vi.fn(async (method: string) => {
    if (method === "thread/items/list") return { data: items, nextCursor: null };
    if (method === "thread/turns/list") return { data: turns.map(value => ({ items: [], ...value as object })), nextCursor: null, backwardsCursor: null };
    if (method === "thread/list") return { data: [inventory], nextCursor: null };
    if (method === "thread/queue/list" || method === "thread/timeline/list") return { data: [], nextCursor: null };
    throw Error(`Unexpected read ${method}`);
  });
  const scan = () => internals.scanRunningTurnQuestions(internals.sessionView(thread), "turn");
  const signal = (method: string, id = "comp", turnId = "turn", threadId = "chat") =>
    internals.handleNotification(method, { threadId, turnId, item: { id, type: "contextCompaction" } });
  return { client, internals, output, scan, signal, inventory: (status: string) => { inventory = { ...thread, status: { type: status } }; }, items: (v: unknown[]) => { items = v; }, turns: (v: unknown[]) => { turns = v; } };
}

describe("173: native compaction authority without a subscribed item notification", () => {
  it("discovers current compaction through the existing running-turn monitor and pushes the phase", async () => {
    const f = fixture();
    f.items([compaction("comp")]);
    await f.scan();
    expect(f.internals.sessionView(thread)).toMatchObject({ status: "active", compacting: true });
    expect(f.output).toHaveBeenCalledWith("chat");
    expect(f.internals.request).toHaveBeenCalledWith("thread/items/list", expect.objectContaining({ threadId: "chat", turnId: "turn", limit: 10 }), 1_500);

    // The absence of an item in a bounded window is not proof it finished.
    f.items([]);
    await f.scan();
    expect(f.internals.sessionView(thread).compacting).toBe(true);
  });

  it("accepts explicit native completed flags and timestamps, and rejects late starts", async () => {
    const f = fixture();
    f.items([compaction("comp", "missing", false)]);
    await f.scan();
    expect(f.internals.sessionView(thread).compacting).toBe(true);
    f.items([compaction("comp", "missing", true)]);
    await f.scan();
    expect(f.internals.sessionView(thread).compacting).not.toBe(true);
    await f.signal("item/started");
    expect(f.internals.sessionView(thread).compacting).not.toBe(true);

    f.items([compaction("next", null)]);
    await f.scan();
    expect(f.internals.sessionView(thread).compacting).toBe(true);
    f.items([compaction("next", 456)]);
    await f.scan();
    expect(f.internals.sessionView(thread).compacting).not.toBe(true);
  });

  it("does not infer compaction from an item without a verified start or from another turn", async () => {
    const f = fixture();
    f.items([{ ...compaction("other"), turnId: "other-turn" },
      { item: { id: "unknown", type: "contextCompaction", completed: false } }]);
    await f.scan();
    expect(f.internals.sessionView(thread).compacting).not.toBe(true);
    expect(f.output).not.toHaveBeenCalled();
  });

  it("an unrelated chat completion cannot invalidate a pending exact-chat native read", async () => {
    const f = fixture();
    const original = f.internals.request;
    let finish!: (value: unknown) => void;
    const pending = new Promise<unknown>(resolve => { finish = resolve; });
    const started = vi.fn(() => pending);
    f.internals.request = (method, params) => method === "thread/items/list" ? started() : original(method, params);
    const scanning = f.scan();
    await vi.waitFor(() => expect(started).toHaveBeenCalledOnce());
    await f.signal("item/completed", "other-comp", "other-turn", "other-chat");
    finish({ data: [compaction("comp")], nextCursor: null });
    await scanning;
    expect(f.internals.sessionView(thread).compacting).toBe(true);
  });

  it("a same-item completion while the monitor read is pending wins and stays terminal", async () => {
    const f = fixture();
    let finish!: (value: unknown) => void;
    const pending = new Promise<unknown>(resolve => { finish = resolve; });
    const started = vi.fn(() => pending);
    const original = f.internals.request;
    f.internals.request = (method, params) => method === "thread/items/list" ? started() : original(method, params);
    const scanning = f.scan();
    await vi.waitFor(() => expect(started).toHaveBeenCalledOnce());
    await f.signal("item/completed");
    finish({ data: [compaction("comp")], nextCursor: null });
    await scanning;
    expect(f.internals.sessionView(thread).compacting).not.toBe(true);
  });

  it("a confirmed turn terminal closes the item and tombstones its later notifications", async () => {
    const f = fixture();
    await f.signal("item/started");
    f.turns([{ id: "turn", status: "completed", completedAt: 1790000000 }]);
    await f.internals.emitRecentTerminals(f.internals.sessionView(thread), 9999999999999);
    expect(f.internals.sessionView(thread).compacting).not.toBe(true);
    await f.signal("item/started");
    expect(f.internals.sessionView(thread).compacting).not.toBe(true);
  });

  it("a transient foreign interrupted/null status cannot erase an observed running turn", async () => {
    const f = fixture();
    const unloaded = { ...thread, status: { type: "notLoaded" } };
    const session = f.internals.sessionView(unloaded);
    await f.internals.emitRecentTerminals(session, 9999999999999);
    expect(f.internals.sessionView(unloaded).status).toBe("active");

    f.turns([{ id: "turn", status: "interrupted", completedAt: null }]);
    f.items([compaction("live-comp")]);
    await f.internals.emitRecentTerminals(session, 9999999999999);
    expect(f.internals.sessionView(unloaded)).toMatchObject({ status: "active", compacting: true });

    f.turns([{ id: "turn", status: "interrupted", completedAt: 1790000000 }]);
    await f.internals.emitRecentTerminals(session, 9999999999999);
    expect(f.internals.sessionView(unloaded).status).toBe("notLoaded");
    expect(f.internals.sessionView(unloaded).compacting).not.toBe(true);
  });
});

const stop = (f: ReturnType<typeof fixture>, id = "turn", status = "completed") =>
  f.internals.handleNotification("turn/completed", { threadId: "chat", turn: { id, status, completedAt: 1790000000 } });
const start = (f: ReturnType<typeof fixture>, id = "turn") =>
  f.internals.handleNotification("turn/started", { threadId: "chat", turn: { id } });
const monitor = (f: ReturnType<typeof fixture>) => f.internals.emitRecentTerminals(f.internals.sessionView(thread), 9999999999999);
const view = (f: ReturnType<typeof fixture>) => f.internals.sessionView(thread);

function delayRead(f: ReturnType<typeof fixture>, method: string) {
  const original = f.internals.request;
  let resolve!: (value: unknown) => void;
  const result = new Promise<unknown>(done => { resolve = done; });
  let used = false;
  const called = vi.fn();
  f.internals.request = async (name, params) => {
    if (name === method && !used) { used = true; called(); return result; }
    return original(name, params);
  };
  return { resolve, called };
}

describe("173: native activity survives contradictory inventory and asynchronous reads", () => {
  it("keeps observed work active across elapsed time, unloaded/idle inventories and empty polls", async () => {
    const f = fixture(); await monitor(f);
    vi.spyOn(Date, "now").mockReturnValue(Date.now() + 3_600_000);
    for (const status of ["notLoaded", "idle", "systemError"]) {
      f.inventory(status);
      expect((await f.client.listSessions())[0]?.status).toBe("active");
      expect(f.client.cachedSessions()?.[0]?.status).toBe("active");
    }
    f.turns([]); await monitor(f);
    expect(view(f).status).toBe("active");
    await stop(f);
    expect(view(f).status).toBe("idle");
  });

  it("a delayed old summary cannot demote a newly started turn or establish empty history", async () => {
    const f = fixture();
    const pending = delayRead(f, "thread/turns/list");
    const snapshot = f.client.chatSnapshot("chat", true);
    await vi.waitFor(() => expect(pending.called).toHaveBeenCalledOnce());
    await start(f, "new-turn");
    pending.resolve({ data: [{ id: "old-turn", status: "completed", completedAt: 1, items: [
      { id: "user", type: "userMessage", content: [{ type: "text", text: "Keep this actual history" }] },
      { id: "answer", type: "agentMessage", text: "Done", phase: "final_answer" },
    ] }], nextCursor: null, backwardsCursor: null });
    expect(await snapshot).toMatchObject({ status: "active", messages: expect.arrayContaining([expect.objectContaining({ text: "Keep this actual history" })]) });
    f.turns([{ id: "old-turn", status: "completed", completedAt: 1 }]);
    expect((await f.client.chatSnapshot("chat", true)).status).toBe("active");
  });

  it("a delayed active poll and later stale poll cannot revive an exact terminal", async () => {
    const f = fixture(); await start(f);
    const pending = delayRead(f, "thread/turns/list");
    const polling = monitor(f);
    await vi.waitFor(() => expect(pending.called).toHaveBeenCalledOnce());
    await stop(f);
    pending.resolve({ data: [{ id: "turn", status: "inProgress" }], nextCursor: null, backwardsCursor: null });
    await polling;
    expect(view(f).status).toBe("idle");
    await monitor(f);
    await start(f); // A late start for the same exact terminal turn is stale too.
    expect(view(f).status).toBe("idle");
    await start(f, "next-turn");
    expect(view(f).status).toBe("active");
  });

  it("a late older terminal cannot demote the current turn or its cached chat", async () => {
    const f = fixture(); await start(f, "old-turn"); await start(f, "new-turn");
    await f.client.chatSnapshot("chat", true);
    await stop(f, "old-turn", "failed");
    expect(view(f).status).toBe("active");
    expect((await f.client.chatSnapshot("chat")).status).toBe("active");
    await stop(f, "new-turn", "failed");
    expect(view(f).status).toBe("error");
  });

  it("fresh matching terminal history corrects activity in both snapshot and inventory", async () => {
    const f = fixture(); await start(f); await f.signal("item/started");
    f.turns([{ id: "turn", status: "completed", completedAt: 1790000000, items: [
      { id: "answer", type: "agentMessage", text: "Done", phase: "final_answer" },
    ] }]);
    expect(await f.client.chatSnapshot("chat", true)).toMatchObject({ status: "idle" });
    expect(view(f)).toMatchObject({ status: "idle" });
    expect(view(f).compacting).not.toBe(true);
    f.items([compaction("unseen-late-item")]);
    await f.scan();
    expect(view(f).compacting).not.toBe(true);
  });

  it("notLoaded is not an idle or compaction-completed signal", async () => {
    const f = fixture(); await f.signal("item/started");
    await f.internals.handleNotification("thread/status/changed", { threadId: "chat", status: { type: "notLoaded" } });
    expect(view(f)).toMatchObject({ status: "active", compacting: true });
  });

  it("an explicit idle signal wins over a stale active inventory without a new read", async () => {
    const f = fixture(); await start(f); await f.client.chatSnapshot("chat", true);
    await f.internals.handleNotification("thread/status/changed", { threadId: "chat", status: { type: "idle" } });
    expect(view(f).status).toBe("idle");
    expect((await f.client.chatSnapshot("chat")).status).toBe("idle");
    expect((await f.client.listSessions())[0]?.status).toBe("idle");
  });
});

describe("173: compaction read races remain scoped and preserve questions", () => {
  it.each(["idle", "new-turn", "disconnect"])("a pending cold compaction read cannot beat %s", async reason => {
    const f = fixture(); const pending = delayRead(f, "thread/items/list");
    const scanning = f.scan();
    await vi.waitFor(() => expect(pending.called).toHaveBeenCalledOnce());
    if (reason === "idle") await f.internals.handleNotification("thread/status/changed", { threadId: "chat", status: { type: "idle" } });
    else if (reason === "new-turn") await start(f, "new-turn");
    else f.internals.failAll(Error("Disconnected"));
    pending.resolve({ data: [compaction("comp")], nextCursor: null }); await scanning;
    expect(view(f).compacting).not.toBe(true);
  });

  it("processes exact item completions behind the newest item and never revives historical starts", async () => {
    const f = fixture(); await f.signal("item/started", "older");
    f.items([compaction("newer", 500), compaction("older", 400), compaction("historical", null)]);
    await f.scan();
    expect(view(f).compacting).not.toBe(true);
    await f.signal("item/started", "older");
    expect(view(f).compacting).not.toBe(true);
  });

  it("ignores an explicitly mismatched thread in an item read", async () => {
    const f = fixture(); f.items([{ ...compaction("other"), threadId: "other-chat" }]);
    await f.scan(); expect(view(f).compacting).not.toBe(true);
  });

  it("a failed compaction push does not prevent delivery of the same read's question", async () => {
    const f = fixture(); const questions = vi.fn(async () => {});
    f.client.setQuestionHandler(questions); f.output.mockRejectedValueOnce(Error("Temporary push failure"));
    f.items([compaction("comp"), { turnId: "turn", completedAtMs: Date.now(), item: {
      id: "question", type: "agentMessage", text: "Choose", phase: "commentary", questions: [{ title: "Choose", options: ["A", "B"] }],
    } }]);
    await f.scan();
    expect(questions).toHaveBeenCalledWith(expect.objectContaining({ threadId: "chat", questionItemId: "question" }));
    expect(view(f)).toMatchObject({ compacting: true, attention: "question" });
  });
});


it("a late old-turn compaction start cannot replace a newer running turn", async () => {
  const f = fixture();
  await f.internals.handleNotification("turn/started", { threadId: "chat", turn: { id: "new-turn" } });
  await f.signal("item/started", "old-compaction", "old-turn");
  expect(f.internals.sessionView(thread)).toMatchObject({ status: "active" });
  expect(f.internals.sessionView(thread).compacting).not.toBe(true);
});
