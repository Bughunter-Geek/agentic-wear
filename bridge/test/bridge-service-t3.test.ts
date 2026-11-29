import { describe, expect, it, vi } from "vitest";
import { BridgeService, publicRequestError } from "../src/bridge-service.js";
import { T3DeliveryUncertainError, T3RequestError, T3UnavailableError } from "../src/t3-source.js";

type Service = Record<string, unknown>;

function service(t3: Record<string, unknown>, extra: Record<string, unknown> = {}) {
  const send = vi.fn().mockResolvedValue(undefined);
  const submitTurn = vi.fn();
  const storePendingTurn = vi.fn();
  const instance = Object.create(BridgeService.prototype) as Service;
  Object.assign(instance, {
    t3, send, storePendingTurn, appServer: { submitTurn }, config: { defaultCwd: "/work/main" },
    keepChatWatched: vi.fn(), runBackgroundRefresh: vi.fn(), sendSessions: vi.fn().mockResolvedValue(undefined),
    sendChatSnapshot: vi.fn().mockResolvedValue(undefined), ...extra,
  });
  const handle = (payload: unknown) => (instance.handleWatchPayload as (p: unknown) => Promise<void>).call(instance, payload);
  return { instance, send, submitTurn, storePendingTurn, handle };
}

const submit = (overrides: Record<string, unknown> = {}) => ({
  version: 1, kind: "turn.submit", requestId: "req-1", threadId: "t3:abc", text: "Please continue", model: null, effort: "medium",
  followUpAction: "default", ...overrides,
});

describe("T3 snapshot freshness", () => {
  it("records the fingerprint sampled before reading, so a change during the read is pushed by the next poll", async () => {
    // A step finishes while the snapshot is being read: T3's fingerprint moves on during the read.
    let current = "before-read";
    const t3 = {
      owns: () => true,
      fingerprint: vi.fn(async () => current),
      chatSnapshot: vi.fn(async () => { current = "changed-during-read";
        return { threadId: "t3:abc", title: "T", status: "active", messages: [], paragraphs: [], activitySteps: [] }; }),
    };
    const { instance } = service(t3, {
      watchedThreadId: "t3:abc", watchExpiresAt: Date.now() + 60_000, watchedT3Commands: false, t3Fingerprint: null,
      cloudInlineLastAt: new Map(), cloudInlineTimers: new Map(), cloudTerminalAt: new Map(),
      sendChatSnapshot: (BridgeService.prototype as unknown as Record<string, unknown>).sendChatSnapshot,
    });
    await (instance.sendChatSnapshot as (id: string, requestId?: string) => Promise<void>).call(instance, "t3:abc", "req");
    expect(t3.fingerprint).toHaveBeenCalledTimes(1);
    expect(instance.t3Fingerprint).toBe("before-read");
  });
});

