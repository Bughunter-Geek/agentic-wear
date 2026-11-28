import { describe, expect, it } from "vitest";
import { buildQuestionReplyText, displayUserText, materializeChat, questionReplyItemIds } from "../src/app-server-client.js";

// Exact generated envelope and field names verified in the installed renderer
// and the scoped native metadata probe. All selected text/IDs below are fixtures.
const preamble = '# Response annotations:\n' +
  'Each item contains text selected from an earlier Codex response and may include a user comment. ' +
  'Treat items as Annotation 1, Annotation 2, and so on in array order. Use every selection as context and address every comment. ' +
  'For every annotation you address, include its inline directive `:codex-annotation{index="N"}`, ' +
  'where N is its one-based array position (for example, `:codex-annotation{index="1"}`). Do not use unstructured annotation labels.\n';
const selection = { text: "Keep PRIVATE172; do not restart.", annotation: "Please fix only this.",
  source: { messageId: "private-native-source-id", startOffset: 10, endOffset: 40 } };
const envelope = (entries: unknown = [selection], request = "Keep the same scope.") =>
  `\n${preamble}<response-annotations>\n${JSON.stringify(entries)}\n</response-annotations>\n\n## My request:\n${request}\n`;

describe("173: native response-annotation display projection", () => {
  it("shows the selected quote, comment, and request without generated metadata", () => {
    const result = displayUserText(envelope());
    expect(result).toBe("> Keep PRIVATE172; do not restart.\n\nPlease fix only this.\n\nKeep the same scope.");
    for (const token of ["response-annotations", "messageId", "startOffset", "private-native-source-id", "Each item contains", "codex-annotation", "## My request:"])
      expect(result).not.toContain(token);
  });

  it("preserves multiple selections, line breaks, code indentation, Unicode and negations", () => {
    const entries = [{ text: "if (enabled) {\n  run(173);\n}", annotation: "Nicht ändern — Grüße 👋" },
      { text: "Do not delete 0.3.48." }];
    expect(displayUserText(envelope(entries, "First line\n\nSecond line"))).toBe(
      "> if (enabled) {\n>   run(173);\n> }\n\nNicht ändern — Grüße 👋\n\n> Do not delete 0.3.48.\n\nFirst line\n\nSecond line");
  });

  it("keeps an annotation-only message when the request is empty or absent", () => {
    const expected = "> Keep PRIVATE172; do not restart.\n\nPlease fix only this.";
    expect(displayUserText(envelope([selection], ""))).toBe(expected);
    expect(displayUserText(envelope().split("## My request:")[0]!)).toBe(expected);
  });

  it("supports CRLF transport lines without stripping content words", () => {
    expect(displayUserText(envelope([{ text: "source IDs and response-annotations are literal here", annotation: "Use My request unchanged." }], "Also keep source IDs.").replace(/\n/gu, "\r\n")))
      .toBe("> source IDs and response-annotations are literal here\n\nUse My request unchanged.\n\nAlso keep source IDs.");
  });

  it.each(["```xml\n", "~~~text\n", "> ", "    ", "Example:\n"])("preserves a quoted or code example introduced by %j", prefix => {
    const example = prefix + envelope().trimStart() + (prefix.startsWith("```") ? "```" : prefix.startsWith("~~~") ? "~~~" : "");
    expect(displayUserText(example)).toBe(example.trim());
  });

  it("preserves ordinary prose before an otherwise valid generated envelope", () => {
    const value = "Please explain this format without changing it.\n" + envelope();
    expect(displayUserText(value)).toBe(value.trim());
  });

  it.each([
    { text: 42 }, [{ text: "quote", annotation: 42 }], [{ text: "quote", source: { messageId: "x", startOffset: 2, endOffset: 1 } }],
    [{ text: "quote", arbitrary: "user's content" }], [], [{ text: "valid" }, null],
  ])("preserves malformed or unrecognized annotation payloads (%j)", value => {
    expect(displayUserText(envelope(value))).toBe(envelope(value).trim());
  });

  it("preserves malformed JSON, missing tags, altered preamble and unrelated trailing prose", () => {
    for (const value of [envelope().replace(JSON.stringify([selection]), "[broken"),
      envelope().replace("</response-annotations>", ""), envelope().replace("# Response annotations:", "# Ordinary annotation:"),
      envelope().replace("## My request:", "Some ordinary prose:")]) expect(displayUserText(value)).toBe(value.trim());
  });

  it("keeps literal markup inside selections and comments, including transport/code examples", () => {
    const quote = '<response-annotations>\n</response-annotations>\n<environment_context>example</environment_context>';
    const comment = '<send_user_message_question_reply>quoted example</send_user_message_question_reply>';
    expect(displayUserText(envelope([{ text: quote, annotation: comment }], "Keep the example.")))
      .toBe(quote.split("\n").map(line => `> ${line}`).join("\n") + `\n\n${comment}\n\nKeep the example.`);
  });

  it("preserves question reply IDs and existing answer projection in the actual request", () => {
    const reply = buildQuestionReplyText({ questionItemId: "question-173", questionIndex: 0, question: "Proceed?", answer: "No" });
    const raw = envelope([{ text: "Context" }], reply);
    expect(questionReplyItemIds(raw)).toEqual(["question-173"]);
    expect(displayUserText(raw)).toBe("> Context\n\n> Proceed?\nNo");
  });

  it("projects only the display copy and retains the canonical message used for receipts", () => {
    const raw = envelope();
    const cache = { threadId: "chat", title: "Chat", status: "idle" as const, messages: [{ id: "user", turnId: "turn",
      role: "user" as const, kind: "message" as const, text: raw, phase: "unknown" as const, approvalId: null, canControl: false, resolved: false }] };
    const snapshot = materializeChat(cache);
    expect(snapshot.messages[0]?.text).toBe(displayUserText(raw));
    expect(cache.messages[0]?.text).toBe(raw);
  });
});
