import { afterEach, describe, expect, it, vi } from "vitest";
import { BridgeService } from "../src/bridge-service.js";
import { alignCorrectedNames, bareLeadIn, isPolishRequest, questionList, LocalDraftEditor, POLISH_MAX_CHARS, polishGuard, unquoteNumbers } from "../src/draft-editor.js";
import { shouldWakeWatch } from "../src/wake-policy.js";
import { watchPayloadSchema } from "../src/schemas.js";

afterEach(() => vi.unstubAllEnvs());
const MODEL = "qwen3.5:9b";
const reply = (draft: string) => new Response(JSON.stringify({ done: true, done_reason: "stop", message: { content: JSON.stringify({ draft }) } }));
function server(draft: string, resident = true) {
  return vi.fn<typeof fetch>().mockImplementation(async input => String(input).endsWith("/api/ps")
    ? new Response(JSON.stringify({ models: resident ? [{ name: MODEL, model: MODEL }] : [] })) : reply(draft));
}
const chatBody = (request: ReturnType<typeof server>) =>
  JSON.parse(request.mock.calls.find(c => String(c[0]).endsWith("/api/chat"))![1]!.body as string);
const fast = { text: "Okay, so can you fix the login bug and then update the README and add a test?", outcome: "fluid_cleanup" };
const raw = "Okay so um can you fix the login bug and then uh update the readme and add a test.";
// A list under "Can you" is one question, so it ends with "?".
const list = "Can you\n- fix the login bug\n- update the README\n- add a test?";
// The model may still write a colon after a bare opener; the bridge removes it.
const modelList = "Can you:\n- fix the login bug\n- update the README\n- add a test";

describe("automatic prompt polish of a new dictation", () => {
  it("returns the polished prompt, with the polish instructions, thinking off and the editing stage reported", async () => {
    vi.stubEnv("AGENTIC_WEAR_DRAFT_MODEL", MODEL);
    const request = server(modelList); const onEditing = vi.fn(); const onPreparing = vi.fn();
    const fallback = vi.fn(async () => fast);
    const result = await new LocalDraftEditor(request).polish(raw, fallback, { onEditing, onPreparing });
    expect(result).toEqual({ text: list, outcome: "polished" });
    // The fast cleanup only runs when it is needed.
    expect(fallback).not.toHaveBeenCalled();
    expect(onEditing).toHaveBeenCalledTimes(1); expect(onPreparing).not.toHaveBeenCalled();
    const body = chatBody(request);
    expect(body.think).toBe(false);
    expect(body.messages[0].content).toContain("prompt to an AI assistant");
    expect(JSON.parse(body.messages[1].content)).toEqual({ transcript: raw });
  });

  it("says it is preparing when the model has to load first", async () => {
    vi.stubEnv("AGENTIC_WEAR_DRAFT_MODEL", MODEL);
    const onPreparing = vi.fn();
    await new LocalDraftEditor(server(list, false)).polish(raw, () => fast, { onPreparing });
    expect(onPreparing).toHaveBeenCalledTimes(1);
  });

  it("treats a stopped model server as cold (it is started on demand) and gives the load its full time", async () => {
    const timeout = vi.spyOn(AbortSignal, "timeout");
    const onPreparing = vi.fn();
    const down = vi.fn<typeof fetch>().mockRejectedValue(new Error("connect ECONNREFUSED"));
    expect(await new LocalDraftEditor(down).resident()).toBe(false);
    await new LocalDraftEditor(down).polish(raw, () => fast, { onPreparing });
    expect(onPreparing).toHaveBeenCalledTimes(1);
    expect(timeout).toHaveBeenCalledWith(30_000);
    timeout.mockRestore();
  });

  it("bounds the dictation size and the answer length", async () => {
    const request = server(list);
    expect((await new LocalDraftEditor(request).polish("x".repeat(POLISH_MAX_CHARS + 1), () => fast)).outcome).toBe("polish_too_long");
    await new LocalDraftEditor(request).polish(raw, () => fast);
    expect(chatBody(request).options.num_predict).toBeLessThan(768);
    expect(chatBody(request).options.num_ctx).toBe(2048);
  });

  it("falls back to the fast cleanup when the model is unavailable, refuses, or answers instead of polishing", async () => {
    const down = vi.fn<typeof fetch>().mockRejectedValue(new Error("connection refused"));
    expect(await new LocalDraftEditor(down).polish(raw, () => fast)).toMatchObject({ text: fast.text, outcome: "polish_unavailable" });
    const dropped = await new LocalDraftEditor(server("Can you fix the login bug?")).polish(raw, () => fast);
    expect(dropped).toMatchObject({ text: fast.text, outcome: "polish_content_guard" });
    const prohibition = "Refactor the settings screen but don't change any of the strings.";
    expect((await new LocalDraftEditor(server("Refactor the settings screen and change the strings.")).polish(prohibition, () => ({ text: prohibition })))
      .outcome).toBe("polish_prohibition_guard");
    const answer = "Sure! Here is how to fix the login bug. First open the auth module, then check the password validation, then add a guard for empty input and write a regression test that covers it.";
    expect((await new LocalDraftEditor(server(answer)).polish("Fix the login bug.", () => ({ text: "Fix the login bug." }))).outcome).toMatch(/polish_(?:answer|length)_guard/);
  });

  it("never runs two model requests at once: a second polish keeps its fast cleanup", async () => {
    let finish!: (r: Response) => void;
    const request = vi.fn<typeof fetch>().mockImplementation(async input => String(input).endsWith("/api/ps")
      ? new Response(JSON.stringify({ models: [{ name: "llama3.1:latest" }] })) : new Promise<Response>(r => { finish = r; }));
    const editor = new LocalDraftEditor(request);
    const first = editor.polish(raw, () => fast);
    await vi.waitFor(() => expect(request.mock.calls.some(c => String(c[0]).endsWith("/api/chat"))).toBe(true));
    expect(await editor.polish(raw, () => fast)).toMatchObject({ text: fast.text, outcome: "polish_busy" });
    finish(reply(list)); await first;
  });
});

