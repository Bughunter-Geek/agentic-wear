import { afterEach, describe, expect, it, vi } from "vitest";
import { AppServerClient, buildQuestionReplyText, type QuestionEvent } from "../src/app-server-client.js";

type Internals = {
  threadCache: Map<string, unknown>;
  request: (method: string, params: unknown) => Promise<unknown>;
  handleNotification: (method: string, params: unknown) => Promise<void>;
};
const clients: AppServerClient[] = [];
afterEach(async () => { for (const client of clients.splice(0)) await client.close(); vi.restoreAllMocks(); });
const question = { title: "Which option?", options: ["A", "B"] };
const item = (id = "q1", text = "Choose an option", phase = "final_answer", questions: unknown[] = [question]) =>
  ({ id, type: "agentMessage", text, phase, questions });
const nativeThread = (id = "chat-1", type = "active") =>
  ({ id, name: "Question regression", preview: "", updatedAt: 1_790_000_000, status: { type }, parentThreadId: null, agentRole: null });

function fixture() {
  const client = new AppServerClient(new Set(), async () => {}, async () => {});
  clients.push(client);
  const internals = client as unknown as Internals;
  internals.threadCache.set("chat-1", nativeThread());
  const events: QuestionEvent[] = [];
  client.setQuestionHandler(async event => { events.push(event); });
  let turns: unknown[] = [{ id: "turn-1", status: "inProgress", items: [item()] }];
  let progress: unknown[] = [];
  internals.request = vi.fn(async (method: string) => {
    if (method === "thread/turns/list") return { data: turns, nextCursor: null, backwardsCursor: null };
    if (method === "thread/items/list") return { data: progress, nextCursor: null };
    if (method === "thread/queue/list" || method === "thread/timeline/list") return { data: [], nextCursor: null };
    throw new Error(`Unexpected fixture RPC ${method}`);
  });
  const completeItem = (id = "q1", turnId = "turn-1", threadId = "chat-1", text = "Choose an option", phase = "final_answer") =>
    internals.handleNotification("item/completed", { threadId, turnId, completedAtMs: Date.now(), item: item(id, text, phase) });
  const interrupt = (threadId = "chat-1", turnId = "turn-1") => internals.handleNotification("turn/completed", {
    threadId, turn: { id: turnId, status: "interrupted", completedAt: Date.now() / 1000, error: null },
  });
  return { client, internals, events, completeItem, interrupt,
    turns: (value: unknown[]) => { turns = value; }, progress: (value: unknown[]) => { progress = value; } };
}

describe("canceled async question lifecycle", () => {
  it.each(["interrupted", "failed"])("cold history with a %s turn hides its question without deleting message text", async status => {
    const f = fixture();
    f.turns([{ id: "turn-1", status, completedAt: Date.now() / 1000, items: [item()] }]);
    const snapshot = await f.client.chatSnapshot("chat-1", true);
    expect(snapshot.messages.find(message => message.id === "q1")).toMatchObject({ text: "Choose an option" });
    expect(snapshot.messages.find(message => message.id === "q1")).not.toHaveProperty("questions");
  });

  it("interruption immediately clears cached question controls and attention", async () => {
    const f = fixture(); await f.completeItem();
    expect((await f.client.chatSnapshot("chat-1")).messages[0]?.questions).toHaveLength(1);
    await f.interrupt();
    expect((await f.client.chatSnapshot("chat-1")).messages[0]).not.toHaveProperty("questions");
    await expect(f.client.findQuestionTitle("chat-1", "q1", 0)).rejects.toThrow("question was canceled");
  });

  it("resuming and alternating stale polls cannot revive the canceled question", async () => {
    const f = fixture(); await f.completeItem(); await f.interrupt();
    for (let count = 0; count < 4; count++) {
      f.turns([{ id: "turn-1", status: count % 2 ? "interrupted" : "inProgress", items: [item()] }]);
      await f.completeItem();
      expect((await f.client.chatSnapshot("chat-1", true)).messages.find(message => message.id === "q1"))
        .not.toHaveProperty("questions");
    }
    expect(f.events).toHaveLength(1);
  });

  it("a genuinely new question after continuation remains usable", async () => {
    const f = fixture(); await f.completeItem(); await f.interrupt();
    await f.completeItem("q2", "turn-2");
    const snapshot = await f.client.chatSnapshot("chat-1");
    expect(snapshot.messages.find(message => message.id === "q1")).not.toHaveProperty("questions");
    expect(snapshot.messages.find(message => message.id === "q2")).toMatchObject({ questionItemId: "q2", answered: false });
    expect(f.events.map(event => event.questionItemId)).toEqual(["q1", "q2"]);
  });

  it.each([null, []])("an explicit native question clear updates the cached item (%j)", async questions => {
    const f = fixture(); await f.completeItem();
    await f.internals.handleNotification("item/completed", {
      threadId: "chat-1", turnId: "turn-1", completedAtMs: Date.now(), item: { ...item(), questions },
    });
    expect((await f.client.chatSnapshot("chat-1")).messages[0]).not.toHaveProperty("questions");
  });

  it("a completed question still waiting for an answer is not canceled", async () => {
    const f = fixture();
    f.turns([{ id: "turn-1", status: "completed", completedAt: Date.now() / 1000, items: [item()] }]);
    expect((await f.client.chatSnapshot("chat-1", true)).messages[0]).toMatchObject({ questionItemId: "q1", answered: false });
  });

  it("canceling one chat does not close a question in another chat with the same turn id", async () => {
    const f = fixture(); f.internals.threadCache.set("chat-2", nativeThread("chat-2"));
    await f.completeItem(); await f.completeItem("other-q", "turn-1", "chat-2"); await f.interrupt();
    expect((await f.client.chatSnapshot("chat-2")).messages[0]).toMatchObject({ questionItemId: "other-q", answered: false });
  });

  it.each(["summary", "progress"])("keeping longer %s text uses the fresh question metadata", async source => {
    const f = fixture();
    const long = "Choose an option with this longer explanation preserved";
    await f.completeItem("q1", "turn-1", "chat-1", long, "commentary");
    f.turns([{ id: "turn-1", status: "inProgress", items: source === "summary" ? [item("q1", "Choose", "commentary", [])] : [] }]);
    f.progress(source === "progress" ? [{ turnId: "turn-1", item: item("q1", "Choose", "commentary", []) }] : []);
    const message = (await f.client.chatSnapshot("chat-1", true)).messages.find(message => message.id === "q1");
    expect(message?.text).toBe(long);
    expect(message).not.toHaveProperty("questions");
  });

  it("a foreign writer's interrupted-null compatibility state does not cancel a live question", async () => {
    const f = fixture(); f.internals.threadCache.set("chat-1", nativeThread("chat-1", "notLoaded"));
    f.turns([{ id: "turn-1", status: "interrupted", completedAt: null, items: [] }]);
    f.progress([{ turnId: "turn-1", item: item("q1", "Choose", "commentary") }]);
    const snapshot = await f.client.chatSnapshot("chat-1", true);
    expect(snapshot.status).toBe("active");
    expect(snapshot.messages.find(message => message.id === "q1")).toMatchObject({ questionItemId: "q1", answered: false });
  });

  it("a history read begun before cancellation cannot publish live controls afterwards", async () => {
    const f = fixture(); await f.completeItem();
    const original = f.internals.request;
    let resolve!: (value: unknown) => void;
    f.internals.request = (method, params) => method === "thread/turns/list"
      ? new Promise(done => { resolve = done; }) : original(method, params);
    const read = f.client.chatSnapshot("chat-1", true);
    await Promise.resolve(); await f.interrupt();
    resolve({ data: [{ id: "turn-1", status: "inProgress", items: [item()] }], nextCursor: null });
    expect((await read).messages.find(message => message.id === "q1")).not.toHaveProperty("questions");
  });
});


