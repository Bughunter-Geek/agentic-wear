import { describe, expect, it } from "vitest";
import { STALE_PAGE_MS, openRefusal } from "../../browser-receiver/open-refusal.mjs";

const now = 1_800_000_000_000, dot = "dot:fixture", cloud = "00000000-0000-4000-8000-000000000002";
const fresh = now - 1_000, stale = now - STALE_PAGE_MS;
const directory = { known: { documentId: "doc-1", at: fresh }, page: { blocked: false, documentId: "doc-1" } };

describe("why the receiver host cannot open a chat", () => {
  it("a Dot with no page the host knows of is not connected, whether or not auto cloud chats are on", () => {
    expect(openRefusal({ threadId: dot, autoChats: false, now })).toBe("no-page");
    expect(openRefusal({ threadId: dot, autoChats: true, now })).toBe("no-page");
  });
  it("a Dot page that is unusable is blocked, even when it is also old", () => {
    expect(openRefusal({ threadId: dot, live: { blocked: true, observedAt: fresh }, autoChats: false, now })).toBe("blocked");
    expect(openRefusal({ threadId: dot, live: { blocked: true, observedAt: stale }, autoChats: false, now })).toBe("blocked");
  });
  it("a Dot page is silent exactly when it has not reported for the minute the host allows", () => {
    expect(openRefusal({ threadId: dot, live: { blocked: false, observedAt: now - (STALE_PAGE_MS - 1) }, autoChats: false, now })).toBeUndefined();
    expect(openRefusal({ threadId: dot, live: { blocked: false, observedAt: stale }, autoChats: false, now })).toBe("silent");
  });
  it("a healthy Dot page gives no reason: whatever else stopped the open is not about the page", () => {
    expect(openRefusal({ threadId: dot, live: { blocked: false, observedAt: fresh }, autoChats: false, now })).toBeUndefined();
  });
  it("a Codex chat the directory does not list is not connected, but only when auto cloud chats are on", () => {
    expect(openRefusal({ threadId: cloud, autoChats: true, now })).toBe("no-page");
    expect(openRefusal({ threadId: cloud, autoChats: true, known: directory.known, now })).toBe("no-page"); // listed, but its page is gone
    expect(openRefusal({ threadId: cloud, autoChats: false, now })).toBeUndefined();
  });
  it("a Codex chat whose listing page is unusable is blocked", () => {
    expect(openRefusal({ threadId: cloud, autoChats: true, ...directory, page: { blocked: true, documentId: "doc-1" }, now })).toBe("blocked");
  });
  it("a Codex chat whose listing is old, or came from a replaced document, is silent", () => {
    expect(openRefusal({ threadId: cloud, autoChats: true, ...directory, known: { documentId: "doc-1", at: stale }, now })).toBe("silent");
    expect(openRefusal({ threadId: cloud, autoChats: true, ...directory, page: { blocked: false, documentId: "doc-2" }, now })).toBe("silent");
  });
  it("a healthy listing gives no reason", () => {
    expect(openRefusal({ threadId: cloud, autoChats: true, ...directory, now })).toBeUndefined();
  });
  it("the chat's own page outranks the directory when the host has both", () => {
    expect(openRefusal({ threadId: cloud, autoChats: true, live: { blocked: true, observedAt: fresh }, ...directory, now })).toBe("blocked");
  });
});
