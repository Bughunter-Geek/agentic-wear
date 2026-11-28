import { afterEach, expect, it, vi } from "vitest";
import { BridgeService } from "../src/bridge-service.js";

afterEach(() => vi.restoreAllMocks());
function setup() {
  const service = Object.create(BridgeService.prototype) as {
    refreshCloudInventory: () => void; cloudInventoryTask: Promise<void> | null;
  };
  let sessions: Array<Record<string, unknown>> = [{ id: "fixture", title: "Fixture", status: "idle", updatedAt: 1 }];
  const sendSessions = vi.fn(async () => {});
  Object.assign(service, { controller: new AbortController(), desktopCloud: { sessions: () => sessions },
    lastCloudListState: "", cloudInventoryTask: null, cloudInventoryQueued: false, sendSessions });
  return { service, sendSessions, setSessions: (rows: typeof sessions) => { sessions = rows; },
    update: (at: number) => { sessions = [{ ...sessions[0]!, updatedAt: at }]; } };
}
it("publishes an activity-only change and ignores an unchanged heartbeat", async () => {
  const { service, sendSessions, update } = setup();
  service.refreshCloudInventory(); await service.cloudInventoryTask;
  service.refreshCloudInventory(); expect(sendSessions).toHaveBeenCalledTimes(1);
  update(2); service.refreshCloudInventory(); await service.cloudInventoryTask;
  expect(sendSessions).toHaveBeenCalledTimes(2);
});
it("retries a failed delivery and coalesces updates during an in-flight read", async () => {
  vi.spyOn(console, "error").mockImplementation(() => {});
  const { service, sendSessions, update } = setup();
  sendSessions.mockRejectedValueOnce(new Error("Relay unavailable"));
  service.refreshCloudInventory(); await service.cloudInventoryTask;
  let finish!: () => void;
  sendSessions.mockImplementationOnce(() => new Promise<void>(resolve => { finish = resolve; }));
  service.refreshCloudInventory();
  update(2); service.refreshCloudInventory(); update(3); service.refreshCloudInventory();
  expect(sendSessions).toHaveBeenCalledTimes(2);
  finish(); await service.cloudInventoryTask; await service.cloudInventoryTask;
  expect(sendSessions).toHaveBeenCalledTimes(3);
  service.refreshCloudInventory(); expect(sendSessions).toHaveBeenCalledTimes(3);
});

it("ignores alternating tab order and picker projection times while publishing actual capability and activity changes", async () => {
  const { service, sendSessions, setSessions } = setup();
  const first = { id: "one", status: "active", updatedAt: 1 };
  const capabilities = { observedAt: 100, modelsObservedAt: 80, effortsObservedAt: 90, revision: "picker" };
  const second = { id: "two", status: "idle", updatedAt: 2, cloudCapabilities: capabilities };
  setSessions([first, second]);
  service.refreshCloudInventory(); await service.cloudInventoryTask;

  setSessions([{ ...second, cloudCapabilities: { ...capabilities, observedAt: 110 } }, first]);
  service.refreshCloudInventory(); await service.cloudInventoryTask;
  expect(sendSessions).toHaveBeenCalledTimes(1);

  setSessions([first, { ...second, cloudCapabilities: { ...capabilities, modelsObservedAt: 110 } }]);
  service.refreshCloudInventory(); await service.cloudInventoryTask;
  expect(sendSessions).toHaveBeenCalledTimes(2);

  setSessions([{ ...first, compacting: true }, { ...second, cloudCapabilities: { ...capabilities, modelsObservedAt: 110 } }]);
  service.refreshCloudInventory(); await service.cloudInventoryTask;
  expect(sendSessions).toHaveBeenCalledTimes(3);
});

it("does not resend unchanged cloud history when the picker is projected again", async () => {
  const service = Object.create(BridgeService.prototype);
  const send = vi.fn().mockResolvedValue(undefined);
  const capabilities = { observedAt: 1, modelsObservedAt: 1, effortsObservedAt: 1, revision: "picker" };
  const original = { threadId: "cloud-chat", title: "Cloud", status: "idle", messages: [], cloudCapabilities: capabilities };
  let view = original;
  Object.assign(service, { desktopCloud: { owns: () => true }, cloudChatSnapshot: () => Promise.resolve(view),
    cloudHistorySignatures: new Map(), cloudInlineLastAt: new Map(), cloudInlineTimers: new Map(), cloudTerminalAt: new Map(), send });
  const sendSnapshot = (requestId?: string) => service.sendChatSnapshot("cloud-chat", requestId);

  await sendSnapshot();
  view = { ...original, cloudCapabilities: { ...capabilities, observedAt: 2 } };
  await sendSnapshot();
  expect(send).toHaveBeenCalledTimes(1);

  await sendSnapshot("explicit-history-read");
  expect(send).toHaveBeenCalledTimes(2);
  expect(send).toHaveBeenLastCalledWith(expect.objectContaining({ requestId: "explicit-history-read" }), "request");

  view = { ...view, status: "active" };
  send.mockRejectedValueOnce(new Error("Relay unavailable"));
  await expect(sendSnapshot()).rejects.toThrow("Relay unavailable");
  await sendSnapshot();
  expect(send).toHaveBeenCalledTimes(4);
  expect(send).toHaveBeenLastCalledWith(expect.objectContaining({ threadId: "cloud-chat", status: "active" }));
});
