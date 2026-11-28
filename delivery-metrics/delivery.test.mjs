import test from "node:test";
import assert from "node:assert/strict";
import { once } from "node:events";
import { randomUUID } from "node:crypto";
import { mkdtemp, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { AggregateStore, createCollector } from "./collector.mjs";
import { summarize, submitReport } from "./reporter.mjs";
import { DAY, utcDay, validateReport } from "./protocol.mjs";

const now = Date.UTC(2026, 10, 28, 12);
function newReport(counts, at = now) {
  return { version: 1, day: utcDay(at), receipt: randomUUID(), counts };
}

test("joins real bridge event shapes locally, deduplicates and exports only coarse counters", async () => {
  const rows = [
    { message: "watch.turn.route", requestId: "local-A", state: "waiting" },
    { message: "watch.turn.timing", requestId: "local-A", stage: "appServerAccepted", sinceBridgeReceivedMs: 5000 },
    { message: "watch.turn.route", requestId: "local-A", state: "running", threadId: "private-thread", text: "private text" },
    { message: "watch.turn.route", requestId: "local-A", state: "running" },
    { message: "watch.turn.route", requestId: "local-B", state: "queued" },
    { message: "watch.turn.route", requestId: "local-C", state: "waiting" },
    { message: "turn.delivery.unstarted_closed", requestId: "local-D" },
    { message: "watch.notify.trace", alerts: [{ eventId: "local-X", decision: "suppressed_live_call" },
      { eventId: "local-X", decision: "duplicate" }, { eventId: "out-of-window", decision: "posted" }] },
    { message: "watch.terminal.sent", eventId: "local-X" },
    { message: "watch.terminal.sent", eventId: "local-Y" },
    { message: "watch.notify.trace.ingress", alerts: [{ eventId: "local-Y", decision: "posted" }] },
    { message: "other-message", data: "private text" },
  ];
  const text = rows.map(row => JSON.stringify(row)).join("\n");
  const split = text.indexOf("appServerAccepted") + 5;
  const report = await summarize([text.slice(0, split), text.slice(split)], { agent: "received", watch: "missing", recovery: "needed" }, now);
  assert.deepEqual(report.counts, { directRunning: 1, directQueued: 1, directWaiting: 1, sendClosedUnstarted: 1,
    accept5to30s: 1, alertOnWatch: 1, alertUnconfirmed: 1, checkAgentReceived: 1, checkWatchMissing: 1, checkRecoveryNeeded: 1 });
  assert.doesNotMatch(JSON.stringify(report), /local-|private text|threadId|sinceBridgeReceivedMs|out-of-window/);
});

test("a window with only send-side or stale trace evidence cannot claim delivery", async () => {
  const text = [
    { message: "watch.turn.timing", stage: "bridgeReceived", requestId: "x" },
    { message: "watch.turn.timing", stage: "finalSnapshotSent", requestId: "x" },
    { message: "watch.notify.trace", alerts: [{ eventId: "previous", decision: "posted" }] },
    { message: "watch.terminal.sent", eventId: "current" },
  ].map(v => JSON.stringify(v)).join("\n");
  assert.deepEqual((await summarize([text], {}, now)).counts, { alertUnconfirmed: 1 });
});

test("bounded reading ignores oversized lines and resumes at the next complete line", async () => {
  const row = JSON.stringify({ message: "watch.turn.route", state: "running", requestId: "x" });
  const report = await summarize([" ".repeat(65_536), row, "\n", row], {}, now);
  assert.deepEqual(report.counts, { directRunning: 1 });
  await assert.rejects(summarize([], {}, now));
});

test("schema rejects free text, identifiers, unbounded counts, invalid buckets or old reports", () => {
  const base = newReport({ directRunning: 1 });
  for (const invalid of [{ ...base, threadId: "x" }, newReport({ prompt: 1 }), newReport({ directRunning: "1" }),
    newReport({ directRunning: 10_001 }), newReport({ acceptUnder5s: 1 }), newReport({ directWaiting: 1 }, now - 2 * DAY)]) {
    assert.throws(() => validateReport(invalid, now));
  }
  assert.deepEqual(validateReport(base, now), base);
});

test("receipt replay survives reopening; changed batches conflict and writes roll back atomically", async () => {
  const dir = await mkdtemp(join(tmpdir(), "delivery-metrics-"));
  const file = join(dir, "test.sqlite");
  let store = new AggregateStore(file);
  try {
    const first = newReport({ checkAgentReceived: 1, checkWatchMissing: 1 });
    assert.equal(store.accept(first, now), 201);
    store.db.close();
    store = new AggregateStore(file);
    assert.equal(store.accept(first, now), 200);
    assert.equal(store.accept({ ...first, counts: { checkWatchReceived: 1 } }, now), 409);
    assert.equal(store.db.prepare("SELECT sum(n) AS n FROM totals").get().n, 2);
    store.db.exec("CREATE TRIGGER simulate_full BEFORE INSERT ON totals BEGIN SELECT RAISE(ABORT,'test failure'); END;");
    assert.throws(() => store.accept(newReport({ directRunning: 1 }), now));
    assert.equal(store.db.prepare("SELECT count(*) AS n FROM receipts").get().n, 1);
    store.db.exec("DROP TRIGGER simulate_full");
    store.prune(now + 2 * DAY);
    assert.equal(store.db.prepare("SELECT count(*) AS n FROM receipts").get().n, 0);
    assert.equal(store.db.prepare("SELECT count(*) AS n FROM totals").get().n, 2);
    store.prune(now + 30 * DAY);
    assert.equal(store.db.prepare("SELECT count(*) AS n FROM totals").get().n, 0);
  } finally { store.db.close(); await rm(dir, { recursive: true, force: true }); }
});

test("opt-in client and loopback collector count concurrent identical reports once", async t => {
  const store = new AggregateStore(":memory:");
  const server = createCollector(store);
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  t.after(async () => { await new Promise(resolve => server.close(resolve)); store.db.close(); });
  const endpoint = "http://127.0.0.1:" + server.address().port + "/v1/reports";
  const report = await summarize([], { agent: "received", watch: "received", recovery: "none" });
  await assert.rejects(submitReport(report, endpoint, false), /--share/);
  assert.equal(store.db.prepare("SELECT count(*) AS n FROM receipts").get().n, 0);
  const replies = await Promise.all([submitReport(report, endpoint, true), submitReport(report, endpoint, true)]);
  assert.deepEqual(replies.sort(), ["Already counted.", "Counted."]);
  assert.equal(store.db.prepare("SELECT sum(n) AS n FROM totals").get().n, 3);
  assert.equal((await fetch(endpoint)).status, 404);
  const options = { method: "POST", headers: { "Content-Type": "application/json" } };
  assert.equal((await fetch(endpoint, { ...options, body: JSON.stringify({ ...report, extra: "test" }) })).status, 400);
  assert.equal((await fetch(endpoint, { ...options, body: " ".repeat(2049) })).status, 413);
  assert.equal(store.db.prepare("SELECT sum(n) AS n FROM totals").get().n, 3);
});

test("a send known to be missing cannot imply that its answer was checked", async () => {
  await assert.rejects(summarize([], { agent: "missing", watch: "missing" }, now));
  assert.deepEqual((await summarize([], { agent: "missing", watch: "unknown" }, now)).counts,
    { checkAgentMissing: 1, checkWatchUnknown: 1 });
});

test("network intake is bounded by source and window; operator totals stay private", async t => {
  const store = new AggregateStore(":memory:");
  let time = now;
  const server = createCollector(store, { proxy: true, clock: () => time });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  t.after(async () => { await new Promise(resolve => server.close(resolve)); store.db.close(); });
  const root = "http://127.0.0.1:" + server.address().port;
  const opts = { method: "POST", headers: { "Content-Type": "application/json", "X-Real-IP": "192.0.2.1" },
    body: JSON.stringify(newReport({ checkAgentUnknown: 1 })) };
  assert.equal((await fetch(root + "/summary")).status, 404);
  assert.equal((await fetch(root + "/v1/reports", { ...opts, headers: { "Content-Type": "application/json" } })).status, 400);
  for (let i = 0; i < 30; i++) assert.equal((await fetch(root + "/v1/reports", opts)).status, i === 0 ? 201 : 200);
  assert.equal((await fetch(root + "/v1/reports", opts)).status, 429);
  time += 60_000;
  assert.equal((await fetch(root + "/v1/reports", opts)).status, 200);
  assert.deepEqual(Object.keys(store.db.prepare("SELECT * FROM receipts").get()).sort(), ["counts_hash", "day", "nonce_hash"]);
});
