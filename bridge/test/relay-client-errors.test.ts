import { afterEach, describe, expect, it, vi } from "vitest";
import { RelayClient, RelayUnavailableError, resolveBridgeRelayUrl } from "../src/relay-client.js";
import type { WireEnvelope } from "../src/schemas.js";

const PAIR_ID = "a".repeat(43);

function client(): RelayClient {
  return new RelayClient("https://relay.example.test", PAIR_ID, "secret-credential");
}

afterEach(() => {
  vi.unstubAllGlobals();
  vi.restoreAllMocks();
});

describe("resolveBridgeRelayUrl", () => {
  it("keeps configured URL when unset and allows valid loopback HTTP overrides only", () => {
    const publicOrigin = "https://relay.example.test";
    expect(resolveBridgeRelayUrl(publicOrigin, undefined)).toBe(publicOrigin);
    expect(resolveBridgeRelayUrl(publicOrigin, "   ")).toBe(publicOrigin);
    expect(resolveBridgeRelayUrl(publicOrigin, "http://127.0.0.1:8789")).toBe("http://127.0.0.1:8789");
    expect(resolveBridgeRelayUrl(publicOrigin, "http://localhost:8789/")).toBe("http://localhost:8789");
    for (const bad of [
      "http://example.com:8789",
      "https://127.0.0.1:8789",
      "http://127.0.0.1",
      "http://127.0.0.1:80",
      "http://127.0.0.1:08789",
      "http://user:pass@127.0.0.1:8789",
      "http://127.0.0.1:8789/path",
      "http://127.0.0.1:8789/?q=1",
    ]) {
      expect(() => resolveBridgeRelayUrl(publicOrigin, bad)).toThrow();
    }
  });
});

describe("RelayClient error classification", () => {
  it("throws RelayUnavailableError for an HTML 502 error page", async () => {
    vi.stubGlobal("fetch", vi.fn(async () => new Response("<!doctype html><html><body>502 Bad Gateway</body></html>", {
      status: 502,
      headers: { "Content-Type": "text/html" },
    })));

    const error = await client().status().catch((err: unknown) => err);
    expect(error).toBeInstanceOf(RelayUnavailableError);
    expect((error as RelayUnavailableError).status).toBe(502);
  });

  it("throws RelayUnavailableError when an error response body exceeds the byte limit", async () => {
    vi.stubGlobal("fetch", vi.fn(async () => new Response("<html>" + "x".repeat(10_000) + "</html>", {
      status: 502,
      headers: { "Content-Type": "text/html" },
    })));

    const error = await client().status().catch((err: unknown) => err);
    expect(error).toBeInstanceOf(RelayUnavailableError);
    expect((error as RelayUnavailableError).status).toBe(502);
  });

  it("throws RelayUnavailableError when fetch throws a network or timeout error", async () => {
    vi.stubGlobal("fetch", vi.fn(async () => {
      throw new TypeError(`fetch failed for https://relay.example.test/v1/pairs/${PAIR_ID}/status`);
    }));

    const error = await client().status().catch((err: unknown) => err);
    expect(error).toBeInstanceOf(RelayUnavailableError);
    expect((error as Error).message).not.toContain(PAIR_ID);
  });

  it("keeps the specific JSON error message on 503 as a RelayUnavailableError", async () => {
    vi.stubGlobal("fetch", vi.fn(async () => new Response(JSON.stringify({ error: "Daily relay quota exceeded" }), {
      status: 503,
      headers: { "Content-Type": "application/json" },
    })));

    const error = await client().status().catch((err: unknown) => err);
    expect(error).toBeInstanceOf(RelayUnavailableError);
    expect((error as RelayUnavailableError).status).toBe(503);
    expect((error as Error).message).toBe("Daily relay quota exceeded");
  });

  it("throws RelayUnavailableError for 429 and 408 responses", async () => {
    for (const status of [429, 408]) {
      vi.stubGlobal("fetch", vi.fn(async () => new Response(JSON.stringify({ error: `Status ${status}` }), {
        status,
        headers: { "Content-Type": "application/json" },
      })));

      const error = await client().status().catch((err: unknown) => err);
      expect(error).toBeInstanceOf(RelayUnavailableError);
      expect((error as RelayUnavailableError).status).toBe(status);
      expect((error as Error).message).toBe(`Status ${status}`);
    }
  });

  it("throws a plain Error (not RelayUnavailableError) for JSON 401 and 404", async () => {
    for (const [status, message] of [[401, "Unauthorized"], [404, "Pair not found"]] as const) {
      vi.stubGlobal("fetch", vi.fn(async () => new Response(JSON.stringify({ error: message }), {
        status,
        headers: { "Content-Type": "application/json" },
      })));

      const error = await client().status().catch((err: unknown) => err);
      expect(error).toBeInstanceOf(Error);
      expect(error).not.toBeInstanceOf(RelayUnavailableError);
      expect((error as Error).message).toBe(message);
    }
  });

  it("throws RelayUnavailableError when a 200 response returns non-JSON", async () => {
    vi.stubGlobal("fetch", vi.fn(async () => new Response("<html>Sign in</html>", {
      status: 200,
      headers: { "Content-Type": "text/html" },
    })));

    const error = await client().status().catch((err: unknown) => err);
    expect(error).toBeInstanceOf(RelayUnavailableError);
    expect((error as RelayUnavailableError).status).toBe(200);
  });

  it("keeps throwing a plain Relay response is too large Error on oversized 200 responses", async () => {
    vi.stubGlobal("fetch", vi.fn(async () => new Response(JSON.stringify({ pad: "x".repeat(10_000) }), {
      status: 200,
      headers: { "Content-Type": "application/json" },
    })));

    const error = await client().status().catch((err: unknown) => err);
    expect(error).toBeInstanceOf(Error);
    expect(error).not.toBeInstanceOf(RelayUnavailableError);
    expect((error as Error).message).toBe("Relay response is too large");
  });

  it("returns parsed OK JSON unchanged", async () => {
    const payload = { paired: true, watchPublicKey: "watch-key", watchProof: "p".repeat(43) };
    vi.stubGlobal("fetch", vi.fn(async () => new Response(JSON.stringify(payload), {
      status: 200,
      headers: { "Content-Type": "application/json" },
    })));

    await expect(client().status()).resolves.toEqual(payload);
  });

  it("keeps sendToWatch retries and still rejects with an Error", async () => {
    const fetchMock = vi.fn(async () => new Response("<html>502</html>", { status: 502 }));
    vi.stubGlobal("fetch", fetchMock);
    const envelope: WireEnvelope = {
      version: 1,
      messageId: "m1",
      sender: "bridge",
      recipient: "watch",
      sentAt: Date.now(),
      nonce: Buffer.alloc(12).toString("base64"),
      ciphertext: Buffer.alloc(16).toString("base64"),
    };

    const error = await client().sendToWatch(envelope).catch((err: unknown) => err);
    expect(fetchMock).toHaveBeenCalledTimes(3);
    expect(error).toBeInstanceOf(Error);
    expect(error).toBeInstanceOf(RelayUnavailableError);
  });
});
