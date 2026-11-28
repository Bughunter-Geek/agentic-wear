import { env } from "cloudflare:workers";
import { runInDurableObject } from "cloudflare:test";
import { describe, expect, it, vi } from "vitest";
import { sha256Hex } from "../src/crypto";
import type { WireEnvelope } from "../src/schemas";

const bridge = "b".repeat(43), watch = "w".repeat(43);
const trim = "DELETE FROM inbox WHERE message_id IN (SELECT message_id FROM inbox ORDER BY sent_at DESC LIMIT -1 OFFSET 100)";
const fetchSql = "SELECT message_id, envelope FROM inbox ORDER BY sent_at ASC LIMIT 50";
function envelope(id: string, sentAt: number): WireEnvelope {
  return { version: 1, messageId: id, sender: "bridge", recipient: "watch", sentAt,
    nonce: "MTIzNDU2Nzg5MDEy", ciphertext: "b3BhcXVlLWNpcGhlcnRleHQ=" };
}
async function paired() {
  const relay = env.PAIR_RELAY.getByName(crypto.randomUUID());
  const pairId = crypto.randomUUID();
  await relay.initializePair({ pairId, bridgePublicKey: "bridge-key", bridgeAuthHash: await sha256Hex(bridge),
    watchAuthHash: await sha256Hex(watch), expiresAt: Date.now() + 600000 });
  await relay.beginPairing({ pairId, watchPublicKey: "watch-key", fcmInstallationId: null, now: Date.now() });
  await relay.confirmWatch(watch, "watch-proof", Date.now());
  await relay.confirmBridge(bridge, { watchPublicKey: "watch-key", watchProof: "watch-proof", bridgeProof: "bridge-proof", now: Date.now() });
  return relay;
}
function seed(sql: SqlStorage, count: number) {
  sql.exec("DELETE FROM inbox");
  for (let i = 0; i < count; i++) {
    const e = envelope(`seed-${i}`, 1000 + i);
    sql.exec("INSERT INTO inbox VALUES (?, ?, ?, ?)", e.messageId, e.sentAt, Date.now() + 600000, JSON.stringify(e));
  }
}
function measure(sql: SqlStorage, query: string, ...bindings: (string | number)[]) {
  const cursor = sql.exec(query, ...bindings);
  const rows = cursor.toArray(); // counters are read only AFTER full consumption
  return { rows, read: cursor.rowsRead, written: cursor.rowsWritten };
}

