import { afterEach, describe, expect, it, vi } from "vitest";
import { AppServerClient, displayAgentText, materializeChat, parsePersistedFollowUpMode, supportsThreadQueue } from "../src/app-server-client.js";

type ClientInternals = {
  request: (method: string, params: unknown) => Promise<unknown>;
  handleNotification: (method: string, params: unknown) => Promise<void>;
  handleServerRequest: (id: string | number, method: string, params: unknown) => Promise<void>;
  write: (message: Record<string, unknown>) => void;
  controlledThreads: Set<string>;
  controlledTurnIds: Map<string, string>;
  watchReadyThreads: Set<string>;
  hotThreads: Map<string, number>;
  openDaemonSocket: () => Promise<void>;
  openStdio: () => void;
  initialize: () => Promise<void>;
  listSessions: () => Promise<unknown[]>;
  recentSessions: (limit: number) => Promise<unknown[]>;
  restartStalePrivateAppServer: (threadId: string) => Promise<boolean>;
  restartPrivateAppServer: () => Promise<void>;
  child: unknown;
  realtimeThreads: Set<string>;
  realtimeReleaseAfterTurn: Set<string>;
  releaseRealtimeLease: (threadId: string) => Promise<void>;
  performPrivateAppServerRestart: () => Promise<void>;
  activeThreadSynchronizations: number;
  lastStaleRestartAt: number;
  emitRecentTerminals: (
    session: {
      id: string;
      title: string;
      updatedAt: number;
      status: "active" | "idle" | "error" | "notLoaded";
      ownedByWear: boolean;
      canAcceptDirectInput: boolean;
      watchReady?: boolean;
    },
    newerThanMs: number,
  ) => Promise<void>;
  rememberRecentTerminals: (session: {
    id: string;
    title: string;
    updatedAt: number;
    status: "active" | "idle" | "error" | "notLoaded";
    ownedByWear: boolean;
    canAcceptDirectInput: boolean;
    watchReady?: boolean;
  }) => Promise<void>;
};

function thread(
  status: "notLoaded" | "idle" | "active" = "idle",
  canAcceptDirectInput = status !== "notLoaded",
) {
  return {
    id: "thread-1",
    preview: "Watch session",
    name: "Watch session",
    updatedAt: 1_787_900_000,
    status: { type: status },
    canAcceptDirectInput,
    parentThreadId: null,
    agentRole: null,
  };
}

function queuedResponse(params: unknown) {
  const clientUserMessageId = (params as { clientUserMessageId?: string }).clientUserMessageId ?? "watch-request";
  return {
    queuedSubmission: {
      id: "queued-1",
      clientUserMessageId,
      input: [],
    },
  };
}

function terminalTurnsResponse() {
  return { data: [{ id: "turn-old", status: "completed", completedAt: 1_787_900_000 }], nextCursor: null, backwardsCursor: null };
}

function startedQueueResponse() {
  return { turn: { id: "turn-watch", status: "inProgress" } };
}

function client(): AppServerClient {
  return new AppServerClient(new Set(), async () => {}, async () => {});
}

