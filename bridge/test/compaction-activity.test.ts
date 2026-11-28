import { afterEach, describe, expect, it, vi } from "vitest";
import { AppServerClient, type SessionView } from "../src/app-server-client.js";

type Internals = {
  threadCache: Map<string, unknown>;
  request: (method: string, params: unknown) => Promise<unknown>;
  handleNotification: (method: string, params: unknown) => Promise<void>;
  sessionView: (thread: unknown) => SessionView;
  scanRunningTurnQuestions: (session: SessionView, turnId: string) => Promise<void>;
  failAll: (error: Error) => void;
};
const clients: AppServerClient[] = [];
afterEach(async () => { for (const client of clients.splice(0)) await client.close(); vi.restoreAllMocks(); });
const nativeThread = { id: "chat", name: "Chat", preview: "", updatedAt: 1790000000, status: { type: "active" } };
const question = { id: "question", type: "agentMessage", text: "Which option?", phase: "final_answer", questions: [{ title: "Which option?", options: ["A", "B"] }] };
function fixture() {
  const output = vi.fn(async () => {});
  const client = new AppServerClient(new Set(), async () => {}, async () => {}, () => {}, output);
  clients.push(client);
  const internals = client as unknown as Internals;
  internals.threadCache.set("chat", nativeThread);
  let turns: unknown[] = [{ id: "turn", status: "inProgress", items: [] }];
  let progress: unknown[] = [];
  internals.request = vi.fn(async (method: string) => {
    if (method === "thread/list") return { data: [nativeThread], nextCursor: null };
    if (method === "thread/turns/list") return { data: turns, nextCursor: null, backwardsCursor: null };
    if (method === "thread/items/list") return { data: progress, nextCursor: null };
    if (method === "thread/queue/list" || method === "thread/timeline/list") return { data: [], nextCursor: null };
    throw Error(`Unexpected fixture RPC ${method}`);
  });
  const event = (method: string, itemId = "compact", turnId = "turn", threadId = "chat") =>
    internals.handleNotification(method, { threadId, turnId, item: { id: itemId, type: "contextCompaction" } });
  return { client, internals, output, event, turns: (v: unknown[]) => { turns = v; }, progress: (v: unknown[]) => { progress = v; } };
}

describe("truthful native compaction activity", () => {
  it("publishes compaction separately from thinking on native start and exact completion", async () => {
    const f = fixture();
    f.turns([{ id: "turn", status: "inProgress", items: [{ id: "user", type: "userMessage", content: [{ type: "text", text: "Existing conversation" }] }] }]);
    await f.event("item/started");
    const opened = await f.client.chatSnapshot("chat");
    expect(opened).toMatchObject({ status: "active", compacting: true });
    expect(opened.messages[0]?.text).toBe("Existing conversation");
    expect(f.internals.sessionView(nativeThread)).toMatchObject({ compacting: true });
    await f.event("item/completed");
    expect((await f.client.chatSnapshot("chat")).compacting).not.toBe(true);
    expect(f.output).toHaveBeenCalledTimes(2);
  });
  it("another chat, turn or compaction completion cannot end the current item", async () => {
    const f = fixture(); await f.event("item/started");
    await f.event("item/completed", "other");
    await f.event("item/completed", "compact", "other");
    await f.event("item/completed", "compact", "turn", "other");
    expect((await f.client.chatSnapshot("chat")).compacting).toBe(true);
  });
  it("late starts and stale item reads cannot revive a completed compaction", async () => {
    const f = fixture(); await f.event("item/completed"); await f.event("item/started");
    f.progress([{ turnId: "turn", startedAtMs: 1, completedAtMs: null, item: { id: "compact", type: "contextCompaction" } }]);
    expect((await f.client.chatSnapshot("chat", true)).compacting).not.toBe(true);
  });
  it("reopening mid-compaction recovers native nullable item timing with the existing progress read", async () => {
    const f = fixture();
    f.progress([{ turnId: "turn", startedAtMs: 1, completedAtMs: null, item: { id: "compact", type: "contextCompaction" } }]);
    expect((await f.client.chatSnapshot("chat", true)).compacting).toBe(true);
    expect((f.internals.request as ReturnType<typeof vi.fn>).mock.calls.filter(c => c[0] === "thread/items/list")).toHaveLength(1);
  });
  it("completed historical compactions and missing timestamps are not current activity", async () => {
    const f = fixture();
    for (const completedAtMs of [2, undefined]) {
      f.progress([{ turnId: "turn", startedAtMs: 1, completedAtMs, item: { id: "compact", type: "contextCompaction" } }]);
      expect((await f.client.chatSnapshot("chat", true)).compacting).not.toBe(true);
    }
  });
  it("a new turn and lost connection clear the phase without changing normal running status", async () => {
    const f = fixture(); await f.event("item/started");
    await f.internals.handleNotification("turn/started", { threadId: "chat", turn: { id: "new-turn" } });
    expect((await f.client.chatSnapshot("chat")).compacting).not.toBe(true);
    await f.event("item/started", "new-compact", "new-turn");
    f.internals.failAll(Error("Disconnected"));
    expect((await f.client.chatSnapshot("chat")).compacting).not.toBe(true);
  });
  it("an idle observation clears compaction immediately", async () => {
    const f = fixture(); await f.event("item/started");
    await f.internals.handleNotification("thread/status/changed", { threadId: "chat", status: { type: "idle" } });
    expect((await f.client.chatSnapshot("chat")).compacting).not.toBe(true);
  });
});