describe("bounded relay SQL", () => {
  it.each([0, 50, 100])("measures actual workerd cursor costs at %i queued messages", async (count) => {
    const relay = await paired();
    const metrics = await runInDurableObject(relay, async (instance, state) => {
      const sql = state.storage.sql;
      // Isolated reference table: exact pre-optimization indexed queue SQL,
      // without the new queue-count triggers. No runtime or data is modified.
      seed(sql, count);
      sql.exec(`CREATE TABLE reference_inbox (message_id TEXT PRIMARY KEY, sent_at INTEGER NOT NULL, expires_at INTEGER NOT NULL, envelope TEXT NOT NULL);
        CREATE INDEX reference_expiry_idx ON reference_inbox(expires_at);
        CREATE INDEX reference_sent_at_idx ON reference_inbox(sent_at);
        INSERT INTO reference_inbox SELECT * FROM inbox;`);
      const e = envelope("new", 5000);
      const baseline = [
        measure(sql, "SELECT * FROM pair_meta LIMIT 1"),
        measure(sql, "DELETE FROM reference_inbox WHERE expires_at <= ?", Date.now()),
        measure(sql, "INSERT OR IGNORE INTO reference_inbox VALUES (?, ?, ?, ?)", e.messageId, e.sentAt, Date.now() + 600000, JSON.stringify(e)),
        measure(sql, "SELECT changes() AS changed"),
        measure(sql, trim.replaceAll("inbox", "reference_inbox")),
        measure(sql, "SELECT * FROM pair_meta LIMIT 1"),
        measure(sql, "SELECT MIN(expires_at) AS expires_at FROM reference_inbox"),
      ];
      const baselineDuplicate = [
        measure(sql, "SELECT * FROM pair_meta LIMIT 1"),
        measure(sql, "DELETE FROM reference_inbox WHERE expires_at <= ?", Date.now()),
        measure(sql, "INSERT OR IGNORE INTO reference_inbox VALUES (?, ?, ?, ?)", e.messageId, e.sentAt, Date.now() + 600000, JSON.stringify(e)),
        measure(sql, "SELECT changes() AS changed"),
        measure(sql, trim.replaceAll("inbox", "reference_inbox")),
        measure(sql, "SELECT * FROM pair_meta LIMIT 1"),
        measure(sql, "SELECT MIN(expires_at) AS expires_at FROM reference_inbox"),
      ];
      const sum = (items: { read: number; written: number }[]) => items.reduce((a, x) => ({ read: a.read + x.read, written: a.written + x.written }), { read: 0, written: 0 });
      async function capture(action: () => Promise<unknown>) {
        const cursors: { query: string; cursor: SqlStorageCursor<Record<string, SqlStorageValue>> }[] = [];
        const exec = sql.exec.bind(sql);
        const spy = vi.spyOn(sql, "exec").mockImplementation((query, ...bindings) => {
          const cursor = exec(query, ...bindings); cursors.push({ query, cursor }); return cursor;
        });
        try { await action(); } finally { spy.mockRestore(); }
        return cursors.map(({ query, cursor }) => ({ query, read: cursor.rowsRead, written: cursor.rowsWritten }));
      }
      const inserted = await capture(async () => { expect((await instance.enqueueToWatch(bridge, e)).inserted).toBe(true); });
      const duplicate = await capture(async () => { expect((await instance.enqueueToWatch(bridge, e)).inserted).toBe(false); });
      expect(inserted.some(c => /COUNT\(\*\)|OFFSET/.test(c.query))).toBe(false);
      expect(duplicate.some(c => /inbox_queue_state|ORDER BY sent_at/.test(c.query))).toBe(false);
      const before = sum(baseline), after = sum(inserted), retry = sum(duplicate);
      expect(after.read).toBeLessThan(30);
      if (count > 0) expect(after.read).toBeLessThan(before.read);
      expect(retry.read).toBeLessThan(10); expect(retry.written).toBe(0);
      expect(sql.exec<{ count: number }>("SELECT COUNT(*) AS count FROM inbox").one().count).toBe(Math.min(count + 1, 100));
      expect(sql.exec<{ pending: number }>("SELECT pending FROM inbox_queue_state").one().pending).toBe(Math.min(count + 1, 100));
      const result = { queued: count, before, after, beforeDuplicate: sum(baselineDuplicate), duplicate: retry };
      console.log("QUEUE_COST " + JSON.stringify(result));
      return result;
    });
    expect(metrics).toMatchSnapshot();
  });

  it("preserves duplicates, expiry, old sentAt and the 100 newest envelopes", async () => {
    const relay = await paired();
    await runInDurableObject(relay, async (instance, state) => {
      const sql = state.storage.sql;
      seed(sql, 100);
      const first = envelope("seed-0", 1000);
      expect((await instance.enqueueToWatch(bridge, { ...first, ciphertext: "Y2hhbmdlZA==", sentAt: 9999 })).inserted).toBe(false);
      expect((await instance.fetchInbox(watch))[0]).toEqual(first);
      // A newly inserted old envelope must evict itself at capacity.
      expect((await instance.enqueueToWatch(bridge, envelope("old", 1))).inserted).toBe(true);
      expect(sql.exec("SELECT * FROM inbox WHERE message_id = 'old'").toArray()).toEqual([]);
      expect((await instance.enqueueToWatch(bridge, envelope("new", 5000))).inserted).toBe(true);
      expect((await instance.fetchInbox(watch)).map(e => e.messageId)).toEqual(Array.from({ length: 50 }, (_, i) => `seed-${i + 1}`));
      expect(sql.exec<{ count: number }>("SELECT COUNT(*) AS count FROM inbox").one().count).toBe(100);
      sql.exec("UPDATE inbox SET expires_at = ? WHERE message_id = 'seed-1'", Date.now() - 1);
      expect((await instance.enqueueToWatch(bridge, envelope("old-but-live", 2))).inserted).toBe(true);
      expect((await instance.fetchInbox(watch))[0]?.messageId).toBe("old-but-live");
      sql.exec("UPDATE inbox SET expires_at = ? WHERE message_id = 'old-but-live'", Date.now() - 1);
      expect((await instance.fetchInbox(watch))[0]?.messageId).toBe("seed-2");
      expect(await instance.acknowledge(watch, ["seed-2", "new"])).toBe(2);
      await expect(instance.fetchInbox(bridge)).rejects.toMatchObject({ status: 401 });
      await expect(instance.enqueueToWatch(watch, envelope("bad", 10000))).rejects.toMatchObject({ status: 401 });
    });
  });

  it("adds the index idempotently to an existing paired queue without changing SQL or KV data", async () => {
    const relay = await paired();
    await runInDurableObject(relay, async (instance, state) => {
      const sql = state.storage.sql;
      sql.exec("DROP INDEX inbox_sent_at_idx");
      seed(sql, 100);
      await state.storage.put("private-update:preservation-fixture", { retained: true });
      const before = sql.exec("SELECT * FROM inbox ORDER BY message_id").toArray();
      const meta = sql.exec("SELECT * FROM pair_meta").toArray();
      const migrations = sql.exec("SELECT * FROM _sql_schema_migrations ORDER BY id").toArray();
      const migrate = () => (instance as unknown as { migrate(): void }).migrate();
      migrate();
      migrate();
      expect(sql.exec("SELECT * FROM inbox ORDER BY message_id").toArray()).toEqual(before);
      expect(sql.exec("SELECT * FROM pair_meta").toArray()).toEqual(meta);
      expect(sql.exec("SELECT * FROM _sql_schema_migrations ORDER BY id").toArray()).toEqual(migrations);
      expect(await state.storage.get("private-update:preservation-fixture")).toEqual({ retained: true });
      const plan = sql.exec<{ detail: string }>(`EXPLAIN QUERY PLAN ${fetchSql}`).toArray();
      expect(plan.some(row => row.detail.includes("inbox_sent_at_idx"))).toBe(true);
      expect(plan.some(row => row.detail.includes("TEMP B-TREE"))).toBe(false);
      expect((await instance.fetchInbox(watch)).map(e => e.messageId)).toEqual(Array.from({ length: 50 }, (_, i) => `seed-${i}`));
      expect(await instance.watchPairingStatus(watch)).toEqual({ paired: true, bridgeProof: "bridge-proof" });
    });
  });
  it("matches the indexed legacy trim and fetch order for ties and out-of-order arrivals", async () => {
    const relay = await paired();
    await runInDurableObject(relay, async (instance, state) => {
      const sql = state.storage.sql;
      sql.exec("DELETE FROM inbox");
      for (let i = 0; i < 100; i++) {
        const e = envelope(`tie-${100 - i}`, 1000);
        sql.exec("INSERT INTO inbox VALUES (?, ?, ?, ?)", e.messageId, e.sentAt, Date.now() + 600000, JSON.stringify(e));
      }
      sql.exec(`CREATE TABLE reference_inbox (message_id TEXT PRIMARY KEY, sent_at INTEGER NOT NULL, expires_at INTEGER NOT NULL, envelope TEXT NOT NULL);
        CREATE INDEX reference_sent_at_idx ON reference_inbox(sent_at);
        INSERT INTO reference_inbox SELECT * FROM inbox;`);
      for (const e of [envelope("tie-new", 1000), envelope("older-self-evicts", 1), envelope("newest", 2000), envelope("tie-again", 1000)]) {
        sql.exec("INSERT OR IGNORE INTO reference_inbox VALUES (?, ?, ?, ?)", e.messageId, e.sentAt, Date.now() + 600000, JSON.stringify(e));
        sql.exec(trim.replaceAll("inbox", "reference_inbox"));
        expect((await instance.enqueueToWatch(bridge, e)).inserted).toBe(true);
        expect(sql.exec("SELECT message_id, envelope FROM inbox ORDER BY sent_at ASC, rowid ASC").toArray())
          .toEqual(sql.exec("SELECT message_id, envelope FROM reference_inbox ORDER BY sent_at ASC").toArray());
        expect(sql.exec<{ pending: number }>("SELECT pending FROM inbox_queue_state").one().pending).toBe(100);
      }
      const expected = sql.exec<{ message_id: string }>("SELECT message_id FROM reference_inbox ORDER BY sent_at ASC LIMIT 50").toArray().map(row => row.message_id);
      expect((await instance.fetchInbox(watch)).map(e => e.messageId)).toEqual(expected);
      const plan = sql.exec<{ detail: string }>("EXPLAIN QUERY PLAN SELECT rowid FROM inbox INDEXED BY inbox_sent_at_idx ORDER BY sent_at ASC, rowid ASC LIMIT 1").toArray();
      expect(plan.some(row => row.detail.includes("TEMP B-TREE"))).toBe(false);
    });
  });

  it("counts expiry, duplicate cleanup, ACK, alarm and rolled-back import-style inserts exactly", async () => {
    const relay = await paired();
    await runInDurableObject(relay, async (instance, state) => {
      const sql = state.storage.sql;
      seed(sql, 50);
      const pending = () => sql.exec<{ pending: number }>("SELECT pending FROM inbox_queue_state").one().pending;
      const expireAt = Date.now() + 600000;
      sql.exec("UPDATE inbox SET expires_at = ?", expireAt);
      sql.exec("UPDATE inbox SET expires_at = ? WHERE message_id = 'seed-1'", Date.now() - 1);
      const first = envelope("seed-0", 1000);
      expect((await instance.enqueueToWatch(bridge, first)).inserted).toBe(false);
      expect(pending()).toBe(49); expect(await state.storage.getAlarm()).toBe(expireAt);
      expect(await instance.acknowledge(watch, ["seed-2", "seed-2", "missing"])).toBe(1);
      expect(pending()).toBe(48); expect(await state.storage.getAlarm()).toBe(expireAt);
      sql.exec("UPDATE inbox SET expires_at = ? WHERE message_id = 'seed-0'", Date.now() - 1);
      expect((await instance.enqueueToWatch(bridge, first)).inserted).toBe(true);
      expect(pending()).toBe(48);
      sql.exec("UPDATE inbox SET expires_at = ? WHERE message_id = 'seed-3'", Date.now() - 1);
      expect((await instance.fetchInbox(watch)).some(e => e.messageId === "seed-3")).toBe(false);
      expect(pending()).toBe(47);
      sql.exec("UPDATE inbox SET expires_at = ? WHERE message_id = 'seed-4'", Date.now() - 1);
      await instance.alarm(); expect(pending()).toBe(46);
      expect(await state.storage.getAlarm()).toBe(expireAt);
      expect(() => state.storage.transactionSync(() => {
        const e = envelope("rolled-back", 9000);
        sql.exec("INSERT INTO inbox VALUES (?, ?, ?, ?)", e.messageId, e.sentAt, expireAt, JSON.stringify(e));
        throw new Error("fixture rollback");
      })).toThrow("fixture rollback");
      expect(pending()).toBe(46);
      expect(sql.exec("SELECT * FROM inbox WHERE message_id = 'rolled-back'").toArray()).toEqual([]);
      sql.exec("DELETE FROM inbox"); expect(pending()).toBe(0);
      await instance.acknowledge(watch, ["missing"]); expect(await state.storage.getAlarm()).toBe(null);
    });
  });

  it("bootstraps the counter once over existing ciphertext and never recounts on later constructors", async () => {
    const relay = await paired();
    const costs = await runInDurableObject(relay, async (instance, state) => {
      const sql = state.storage.sql;
      seed(sql, 100);
      sql.exec("DROP TRIGGER inbox_queue_insert_count; DROP TRIGGER inbox_queue_delete_count; DROP TABLE inbox_queue_state; DELETE FROM _sql_schema_migrations WHERE id = 3");
      const before = sql.exec("SELECT * FROM inbox ORDER BY message_id").toArray();
      const meta = sql.exec("SELECT * FROM pair_meta").toArray();
      await state.storage.put("fixture:preserved-kv", { unchanged: true });
      const migrate = () => (instance as unknown as { migrate(): void }).migrate();
      const exec = sql.exec.bind(sql), queries: string[] = [];
      let cursors: SqlStorageCursor<Record<string, SqlStorageValue>>[] = [];
      const sum = () => cursors.reduce((a,c) => ({read:a.read+c.rowsRead,written:a.written+c.rowsWritten}),{read:0,written:0});
      let first={read:0,written:0},repeat={read:0,written:0};
      const spy = vi.spyOn(sql, "exec").mockImplementation((query, ...bindings) => { queries.push(query); const cursor=exec(query, ...bindings);cursors.push(cursor);return cursor; });
      try {
        migrate(); first=sum();expect(queries.some(q => q.includes("COUNT(*)"))).toBe(true);
        queries.length = 0;cursors=[];migrate();repeat=sum();expect(queries.some(q => q.includes("COUNT(*)"))).toBe(false);
      } finally { spy.mockRestore(); }
      expect(sql.exec<{ pending: number }>("SELECT pending FROM inbox_queue_state").one().pending).toBe(100);
      expect(sql.exec("SELECT * FROM inbox ORDER BY message_id").toArray()).toEqual(before);
      expect(sql.exec("SELECT * FROM pair_meta").toArray()).toEqual(meta);
      expect(await state.storage.get("fixture:preserved-kv")).toEqual({ unchanged: true });
      expect(first.read).toBeGreaterThan(repeat.read);
      return {queued:100,first,repeat};
    });
    expect(costs).toMatchSnapshot();
  });

});
