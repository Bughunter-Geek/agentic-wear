import type { EventEmitter } from "node:events";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { DesktopCloudTransport } from "../src/desktop-cloud-adapter.js";
import type { DesktopCloudConfig } from "../src/desktop-cloud-protocol.js";

const connections = vi.hoisted(() => ({ sockets: [] as unknown[] }));
vi.mock("node:net", async () => {
  const { EventEmitter } = await import("node:events");
  return { createConnection: () => {
  class Socket extends EventEmitter {
    connecting = false; destroyed = false; sent: Array<Record<string, unknown>> = [];
    timer: ReturnType<typeof setTimeout> | undefined;
    setEncoding() { return this; }
    setTimeout(ms: number, callback?: () => void) {
      if (this.timer) clearTimeout(this.timer);
      if (callback) this.on("timeout", callback);
      this.timer = setTimeout(() => this.emit("timeout"), ms); return this;
    }
    write(line: string) { this.sent.push(JSON.parse(line) as Record<string, unknown>); return true; }
    destroy() { if (this.destroyed) return; this.destroyed = true; if (this.timer) clearTimeout(this.timer); this.emit("close"); }
  }
  const socket = new Socket(); connections.sockets.push(socket); return socket;
} };
});
type FixtureSocket = EventEmitter & { destroyed: boolean; sent: Array<Record<string, unknown>> };
const config: DesktopCloudConfig = { version: 1, enabled: true, capability: "a".repeat(64), pairBinding: "b".repeat(64), reconcileMs: 2000,
  targets: [{ hostId: "durable", threadId: "dot", title: "Fixture", url: "https://chatgpt.com/dots/home", dotNamespace: "c".repeat(32), sendEnabled: true }] };
const transports: DesktopCloudTransport[] = [];
beforeEach(() => { vi.useFakeTimers(); vi.setSystemTime(1700000000000); connections.sockets.length = 0; });
afterEach(() => { for (const transport of transports.splice(0)) transport.close(); vi.clearAllTimers(); vi.useRealTimers(); });
function setup(active = true, dot = true) {
  const disconnected = vi.fn(), commands = vi.fn();
  const scoped: DesktopCloudConfig = dot ? config : { ...config, targets: [{ hostId: "durable", threadId: "dot", title: "Fixture cloud",
    url: "https://chatgpt.com/local/11111111-1111-4111-8111-111111111111", sendEnabled: true }] };
  const transport = new DesktopCloudTransport(scoped, "/tmp/unused-fixture", () => {}, undefined, commands, disconnected);
  transports.push(transport); transport.start();
  const socket = connections.sockets.at(-1) as FixtureSocket; socket.emit("connect");
  transport.voiceEvent({ callId: "call", threadId: "dot", state: "accepted" });
  ack(socket, socket.sent.at(-1)!.id as string);
  transport.voiceEvent({ callId: "call", threadId: "dot", state: active ? "active" : "accepted" });
  return { transport, socket, disconnected, commands };
}
function ack(socket: FixtureSocket, id: string) { socket.emit("data", JSON.stringify({ version: 1, kind: "ack", id }) + "\n"); }
describe("native helper continuity during an unresponsive bridge", () => {
  it("does not cancel an authenticated active Dot call at 15s during a 63-second bridge pause", async () => {
    const f = setup(); await vi.advanceTimersByTimeAsync(63000);
    expect(f.socket.destroyed).toBe(false); expect(f.disconnected).not.toHaveBeenCalled();
    ack(f.socket, f.socket.sent.at(-1)!.id as string);
    expect(f.transport.connected).toBe(true);
  });
  it("still closes an inactive control connection at 15s", async () => {
    const f = setup(false); await vi.advanceTimersByTimeAsync(15000);
    expect(f.socket.destroyed).toBe(true); expect(f.disconnected).toHaveBeenCalledOnce();
  });
  it("does not grant Dot continuity to an ordinary cloud call or an invalid acknowledgement", async () => {
    const f = setup(true, false); await vi.advanceTimersByTimeAsync(15000); expect(f.socket.destroyed).toBe(true);
    const g = setup(); await vi.advanceTimersByTimeAsync(50000); expect(g.socket.destroyed).toBe(false);
    ack(g.socket, "foreign-frame"); expect(g.socket.destroyed).toBe(true);
  });
  it("forwards an explicit matching stop immediately and removes timeout grace", async () => {
    const f = setup(); await vi.advanceTimersByTimeAsync(50000);
    const command = { version: 1, kind: "native-voice", action: "stop", callId: "call", threadId: "dot", expiresAt: Date.now() + 45000 };
    f.socket.emit("data", JSON.stringify(command) + "\n");
    expect(f.commands).toHaveBeenCalledWith(command);
    await vi.advanceTimersByTimeAsync(15000); expect(f.socket.destroyed).toBe(true);
  });
  it("bounds abandoned active control ownership at 90s and keeps actual socket loss immediate", async () => {
    const f = setup(); await vi.advanceTimersByTimeAsync(89999); expect(f.socket.destroyed).toBe(false);
    await vi.advanceTimersByTimeAsync(1); expect(f.socket.destroyed).toBe(true);
    const g = setup(); g.socket.emit("close"); expect(g.disconnected).toHaveBeenCalledOnce();
  });
});