describe("answered async question lifecycle", () => {
  const answer = (questionItemId = "q1") => ({ id: "answer-1", type: "userMessage", content: [{ type: "text", text:
    buildQuestionReplyText({ questionItemId, questionIndex: 0, question: "Which option?", answer: "A" }) }] });

  it("an exact answer before the question in hydrated history closes it and prevents a second answer", async () => {
    const f = fixture();
    f.turns([{ id: "turn-1", status: "inProgress", items: [answer(), item()] }]);
    const snapshot = await f.client.chatSnapshot("chat-1", true);
    expect(snapshot.messages.find(message => message.id === "q1")).toMatchObject({ answered: true });
    await expect(f.client.findQuestionTitle("chat-1", "q1", 0)).rejects.toThrow("already answered");
    await f.completeItem(); expect(f.events).toHaveLength(0);
  });

  it("stale history without the earlier answer cannot reopen the same question", async () => {
    const f = fixture();
    f.turns([{ id: "turn-1", status: "inProgress", items: [item(), answer()] }]);
    expect((await f.client.chatSnapshot("chat-1", true)).messages.find(message => message.id === "q1")?.answered).toBe(true);
    for (let n = 0; n < 3; n++) {
      f.turns([{ id: "turn-1", status: "inProgress", items: [item()] }]);
      await f.completeItem();
      expect((await f.client.chatSnapshot("chat-1", true)).messages.find(message => message.id === "q1")?.answered).toBe(true);
    }
    expect(f.events).toHaveLength(0);
  });

  it("a cold question-title lookup rejects an answer already present in native history", async () => {
    const f = fixture();
    f.progress([{ turnId: "turn-1", item: answer() }, { turnId: "turn-1", item: item() }]);
    await expect(f.client.findQuestionTitle("chat-1", "q1", 0)).rejects.toThrow("already answered");
    await f.completeItem(); expect(f.events).toHaveLength(0);
  });

  it("answer resolution is scoped to the exact chat and does not hide a new question", async () => {
    const f = fixture();
    f.turns([{ id: "turn-1", status: "inProgress", items: [item(), answer()] }]);
    await f.client.chatSnapshot("chat-1", true);
    await f.completeItem("q2", "turn-2");
    expect((await f.client.chatSnapshot("chat-1")).messages.find(message => message.id === "q2")?.answered).toBe(false);
    f.internals.threadCache.set("chat-2", nativeThread("chat-2"));
    await f.completeItem("q1", "turn-1", "chat-2");
    expect((await f.client.chatSnapshot("chat-2")).messages.find(message => message.id === "q1")?.answered).toBe(false);
  });
});