describe("polish guard", () => {
  it("accepts corrected names and spoken numbers written as digits", () => {
    expect(polishGuard("Switch the draft model in Olama from quen three to quen three point five nine b and restart the bridge.",
      "Switch the draft model in Ollama from Qwen 3 to Qwen 3.5 9B and restart the bridge.")).toBeNull();
    expect(alignCorrectedNames("open olama now", "Open Ollama now")).toBe("open ollama now");
    expect(alignCorrectedNames("the cat sat", "the dog sat")).toBe("the cat sat");
  });
  it("accepts a list of the same tasks and still catches a dropped task", () => {
    expect(polishGuard(raw, list)).toBeNull();
    expect(polishGuard("Please rename the config loader. Then bump the version and update the changelog with the release notes.",
      "Please rename the config loader.")).toBe("content_guard");
  });
  it("accepts formatting: backticks, bullets and joined names, also around a don't", () => {
    expect(polishGuard("Refactor auth but don't touch config dot py or the retry logic.",
      "Refactor auth, but don't touch `config.py` or the retry logic.")).toBeNull();
    expect(polishGuard("Refactor the settings screen but don't change any of the strings, keep the same layout, and check it in get hub.",
      "Refactor the settings screen:\n- Don't change any of the strings\n- Keep the same layout\n- Check it in GitHub")).toBeNull();
    expect(polishGuard("Don't touch the cache, no wait, don't touch the database.", "Don't touch the database.")).toBeNull();
  });
  it("accepts German polishes and still catches a lost German negation", () => {
    expect(polishGuard("Ähm also setz das Timeout auf dreißig Sekunden und äh mach halt fünf Retries.",
      "Setz das Timeout auf 30 Sekunden und mach 5 Retries.")).toBeNull();
    expect(polishGuard("Setz das Timeout auf dreißig Sekunden, nein warte, sechzig Sekunden, und fass die Retry-Logik nicht an.",
      "Setz das Timeout auf 60 Sekunden und fass die Retry-Logik nicht an.")).toBeNull();
    expect(polishGuard("Fass die Retry-Logik nicht an und bau das Projekt.", "Fass die Retry-Logik an und bau das Projekt.")).toBe("prohibition_guard");
    expect(polishGuard("Also zuerst baust du die Uhr-App, dann lässt du die Tests laufen und wenn alles grün ist, veröffentlichst du sie privat.",
      "1. Baue die Uhr-App.\n2. Führe die Tests aus.\n3. Wenn alles grün ist, veröffentliche sie privat.")).toBeNull();
    // A translation is not a polish.
    expect(polishGuard("Also zuerst baust du die Uhr-App, dann lässt du die Tests laufen und wenn alles grün ist, veröffentlichst du sie privat.",
      "1. Build the clock app.\n2. Run the tests.\n3. Publish it privately if everything is green.")).not.toBeNull();
  });
  it("rejects answers instead of polishes, even for short prompts", () => {
    expect(polishGuard("Yeah just commit it.", "Sure, I have committed it.")).not.toBeNull();
    expect(polishGuard("Yeah just commit it.", "Just commit it.")).toBeNull();
    expect(polishGuard("Explain how OAuth PKCE works in three bullet points.",
      "OAuth PKCE protects public clients:\n- generate a verifier\n- send its hash\n- prove it at token exchange")).not.toBeNull();
  });
  it("unquotes bare numbers but leaves code", () => {
    expect(unquoteNumbers("Set the timeout to `60` seconds in `config.py`.")).toBe("Set the timeout to 60 seconds in `config.py`.");
  });
});

