import { createHash } from "node:crypto";
import { describe, expect, it, vi } from "vitest";
import { BridgeService } from "../src/bridge-service.js";
import { CryptoBox, generateBridgeKeyPair } from "../src/crypto-box.js";
import { wireEnvelopeSchema, watchPayloadSchema } from "../src/schemas.js";
import { chatSnapshotRevision, sessionsDirectoryRevision } from "../src/snapshot-revision.js";

function createHarness(options: {
  threadId?: string;
  messagesCount?: number;
  sessionsCount?: number;
  route?: "native" | "t3" | "browser";
} = {}) {
  const threadId = options.threadId ?? (options.route === "t3" ? "t3:chat-1" : "thread-1");
  const route = options.route ?? "native";
  let history = {
    threadId,
    title: "Synthetic chat",
    status: "idle" as "idle" | "active",
    paragraphs: [],
    messages: Array.from({ length: options.messagesCount ?? 30 }, (_, i) => ({
      id: `m${i}`,
      turnId: `t${Math.floor(i / 2)}`,
      role: i % 2 ? ("assistant" as const) : ("user" as const),
      kind: "message" as const,
      text: `Synthetic local message content ${i}. `.repeat(6),
      phase: i % 2 ? ("final_answer" as const) : ("unknown" as const),
      approvalId: null,
      canControl: false,
      resolved: true,
    })),
  };
  let directory = Array.from({ length: options.sessionsCount ?? 100 }, (_, i) => ({
    id: `session-${i}`,
    title: `Synthetic session ${i}`,
    updatedAt: 1_770_000_000_000 + i,
    status: "idle" as const,
    source: "vscode" as const,
    ownedByWear: false,
    canAcceptDirectInput: true,
    watchReady: true,
  }));

  const sent: Array<{ payload: Record<string, unknown>; inlineReason?: string }> = [];
  const service = Object.create(BridgeService.prototype) as Record<string, unknown>;
  Object.assign(service, {
    config: { pairId: "00000000-0000-4000-8000-000000000001", watchPublicKey: "watch-key" },
    appServer: {
      sharedServerEnabled: false,
      cachedSessions: () => directory,
      chatSnapshot: async () => history,
    },
    t3: {
      owns: (id: string) => id.startsWith("t3:"),
      fingerprint: async () => "fp-1",
      chatSnapshot: async () => history,
      sessions: async () => [],
    },
    desktopCloud: {
      owns: (id: string) => route === "browser" && id === threadId,
      configuredDot: () => false,
      ensureOpen: vi.fn().mockResolvedValue(undefined),
      snapshot: () => history,
      sessions: () => [],
    },
    liveVoice: { owns: () => false },
    cloudVoice: { owns: () => false },
    liveCallThreadsInstance: new Map(),
    cloudTextRoute: async () => null,
    cloudHistorySignatures: new Map(),
    cloudInlineLastAt: new Map(),
    cloudInlineTimers: new Map(),
    cloudTerminalAt: new Map(),
    turnTimingInstance: { markThread() {} },
    t3SubmittedAtInstance: new Map(),
    watchedThreadId: null,
    watchAcceptedAt: 0,
    watchExpiresAt: 0,
    t3Timer: null,
    t3Fingerprint: null,
    send: async (payload: Record<string, unknown>, inlineReason?: string) => {
      sent.push({ payload, inlineReason });
    },
  });

  const handle = (payload: unknown) =>
    (service.handleWatchPayload as (p: unknown) => Promise<void>).call(service, watchPayloadSchema.parse(payload));

  return {
    service,
    sent,
    handle,
    setHistory(next: typeof history) {
      history = next;
    },
    setDirectory(next: typeof directory) {
      directory = next;
    },
    destroy() {
      if (service.t3Timer) clearInterval(service.t3Timer as NodeJS.Timeout);
    },
  };
}

