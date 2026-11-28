import { afterEach, describe, expect, it, vi } from "vitest";
import { COLD_EDIT_BUDGET_MS, LocalDraftEditor, targetedEdit } from "../src/draft-editor.js";

afterEach(() => vi.unstubAllEnvs());
const MODEL = "qwen3.5:9b";
const ps = (...names: string[]) => new Response(JSON.stringify({ models: names.map(name => ({ name, model: name })) }));
const reply = (draft: string) => new Response(JSON.stringify({ done: true, done_reason: "stop", message: { content: JSON.stringify({ draft }) } }));
/** Routes the residency probe and chat calls like the local model server. */
function server(resident: boolean, draft = "Book the room for Wednesday at nine.") {
  return vi.fn<typeof fetch>().mockImplementation(async input => String(input).endsWith("/api/ps") ? ps(...(resident ? [MODEL] : ["other:1b"])) : reply(draft));
}
const chats = (request: ReturnType<typeof server>) => request.mock.calls.filter(c => String(c[0]).endsWith("/api/chat"));

describe("edit model preparation notice", () => {
  it("tells the caller once when preparing has to load a model that is not resident", async () => {
    vi.stubEnv("AGENTIC_WEAR_DRAFT_MODEL", MODEL);
    const request = server(false);
    const onPreparing = vi.fn();
    await new LocalDraftEditor(request).prepare(onPreparing);
    expect(onPreparing).toHaveBeenCalledTimes(1);
    expect(chats(request)).toHaveLength(1);
  });

  it("stays quiet when the model is already loaded, or when residency cannot be told", async () => {
    vi.stubEnv("AGENTIC_WEAR_DRAFT_MODEL", MODEL);
    for (const request of [server(true), vi.fn<typeof fetch>().mockImplementation(async input =>
      String(input).endsWith("/api/ps") ? new Response("nope", { status: 500 }) : reply("x"))]) {
      const onPreparing = vi.fn();
      await new LocalDraftEditor(request).prepare(onPreparing);
      expect(onPreparing).not.toHaveBeenCalled();
    }
  });

  it("a plain prepare (foreground warm-up) never probes residency", async () => {
    const request = server(false);
    await new LocalDraftEditor(request).prepare();
    expect(request.mock.calls.every(c => String(c[0]).endsWith("/api/chat"))).toBe(true);
  });

  it("a cold voice edit says it is preparing and gets the cold-start deadline instead of the warm 8 s", async () => {
    vi.stubEnv("AGENTIC_WEAR_DRAFT_MODEL", MODEL);
    const timeout = vi.spyOn(AbortSignal, "timeout");
    const onPreparing = vi.fn();
    const result = await new LocalDraftEditor(server(false)).rewrite("Change it to Tuesday, no wait, Wednesday.", "Book the room for Monday at nine.", { onPreparing });
    expect(result).toMatchObject({ text: "Book the room for Wednesday at nine.", outcome: "accepted" });
    expect(onPreparing).toHaveBeenCalledTimes(1);
    expect(timeout).toHaveBeenCalledWith(COLD_EDIT_BUDGET_MS);
    timeout.mockRestore();
  });

  it("a warm voice edit keeps the 8 s deadline and shows no notice", async () => {
    vi.stubEnv("AGENTIC_WEAR_DRAFT_MODEL", MODEL);
    const timeout = vi.spyOn(AbortSignal, "timeout");
    const onPreparing = vi.fn();
    await new LocalDraftEditor(server(true)).rewrite("Make it Wednesday.", "Book the room for Monday at nine.", { onPreparing });
    expect(onPreparing).not.toHaveBeenCalled();
    expect(timeout).toHaveBeenCalledWith(8_000);
    expect(timeout).not.toHaveBeenCalledWith(COLD_EDIT_BUDGET_MS);
    timeout.mockRestore();
  });
});

describe("voice edit quality changes", () => {
  it("turns thinking off for every model request (hybrid models otherwise think until the deadline)", async () => {
    vi.stubEnv("AGENTIC_WEAR_DRAFT_MODEL", MODEL);
    const request = server(true);
    const editor = new LocalDraftEditor(request);
    await editor.prepare();
    await editor.rewrite("Add that I'll bring coffee.", "I'll be at the office around ten.");
    for (const call of chats(request)) expect(JSON.parse(call[1]!.body as string).think).toBe(false);
  });

  it("leaves pronoun targets and self-corrected replacements to the model", () => {
    expect(targetedEdit("Book the room for Monday at nine.", "Change it to Tuesday, no wait, Wednesday.")).toBeNull();
    expect(targetedEdit("Book the room for Monday at nine.", "Change Monday to Tuesday, no wait, Wednesday.")).toBeNull();
    expect(targetedEdit("Book the room for Monday at nine.", "change this to Friday")).toBeNull();
    expect(targetedEdit("Book the room for Monday at nine.", "Change Monday to Friday.")?.text).toBe("Book the room for Friday at nine.");
  });

  it("explains spoken edit forms to the model: spelled letters, removals, self-corrections", async () => {
    const request = server(true);
    await new LocalDraftEditor(request).rewrite("Katrin is spelled C A T R I N.", "Ask Katrin to review it.");
    const system = JSON.parse(chats(request)[0]![1]!.body as string).messages[0].content as string;
    expect(system).toContain("Spelled letters");
    expect(system).toContain("use only their final choice");
    expect(system).toContain("Do not leave a pronoun in its place");
    expect(system).toContain("Never replace the draft with the instruction itself");
  });
});
