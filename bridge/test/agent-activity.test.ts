import { describe, expect, it } from "vitest";
import {
  AgentActivityStore, parseAgentActivityStatus,
  type AgentActivityScope, type TrustedAgentMetadata,
} from "../src/agent-activity.js";

const scope: AgentActivityScope = { threadId: "parent-private", turnId: "turn-private" };
const child = "child-private";
function item(status = "running", extra: Record<string, unknown> = {}) {
  return {
    type: "collabAgentToolCall", id: "call-original", tool: "sendInput", status: "completed",
    senderThreadId: scope.threadId, receiverThreadIds: [child],
    agentsStates: { [child]: { status, message: "Private child reply", hasMessage: true } },
    prompt: "Private delegated instructions /Users/private/token", model: "private-model", reasoningEffort: "xhigh",
    ...extra,
  };
}
function setup(options = {}) {
  const store = new AgentActivityStore(options);
  store.setScope(scope, 10);
  return store;
}
const labels = (value: TrustedAgentMetadata) => new Map([[child, value]]);

describe("agent activity native projection", () => {
  it("uses the actual child state even when sendInput tool status is completed", () => {
    const store = setup();
    expect(store.observeItem(scope, item(), 20)).toBe(true);
    expect(store.snapshot(scope)).toEqual([
      { id: child, name: "Agent 1", task: "Delegated task", status: "running", updatedAt: 20 },
    ]);
    store.observeItem(scope, item("completed", { id: "call-wait", tool: "wait" }), 30);
    expect(store.snapshot(scope)[0]?.status).toBe("completed");
  });

  it.each([
    ["pendingInit", "waiting"], ["running", "running"], ["completed", "completed"],
    ["errored", "failed"], ["interrupted", "paused"], ["shutdown", "paused"],
    ["notFound", "unknown"], ["futureNativeStatus", "unknown"],
  ])("projects native %s as %s", (native, projected) => {
    const store = setup();
    store.observeItem(scope, item(native), 20);
    expect(store.snapshot(scope)[0]?.status).toBe(projected);
  });

  it("never infers child failure or completion from tool outcome or missing state", () => {
    const store = setup();
    store.observeItem(scope, item("running", { status: "failed" }), 20);
    expect(store.snapshot(scope)[0]?.status).toBe("running");
    store.observeItem(scope, item("running", { id: "missing-state", tool: "closeAgent", agentsStates: {} }), 30);
    expect(store.snapshot(scope)[0]?.status).toBe("unknown");
  });

  it("deduplicates by child ID across tools and preserves stable first-seen ordering", () => {
    const store = setup();
    const raw = item("running", {
      receiverThreadIds: [child, "child-second", child],
      agentsStates: { [child]: { status: "running" }, "child-second": { status: "pendingInit" }, stranger: { status: "running" } },
    });
    store.observeItem(scope, raw, 20);
    store.observeItem(scope, item("interrupted", { id: "call-stop", tool: "interruptAgent" }), 30);
    expect(store.snapshot(scope).map(c => [c.id, c.name, c.status])).toEqual([
      [child, "Agent 1", "paused"], ["child-second", "Agent 2", "waiting"],
    ]);
  });

  it("does not touch raw prompts, replies, reasoning or model fields", () => {
    const raw = item();
    for (const key of ["prompt", "model", "reasoningEffort", "reasoning", "name", "title"]) {
      Object.defineProperty(raw, key, { get() { throw new Error("Private field accessed"); } });
    }
    Object.defineProperty(raw.agentsStates[child]!, "message", { get() { throw new Error("Reply accessed"); } });
    Object.freeze(raw.agentsStates[child]);
    Object.freeze(raw.agentsStates);
    Object.freeze(raw.receiverThreadIds);
    Object.freeze(raw);
    const store = setup();
    expect(() => store.observeItem(scope, raw, 20)).not.toThrow();
    expect(Object.keys(store.snapshot(scope)[0]!)).toEqual(["id", "name", "task", "status", "updatedAt"]);
    const ordinary = item();
    const before = structuredClone(ordinary);
    store.observeItem(scope, ordinary, 21);
    expect(ordinary).toEqual(before);
  });

  it("ignores unrelated parents, empty waits, self-links and malformed items", () => {
    const store = setup();
    const malformed: unknown[] = [null, [], "noise", {},
      item("running", { type: "agentMessage" }), item("running", { id: "" }),
      item("running", { tool: "unknownTool" }), item("running", { status: "unknownOutcome" }),
      item("running", { senderThreadId: "other-parent" }), item("running", { threadId: "other-parent" }),
      item("running", { turnId: "other-turn" }), item("running", { receiverThreadIds: child }),
      item("running", { tool: "wait", receiverThreadIds: [], agentsStates: {} }),
      item("running", { receiverThreadIds: [scope.threadId, null, "", "bad id"] }),
      item("running", { receiverThreadIds: Array(257).fill(child) }),
      item("running", { agentsStates: [] }), item("running", { agentsStates: { [child]: { status: 3 } } }),
      item("running", { agentsStates: { [child]: "running" } }),
    ];
    for (const raw of malformed) expect(store.observeItem(scope, raw, 20)).toBe(false);
    expect(store.snapshot(scope)).toEqual([]);
  });

  it("reads only own child-state properties, including unusual private IDs safely", () => {
    const store = setup();
    const inherited = Object.create({ [child]: { status: "completed" } }) as object;
    store.observeItem(scope, item("running", { agentsStates: inherited }), 20);
    expect(store.snapshot(scope)[0]?.status).toBe("unknown");
    store.observeItem(scope, item("running", {
      id: "other-id", receiverThreadIds: ["__proto__"],
      agentsStates: JSON.parse('{"__proto__":{"status":"running"}}') as unknown,
    }), 21);
    expect(store.snapshot(scope)[1]?.id).toBe("__proto__");
  });
});