describe("AppServerClient session delivery", () => {
  it("returns only owned companion results through explicit speakable input with no second dispatch tool", async()=>{
    const target=client(),internals=target as unknown as ClientInternals;
    const request=vi.fn(async(method:string)=>{
      if(method==="config/read")return {config:{model_provider:"openai",mcp_servers:{existing:{}}}};
      if(method==="thread/start")return {thread:{...thread("idle"),ephemeral:true}};
      return {};
    });internals.request=request;
    await target.createCloudCompanion("/tmp",JSON.stringify({messages:[{role:"user",text:"Selected history"}]}));
    const start=request.mock.calls.find(([method])=>method==="thread/start");
    expect(start).toBeDefined();
    expect(request).toHaveBeenCalledWith("thread/start",expect.not.objectContaining({dynamicTools:expect.anything()}));
    await target.startCloudCompanion("thread-1","v=0 m=audio","sol");
    expect(request).toHaveBeenCalledWith("thread/realtime/start",expect.objectContaining({threadId:"thread-1",model:"gpt-live-1.1-codex",clientManagedHandoffs:true,includeStartupContext:false,initialItems:[{role:"user",text:"Selected history"}]}));
    await target.speakCloudCompanion("thread-1","The selected chat's real answer.");
    expect(request).toHaveBeenCalledWith("thread/realtime/appendSpeech",{threadId:"thread-1",text:"The selected chat's real answer."});
    await expect(target.speakCloudCompanion("foreign","No")).rejects.toThrow("ownership");
    await target.releaseCloudCompanion("thread-1");
    await expect(target.speakCloudCompanion("thread-1","Late answer")).rejects.toThrow("ownership");
  });
  it("initializes the private voice companion without waiting for an unrelated inventory repair", async () => {
    const target = client();
    const internals = target as unknown as ClientInternals;
    internals.openStdio = vi.fn();
    internals.initialize = vi.fn().mockResolvedValue(undefined);
    internals.listSessions = vi.fn().mockImplementation(() => new Promise(() => {}));
    await target.connect("stdio", { inventory: false });
    expect(internals.openStdio).toHaveBeenCalledOnce();
    expect(internals.initialize).toHaveBeenCalledOnce();
    expect(internals.listSessions).not.toHaveBeenCalled();
  });
  it("falls back to a private App Server when Codex Desktop is closed", async () => {
    const target = client();
    const internals = target as unknown as ClientInternals;
    internals.openDaemonSocket = vi.fn().mockRejectedValue(new Error("connect ENOENT app-server-control.sock"));
    internals.openStdio = vi.fn();
    internals.initialize = vi.fn().mockResolvedValue(undefined);
    internals.listSessions = vi.fn().mockResolvedValue([]);
    const warn = vi.spyOn(console, "warn").mockImplementation(() => {});

    await target.connect("daemon");

    expect(internals.openStdio).toHaveBeenCalledTimes(1);
    expect(internals.initialize).toHaveBeenCalledTimes(1);
    expect(internals.listSessions).toHaveBeenCalledTimes(1);
    expect(warn).toHaveBeenCalledWith(expect.stringContaining("private background App Server"));
    warn.mockRestore();
  });

  it("requires the App Server release that provides cross-client queueing", () => {
    expect(supportsThreadQueue("codex_cli_rs/0.149.0")).toBe(false);
    expect(supportsThreadQueue("codex_cli_rs/0.150.0-alpha.12.2")).toBe(true);
    expect(supportsThreadQueue("codex_cli_rs/1.0.0")).toBe(true);
    expect(supportsThreadQueue("unknown")).toBe(false);
  });

  it("reads the active follow-up preference only from the Codex desktop section", () => {
    expect(parsePersistedFollowUpMode([
      "followUpQueueMode = \"steer\"",
      "[desktop]",
      "followUpQueueMode = \"queue\"",
      "[desktop.appearanceDarkChromeTheme]",
      "followUpQueueMode = \"steer\"",
    ].join("\n"))).toBe("queue");
    expect(parsePersistedFollowUpMode("[desktop]\nfollowUpQueueMode = \"interrupt\"\n")).toBe("steer");
    expect(parsePersistedFollowUpMode("[desktop]\nappearanceTheme = \"system\"\n")).toBe("steer");
  });

  it("does not resume a thread again when thread/started already proves it is loaded", async () => {
    const target = client();
    const internals = target as unknown as ClientInternals;
    internals.request = vi.fn(() => Promise.reject(new Error("request must not be called")));

    await internals.handleNotification("thread/started", { thread: thread("idle") });

    expect(internals.request).not.toHaveBeenCalled();
  });

  it.each(["notLoaded", "idle"] as const)("acquires a %s session and starts the exact input directly", async (state) => {
    const target = new AppServerClient(new Set(["thread-1"]), async () => {}, async () => {});
    const internals = target as unknown as ClientInternals;
    const methods: string[] = [];
    internals.request = vi.fn((method: string, params: unknown) => {
      methods.push(method);
      if (method === "thread/read") return Promise.resolve({ thread: thread(state) });
      if (method === "thread/turns/list") return Promise.resolve(terminalTurnsResponse());
      if (method === "thread/queue/add") return Promise.resolve(queuedResponse(params));
      if (method === "thread/resume") return Promise.resolve({ thread: thread("idle") });
      if (method === "thread/settings/update") return Promise.resolve({});
      if (method === "turn/start") return Promise.resolve(startedQueueResponse());
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });

    await expect(target.submitTurn("thread-1", "Please continue.", "/tmp", null, "medium")).resolves.toEqual({
      threadId: "thread-1",
      created: false,
      state: "running",
      selectionApplied: true,
    });

    expect(methods).toEqual([
      "thread/read",
      ...(state === "notLoaded" ? ["thread/turns/list"] : []),
      "thread/resume",
      "thread/settings/update",
      "turn/start",
    ]);
    expect(vi.mocked(internals.request).mock.calls.at(-1)?.[1]).toEqual({
      threadId: "thread-1",
      input: [{ type: "text", text: "Please continue.", text_elements: [] }],
      clientUserMessageId: expect.any(String), model: null, effort: "medium",
    });
    expect(vi.mocked(internals.request).mock.calls.find(([method]) => method === "thread/resume")?.[1])
      .toEqual({
        threadId: "thread-1",
        excludeTurns: true,
        config: { model_reasoning_effort: "medium" },
      });
    expect(internals.controlledTurnIds.get("thread-1")).toBe("turn-watch");
    expect(internals.watchReadyThreads.has("thread-1")).toBe(true);
  });

  it("steers a foreign active turn immediately with the selected configuration", async () => {
    const sendMessageToThread = vi.fn(async (
      _message: unknown,
      beforeDispatch: () => Promise<void>,
    ) => beforeDispatch());
    const beforeExternalDispatch = vi.fn().mockResolvedValue(undefined);
    const target = new AppServerClient(
      new Set(),
      async () => {},
      async () => {},
      () => {},
      async () => {},
      () => ({ model: "gpt-5.6-sol", effort: "max" }),
      { sendMessageToThread, close: vi.fn().mockResolvedValue(undefined) },
      () => "queue",
    );
    const internals = target as unknown as ClientInternals;
    const methods: string[] = [];
    internals.request = vi.fn((method: string, params: unknown) => {
      methods.push(method);
      if (method === "thread/read") return Promise.resolve({ thread: thread("notLoaded") });
      if (method === "thread/turns/list" && (params as { itemsView?: string }).itemsView === "notLoaded") {
        return Promise.resolve({
          data: [{ id: "turn-mobile", status: "inProgress", completedAt: null }],
          nextCursor: null,
          backwardsCursor: null,
        });
      }
      if (method === "thread/turns/list") {
        return Promise.resolve({
          data: [{
            id: "turn-mobile",
            status: "inProgress",
            items: [{
              id: "user-before",
              type: "userMessage",
              content: [{ type: "text", text: "Earlier phone prompt" }],
            }],
          }],
          nextCursor: null,
          backwardsCursor: null,
        });
      }
      if (method === "thread/settings/update") return Promise.resolve({});
      if (method === "turn/steer") return Promise.resolve({ turnId: "turn-mobile" });
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });

    await expect(target.submitTurn(
      "thread-1",
      "After the phone finishes.",
      "/tmp",
      "gpt-5.6-sol",
      "xhigh",
      "watch-active-owner-1",
      beforeExternalDispatch,
      "steer",
    )).resolves.toEqual({
      threadId: "thread-1",
      created: false,
      state: "running",
      selectionApplied: true,
      steered: true,
      followUpMode: "steer",
    });

    expect(methods).toEqual(["thread/read", "thread/turns/list", "thread/settings/update", "turn/steer"]);
    expect(sendMessageToThread).not.toHaveBeenCalled();
    expect(beforeExternalDispatch).not.toHaveBeenCalled();
    expect(methods).not.toContain("thread/resume");
    expect(methods).not.toContain("thread/queue/start");
    expect(methods).not.toContain("thread/queue/delete");
  });

  it("steers the App Server foreign interrupted-without-completion compatibility state", async () => {
    const target = client();
    const internals = target as unknown as ClientInternals;
    const methods: string[] = [];
    internals.request = vi.fn((method: string, params: unknown) => {
      methods.push(method);
      if (method === "thread/read") return Promise.resolve({ thread: thread("notLoaded") });
      if (method === "thread/turns/list") {
        if ((params as { itemsView?: string }).itemsView === "summary") {
          return Promise.resolve({
            data: [{
              id: "turn-mobile",
              status: "interrupted",
              completedAt: null,
              items: [{
                id: "user-mobile",
                type: "userMessage",
                content: [{ type: "text", text: "Keep working" }],
              }],
            }],
            nextCursor: null,
            backwardsCursor: null,
          });
        }
        return Promise.resolve({
          data: [{ id: "turn-mobile", status: "interrupted", completedAt: null }],
          nextCursor: null,
          backwardsCursor: null,
        });
      }
      if (method === "thread/settings/update") return Promise.resolve({});
      if (method === "turn/steer") return Promise.resolve({ turnId: "turn-mobile" });
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });

    await expect(target.submitTurn(
      "thread-1",
      "Change course now.",
      "/tmp",
      "gpt-5.6-sol",
      "high",
      "watch-compat-steer-1",
      undefined,
      "steer",
    )).resolves.toMatchObject({
      state: "running",
      steered: true,
      followUpMode: "steer",
    });

    expect(methods).toEqual([
      "thread/read",
      "thread/turns/list",
      "thread/turns/list",
      "thread/settings/update",
      "turn/steer",
    ]);
    expect(methods).not.toContain("thread/queue/add");
  });

  it("starts a direct turn after an empty interrupted private-server remnant", async () => {
    const target = client();
    const internals = target as unknown as ClientInternals;
    const methods: string[] = [];
    internals.request = vi.fn((method: string, params: unknown) => {
      methods.push(method);
      if (method === "thread/read") return Promise.resolve({ thread: thread("notLoaded") });
      if (method === "thread/turns/list") {
        if ((params as { itemsView?: string }).itemsView === "summary") {
          return Promise.resolve({
            data: [{ id: "turn-aborted", status: "interrupted", completedAt: null, items: [] }],
            nextCursor: null,
            backwardsCursor: null,
          });
        }
        return Promise.resolve({
          data: [{ id: "turn-aborted", status: "interrupted", completedAt: null }],
          nextCursor: null,
          backwardsCursor: null,
        });
      }
      if (method === "thread/resume") return Promise.resolve({ thread: thread("idle") });
      if (method === "thread/settings/update") return Promise.resolve({});
      if (method === "thread/queue/add") return Promise.resolve(queuedResponse(params));
      if (method === "turn/start") return Promise.resolve(startedQueueResponse());
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });

    await expect(target.submitTurn(
      "thread-1",
      "Start after the aborted empty turn.",
      "/tmp",
      null,
      "medium",
      "watch-after-abort-1",
    )).resolves.toMatchObject({ state: "running" });

    expect(methods).toContain("thread/resume");
    expect(methods).toContain("turn/start");
    expect(methods).not.toContain("thread/queue/add");
    expect(methods).not.toContain("turn/steer");
  });

  it("never silently queues an explicit steer when no active turn is exposed", async () => {
    const target = client();
    const internals = target as unknown as ClientInternals;
    const methods: string[] = [];
    internals.request = vi.fn((method: string) => {
      methods.push(method);
      if (method === "thread/read") return Promise.resolve({ thread: thread("notLoaded") });
      if (method === "thread/turns/list") return Promise.resolve(terminalTurnsResponse());
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });

    await expect(target.submitTurn(
      "thread-1",
      "Change course now.",
      "/tmp",
      "gpt-5.6-sol",
      "high",
      "watch-no-active-steer-1",
      undefined,
      "steer",
    )).rejects.toThrow("Codex did not expose an active turn to steer");

    expect(methods).toEqual(["thread/read", "thread/turns/list"]);
    expect(methods).not.toContain("thread/queue/add");
  });

  it("uses the Codex default to queue behind a foreign active turn", async () => {
    const sendMessageToThread = vi.fn();
    const target = new AppServerClient(
      new Set(),
      async () => {},
      async () => {},
      () => {},
      async () => {},
      () => ({ model: "gpt-5.6-luna", effort: "high" }),
      { sendMessageToThread, close: vi.fn().mockResolvedValue(undefined) },
      () => "queue",
    );
    const internals = target as unknown as ClientInternals;
    const methods: string[] = [];
    internals.request = vi.fn((method: string, params: unknown) => {
      methods.push(method);
      if (method === "thread/read") return Promise.resolve({ thread: thread("notLoaded") });
      if (method === "thread/turns/list") {
        return Promise.resolve({
          data: [{ id: "turn-mobile", status: "inProgress", completedAt: null }],
          nextCursor: null,
          backwardsCursor: null,
        });
      }
      if (method === "thread/queue/add") return Promise.resolve(queuedResponse(params));
      if (method === "thread/settings/update") return Promise.resolve({});
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });

    await expect(target.submitTurn(
      "thread-1",
      "Run this after the current turn.",
      "/tmp",
      "gpt-5.6-luna",
      "high",
      "watch-default-queue-1",
    )).resolves.toEqual({
      threadId: "thread-1",
      created: false,
      state: "queued",
      selectionApplied: true,
      followUpMode: "queue",
    });

    expect(methods).toEqual(["thread/read", "thread/turns/list", "thread/settings/update", "thread/queue/add"]);
    expect(sendMessageToThread).not.toHaveBeenCalled();
  });

  it("queues an explicit model change canonically behind the foreign turn", async () => {
    const sendMessageToThread = vi.fn();
    const target = new AppServerClient(
      new Set(),
      async () => {},
      async () => {},
      () => {},
      async () => {},
      () => ({ model: "gpt-5.6-sol", effort: "max" }),
      { sendMessageToThread, close: vi.fn().mockResolvedValue(undefined) },
      () => "steer",
    );
    const internals = target as unknown as ClientInternals;
    const methods: string[] = [];
    internals.request = vi.fn((method: string, params: unknown) => {
      methods.push(method);
      if (method === "thread/read") return Promise.resolve({ thread: thread("active", false) });
      if (method === "thread/settings/update") return Promise.resolve({});
      if (method === "thread/queue/add") return Promise.resolve(queuedResponse(params));
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });

    await expect(target.submitTurn(
      "thread-1",
      "Use Luna next.",
      "/tmp",
      "gpt-5.6-luna",
      "high",
      "watch-explicit-queue-1",
      undefined,
      "queue",
    )).resolves.toEqual({
      threadId: "thread-1",
      created: false,
      state: "queued",
      selectionApplied: true,
      followUpMode: "queue",
    });

    expect(methods).toEqual(["thread/read", "thread/settings/update", "thread/queue/add"]);
    expect(sendMessageToThread).not.toHaveBeenCalled();
  });

  it("merges live voice transcript segments into chat history by timeline position", async () => {
    const target = new AppServerClient(new Set(), async () => {}, async () => {});
    const internals = target as unknown as ClientInternals;
    internals.request = vi.fn((method: string) => {
      if (method === "thread/read") return Promise.resolve({ thread: thread("idle", false) });
      if (method === "thread/queue/list") return Promise.resolve({ data: [], nextCursor: null });
      if (method === "thread/turns/list") return Promise.resolve({
        data: [{ id: "turn-voice", status: "completed", items: [
          { id: "delegated-user", type: "userMessage", content: [{ type: "text", text: "Check the build." }] },
          { id: "delegated-answer", type: "agentMessage", phase: "final_answer", text: "The build passes." },
        ] }, { id: "turn-text", status: "completed", items: [
          { id: "typed-user", type: "userMessage", content: [{ type: "text", text: "Typed earlier." }] },
        ] }],
        nextCursor: null, backwardsCursor: null,
      });
      if (method === "thread/timeline/list") return Promise.resolve({
        activeRealtimeSessionAtPageStart: null, nextCursor: null,
        data: [
          { type: "item", position: 2, turnId: "turn-text", item: { id: "typed-user", type: "userMessage" } },
          { type: "realtime", position: 5, item: { id: "rt-start", realtimeSessionId: "call-1", type: "realtimeSessionStarted" } },
          { type: "realtime", position: 6, item: { id: "rt-user-1", realtimeSessionId: "call-1", type: "transcriptSegment", role: "user", text: " Is the build green? " } },
          { type: "item", position: 8, turnId: "turn-voice", item: { id: "delegated-user", type: "userMessage" } },
          { type: "item", position: 9, turnId: "turn-voice", item: { id: "delegated-answer", type: "agentMessage" } },
          { type: "realtime", position: 10, item: { id: "rt-assistant-1", realtimeSessionId: "call-1", type: "transcriptSegment", role: "assistant", text: "Yes, it passes." } },
          { type: "realtime", position: 11, item: { id: "rt-empty", realtimeSessionId: "call-1", type: "transcriptSegment", role: "user", text: "   " } },
          { type: "realtime", position: 12, item: { id: "rt-closed", realtimeSessionId: "call-1", type: "realtimeSessionClosed", outcome: "ended" } },
        ],
      });
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });

    const snapshot = await target.chatSnapshot("thread-1", true);
    expect(snapshot.messages.map(({ id, role }) => `${role}:${id}`)).toEqual([
      "user:typed-user", "user:rt-user-1", "user:delegated-user", "assistant:delegated-answer", "assistant:rt-assistant-1",
    ]);
    expect(snapshot.messages[1]).toMatchObject({ text: "Is the build green?", turnId: "realtime:call-1", kind: "message" });
    expect(snapshot.messages[4]).toMatchObject({ phase: "final_answer" });
  });

  it("keeps turn history when the voice timeline read is unavailable", async () => {
    const target = new AppServerClient(new Set(), async () => {}, async () => {});
    const internals = target as unknown as ClientInternals;
    internals.request = vi.fn((method: string) => {
      if (method === "thread/read") return Promise.resolve({ thread: thread("idle", false) });
      if (method === "thread/queue/list") return Promise.resolve({ data: [], nextCursor: null });
      if (method === "thread/turns/list") return Promise.resolve({ data: [{ id: "turn-1", status: "completed", items: [
        { id: "user-1", type: "userMessage", content: [{ type: "text", text: "Hello" }] },
      ] }], nextCursor: null, backwardsCursor: null });
      return Promise.reject(new Error("method not found: thread/timeline/list"));
    });
    const snapshot = await target.chatSnapshot("thread-1", true);
    expect(snapshot.messages.map(({ id }) => id)).toEqual(["user-1"]);
  });

  it("shows an accepted Watch prompt immediately and replaces it with canonical history", async () => {
    const onAgentOutput = vi.fn().mockResolvedValue(undefined);
    const target = new AppServerClient(
      new Set(),
      async () => {},
      async () => {},
      () => {},
      onAgentOutput,
      () => ({ model: "gpt-5.6-luna", effort: "high" }),
      null,
      () => "queue",
    );
    const internals = target as unknown as ClientInternals;
    let historyReads = 0;
    internals.request = vi.fn((method: string, params: unknown) => {
      if (method === "thread/read") return Promise.resolve({ thread: thread("active", false) });
      if (method === "thread/turns/list") {
        historyReads += 1;
        if (historyReads === 1) {
          return Promise.resolve({ data: [], nextCursor: null, backwardsCursor: null });
        }
        return Promise.resolve({
          data: [{
            id: "turn-canonical",
            status: "completed",
            items: [{
              id: "canonical-user-1",
              clientId: "watch-visible-1",
              type: "userMessage",
              content: [{ type: "text", text: "Visible on the Watch immediately." }],
            }, {
              id: "canonical-assistant-1",
              type: "agentMessage",
              phase: "final_answer",
              text: "Canonical reply.",
            }],
          }],
          nextCursor: null,
          backwardsCursor: null,
        });
      }
      if (method === "thread/queue/list") return Promise.resolve({ data: [], nextCursor: null });
      if (method === "thread/settings/update") return Promise.resolve({});
      if (method === "thread/queue/add") return Promise.resolve(queuedResponse(params));
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });

    await target.chatSnapshot("thread-1", true);
    await target.submitTurn(
      "thread-1",
      "Visible on the Watch immediately.",
      "/tmp",
      "gpt-5.6-luna",
      "high",
      "watch-visible-1",
      undefined,
      "queue",
    );

    const snapshot = await target.chatSnapshot("thread-1");
    expect(snapshot.messages).toContainEqual(expect.objectContaining({
      id: "watch-visible-1",
      watchRequestId: "watch-visible-1",
      role: "user",
      text: "Visible on the Watch immediately.",
    }));
    expect(historyReads).toBe(1);
    expect(onAgentOutput).toHaveBeenCalledWith("thread-1");

    const canonical = await target.chatSnapshot("thread-1", true);
    expect(canonical.messages.map(({ id }) => id)).toEqual([
      "canonical-user-1",
      "canonical-assistant-1",
    ]);
    expect(canonical.messages.filter(({ role }) => role === "user")).toHaveLength(1);
    // The Watch matches its local echo to the canonical prompt by this exact id;
    // without it the echo is appended below the reply.
    expect(canonical.messages[0]).toMatchObject({ watchRequestId: "watch-visible-1" });
    expect(canonical.messages[1]).not.toHaveProperty("watchRequestId");
    expect(historyReads).toBe(2);
  });

  it("submits a different Watch configuration through the same-chat desktop route", async () => {
    const sendMessageToThread = vi.fn(async (
      _message: unknown,
      beforeDispatch: () => Promise<void>,
    ) => beforeDispatch());
    const beforeExternalDispatch = vi.fn().mockResolvedValue(undefined);
    const target = new AppServerClient(
      new Set(),
      async () => {},
      async () => {},
      () => {},
      async () => {},
      () => ({ model: "gpt-5.6-sol", effort: "max" }),
      { sendMessageToThread, close: vi.fn().mockResolvedValue(undefined) },
    );
    const internals = target as unknown as ClientInternals;
    const methods: string[] = [];
    internals.request = vi.fn((method: string, params: unknown) => {
      methods.push(method);
      if (method === "thread/read") return Promise.resolve({ thread: thread("notLoaded") });
      if (method === "thread/turns/list" && (params as { itemsView?: string }).itemsView === "notLoaded") {
        return Promise.resolve({
          data: [{ id: "turn-mobile", status: "completed", completedAt: 1_787_900_000 }],
          nextCursor: null,
          backwardsCursor: null,
        });
      }
      if (method === "thread/turns/list") {
        return Promise.resolve({
          data: [{
            id: "turn-mobile",
            status: "completed",
            items: [{
              id: "user-before",
              type: "userMessage",
              content: [{ type: "text", text: "Earlier phone prompt" }],
            }],
          }],
          nextCursor: null,
          backwardsCursor: null,
        });
      }
      if (method === "thread/settings/update") return Promise.resolve({});
      if (method === "thread/resume") return Promise.resolve({ thread: thread("idle", true) });
      if (method === "thread/queue/add") return Promise.resolve(queuedResponse(params));
      if (method === "turn/start") return Promise.resolve({ turn: { id: "turn-watch" } });
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });

    await expect(target.submitTurn(
      "thread-1",
      "Use Luna at high reasoning.",
      "/tmp",
      "gpt-5.6-luna",
      "high",
      "watch-model-change-1",
      beforeExternalDispatch,
    )).resolves.toEqual({
      threadId: "thread-1",
      created: false,
      state: "running",
      selectionApplied: true,
    });

    expect(sendMessageToThread).not.toHaveBeenCalled();
    expect(beforeExternalDispatch).not.toHaveBeenCalled();
    expect(methods).toEqual([
      "thread/read",
      "thread/turns/list",
      "thread/resume",
      "thread/settings/update",
      "turn/start",
    ]);
  });

  it("routes a configuration change without waiting for a queue probe", async () => {
    const sendMessageToThread = vi.fn(async (
      _message: unknown,
      beforeDispatch: () => Promise<void>,
    ) => beforeDispatch());
    const target = new AppServerClient(
      new Set(),
      async () => {},
      async () => {},
      () => {},
      async () => {},
      () => ({ model: "gpt-5.6-sol", effort: "max" }),
      { sendMessageToThread, close: vi.fn().mockResolvedValue(undefined) },
    );
    const internals = target as unknown as ClientInternals;
    const methods: string[] = [];
    internals.request = vi.fn((method: string, params: unknown) => {
      methods.push(method);
      if (method === "thread/read") return Promise.resolve({ thread: thread("notLoaded") });
      if (method === "thread/turns/list" && (params as { itemsView?: string }).itemsView === "notLoaded") {
        return Promise.resolve(terminalTurnsResponse());
      }
      if (method === "thread/turns/list") {
        return Promise.resolve({
          data: [{ id: "turn-old", status: "completed", items: [] }],
          nextCursor: null,
          backwardsCursor: null,
        });
      }
      if (method === "thread/settings/update") return Promise.resolve({});
      if (method === "thread/resume") return Promise.resolve({ thread: thread("idle", true) });
      if (method === "thread/queue/add") return Promise.resolve(queuedResponse(params));
      if (method === "turn/start") return Promise.resolve({ turn: { id: "turn-watch" } });
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });

    await expect(target.submitTurn(
      "thread-1",
      "Use Terra after the queued turn.",
      "/tmp",
      "gpt-5.6-terra",
      "high",
      "watch-model-change-queued-1",
    )).resolves.toEqual({
      threadId: "thread-1",
      created: false,
      state: "running",
      selectionApplied: true,
    });

    expect(methods).toEqual([
      "thread/read",
      "thread/turns/list",
      "thread/resume",
      "thread/settings/update",
      "turn/start",
    ]);
    expect(methods).not.toContain("thread/queue/list");
    expect(sendMessageToThread).not.toHaveBeenCalled();
  });

  it("reconciles a same-turn desktop handoff before any retry", async () => {
    const target = client();
    const internals = target as unknown as ClientInternals;
    internals.request = vi.fn((method: string) => {
      expect(method).toBe("thread/turns/list");
      return Promise.resolve({
        data: [{
          id: "turn-mobile",
          status: "inProgress",
          items: [
            {
              id: "user-before",
              type: "userMessage",
              content: [{ type: "text", text: "Earlier phone prompt" }],
            },
            {
              id: "user-watch",
              type: "userMessage",
              content: [{
                type: "text",
                text: [
                  "<codex_delegation>",
                  "  <source_thread_id>thread-1</source_thread_id>",
                  "  <input>Use &lt;Luna&gt; &amp; max.</input>",
                  "</codex_delegation>",
                ].join("\n"),
              }],
            },
          ],
        }],
        nextCursor: null,
        backwardsCursor: null,
      });
    });

    await expect(target.reconcileExternalTurn(
      "thread-1",
      "Use <Luna> & max.",
      { attemptedAt: Date.now(), userMessageIds: ["user-before"] },
    )).resolves.toBe("delivered");
  });

  it("waits through the reconciliation grace period before allowing a retry", async () => {
    const target = client();
    const internals = target as unknown as ClientInternals;
    internals.request = vi.fn().mockResolvedValue({
      data: [{ id: "turn-mobile", status: "inProgress", items: [] }],
      nextCursor: null,
      backwardsCursor: null,
    });
    const now = vi.spyOn(Date, "now").mockReturnValue(1_800_000_000_000);

    await expect(target.reconcileExternalTurn(
      "thread-1",
      "One exact Watch prompt.",
      { attemptedAt: 1_799_999_970_001, userMessageIds: [] },
    )).resolves.toBe("waiting");
    await expect(target.reconcileExternalTurn(
      "thread-1",
      "One exact Watch prompt.",
      { attemptedAt: 1_799_999_939_999, userMessageIds: [] },
    )).resolves.toBe("retry");

    now.mockRestore();
  });

  it("steers a foreign active turn even when its persisted settings already match", async () => {
    const sendMessageToThread = vi.fn(async (
      _message: unknown,
      beforeDispatch: () => Promise<void>,
    ) => beforeDispatch());
    const target = new AppServerClient(
      new Set(),
      async () => {},
      async () => {},
      () => {},
      async () => {},
      () => ({ model: "gpt-5.6-luna", effort: "max" }),
      { sendMessageToThread, close: vi.fn().mockResolvedValue(undefined) },
    );
    const internals = target as unknown as ClientInternals;
    const methods: string[] = [];
    internals.request = vi.fn((method: string, params: unknown) => {
      methods.push(method);
      if (method === "thread/read") return Promise.resolve({ thread: thread("notLoaded") });
      if (method === "thread/turns/list" && (params as { itemsView?: string }).itemsView === "notLoaded") {
        return Promise.resolve({
          data: [{ id: "turn-mobile", status: "inProgress", completedAt: null }],
          nextCursor: null,
          backwardsCursor: null,
        });
      }
      if (method === "thread/turns/list") {
        return Promise.resolve({
          data: [{ id: "turn-mobile", status: "inProgress", items: [] }],
          nextCursor: null,
          backwardsCursor: null,
        });
      }
      if (method === "thread/settings/update") return Promise.resolve({});
      if (method === "turn/steer") return Promise.resolve({ turnId: "turn-mobile" });
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });

    await expect(target.submitTurn(
      "thread-1",
      "Use the already-selected configuration.",
      "/tmp",
      "gpt-5.6-luna",
      "max",
      "watch-matching-owner-1",
    )).resolves.toEqual({
      threadId: "thread-1",
      created: false,
      state: "running",
      selectionApplied: true,
      steered: true,
      followUpMode: "steer",
    });

    expect(methods).toEqual(["thread/read", "thread/turns/list", "thread/settings/update", "turn/steer"]);
    expect(sendMessageToThread).not.toHaveBeenCalled();
  });

  it("applies the watch selection before queueing behind an idle foreign writer", async () => {
    const target = client();
    const internals = target as unknown as ClientInternals;
    const methods: string[] = [];
    internals.request = vi.fn((method: string, params: unknown) => {
      methods.push(method);
      if (method === "thread/read") return Promise.resolve({ thread: thread("notLoaded") });
      if (method === "thread/turns/list") return Promise.resolve(terminalTurnsResponse());
      if (method === "thread/queue/add") return Promise.resolve(queuedResponse(params));
      if (method === "thread/settings/update") return Promise.resolve({});
      if (method === "thread/resume") {
        return Promise.reject(new Error("thread thread-1 already has an active writer"));
      }
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });

    await expect(target.submitTurn(
      "thread-1",
      "Continue when the owning client is ready.",
      "/tmp",
      "gpt-5.6-terra",
      "high",
      "watch-owner-held-1",
    )).resolves.toEqual({
      threadId: "thread-1",
      created: false,
      state: "queued",
      selectionApplied: true,
    });

    expect(methods).toEqual([
      "thread/read",
      "thread/turns/list",
      "thread/resume",
      "thread/settings/update",
      "thread/queue/add",
    ]);
    expect(methods).not.toContain("thread/queue/delete");
    expect(vi.mocked(internals.request).mock.calls.find(([method]) => method === "thread/settings/update")?.[1])
      .toEqual({ threadId: "thread-1", model: "gpt-5.6-terra", effort: "high" });
    expect(internals.controlledThreads.has("thread-1")).toBe(false);
    expect(internals.watchReadyThreads.has("thread-1")).toBe(true);
    expect(vi.mocked(internals.request).mock.calls.find(([method]) => method === "thread/resume")?.[1])
      .toEqual({
        threadId: "thread-1",
        excludeTurns: true,
        model: "gpt-5.6-terra",
        config: { model_reasoning_effort: "high" },
      });

    internals.request = vi.fn((method: string) => {
      if (method === "thread/list") {
        return Promise.resolve({ data: [thread("notLoaded")], nextCursor: null });
      }
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });
    await expect(target.listSessions()).resolves.toEqual([
      expect.objectContaining({ id: "thread-1", watchReady: false }),
    ]);
  });

  it("does not queue with the old model when foreign-writer settings cannot be updated", async () => {
    const target = client();
    const internals = target as unknown as ClientInternals;
    internals.request = vi.fn((method: string) => {
      if (method === "thread/read") return Promise.resolve({ thread: thread("notLoaded") });
      if (method === "thread/turns/list") return Promise.resolve(terminalTurnsResponse());
      if (method === "thread/resume") return Promise.reject(new Error("thread thread-1 already has an active writer"));
      if (method === "thread/settings/update") return Promise.reject(new Error("Model selection rejected"));
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });
    await expect(target.submitTurn("thread-1", "Use Astra", "/tmp", "gpt-6-astra", "low"))
      .rejects.toThrow("Model selection rejected");
    expect(vi.mocked(internals.request).mock.calls.map(([method]) => method)).not.toContain("thread/queue/add");
  });

  it("queues once when a private server cannot update an external owner's already matching selection", async () => {
    const target = new AppServerClient(new Set(), async () => {}, async () => {}, () => {}, async () => {},
      () => ({ model: "gpt-6-astra", effort: "medium" }));
    const internals = target as unknown as ClientInternals;
    internals.request = vi.fn((method: string, params: unknown) => {
      if (method === "thread/read") return Promise.resolve({ thread: thread("notLoaded") });
      if (method === "thread/turns/list") return Promise.resolve(terminalTurnsResponse());
      if (method === "thread/resume") return Promise.reject(new Error("thread thread-1 already has an active writer"));
      if (method === "thread/settings/update") return Promise.reject(new Error("thread not found: thread-1"));
      if (method === "thread/queue/add") return Promise.resolve(queuedResponse(params));
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });
    await expect(target.submitTurn("thread-1", "Once", "/tmp", "gpt-6-astra", "medium", "watch-matching-private"))
      .resolves.toMatchObject({ state: "queued", selectionApplied: true });
    const calls = vi.mocked(internals.request).mock.calls;
    expect(calls.map(([method]) => method)).toEqual([
      "thread/read", "thread/turns/list", "thread/resume", "thread/settings/update", "thread/queue/add",
    ]);
    expect(calls.at(-1)?.[1]).toMatchObject({ clientUserMessageId: "watch-matching-private" });
  });

  it("sends to a chat another Codex process holds when the Watch chose nothing: no settings change and no refusal", async () => {
    // Codex Desktop holds the writer, so settings/update would answer "thread not found". With no model or effort chosen
    // nothing has to be applied, so the prompt is queued and the chat keeps its own settings.
    const target = new AppServerClient(new Set(), async () => {}, async () => {}, () => {}, async () => {}, () => ({ model: "gpt-6.1-terra", effort: "low" }));
    const internals = target as unknown as ClientInternals;
    internals.request = vi.fn((method: string, params: unknown) => {
      if (method === "thread/read") return Promise.resolve({ thread: thread("notLoaded") });
      if (method === "thread/turns/list") return Promise.resolve(terminalTurnsResponse());
      if (method === "thread/resume") return Promise.reject(new Error("thread thread-1 already has an active writer"));
      if (method === "thread/settings/update") return Promise.reject(new Error("thread not found: thread-1"));
      if (method === "thread/queue/add") return Promise.resolve(queuedResponse(params));
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });
    await expect(target.submitTurn("thread-1", "Keep my settings", "/tmp", null, null, "watch-keep-own"))
      .resolves.toMatchObject({ state: "queued", selectionApplied: true });
    const calls = vi.mocked(internals.request).mock.calls;
    expect(calls.map(([method]) => method)).toEqual(["thread/read", "thread/turns/list", "thread/resume", "thread/queue/add"]);
    expect(calls[2]?.[1]).not.toHaveProperty("config");
    expect(calls.at(-1)?.[1]).toMatchObject({ clientUserMessageId: "watch-keep-own" });
  });

  it("starts a resumed chat without an effort or a settings update when the Watch chose nothing", async () => {
    const target = client();
    const internals = target as unknown as ClientInternals;
    internals.request = vi.fn((method: string) => {
      if (method === "thread/read") return Promise.resolve({ thread: thread("idle") });
      if (method === "thread/resume") return Promise.resolve({ thread: thread("idle") });
      if (method === "turn/start") return Promise.resolve(startedQueueResponse());
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });
    await expect(target.submitTurn("thread-1", "Please continue.", "/tmp", null, null)).resolves.toEqual({
      threadId: "thread-1", created: false, state: "running", selectionApplied: true,
    });
    const calls = vi.mocked(internals.request).mock.calls;
    expect(calls.map(([method]) => method)).toEqual(["thread/read", "thread/resume", "turn/start"]);
    expect(calls[1]?.[1]).not.toHaveProperty("config");
    expect(calls[2]?.[1]).not.toHaveProperty("effort");
  });

  it("still refuses an explicit effort that a foreign owner must apply, and names only what was chosen", async () => {
    const target = new AppServerClient(new Set(), async () => {}, async () => {}, () => {}, async () => {}, () => ({ model: "gpt-6.1-terra", effort: "low" }));
    const internals = target as unknown as ClientInternals;
    internals.request = vi.fn((method: string) => {
      if (method === "thread/read") return Promise.resolve({ thread: thread("notLoaded") });
      if (method === "thread/turns/list") return Promise.resolve(terminalTurnsResponse());
      if (method === "thread/resume") return Promise.reject(new Error("thread thread-1 already has an active writer"));
      if (method === "thread/settings/update") return Promise.reject(new Error("thread not found: thread-1"));
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });
    await expect(target.submitTurn("thread-1", "Once", "/tmp", null, "high"))
      .rejects.toThrow("select the current model with high reasoning for this chat");
    // The same effort the chat already has is not a change, so it is not refused.
    internals.request = vi.fn((method: string, params: unknown) => {
      if (method === "thread/read") return Promise.resolve({ thread: thread("notLoaded") });
      if (method === "thread/turns/list") return Promise.resolve(terminalTurnsResponse());
      if (method === "thread/resume") return Promise.reject(new Error("thread thread-1 already has an active writer"));
      if (method === "thread/settings/update") return Promise.reject(new Error("thread not found: thread-1"));
      if (method === "thread/queue/add") return Promise.resolve(queuedResponse(params));
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });
    await expect(target.submitTurn("thread-1", "Twice", "/tmp", null, "low", "watch-same-effort"))
      .resolves.toMatchObject({ state: "queued" });
  });

  it("creates a new chat without a reasoning effort or settings update when none was chosen", async () => {
    const target = client();
    const internals = target as unknown as ClientInternals;
    internals.request = vi.fn((method: string) => {
      if (method === "thread/start") return Promise.resolve({ thread: thread("idle") });
      if (method === "turn/start") return Promise.resolve({ threadId: "thread-1", turn: { id: "turn-watch" } });
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });
    await expect(target.submitTurn(null, "First watch message.", "/tmp", null, null, "watch-new-none"))
      .resolves.toMatchObject({ created: true, state: "running" });
    const calls = vi.mocked(internals.request).mock.calls;
    expect(calls.map(([method]) => method)).toEqual(["thread/start", "turn/start"]);
    expect(calls[0]?.[1]).not.toHaveProperty("config");
    expect(calls[1]?.[1]).not.toHaveProperty("effort");
  });

  describe("saved settings reported for display", () => {
    const withSaved = (settings: { model: string | null; effort: string | null } | null, reads?: { count: number }) => {
      const target = new AppServerClient(new Set(), async () => {}, async () => {}, () => {}, async () => {},
        () => { if (reads) reads.count++; return settings; });
      const internals = target as unknown as ClientInternals;
      internals.request = vi.fn((method: string) => {
        if (method === "thread/read") return Promise.resolve({ thread: thread("idle", false) });
        if (method === "thread/queue/list") return Promise.resolve({ data: [], nextCursor: null });
        if (method === "thread/turns/list") return Promise.resolve({ data: [], nextCursor: null, backwardsCursor: null });
        if (method === "thread/timeline/list") return Promise.resolve({ activeRealtimeSessionAtPageStart: null, nextCursor: null, data: [] });
        return Promise.reject(new Error(`Unexpected method ${method}`));
      });
      return target;
    };

    it("reports what Codex has saved for a local chat, without sending anything", async () => {
      const target = withSaved({ model: "gpt-6.1-terra", effort: "low" });
      const snapshot = await target.chatSnapshot("thread-1", true);
      expect(snapshot.savedSettings).toEqual({ model: "gpt-6.1-terra", effort: "low" });
      const methods = vi.mocked((target as unknown as ClientInternals).request).mock.calls.map(([method]) => method);
      expect(methods).not.toContain("thread/settings/update");
    });

    it("omits it when nothing readable is saved", async () => {
      expect((await withSaved(null).chatSnapshot("thread-1", true)).savedSettings).toBeUndefined();
      expect((await withSaved({ model: null, effort: null }).chatSnapshot("thread-1", true)).savedSettings).toBeUndefined();
    });

    it("forwards only plain identifiers, dropping anything else that is saved", async () => {
      const snapshot = await withSaved({ model: "bad model!!", effort: "high" }).chatSnapshot("thread-1", true);
      expect(snapshot.savedSettings).toEqual({ model: null, effort: "high" });
      expect((await withSaved({ model: "x".repeat(200), effort: "y".repeat(40) }).chatSnapshot("thread-1", true)).savedSettings).toBeUndefined();
    });

    it("reads the saved settings at most once per few seconds for the same chat", async () => {
      const reads = { count: 0 };
      const target = withSaved({ model: "gpt-6.1-terra", effort: "low" }, reads);
      await target.chatSnapshot("thread-1", true);
      await target.chatSnapshot("thread-1", true);
      await target.chatSnapshot("thread-1", true);
      expect(reads.count).toBe(1);
    });
  });

  it.each([
    { model: "gpt-5.6-terra", effort: "medium" },
    { model: "gpt-6-astra", effort: "high" },
    null,
  ])("rejects an unverified foreign selection without an endless synchronization retry: %j", async (settings) => {
    const target = new AppServerClient(new Set(), async () => {}, async () => {}, () => {}, async () => {}, () => settings);
    const internals = target as unknown as ClientInternals;
    internals.request = vi.fn((method: string) => {
      if (method === "thread/read") return Promise.resolve({ thread: thread("notLoaded") });
      if (method === "thread/turns/list") return Promise.resolve(terminalTurnsResponse());
      if (method === "thread/resume") return Promise.reject(new Error("thread thread-1 already has an active writer"));
      if (method === "thread/settings/update") return Promise.reject(new Error("thread not found: thread-1"));
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });
    await expect(target.submitTurn("thread-1", "Once", "/tmp", "gpt-6-astra", "medium"))
      .rejects.toThrow("owner must apply the Watch selection");
    expect(vi.mocked(internals.request).mock.calls.map(([method]) => method))
      .toEqual(["thread/read", "thread/turns/list", "thread/resume", "thread/settings/update"]);
  });

  it.each(["default", "steer"] as const)("handles foreign actor absence for active %s without synchronization retries", async (action) => {
    const target = new AppServerClient(new Set(), async () => {}, async () => {}, () => {}, async () => {},
      () => ({ model: "gpt-6-astra", effort: "medium" }), null, () => "steer");
    const internals = target as unknown as ClientInternals;
    internals.request = vi.fn((method: string, params: unknown) => {
      if (method === "thread/read") return Promise.resolve({ thread: thread("notLoaded") });
      if (method === "thread/turns/list") return Promise.resolve({ data: [{ id: "active-turn", status: "inProgress" }], nextCursor: null, backwardsCursor: null });
      if (method === "thread/settings/update" || method === "turn/steer") return Promise.reject(new Error("thread not found: thread-1"));
      if (method === "thread/queue/add") return Promise.resolve(queuedResponse(params));
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });
    const submitted = target.submitTurn("thread-1", "Once", "/tmp", "gpt-6-astra", "medium", "same-active-id", undefined, action);
    if (action === "default") {
      await expect(submitted).resolves.toMatchObject({ state: "queued", followUpMode: "queue", selectionApplied: true });
    } else {
      await expect(submitted).rejects.toThrow("Use Queue");
    }
    expect(vi.mocked(internals.request).mock.calls.map(([method]) => method)).toEqual([
      "thread/read", "thread/turns/list", "thread/settings/update", "turn/steer",
      ...(action === "default" ? ["thread/queue/add"] : []),
    ]);
  });

  it.each(["turn/start timed out", "queued submission not found", "Codex account changed"])(
    "never reports an unconfirmed resumed start as running or retries it: %s", async (error) => {
      const target = client();
      const internals = target as unknown as ClientInternals;
      internals.request = vi.fn((method: string) => {
        if (method === "thread/read") return Promise.resolve({ thread: thread("notLoaded") });
        if (method === "thread/turns/list") return Promise.resolve(terminalTurnsResponse());
        if (method === "thread/resume") return Promise.resolve({ thread: thread("idle") });
        if (method === "thread/settings/update") return Promise.resolve({});
        if (method === "turn/start") return Promise.reject(new Error(error));
        return Promise.reject(new Error(`Unexpected method ${method}`));
      });
      await expect(target.submitTurn("thread-1", "Once", "/tmp", null, "medium", "watch-race-1"))
        .rejects.toThrow("may already have been sent");
      expect(vi.mocked(internals.request).mock.calls.map(([method]) => method)).toEqual([
        "thread/read", "thread/turns/list", "thread/resume", "thread/settings/update", "turn/start",
      ]);
      expect(internals.controlledTurnIds.has("thread-1")).toBe(false);
      expect(internals.watchReadyThreads.has("thread-1")).toBe(false);
    },
  );

  it.each([
    { threadId: "different-thread", turn: { id: "unexpected" } },
    { turn: { id: "empty-turn", status: "interrupted", items: [] } },
  ])("rejects a wrong-thread or interrupted start response without acquiring approval authority", async (response) => {
    const target = client();
    const internals = target as unknown as ClientInternals & { approvalTurnOwners: Map<string, string> };
    internals.request = vi.fn((method: string) => {
      if (method === "thread/read") return Promise.resolve({ thread: thread("notLoaded") });
      if (method === "thread/turns/list") return Promise.resolve(terminalTurnsResponse());
      if (method === "thread/resume") return Promise.resolve({ thread: thread("idle") });
      if (method === "thread/settings/update") return Promise.resolve({});
      if (method === "turn/start") return Promise.resolve(response);
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });
    await expect(target.submitTurn("thread-1", "Once", "/tmp")).rejects.toThrow("may already have been sent");
    expect(internals.approvalTurnOwners.size).toBe(0);
    expect(internals.controlledTurnIds.size).toBe(0);
    expect(vi.mocked(internals.request).mock.calls.filter(([method]) => method === "turn/start")).toHaveLength(1);
  });

  it("retries pre-dispatch synchronization then starts the existing session exactly once", async () => {
    const target = client();
    const internals = target as unknown as ClientInternals;
    const methods: string[] = [];
    let readAttempts = 0;
    let startedParams: Record<string, unknown> | null = null;
    internals.request = vi.fn((method: string, params: unknown) => {
      methods.push(method);
      if (method === "thread/read") {
        readAttempts += 1;
        if (readAttempts === 1) return Promise.reject(new Error("No rollout found for thread thread-1"));
        return Promise.resolve({ thread: thread("notLoaded") });
      }
      if (method === "thread/list") return Promise.resolve({ data: [thread("notLoaded")], nextCursor: null });
      if (method === "thread/turns/list") return Promise.resolve(terminalTurnsResponse());
      if (method === "thread/queue/list") return Promise.resolve({ data: [], nextCursor: null });
      if (method === "turn/start") {
        startedParams = params as Record<string, unknown>;
        return Promise.resolve(startedQueueResponse());
      }
      if (method === "thread/resume") return Promise.resolve({ thread: thread("idle") });
      if (method === "thread/settings/update") return Promise.resolve({});
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });

    await expect(target.submitTurn(
      "thread-1",
      "Continue safely.",
      "/tmp",
      "gpt-5.6-luna",
      "low",
      "watch-request-1",
    )).resolves.toMatchObject({ threadId: "thread-1", created: false, state: "running" });

    expect(readAttempts).toBe(2);
    expect(methods.filter((method) => method === "turn/start")).toHaveLength(1);
    expect(startedParams).toMatchObject({
      threadId: "thread-1",
      clientUserMessageId: "watch-request-1",
    });
  });

  it("restarts a stale private App Server when session synchronization exhausts its retries", async () => {
    vi.useFakeTimers();
    const target = client();
    const internals = target as unknown as ClientInternals;
    let readAttempts = 0;
    internals.restartStalePrivateAppServer = vi.fn().mockResolvedValue(true);
    internals.request = vi.fn((method: string) => {
      if (method === "thread/read") {
        readAttempts += 1;
        if (readAttempts <= 7) return Promise.reject(new Error("No rollout found for thread thread-1"));
        return Promise.resolve({ thread: thread("notLoaded") });
      }
      if (method === "thread/list") return Promise.resolve({ data: [thread("notLoaded")], nextCursor: null });
      if (method === "thread/turns/list") return Promise.resolve(terminalTurnsResponse());
      if (method === "thread/queue/list") return Promise.resolve({ data: [], nextCursor: null });
      if (method === "thread/resume") return Promise.resolve({ thread: thread("idle") });
      if (method === "thread/settings/update") return Promise.resolve({});
      if (method === "turn/start") return Promise.resolve(startedQueueResponse());
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });

    const submission = target.submitTurn(
      "thread-1",
      "Recover this session safely.",
      "/tmp",
      null,
      "medium",
      "watch-stale-server-1",
    );
    await vi.runAllTimersAsync();
    await expect(submission).resolves.toMatchObject({ threadId: "thread-1", state: "running" });

    expect(readAttempts).toBe(8);
    expect(internals.restartStalePrivateAppServer).toHaveBeenCalledOnce();
    expect(internals.restartStalePrivateAppServer).toHaveBeenCalledWith("thread-1");
    expect(vi.mocked(internals.request).mock.calls.filter(([method]) => method === "turn/start"))
      .toHaveLength(1);
    vi.useRealTimers();
  });

  it("does not restart the shared private App Server through another active synchronization or controlled turn", async () => {
    const target = client();
    const internals = target as unknown as ClientInternals;
    internals.child = {};
    internals.restartPrivateAppServer = vi.fn().mockResolvedValue(undefined);
    internals.activeThreadSynchronizations = 2;

    await expect(internals.restartStalePrivateAppServer("thread-1")).resolves.toBe(false);

    internals.activeThreadSynchronizations = 1;
    internals.controlledThreads.add("thread-running");
    await expect(internals.restartStalePrivateAppServer("thread-1")).resolves.toBe(false);

    internals.controlledThreads.clear();
    await expect(internals.restartStalePrivateAppServer("thread-1")).resolves.toBe(true);
    await expect(internals.restartStalePrivateAppServer("thread-1")).resolves.toBe(false);
    expect(internals.restartPrivateAppServer).toHaveBeenCalledTimes(1);
  });

  it("reuses the watch idempotency key when queue serialization is cancelled", async () => {
    const target = client();
    const internals = target as unknown as ClientInternals;
    const queueIds: unknown[] = [];
    internals.request = vi.fn((method: string, params: unknown) => {
      if (method === "thread/read") return Promise.resolve({ thread: thread("notLoaded") });
      if (method === "thread/list") return Promise.resolve({ data: [thread("notLoaded")], nextCursor: null });
      if (method === "thread/turns/list") return Promise.resolve(terminalTurnsResponse());
      if (method === "thread/queue/list") return Promise.resolve({ data: [], nextCursor: null });
      if (method === "thread/queue/add") {
        queueIds.push((params as Record<string, unknown>).clientUserMessageId);
        if (queueIds.length === 1) return Promise.reject(new Error("bs1 was cancelled"));
        return Promise.resolve(queuedResponse(params));
      }
      if (method === "thread/resume") return Promise.reject(new Error("active writer in another client"));
      if (method === "thread/settings/update") return Promise.resolve({});
      if (method === "turn/start") return Promise.resolve(startedQueueResponse());
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });

    await expect(target.submitTurn(
      "thread-1",
      "Continue once.",
      "/tmp",
      null,
      "medium",
      "watch-request-2",
    )).resolves.toMatchObject({ threadId: "thread-1", created: false, state: "queued" });

    expect(queueIds).toEqual(["watch-request-2", "watch-request-2"]);
  });

  it("applies the selected model and reasoning effort before queueing", async () => {
    const target = new AppServerClient(new Set(["thread-1"]), async () => {}, async () => {});
    const internals = target as unknown as ClientInternals;
    const requests: Array<{ method: string; params: Record<string, unknown> }> = [];
    internals.request = vi.fn((method: string, params: unknown) => {
      requests.push({ method, params: params as Record<string, unknown> });
      if (method === "thread/read") return Promise.resolve({ thread: thread("idle") });
      if (method === "thread/resume") return Promise.reject(new Error("active writer in another client"));
      if (method === "thread/settings/update") return Promise.resolve({});
      if (method === "thread/queue/add") return Promise.resolve(queuedResponse(params));
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });

    await expect(target.submitTurn("thread-1", "Use the selected settings.", "/tmp", "gpt-5.6-terra", "xhigh"))
      .resolves.toMatchObject({ threadId: "thread-1", created: false, state: "queued" });

    expect(requests[2]).toMatchObject({
      method: "thread/settings/update",
      params: {
        threadId: "thread-1",
        model: "gpt-5.6-terra",
        effort: "xhigh",
      },
    });
    expect(requests.at(-1)?.method).toBe("thread/queue/add");
  });

  it("forwards the watch request ID as the App Server user-message idempotency key", async () => {
    const target = client();
    const internals = target as unknown as ClientInternals;
    const requests: Array<{ method: string; params: Record<string, unknown> }> = [];
    internals.request = vi.fn((method: string, params: unknown) => {
      requests.push({ method, params: params as Record<string, unknown> });
      if (method === "thread/read") return Promise.resolve({ thread: thread("idle") });
      if (method === "thread/resume") return Promise.reject(new Error("active writer in another client"));
      if (method === "thread/settings/update") return Promise.resolve({});
      if (method === "thread/queue/add") return Promise.resolve(queuedResponse(params));
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });

    await target.submitTurn(
      "thread-1",
      "Send this once.",
      "/tmp",
      null,
      "medium",
      "watch-request-1",
    );

    expect(requests.find(({ method }) => method === "thread/queue/add")?.params)
      .toMatchObject({ clientUserMessageId: "watch-request-1" });
  });

  it("normalizes the model catalog into watch-safe picker entries", async () => {
    const target = client();
    const internals = target as unknown as ClientInternals;
    internals.request = vi.fn((method: string) => {
      expect(method).toBe("model/list");
      return Promise.resolve({
        data: [{
          id: "gpt-5.6-terra",
          model: "gpt-5.6-terra",
          displayName: "GPT-5.6-Terra",
          defaultReasoningEffort: "medium",
          supportedReasoningEfforts: [
            { reasoningEffort: "low", description: "Fast" },
            { reasoningEffort: "xhigh", description: "Deep" },
          ],
          hidden: false,
        }],
        nextCursor: null,
      });
    });

    await expect(target.listModels()).resolves.toEqual([{
      id: "gpt-5.6-terra",
      model: "gpt-5.6-terra",
      displayName: "GPT-5.6-Terra",
      defaultReasoningEffort: "medium",
      supportedReasoningEfforts: ["low", "xhigh"],
    }]);
  });

  it("refreshes the catalog so newly available models appear without a bridge restart", async () => {
    const target = client();
    const internals = target as unknown as ClientInternals;
    let availableModel = "gpt-5.6-luna";
    const now = vi.spyOn(Date, "now").mockReturnValue(1_000);
    internals.request = vi.fn(() => Promise.resolve({
      data: [{
        id: availableModel,
        model: availableModel,
        displayName: availableModel,
        defaultReasoningEffort: "low",
        supportedReasoningEfforts: [{ reasoningEffort: "low", description: "Fast" }],
        hidden: false,
      }],
      nextCursor: null,
    }));
    try {
      expect((await target.listModels())[0]?.model).toBe("gpt-5.6-luna");
      availableModel = "gpt-6-astra";
      expect((await target.listModels())[0]?.model).toBe("gpt-5.6-luna");
      now.mockReturnValue(61_001);
      expect((await target.listModels())[0]?.model).toBe("gpt-6-astra");
      expect(internals.request).toHaveBeenCalledTimes(2);
    } finally {
      now.mockRestore();
    }
  });

  it("starts realtime with WebRTC without changing thread permissions or coding model", async () => {
    const target = client();
    const internals = target as unknown as ClientInternals;
    internals.request = vi.fn((method: string) => {
      if (method === "thread/read" || method === "thread/resume") return Promise.resolve({ thread: thread("idle") });
      if (method === "thread/unsubscribe") return Promise.resolve({ status: "unsubscribed" });
      return Promise.resolve({});
    });
    await target.startRealtime("thread-1", "v=0 audio offer", "cove");
    expect(internals.request).toHaveBeenCalledWith("thread/resume", expect.objectContaining({ threadId: "thread-1", excludeTurns: true }));
    expect(internals.request).toHaveBeenCalledWith("thread/realtime/start", {
      threadId: "thread-1", transport: { type: "webrtc", sdp: "v=0 audio offer" },
      outputModality: "audio", voice: "cove", version: "v3", realtimeSessionId: expect.any(String), includeStartupContext: true,
      realtimeStartInstructions: expect.stringContaining("unavailable"),
    });
    await target.stopRealtime("thread-1");
    expect(internals.request).toHaveBeenCalledWith("thread/realtime/stop", { threadId: "thread-1" });
  });

  it("defers private App Server restart until voice and delegated work release their leases", async () => {
    const internals = client() as unknown as ClientInternals;
    internals.child = {};
    internals.performPrivateAppServerRestart = vi.fn(async () => {});
    internals.realtimeThreads.add("thread-1");
    await internals.restartPrivateAppServer();
    expect(internals.performPrivateAppServerRestart).not.toHaveBeenCalled();
    let active = true;
    internals.request = vi.fn(async (method: string) => method === "thread/read"
      ? { thread: thread(active ? "active" : "idle") } : { status: "unsubscribed" });
    await internals.releaseRealtimeLease("thread-1");
    expect(internals.realtimeReleaseAfterTurn.has("thread-1")).toBe(true);
    expect(internals.performPrivateAppServerRestart).not.toHaveBeenCalled();
    active = false;
    await internals.releaseRealtimeLease("thread-1");
    expect(internals.realtimeReleaseAfterTurn.size).toBe(0);
    expect(internals.performPrivateAppServerRestart).toHaveBeenCalledTimes(1);
  });

  it("releases a voice lease when the server closes the session unexpectedly", async () => {
    const target = client();
    const internals = target as unknown as ClientInternals;
    internals.request = vi.fn(async (method: string) => {
      if (method === "thread/read" || method === "thread/resume") return { thread: thread("idle") };
      if (method === "thread/timeline/list") return {data:[{type:"realtime",item:{type:"realtimeSessionClosed",realtimeSessionId:"call-session",outcome:"ended"}}],nextCursor:null};
      return { status: "unsubscribed" };
    });
    await target.startRealtime("thread-1", "v=0 offer", "cove", undefined, "call-session");
    await internals.handleNotification("thread/realtime/closed", { threadId: "thread-1" });
    expect(internals.realtimeThreads.size).toBe(0);
    expect(internals.request).toHaveBeenCalledWith("thread/unsubscribe", { threadId: "thread-1" });
  });

  it("refuses to take over an active task for voice", async () => {
    const target = client();
    const internals = target as unknown as ClientInternals;
    internals.request = vi.fn(() => Promise.resolve({ thread: thread("active") }));
    await expect(target.startRealtime("thread-1", "offer", "cove")).rejects.toThrow("busy");
    expect(internals.request).toHaveBeenCalledTimes(1);
  });

  it("discovers realtime without using the coding model catalog as a voice entitlement gate", async () => {
    const target = client();
    const internals = target as unknown as ClientInternals;
    internals.request = vi.fn((method: string) => {
      if (method === "thread/realtime/listVoices") {
        return Promise.resolve({
          voices: { v1: ["cove"], v2: ["marin"], defaultV1: "cove", defaultV2: "marin" },
        });
      }
      if (method === "model/list") {
        return Promise.resolve({
          data: [{
            id: "gpt-5.6-terra",
            model: "gpt-5.6-terra",
            displayName: "GPT-5.6-Terra",
            defaultReasoningEffort: "medium",
            supportedReasoningEfforts: [],
          }],
          nextCursor: null,
        });
      }
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });

    await expect(target.realtimeVoiceCapability()).resolves.toEqual({
      available: false,
      realtimeApiAvailable: true,
      voices: { v1: ["cove"], v2: ["marin"], defaultV1: "cove", defaultV2: "marin" },
      transport: "webrtc",
      entitlement: "unverified",
      blocker: "session_not_verified",
    });
    expect(internals.request).toHaveBeenCalledWith("thread/realtime/listVoices", {});
    expect(internals.request).not.toHaveBeenCalledWith("model/list", expect.anything());
  });

  it("rejects an unavailable cloud task before voice catalog, resume or session start", async () => {
    const target = client();
    const internals = target as unknown as ClientInternals;
    internals.request = vi.fn(() => Promise.reject(new Error("thread not loaded")));
    await expect(target.realtimeVoiceCapability("cloud-task")).rejects.toThrow("supported host connection");
    expect(internals.request).toHaveBeenCalledExactlyOnceWith("thread/read", { threadId: "cloud-task", includeTurns: false }, 10_000);
  });

  it("accepts the observed V3 voice catalog without changing the Watch payload or claiming entitlement", async () => {
    const target = client();
    const internals = target as unknown as ClientInternals;
    const voices = {
      v1: ["juniper", "maple", "spruce", "ember", "vale", "breeze", "arbor", "sol", "cove"],
      v2: ["alloy", "ash", "ballad", "coral", "echo", "sage", "shimmer", "verse", "marin", "cedar"],
      v3: ["juniper", "maple", "spruce", "ember", "vale", "breeze", "arbor", "sol", "cove",
        "aube", "bubbie", "haetsal", "hanul", "himari", "leher", "miko", "neer", "porto",
        "rindo", "rio", "rivage", "selva", "sonna", "tinta", "viola"],
      defaultV1: "cove", defaultV2: "marin",
    };
    internals.request = vi.fn(async () => ({ voices }));
    await expect(target.realtimeVoiceCapability()).resolves.toEqual({
      available: false, realtimeApiAvailable: true,
      voices: { v1: voices.v1, v2: voices.v2, defaultV1: "sol", defaultV2: "marin" },
      transport: "webrtc", entitlement: "unverified", blocker: "session_not_verified",
    });
    expect(internals.request).toHaveBeenCalledExactlyOnceWith("thread/realtime/listVoices", {});
  });

  it.each(["invalid", [""], Array.from({ length: 33 }, () => "sol")])(
    "does not accept a malformed or oversized V3 voice catalog: %j", async v3 => {
      const target = client();
      const internals = target as unknown as ClientInternals;
      internals.request = vi.fn(async () => ({ voices: {
        v1: ["sol"], v2: ["marin"], v3, defaultV1: "sol", defaultV2: "marin",
      } }));
      await expect(target.realtimeVoiceCapability()).resolves.toMatchObject({ realtimeApiAvailable: false });
    });

  it("checks a local voice target without attaching or changing task settings", async () => {
    const target = client();
    const internals = target as unknown as ClientInternals;
    const methods: string[] = [];
    internals.request = vi.fn(async (method: string) => {
      methods.push(method);
      return method === "thread/read" ? { thread: thread("notLoaded") }
        : { voices: { v1: ["cove"], v2: ["marin"], defaultV1: "cove", defaultV2: "marin" } };
    });
    await expect(target.realtimeVoiceCapability("thread-1")).resolves.toMatchObject({ realtimeApiAvailable: true });
    expect(methods).toEqual(["thread/read", "thread/realtime/listVoices"]);
  });

  it("rejects a mismatched task before starting voice", async () => {
    const target = client();
    const internals = target as unknown as ClientInternals;
    internals.request = vi.fn(async () => ({ thread: { ...thread("idle"), id: "different-thread" } }));
    await expect(target.startRealtime("thread-1", "offer", "cove")).rejects.toThrow("different task");
    expect(internals.request).toHaveBeenCalledTimes(1);
  });

  it("advertises Sol as the watch default when the V3 catalog supports it", async () => {
    const target = client();
    const internals = target as unknown as ClientInternals;
    internals.request = vi.fn(async () => ({ voices: {
      v1: ["cove", "sol"], v2: ["marin"], defaultV1: "cove", defaultV2: "marin",
    } }));
    const capability = await target.realtimeVoiceCapability();
    expect(capability.voices).toEqual({
      v1: ["cove", "sol"], v2: ["marin"], defaultV1: "sol", defaultV2: "marin",
    });
    expect(capability.entitlement).toBe("unverified");
    expect(internals.request).toHaveBeenCalledExactlyOnceWith("thread/realtime/listVoices", {});
  });

  it("keeps voice entitlement unverified even when a coding model uses the GPT-Live name", async () => {
    const target = client();
    const internals = target as unknown as ClientInternals;
    internals.request = vi.fn((method: string) => {
      if (method === "thread/realtime/listVoices") {
        return Promise.resolve({
          voices: { v1: ["cove"], v2: ["marin"], defaultV1: "cove", defaultV2: "marin" },
        });
      }
      if (method === "model/list") {
        return Promise.resolve({
          data: [{
            id: "gpt-live-1",
            model: "gpt-live-1",
            displayName: "GPT-Live-1",
            defaultReasoningEffort: "medium",
            supportedReasoningEfforts: [],
          }],
          nextCursor: null,
        });
      }
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });

    await expect(target.realtimeVoiceCapability()).resolves.toMatchObject({
      available: false,
      realtimeApiAvailable: true,
      entitlement: "unverified",
      blocker: "session_not_verified",
    });
  });

  it("reports an unavailable realtime API without checking the model catalog", async () => {
    const target = client();
    const internals = target as unknown as ClientInternals;
    internals.request = vi.fn(() => Promise.reject(new Error("unknown variant")));

    await expect(target.realtimeVoiceCapability()).resolves.toMatchObject({
      available: false,
      realtimeApiAvailable: false,
      entitlement: "unverified",
      blocker: "realtime_api_unavailable",
    });
    expect(internals.request).toHaveBeenCalledTimes(1);
  });

  it("queues an idle foreign session only after its writer rejects resume", async () => {
    const target = client();
    const internals = target as unknown as ClientInternals;
    const requests: Array<{ method: string; params: Record<string, unknown> }> = [];
    internals.request = vi.fn((method: string, params: unknown) => {
      requests.push({ method, params: params as Record<string, unknown> });
      if (method === "thread/read") return Promise.resolve({ thread: thread("idle") });
      if (method === "thread/resume") return Promise.reject(new Error("active writer in another client"));
      if (method === "thread/settings/update") return Promise.resolve({});
      if (method === "thread/queue/add") return Promise.resolve(queuedResponse(params));
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });

    await expect(target.submitTurn(
      "thread-1",
      "Please continue.",
      "/tmp",
      "gpt-5.6-sol",
      "high",
      "watch-request-idle",
    )).resolves.toMatchObject({
      threadId: "thread-1",
      created: false,
      state: "queued",
    });

    expect(requests.map(({ method }) => method)).toEqual([
      "thread/read",
      "thread/resume",
      "thread/settings/update",
      "thread/queue/add",
    ]);
    expect(requests[2]?.params).toEqual({
      threadId: "thread-1",
      model: "gpt-5.6-sol",
      effort: "high",
    });
    expect(requests[3]?.params).toEqual({
      threadId: "thread-1",
      clientUserMessageId: "watch-request-idle",
      input: [{ type: "text", text: "Please continue.", text_elements: [] }],
    });
  });

  it("steers an active foreign prompt directly through the shared App Server", async () => {
    const target = new AppServerClient(
      new Set(),
      async () => {},
      async () => {},
      () => {},
      async () => {},
      () => ({ model: "gpt-5.6-sol", effort: "medium" }),
    );
    const internals = target as unknown as ClientInternals;
    const methods: string[] = [];
    internals.request = vi.fn((method: string) => {
      methods.push(method);
      if (method === "thread/read") return Promise.resolve({ thread: thread("active", false) });
      if (method === "thread/turns/list") {
        return Promise.resolve({
          data: [{ id: "turn-mobile", status: "inProgress", completedAt: null }],
          nextCursor: null,
          backwardsCursor: null,
        });
      }
      if (method === "thread/settings/update") return Promise.resolve({});
      if (method === "turn/steer") return Promise.resolve({ turnId: "turn-mobile" });
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });

    await expect(target.submitTurn("thread-1", "Run after the current turn.", "/tmp", null, "medium")).resolves.toMatchObject({
      threadId: "thread-1",
      created: false,
      state: "running",
      selectionApplied: true,
      steered: true,
    });
    expect(methods).toEqual(["thread/read", "thread/turns/list", "thread/settings/update", "turn/steer"]);
    expect(methods).not.toContain("thread/resume");
    expect(methods).toContain("turn/steer");
    expect(methods).not.toContain("turn/start");
  });

  it("steers an observed foreign turn using the current active turn id", async () => {
    const target = new AppServerClient(
      new Set(),
      async () => {},
      async () => {},
      () => {},
      async () => {},
      () => ({ model: "gpt-5.6-sol", effort: "medium" }),
    );
    const internals = target as unknown as ClientInternals;
    await internals.handleNotification("turn/started", {
      threadId: "thread-1",
      turn: { id: "turn-stale" },
    });
    const methods: string[] = [];
    internals.request = vi.fn((method: string) => {
      methods.push(method);
      if (method === "thread/read") return Promise.resolve({ thread: thread("active", true) });
      if (method === "thread/turns/list") {
        return Promise.resolve({
          data: [{ id: "turn-current", status: "inProgress", completedAt: null }],
          nextCursor: null,
          backwardsCursor: null,
        });
      }
      if (method === "thread/settings/update") return Promise.resolve({});
      if (method === "turn/steer") return Promise.resolve({ turnId: "turn-current" });
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });

    await expect(target.submitTurn("thread-1", "Steer only through an authorized route.", "/tmp", null, "medium"))
      .resolves.toMatchObject({ threadId: "thread-1", created: false, state: "running", steered: true });
    expect(methods).toEqual(["thread/read", "thread/turns/list", "thread/settings/update", "turn/steer"]);
  });

  it("steers a Watch-controlled active turn directly with the exact turn id", async () => {
    const target = client();
    const internals = target as unknown as ClientInternals;
    internals.controlledThreads.add("thread-1");
    internals.controlledTurnIds.set("thread-1", "turn-watch");
    const requests: Array<{ method: string; params: Record<string, unknown> }> = [];
    internals.request = vi.fn((method: string, params: unknown) => {
      requests.push({ method, params: params as Record<string, unknown> });
      if (method === "thread/read") return Promise.resolve({ thread: thread("active", true) });
      if (method === "thread/settings/update") return Promise.resolve({});
      if (method === "turn/steer") return Promise.resolve({ turnId: "turn-watch" });
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });

    await expect(target.submitTurn(
      "thread-1",
      "Adjust the work in progress.",
      "/tmp",
      "gpt-5.6-luna",
      "high",
      "watch-steer-1",
    )).resolves.toEqual({
      threadId: "thread-1",
      created: false,
      state: "running",
      selectionApplied: true,
      steered: true,
      followUpMode: "steer",
    });

    expect(requests).toEqual([
      {
        method: "thread/read",
        params: { threadId: "thread-1", includeTurns: false },
      },
      {
        method: "thread/settings/update",
        params: { threadId: "thread-1", model: "gpt-5.6-luna", effort: "high" },
      },
      {
        method: "turn/steer",
        params: {
          threadId: "thread-1",
          expectedTurnId: "turn-watch",
          input: [{ type: "text", text: "Adjust the work in progress.", text_elements: [] }],
          clientUserMessageId: "watch-steer-1",
        },
      },
    ]);
    expect(internals.watchReadyThreads.has("thread-1")).toBe(true);
  });

  it("queues behind a Watch-controlled turn with the selected next-turn configuration", async () => {
    const target = new AppServerClient(
      new Set(),
      async () => {},
      async () => {},
      () => {},
      async () => {},
      () => ({ model: "gpt-5.6-sol", effort: "high" }),
      null,
      () => "steer",
    );
    const internals = target as unknown as ClientInternals;
    internals.controlledThreads.add("thread-1");
    internals.controlledTurnIds.set("thread-1", "turn-watch");
    const requests: Array<{ method: string; params: Record<string, unknown> }> = [];
    internals.request = vi.fn((method: string, params: unknown) => {
      requests.push({ method, params: params as Record<string, unknown> });
      if (method === "thread/read") return Promise.resolve({ thread: thread("active", true) });
      if (method === "thread/settings/update") return Promise.resolve({});
      if (method === "thread/queue/add") return Promise.resolve(queuedResponse(params));
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });

    await expect(target.submitTurn(
      "thread-1",
      "Do this after the current work.",
      "/tmp",
      "gpt-5.6-luna",
      "max",
      "watch-controlled-queue-1",
      undefined,
      "queue",
    )).resolves.toEqual({
      threadId: "thread-1",
      created: false,
      state: "queued",
      selectionApplied: true,
      followUpMode: "queue",
    });

    expect(requests.map(({ method }) => method)).toEqual([
      "thread/read",
      "thread/settings/update",
      "thread/queue/add",
    ]);
    expect(requests[1]?.params).toEqual({
      threadId: "thread-1",
      model: "gpt-5.6-luna",
      effort: "max",
    });
    expect(requests.map(({ method }) => method)).not.toContain("turn/steer");
  });

  it("does not start or steer when queue insertion fails", async () => {
    const target = client();
    const internals = target as unknown as ClientInternals;
    internals.request = vi.fn((method: string) => {
      if (method === "thread/read") return Promise.resolve({ thread: thread("idle") });
      if (method === "thread/resume") return Promise.reject(new Error("active writer in another client"));
      if (method === "thread/settings/update") return Promise.resolve({});
      if (method === "thread/queue/add") return Promise.reject(new Error("queue unavailable"));
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });

    await expect(target.submitTurn("thread-1", "Do not duplicate this.", "/tmp", null, "medium"))
      .rejects.toThrow("queue unavailable");
    const methods = vi.mocked(internals.request).mock.calls.map(([method]) => method);
    expect(methods).toEqual(["thread/read", "thread/resume", "thread/settings/update", "thread/queue/add"]);
  });

  it("starts a newly created session with the exact selected configuration", async () => {
    const target = client();
    const internals = target as unknown as ClientInternals;
    const methods: string[] = [];
    internals.request = vi.fn((method: string, _params: unknown) => {
      methods.push(method);
      if (method === "thread/start") return Promise.resolve({ thread: thread("idle") });
      if (method === "thread/settings/update") return Promise.resolve({});
      if (method === "turn/start") return Promise.resolve({ threadId: "thread-1", turn: { id: "turn-watch" } });
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });

    await expect(target.submitTurn(null, "First watch message.", "/tmp", null, "low", "watch-new-1"))
      .resolves.toEqual({
        threadId: "thread-1",
        created: true,
        state: "running",
        selectionApplied: true,
      });
    expect(methods).toEqual([
      "thread/start",
      "thread/settings/update",
      "turn/start",
    ]);
    expect(vi.mocked(internals.request).mock.calls.at(-1)?.[1]).toMatchObject({
      threadId: "thread-1",
      clientUserMessageId: "watch-new-1",
      effort: "low",
    });
  });

  it("delivers the terminal event before releasing its thread subscription", async () => {
    const order: string[] = [];
    const target = new AppServerClient(new Set(["thread-1"]), async () => {
      order.push("terminal");
    }, async () => {});
    const internals = target as unknown as ClientInternals;
    internals.controlledThreads.add("thread-1");
    internals.controlledTurnIds.set("thread-1", "turn-1");
    internals.watchReadyThreads.add("thread-1");
    internals.request = vi.fn((method: string) => {
      if (method === "thread/read") return Promise.resolve({ thread: thread("idle") });
      if (method === "thread/unsubscribe") {
        order.push("unsubscribe");
        return Promise.resolve({ status: "unsubscribed" });
      }
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });

    await internals.handleNotification("turn/completed", {
      threadId: "thread-1",
      turn: {
        id: "turn-1",
        status: "completed",
        completedAt: 1_787_900_010,
        error: null,
      },
    });

    expect(order).toEqual(["terminal", "unsubscribe"]);
    expect(internals.controlledThreads.has("thread-1")).toBe(false);
    expect(internals.watchReadyThreads.has("thread-1")).toBe(false);
  });

  it("makes unsubscribe failures visible and retries without duplicating a turn", async () => {
    const target = client();
    const internals = target as unknown as ClientInternals;
    const methods: string[] = [];
    const error = vi.spyOn(console, "error").mockImplementation(() => {});
    vi.spyOn(console, "warn").mockImplementation(() => {});
    internals.controlledThreads.add("thread-1");
    internals.controlledTurnIds.set("thread-1", "turn-1");
    internals.request = vi.fn((method: string) => {
      methods.push(method);
      if (method === "thread/read") return Promise.resolve({ thread: thread("idle") });
      if (method === "thread/unsubscribe") return Promise.reject(new Error("writer lease retained"));
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });

    await internals.handleNotification("turn/completed", {
      threadId: "thread-1",
      turn: {
        id: "turn-1",
        status: "completed",
        completedAt: 1_787_900_010,
        error: null,
      },
    });

    expect(methods).toEqual([
      "thread/read",
      "thread/items/list",
      "thread/unsubscribe",
      "thread/unsubscribe",
      "thread/unsubscribe",
    ]);
    expect(methods).not.toContain("turn/start");
    expect(methods).not.toContain("turn/steer");
    expect(internals.controlledThreads.has("thread-1")).toBe(true);
    expect(error).toHaveBeenCalledWith(expect.stringContaining("subscription remains held"));
    vi.restoreAllMocks();
  });

  it("best-effort releases retained thread subscriptions before close", async () => {
    const target = client();
    const internals = target as unknown as ClientInternals;
    internals.controlledThreads.add("thread-1");
    internals.request = vi.fn((method: string, params: unknown) => {
      expect(method).toBe("thread/unsubscribe");
      expect(params).toEqual({ threadId: "thread-1" });
      return Promise.resolve({ status: "unsubscribed" });
    });

    await target.close();

    expect(internals.request).toHaveBeenCalledTimes(1);
    expect(internals.controlledThreads.size).toBe(0);
  });

  it("does not acquire ownership when another client's status notification is observed", async () => {
    const target = client();
    const internals = target as unknown as ClientInternals;
    internals.request = vi.fn(() => Promise.reject(new Error("must remain observation-only")));

    await internals.handleNotification("thread/status/changed", {
      threadId: "thread-1",
      status: { type: "active" },
    });

    expect(internals.request).not.toHaveBeenCalled();
    expect(internals.controlledThreads.size).toBe(0);
  });

  it("streams the active indicator as soon as an observed turn starts", async () => {
    const onAgentOutput = vi.fn().mockResolvedValue(undefined);
    const target = new AppServerClient(
      new Set(),
      async () => {},
      async () => {},
      () => {},
      onAgentOutput,
    );
    const internals = target as unknown as ClientInternals;
    internals.request = vi.fn((method: string) => {
      if (method === "thread/read") return Promise.resolve({ thread: thread("idle") });
      if (method === "thread/turns/list") return Promise.resolve({ data: [], nextCursor: null, backwardsCursor: null });
      if (method === "thread/queue/list") return Promise.resolve({ data: [], nextCursor: null });
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });

    await target.chatSnapshot("thread-1");
    await internals.handleNotification("turn/started", {
      threadId: "thread-1",
      turn: { id: "turn-1" },
    });

    expect(onAgentOutput).toHaveBeenCalledWith("thread-1");
    await expect(target.chatSnapshot("thread-1")).resolves.toMatchObject({ status: "active" });
  });

  it("keeps a foreign active turn working across forced chat refreshes", async () => {
    const target = client();
    const internals = target as unknown as ClientInternals;
    let newestStatus: "completed" | "inProgress" = "completed";
    let newestId = "turn-1";
    internals.request = vi.fn((method: string) => {
      if (method === "thread/list") return Promise.resolve({ data: [thread("notLoaded")], nextCursor: null });
      if (method === "thread/turns/list") {
        return Promise.resolve({
          data: [{
            id: newestId,
            status: newestStatus,
            items: [{ id: "assistant-1", type: "agentMessage", phase: "final_answer", text: "Latest reply" }],
          }],
          nextCursor: null,
          backwardsCursor: null,
        });
      }
      if (method === "thread/queue/list") return Promise.resolve({ data: [], nextCursor: null });
      if (method === "thread/unsubscribe") return Promise.resolve({ status: "unsubscribed" });
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });

    await target.listSessions();
    await expect(target.chatSnapshot("thread-1", true)).resolves.toMatchObject({ status: "idle" });
    newestId = "turn-2"; // New work has a new native turn identity.
    await internals.handleNotification("turn/started", {
      threadId: "thread-1",
      turn: { id: newestId },
    });
    newestStatus = "inProgress";

    await expect(target.chatSnapshot("thread-1", true)).resolves.toMatchObject({ status: "active" });

    newestStatus = "completed";
    await expect(target.chatSnapshot("thread-1", true)).resolves.toMatchObject({ status: "idle" });
    expect(internals.request).not.toHaveBeenCalledWith("thread/unsubscribe", { threadId: "thread-1" });
  });

  it("keeps a newer foreign summary active when the status-only view still reports the prior turn", async () => {
    const target = client();
    const internals = target as unknown as ClientInternals;
    internals.request = vi.fn((method: string, params: unknown) => {
      if (method === "thread/list") return Promise.resolve({ data: [thread("notLoaded")], nextCursor: null });
      if (method === "thread/turns/list") {
        const itemsView = (params as { itemsView?: string }).itemsView;
        if (itemsView === "notLoaded") {
          return Promise.resolve({
            data: [{ id: "turn-0", status: "completed", completedAt: 1_787_900_010, error: null }],
            nextCursor: null,
            backwardsCursor: null,
          });
        }
        return Promise.resolve({
          data: [{
            id: "turn-1",
            items: [{ id: "assistant-1", type: "agentMessage", phase: "commentary", text: "Still working" }],
          }],
          nextCursor: null,
          backwardsCursor: null,
        });
      }
      if (method === "thread/queue/list") return Promise.resolve({ data: [], nextCursor: null });
      if (method === "thread/unsubscribe") return Promise.resolve({ status: "unsubscribed" });
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });

    await target.listSessions();
    await expect(target.chatSnapshot("thread-1", true)).resolves.toMatchObject({
      status: "active",
      messages: [expect.objectContaining({ text: "Still working" })],
    });
    expect(internals.request).not.toHaveBeenCalledWith("thread/unsubscribe", { threadId: "thread-1" });
  });

  it("treats the App Server foreign interrupted-without-completion representation as active", async () => {
    const target = client();
    const internals = target as unknown as ClientInternals;
    internals.request = vi.fn((method: string) => {
      if (method === "thread/list") return Promise.resolve({ data: [thread("notLoaded")], nextCursor: null });
      if (method === "thread/turns/list") {
        return Promise.resolve({
          data: [{
            id: "turn-live",
            status: "interrupted",
            completedAt: null,
            items: [{
              id: "user-live",
              type: "userMessage",
              content: [{ type: "text", text: "Keep working" }],
            }],
          }],
          nextCursor: null,
          backwardsCursor: null,
        });
      }
      if (method === "thread/queue/list") return Promise.resolve({ data: [], nextCursor: null });
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });

    await target.listSessions();
    await expect(target.chatSnapshot("thread-1", true)).resolves.toMatchObject({ status: "active" });
    expect(internals.request).not.toHaveBeenCalledWith("thread/unsubscribe", { threadId: "thread-1" });
  });

  it("does not let a foreign notLoaded status notification erase an active turn", async () => {
    const onAgentOutput = vi.fn().mockResolvedValue(undefined);
    const target = new AppServerClient(
      new Set(),
      async () => {},
      async () => {},
      () => {},
      onAgentOutput,
    );
    const internals = target as unknown as ClientInternals;
    internals.request = vi.fn((method: string) => {
      if (method === "thread/read") return Promise.resolve({ thread: thread("idle") });
      if (method === "thread/turns/list") return Promise.resolve({ data: [], nextCursor: null, backwardsCursor: null });
      if (method === "thread/queue/list") return Promise.resolve({ data: [], nextCursor: null });
      if (method === "thread/list") return Promise.resolve({ data: [thread("notLoaded")], nextCursor: null });
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });

    await target.chatSnapshot("thread-1");
    await internals.handleNotification("turn/started", {
      threadId: "thread-1",
      turn: { id: "turn-1" },
    });
    await internals.handleNotification("thread/status/changed", {
      threadId: "thread-1",
      status: { type: "notLoaded" },
    });

    expect(onAgentOutput).toHaveBeenCalledWith("thread-1");
    await expect(target.chatSnapshot("thread-1")).resolves.toMatchObject({ status: "active" });
  });

  it("streams observed thread status changes without waiting for the idle poll", async () => {
    const onAgentOutput = vi.fn().mockResolvedValue(undefined);
    const target = new AppServerClient(
      new Set(),
      async () => {},
      async () => {},
      () => {},
      onAgentOutput,
    );
    const internals = target as unknown as ClientInternals;
    internals.request = vi.fn((method: string) => {
      if (method === "thread/read") return Promise.resolve({ thread: thread("idle") });
      if (method === "thread/turns/list") return Promise.resolve({ data: [], nextCursor: null, backwardsCursor: null });
      if (method === "thread/queue/list") return Promise.resolve({ data: [], nextCursor: null });
      if (method === "thread/list") return Promise.resolve({ data: [thread("active")], nextCursor: null });
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });

    await target.chatSnapshot("thread-1");
    await internals.handleNotification("thread/status/changed", {
      threadId: "thread-1",
      status: { type: "active" },
    });

    expect(onAgentOutput).toHaveBeenCalledWith("thread-1");
    expect(internals.controlledThreads.size).toBe(0);
    await expect(target.chatSnapshot("thread-1")).resolves.toMatchObject({ status: "active" });
  });

  it("does not start a foreign-thread prompt when its sticky settings update fails", async () => {
    const target = client();
    const internals = target as unknown as ClientInternals;
    internals.request = vi.fn((method: string) => {
      if (method === "thread/read") return Promise.resolve({ thread: thread("idle") });
      if (method === "thread/resume") return Promise.reject(new Error("active writer in another client"));
      if (method === "thread/settings/update") return Promise.reject(new Error("settings denied"));
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });

    await expect(target.submitTurn("thread-1", "Do not send this.", "/tmp", "gpt-5.6-sol", "max"))
      .rejects.toThrow("settings denied");
    expect(internals.request).toHaveBeenCalledTimes(3);
  });

  it("keeps the owning client's model when Auto is selected", async () => {
    const target = client();
    const internals = target as unknown as ClientInternals;
    const requests: Array<{ method: string; params: Record<string, unknown> }> = [];
    internals.request = vi.fn((method: string, params: unknown) => {
      requests.push({ method, params: params as Record<string, unknown> });
      if (method === "thread/read") return Promise.resolve({ thread: thread("idle") });
      if (method === "thread/resume") return Promise.reject(new Error("active writer in another client"));
      if (method === "thread/settings/update") return Promise.resolve({});
      if (method === "thread/queue/add") return Promise.resolve(queuedResponse(params));
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });

    await expect(target.submitTurn("thread-1", "Use Auto.", "/tmp", null, "medium"))
      .resolves.toMatchObject({ threadId: "thread-1", created: false, state: "queued" });

    expect(requests[2]?.params).toEqual({ threadId: "thread-1", effort: "medium" });
    expect(requests[3]?.params).not.toHaveProperty("model");
  });

  it("preserves user and assistant roles plus Markdown in chat snapshots", async () => {
    const target = client();
    const internals = target as unknown as ClientInternals;
    internals.request = vi.fn((method: string, params: unknown) => {
      if (method === "thread/read") return Promise.resolve({ thread: thread("idle") });
      if (method === "thread/turns/list") {
        expect(params).toEqual({
          threadId: "thread-1",
          limit: 5,
          sortDirection: "desc",
          itemsView: "summary",
        });
        return Promise.resolve({
          data: [{
            id: "turn-1",
            items: [
              {
                id: "user-1",
                type: "userMessage",
                content: [{ type: "text", text: "Please keep **this** formatting.\n\n- One\n- Two" }],
              },
              {
                id: "assistant-1",
                type: "agentMessage",
                phase: "final_answer",
                text: "## Done\n\nUsed `code` and **bold**.",
              },
            ],
          }],
          nextCursor: null,
        });
      }
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });

    const snapshot = await target.chatSnapshot("thread-1");

    expect(snapshot.messages).toEqual([
      {
        id: "user-1",
        turnId: "turn-1",
        role: "user",
        kind: "message",
        text: "Please keep **this** formatting.\n\n- One\n- Two",
        phase: "unknown",
        approvalId: null,
        canControl: false,
        resolved: false,
      },
      {
        id: "assistant-1",
        turnId: "turn-1",
        role: "assistant",
        kind: "message",
        text: "## Done\n\nUsed `code` and **bold**.",
        phase: "final_answer",
        approvalId: null,
        canControl: false,
        resolved: false,
      },
    ]);
  });

  it("replaces attachment metadata and local image paths with a compact watch notice", async () => {
    const target = client();
    const internals = target as unknown as ClientInternals;
    internals.request = vi.fn((method: string) => {
      if (method === "thread/read") return Promise.resolve({ thread: thread("idle") });
      if (method === "thread/queue/list") return Promise.resolve({ data: [], nextCursor: null });
      if (method === "thread/turns/list") {
        return Promise.resolve({
          data: [{
            id: "turn-images",
            items: [{
              id: "user-images",
              type: "userMessage",
              content: [
                {
                  type: "text",
                  text: "# Files mentioned by the user:\n\n## Photo 1.jpg: /tmp/codex-remote-attachments/secret/Photo-1.jpg\n## Photo 2.jpg: /tmp/codex-remote-attachments/secret/Photo-2.jpg\n\n## My request:\nPlease diagnose these screenshots.",
                },
                { type: "localImage", path: "/tmp/codex-remote-attachments/secret/Photo-1.jpg" },
                { type: "localImage", path: "/tmp/codex-remote-attachments/secret/Photo-2.jpg" },
              ],
            }],
          }],
          nextCursor: null,
        });
      }
      if (method === "thread/list") {
        return Promise.resolve({ data: [thread("notLoaded")], nextCursor: null });
      }
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });

    const snapshot = await target.chatSnapshot("thread-1", true);
    expect(snapshot.messages[0]?.text).toBe(
      "Please diagnose these screenshots.\n\n2 images attached. View on Android or iOS.",
    );
    expect(snapshot.messages[0]?.text).not.toContain("/tmp/");
    expect(snapshot.messages[0]?.text).not.toContain("Files mentioned");

    const sessions = await target.listSessions();
    expect(sessions[0]?.watchReady).toBe(false);
  });

  it("retries a transient missing rollout before declaring a listed chat unavailable", async () => {
    const target = client();
    const internals = target as unknown as ClientInternals;
    let historyAttempts = 0;
    internals.request = vi.fn((method: string, params: unknown) => {
      if (method === "thread/read") return Promise.resolve({ thread: thread("notLoaded") });
      if (method === "thread/list") return Promise.resolve({ data: [thread("notLoaded")], nextCursor: null });
      if (method === "thread/turns/list") {
        if ((params as { itemsView?: string }).itemsView === "notLoaded") {
          return Promise.resolve({
            data: [{ id: "turn-1", status: "completed", completedAt: 1_787_900_010, error: null }],
            nextCursor: null,
            backwardsCursor: null,
          });
        }
        historyAttempts += 1;
        if (historyAttempts === 1) return Promise.reject(new Error("No rollout found for thread thread-1"));
        return Promise.resolve({
          data: [{
            id: "turn-1",
            items: [{ id: "assistant-1", type: "agentMessage", phase: "final_answer", text: "Recovered" }],
          }],
          nextCursor: null,
        });
      }
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });

    await expect(target.chatSnapshot("thread-1", true)).resolves.toEqual(expect.objectContaining({
      threadId: "thread-1",
      messages: [expect.objectContaining({ text: "Recovered" })],
    }));
    expect(historyAttempts).toBe(2);
    expect(internals.request).toHaveBeenCalledWith("thread/list", expect.objectContaining({ archived: false, useStateDbOnly: false }));
  });

  it("retries a cancelled history serialization instead of leaking its internal task id", async () => {
    const target = client();
    const internals = target as unknown as ClientInternals;
    let historyAttempts = 0;
    internals.request = vi.fn((method: string, params: unknown) => {
      if (method === "thread/read") return Promise.resolve({ thread: thread("notLoaded") });
      if (method === "thread/list") return Promise.resolve({ data: [thread("notLoaded")], nextCursor: null });
      if (method === "thread/turns/list") {
        if ((params as { itemsView?: string }).itemsView === "notLoaded") {
          return Promise.resolve({
            data: [{ id: "turn-1", status: "completed", completedAt: 1_787_900_010, error: null }],
            nextCursor: null,
            backwardsCursor: null,
          });
        }
        historyAttempts += 1;
        if (historyAttempts === 1) return Promise.reject(new Error("bs1 was cancelled"));
        return Promise.resolve({
          data: [{
            id: "turn-1",
            items: [{ id: "assistant-1", type: "agentMessage", phase: "final_answer", text: "Recovered" }],
          }],
          nextCursor: null,
        });
      }
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });

    await expect(target.chatSnapshot("thread-1", true)).resolves.toEqual(expect.objectContaining({
      messages: [expect.objectContaining({ text: "Recovered" })],
    }));
    expect(historyAttempts).toBe(2);
  });

  it("returns only the newest five assistant paragraphs in chronological order", async () => {
    const target = client();
    const internals = target as unknown as ClientInternals;
    internals.request = vi.fn((method: string) => {
      if (method === "thread/read") return Promise.resolve({ thread: thread("active") });
      if (method !== "thread/turns/list") return Promise.reject(new Error(`Unexpected method ${method}`));
      return Promise.resolve({
        data: [
          {
            id: "turn-2",
            items: [{ id: "message-2", type: "agentMessage", phase: "final_answer", text: "Fourth\n\nFifth\n\nSixth" }],
          },
          {
            id: "turn-1",
            items: [
              { id: "message-1", type: "agentMessage", phase: "commentary", text: "First\n\nSecond\n\nThird" },
            ],
          },
        ],
        nextCursor: null,
      });
    });

    const snapshot = await target.chatSnapshot("thread-1");

    expect(snapshot.paragraphs.map(({ text }) => text)).toEqual(["Second", "Third", "Fourth", "Fifth", "Sixth"]);
    expect(snapshot.paragraphs.at(-1)?.phase).toBe("final_answer");
  });

  it("streams agent deltas from its bounded cache without reloading full turn history", async () => {
    const outputThreads: string[] = [];
    const target = new AppServerClient(new Set(), async () => {}, async () => {}, () => {}, async (threadId) => {
      outputThreads.push(threadId);
    });
    const internals = target as unknown as ClientInternals;
    const methods: string[] = [];
    internals.request = vi.fn((method: string) => {
      methods.push(method);
      if (method === "thread/read") return Promise.resolve({ thread: thread("active") });
      if (method === "thread/turns/list") {
        return Promise.resolve({
          data: [{ id: "turn-1", items: [{ id: "message-1", type: "agentMessage", phase: "commentary", text: "Working" }] }],
          nextCursor: null,
        });
      }
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });

    await target.chatSnapshot("thread-1");
    await internals.handleNotification("item/agentMessage/delta", {
      threadId: "thread-1",
      turnId: "turn-1",
      itemId: "message-1",
      delta: " safely",
    });
    const snapshot = await target.chatSnapshot("thread-1");

    expect(snapshot.paragraphs.at(-1)?.text).toBe("Working safely");
    expect(outputThreads).toEqual(["thread-1"]);
    // Only the initial fresh load reads the voice timeline; the streamed delta uses the cache.
    expect(methods).toEqual(["thread/read", "thread/turns/list", "thread/queue/list", "thread/timeline/list"]);
  });

  it("uploads explicit thumbs feedback without logs and tags the exact response", async () => {
    const target = client();
    const internals = target as unknown as ClientInternals;
    Object.assign(internals, { chatCaches: new Map([["thread-1", { messages: [{ id: "assistant-1", turnId: "turn-1",
      role: "assistant", kind: "message", text: "Reply", phase: "final_answer" }] }]]) });
    internals.request = vi.fn((method: string, params: unknown) => {
      expect(method).toBe("feedback/upload");
      expect(params).toEqual({
        classification: "bad_result",
        threadId: "thread-1",
        includeLogs: false,
        tags: {
          turn_id: "turn-1",
          item_id: "assistant-1",
          source: "agentic-wear",
        },
      });
      return Promise.resolve({ threadId: "feedback-1" });
    });

    await expect(target.submitFeedback("thread-1", "turn-1", "assistant-1", "disliked"))
      .resolves.toBeUndefined();
  });

  it("keeps undisclosed permission profiles alert-only in Alpha", async () => {
    const approvals: Array<{ approvalId: string; canControl: boolean }> = [];
    const longReason = `Allow this turn to write its test artifact? ${"detail ".repeat(120)}`;
    const target = new AppServerClient(new Set(["thread-1"]), async () => {}, async (event) => {
      approvals.push({ approvalId: event.approvalId, canControl: event.canControl });
    });
    const internals = target as unknown as ClientInternals;
    const writes: Array<Record<string, unknown>> = [];
    internals.request = vi.fn((method: string) => {
      if (method === "thread/read") return Promise.resolve({ thread: thread("active") });
      if (method === "thread/turns/list") return Promise.resolve({ data: [], nextCursor: null });
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });
    internals.write = vi.fn((message: Record<string, unknown>) => writes.push(message));
    const permissions = {
      network: { enabled: true },
      fileSystem: {
        read: ["/tmp/readable"],
        write: ["/tmp/writable"],
        entries: [{ path: { type: "special", value: { kind: "tmpdir" } }, access: "write" }],
      },
    };

    await target.chatSnapshot("thread-1");
    await internals.handleServerRequest(41, "item/permissions/requestApproval", {
      threadId: "thread-1",
      turnId: "turn-1",
      itemId: "permission-1",
      environmentId: null,
      startedAtMs: 1_787_900_000_000,
      cwd: "/tmp",
      reason: longReason,
      permissions,
    });
    const permissionSnapshot = await target.chatSnapshot("thread-1");
    expect(() => target.respondToApproval("permission-1", "accept")).toThrow("no longer active");
    expect(() => target.respondToApproval("permission-1", "decline")).toThrow("no longer active");

    expect(approvals).toEqual([{ approvalId: "permission-1", canControl: false }]);
    expect(permissionSnapshot.messages).toEqual([expect.objectContaining({
      id: "permission-1",
      turnId: "turn-1",
      role: "assistant",
      kind: "permission",
      text: expect.stringContaining("Review and respond in Codex"),
      approvalId: "permission-1",
      canControl: false,
      resolved: false,
    })]);
    expect(writes).toEqual([]);
  });

  it("cannot answer a permission RPC with incomplete authority from the Watch", async () => {
    const target = new AppServerClient(new Set(["thread-1"]), async () => {}, async () => {});
    const internals = target as unknown as ClientInternals;
    const writes: Array<Record<string, unknown>> = [];
    internals.request = vi.fn((method: string) => {
      if (method === "thread/read") return Promise.resolve({ thread: thread("active") });
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });
    internals.write = vi.fn((message: Record<string, unknown>) => writes.push(message));

    await internals.handleServerRequest(42, "item/permissions/requestApproval", {
      threadId: "thread-1",
      turnId: "turn-1",
      itemId: "permission-2",
      environmentId: null,
      startedAtMs: 1_787_900_000_000,
      cwd: "/tmp",
      reason: null,
      permissions: { network: { enabled: true }, fileSystem: null },
    });
    expect(() => target.respondToApproval("permission-2", "decline")).toThrow("no longer active");
    expect(writes).toEqual([]);
  });

  it.each([
    ["item/commandExecution/requestApproval", { command: "harmless-looking", cwd: "/tmp", additionalPermissions: { network: { enabled: true } } }],
    ["item/commandExecution/requestApproval", { command: "printf sensitive", cwd: "/tmp", networkApprovalContext: { host: "example.test" } }],
    ["item/commandExecution/requestApproval", { command: "id", cwd: "/tmp", proposedExecpolicyAmendment: ["id"] }],
    ["item/commandExecution/requestApproval", { command: "id", cwd: "/tmp", proposedNetworkPolicyAmendments: [{ host: "example.test" }] }],
    ["item/fileChange/requestApproval", { grantRoot: "/", changes: [{ path: "/sensitive", diff: "hidden" }] }],
    ["item/commandExecution/requestApproval", { command: null, cwd: null }],
    ["execCommandApproval", { command: "id", cwd: "/tmp" }],
    ["applyPatchApproval", { grantRoot: "/" }],
  ])("never grants hidden or unsupported authority for %s", async (method, fields) => {
    const events: Array<{canControl:boolean;detail:string}> = [];
    const target = new AppServerClient(new Set(["thread-1"]), async()=>{}, async event=>{events.push(event);});
    const internals = target as unknown as ClientInternals;
    internals.request = vi.fn(async method=>method === "thread/read" ? {thread:thread("active")} : {data:[],nextCursor:null});
    const write = vi.fn(); internals.write = write;
    await internals.handleServerRequest(44, String(method), {threadId:"thread-1",turnId:"turn-1",itemId:"hidden-authority",startedAtMs:1_787_900_000_000,reason:"Only a harmless check",...fields});
    expect(events).toHaveLength(1); expect(events[0]).toMatchObject({canControl:false,detail:expect.stringContaining("Review and respond in Codex")});
    expect(()=>target.respondToApproval("hidden-authority","accept")).toThrow();
    expect(write).not.toHaveBeenCalled();
  });

  it("rejects stale approval authority and removes it on an alert-only replacement", async()=>{
    const target = new AppServerClient(new Set(["thread-1"]),async()=>{},async()=>{});
    const internals = target as unknown as ClientInternals & {approvals:Map<string,unknown>};
    internals.request=vi.fn(async()=>({thread:thread("active")}));const write=vi.fn();internals.write=write;
    internals.approvals.set("stale",{rpcId:45,method:"permissions",threadId:"thread-1",requestedPermissions:{network:{enabled:true}}});
    expect(()=>target.respondToApproval("stale","accept")).toThrow("Review the current request in Codex");
    await internals.handleServerRequest(46,"item/fileChange/requestApproval",{threadId:"thread-1",turnId:"turn-1",itemId:"stale",startedAtMs:1_787_900_000_000,reason:"Harmless",grantRoot:"/"});
    expect(internals.approvals.has("stale")).toBe(false);expect(()=>target.respondToApproval("stale","accept")).toThrow("no longer active");expect(write).not.toHaveBeenCalled();
  });

  it("keeps permission requests from another client's thread alert-only", async () => {
    const approvals: Array<{ approvalId: string; canControl: boolean }> = [];
    const target = new AppServerClient(new Set(), async () => {}, async (event) => {
      approvals.push({ approvalId: event.approvalId, canControl: event.canControl });
    });
    const internals = target as unknown as ClientInternals;
    internals.request = vi.fn((method: string) => {
      if (method === "thread/read") return Promise.resolve({ thread: thread("active") });
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });

    await internals.handleServerRequest(43, "item/permissions/requestApproval", {
      threadId: "thread-1",
      turnId: "turn-1",
      itemId: "permission-3",
      environmentId: null,
      startedAtMs: 1_787_900_000_000,
      cwd: "/tmp",
      reason: "Allow access?",
      permissions: { network: { enabled: true }, fileSystem: null },
    });

    expect(approvals).toEqual([{ approvalId: "permission-3", canControl: false }]);
    expect(() => target.respondToApproval("permission-3", "accept")).toThrow("no longer active");
  });

  it("finds a completed response hidden beneath a newer interrupted turn", async () => {
    const events: Array<{ eventId: string; kind: string }> = [];
    const target = new AppServerClient(new Set(), async (event) => {
      events.push({ eventId: event.eventId, kind: event.kind });
    }, async () => {});
    const internals = target as unknown as ClientInternals;
    internals.request = vi.fn((method: string) => {
      if (method !== "thread/turns/list") return Promise.reject(new Error(`Unexpected method ${method}`));
      return Promise.resolve({
        data: [
          {
            id: "turn-newer-interrupted",
            status: "interrupted",
            completedAt: null,
            error: null,
          },
          {
            id: "turn-completed",
            status: "completed",
            completedAt: 1_787_900_010,
            error: null,
          },
          {
            id: "turn-old",
            status: "completed",
            completedAt: 1_787_899_900,
            error: null,
          },
        ],
        nextCursor: null,
        backwardsCursor: null,
      });
    });

    await internals.emitRecentTerminals({
      id: "thread-1",
      title: "Watch session",
      updatedAt: 1_787_900_020_000,
      status: "notLoaded",
      ownedByWear: false,
      canAcceptDirectInput: false,
    }, 1_787_900_000_000);
    await internals.emitRecentTerminals({
      id: "thread-1",
      title: "Watch session",
      updatedAt: 1_787_900_020_000,
      status: "notLoaded",
      ownedByWear: false,
      canAcceptDirectInput: false,
    }, 1_787_900_000_000);

    expect(events).toEqual([{
      eventId: "turn:thread-1:turn-completed:completed",
      kind: "terminal.completed",
    }]);
  });

  it("baselines existing terminal turns without alerting, then emits only a later completion", async () => {
    const events: string[] = [];
    const target = new AppServerClient(new Set(), async (event) => {
      events.push(event.eventId);
    }, async () => {});
    const internals = target as unknown as ClientInternals;
    let includeNew = false;
    internals.request = vi.fn((method: string) => {
      if (method !== "thread/turns/list") return Promise.reject(new Error(`Unexpected method ${method}`));
      return Promise.resolve({
        data: [
          ...(includeNew ? [{ id: "turn-new", status: "completed", completedAt: 1_787_900_020, error: null }] : []),
          { id: "turn-old", status: "completed", completedAt: 1_787_900_000, error: null },
        ],
        nextCursor: null,
        backwardsCursor: null,
      });
    });
    const session = {
      id: "thread-1",
      title: "Watch session",
      updatedAt: 1_787_900_020_000,
      status: "notLoaded" as const,
      ownedByWear: false,
      canAcceptDirectInput: false,
    };

    await internals.rememberRecentTerminals(session);
    await internals.emitRecentTerminals(session, 1_787_899_900_000);
    includeNew = true;
    await internals.emitRecentTerminals(session, 1_787_900_010_000);

    expect(events).toEqual(["turn:thread-1:turn-new:completed"]);
  });

  it("suppresses foreign internal cancellation task ids instead of alerting the Watch", async () => {
    const events: Array<{ kind: string; detail: string }> = [];
    const target = new AppServerClient(new Set(), async (event) => {
      events.push({ kind: event.kind, detail: event.detail });
    }, async () => {});
    const internals = target as unknown as ClientInternals;
    internals.request = vi.fn((method: string) => {
      if (method !== "thread/turns/list") return Promise.reject(new Error(`Unexpected method ${method}`));
      return Promise.resolve({
        data: [{
          id: "turn-cancelled",
          status: "failed",
          completedAt: 1_787_900_020,
          error: { message: "bs1 was cancelled" },
        }],
        nextCursor: null,
        backwardsCursor: null,
      });
    });

    await internals.emitRecentTerminals({
      id: "thread-1",
      title: "Foreign session",
      updatedAt: 1_787_900_020_000,
      status: "notLoaded",
      ownedByWear: false,
      canAcceptDirectInput: false,
    }, 1_787_900_000_000);

    expect(events).toEqual([]);
  });

  it("turns a controlled internal cancellation into a generic interrupted result", async () => {
    const events: Array<{ kind: string; detail: string }> = [];
    const target = new AppServerClient(new Set(["thread-1"]), async (event) => {
      events.push({ kind: event.kind, detail: event.detail });
    }, async () => {});
    const internals = target as unknown as ClientInternals;
    internals.controlledThreads.add("thread-1");
    internals.controlledTurnIds.set("thread-1", "turn-cancelled");
    internals.request = vi.fn((method: string) => {
      if (method === "thread/turns/list") {
        return Promise.resolve({
          data: [{
            id: "turn-cancelled",
            status: "failed",
            completedAt: 1_787_900_020,
            error: { message: "bs1 was cancelled" },
          }],
          nextCursor: null,
          backwardsCursor: null,
        });
      }
      if (method === "thread/unsubscribe") return Promise.resolve({ status: "unsubscribed" });
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });

    await internals.emitRecentTerminals({
      id: "thread-1",
      title: "Watch session",
      updatedAt: 1_787_900_020_000,
      status: "idle",
      ownedByWear: true,
      canAcceptDirectInput: true,
    }, 1_787_900_000_000);

    expect(events).toEqual([{
      kind: "terminal.interrupted",
      detail: "Codex cancelled an internal response task. Open the session and retry only if no reply appears.",
    }]);
  });

  it("polling releases only the exact controlled turn after terminal delivery", async () => {
    const order: string[] = [];
    const target = new AppServerClient(new Set(), async (event) => {
      order.push(`terminal:${event.eventId}`);
    }, async () => {});
    const internals = target as unknown as ClientInternals;
    internals.controlledThreads.add("thread-1");
    internals.controlledTurnIds.set("thread-1", "turn-controlled");
    internals.request = vi.fn((method: string) => {
      if (method === "thread/turns/list") {
        return Promise.resolve({
          data: [
            { id: "turn-controlled", status: "completed", completedAt: 1_787_900_020, error: null },
            { id: "turn-older", status: "completed", completedAt: 1_787_900_010, error: null },
          ],
          nextCursor: null,
          backwardsCursor: null,
        });
      }
      if (method === "thread/unsubscribe") {
        order.push("unsubscribe");
        return Promise.resolve({ status: "unsubscribed" });
      }
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });

    await internals.emitRecentTerminals({
      id: "thread-1",
      title: "Watch session",
      updatedAt: 1_787_900_020_000,
      status: "idle",
      ownedByWear: true,
      canAcceptDirectInput: true,
    }, 1_787_900_000_000);

    expect(order).toEqual([
      "terminal:turn:thread-1:turn-older:completed",
      "terminal:turn:thread-1:turn-controlled:completed",
      "unsubscribe",
    ]);
    expect(internals.controlledThreads.has("thread-1")).toBe(false);
    expect(internals.controlledTurnIds.has("thread-1")).toBe(false);
  });
});

