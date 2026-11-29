import { describe, expect, it } from "vitest";
import { updateNotesHeader } from "../src/update-notes.js";

const notes = [{ build: 415, items: [{ kind: "BIG", title: "What’s new", detail: "Shown before installing." }] }];

describe("release notes for an update", () => {
  it("travels as base64 UTF-8 JSON and keeps every character", () => {
    const header = updateNotesHeader(notes)!;
    expect(header).toMatch(/^[A-Za-z0-9+/=]+$/u);
    expect(JSON.parse(Buffer.from(header, "base64").toString("utf8"))).toEqual(notes);
  });
  it("is optional, and refuses anything the relay would reject", () => {
    expect(updateNotesHeader(undefined)).toBeUndefined();
    expect(() => updateNotesHeader([])).toThrow();
    expect(() => updateNotesHeader([{ build: 1, items: [{ kind: "OTHER", title: "a", detail: "b" }] }])).toThrow();
    expect(() => updateNotesHeader([{ ...notes[0], extra: true }])).toThrow();
    const long = Array.from({ length: 12 }, (_, build) => ({ build: build + 1,
      items: Array.from({ length: 12 }, () => ({ kind: "COOL", title: "t", detail: "d".repeat(300) })) }));
    expect(() => updateNotesHeader(long)).toThrow("relay limit");
  });
});
