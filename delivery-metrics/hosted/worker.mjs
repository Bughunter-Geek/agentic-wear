import testerGuide from "./tester-guide.txt";
import { DAY, MAX_BODY, utcDay, validateReport } from "../protocol.mjs";

const encoder = new TextEncoder();
const hex = buffer => Array.from(new Uint8Array(buffer), byte => byte.toString(16).padStart(2, "0")).join("");
const digest = async text => hex(await crypto.subtle.digest("SHA-256", encoder.encode(text)));

function reply(status) {
  const headers = { "Cache-Control": "no-store" };
  if (status === 429) headers["Retry-After"] = "60";
  return new Response(null, { status, headers });
}

async function admitNetwork(request, env, now) {
  const peer = request.headers.get("CF-Connecting-IP");
  if (!peer) return false;
  const key = await crypto.subtle.importKey("raw", encoder.encode(env.RATE_SECRET), { name: "HMAC", hash: "SHA-256" }, false, ["sign"]);
  const tag = await crypto.subtle.sign("HMAC", key, encoder.encode(Math.floor(now / 60_000) + "|" + peer));
  return (await env.INTAKE_LIMIT.limit({ key: hex(tag) })).success;
}

async function readReport(request, now) {
  const reader = request.body?.getReader();
  if (!reader) return { status: 400 };
  const body = new Uint8Array(MAX_BODY);
  let offset = 0;
  try {
    for (;;) {
      const { value, done } = await reader.read();
      if (done) break;
      if (offset + value.byteLength > MAX_BODY) {
        await reader.cancel();
        return { status: 413 };
      }
      body.set(value, offset);
      offset += value.byteLength;
    }
    const text = new TextDecoder("utf-8", { fatal: true }).decode(body.subarray(0, offset));
    return { report: validateReport(JSON.parse(text), now) };
  } catch {
    return { status: 400 };
  } finally {
    reader.releaseLock();
  }
}

async function accept(db, { day, receipt, counts }) {
  const [id, fingerprint] = await Promise.all([digest(receipt), digest(JSON.stringify([day, counts]))]);
  const lookup = () => db.prepare("SELECT fingerprint FROM receipts WHERE id = ?").bind(id);
  // D1 runs the three statements in one transaction, including the view's insert trigger.
  const [prior, , current] = await db.batch([
    lookup(),
    db.prepare("INSERT INTO intake(day, id, fingerprint, counts) VALUES (?, ?, ?, ?)").bind(day, id, fingerprint, JSON.stringify(counts)),
    lookup(),
  ]);
  if (prior.results.length) return prior.results[0].fingerprint === fingerprint ? 200 : 409;
  return current.results.length ? 201 : 429;
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    if (request.method === "GET" && url.pathname === "/" && !url.search) {
      return new Response(testerGuide, { headers: { "Content-Type": "text/plain; charset=utf-8", "X-Content-Type-Options": "nosniff" } });
    }
    if (request.method !== "POST" || url.pathname !== "/v1/reports" || url.search) return reply(404);
    try {
      const now = Date.now();
      if (!await admitNetwork(request, env, now)) return reply(429);
      if (request.headers.get("content-type") !== "application/json" || request.headers.has("content-encoding")) return reply(415);
      const size = request.headers.get("content-length");
      if (size !== null && (!/^\d+$/.test(size) || Number(size) < 1 || Number(size) > MAX_BODY)) return reply(413);
      const { status, report } = await readReport(request, now);
      return reply(status ?? await accept(env.DB, report));
    } catch {
      return reply(503);
    }
  },
  async scheduled(event, env) {
    const yesterday = utcDay(event.scheduledTime - DAY);
    await env.DB.batch([
      env.DB.prepare("DELETE FROM receipts WHERE day < ?").bind(yesterday),
      env.DB.prepare("DELETE FROM volume WHERE day < ?").bind(yesterday),
      env.DB.prepare("DELETE FROM totals WHERE day < ?").bind(utcDay(event.scheduledTime - 29 * DAY)),
    ]);
  },
};
