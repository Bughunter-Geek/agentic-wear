import { describe, expect, it, vi } from "vitest";
import { LocalDraftEditor, returnsInstruction } from "../src/draft-editor.js";

const reply = (draft: string) => new Response(JSON.stringify({ done: true, done_reason: "stop", message: { content: JSON.stringify({ draft }) } }));

describe("voice edits of an existing draft", () => {
  it("send the draft and the spoken instruction separately, with the edit prompt", async () => {
    const request = vi.fn<typeof fetch>().mockImplementation(async () => reply("Send the report to Anna."));
    const result = await new LocalDraftEditor(request).rewrite("No, the report should go to Anna and not to Tom.", "Send the report to Tom.");
    expect(result).toMatchObject({ text: "Send the report to Anna.", outcome: "accepted" });
    // A voice edit first asks the model server whether the model is loaded; the edit itself is the chat call.
    const chat = request.mock.calls.find(call => String(call[0]).endsWith("/api/chat"))!;
    const body = JSON.parse(chat[1]!.body as string) as { messages: { content: string }[] };
    expect(JSON.parse(body.messages[1]!.content)).toEqual({ draft: "Send the report to Tom.", instruction: "No, the report should go to Anna and not to Tom." });
    expect(body.messages[0]!.content).toContain("Never replace the draft with the instruction itself");
  });

  it("keep the draft when the model hands back the instruction as the new draft", async () => {
    const said = "No, the report should go to Anna and not to Tom.";
    const request = vi.fn<typeof fetch>().mockImplementation(async () => reply(said));
    const result = await new LocalDraftEditor(request).rewrite(said, "Send the report to Tom.");
    expect(result.text).toBe("Send the report to Tom.");
    expect(result.outcome).toBe("instruction_guard");
    expect(returnsInstruction("Hello there.", "Hello there", "hello there!")).toBe(false);
  });
});