describe("the notification's live question remains a chat card", () => {
  it("polled question discovery projects its exact card when later bounded history omits it", async () => {
    const f = fixture(); await f.client.chatSnapshot("chat", true);
    f.progress([{ turnId: "turn", completedAtMs: Date.now(), item: question }]);
    await f.internals.scanRunningTurnQuestions(f.internals.sessionView(nativeThread), "turn");
    f.progress([]);
    for (let i = 0; i < 3; i++) {
      const snapshot = await f.client.chatSnapshot("chat", true);
      expect(snapshot.messages.find(m => m.id === "question")).toMatchObject({ questionItemId: "question", answered: false, questions: question.questions });
    }
  });
  it("explicit native clears remove the retained live card", async () => {
    const f = fixture();
    f.progress([{ turnId: "turn", completedAtMs: Date.now(), item: question }]);
    await f.internals.scanRunningTurnQuestions(f.internals.sessionView(nativeThread), "turn");
    await f.client.chatSnapshot("chat", true);
    f.turns([{ id: "turn", status: "inProgress", items: [{ ...question, questions: [] }] }]);
    f.progress([]);
    expect((await f.client.chatSnapshot("chat", true)).messages.find(m => m.id === "question")).not.toHaveProperty("questions");
  });
});

it("a delayed cold read cannot revive compaction after a newer completion", async () => {
  const f = fixture();
  const original = f.internals.request;
  let finish!: (value: unknown) => void;
  const pending = new Promise(resolve => { finish = resolve; });
  const items = vi.fn(() => pending);
  f.internals.request = async (method, params) => method === "thread/items/list" ? items() : original(method, params);
  const snapshot = f.client.chatSnapshot("chat", true);
  await vi.waitFor(() => expect(items).toHaveBeenCalledOnce());
  await f.event("item/completed");
  finish({ data: [{ turnId: "turn", startedAtMs: 1, completedAtMs: null, item: { id: "compact", type: "contextCompaction" } }] });
  expect((await snapshot).compacting).not.toBe(true);
});

it("a chat push failure after a delivered question notification retains the exact pending card", async () => {
  const f = fixture(); f.output.mockRejectedValueOnce(Error("Temporary relay failure"));
  f.progress([{ turnId: "turn", completedAtMs: Date.now(), item: question }]);
  await f.internals.scanRunningTurnQuestions(f.internals.sessionView(nativeThread), "turn");
  f.progress([]);
  expect((await f.client.chatSnapshot("chat", true)).messages.find(m => m.id === "question"))
    .toMatchObject({ questionItemId: "question", answered: false });
});
