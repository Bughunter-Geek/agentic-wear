import { env } from "cloudflare:workers";
import { createExecutionContext } from "cloudflare:test";
import { describe, expect, it, vi } from "vitest";
import { relayCapacityResponse } from "../src/relay-capacity";
import handler from "../src/index";
import { deriveCredential } from "../src/crypto";

const exhausted = () => new Error("Exceeded allowed rows read in Durable Objects free tier.");

describe("daily relay capacity", () => {
  it("reports provider exhaustion as unavailable with the real UTC reset deadline", async () => {
    const now = Date.parse("2026-10-22T15:17:00.078Z");
    const response = relayCapacityResponse(exhausted(), "test-request", now)!;
    expect(response.status).toBe(503);
    expect(response.headers.get("Retry-After")).toBe("31380");
    expect(await response.json()).toEqual({
      error: "The chat service reached its daily limit. Please try again later.",
      code: "relay_daily_limit",
      requestId: "test-request",
    });
  });

  it("uses a positive bounded delay at the UTC day boundary", () => {
    expect(relayCapacityResponse(exhausted(), "near-reset", Date.parse("2026-10-22T23:59:59.999Z"))!
      .headers.get("Retry-After")).toBe("1");
    expect(relayCapacityResponse(exhausted(), "new-day", Date.parse("2026-10-23T00:00:00Z"))!
      .headers.get("Retry-After")).toBe("86400");
  });

  it("does not turn unrelated authentication, storage or network errors into quota errors", () => {
    for (const error of [new Error("Not authorized"), new Error("database or disk is full: SQLITE_FULL"),
      new Error("socket disconnected"), "Exceeded allowed rows read in Durable Objects free tier.", null]) {
      expect(relayCapacityResponse(error, "unrelated")).toBeNull();
    }
  });

  it("does not expose provider exception details to the Watch", async () => {
    const response = relayCapacityResponse(new Error(`${exhausted().message} private-internal-detail`), "safe")!;
    const body = await response.text();
    expect(body).not.toContain("private-internal-detail");
    expect(body).not.toContain("Durable Objects");
  });

  it("carries capacity semantics through the authenticated public route and retains its security headers", async () => {
    const pairId = "q".repeat(43);
    const credential = await deriveCredential(env.PAIRING_CREDENTIAL_SECRET, "bridge", pairId);
    const pairingStatus = vi.fn(async () => { throw exhausted(); });
    const testEnv = { ...env, PAIR_RELAY: {
      getByName: () => ({ pairingStatus }),
    } as unknown as Env["PAIR_RELAY"] };
    const log = vi.spyOn(console, "error").mockImplementation(() => undefined);
    try {
      const response = await handler.fetch(new Request(`https://relay.test/v1/pairs/${pairId}/status`, {
        headers: { Authorization: `Bearer ${credential}` },
      }), testEnv, createExecutionContext());
      expect(response.status).toBe(503);
      expect(response.headers.get("Cache-Control")).toBe("no-store");
      expect(response.headers.get("X-Content-Type-Options")).toBe("nosniff");
      expect(Number(response.headers.get("Retry-After"))).toBeGreaterThan(0);
      expect(await response.json()).toMatchObject({ code: "relay_daily_limit" });
      expect(pairingStatus).toHaveBeenCalledOnce();

      const rejected = await handler.fetch(new Request(`https://relay.test/v1/pairs/${pairId}/status`, {
        headers: { Authorization: `Bearer ${"incorrect-credential".repeat(3)}` },
      }), testEnv, createExecutionContext());
      expect(rejected.status).toBe(401);
      expect(rejected.headers.get("Retry-After")).toBeNull();
      expect(pairingStatus).toHaveBeenCalledOnce();
    } finally { log.mockRestore(); }
  });
});
