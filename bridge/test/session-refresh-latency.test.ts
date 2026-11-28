import { afterEach, expect, it, vi } from "vitest";
import { BridgeService } from "../src/bridge-service.js";
import { AppServerClient, type SessionView } from "../src/app-server-client.js";

afterEach(() => { vi.useRealTimers(); vi.restoreAllMocks(); });
const route = (ready: boolean): SessionView => ({ id: "discovered", title: "Engineering", updatedAt: 10,
  status: "active", source: "cloud", ownedByWear: false, canAcceptDirectInput: ready, watchReady: ready });

it("reads independent catalogs together and includes the browser state at delivery time", async () => {
  vi.useFakeTimers(); vi.spyOn(console, "info").mockImplementation(() => {});
  const service = Object.create(BridgeService.prototype);
  const delayed = (ms: number, value: unknown) => new Promise(resolve => setTimeout(() => resolve(value), ms));
  let routes: SessionView[] = [];
  const send = vi.fn().mockResolvedValue(undefined);
  Object.assign(service, { appServer: {
    listSessions: vi.fn(() => delayed(100, [])), listModels: vi.fn(() => delayed(5_000, [])),
  }, fastModeAdvertisement: vi.fn(() => delayed(5_000, { protocolVersion: 1, supported: false, eligible: false, defaultModel: null })),
    desktopCloud: { sessions: () => routes, owns: () => false }, send });
  const pending = service.sendSessions("refresh-request");
  await vi.advanceTimersByTimeAsync(200);
  routes = [route(true)]; // Chat was discovered/opened while an unrelated catalog was still loading.
  await vi.advanceTimersByTimeAsync(4_800); await pending;
  expect(send).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({ kind: "sessions.snapshot",
    requestId: "refresh-request", sessions: [route(true)], nativeDotPreparation: false }));
});

it("shares a paginated inventory read between concurrent refreshes and retries after failure", async () => {
  const client = new AppServerClient(new Set(), async () => {}, async () => {});
  let resolve!: (value: unknown) => void;
  const request = vi.fn(() => new Promise(done => { resolve = done; }));
  Object.assign(client, { request });
  const first = client.listSessions(), second = client.listSessions();
  expect(request).toHaveBeenCalledTimes(1);
  resolve({ data: [], nextCursor: null });
  await expect(first).resolves.toEqual([]); await expect(second).resolves.toEqual([]);
  request.mockRejectedValueOnce(new Error("temporary failure"));
  await expect(client.listSessions()).rejects.toThrow("temporary failure");
  request.mockResolvedValueOnce({ data: [], nextCursor: null });
  await expect(client.listSessions()).resolves.toEqual([]);
  expect(request).toHaveBeenCalledTimes(3);
});

it("publishes browser activity immediately without waiting for a slow unrelated inventory or catalog", async () => {
  const service = Object.create(BridgeService.prototype);
  const never = () => new Promise(() => {});
  const native = { ...route(false), id: "native", source: "vscode" };
  const appServer = { cachedSessions: vi.fn(() => [native]), listSessions: vi.fn(never), listModels: vi.fn(never) };
  const fastModeAdvertisement = vi.fn(never), send = vi.fn().mockResolvedValue(undefined);
  Object.assign(service, { appServer, fastModeAdvertisement, desktopCloud: { sessions: () => [route(true)], owns: () => false }, send });
  await service.sendSessions(undefined, true);
  expect(appServer.listSessions).not.toHaveBeenCalled();
  expect(appServer.listModels).not.toHaveBeenCalled();
  expect(fastModeAdvertisement).not.toHaveBeenCalled();
  expect(send).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({ sessions: [route(true), native] }));
  expect(send.mock.calls[0]![0]).not.toHaveProperty("models"); // Keep the existing Watch catalog.
});

it("reuses only a complete inventory from the same authority generation", async () => {
  const client = new AppServerClient(new Set(), async () => {}, async () => {});
  const thread = { id: "native", name: "Native task", preview: "Native task", updatedAt: 10,
    status: { type: "idle" }, parentThreadId: null, agentRole: null };
  const request = vi.fn().mockResolvedValue({ data: [thread], nextCursor: null });
  Object.assign(client, { request });
  expect(client.cachedSessions()).toBeNull();
  await client.listSessions();
  expect(client.cachedSessions()).toEqual([expect.objectContaining({ id: "native", status: "idle" })]);
  const runningTurns = new Map([["native", { turnId: "turn", seenAt: Date.now() }]]);
  Object.assign(client, { runningTurns });
  expect(client.cachedSessions()?.[0]?.status).toBe("active"); // Re-project; don't freeze the old status.
  request.mockResolvedValueOnce({ data: [{ ...thread, id: "partial" }], nextCursor: "more" })
    .mockRejectedValueOnce(new Error("second page failed"));
  await expect(client.listSessions()).rejects.toThrow("second page failed");
  expect(client.cachedSessions()?.map(s => s.id)).toEqual(["native"]); // Never replace the inventory with a partial page.
  Object.assign(client, { approvalGeneration: 1 });
  expect(client.cachedSessions()).toBeNull();
  await client.listSessions();
  expect(client.cachedSessions()?.map(s => s.id)).toEqual(["native"]);
});

it("performs a real inventory read for explicit refresh and when no valid cached inventory exists", async () => {
  vi.spyOn(console, "info").mockImplementation(() => {});
  const service = Object.create(BridgeService.prototype);
  const appServer = { cachedSessions: vi.fn(() => null), listSessions: vi.fn().mockResolvedValue([]),
    listModels: vi.fn().mockResolvedValue([]) };
  Object.assign(service, { appServer, fastModeAdvertisement: vi.fn().mockResolvedValue({ supported: false }),
    desktopCloud: { sessions: () => [], owns: () => false }, send: vi.fn().mockResolvedValue(undefined) });
  await service.sendSessions(undefined, true);
  expect(appServer.listSessions).toHaveBeenCalledTimes(1);
  appServer.cachedSessions.mockReturnValue([] as never);
  await service.sendSessions("explicit-refresh");
  expect(appServer.listSessions).toHaveBeenCalledTimes(2);
});

it("answers Watch refreshes from the state database and repairs rollout metadata later, off the reply path", async () => {
  vi.useFakeTimers();
  try {
    const client = new AppServerClient(new Set(), async () => {}, async () => {});
    const request = vi.fn(async () => ({ data: [], nextCursor: null }));
    Object.assign(client, { request });
    await client.listSessions();
    expect(request).toHaveBeenCalledTimes(1);
    expect(request).toHaveBeenLastCalledWith("thread/list", expect.objectContaining({ useStateDbOnly: true }));
    await vi.advanceTimersByTimeAsync(5_000);
    expect(request).toHaveBeenCalledTimes(2);
    expect(request).toHaveBeenLastCalledWith("thread/list", expect.objectContaining({ useStateDbOnly: false }));
    // At most one repair per minute, however often the Watch refreshes.
    await client.listSessions(); await vi.advanceTimersByTimeAsync(5_000);
    expect(request).toHaveBeenCalledTimes(3);
  } finally { vi.useRealTimers(); }
});
