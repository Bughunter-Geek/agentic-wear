import type { EventEmitter } from "node:events";
import { describe, expect, it, vi } from "vitest";

const observed = vi.hoisted(() => ({ created: [] as { url: string; protocols: string[]; options: Record<string, unknown>; socket: unknown }[] }));
vi.mock("ws", async () => {
  const { EventEmitter } = await import("node:events");
  class Socket extends EventEmitter {
    static OPEN = 1;
    readyState = 1;
    sent: Record<string, unknown>[] = [];
    constructor(url: string, protocols: string[], options: Record<string, unknown>) {
      super(); observed.created.push({ url, protocols, options, socket: this }); queueMicrotask(() => this.emit("open"));
    }
    send(raw: string, callback?: (error?: Error) => void): void {
      const value = JSON.parse(raw) as Record<string, unknown>; this.sent.push(value); callback?.();
      if (value.method === "initialize") queueMicrotask(() => this.emit("message", Buffer.from(JSON.stringify({ id: value.id, result: {} }))));
    }
    terminate(): void { this.readyState = 3; this.emit("close"); }
  }
  return { default: Socket };
});
import { cloudVoiceRpcFactory, CloudVoiceRpcRejected } from "../src/cloud-realtime-voice.js";
type TestSocket = EventEmitter & { sent: Record<string, unknown>[]; terminate(): void };
const token = `fixture.${Buffer.from(JSON.stringify({ "https://api.openai.com/auth": { chatgpt_account_id: "test-account" } })).toString("base64url")}.fixture`;
const lastSocket = () => observed.created.at(-1)!.socket as TestSocket;

describe("native cloud voice transport", () => {
  it("exposes an inbound native permission to its owner without responding, then consumes only an explicit elicitation response", async () => {
    const incoming = vi.fn(), rpc = await cloudVoiceRpcFactory(async () => token)(() => {}, () => {}, incoming), socket = lastSocket();
    const before = socket.sent.length;
    socket.emit("message", Buffer.from(JSON.stringify({ id: 7, method: "mcpServer/elicitation/request", params: { threadId: "selected", turnId: "turn" } })));
    socket.emit("message", Buffer.from(JSON.stringify({ id: 8, method: "item/tool/call", params: { threadId: "selected" } })));
    expect(incoming).toHaveBeenCalledWith(7, "mcpServer/elicitation/request", { threadId: "selected", turnId: "turn" });
    expect(socket.sent).toHaveLength(before);
    expect(() => rpc.respondElicitation!(8, { action: "accept", content: {}, _meta: null })).toThrow();
    expect(() => rpc.respondElicitation!(7, { action: "accept", content: {}, _meta: { persist: "always" } })).toThrow();
    rpc.respondElicitation!(7, { action: "accept", content: {}, _meta: { persist: "session" } });
    expect(socket.sent.at(-1)).toEqual({ id: 7, result: { action: "accept", content: {}, _meta: { persist: "session" } } });
    expect(() => rpc.respondElicitation!(7, { action: "accept", content: {}, _meta: null })).toThrow();
    expect(rpc.identity).toMatch(/^[a-f0-9]{64}$/u); expect(rpc.identity).not.toContain("test-account"); rpc.close();
  });
  it("revokes a native callback already resolved by another client", async () => {
    const rpc = await cloudVoiceRpcFactory(async () => token)(() => {}, () => {}, () => {}), socket = lastSocket();
    socket.emit("message", Buffer.from(JSON.stringify({ id: "native-permission", method: "mcpServer/elicitation/request", params: {} })));
    socket.emit("message", Buffer.from(JSON.stringify({ method: "serverRequest/resolved", params: { threadId: "selected", requestId: "native-permission" } })));
    expect(() => rpc.respondElicitation!("native-permission", { action: "accept", content: {}, _meta: null })).toThrow(); rpc.close();
  });
  it("uses only the fixed native endpoint, current account and in-memory credential", async () => {
    const auth = vi.fn(async () => token), factory = cloudVoiceRpcFactory(auth);
    expect(auth).not.toHaveBeenCalled();
    const rpc = await factory(() => {}, () => {});
    expect(auth).toHaveBeenCalledOnce();
    expect(observed.created.at(-1)).toMatchObject({ url: "wss://codex-cloud-backend.chatgpt.com/",
      protocols: ["codex-app-server", "codex-client.desktop", `openai-bearer.${token}`],
      options: { followRedirects: false, headers: { "ChatGPT-Account-Id": "test-account", "X-OpenAI-Product-Sku": "codex" } } });
    expect(lastSocket().sent.map(x => x.method)).toEqual(["initialize", "initialized"]);
    rpc.close();
  });
  it("rejects a malformed credential without creating a connection", async () => {
    const count = observed.created.length;
    await expect(cloudVoiceRpcFactory(async () => "invalid-credential")(() => {}, () => {})).rejects.toThrow("Sign in");
    expect(observed.created).toHaveLength(count);
  });
  it("never mistakes an inbound approval request for a response sharing its numeric ID", async () => {
    const notify = vi.fn(), rpc = await cloudVoiceRpcFactory(async () => token)(notify, () => {}), socket = lastSocket();
    const result = rpc.request("thread/read", { threadId: "selected" });
    const id = socket.sent.at(-1)!.id;
    socket.emit("message", Buffer.from(JSON.stringify({ id, method: "item/commandExecution/requestApproval", params: {} })));
    expect(notify).toHaveBeenCalledWith("agenticWear/cloudActionRequired", {});
    expect(socket.sent).toHaveLength(3);
    socket.emit("message", Buffer.from(JSON.stringify({ id, result: { thread: { id: "selected" } } })));
    await expect(result).resolves.toEqual({ thread: { id: "selected" } }); rpc.close();
  });
  it("sanitizes provider errors while preserving definite-rejection classification", async () => {
    const rpc = await cloudVoiceRpcFactory(async () => token)(() => {}, () => {}), socket = lastSocket();
    const result = rpc.request("thread/realtime/start", {});
    socket.emit("message", Buffer.from(JSON.stringify({ id: socket.sent.at(-1)!.id, error: { code: -32602, message: `private ${token}` } })));
    await expect(result).rejects.toEqual(new CloudVoiceRpcRejected(-32602)); rpc.close();
  });
  it("rejects pending requests once on disconnect, without reconnecting or refreshing credentials", async () => {
    const auth = vi.fn(async () => token), disconnected = vi.fn();
    const rpc = await cloudVoiceRpcFactory(auth)(() => {}, disconnected), socket = lastSocket();
    const result = rpc.request("thread/read", { threadId: "selected" }); socket.terminate();
    await expect(result).rejects.toThrow("connection closed"); expect(disconnected).toHaveBeenCalledOnce();
    expect(auth).toHaveBeenCalledOnce();
    await expect(rpc.request("thread/read", { threadId: "selected" })).rejects.toThrow("unavailable");
  });
});