describe("polish-style voice edits", () => {
  it.each(["Clean it up.", "Uh, can you clean it up please?", "Fix the grammar.", "Make it a list.", "Turn it into bullet points.", "Polish it",
    "Räum das auf.", "Mach eine Liste daraus.", "Korrigier die Grammatik."])(
    "%s is a polish request", said => expect(isPolishRequest(said)).toBe(true));
  it.each(["Make it shorter.", "Make it clearer.", "Change Tuesday to Wednesday.", "Clean up the part about the budget.", "Make it a list of three things and add coffee"])(
    "%s is an ordinary edit", said => expect(isPolishRequest(said)).toBe(false));

  it("polishes the current draft with the spoken request, and keeps it when the polish is refused", async () => {
    const request = server(list);
    const result = await new LocalDraftEditor(request).rewrite("Make it a list.", fast.text);
    expect(result).toMatchObject({ text: list, outcome: "polished_edit" });
    expect(JSON.parse(chatBody(request).messages[1].content)).toEqual({ transcript: fast.text, request: "Make it a list." });
    const refused = await new LocalDraftEditor(server("Fix the bug.")).rewrite("Clean it up.", fast.text);
    expect(refused).toMatchObject({ text: fast.text, outcome: "polish_content_guard" });
  });
});

describe("bridge dictation routing", () => {
  const audioBase64 = Buffer.alloc(2048).toString("base64");
  function service(polish: ReturnType<typeof vi.fn>) {
    const send = vi.fn(), clean = vi.fn(async () => fast);
    const s = Object.create(BridgeService.prototype);
    Object.assign(s, { config: { defaultCwd: "/tmp" }, send, transcriber: { defaultBackend: "fluidvoice", transcribe: async () => raw },
      draftEditor: { rewrite: vi.fn(), polish }, appServer: { reviseDraft: vi.fn() }, fluidCleanup: { clean } });
    return { s, send, clean };
  }
  const create = { version: 1, kind: "transcription.create", threadId: null, backend: "fluidvoice", mimeType: "audio/aac", audioBase64 } as const;

  it("polishes a Fluid Speech Pro dictation when the Watch asks, with the fast cleanup as its fallback, and reports the stages", async () => {
    const polish = vi.fn(async (_t: string, fallback: () => Promise<unknown>, o: { onEditing: () => void; onPreparing: () => void }) => {
      await fallback(); o.onPreparing(); o.onEditing(); return { text: list, outcome: "polished" };
    });
    const { s, send, clean } = service(polish);
    await s.createTranscription({ ...create, requestId: "polish-on", polish: true });
    expect(polish).toHaveBeenCalledWith(raw, expect.any(Function), expect.anything());
    expect(clean).toHaveBeenCalledWith(raw);
    expect(send).toHaveBeenCalledWith(expect.objectContaining({ kind: "draft.model.preparing", requestId: "polish-on" }));
    expect(send).toHaveBeenCalledWith(expect.objectContaining({ kind: "draft.model.editing", requestId: "polish-on" }));
    expect(send).toHaveBeenCalledWith(expect.objectContaining({ kind: "transcription.ready", text: list, rawText: raw }));
  });

  it("keeps the fast cleanup alone for older Watches and when polish is off", async () => {
    const polish = vi.fn();
    const { s, send } = service(polish);
    await s.createTranscription({ ...create, requestId: "polish-off" });
    expect(polish).not.toHaveBeenCalled();
    expect(send).toHaveBeenCalledWith(expect.objectContaining({ kind: "transcription.ready", text: fast.text }));
  });

  it("keeps the stage notices quiet (no wake push) while the text itself still wakes the Watch", () => {
    for (const kind of ["draft.model.preparing", "draft.model.editing", "draft.model.ready"]) expect(shouldWakeWatch(kind)).toBe(false);
    expect(shouldWakeWatch("transcription.ready")).toBe(true);
  });

  it("accepts the polish flag in the Watch protocol and nothing else new", () => {
    expect(watchPayloadSchema.safeParse({ ...create, requestId: "r1", polish: true }).success).toBe(true);
    expect(watchPayloadSchema.safeParse({ ...create, requestId: "r1", polish: "yes" }).success).toBe(false);
    expect(watchPayloadSchema.safeParse({ ...create, requestId: "r1", polishMode: true }).success).toBe(false);
  });
});

