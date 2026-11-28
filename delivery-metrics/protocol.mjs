// The wire format admits only the counters below, one UTC day and a one-batch nonce.
export const labels = Object.freeze({
  watchSendAttempt: "New message attempts on opted-in watches",
  watchHostAccepted: "Tracked Watch sends confirmed by the host",
  watchReplyArrived: "New replies observed in foreground Watch chat history",
  sendClosedUnstarted: "Checked sends the bridge confirmed never started",
  directRunning: "Direct Mac turns accepted as running",
  directQueued: "Direct Mac turns reported queued",
  directWaiting: "Direct Mac turns still waiting for handoff",
  acceptUnder5s: "Running turns accepted in under 5 s",
  accept5to30s: "Running turns accepted in 5 to under 30 s",
  accept30sPlus: "Running turns accepted in 30 s or longer",
  alertOnWatch: "Sent completion alerts also observed on the Watch",
  alertUnconfirmed: "Sent completion alerts without a matching Watch trace in the sample",
  checkAgentReceived: "Checked sends that arrived at the agent",
  checkAgentMissing: "Checked sends missing at the agent",
  checkAgentUnknown: "Checked sends with unknown agent outcome",
  checkWatchReceived: "Checked replies visible on the Watch",
  checkWatchMissing: "Desktop answers missing on the Watch",
  checkWatchUnknown: "Checked replies with unknown Watch outcome",
  checkRecoveryNeeded: "Checked conversations that needed manual recovery",
  checkRecoveryNone: "Checked conversations that needed no manual recovery",
});

export const DAY = 86_400_000;
export const MAX_OBSERVATIONS = 10_000;
export const MAX_BODY = 2_048;

export function utcDay(time = Date.now()) {
  return new Date(time).toISOString().slice(0, 10);
}

export function increment(counts, key) {
  counts[key] = (counts[key] ?? 0) + 1;
}

export function validateReport(input, now = Date.now()) {
  if (!input || typeof input !== "object" || Array.isArray(input)
      || Object.keys(input).sort().join(",") !== "counts,day,receipt,version"
      || input.version !== 1 || typeof input.receipt !== "string"
      || !/^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/.test(input.receipt)
      || ![utcDay(now), utcDay(now - DAY)].includes(input.day)) {
    throw new Error("Invalid or expired report.");
  }
  if (!input.counts || typeof input.counts !== "object" || Array.isArray(input.counts)) {
    throw new Error("Expected aggregated counters.");
  }
  const counts = {};
  let total = 0;
  for (const [key, count] of Object.entries(input.counts).sort()) {
    if (!Object.hasOwn(labels, key) || !Number.isSafeInteger(count) || count <= 0) {
      throw new Error("Unknown counter or invalid count.");
    }
    total += count;
    counts[key] = count;
  }
  if (!total || total > MAX_OBSERVATIONS) throw new Error("Report is empty or too large.");
  const timed = (counts.acceptUnder5s ?? 0) + (counts.accept5to30s ?? 0) + (counts.accept30sPlus ?? 0);
  if (timed > (counts.directRunning ?? 0)) throw new Error("Invalid timing counts.");
  return { version: 1, day: input.day, receipt: input.receipt, counts };
}
