import { describe, expect, it } from "vitest";
import { chatSnapshotRevision, sessionsDirectoryRevision } from "../src/snapshot-revision.js";

describe("snapshot content revisions", () => {
  const baseChat = () => ({
    version: 1,
    kind: "chat.snapshot",
    requestId: "req-1",
    generatedAt: 1_770_000_000_000,
    threadId: "thread-1",
    title: "Chat",
    status: "idle",
    compacting: false,
    paragraphs: [],
    messages: [
      {
        id: "m1",
        turnId: "t1",
        role: "assistant",
        kind: "message",
        text: "Done",
        phase: "final_answer",
        approvalId: null,
        canControl: false,
        resolved: true,
      },
    ],
    activitySteps: [{ id: "s1", turnId: "t1", icon: "terminal", title: "Ran tests", state: "completed" }],
    activityHeadline: { icon: "thinking", title: "Thinking" },
    agents: [{ id: "a1", name: "Helper", status: "running", updatedAt: 100 }],
    browserQueue: [{ id: "q1", text: "Next", state: "queued" }],
    savedBrowserDrafts: [{ id: "d1", watchRequestId: "w1", text: "Draft", retired: false, savedAt: 10 }],
    savedSettings: { model: "gpt-6", effort: "medium" },
    cloudModel: "GPT-6",
    cloudCapabilities: {
      revision: "rev-1",
      scope: { threadId: "thread-1", host: "chatgpt.com", provider: null, sourceId: "00000000-0000-4000-8000-000000000001", model: "GPT-6" },
      observedAt: 100,
      modelsObservedAt: 90,
      effortsObservedAt: 90,
      modelsComplete: true,
      effortsComplete: true,
      models: ["GPT-6"],
      efforts: [{ value: "medium", label: "Medium", index: 0 }],
    },
  });

  it("ignores requestId, generatedAt, revision, and picker observedAt noise", () => {
    const rev = chatSnapshotRevision(baseChat());
    expect(rev).toMatch(/^[a-f0-9]{64}$/u);
    const shifted = baseChat();
    shifted.requestId = "req-2";
    shifted.generatedAt = 1_770_000_999_999;
    shifted.cloudCapabilities.observedAt = 999_999;
    expect(chatSnapshotRevision({ ...shifted, revision: rev })).toBe(rev);
  });

  it("returns undefined for partial, loading, or truncated snapshots", () => {
    expect(chatSnapshotRevision({ ...baseChat(), partial: true })).toBeUndefined();
    expect(chatSnapshotRevision({ ...baseChat(), historyLoading: true })).toBeUndefined();
    const withTruncated = baseChat();
    (withTruncated.messages[0] as Record<string, unknown>).truncated = true;
    expect(chatSnapshotRevision(withTruncated)).toBeUndefined();
  });

  it("changes whenever messages, controls, steps, queue, picker, or status change", () => {
    const original = chatSnapshotRevision(baseChat());
    const mutations: Array<(chat: ReturnType<typeof baseChat>) => void> = [
      (c) => { c.status = "active"; },
      (c) => { c.compacting = true; },
      (c) => { c.messages[0]!.text = "Edited"; },
      (c) => { c.messages[0]!.canControl = true; },
      (c) => { c.messages[0]!.resolved = false; },
      (c) => { (c.messages[0] as Record<string, unknown>).approvalGrants = ["session"]; },
      (c) => { (c.messages[0] as Record<string, unknown>).answered = false; },
      (c) => { c.activitySteps[0]!.state = "failed"; },
      (c) => { c.activityHeadline.title = "Searching"; },
      (c) => { c.agents[0]!.status = "completed"; },
      (c) => { c.browserQueue[0]!.state = "sending"; },
      (c) => { c.savedBrowserDrafts[0]!.retired = true; },
      (c) => { c.savedSettings.effort = "high"; },
      (c) => { c.cloudCapabilities.models = ["GPT-6", "GPT-6.2"]; },
      (c) => { c.messages.push({ ...c.messages[0]!, id: "m2" }); },
    ];
    for (const mutate of mutations) {
      const copy = baseChat();
      mutate(copy);
      expect(chatSnapshotRevision(copy)).not.toBe(original);
    }
  });

  it("computes directory revisions sensitive to session changes and order but not picker observedAt", () => {
    const sessions = [
      {
        id: "s1",
        title: "First",
        updatedAt: 10,
        status: "idle",
        pinned: false,
        cloudCapabilities: { revision: "r1", observedAt: 10, scope: { threadId: "s1", host: "chatgpt.com", provider: null, sourceId: "00000000-0000-4000-8000-000000000001", model: "M" }, modelsObservedAt: 10, effortsObservedAt: 10, modelsComplete: true, effortsComplete: true, models: ["M"], efforts: [] },
      },
      { id: "s2", title: "Second", updatedAt: 20, status: "active" },
    ];
    const rev = sessionsDirectoryRevision({ sessions, t3Problem: undefined, nativeDotPreparation: false });
    expect(rev).toMatch(/^[a-f0-9]{64}$/u);
    const noisy = structuredClone(sessions);
    (noisy[0]!.cloudCapabilities as { observedAt: number }).observedAt = 99_999;
    expect(sessionsDirectoryRevision({ sessions: noisy, t3Problem: undefined, nativeDotPreparation: false })).toBe(rev);

    const renamed = structuredClone(sessions);
    renamed[0]!.title = "Renamed";
    expect(sessionsDirectoryRevision({ sessions: renamed })).not.toBe(rev);
    expect(sessionsDirectoryRevision({ sessions: [sessions[1]!, sessions[0]!] })).not.toBe(rev);
    expect(sessionsDirectoryRevision({ sessions, t3Problem: "Unavailable" })).not.toBe(rev);
    expect(sessionsDirectoryRevision({ sessions, nativeDotPreparation: true })).not.toBe(rev);
  });
});