describe("list lead-ins", () => {
  it("drops the colon after a bare request opener and keeps a context lead-in", () => {
    expect(bareLeadIn("Can you:\n- a\n- b")).toBe("Can you\n- a\n- b");
    expect(bareLeadIn("Kannst du:\n1. a\n2. b")).toBe("Kannst du\n1. a\n2. b");
    expect(bareLeadIn("For the release build:\n- a\n- b")).toBe("For the release build:\n- a\n- b");
    expect(bareLeadIn("Can you: fix it")).toBe("Can you: fix it");
  });

  it("asks the model to quote on-screen names and to skip the bare-opener colon", async () => {
    vi.stubEnv("AGENTIC_WEAR_DRAFT_MODEL", MODEL);
    const request = server(list);
    await new LocalDraftEditor(request).polish(raw, () => fast);
    const polishInstructions = chatBody(request).messages[0].content as string;
    expect(polishInstructions).toContain("On-screen text");
    expect(polishInstructions).toContain('the "Preparing" label');
    expect(polishInstructions).toContain('gives {"draft":"Can you\\n- rename');
  });
});

describe("question lists", () => {
  it("ends a list under a question opener with one question mark", () => {
    expect(questionList("Can you\n- fix the login bug\n- update the README.")).toBe("Can you\n- fix the login bug\n- update the README?");
    expect(questionList("Can you\n- a\n- b?")).toBe("Can you\n- a\n- b?");
    expect(questionList("Can you\n- a\n- run `pytest --verbose`")).toBe("Can you\n- a\n- run `pytest --verbose`?");
    // Not a question list: a context lead-in, a single item, plain sentences.
    expect(questionList("For the release:\n- a\n- b")).toBe("For the release:\n- a\n- b");
    expect(questionList("Can you\n- a")).toBe("Can you\n- a");
    expect(questionList("Can you check this.\nThanks.")).toBe("Can you check this.\nThanks.");
  });

  it("keeps a voice edit's punctuation as the model wrote it and teaches the edit model lists and continuations", async () => {
    vi.stubEnv("AGENTIC_WEAR_DRAFT_MODEL", MODEL);
    const draft = "Can you\n- fix the login bug\n- add a test?";
    // "Take away the question mark": the edit's result must not get the "?" back.
    const request = server("Can you\n- fix the login bug\n- add a test");
    const edit = await new LocalDraftEditor(request).rewrite("Take away the question mark. We don't need it.", draft);
    expect(edit.text).toBe("Can you\n- fix the login bug\n- add a test");
    const prompt = chatBody(request).messages[0].content as string;
    expect(prompt).toContain("Keep every line break, every list marker");
    expect(prompt).toContain("continuing the message");
    expect(prompt).toContain("Speech carries no question marks");
  });
});

describe("question mark ownership", () => {
  it("adds the list question mark to a new dictation but not to a spoken polish request on a draft", async () => {
    vi.stubEnv("AGENTIC_WEAR_DRAFT_MODEL", MODEL);
    const noMark = "Can you\n- fix the login bug\n- update the README\n- add a test";
    expect((await new LocalDraftEditor(server(noMark)).polish(raw, () => fast)).text).toBe(noMark + "?");
    const edited = await new LocalDraftEditor(server(noMark)).rewrite("Clean it up.", noMark);
    expect(edited.text).toBe(noMark);
  });
});
