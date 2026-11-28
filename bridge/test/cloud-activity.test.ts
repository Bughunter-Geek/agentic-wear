import { describe, expect, it } from "vitest";
import { CloudActivity } from "../src/cloud-activity.js";

describe("browser status provenance", () => {
  it("resolves conflicting initial sidebars when the unavailable source expires", () => {
    const activity = new CloudActivity();
    activity.observe("sidebar:a", "directory", "active", 100);
    activity.observe("sidebar:b", "directory", "idle", 101);
    expect(activity.status(101)).toBe("notLoaded");
    activity.observe("sidebar:a", "directory", "active", 60_102);
    expect(activity.status(60_102)).toBe("active");
  });

  it("keeps completed chats known while fresh observations agree after the one-shot event expires", () => {
    const activity = new CloudActivity();
    activity.observe("page:a", "page", "active", 100);
    activity.observe("page:a", "page", "idle", 101);
    activity.observe("terminal", "terminal", "idle", 101);
    activity.observe("page:a", "page", "idle", 60_102);
    expect(activity.status(60_102)).toBe("idle");
    activity.observe("page:a", "page", "notLoaded", 60_103);
    expect(activity.status(60_103)).toBe("notLoaded");
    activity.observe("sidebar:a", "directory", "idle", 60_104);
    expect(activity.status(60_104)).toBe("idle");
    expect(activity.status(120_105)).toBe("notLoaded");
  });

  it("does not treat alternating sidebar sources as repeated activity", () => {
    const activity = new CloudActivity();
    activity.observe("sidebar:a", "directory", "active", 100);
    activity.observe("sidebar:b", "directory", "idle", 101);
    expect(activity.status(101)).toBe("notLoaded"); // conflicting initial observations
    activity.observe("sidebar:a", "directory", "idle", 102);
    expect(activity.status(102)).toBe("idle");
    activity.observe("sidebar:c", "directory", "active", 103);
    activity.observe("sidebar:c", "directory", "active", 104);
    expect(activity.status(104)).toBe("idle");
    expect(activity.observe("sidebar:c", "directory", "active", 105)).toBe(false);
  });

  it("history hydration and other page heartbeats cannot undo a completion", () => {
    const activity = new CloudActivity();
    activity.observe("page:a", "page", "active", 100);
    activity.observe("page:b", "page", "active", 101);
    activity.observe("sidebar:a", "directory", "active", 102);
    activity.observe("sidebar:a", "directory", "idle", 103);
    activity.observe("page:a", "page", "active", 104);
    activity.observe("page:b", "page", "active", 105);
    expect(activity.status(105)).toBe("idle");
    activity.observe("page:a", "page", "idle", 106);
    activity.observe("page:a", "page", "active", 107);
    expect(activity.status(107)).toBe("active");
  });

  it("expires the newest evidence without resurrecting a stale competing state", () => {
    const activity = new CloudActivity();
    activity.observe("sidebar:a", "directory", "active", 100);
    activity.observe("page:a", "page", "idle", 101);
    activity.observe("sidebar:a", "directory", "active", 60_102);
    expect(activity.status(60_102)).toBe("notLoaded");
  });

  it("ignores old frames and distinguishes unavailable history from a status transition", () => {
    const activity = new CloudActivity();
    activity.observe("page:a", "page", "active", 100);
    activity.observe("page:a", "page", "idle", 99);
    expect(activity.status(100)).toBe("active");
    activity.observe("sidebar:a", "directory", "active", 101);
    activity.observe("sidebar:a", "directory", "idle", 102);
    activity.observe("page:a", "page", "notLoaded", 103);
    activity.observe("page:a", "page", "active", 104);
    expect(activity.status(104)).toBe("idle");
  });
});