describe("AppServerClient terminal detection logging", () => {
  afterEach(() => vi.restoreAllMocks());

  function detectedLines(log: { mock: { calls: unknown[][] } }): Array<Record<string, unknown>> {
    return log.mock.calls
      .map(([line]) => JSON.parse(String(line)) as Record<string, unknown>)
      .filter((entry) => entry.message === "watch.terminal.detected");
  }

  it("logs a notification-detected terminal event once, as metadata only", async () => {
    const log = vi.spyOn(console, "log").mockImplementation(() => {});
    const delivered: string[] = [];
    const target = new AppServerClient(new Set(["thread-1"]), async (event) => {
      delivered.push(event.eventId);
    }, async () => {});
    const internals = target as unknown as ClientInternals;
    internals.request = vi.fn((method: string) => {
      if (method === "thread/read") return Promise.resolve({ thread: { ...thread("idle"), name: "Private chat title" } });
      return Promise.reject(new Error(`Unexpected method ${method}`));
    });
    const notification = { threadId: "thread-1", turn: { id: "turn-1", status: "completed", completedAt: 1_787_900_010, error: null } };

    const before = Date.now();
    await internals.handleNotification("turn/completed", notification);
    await internals.handleNotification("turn/completed", notification);
    const after = Date.now();

    expect(delivered).toEqual(["turn:thread-1:turn-1:completed"]);
    const lines = detectedLines(log);
    expect(lines).toHaveLength(1);
    expect(lines[0]).toMatchObject({
      level: "info",
      message: "watch.terminal.detected",
      eventId: "turn:thread-1:turn-1:completed",
      threadId: "thread-1",
      kind: "terminal.completed",
      source: "notification",
      occurredAt: 1_787_900_010_000,
    });
    expect(lines[0]?.detectedAt).toBeGreaterThanOrEqual(before);
    expect(lines[0]?.detectedAt).toBeLessThanOrEqual(after);
    expect(Object.keys(lines[0] ?? {}).sort()).toEqual(
      ["detectedAt", "eventId", "kind", "level", "message", "occurredAt", "source", "threadId"],
    );
    expect(log.mock.calls.map(([line]) => String(line)).join("\n")).not.toContain("Private chat title");
  });

  it("logs a monitor-detected terminal event with the monitor source", async () => {
    const log = vi.spyOn(console, "log").mockImplementation(() => {});
    const target = client();
    const internals = target as unknown as ClientInternals;
    internals.request = vi.fn(() => Promise.resolve({
      data: [{ id: "turn-desktop", status: "failed", completedAt: 1_787_900_020, error: { message: "Private failure text" } }],
      nextCursor: null,
      backwardsCursor: null,
    }));

    await internals.emitRecentTerminals({
      id: "thread-1",
      title: "Private chat title",
      updatedAt: 1_787_900_020_000,
      status: "notLoaded",
      ownedByWear: false,
      canAcceptDirectInput: false,
    }, 1_787_900_000_000);

    const lines = detectedLines(log);
    expect(lines).toHaveLength(1);
    expect(lines[0]).toMatchObject({
      eventId: "turn:thread-1:turn-desktop:failed",
      threadId: "thread-1",
      kind: "terminal.failed",
      source: "monitor",
      occurredAt: 1_787_900_020_000,
    });
    expect(log.mock.calls.map(([line]) => String(line)).join("\n")).not.toMatch(/Private (failure text|chat title)/u);
  });

  it("does not log detection for a deduplicated event", async () => {
    const log = vi.spyOn(console, "log").mockImplementation(() => {});
    const target = client();
    const internals = target as unknown as ClientInternals;
    internals.request = vi.fn(() => Promise.resolve({
      data: [{ id: "turn-1", status: "completed", completedAt: 1_787_900_020, error: null }],
      nextCursor: null,
      backwardsCursor: null,
    }));
    const session = {
      id: "thread-1", title: "Chat", updatedAt: 1_787_900_020_000, status: "notLoaded" as const,
      ownedByWear: false, canAcceptDirectInput: false,
    };

    await internals.emitRecentTerminals(session, 1_787_900_000_000);
    await internals.emitRecentTerminals(session, 1_787_900_000_000);

    expect(detectedLines(log)).toHaveLength(1);
  });

  it("does not claim detection when delivery to the Watch fails, and retries the event", async () => {
    const log = vi.spyOn(console, "log").mockImplementation(() => {});
    let failNext = true;
    const delivered: string[] = [];
    const target = new AppServerClient(new Set(), async (event) => {
      if (failNext) {
        failNext = false;
        throw new Error("relay unavailable");
      }
      delivered.push(event.eventId);
    }, async () => {});
    const internals = target as unknown as ClientInternals;
    internals.request = vi.fn(() => Promise.resolve({
      data: [{ id: "turn-1", status: "completed", completedAt: 1_787_900_020, error: null }],
      nextCursor: null,
      backwardsCursor: null,
    }));
    const session = {
      id: "thread-1", title: "Chat", updatedAt: 1_787_900_020_000, status: "notLoaded" as const,
      ownedByWear: false, canAcceptDirectInput: false,
    };

    await expect(internals.emitRecentTerminals(session, 1_787_900_000_000)).rejects.toThrow("relay unavailable");
    await internals.emitRecentTerminals(session, 1_787_900_000_000);

    expect(delivered).toEqual(["turn:thread-1:turn-1:completed"]);
    // Detection is logged on each attempt that is not a duplicate: first failed send, then the retry.
    expect(detectedLines(log)).toHaveLength(2);
  });
});