describe("agent activity scope and event freshness", () => {
  it("requires an explicitly selected exact scope and a valid observation timestamp", () => {
    const store = new AgentActivityStore();
    expect(store.observeItem(scope, item(), 20)).toBe(false);
    expect(store.setScope(scope, 10)).toBe(true);
    for (const time of [NaN, Infinity, -1, 1.5, Number.MAX_SAFE_INTEGER + 1]) {
      expect(store.observeItem(scope, item(), time)).toBe(false);
    }
    expect(store.observeItem({ ...scope, turnId: "other-turn" }, item(), 20)).toBe(false);
    expect(store.observeItem(scope, item(), 20)).toBe(true);
    expect(store.setScope(scope, 100)).toBe(false);
    expect(store.observeItem(scope, item(), 21)).toBe(true);
  });

  it.each(["completed", "errored"])("keeps %s against older or ambiguous nonterminal observations", ended => {
    const store = setup();
    store.observeItem(scope, item(), 20);
    store.observeItem(scope, item(ended, { id: "terminal", tool: "wait" }), 40);
    expect(store.observeItem(scope, item("running", { id: "late-new-task" }), 30)).toBe(false);
    expect(store.observeChild(scope, child, "running", 39)).toBe(false);
    expect(store.observeItem(scope, item("running", { id: "later-wait", tool: "wait" }), 50)).toBe(false);
    expect(store.observeChild(scope, child, "running", 60)).toBe(false);
    expect(store.snapshot(scope)[0]?.updatedAt).toBe(40);
    expect(store.snapshot(scope)[0]?.status).toBe(ended === "errored" ? "failed" : "completed");
  });

  it.each(["sendInput", "spawnAgent", "followupTask"])("allows a newer distinct accepted %s to resume a finished child", tool => {
    const store = setup();
    store.observeItem(scope, item("completed"), 20, labels({ agentNickname: "Pasteur", safeTaskTitle: "Check status" }));
    expect(store.observeItem(scope, item("running", { id: "new-task", tool, status: "inProgress" }), 30)).toBe(false);
    expect(store.observeItem(scope, item("running", { id: "new-task", tool, status: "completed" }), 31)).toBe(true);
    expect(store.snapshot(scope)).toEqual([
      { id: child, name: "Pasteur", task: "Delegated task", status: "running", updatedAt: 31 },
    ]);
    store.observeChild(scope, child, "completed", 40);
    expect(store.observeItem(scope, item("running", { id: "new-task", tool }), 50)).toBe(false);
    expect(store.observeItem(scope, item(), 51)).toBe(false);
    expect(store.observeItem(scope, item("running", { id: "third-task", tool }), 52)).toBe(true);
  });

  it("does not resume a terminal child from a failed send or merely reopening its runtime", () => {
    const store = setup();
    store.observeItem(scope, item("errored"), 20);
    for (const raw of [item("running", { id: "failed-send", status: "failed" }),
      item("running", { id: "resume", tool: "resumeAgent" }),
      item("running", { id: "message", tool: "sendMessage" })]) {
      expect(store.observeItem(scope, raw, 30)).toBe(false);
    }
    expect(store.observeItem(scope, item("running", { id: "successful-task" }), 40)).toBe(true);
  });

  it("gives terminal status precedence at equal timestamps without reviving on ties", () => {
    const store = setup();
    store.observeItem(scope, item(), 20);
    store.observeChild(scope, child, "completed", 20);
    expect(store.observeItem(scope, item("running", { id: "tied-task" }), 20)).toBe(false);
    expect(store.snapshot(scope)[0]?.status).toBe("completed");
  });

  it("seeds cold exact-scope history with native times older than the scope selection", () => {
    const store = new AgentActivityStore();
    store.setScope(scope, 1_000);
    expect(store.observeItem(scope, item(), 20)).toBe(true);
    expect(store.observeItem(scope, item("completed", { id: "finished-first", tool: "wait" }), 30)).toBe(true);
    expect(store.observeItem(scope, item("running", { id: "later-task" }), 40)).toBe(true);
    expect(store.snapshot(scope)[0]).toMatchObject({ id: child, status: "running", updatedAt: 40 });
    expect(store.observeItem(scope, item("completed", { id: "finished-first", tool: "wait" }), 30)).toBe(false);
  });

  it("advances the selection fence on same-scope confirmation without blocking native item times", () => {
    const store = setup();
    expect(store.setScope(scope, 100)).toBe(false);
    expect(store.setScope({ ...scope, turnId: "stale-selection" }, 90)).toBe(false);
    expect(store.observeItem(scope, item(), 20)).toBe(true);
    expect(store.setScope({ ...scope, turnId: "new-selection" }, 101)).toBe(true);
    expect(store.observeItem(scope, item(), 200)).toBe(false);
  });

  it("shows an explicitly newer shutdown as paused even after task completion", () => {
    const store = setup();
    store.observeItem(scope, item("completed"), 20);
    expect(store.observeChild(scope, child, "shutdown", 19)).toBe(false);
    expect(store.observeChild(scope, child, "shutdown", 21)).toBe(true);
    expect(store.snapshot(scope)[0]?.status).toBe("paused");
  });

  it("fences old-turn events and cannot switch back through a stale scope selection", () => {
    const store = setup();
    store.observeItem(scope, item(), 20);
    const nextScope = { ...scope, turnId: "next-turn" };
    expect(store.setScope(nextScope, 9)).toBe(false);
    expect(store.setScope(nextScope, 30)).toBe(true);
    expect(store.snapshot(scope)).toEqual([]);
    expect(store.observeItem(scope, item(), 50)).toBe(false);
    expect(store.setScope(scope, 20)).toBe(false);
    expect(store.observeItem(nextScope, item(), 29)).toBe(true);
  });

  it("tracks each child's observation time independently", () => {
    const store = setup();
    store.observeItem(scope, item(), 100);
    store.observeItem(scope, item("running", { id: "second", receiverThreadIds: ["second-child"], agentsStates: {} }), 30);
    expect(store.snapshot(scope).map(c => c.updatedAt)).toEqual([100, 30]);
  });
});

