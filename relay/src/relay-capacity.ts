const DAILY_READ_LIMIT = "Exceeded allowed rows read in Durable Objects free tier.";
const DAY_MS = 24 * 60 * 60 * 1_000;

/** A provider-wide daily limit is service unavailability, not a Watch connection error. */
export function relayCapacityResponse(error: unknown, requestId: string, now = Date.now()): Response | null {
  if (!(error instanceof Error) || !error.message.includes(DAILY_READ_LIMIT)) return null;
  const nextReset = (Math.floor(now / DAY_MS) + 1) * DAY_MS;
  const retryAfterSeconds = Math.max(1, Math.ceil((nextReset - now) / 1_000));
  return Response.json({
    error: "The chat service reached its daily limit. Please try again later.",
    code: "relay_daily_limit",
    requestId,
  }, {
    status: 503,
    headers: { "Retry-After": String(retryAfterSeconds) },
  });
}