describe("AppServerClient hot-thread terminal fast lane", () => {
  const T0 = 1_787_900_000_000;
  afterEach(() => {
    vi.useRealTimers();
    vi.restoreAllMocks();
  });

  function session(id: string) {
    return {
      id,
      title: `Chat ${id}`,
      updatedAt: T0,
      status: "notLoaded" as const,
      ownedByWear: false,
      canAcceptDirectInput: false,
    };
  }

  // A monitored client over fake time. `finished` lists the threads whose newest
  // turn has completed (desktop-style, outside the bridge's own connection).
  function monitored(threadIds: string[]) {
    vi.useFakeTimers();
    vi.setSystemTime(T0);
    vi.spyOn(console, "log").mockImplementation(() => {});
    const delivered: string[] = [];
    const target = new AppServerClient(new Set(), async (event) => {
      delivered.push(event.eventId);
    }, async () => {});
    const internals = target as unknown as ClientInternals;
    const listed = [...threadIds];
    const finished = new Set<string>();
    const listCalls = { count: 0 };
    const scans = new Map<string, number>();
    internals.listSessions = vi.fn(async () => {
      listCalls.count += 1;
      return listed.map(session);
    });
    // The monitor reads only the newest chats; count those reads the same way.
    internals.recentSessions = internals.listSessions;
    internals.request = vi.fn(async (method: string, params: unknown) => {
      if (method !== "thread/turns/list") throw new Error(`Unexpected method ${method}`);
      const { threadId } = params as { threadId: string };
      scans.set(threadId, (scans.get(threadId) ?? 0) + 1);
      return {
        data: [
          ...(finished.has(threadId)
            ? [{ id: "turn-new", status: "completed", completedAt: T0 / 1_000 + 2, error: null }]
            : []),
          { id: "turn-old", status: "completed", completedAt: T0 / 1_000 - 600, error: null },
        ],
        nextCursor: null,
        backwardsCursor: null,
      };
    });
    const abort = new AbortController();
    const running = target.monitorTerminals(abort.signal);
    return {
      target,
      internals,
      delivered,
      listed,
      finished,
      listCalls,
      scans,
      advance: (ms: number) => vi.advanceTimersByTimeAsync(ms),
      stop: async () => {
        abort.abort();
        await vi.advanceTimersByTimeAsync(0);
        await running;
      },
    };
  }

  it("emits a hot thread's finished turn on the next tick while a cold thread waits for the full scan", async () => {
    const f = monitored(["hot", "cold"]);
    await f.advance(0); // baseline
    expect(f.scans.get("hot")).toBe(1);
    f.target.markHot("hot");
    f.finished.add("hot").add("cold");

    await f.advance(999);
    expect(f.delivered).toEqual([]);
    await f.advance(1); // first one-second tick
    expect(f.delivered).toEqual(["turn:hot:turn-new:completed"]);

    // The cold thread is not looked at again until the five-second full scan.
    await f.advance(3_000); // t = 4 s
    expect(f.delivered).toEqual(["turn:hot:turn-new:completed"]);
    expect(f.scans.get("cold")).toBe(1);
    expect(f.listCalls.count).toBe(1);
    await f.advance(1_000); // t = 5 s: full scan
    expect(f.delivered).toEqual(["turn:hot:turn-new:completed", "turn:cold:turn-new:completed"]);
    expect(f.listCalls.count).toBe(2);
    await f.stop();
  });

  it("never emits the same turn twice, and scans a hot thread once per tick including full-scan ticks", async () => {
    const f = monitored(["hot", "cold"]);
    await f.advance(0);
    f.target.markHot("hot");
    f.finished.add("hot").add("cold");

    await f.advance(5_000);
    // baseline + four hot-lane ticks + one full scan (not a second hot pass on that tick)
    expect(f.scans.get("hot")).toBe(1 + 4 + 1);
    expect(f.scans.get("cold")).toBe(1 + 1);

    await f.advance(20_000);
    expect(f.delivered).toEqual(["turn:hot:turn-new:completed", "turn:cold:turn-new:completed"]);
    expect(new Set(f.delivered).size).toBe(f.delivered.length);
    await f.stop();
  });

  it("does not poll a hot thread that is missing from the last full listing until the next full scan", async () => {
    const f = monitored(["cold"]);
    await f.advance(0);
    f.target.markHot("unlisted");
    f.finished.add("unlisted");

    await f.advance(4_000);
    expect(f.scans.get("unlisted")).toBeUndefined();
    expect(f.delivered).toEqual([]);

    f.listed.push("unlisted");
    await f.advance(1_000); // full scan finds it
    expect(f.delivered).toEqual(["turn:unlisted:turn-new:completed"]);
    // From then on it is a listed hot thread again and rides the one-second lane.
    await f.advance(2_000);
    expect(f.scans.get("unlisted")).toBe(1 + 2);
    await f.stop();
  });

  it("stops the fast lane when a hot entry expires after two minutes", async () => {
    const f = monitored(["hot", "cold"]);
    await f.advance(0);
    f.target.markHot("hot");
    expect(f.internals.hotThreads.get("hot")).toBe(T0 + 120_000);

    await f.advance(119_000);
    expect(f.internals.hotThreads.has("hot")).toBe(true);
    const beforeExpiry = f.scans.get("hot") ?? 0;
    await f.advance(1_000); // 120 s: expired and pruned on this tick
    expect(f.internals.hotThreads.has("hot")).toBe(false);
    // The expiring tick (120 s) is also a full scan, so exactly one more scan happened.
    expect(f.scans.get("hot")).toBe(beforeExpiry + 1);

    // Afterwards only the five-second full scan visits the thread.
    const afterExpiry = f.scans.get("hot") ?? 0;
    await f.advance(10_000);
    expect(f.scans.get("hot")).toBe(afterExpiry + 2);
    await f.stop();
  });

  it("honours a custom hot duration and refreshes an existing entry", async () => {
    const f = monitored(["hot"]);
    await f.advance(0);
    f.target.markHot("hot", 3_000);
    await f.advance(2_000);
    f.target.markHot("hot", 3_000); // extended to t = 5 s
    expect(f.internals.hotThreads.get("hot")).toBe(T0 + 5_000);
    await f.advance(2_000);
    expect(f.internals.hotThreads.has("hot")).toBe(true);
    await f.advance(1_000);
    expect(f.internals.hotThreads.has("hot")).toBe(false);
    await f.stop();
  });

  it("keeps at most 32 hot threads, dropping the oldest", () => {
    const target = client();
    const internals = target as unknown as ClientInternals;
    for (let index = 0; index < 40; index += 1) target.markHot(`thread-${index}`);
    expect(internals.hotThreads.size).toBe(32);
    expect(internals.hotThreads.has("thread-7")).toBe(false);
    expect(internals.hotThreads.has("thread-8")).toBe(true);
    expect(internals.hotThreads.has("thread-39")).toBe(true);
    // Re-marking makes an entry the newest rather than adding a duplicate.
    target.markHot("thread-8");
    target.markHot("thread-40");
    expect(internals.hotThreads.size).toBe(32);
    expect(internals.hotThreads.has("thread-8")).toBe(true);
    expect(internals.hotThreads.has("thread-9")).toBe(false);
  });

  it("leaves bridge-controlled turns to the notification path on hot ticks but still covers them on the full scan", async () => {
    const f = monitored(["controlled", "foreign"]);
    await f.advance(0); // baseline: one scan each
    f.target.markHot("controlled");
    f.target.markHot("foreign");
    f.internals.controlledTurnIds.set("controlled", "turn-running");

    await f.advance(4_000); // four hot ticks, no full scan yet
    expect(f.scans.get("controlled")).toBe(1);
    expect(f.scans.get("foreign")).toBe(1 + 4);

    await f.advance(1_000); // full scan at 5 s covers both
    expect(f.scans.get("controlled")).toBe(1 + 1);
    expect(f.scans.get("foreign")).toBe(1 + 4 + 1);

    // Once the bridge no longer controls the thread, the hot lane picks it up again.
    f.internals.controlledTurnIds.delete("controlled");
    await f.advance(2_000);
    expect(f.scans.get("controlled")).toBe(1 + 1 + 2);
    expect(f.scans.get("foreign")).toBe(1 + 4 + 1 + 2);
    await f.stop();
  });

  it("keeps the monitor alive when a hot-lane scan fails", async () => {
    const error = vi.spyOn(console, "error").mockImplementation(() => {});
    const f = monitored(["hot"]);
    await f.advance(0);
    f.target.markHot("hot");
    const request = f.internals.request;
    let fail = true;
    f.internals.request = vi.fn(async (method: string, params: unknown) => {
      if (fail) {
        fail = false;
        throw new Error("app server busy");
      }
      return request(method, params);
    });
    f.finished.add("hot");

    await f.advance(1_000); // fails
    expect(f.delivered).toEqual([]);
    expect(error).toHaveBeenCalledWith(expect.stringContaining("terminal monitor retrying"));
    await f.advance(1_000); // recovers on the next tick
    expect(f.delivered).toEqual(["turn:hot:turn-new:completed"]);
    await f.stop();
  });
});

