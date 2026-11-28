import { afterEach, describe, expect, it, vi } from "vitest";
import { BridgeService } from "../src/bridge-service.js";
import { watchPayloadSchema } from "../src/schemas.js";

type Service = Record<string, unknown>;

const respond = (overrides: Record<string, unknown> = {}) => ({
  version: 1, kind: "approval.respond", requestId: "a-1", threadId: "t3:abc", approvalId: "t3-approval:x", decision: "accept", ...overrides,
});

function service(t3: Record<string, unknown>, extra: Record<string, unknown> = {}) {
  const send = vi.fn().mockResolvedValue(undefined);
  const instance = Object.create(BridgeService.prototype) as Service;
  Object.assign(instance, { t3, send, config: { pairId: "pair", watchPublicKey: "key", defaultCwd: "/w" }, sendChatSnapshot: vi.fn().mockResolvedValue(undefined), ...extra });
  const handle = (payload: unknown) => (instance.handleWatchPayload as (p: unknown) => Promise<void>).call(instance, payload);
  return { send, handle };
}

afterEach(() => vi.restoreAllMocks());

describe("approval.respond wire format", () => {
  it("accepts a session or always grant on an allow, and stays valid without one (older Watches)", () => {
    expect(watchPayloadSchema.safeParse(respond()).success).toBe(true);
    for (const grant of ["session", "always"]) expect(watchPayloadSchema.safeParse(respond({ grant })).success).toBe(true);
  });

  it("rejects an unknown grant, T3's raw decision names, and anything extra", () => {
    for (const grant of ["forever", "once", "", null, 1]) expect(watchPayloadSchema.safeParse(respond({ grant })).success).toBe(false);
    for (const decision of ["acceptForSession", "acceptAlways", "cancel"]) expect(watchPayloadSchema.safeParse(respond({ decision })).success).toBe(false);
    expect(watchPayloadSchema.safeParse(respond({ grant: "session", persist: "always" })).success).toBe(false);
  });
});

describe("approval.respond routing of a remembered grant", () => {
  it("hands a T3 grant to T3 with the paired binding, records the decision, and reports it resolved once T3 accepts it", async () => {
    const t3 = { respondToCommand: vi.fn().mockResolvedValue("accepted") };
    const info = vi.spyOn(console, "info").mockImplementation(() => undefined);
    const { handle, send } = service(t3);
    await handle(respond({ grant: "always" }));
    expect(t3.respondToCommand).toHaveBeenCalledWith("t3:abc", "t3-approval:x", "accept", JSON.stringify(["pair", "key"]), "always");
    const audit = info.mock.calls.map(c => JSON.parse(String(c[0]))).find(e => e.message === "watch.t3_approval.decided");
    expect(audit).toMatchObject({ level: "info", decision: "accept", grant: "always", threadId: "t3:abc" });
    expect(JSON.stringify(audit)).not.toMatch(/command|prompt/i);
    expect(send).toHaveBeenCalledWith(expect.objectContaining({ kind: "approval.resolved" }));
    expect(send).not.toHaveBeenCalledWith(expect.objectContaining({ kind: "approval.uncertain" }));
  });

  it("describes an unconfirmed session grant or plain allow only when the dispatch itself was lost", async () => {
    const t3 = { respondToCommand: vi.fn().mockResolvedValue("uncertain") };
    const info = vi.spyOn(console, "info").mockImplementation(() => undefined);
    const { handle, send } = service(t3);
    await handle(respond({ grant: "session" }));
    expect(send).toHaveBeenLastCalledWith(expect.objectContaining({ message: expect.stringContaining("allow for this session") }));
    await handle(respond({ requestId: "a-2" }));
    expect(t3.respondToCommand).toHaveBeenLastCalledWith("t3:abc", "t3-approval:x", "accept", JSON.stringify(["pair", "key"]), undefined);
    expect(send).toHaveBeenLastCalledWith(expect.objectContaining({ message: expect.stringContaining("T3 command decision attempted once") }));
    expect(info.mock.calls.map(c => JSON.parse(String(c[0]))).filter(e => e.message === "watch.t3_approval.decided").map(e => e.grant)).toEqual(["session", "once"]);
  });

  it("does not record or acknowledge a decision T3 refused", async () => {
    const t3 = { respondToCommand: vi.fn().mockRejectedValue(new Error("refused")) };
    const info = vi.spyOn(console, "info").mockImplementation(() => undefined);
    const { handle, send } = service(t3);
    await handle(respond({ grant: "always" }));
    expect(info.mock.calls.some(c => String(c[0]).includes("watch.t3_approval.decided"))).toBe(false);
    expect(send).not.toHaveBeenCalledWith(expect.objectContaining({ kind: "approval.uncertain" }));
  });

  it.each(["session", "always"])("refuses a %s grant on every approval path that never offered one", async grant => {
    const appServer = { respondToApproval: vi.fn() }, cloudVoiceActions = { owns: vi.fn().mockReturnValue(true), respond: vi.fn() };
    const { handle, send } = service({ respondToCommand: vi.fn() }, { appServer, cloudVoiceActions });
    await handle(respond({ threadId: "codex-thread", approvalId: "tok", grant }));
    expect(appServer.respondToApproval).not.toHaveBeenCalled(); expect(cloudVoiceActions.respond).not.toHaveBeenCalled();
    expect(send).toHaveBeenCalledWith(expect.objectContaining({ kind: "approval.error", message: expect.stringContaining("cannot be remembered") }));
  });

  it("still routes an ordinary non-T3 approval with no grant", async () => {
    const appServer = { respondToApproval: vi.fn().mockResolvedValue("resolved") };
    const { handle, send } = service({}, { appServer });
    await handle(respond({ threadId: "codex-thread", approvalId: "tok" }));
    expect(appServer.respondToApproval).toHaveBeenCalledWith("tok", "accept", "codex-thread", undefined);
    expect(send).toHaveBeenCalledWith(expect.objectContaining({ kind: "approval.resolved" }));
  });
});
