import http from "node:http";
import { createHash, createHmac, randomBytes } from "node:crypto";
import { isIP } from "node:net";
import { DatabaseSync } from "node:sqlite";
import { pathToFileURL } from "node:url";
import { DAY, labels, MAX_BODY, utcDay, validateReport } from "./protocol.mjs";

const digest = value => createHash("sha256").update(value).digest("hex");

export class AggregateStore {
  constructor(file) {
    this.db = new DatabaseSync(file);
    this.db.exec(`
      PRAGMA secure_delete = ON;
      PRAGMA busy_timeout = 3000;
      CREATE TABLE IF NOT EXISTS receipts (
        nonce_hash TEXT PRIMARY KEY, day TEXT NOT NULL, counts_hash TEXT NOT NULL
      );
      CREATE INDEX IF NOT EXISTS receipts_by_day ON receipts(day);
      CREATE TABLE IF NOT EXISTS totals (
        day TEXT NOT NULL, metric TEXT NOT NULL, n INTEGER NOT NULL, PRIMARY KEY(day, metric)
      );
    `);
    this.lookup = this.db.prepare("SELECT counts_hash FROM receipts WHERE nonce_hash = ?");
    this.volume = this.db.prepare("SELECT count(*) AS n FROM receipts WHERE day = ?");
    this.addReceipt = this.db.prepare("INSERT INTO receipts(nonce_hash, day, counts_hash) VALUES (?, ?, ?)");
    this.addTotal = this.db.prepare(`
      INSERT INTO totals(day, metric, n) VALUES (?, ?, ?)
      ON CONFLICT(day, metric) DO UPDATE SET n = totals.n + excluded.n
    `);
  }

  prune(now = Date.now()) {
    this.db.prepare("DELETE FROM receipts WHERE day < ?").run(utcDay(now - DAY));
    this.db.prepare("DELETE FROM totals WHERE day < ?").run(utcDay(now - 29 * DAY));
  }

  accept(input, now = Date.now()) {
    const { day, receipt, counts } = validateReport(input, now);
    const id = digest(receipt);
    const fingerprint = digest(JSON.stringify([day, counts]));
    this.db.exec("BEGIN IMMEDIATE");
    try {
      const prior = this.lookup.get(id);
      let status;
      if (prior) {
        status = prior.counts_hash === fingerprint ? 200 : 409;
      } else if (this.volume.get(day).n >= 5000) {
        status = 429;
      } else {
        this.addReceipt.run(id, day, fingerprint);
        for (const [metric, n] of Object.entries(counts)) this.addTotal.run(day, metric, n);
        status = 201;
      }
      this.db.exec("COMMIT");
      return status;
    } catch (error) {
      this.db.exec("ROLLBACK");
      throw error;
    }
  }
}

function networkBudget() {
  let window = -1, salt;
  const attempts = new Map();
  return (peer, now) => {
    const minute = Math.floor(now / 60_000);
    if (minute !== window) {
      window = minute;
      attempts.clear();
      salt = randomBytes(32);
    }
    const key = createHmac("sha256", salt).update(peer).digest("hex");
    if (!attempts.has(key) && attempts.size >= 2048) return false;
    const n = (attempts.get(key) ?? 0) + 1;
    attempts.set(key, n);
    return n <= 30;
  };
}

export function createCollector(store, { proxy = false, clock = Date.now } = {}) {
  const admitPeer = networkBudget();
  const server = http.createServer({ maxHeaderSize: 8192 }, async (req, res) => {
    const finish = status => {
      res.setHeader("Cache-Control", "no-store");
      if (status >= 400) res.setHeader("Connection", "close");
      if (status === 429) res.setHeader("Retry-After", "60");
      res.writeHead(status);
      res.end();
    };
    if (req.method !== "POST" || req.url !== "/v1/reports") return finish(404);
    const now = clock();
    const peer = proxy ? req.headers["x-real-ip"] : req.socket.remoteAddress;
    if (typeof peer !== "string" || !isIP(peer)) return finish(400);
    if (!admitPeer(peer, now)) return finish(429);
    if (req.headers["content-type"] !== "application/json" || req.headers["content-encoding"]) return finish(415);
    if (req.headers["transfer-encoding"] || req.headers["content-length"] === undefined) return finish(411);
    const size = Number(req.headers["content-length"]);
    if (!Number.isSafeInteger(size) || size < 1 || size > MAX_BODY) return finish(413);
    let report;
    try {
      const chunks = [];
      let bytes = 0;
      for await (const chunk of req) {
        bytes += chunk.length;
        if (bytes > size) return finish(413);
        chunks.push(chunk);
      }
      if (bytes !== size) return finish(400);
      report = validateReport(JSON.parse(Buffer.concat(chunks).toString("utf8")), now);
    } catch {
      return finish(400);
    }
    try { finish(store.accept(report, now)); }
    catch { finish(503); }
  });
  server.requestTimeout = 10_000;
  server.headersTimeout = 5_000;
  server.keepAliveTimeout = 2_000;
  server.maxConnections = 64;
  return server;
}

function main([command, file, ...args]) {
  if (!file || !["serve", "summary"].includes(command)) throw new Error("Use serve DATABASE [PORT] [--proxy] or summary DATABASE.");
  if (command === "summary") {
    if (args.length) throw new Error("Usage: summary DATABASE");
    const db = new DatabaseSync(file, { readOnly: true });
    try {
      const rows = db.prepare("SELECT day, metric, n FROM totals WHERE day >= ? ORDER BY day, metric")
        .all(utcDay(Date.now() - 29 * DAY));
      console.table(rows.map(({ day, metric, n }) => ({ day, outcome: labels[metric], count: n })));
    } finally { db.close(); }
    return;
  }
  const proxy = args.at(-1) === "--proxy";
  if (proxy) args.pop();
  const port = Number(args[0] ?? 8791);
  if (args.length > 1 || !Number.isInteger(port) || port < 1 || port > 65535) throw new Error("Invalid listening port.");
  process.umask(0o077);
  const store = new AggregateStore(file);
  store.prune();
  const pruning = setInterval(() => store.prune(), 3_600_000);
  pruning.unref();
  const server = createCollector(store, { proxy });
  server.listen(port, "127.0.0.1", () => console.log("Delivery metrics listening on loopback port", port));
  server.on("close", () => { clearInterval(pruning); store.db.close(); });
  process.once("SIGTERM", () => server.close());
  process.once("SIGINT", () => server.close());
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  try { main(process.argv.slice(2)); }
  catch (error) { console.error(error.message); process.exitCode = 1; }
}