describe("T3 Code replies through the bridge", () => {
  it("queues a reply on an existing T3 chat when followUpAction is queue and never touches Codex", async () => {
    const t3 = { owns: () => true, send: vi.fn().mockResolvedValue({ queued: true, steered: false }) };
    const { handle, send, submitTurn, instance } = service(t3);
    await handle(submit({ followUpAction: "queue" }));
    expect(t3.send).toHaveBeenCalledWith("t3:abc", "Please continue", { steer: false });
    expect(submitTurn).not.toHaveBeenCalled();
    expect(send).toHaveBeenCalledWith(expect.objectContaining({ kind: "turn.accepted", requestId: "req-1", threadId: "t3:abc", state: "running",
      selectionApplied: false, message: "Queued in T3 Code as the next turn." }));
    expect(instance.keepChatWatched).toHaveBeenCalledWith("t3:abc");
  });

  it("steers an active T3 chat when followUpAction is steer or default", async () => {
    const t3 = { owns: () => true, send: vi.fn().mockResolvedValue({ queued: false, steered: true }) };
    const { handle, send, submitTurn } = service(t3);
    await handle(submit({ followUpAction: "steer" }));
    expect(t3.send).toHaveBeenCalledWith("t3:abc", "Please continue", { steer: true });
    expect(submitTurn).not.toHaveBeenCalled();
    expect(send).toHaveBeenCalledWith(expect.objectContaining({ kind: "turn.accepted", requestId: "req-1", threadId: "t3:abc", state: "running",
      selectionApplied: false, message: "Steered active turn in T3 Code." }));
  });

  it("starts a new T3 chat with the chosen model", async () => {
    const t3 = { start: vi.fn().mockResolvedValue("t3:new-1") };
    const { handle, send } = service(t3);
    await handle(submit({ threadId: null, t3Selection: { instanceId: "claudeAgent", model: "claude-opus-5-5" } }));
    expect(t3.start).toHaveBeenCalledWith({ instanceId: "claudeAgent", model: "claude-opus-5-5", effort: "medium" }, "Please continue");
    expect(send).toHaveBeenCalledWith(expect.objectContaining({ kind: "turn.accepted", threadId: "t3:new-1", selectionApplied: true,
      requestedSelection: { model: "claude-opus-5-5", effort: "medium" } }));
  });

  it("switches an existing T3 chat's model when t3Selection is provided, and refuses a Codex model on a T3 chat", async () => {
    const t3 = { configure: vi.fn().mockResolvedValue(undefined), send: vi.fn().mockResolvedValue({ queued: false, steered: true }) };
    const { handle, send } = service(t3);
    await handle(submit({ model: "gpt-6" }));
    expect(t3.send).not.toHaveBeenCalled();
    await handle(submit({ requestId: "req-2", t3Selection: { instanceId: "codex", model: "gpt-6" } }));
    expect(t3.configure).toHaveBeenCalledWith("t3:abc", { instanceId: "codex", model: "gpt-6", effort: "medium" });
    expect(t3.send).toHaveBeenCalledWith("t3:abc", "Please continue", { steer: true });
    const errors = send.mock.calls.map(call => call[0]).filter(item => item.kind === "turn.error");
    expect(errors).toHaveLength(1);
    expect(errors[0].message).toContain("Use the T3 Code model picker");
    expect(send).toHaveBeenCalledWith(expect.objectContaining({
      kind: "turn.accepted",
      requestId: "req-2",
      threadId: "t3:abc",
      selectionApplied: true,
      requestedSelection: { model: "gpt-6", effort: "medium" },
    }));
  });

  it("refuses a T3 model for a chat that is not a T3 chat", async () => {
    const t3 = { send: vi.fn(), start: vi.fn() };
    const { handle, send, submitTurn } = service(t3);
    await handle(submit({ requestId: "req-2", threadId: "codex-thread", t3Selection: { instanceId: "codex", model: "gpt-6" } }));
    expect(t3.send).not.toHaveBeenCalled();
    expect(t3.start).not.toHaveBeenCalled();
    expect(submitTurn).not.toHaveBeenCalled();
    expect(send.mock.calls.map(call => call[0].message)).toEqual([
      expect.stringContaining("only be chosen for a T3 chat")]);
  });

  it("starts an ordinary Codex chat when no T3 model is chosen", async () => {
    const t3 = { start: vi.fn() };
    const { handle, submitTurn } = service(t3);
    submitTurn.mockRejectedValue(new Error("codex path reached"));
    await handle(submit({ threadId: null }));
    expect(submitTurn).toHaveBeenCalledTimes(1);
    expect(t3.start).not.toHaveBeenCalled();
  });

  it("keeps an unconfirmed send unconfirmed and never queues a retry", async () => {
    const t3 = { send: vi.fn().mockRejectedValue(new T3DeliveryUncertainError("T3 Code did not confirm the message in time.")) };
    const { handle, send, storePendingTurn } = service(t3);
    await handle(submit());
    expect(t3.send).toHaveBeenCalledTimes(1);
    expect(storePendingTurn).not.toHaveBeenCalled();
    expect(send).toHaveBeenCalledWith(expect.objectContaining({ kind: "turn.error", deliveryUncertain: true, message: "T3 Code did not confirm the message in time." }));
  });

  it("does not turn a T3 refusal into a stored Codex retry, even when it mentions a timeout", async () => {
    const t3 = { send: vi.fn().mockRejectedValue(new T3RequestError("T3 Code did not accept the message (timed out waiting). Nothing was sent; your draft is kept.")) };
    const { handle, send, storePendingTurn } = service(t3);
    await handle(submit());
    expect(storePendingTurn).not.toHaveBeenCalled();
    expect(send).toHaveBeenCalledWith(expect.objectContaining({ kind: "turn.error", message: expect.stringContaining("Nothing was sent; your draft is kept.") }));
    expect(send).not.toHaveBeenCalledWith(expect.objectContaining({ kind: "turn.accepted" }));
  });

  it("keeps calls and approvals out of T3 chats", async () => {
    const { handle, send } = service({});
    await handle({ version: 1, kind: "approval.respond", requestId: "a-1", threadId: "t3:abc", approvalId: "x", decision: "accept" });
    expect(send).toHaveBeenCalledWith(expect.objectContaining({ kind: "approval.error", message: expect.stringContaining("not bound to the paired T3 chat") }));
  });

  it("sends an Input requested answer to the paired T3 card and reports a kept or sent answer", async () => {
    const answer = (questionItemId: string) => ({ version: 1, kind: "question.answer", requestId: "q-1", threadId: "t3:abc", questionItemId,
      questionIndex: 0, answer: "No, not now" });
    const answerUserInput = vi.fn().mockResolvedValueOnce({ state: "saved", remaining: 2 }).mockResolvedValueOnce({ state: "accepted" })
      .mockResolvedValueOnce({ state: "uncertain" });
    const { handle, send, submitTurn, instance } = service({ answerUserInput }, { config: { pairId: "pair", watchPublicKey: "key" } });
    await handle(answer("t3-input:abc"));
    expect(answerUserInput).toHaveBeenCalledWith("t3:abc", "t3-input:abc", "No, not now", JSON.stringify(["pair", "key"]), "q-1");
    expect(send).toHaveBeenLastCalledWith(expect.objectContaining({ kind: "turn.accepted", requestId: "q-1", state: "accepted",
      message: "Answer kept. 2 more questions to answer before it goes to T3." }));
    await handle(answer("t3-input:abc"));
    expect(send).toHaveBeenLastCalledWith(expect.objectContaining({ kind: "turn.accepted", state: "running", message: "Your answer reached T3 Code." }));
    await handle(answer("t3-input:abc"));
    expect(send).toHaveBeenLastCalledWith(expect.objectContaining({ message: expect.stringContaining("it will not be sent again") }));
    expect(submitTurn).not.toHaveBeenCalled();
    expect(instance.sendChatSnapshot).toHaveBeenCalledWith("t3:abc");
  });

  it("refuses an Input requested answer without a paired Watch or outside a T3 chat", async () => {
    const answerUserInput = vi.fn();
    const { handle, send } = service({ answerUserInput }, { config: {} });
    await handle({ version: 1, kind: "question.answer", requestId: "q-2", threadId: "t3:abc", questionItemId: "t3-input:abc", questionIndex: 0, answer: "Yes" });
    expect(answerUserInput).not.toHaveBeenCalled();
    expect(send).toHaveBeenCalledWith(expect.objectContaining({ message: expect.stringContaining("not bound to the paired T3 chat") }));
    // Any other question answer in a T3 chat stays refused, as before.
    await handle({ version: 1, kind: "question.answer", requestId: "q-3", threadId: "t3:abc", questionItemId: "item-1", questionIndex: 0, answer: "Yes" });
    expect(send).toHaveBeenLastCalledWith(expect.objectContaining({ message: expect.stringContaining("Calls and unsupported requests stay in T3 Code") }));
  });

  it("shows T3 messages as written, not as Codex advice", () => {
    expect(publicRequestError(new T3RequestError("This T3 chat is no longer available."), "turn.submit")).toBe("This T3 chat is no longer available.");
    expect(publicRequestError(new T3UnavailableError("T3 Code data was not found on this Mac."), "chat.watch")).toBe("T3 Code data was not found on this Mac.");
  });
});