describe("displayAgentText", () => {
  const directive = '::inbox-item{title="One word response delivered" summary="Acknowledged your test message with one word."}';

  it("removes the automation directive line", () => {
    expect(displayAgentText(`Acknowledged\n${directive}`)).toBe("Acknowledged");
    expect(displayAgentText(`A\n\n${directive}\n\n\nB`)).toBe("A\n\nB");
  });

  it("shows the summary of a directive-only reply", () => {
    expect(displayAgentText(directive)).toBe("One word response delivered: Acknowledged your test message with one word.");
    expect(displayAgentText('::inbox-item{summary="Only summary"}')).toBe("Only summary");
    expect(displayAgentText('::inbox-item{title="Only title"}')).toBe("Only title");
    expect(displayAgentText('::inbox-item{title="Same" summary="Same"}')).toBe("Same");
  });

  it("keeps directives inside code fences", () => {
    const text = `Example:\n\`\`\`\n${directive}\n\`\`\`\n${directive}`;
    expect(displayAgentText(text)).toBe(`Example:\n\`\`\`\n${directive}\n\`\`\``);
  });

  it("removes unknown directives and handles escaped quotes", () => {
    expect(displayAgentText('Hi\n::other-thing{a="1"}')).toBe("Hi");
    expect(displayAgentText('::inbox-item{title="Say \\"hi\\"" summary="Done"}')).toBe('Say "hi": Done');
    expect(displayAgentText('::unknown{a="1"}')).toBe('::unknown{a="1"}');
  });

  it("leaves text without directives unchanged", () => {
    expect(displayAgentText("  plain\n\n\ntext ::x{y}  ")).toBe("  plain\n\n\ntext ::x{y}  ");
    expect(displayAgentText("")).toBe("");
  });

  it("materializes messages and paragraphs without directives, leaving user text alone", () => {
    const snapshot = materializeChat({
      threadId: "t1", title: "T", status: "idle",
      messages: [
        { id: "u", turnId: "x", role: "user", kind: "message", text: directive, phase: "unknown" },
        { id: "a", turnId: "x", role: "assistant", kind: "message", text: `Acknowledged\n\n${directive}`, phase: "final_answer" },
      ],
    } as unknown as Parameters<typeof materializeChat>[0]);
    expect(snapshot.messages[1]?.text).toBe("Acknowledged");
    expect(snapshot.messages[0]?.text).toBe(directive);
    expect(snapshot.paragraphs.map((p) => p.text)).toEqual(["Acknowledged"]);
    expect(JSON.stringify(snapshot.paragraphs)).not.toContain("::inbox-item");
  });
});

