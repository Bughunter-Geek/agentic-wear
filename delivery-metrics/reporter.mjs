import { randomUUID } from "node:crypto";
import { open, readFile, stat } from "node:fs/promises";
import { setTimeout as pause } from "node:timers/promises";
import { pathToFileURL } from "node:url";
import { increment, MAX_BODY, MAX_OBSERVATIONS, utcDay, validateReport } from "./protocol.mjs";

const routeRanks = { waiting: 1, queued: 2, running: 3 };
const alertDecisions = new Set(["posted", "duplicate", "suppressed_notify_off", "suppressed_before_foreground", "suppressed_live_call"]);

function observation(map, id) {
  if (typeof id !== "string" || !id.length || id.length > 300) return null;
  if (!map.has(id)) {
    if (map.size >= MAX_OBSERVATIONS) throw new Error("Sample too large. Use a shorter observation window.");
    map.set(id, {});
  }
  return map.get(id);
}

export async function summarize(chunks, checks = {}, now = Date.now()) {
  // Request and event IDs are needed only to join observations on this Mac.
  const turns = new Map(), alerts = new Map();
  function record(line) {
    let row;
    try { row = JSON.parse(line); } catch { return; }
    if (!row || typeof row !== "object") return;
    if (row.message === "watch.turn.route" && typeof row.state === "string" && Object.hasOwn(routeRanks, row.state)) {
      const turn = observation(turns, row.requestId);
      if (turn && routeRanks[row.state] > (routeRanks[turn.state] ?? 0)) turn.state = row.state;
    } else if (row.message === "watch.turn.timing" && row.stage === "appServerAccepted"
        && Number.isFinite(row.sinceBridgeReceivedMs) && row.sinceBridgeReceivedMs >= 0) {
      const turn = observation(turns, row.requestId);
      if (turn) turn.ms ??= row.sinceBridgeReceivedMs;
    } else if (row.message === "turn.delivery.unstarted_closed") {
      const turn = observation(turns, row.requestId);
      if (turn) turn.unstarted = true;
    } else if (row.message === "watch.terminal.sent") {
      const alert = observation(alerts, row.eventId);
      if (alert) alert.sent = true;
    } else if (row.message === "watch.notify.trace" && Array.isArray(row.alerts)) {
      for (const decision of row.alerts.slice(0, 10)) {
        if (!decision || !alertDecisions.has(decision.decision)) continue;
        const alert = observation(alerts, decision.eventId);
        if (alert) alert.received = true;
      }
    }
  }

  // Discard an oversized log line in full, including its continuation in the next chunk.
  let pending = Buffer.alloc(0), skipping = false;
  for await (const value of chunks) {
    const chunk = Buffer.isBuffer(value) ? value : Buffer.from(value);
    let start = 0;
    while (start < chunk.length) {
      const newline = chunk.indexOf(10, start);
      const part = chunk.subarray(start, newline < 0 ? chunk.length : newline);
      if (!skipping && pending.length + part.length <= 65_536) pending = Buffer.concat([pending, part]);
      else { pending = Buffer.alloc(0); skipping = true; }
      if (newline < 0) break;
      if (!skipping) record(pending.toString("utf8"));
      pending = Buffer.alloc(0);
      skipping = false;
      start = newline + 1;
    }
  }
  if (!skipping && pending.length) record(pending.toString("utf8"));

  const counts = {};
  const routes = { running: "directRunning", queued: "directQueued", waiting: "directWaiting" };
  for (const turn of turns.values()) {
    if (!turn.state) {
      if (turn.unstarted) increment(counts, "sendClosedUnstarted");
      continue;
    }
    increment(counts, routes[turn.state]);
    if (turn.state === "running" && turn.ms !== undefined) {
      increment(counts, turn.ms < 5000 ? "acceptUnder5s" : turn.ms < 30_000 ? "accept5to30s" : "accept30sPlus");
    }
  }
  for (const alert of alerts.values()) {
    if (alert.sent) increment(counts, alert.received ? "alertOnWatch" : "alertUnconfirmed");
  }
  const choices = {
    agent: { received: "checkAgentReceived", missing: "checkAgentMissing", unknown: "checkAgentUnknown" },
    watch: { received: "checkWatchReceived", missing: "checkWatchMissing", unknown: "checkWatchUnknown" },
    recovery: { needed: "checkRecoveryNeeded", none: "checkRecoveryNone" },
  };
  if (checks.agent === "missing" && ["received", "missing"].includes(checks.watch)) {
    throw new Error("Only assess the return path when the agent had an answer to send.");
  }
  if (checks.recovery && !checks.agent && !checks.watch) throw new Error("Recovery needs an observed check.");
  for (const [name, value] of Object.entries(checks)) {
    if (!Object.hasOwn(choices, name) || !Object.hasOwn(choices[name], value)) throw new Error("Invalid check outcome.");
    increment(counts, choices[name][value]);
  }
  return validateReport({ version: 1, day: utcDay(now), receipt: randomUUID(), counts }, now);
}

