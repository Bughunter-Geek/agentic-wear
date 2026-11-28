import { describe, expect, it } from "vitest";
import { LiveApprovalView } from "../src/live-approval-view.js";
import type { ChatMessage, ChatSnapshot } from "../src/app-server-client.js";

const permission = (extra: Partial<ChatMessage> = {}): ChatMessage => ({
  id: "message", turnId: "turn", role: "assistant", kind: "permission", text: "Exact tool and parameters",
  phase: "unknown", approvalId: "opaque-token", canControl: true, resolved: false, approvalState: "pending", ...extra,
});
const snapshot = (...messages: ChatMessage[]): ChatSnapshot => ({ threadId: "task", title: "Task", status: "active", messages, paragraphs: [] });

describe("voice approval presentation", () => {
  it("preserves conversation scope for the in-call native card", () => {
    expect(new LiveApprovalView().project("call", snapshot(permission({ approvalScope: "conversation" })), 1)).toMatchObject({ approvalScope: "conversation", canControl: true });
  });
  it("uses only a pending native approval token and preserves the exact detail", () => {
    const view = new LiveApprovalView();
    expect(view.project("call", snapshot(permission()), 1)).toEqual({ version: 1, kind: "live.task", callId: "call", phase: "approval",
      detail: "Permission requested", approvalId: "opaque-token", approvalDetail: "Exact tool and parameters", canControl: true });
    expect(view.project("call", snapshot(permission()), 2)).toBeNull();
    expect(view.project("call", snapshot(permission()), 3, true)?.canControl).toBe(true);
  });
  it.each(["decisionSent", "uncertain", "unavailable", "expired", "requestResolved"] as const)("disables %s even if a stale flag still says controllable", state => {
    expect(new LiveApprovalView().project("call", snapshot(permission({ approvalState: state })), 1)?.canControl).toBe(false);
  });
  it("never infers authority from prose, missing state, native app-access or missing identity", () => {
    for (const message of [permission({ canControl: false }), permission({ approvalState: undefined }), permission({ approvalId: null }),
      permission({ kind: "message", text: "Allow inspect?" })]) {
      expect(new LiveApprovalView().project("call", snapshot(message), 1)?.canControl ?? false).toBe(false);
    }
  });
  it("clears resolved or disappeared cards without asserting an approved decision", () => {
    for (const next of [snapshot(), snapshot(permission({ resolved: true }))]) {
      const view = new LiveApprovalView(); view.project("call", snapshot(permission()), 1);
      const cleared = view.project("call", next, 2);
      expect(cleared).toMatchObject({ phase: "interrupted", canControl: false });
      expect(cleared?.approvalId).toBeUndefined();
      expect(cleared?.detail).not.toMatch(/approved|granted|succeeded/i);
      expect(view.project("call", next, 3)).toBeNull();
      expect(view.project("call", next, 4, true)?.canControl).toBe(false);
    }
  });
  it("ignores older in-flight snapshots and never clears a newer permission with them", () => {
    const view = new LiveApprovalView();
    view.project("call", snapshot(permission({ approvalId: "new" })), 3);
    expect(view.project("call", snapshot(), 2, true)).toBeNull();
    expect(view.project("call", snapshot(permission()), 1, true)).toBeNull();
  });
  it("keeps calls isolated and resends pending state for a new connection", () => {
    const view = new LiveApprovalView();
    view.project("old", snapshot(permission()), 1);
    expect(view.project("new", snapshot(), 2)).toBeNull();
    view.forget("old");
    expect(view.project("old", snapshot(permission()), 3)?.approvalId).toBe("opaque-token");
  });
});

import { vi } from "vitest";
import { BridgeService } from "../src/bridge-service.js";

function bridgeFixture(read: () => Promise<ChatSnapshot>) {
  const service = Object.create(BridgeService.prototype) as Record<string, unknown>;
  let current = "call";
  const send = vi.fn(async (_payload: Record<string, unknown>) => {});
  Object.assign(service, { liveCallThreadsInstance: new Map([["call", "task"]]), liveVoice: { owns: (id: string) => current === id },
    appServer: { sharedServerEnabled: false, chatSnapshot: read }, cloudTextRoute: async () => null,
    cloudTerminalAt: new Map(), cloudInlineLastAt: new Map(),
    turnTimingInstance: { markThread: () => {} }, send });
  return { service, send, end: () => { current = "ended"; },
    refresh: (id = "task") => (service.sendChatSnapshot as (id: string) => Promise<void>).call(service, id) };
}

describe("bridge voice approval routing", () => {
  it("projects only the current call's matching thread and sends no approval decision", async () => {
    const fixture = bridgeFixture(async () => snapshot(permission()));
    await fixture.refresh("other");
    expect(fixture.send.mock.calls.flat()).not.toContainEqual(expect.objectContaining({ kind: "live.task" }));
    await fixture.refresh();
    expect(fixture.send).toHaveBeenCalledWith(expect.objectContaining({ kind: "live.task", callId: "call", approvalId: "opaque-token", canControl: true }));
  });
  it("drops a snapshot if the call ended while its read was pending", async () => {
    let complete!: (value: ChatSnapshot) => void;
    const fixture = bridgeFixture(() => new Promise(resolve => { complete = resolve; }));
    const pending = fixture.refresh(); await Promise.resolve();
    fixture.end(); complete(snapshot(permission())); await pending;
    expect(fixture.send.mock.calls.flat()).not.toContainEqual(expect.objectContaining({ kind: "live.task" }));
  });
  it("does not re-enable a stale pending view after a newer disabled snapshot", async () => {
    let complete!: (value: ChatSnapshot) => void;
    let reads = 0;
    const fixture = bridgeFixture(() => ++reads === 1 ? new Promise(resolve => { complete = resolve; })
      : Promise.resolve(snapshot(permission({ approvalState: "uncertain", canControl: false }))));
    const pending = fixture.refresh(); await Promise.resolve();
    await fixture.refresh(); complete(snapshot(permission())); await pending;
    const views = fixture.send.mock.calls.flat().filter(value => (value as { kind: string }).kind === "live.task");
    expect(views).toHaveLength(1);
    expect(views[0]).toMatchObject({ canControl: false });
  });
});
