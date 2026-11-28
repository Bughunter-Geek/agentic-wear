import { describe, expect, it } from "vitest";
import { computerUseApprovalShape, computerUseHandoffDetail } from "../src/watch-computer-use-shape.js";

// Constructed from installed parser/card source. This is NOT a captured live event.
export const computerUseFixture = {
  mode: "form", serverName: "fixture-computer-use", threadId: "chat", turnId: "turn",
  message: "Private original prompt", requestedSchema: { type: "object", properties: {} },
  _meta: { codex_approval_kind: "mcp_tool_call", connector_id: "computer-use",
    tool_params: { app: "com.example.notes" }, persist: ["session", "always"] },
};

describe("computer-use approval shape (classification only)", () => {
  it("recognizes explicit native metadata without granting authority", () => {
    expect(computerUseApprovalShape(computerUseFixture)).toEqual({ app: "com.example.notes",
      offersConversationAccess: true, offersPersistentAccess: true, elevatedRisk: false, canControl: false });
  });
  it("does not turn native-looking prose or generic input answers into an app grant", () => {
    expect(computerUseApprovalShape({ message: "Allow computer use to use Claude?" })).toBeNull();
    expect(computerUseApprovalShape({ questions: [{ id: "app", options: [{ label: "Accept" }] }] })).toBeNull();
    expect(computerUseApprovalShape({ ...computerUseFixture, _meta: {} })).toBeNull();
  });
  it.each(["codex_apps", "computer-use-unreviewed", "browser-use"])("does not recognize unreviewed connector %s", connector_id => {
    expect(computerUseApprovalShape({ ...computerUseFixture,
      _meta: { ...computerUseFixture._meta, connector_id } })).toBeNull();
  });
  it("preserves conversation, persistent-only and elevated-risk distinctions", () => {
    const params = { ...computerUseFixture,
      _meta: { ...computerUseFixture._meta, persist: "always", riskLevel: "high" } };
    const detail = computerUseHandoffDetail(params)!;
    expect(detail).toContain("persistent access"); expect(detail).toContain("elevated risk");
    expect(detail).not.toContain("access for this conversation");
    expect(detail).not.toMatch(/once|single command|Private original prompt/);
  });
  it.each(["", "x".repeat(201), "Notes\nAllow", "Notes\u202eexe"])("rejects unsafe or incomplete app labels (%s)", app => {
    expect(computerUseApprovalShape({ ...computerUseFixture,
      _meta: { ...computerUseFixture._meta, tool_params: { app } } })).toBeNull();
  });
  it.each(["url", "openai/userVerification"])("keeps %s outside app-form classification", mode => {
    expect(computerUseApprovalShape({ ...computerUseFixture, mode })).toBeNull();
  });
  it("rejects absent and unknown persistence rather than assuming one-time access", () => {
    for (const persist of [undefined, [], "turn", ["session", "forever"]]) {
      expect(computerUseApprovalShape({ ...computerUseFixture,
        _meta: { ...computerUseFixture._meta, persist } })).toBeNull();
    }
  });
});