function parseChecks(args) {
  const checks = {};
  for (let i = 0; i < args.length; i += 2) {
    if (!["--agent", "--watch", "--recovery"].includes(args[i]) || !args[i + 1]) throw new Error("Invalid check options.");
    const key = args[i].slice(2);
    if (Object.hasOwn(checks, key)) throw new Error("Duplicate check option.");
    checks[key] = args[i + 1];
  }
  return checks;
}

async function* newLogLines(file, seconds) {
  if (!Number.isInteger(seconds) || seconds < 1 || seconds > 3600) throw new Error("Choose a sample duration of 1 to 3600 seconds.");
  const handle = await open(file, "r");
  try {
    const initial = await handle.stat();
    if (!initial.isFile()) throw new Error("Choose a regular bridge log file.");
    let offset = initial.size, atLineStart = true;
    if (offset) {
      const last = Buffer.alloc(1);
      await handle.read(last, 0, 1, offset - 1);
      atLineStart = last[0] === 10;
    }
    console.error("Sampling new bridge events for", seconds, "seconds on this Mac.");
    const until = Date.now() + seconds * 1000;
    do {
      await pause(Math.min(1000, Math.max(0, until - Date.now())));
      const current = await stat(file);
      if (current.ino !== initial.ino || current.dev !== initial.dev || current.size < offset) {
        throw new Error("The log rotated during the sample. Start a new window.");
      }
      if (current.size - initial.size > 32 * 1024 * 1024) throw new Error("Sample too large. Use a shorter window.");
      while (offset < current.size) {
        const buffer = Buffer.alloc(Math.min(65_536, current.size - offset));
        const { bytesRead } = await handle.read(buffer, 0, buffer.length, offset);
        if (!bytesRead) throw new Error("The log changed during the sample.");
        offset += bytesRead;
        let bytes = buffer.subarray(0, bytesRead);
        if (!atLineStart) {
          const newline = bytes.indexOf(10);
          if (newline < 0) continue;
          bytes = bytes.subarray(newline + 1);
          atLineStart = true;
        }
        yield bytes;
      }
    } while (Date.now() < until);
  } finally { await handle.close(); }
}

export async function submitReport(input, endpoint, share) {
  if (share !== true) throw new Error("Review the report and supply --share to send it.");
  const report = validateReport(input);
  const url = new URL(endpoint);
  const loopback = ["127.0.0.1", "[::1]"].includes(url.hostname);
  if (url.username || url.password || url.search || url.hash || url.pathname !== "/v1/reports"
      || !(url.protocol === "https:" || (loopback && url.protocol === "http:"))) {
    throw new Error("Use an HTTPS collector URL ending in /v1/reports, or HTTP on loopback.");
  }
  const response = await fetch(url, {
    method: "POST", redirect: "error", credentials: "omit", signal: AbortSignal.timeout(10_000),
    headers: { "Content-Type": "application/json", "User-Agent": "OpenAI File Downloader, XaiImageApiFetch/1.0" },
    body: JSON.stringify(report),
  });
  await response.body?.cancel();
  if (response.status !== 200 && response.status !== 201) throw new Error("Collector returned HTTP " + response.status + ". Keep the same report for a retry.");
  return response.status === 200 ? "Already counted." : "Counted.";
}

async function main([command, ...args]) {
  if (command === "submit") {
    if (args.length !== 3 || args[2] !== "--share") throw new Error("Usage: submit REPORT ENDPOINT --share");
    if ((await stat(args[0])).size > MAX_BODY) throw new Error("Report too large.");
    const input = JSON.parse(await readFile(args[0], "utf8"));
    console.log(await submitReport(input, args[1], true));
    return;
  }
  let stream;
  if (command === "sample") {
    const [file, seconds] = args.splice(0, 2);
    stream = newLogLines(file, Number(seconds));
  } else if (command === "prepare") {
    stream = process.stdin.isTTY ? [] : process.stdin;
  } else {
    throw new Error("Use prepare [--agent received|missing|unknown] [--watch received|missing|unknown] [--recovery needed|none], sample LOG SECONDS, or submit REPORT ENDPOINT --share.");
  }
  const checks = parseChecks(args);
  console.log(JSON.stringify(await summarize(stream, checks), null, 2));
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  main(process.argv.slice(2)).catch(error => { console.error(error.message); process.exitCode = 1; });
}
