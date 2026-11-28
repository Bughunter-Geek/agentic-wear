import { describe, expect, it } from "vitest";
import { CloudSettingsResync } from "../src/cloud-settings-resync.js";

const THREAD = "11111111-1111-4111-8111-111111111111";
/** A page and a clock under test control: every wait advances the clock, and the page reloads when it accepts a request. */
function setup(options: { source?: string | null; busyUntil?: number; pageAccepts?: () => boolean; quietAbort?: boolean } = {}) {
  let now = 0, waits = 0, source = options.source === undefined ? "page-1" : options.source;
  const shutdown = new AbortController(), outcomes: string[] = [], requests: number[] = [];
  const done = Promise.withResolvers<string>();
  const resync = new CloudSettingsResync({
    pageSource: () => source,
    busy: () => now < (options.busyUntil ?? 0),
    request: async () => { requests.push(now); if (options.pageAccepts?.() ?? true) source = "page-2"; return true; },
    // `quietAbort` is the bridge's real delay: it resolves at once on abort instead of rejecting.
    wait: async (ms, signal) => { waits++; await Promise.resolve(); if (signal.aborted) { if (options.quietAbort) return; signal.throwIfAborted(); } now += ms; },
    log: outcome => { outcomes.push(outcome); done.resolve(outcome); },
  }, shutdown.signal, () => now);
  return { resync, shutdown, outcomes, requests, waits: () => waits, done: done.promise, clock: () => now, setSource: (value: string | null) => { source = value; } };
}

describe("cloud settings resync", () => {
  it("asks the page to reload a few seconds after the response has finished, not before", async () => {
    const s = setup({ busyUntil: 40_000 });
    s.resync.schedule(THREAD);
    expect(await s.done).toBe("reloaded");
    expect(s.requests).toHaveLength(1);
    expect(s.requests[0]).toBeGreaterThanOrEqual(43_000);
    expect(s.requests[0]).toBeLessThanOrEqual(45_000);
  });

  it("asks within seconds when the chat is already quiet", async () => {
    const s = setup();
    s.resync.schedule(THREAD);
    expect(await s.done).toBe("reloaded");
    expect(s.requests[0]).toBeLessThanOrEqual(5_000);
  });

  it("repeats the request while the page refuses, and stops once it reloaded", async () => {
    let refusals = 3;
    const s = setup({ pageAccepts: () => refusals-- <= 0 });
    s.resync.schedule(THREAD);
    expect(await s.done).toBe("reloaded");
    expect(s.requests).toHaveLength(4);
    for (let i = 1; i < s.requests.length; i++) expect(s.requests[i]! - s.requests[i - 1]!).toBeGreaterThanOrEqual(5_000);
  });

  it("gives up after ten minutes on a page that never accepts", async () => {
    const s = setup({ pageAccepts: () => false });
    s.resync.schedule(THREAD);
    expect(await s.done).toBe("expired");
    expect(s.clock()).toBeLessThanOrEqual(10 * 60_000 + 1_000);
  });

  it("does nothing without a page, and stops when the page reloads by itself", async () => {
    const none = setup({ source: null });
    none.resync.schedule(THREAD);
    await new Promise(resolve => setImmediate(resolve));
    expect(none.outcomes).toEqual([]);
    expect(none.waits()).toBe(0);

    const s = setup({ busyUntil: 20_000 });
    s.resync.schedule(THREAD);
    s.setSource("page-9");
    expect(await s.done).toBe("page_changed");
    expect(s.requests).toEqual([]);
  });

  it("a newer change replaces a waiting one, and shutdown ends the wait without a request", async () => {
    const s = setup({ busyUntil: Infinity });
    s.resync.schedule(THREAD);
    s.resync.schedule(THREAD);
    s.shutdown.abort();
    await new Promise(resolve => setImmediate(resolve));
    expect(s.outcomes).toEqual([]);
    expect(s.requests).toEqual([]);
  });

  it("a replaced or shut-down task stops at once even when the wait resolves on abort instead of rejecting", async () => {
    const s = setup({ busyUntil: Infinity, quietAbort: true });
    s.resync.schedule(THREAD);
    s.resync.schedule(THREAD);
    for (let i = 0; i < 50; i++) await Promise.resolve();
    const afterReplace = s.waits();
    s.shutdown.abort();
    for (let i = 0; i < 200; i++) await Promise.resolve();
    // One wait may be in flight per task when it is aborted; none may follow it.
    expect(s.waits() - afterReplace).toBeLessThanOrEqual(1);
    expect(afterReplace).toBeLessThan(60);
    expect(s.outcomes).toEqual([]);
    expect(s.requests).toEqual([]);
  });
});