describe("conditional background chat.watch", () => {
  it("returns only one quiet chat.unchanged envelope across native, browser, and T3 routes when nothing changed", async () => {
    for (const route of ["native", "browser", "t3"] as const) {
      const h = createHarness({ route });
      const info = vi.spyOn(console, "info").mockImplementation(() => {});
      try {
        await h.handle({ version: 1, kind: "chat.watch", requestId: "open-1", threadId: route === "t3" ? "t3:chat-1" : "thread-1", approvalProtocol: 2, t3CommandApprovalProtocol: 1 });
        const fullChat = h.sent.find((entry) => entry.payload.kind === "chat.snapshot" && entry.payload.partial !== true)?.payload;
        const sessions = h.sent.find((entry) => entry.payload.kind === "sessions.snapshot")?.payload;
        expect(fullChat?.revision).toMatch(/^[a-f0-9]{64}$/u);
        expect(sessions?.revision).toMatch(/^[a-f0-9]{64}$/u);
        expect(chatSnapshotRevision(fullChat!)).toBe(fullChat!.revision);
        expect(sessionsDirectoryRevision({ sessions: sessions!.sessions as Array<Record<string, unknown>> })).toBe(sessions!.revision);

        h.sent.length = 0;
        const expiresBefore = h.service.watchExpiresAt as number;
        await new Promise((r) => setTimeout(r, 5));
        await h.handle({
          version: 1,
          kind: "chat.watch",
          requestId: "bg-1",
          threadId: route === "t3" ? "t3:chat-1" : "thread-1",
          approvalProtocol: 2,
          t3CommandApprovalProtocol: 1,
          background: true,
          knownChatRevision: fullChat!.revision,
          knownSessionsRevision: sessions!.revision,
        });
        expect(h.sent).toHaveLength(1);
        expect(h.sent[0]).toEqual({
          payload: expect.objectContaining({
            version: 1,
            kind: "chat.unchanged",
            requestId: "bg-1",
            threadId: route === "t3" ? "t3:chat-1" : "thread-1",
            revision: fullChat!.revision,
          }),
          inlineReason: undefined,
        });
        expect(h.service.watchExpiresAt as number).toBeGreaterThanOrEqual(expiresBefore);
      } finally {
        info.mockRestore();
        h.destroy();
      }
    }
  });

  it("sends quiet full chat without inline wake push when chat changes on background refresh, and skips unchanged sessions", async () => {
    const h = createHarness();
    const info = vi.spyOn(console, "info").mockImplementation(() => {});
    try {
      await h.handle({ version: 1, kind: "chat.watch", requestId: "open-1", threadId: "thread-1", approvalProtocol: 2, t3CommandApprovalProtocol: 1 });
      const chatRev = h.sent.find((e) => e.payload.kind === "chat.snapshot" && !e.payload.partial)!.payload.revision as string;
      const sessionsRev = h.sent.find((e) => e.payload.kind === "sessions.snapshot")!.payload.revision as string;

      h.sent.length = 0;
      h.setHistory({
        threadId: "thread-1",
        title: "Synthetic chat",
        status: "active",
        paragraphs: [],
        messages: [{ id: "m0", turnId: "t0", role: "user", kind: "message", text: "Updated", phase: "unknown", approvalId: null, canControl: false, resolved: true }],
      });
      await h.handle({
        version: 1,
        kind: "chat.watch",
        requestId: "bg-2",
        threadId: "thread-1",
        background: true,
        knownChatRevision: chatRev,
        knownSessionsRevision: sessionsRev,
      });
      expect(h.sent).toHaveLength(1);
      expect(h.sent[0]!.inlineReason).toBeUndefined();
      expect(h.sent[0]!.payload.kind).toBe("chat.snapshot");
      expect(h.sent[0]!.payload.revision).not.toBe(chatRev);
    } finally {
      info.mockRestore();
      h.destroy();
    }
  });

  it("sends quiet chat.unchanged plus quiet sessions.snapshot when only the directory changed", async () => {
    const h = createHarness({ messagesCount: 2, sessionsCount: 2 });
    const info = vi.spyOn(console, "info").mockImplementation(() => {});
    try {
      await h.handle({ version: 1, kind: "chat.watch", requestId: "open-1", threadId: "thread-1", approvalProtocol: 2 });
      const chatRev = h.sent.find((e) => e.payload.kind === "chat.snapshot" && !e.payload.partial)!.payload.revision as string;
      const sessionsRev = h.sent.find((e) => e.payload.kind === "sessions.snapshot")!.payload.revision as string;

      h.sent.length = 0;
      h.setDirectory([
        { id: "session-0", title: "Renamed session", updatedAt: 1_770_000_000_000, status: "idle", source: "vscode", ownedByWear: false, canAcceptDirectInput: true, watchReady: true },
        { id: "session-1", title: "Synthetic session 1", updatedAt: 1_770_000_000_001, status: "idle", source: "vscode", ownedByWear: false, canAcceptDirectInput: true, watchReady: true },
      ]);
      await h.handle({
        version: 1,
        kind: "chat.watch",
        requestId: "bg-3",
        threadId: "thread-1",
        background: true,
        knownChatRevision: chatRev,
        knownSessionsRevision: sessionsRev,
      });
      expect(h.sent).toHaveLength(2);
      expect(h.sent[0]!.payload.kind).toBe("chat.unchanged");
      expect(h.sent[0]!.inlineReason).toBeUndefined();
      expect(h.sent[1]!.payload.kind).toBe("sessions.snapshot");
      expect(h.sent[1]!.inlineReason).toBeUndefined();
      expect(h.sent[1]!.payload.revision).not.toBe(sessionsRev);
    } finally {
      info.mockRestore();
      h.destroy();
    }
  });

  it("preserves legacy full + inline + sessions behavior when background is omitted", async () => {
    const h = createHarness({ messagesCount: 30, sessionsCount: 5 });
    const info = vi.spyOn(console, "info").mockImplementation(() => {});
    try {
      await h.handle({ version: 1, kind: "chat.watch", requestId: "legacy-1", threadId: "thread-1" });
      expect(h.sent).toHaveLength(3);
      expect(h.sent[0]!.inlineReason).toBe("request");
      expect(h.sent[1]!.payload.kind).toBe("chat.snapshot");
      expect(h.sent[2]!.payload.kind).toBe("sessions.snapshot");
    } finally {
      info.mockRestore();
      h.destroy();
    }
  });

  it("eliminates repeated bulk envelopes and wake pushes across 6 automatic refreshes in encrypted replay", async () => {
    const h = createHarness({ messagesCount: 30, sessionsCount: 100 });
    const info = vi.spyOn(console, "info").mockImplementation(() => {});
    const [bridgeKeys, watchKeys] = await Promise.all([generateBridgeKeyPair(), generateBridgeKeyPair()]);
    const crypto = new CryptoBox("00000000-0000-4000-8000-000000000001", bridgeKeys.privateKeyMaterial, bridgeKeys.publicKeyBase64, watchKeys.publicKeyBase64);
    const envelopes: Array<{ kind: string; wake?: boolean; bytes: number; revision?: string }> = [];
    h.service.send = async (payload: Record<string, unknown>, inlineReason?: string) => {
      const realSend = BridgeService.prototype as unknown as { send(p: unknown, r?: string): Promise<void> };
      h.service.relay = {
        sendToWatch: async (envelope: unknown) => {
          const parsed = wireEnvelopeSchema.parse(envelope);
          envelopes.push({
            kind: String(payload.kind),
            wake: parsed.wake,
            bytes: Buffer.byteLength(JSON.stringify(parsed)),
            revision: typeof payload.revision === "string" ? payload.revision : undefined,
          });
        },
      };
      h.service.crypto = crypto;
      await realSend.send.call(h.service, payload, inlineReason);
    };
    try {
      await h.handle({ version: 1, kind: "chat.watch", requestId: "cycle-0", threadId: "thread-1", approvalProtocol: 2, t3CommandApprovalProtocol: 1 });
      const initial = [...envelopes];
      expect(initial.map((e) => e.kind)).toEqual(["chat.snapshot", "chat.snapshot", "sessions.snapshot"]);
      const fullChatEnv = initial[1]!;
      const sessionsEnv = initial[2]!;
      expect(fullChatEnv.revision).toMatch(/^[0-9a-f]{64}$/);
      expect(sessionsEnv.revision).toMatch(/^[0-9a-f]{64}$/);
      const fullMsg = {
        chatRev: fullChatEnv.revision!,
        sessionsRev: sessionsEnv.revision!,
      };

      envelopes.length = 0;
      for (let n = 1; n <= 5; n++) {
        await h.handle({
          version: 1,
          kind: "chat.watch",
          requestId: `cycle-${n}`,
          threadId: "thread-1",
          approvalProtocol: 2,
          t3CommandApprovalProtocol: 1,
          background: true,
          knownChatRevision: fullMsg.chatRev,
          knownSessionsRevision: fullMsg.sessionsRev,
        });
      }
      expect(envelopes).toHaveLength(5);
      expect(envelopes.every((e) => e.kind === "chat.unchanged" && e.wake === false)).toBe(true);
      const repeatBytes = envelopes.reduce((sum, e) => sum + e.bytes, 0);
      expect(repeatBytes).toBeLessThan(5_000);
      expect(createHash("sha256").update("ok").digest("hex")).toHaveLength(64);
    } finally {
      info.mockRestore();
      h.destroy();
    }
  });
});