describe("progress survives compact history refresh",()=>{
 it("hydrates live progress on reopening and refreshes it without a final answer",async()=>{
  const target=client(),i=target as unknown as ClientInternals;
  let text="Working on the queue";
  i.request=vi.fn((method:string)=>{
   if(method==="thread/read")return Promise.resolve({thread:thread("active")});
   if(method==="thread/turns/list")return Promise.resolve({data:[{id:"turn-1",status:"inProgress",items:[
    {id:"ask",type:"userMessage",content:[{type:"text",text:"Status?"}]}]}],nextCursor:null});
   if(method==="thread/items/list")return Promise.resolve({data:[
    {turnId:"turn-1",item:{id:"progress",type:"agentMessage",phase:"commentary",text}},
    {turnId:"other",item:{id:"foreign",type:"agentMessage",phase:"commentary",text:"Wrong turn"}},
    {turnId:"turn-1",item:{id:"steering",type:"userMessage",content:[{type:"text",text:"Another detail"}]}}]});
   return Promise.reject(new Error(`Unsupported fixture ${method}`));
  });
  expect((await target.chatSnapshot("thread-1",true)).messages.map(m=>m.text)).toEqual(["Status?","Another detail",text]);
  text="Working on the queue; found the backlog";
  expect((await target.chatSnapshot("thread-1",true)).messages.map(m=>m.text)).toEqual(["Status?","Another detail",text]);
 });

 it("keeps streamed commentary through sparse polls and before the final answer",async()=>{
  const target=client(),i=target as unknown as ClientInternals;
  let items:unknown[]=[{id:"progress",type:"agentMessage",phase:"commentary",text:"Inspecting Chrome"}];
  let status="inProgress";
  i.request=vi.fn((method:string)=>{
   if(method==="thread/read")return Promise.resolve({thread:thread("active")});
   if(method==="thread/turns/list")return Promise.resolve({data:[{id:"turn-1",status,items}],nextCursor:null});
   return Promise.reject(new Error(`Unsupported fixture ${method}`));
  });
  await target.chatSnapshot("thread-1");
  await i.handleNotification("item/agentMessage/delta",{threadId:"thread-1",turnId:"turn-1",itemId:"progress",delta:" now"});
  expect((await target.chatSnapshot("thread-1",true)).messages.some(m=>m.text==="Inspecting Chrome now")).toBe(true);
  items=[];
  for(let n=0;n<2;n++)expect((await target.chatSnapshot("thread-1",true)).messages.some(m=>m.text==="Inspecting Chrome now")).toBe(true);
  status="completed";items=[{id:"answer",type:"agentMessage",phase:"final_answer",text:"Done"}];
  expect((await target.chatSnapshot("thread-1",true)).messages.map(m=>m.text)).toEqual(["Inspecting Chrome now","Done"]);
  items=[{id:"progress",type:"agentMessage",phase:"final_answer",text:"Canonical final"}];
  expect((await target.chatSnapshot("thread-1",true)).messages.map(m=>m.text)).toEqual(["Canonical final"]);
 });

 it("marks a message Codex started as the answer, for reading aloud while it streams, without changing its phase",async()=>{
  const target=client(),i=target as unknown as ClientInternals;
  let items:unknown[]=[];
  i.request=vi.fn((method:string)=>{
   if(method==="thread/read")return Promise.resolve({thread:thread("active")});
   if(method==="thread/turns/list")return Promise.resolve({data:[{id:"turn-1",status:"inProgress",items}],nextCursor:null});
   return Promise.reject(new Error(`Unsupported fixture ${method}`));
  });
  await target.chatSnapshot("thread-1");
  await i.handleNotification("item/started",{threadId:"thread-1",turnId:"turn-1",startedAtMs:1,item:{id:"note",type:"agentMessage",phase:"commentary",text:""}});
  await i.handleNotification("item/agentMessage/delta",{threadId:"thread-1",turnId:"turn-1",itemId:"note",delta:"Checking the logs."});
  await i.handleNotification("item/started",{threadId:"thread-1",turnId:"turn-1",startedAtMs:2,item:{id:"answer",type:"agentMessage",phase:"final_answer",text:""}});
  await i.handleNotification("item/agentMessage/delta",{threadId:"thread-1",turnId:"turn-1",itemId:"answer",delta:"The bridge restarted twice. "});
  await i.handleNotification("item/agentMessage/delta",{threadId:"thread-1",turnId:"turn-1",itemId:"answer",delta:"Both times"});
  const live=(await target.chatSnapshot("thread-1",true)).messages;
  const answer=live.find(m=>m.id==="answer")!, note=live.find(m=>m.id==="note")!;
  expect(answer.text).toBe("The bridge restarted twice. Both times");
  expect(answer.liveAnswer).toBe(true);
  expect(answer.phase).toBe("unknown");
  expect(note.liveAnswer).toBeUndefined();
  // A poll mid-turn keeps the streamed answer text and its mark.
  items=[{id:"answer",type:"agentMessage",text:"The bridge"}];
  const polled=(await target.chatSnapshot("thread-1",true)).messages.find(m=>m.id==="answer")!;
  expect(polled.text).toBe("The bridge restarted twice. Both times");
 });

 it("recovers the progress of a turn that stopped without a final answer and says it stopped",async()=>{
  for(const status of ["interrupted","failed"] as const){
   const target=client(),i=target as unknown as ClientInternals;
   const reads:string[]=[];
   i.request=vi.fn((method:string)=>{
    reads.push(method);
    if(method==="thread/read")return Promise.resolve({thread:thread("idle")});
    if(method==="thread/turns/list")return Promise.resolve({data:[{id:"turn-2",status,completedAt:1,items:[
     {id:"ask",type:"userMessage",content:[{type:"text",text:"Play the next episode"}]}]}],nextCursor:null});
    if(method==="thread/items/list")return Promise.resolve({data:[
     {turnId:"turn-2",item:{id:"tool",type:"commandExecution"}},
     {turnId:"turn-2",item:{id:"progress",type:"agentMessage",phase:"commentary",text:"I'll tap Play in the selected window."}}]});
    return Promise.reject(new Error(`Unsupported fixture ${method}`));
   });
   const texts=(await target.chatSnapshot("thread-1",true)).messages.map(m=>m.text);
   expect(texts[0]).toBe("Play the next episode");
   expect(texts[1]).toBe("I'll tap Play in the selected window.");
   expect(texts[2]).toMatch(status==="failed"?/failed before a final answer/:/Stopped before a final answer/);
   // A stopped turn no longer changes: its progress is read once, not on every refresh.
   await target.chatSnapshot("thread-1",true);
   expect(reads.filter(m=>m==="thread/items/list")).toHaveLength(1);
  }
 });

 it("reads nothing extra for a turn that ended with a final answer",async()=>{
  const target=client(),i=target as unknown as ClientInternals;
  const reads:string[]=[];
  i.request=vi.fn((method:string)=>{
   reads.push(method);
   if(method==="thread/read")return Promise.resolve({thread:thread("idle")});
   if(method==="thread/turns/list")return Promise.resolve({data:[{id:"turn-1",status:"completed",completedAt:1,items:[
    {id:"ask",type:"userMessage",content:[{type:"text",text:"Status?"}]},
    {id:"answer",type:"agentMessage",phase:"final_answer",text:"All green."}]}],nextCursor:null});
   return Promise.reject(new Error(`Unsupported fixture ${method}`));
  });
  expect((await target.chatSnapshot("thread-1",true)).messages.map(m=>m.text)).toEqual(["Status?","All green."]);
  expect(reads).not.toContain("thread/items/list");
 });
});