describe("agent activity safe metadata and bounds", () => {
  it("uses explicit trusted labels, preserving them across unlabeled observations", () => {
    const store = setup();
    store.observeItem(scope, item(), 20, labels({ agentNickname: "Pasteur", name: "Other name", safeTaskTitle: "Check live status" }));
    store.observeChild(scope, child, { type: "active", activeFlags: ["waitingOnApproval"] }, 30);
    expect(store.snapshot(scope)[0]).toEqual({ id: child, name: "Pasteur", task: "Check live status", status: "waiting", updatedAt: 30 });
    store.observeChild(scope, child, { status: "running" }, 31, { name: "Curie" });
    expect(store.snapshot(scope)[0]?.name).toBe("Curie");
  });

  it.each([
    "/Users/private/secrets", "C:\\private\\token", "https://private.example", "sk-private-credential",
    "Password hunter2", "Bearer private-token", "GPT-6 xhigh", "private\nInstructions", "Hidden\u202etext",
    "a".repeat(130), "01a16e5b-6c1a-7be0-8120-c18e48114f1b", child, scope.threadId, scope.turnId,
  ])("rejects unsafe display metadata: %s", value => {
    const store = setup();
    store.observeItem(scope, item(), 20, labels({ agentNickname: value, name: value, safeTaskTitle: value }));
    expect(store.snapshot(scope)[0]).toMatchObject({ name: "Agent 1", task: "Delegated task" });
  });

  it("allows metadata updates only for a native-linked child, with truthful thread statuses", () => {
    const store = setup();
    expect(store.observeChild(scope, "unrelated-child", "running", 20, { name: "Stranger" })).toBe(false);
    store.observeItem(scope, item(), 20);
    store.observeChild(scope, child, { type: "active", activeFlags: ["waitingOnUserInput"] }, 21);
    expect(store.snapshot(scope)[0]?.status).toBe("waiting");
    store.observeChild(scope, child, { type: "active", activeFlags: [] }, 22);
    expect(store.snapshot(scope)[0]?.status).toBe("running");
    store.observeChild(scope, child, { type: "idle" }, 23);
    expect(store.snapshot(scope)[0]?.status).toBe("unknown");
    expect(parseAgentActivityStatus({ type: "notLoaded" })).toBe("unknown");
    expect(parseAgentActivityStatus({ type: "systemError" })).toBe("failed");
    for (const bad of [null, 4, [], {}, { status: {} }, { type: "active", activeFlags: [4] }]) {
      expect(parseAgentActivityStatus(bad)).toBeUndefined();
    }
  });

  it("caps cards at 32 without replacing existing children and continues updating them", () => {
    const store = setup();
    for (let i = 0; i < 40; i++) {
      store.observeItem(scope, item("running", { id: `call-${i}`, receiverThreadIds: [`child-${i}`], agentsStates: {} }), 20 + i);
    }
    const cards = store.snapshot(scope);
    expect(cards).toHaveLength(32);
    expect(cards[0]?.id).toBe("child-0");
    expect(cards[31]?.id).toBe("child-31");
    expect(store.observeChild(scope, "child-0", "completed", 100)).toBe(true);
    expect(store.observeChild(scope, "child-39", "running", 100)).toBe(false);
  });

  it("bounds parent threads, does not resurrect evicted parents from events, and supports clearing", () => {
    const store = setup({ maxThreads: 2 });
    const second = { threadId: "second-parent", turnId: "second-turn" };
    const third = { threadId: "third-parent", turnId: "third-turn" };
    store.setScope(second, 10);
    store.observeItem(scope, item(), 20);
    store.setScope(third, 30);
    expect(store.observeItem(second, item("running", { senderThreadId: second.threadId }), 40)).toBe(false);
    expect(store.snapshot(scope)).toHaveLength(1);
    store.clear(scope.threadId);
    expect(store.snapshot(scope)).toEqual([]);
    store.clear();
    expect(store.observeItem(third, item("running", { senderThreadId: third.threadId }), 40)).toBe(false);
    expect(() => new AgentActivityStore({ maxThreads: 65 })).toThrow(RangeError);
    expect(() => new AgentActivityStore({ maxCardsPerThread: 33 })).toThrow(RangeError);
  });

  it("keeps work-item replay bookkeeping bounded and fences old evicted task timestamps", () => {
    const store = setup();
    store.observeItem(scope, item("completed"), 20);
    for (let i = 0; i < 300; i++) store.observeItem(scope, item("completed", { id: `task-${i}` }), 30 + i);
    expect(store.observeItem(scope, item(), 21)).toBe(false);
    expect(store.observeItem(scope, item("running", { id: "latest-task" }), 400)).toBe(true);
    expect(store.snapshot(scope)).toHaveLength(1);
  });

  it("returns detached snapshots and holds no reference to caller scope or labels", () => {
    const mutableScope = { ...scope };
    const store = new AgentActivityStore();
    store.setScope(mutableScope, 10);
    const metadata = { agentNickname: "Pasteur", safeTaskTitle: "Check status" };
    store.observeItem(scope, item(), 20, labels(metadata));
    const result = store.snapshot(scope);
    result[0]!.status = "failed";
    result[0]!.name = "Changed";
    result.length = 0;
    mutableScope.turnId = "changed-turn";
    metadata.agentNickname = "Changed";
    expect(store.snapshot(scope)[0]).toMatchObject({ name: "Pasteur", status: "running" });
  });
});
