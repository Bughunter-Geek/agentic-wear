import { describe, expect, it, vi } from "vitest";
import { LocalDraftEditor } from "../src/draft-editor.js";

const reply = () => new Response(JSON.stringify({ done: true, done_reason: "stop",
  message: { content: JSON.stringify({ draft: "Check the build tomorrow morning." }) } }));
const refused = () => Promise.reject(new TypeError("fetch failed"));

describe("voice edits start the local model server when it is not running", () => {
  it("starts it once, waits for it, and then edits", async () => {
    let up = false;
    const request = vi.fn<typeof fetch>().mockImplementation(async url => {
      if (!up) return refused();
      return String(url).endsWith("/api/tags") ? new Response("{}") : reply();
    });
    const start = vi.fn(async () => { up = true; });
    const result = await new LocalDraftEditor(request, start).rewrite("Make it tomorrow morning.", "Check the build tonight.");
    expect(result.outcome).toBe("accepted");
    expect(result.text).toBe("Check the build tomorrow morning.");
    expect(start).toHaveBeenCalledTimes(1);
  });

  it("does not start anything without a starter, and starts at most once a minute", async () => {
    const request = vi.fn<typeof fetch>().mockImplementation(refused);
    expect((await new LocalDraftEditor(request).rewrite("Make it tomorrow.", "Tonight.")).outcome).toBe("unavailable");
    const start = vi.fn(async () => {});
    const editor = new LocalDraftEditor(request, start);
    expect((await editor.rewrite("Make it tomorrow.", "Tonight.", { modelBudgetMs: 300 })).outcome).toBe("deadline");
    expect((await editor.rewrite("Make it tomorrow.", "Tonight.", { modelBudgetMs: 300 })).outcome).toBe("unavailable");
    expect(start).toHaveBeenCalledTimes(1);
  });
});