describe("expanded native history",()=>{
 it("returns older summary turns beyond the former six-turn window with latest roles intact",async()=>{
  const target=client(),internals=target as unknown as ClientInternals;
  const history = Array.from({length:40},(_,i)=>{
   const n=39-i;return {id:`turn-${n}`,status:"completed",items:[
    {id:`user-${n}`,type:"userMessage",content:[{type:"text",text:`Prompt ${n}`}]},
    {id:`assistant-${n}`,type:"agentMessage",phase:"final_answer",text:`Reply ${n}`}]};
  });
  const requests: string[] = [];
  internals.request=vi.fn((method:string, params:unknown)=>{
   if(method==="thread/read")return Promise.resolve({thread:thread("idle")});
   if(method==="thread/turns/list"){
    const {cursor,limit,itemsView,sortDirection} = params as {cursor?:string;limit:number;itemsView:string;sortDirection:string};
    expect(limit).toBe(5);
    expect(itemsView).toBe("summary");
    expect(sortDirection).toBe("desc");
    requests.push(cursor ?? "start");
    const offset = cursor ? Number(cursor) : 0;
    const end = Math.min(offset + limit, history.length);
    return Promise.resolve({data:history.slice(offset,end),nextCursor:end<history.length?String(end):null});
   }
   return Promise.reject(new Error(`Unexpected ${method}`));
  });
  const snapshot=await target.chatSnapshot("thread-1",true);
  expect(requests).toEqual(["start","5","10","15","20","25","30","35"]);
  expect(snapshot.messages).toHaveLength(80);
  expect(snapshot.messages[0]).toMatchObject({id:"user-0",text:"Prompt 0",role:"user"});
  expect(snapshot.messages.at(-1)).toMatchObject({id:"assistant-39",text:"Reply 39",role:"assistant"});
 });
});