describe("T3 Code in the chat list", () => {
  const codexChat = { id: "codex-1", title: "Codex chat", updatedAt: 5, status: "idle", ownedByWear: false, canAcceptDirectInput: true, watchReady: true };
  const t3Chat = { id: "t3:abc", title: "T3 chat", updatedAt: 9, status: "idle", ownedByWear: false, canAcceptDirectInput: true, watchReady: true,
    source: "t3", t3: { instanceId: "claudeAgent", provider: "Claude", model: "claude-opus-5-5", modelLabel: "Claude Opus 5.5", project: "Main" } };
  const catalog = { providers: [{ instanceId: "claudeAgent", label: "Claude", models: [{ model: "claude-opus-5-5", label: "Claude Opus 5.5" }] }], project: { id: "p1", title: "Main" } };

  function listing(t3: Record<string, unknown>) {
    return service(t3, {
      appServer: { cachedSessions: () => null, listSessions: vi.fn().mockResolvedValue([codexChat]), listModels: vi.fn().mockResolvedValue([]) },
      fastModeAdvertisement: vi.fn().mockResolvedValue({ protocolVersion: 1, supported: false, eligible: false, defaultModel: null }),
      cloudTextSession: undefined, cloudTextProof: undefined, desktopCloud: { owns: () => false, sessions: () => [] },
      recoveryPicker: undefined, sendSessions: BridgeService.prototype["sendSessions" as keyof BridgeService],
    });
  }
  const sendSessions = (instance: Service) => (instance.sendSessions as () => Promise<void>).call(instance);

  it("adds T3 chats and the model catalog next to Codex chats", async () => {
    const { instance, send } = listing({ sessions: vi.fn().mockResolvedValue([t3Chat]), catalog: vi.fn().mockResolvedValue(catalog) });
    await sendSessions(instance);
    const snapshot = send.mock.calls[0]![0];
    expect(snapshot.kind).toBe("sessions.snapshot");
    expect(snapshot.sessions.map((item: { id: string }) => item.id)).toEqual(["t3:abc", "codex-1"]);
    expect(snapshot.t3Catalog).toEqual({ ...catalog, captureSelection: true });
    expect(snapshot.t3Problem).toBeUndefined();
  });

  it("still lists Codex chats and says why when T3 cannot be read", async () => {
    const t3 = { sessions: vi.fn().mockRejectedValue(new T3UnavailableError("T3 Code changed its data layout; update Agentic Wear to read T3 chats.")), catalog: vi.fn() };
    const { instance, send } = listing(t3);
    await sendSessions(instance);
    const snapshot = send.mock.calls[0]![0];
    expect(snapshot.sessions.map((item: { id: string }) => item.id)).toEqual(["codex-1"]);
    expect(snapshot.t3Problem).toContain("changed its data layout");
    expect(snapshot.t3Catalog).toBeUndefined();
  });

  it("stays quiet when T3 Code is simply not installed", async () => {
    const t3 = { sessions: vi.fn().mockRejectedValue(new T3UnavailableError("T3 Code data was not found on this Mac.")), catalog: vi.fn() };
    const { instance, send } = listing(t3);
    await sendSessions(instance);
    expect(send.mock.calls[0]![0].t3Problem).toBeUndefined();
    expect(send.mock.calls[0]![0].sessions).toHaveLength(1);
  });
});

describe("Permission-only Watch action",()=>{
  it("returns a fresh snapshot without submitting a prompt",async()=>{
    const t3={setPermissionMode:vi.fn().mockResolvedValue(undefined),send:vi.fn()};
    const {handle,instance,submitTurn}=service(t3);
    await handle({version:1,kind:"t3.permissions.set",requestId:"permission",threadId:"t3:abc",instanceId:"antigravity",runtimeMode:"approval-required",expectedMode:"full-access"});
    expect(t3.setPermissionMode).toHaveBeenCalledWith("t3:abc","antigravity","approval-required","full-access");
    expect(instance.sendChatSnapshot).toHaveBeenCalledWith("t3:abc","permission",true);
    expect(t3.send).not.toHaveBeenCalled();expect(submitTurn).not.toHaveBeenCalled();
  });
});
