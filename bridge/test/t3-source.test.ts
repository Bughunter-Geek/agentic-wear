import { BridgeService } from "../src/bridge-service.js";
import { CryptoBox, generateBridgeKeyPair } from "../src/crypto-box.js";
import { generateTestKeyPair, encryptAsWatch, decryptAsWatch } from "./watch-crypto-fixture.js";
import { WebSocketServer } from "ws";
import { digest } from "../src/t3-approval.js";
import { DatabaseSync } from "node:sqlite";
import { mkdirSync, mkdtempSync, rmSync, symlinkSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import {
  T3_SETUP_MARKER, T3DeliveryUncertainError, T3RequestError, T3Source, quotedAnswer, T3UnavailableError, fromT3Id, isT3Id, modelLabel, parseSelection, parseThreadId, statusFrom, t3DispatchRefusal, toT3Id,
  type T3CliResult, type T3CliRunner,
} from "../src/t3-source.js";

let home: string;
let db: DatabaseSync;
let nowMs = Date.parse("2026-11-03T20:00:00.000Z");

const iso = (offsetSeconds: number) => new Date(nowMs + offsetSeconds * 1000).toISOString();

function schema(target: DatabaseSync, options: { version?: number; dropColumn?: boolean } = {}) {
  target.exec(`
    CREATE TABLE orchestration_v2_projection_threads (thread_id TEXT, project_id TEXT, title TEXT, updated_at TEXT, created_at TEXT, archived_at TEXT, deleted_at TEXT, payload_json TEXT);
    CREATE TABLE orchestration_v2_projection_turn_items (turn_item_id TEXT, thread_id TEXT, run_id TEXT, node_id TEXT, ordinal INTEGER, type TEXT, status TEXT, updated_at TEXT, payload_json TEXT);
    CREATE TABLE orchestration_v2_projection_messages (message_id TEXT, thread_id TEXT, run_id TEXT, role TEXT, streaming INTEGER, created_at TEXT, updated_at TEXT, payload_json TEXT);
    CREATE TABLE orchestration_v2_projection_runs (run_id TEXT, thread_id TEXT, ordinal INTEGER, status TEXT${options.dropColumn ? "" : ""});
    CREATE TABLE orchestration_v2_projection_runtime_requests (thread_id TEXT, kind TEXT, status TEXT);
    CREATE TABLE orchestration_v2_projection_metadata (projection_name TEXT, schema_version INTEGER);
    CREATE TABLE projection_projects (project_id TEXT, title TEXT, workspace_root TEXT, deleted_at TEXT, archived_at TEXT, updated_at TEXT);
    INSERT INTO orchestration_v2_projection_metadata VALUES ('thread-projections', ${options.version ?? 2});`);
  if (options.dropColumn) target.exec("ALTER TABLE orchestration_v2_projection_messages DROP COLUMN streaming");
}

function thread(id: string, extra: { project?: string; title?: string; updated?: number; created?: number; archived?: boolean; deleted?: boolean; lineage?: object | null; instance?: string; model?: string } = {}) {
  const payload = { modelSelection: { instanceId: extra.instance ?? "claudeAgent", model: extra.model ?? "claude-opus-5-5" },
    ...(extra.lineage === undefined ? {} : { lineage: extra.lineage }) };
  db.prepare("INSERT INTO orchestration_v2_projection_threads VALUES (?,?,?,?,?,?,?,?)").run(id, extra.project ?? "p1", extra.title ?? `Thread ${id}`,
    iso(extra.updated ?? 0), iso(extra.created ?? -100), extra.archived ? iso(-1) : null, extra.deleted ? iso(-1) : null, JSON.stringify(payload));
}
function message(id: string, threadId: string, role: string, text: string, at: number, extra: { run?: string | null; streaming?: boolean } = {}) {
  db.prepare("INSERT INTO orchestration_v2_projection_messages VALUES (?,?,?,?,?,?,?,?)").run(id, threadId, extra.run === undefined ? "r1" : extra.run, role,
    extra.streaming ? 1 : 0, iso(at), iso(at), JSON.stringify({ text }));
}
const run = (id: string, threadId: string, ordinal: number, status: string) =>
  db.prepare("INSERT INTO orchestration_v2_projection_runs (run_id, thread_id, ordinal, status) VALUES (?,?,?,?)").run(id, threadId, ordinal, status);
/** The columns the real T3 layout has; with them the list orders by conversation activity, not by T3's updated_at. */
const withActivityColumns = () => db.exec("ALTER TABLE orchestration_v2_projection_runs ADD COLUMN requested_at TEXT; ALTER TABLE orchestration_v2_projection_runs ADD COLUMN completed_at TEXT");
const runTimes = (id: string, requested: number, completed: number | null) =>
  db.prepare("UPDATE orchestration_v2_projection_runs SET requested_at = ?, completed_at = ? WHERE run_id = ?").run(iso(requested), completed === null ? null : iso(completed), id);
const item = (id: string, threadId: string, runId: string, type: string, status: string, at: number) =>
  db.prepare("INSERT INTO orchestration_v2_projection_turn_items VALUES (?,?,?,?,?,?,?,?,?)").run(id, threadId, runId, "n1", 1, type, status, iso(at), "{}");

function source(runCli?: T3CliRunner) {
  return new T3Source({ home, now: () => nowMs, sleep: async () => undefined, ...(runCli ? { runCli } : {}) });
}

beforeEach(() => {
  home = mkdtempSync(join(tmpdir(), "t3-source-"));
  mkdirSync(join(home, ".t3", "userdata"), { recursive: true });
  db = new DatabaseSync(join(home, ".t3", "userdata", "statev2.sqlite"));
  db.exec("PRAGMA journal_mode = WAL");
  schema(db);
  db.prepare("INSERT INTO projection_projects VALUES (?,?,?,?,?,?)").run("mcp:x", "Pilot", "/tmp/pilot", null, null, iso(50));
  db.prepare("INSERT INTO projection_projects VALUES (?,?,?,?,?,?)").run("p1", "Main", "/work/main", null, null, iso(-5));
  db.prepare("INSERT INTO projection_projects VALUES (?,?,?,?,?,?)").run("p2", "Other", "/work/other", null, null, iso(-9));
  writeFileSync(join(home, ".t3", "userdata", "model-manifest.json"), JSON.stringify({ manifest: { providers: {
    codex: { models: [{ slug: "gpt-6.1-sol", name: "GPT-6.1 Sol", status: "current" }, { slug: "gpt-5.5", name: "GPT-5.5", status: "legacy" }] },
    claudeAgent: { models: [{ slug: "claude-opus-5-5", name: "Claude Opus 5.5", status: "current" }, { slug: "claude-haiku-5-5", name: "Claude Haiku 5.5", status: "current" }] },
    antigravity: { models: [{ slug: "gemini-3.8-flash-high", name: "Gemini 3.8 Flash (High)", status: "current" }, { slug: "gemini-3.8-flash-low", name: "Gemini 3.8 Flash (Low)", status: "current" }] },
  } } }));
  mkdirSync(join(home, ".t3", "caches"), { recursive: true });
  writeFileSync(join(home, ".t3", "caches", "antigravity.json"), JSON.stringify({ instanceId: "antigravity", driver: "antigravity", enabled: true, status: "ready", supportedRuntimeModes: ["approval-required", "auto-accept-edits", "full-access"], models: ["gemini-3.8-flash", "gemini-4-argon"].map(slug => ({ slug, name: slug, capabilities: { optionDescriptors: [{ id: "thinking_level", type: "select", options: ["low", "medium", "high"].map(id => ({ id })) }] } })) }));
  writeFileSync(join(home, ".t3", "userdata", "settings.json"), JSON.stringify({ favorites: [
    { provider: "claudeAgent", model: "claude-haiku-5-5" }, { provider: "codex", model: "chatgpt-web/gpt-6-pro" }] }));
});
afterEach(() => { db.close(); rmSync(home, { recursive: true, force: true }); });

describe("T3 advertised reasoning options", () => {
  it("exposes Ultra only for the matching cached model and rejects a stale choice", async () => {
    mkdirSync(join(home, ".t3", "caches"), { recursive: true });
    writeFileSync(join(home, ".t3", "caches", "codex.json"), JSON.stringify({ instanceId: "codex", models: [
      { slug: "gpt-6.1-sol", capabilities: { optionDescriptors: [{ id: "reasoningEffort", type: "select", options: [{ id: "low" }, { id: "ultra" }] }] } },
    ] }));
    thread("t", { instance: "codex", model: "gpt-6.1-sol" });
    let dispatched = 0;
    const t3 = new T3Source({ home, now: () => nowMs, dispatchCommand: async () => { dispatched++; } });
    const model = (await t3.catalog()).providers.find(p => p.instanceId === "codex")!.models.find(m => m.model === "gpt-6.1-sol");
    expect(model?.reasoningEfforts).toEqual(["low", "ultra"]);
    await t3.configure("t3:t", { instanceId: "codex", model: "gpt-6.1-sol", effort: "ultra" });
    expect(dispatched).toBe(1);
    await expect(t3.configure("t3:t", { instanceId: "codex", model: "gpt-6.1-sol", effort: "max" })).rejects.toThrow("no longer available");
    expect(dispatched).toBe(1);
  });
});

it("advertises and applies both native Codex speeds without changing reasoning", async () => {
  writeFileSync(join(home, ".t3", "caches", "codex.json"), JSON.stringify({ instanceId: "codex", models: [
    { slug: "gpt-6.1-sol", capabilities: { optionDescriptors: [
      { id: "serviceTier", type: "select", options: [{ id: "default" }, { id: "priority" }] },
    ] } },
  ] }));
  thread("t", { instance: "codex", model: "gpt-6.1-sol" });
  const save = (modelSelection: unknown) => db.prepare(
    "UPDATE orchestration_v2_projection_threads SET payload_json=? WHERE thread_id='t'",
  ).run(JSON.stringify({ modelSelection }));
  save({ instanceId: "codex", model: "gpt-6.1-sol", options: [
    { id: "reasoningEffort", value: "high" }, { id: "fastMode", value: false },
  ] });
  const dispatchCommand = vi.fn(async (command: import("../src/t3-source.js").T3DispatchCommand) => {
    if (command.type === "thread.model-selection.set") save(command.modelSelection);
  });
  const t3 = new T3Source({ home, now: () => nowMs, dispatchCommand, sleep: async () => {} });
  const model = (await t3.catalog()).providers.find(p => p.instanceId === "codex")!.models.find(m => m.model === "gpt-6.1-sol");
  expect(model?.codexSpeed).toBe(true);
  for (const serviceTier of ["priority", "default"] as const) {
    await t3.configure("t3:t", { instanceId: "codex", model: "gpt-6.1-sol", serviceTier });
    expect(dispatchCommand).toHaveBeenLastCalledWith(expect.objectContaining({ modelSelection: {
      instanceId: "codex", model: "gpt-6.1-sol",
      options: [{ id: "reasoningEffort", value: "high" }, { id: "serviceTier", value: serviceTier }],
    } }));
  }
  await expect(t3.configure("t3:t", { instanceId: "claudeAgent", model: "claude-haiku-5-5", serviceTier: "priority" }))
    .rejects.toThrow("no longer offers");
  expect(dispatchCommand).toHaveBeenCalledTimes(2);
  t3.close();
});

describe("T3 chat list", () => {
  it("lists top-level chats and forks, hides subagents, newest first, with provider and model", async () => {
    thread("a", { updated: -10, title: "Older" });
    thread("b", { updated: -1, title: "Newest", instance: "codex", model: "gpt-6.1-sol" });
    thread("c", { archived: true });
    thread("d", { deleted: true });
    thread("e", { lineage: { parentThreadId: "a", relationshipToParent: "subagent" } });
    thread("f", { lineage: { parentThreadId: null, relationshipToParent: null }, updated: -5 });
    thread("g", { lineage: { parentThreadId: "a", relationshipToParent: "fork" }, updated: -3, title: "Forked continuation" });
    thread("h", { lineage: { parentThreadId: "a", relationshipToParent: "fork" }, updated: -2, archived: true });
    const sessions = await source().sessions();
    expect(sessions.map(item => item.id)).toEqual(["t3:b", "t3:g", "t3:f", "t3:a"]);
    expect(sessions[0]).toMatchObject({ source: "t3", canAcceptDirectInput: true, ownedByWear: false, title: "Newest", status: "idle",
      t3: { instanceId: "codex", provider: "Codex", model: "gpt-6.1-sol", modelLabel: "GPT-6.1 Sol", project: "Main" } });
    expect(sessions[0]!.updatedAt).toBe(nowMs - 1000);
  });

  it("uses the display name you gave a provider instance", async () => {
    writeFileSync(join(home, ".t3", "userdata", "settings.json"), JSON.stringify({ providerInstances: { codex_second: { driver: "codex", displayName: "Codex Archiv" } } }));
    thread("a", { instance: "codex_second", model: "gpt-6.1-sol" });
    expect((await source().sessions())[0]!.t3?.provider).toBe("Codex Archiv");
  });

  it("times a chat by its real activity, not by T3's rewritten updated_at", async () => {
    withActivityColumns();
    // T3 housekeeping (auto-settle, import, a cancelled question) stamped both threads "just now".
    thread("old", { updated: -1, created: -90_000, title: "Touched by T3" }); run("r-old", "old", 1, "completed"); runTimes("r-old", -7_300, -7_200);
    message("m-old", "old", "assistant", "done", -7_200, { run: "r-old" });
    item("i-old", "old", "r-old", "user_input_request", "cancelled", -2);
    item("i-int", "old", "r-old", "run_interrupt_request", "completed", -3);
    thread("fresh", { updated: -50, created: -90_000, title: "Really active" }); run("r-fresh", "fresh", 1, "completed"); runTimes("r-fresh", -130, -60);
    message("m-fresh", "fresh", "assistant", "hello", -60, { run: "r-fresh" });
    thread("empty", { updated: -4, title: "No turns yet" });
    const sessions = await source().sessions();
    const times = Object.fromEntries(sessions.map(item => [item.id, item.updatedAt]));
    expect(times["t3:old"]).toBe(nowMs - 7_200_000);
    expect(times["t3:fresh"]).toBe(nowMs - 60_000);
    expect(times["t3:empty"]).toBe(nowMs - 100_000);
    expect(sessions.map(item => item.id)).toEqual(["t3:fresh", "t3:empty", "t3:old"]);
  });

  it("counts live work in the latest run as activity but ignores cancelled or interrupted items", async () => {
    withActivityColumns();
    thread("busy", { updated: -1, created: -90_000 }); run("r1", "busy", 1, "running"); runTimes("r1", -3_700, null);
    message("m1", "busy", "user", "go", -3_600, { run: "r1" });
    item("i1", "busy", "r1", "command_execution", "completed", -30);
    item("i2", "busy", "r1", "approval_request", "cancelled", -5);
    item("i3", "busy", "r1", "reasoning", "interrupted", -4);
    expect((await source().sessions())[0]!.updatedAt).toBe(nowMs - 30_000);
  });

  it("marks a chat with a pending permission request as needing approval, and one with a pending question as waiting for an answer", async () => {
    thread("cmd"); run("r1", "cmd", 1, "running");
    db.prepare("INSERT INTO orchestration_v2_projection_runtime_requests VALUES (?,?,?)").run("cmd", "command", "pending");
    thread("elicit"); run("r2", "elicit", 1, "running");
    db.prepare("INSERT INTO orchestration_v2_projection_runtime_requests VALUES (?,?,?)").run("elicit", "mcp-elicitation", "pending");
    thread("ask"); run("r3", "ask", 1, "running");
    db.prepare("INSERT INTO orchestration_v2_projection_runtime_requests VALUES (?,?,?)").run("ask", "user_input", "pending");
    thread("done"); run("r4", "done", 1, "completed");
    db.prepare("INSERT INTO orchestration_v2_projection_runtime_requests VALUES (?,?,?)").run("done", "command", "resolved");
    thread("plain"); run("r5", "plain", 1, "running");
    const byId = Object.fromEntries((await source().sessions()).map(item => [item.id, item]));
    expect(byId["t3:cmd"]).toMatchObject({ status: "active", attention: "approval" });
    expect(byId["t3:elicit"]).toMatchObject({ attention: "approval" });
    expect(byId["t3:ask"]).toMatchObject({ status: "active", attention: "question" });
    expect(byId["t3:done"]!.attention).toBeUndefined();
    expect(byId["t3:plain"]!.attention).toBeUndefined();
  });

  it("maps run and pending-request state to status", async () => {
    thread("run"); run("r1", "run", 1, "running");
    thread("bad"); run("r2", "bad", 1, "completed"); run("r3", "bad", 2, "failed");
    thread("ask"); run("r4", "ask", 1, "completed");
    db.prepare("INSERT INTO orchestration_v2_projection_runtime_requests VALUES (?,?,?)").run("ask", "user_input", "pending");
    const status = Object.fromEntries((await source().sessions()).map(item => [item.id, item.status]));
    expect(status).toEqual({ "t3:run": "active", "t3:bad": "error", "t3:ask": "active" });
    expect(statusFrom(null, 0)).toBe("idle");
    expect(statusFrom("queued", 0)).toBe("active");
    expect(statusFrom("completed", 0)).toBe("idle");
    expect(statusFrom("failed", 0)).toBe("error");
  });
});

describe("T3 held queue", () => {
  it("reports the failed turn, not the message T3 holds back behind it", async () => {
    db.exec("ALTER TABLE orchestration_v2_projection_runs ADD COLUMN payload_json TEXT");
    const payload = (id: string, value: object) => db.prepare("UPDATE orchestration_v2_projection_runs SET payload_json = ? WHERE run_id = ?").run(JSON.stringify(value), id);
    thread("held"); run("h1", "held", 1, "failed"); run("h2", "held", 2, "queued"); payload("h2", { queueHeld: true });
    thread("done"); run("d1", "done", 1, "completed"); run("d2", "done", 2, "queued"); payload("d2", { queueHeld: true });
    thread("next"); run("n1", "next", 1, "failed"); run("n2", "next", 2, "queued"); payload("n2", { queueHeld: false });
    thread("wait"); run("w1", "wait", 1, "running"); run("w2", "wait", 2, "queued"); payload("w2", {});
    const t3 = source();
    const status = Object.fromEntries((await t3.sessions()).map(item => [item.id, item.status]));
    expect(status).toEqual({ "t3:held": "error", "t3:done": "idle", "t3:next": "active", "t3:wait": "active" });
    expect((await t3.chatSnapshot("t3:held")).status).toBe("error");
  });
});

describe("T3 chat reading", () => {
  it("keeps attachment-only messages and delivers only images referenced in the requested thread", async () => {
    const assets = join(home, ".t3", "userdata", "attachments");
    const snapshots = join(home, ".t3", "userdata", "browser-artifacts");
    mkdirSync(assets);
    mkdirSync(snapshots);
    const png = Buffer.from("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jQ9sAAAAASUVORK5CYII=", "base64");
    writeFileSync(join(assets, "upload.png"), png);
    writeFileSync(join(snapshots, "prototype.png"), png);
    const outside = join(home, "outside.png");
    writeFileSync(outside, png);
    symlinkSync(outside, join(snapshots, "escaped.png"));
    thread("media");
    thread("another");
    message("image-only", "media", "user", "", 1);
    db.prepare("UPDATE orchestration_v2_projection_messages SET payload_json=? WHERE message_id=?")
      .run(JSON.stringify({ text: "", attachments: [{ type: "image", id: "upload", name: "Reference.png", mimeType: "image/png" }] }), "image-only");
    message("preview", "media", "assistant",
      `![Prototype preview](<${join(snapshots, "prototype.png")}>)
![Outside](<${outside}>)
![External](https://outside.example/test.png)
![Escape](<${join(snapshots, "escaped.png")}>)`, 2);
    const t3 = source();
    try {
      const snapshot = await t3.chatSnapshot(toT3Id("media"));
      const [attached] = snapshot.messages.find(m => m.id === "image-only")?.images ?? [];
      const [preview, escaped] = snapshot.messages.find(m => m.id === "preview")?.images ?? [];
      expect(attached?.label).toBe("Reference.png");
      expect(preview?.prototype).toBe(true);
      expect(escaped?.label).toBe("Escape");
      expect(snapshot.messages.flatMap(m => m.images ?? [])).toHaveLength(3);
      await expect(t3.chatImage(toT3Id("another"), preview!.id, true)).rejects.toThrow("Image unavailable");
      await expect(t3.chatImage(toT3Id("media"), escaped!.id, false)).rejects.toThrow("Image unavailable");
      if (process.platform === "darwin") {
        for (const [imageId, thumbnail] of [[attached!.id, true], [preview!.id, false]] as const) {
          const bytes = Buffer.from(await t3.chatImage(toT3Id("media"), imageId, thumbnail), "base64");
          expect(bytes.subarray(0, 3).toString("hex")).toBe("ffd8ff");
        }
      }
    } finally { t3.close(); }
  });
  it("returns ordered messages, marks streaming replies and explains a waiting question", async () => {
    thread("t"); run("r1", "t", 1, "running");
    message("m1", "t", "user", "Hello", -30);
    message("m2", "t", "assistant", "Working on it", -20, { streaming: true });
    message("m3", "t", "system", "ignored", -10);
    message("m4", "t", "assistant", "   ", -5);
    db.prepare("INSERT INTO orchestration_v2_projection_runtime_requests VALUES (?,?,?)").run("t", "user_input", "pending");
    const snapshot = await source().chatSnapshot("t3:t");
    expect(snapshot.threadId).toBe("t3:t");
    expect(snapshot.status).toBe("active");
    expect(snapshot.messages.map(item => [item.role, item.text, item.phase])).toEqual([
      ["user", "Hello", "unknown"], ["assistant", "Working on it", "commentary"],
      ["assistant", "T3 Code is waiting for your answer. Open T3 Code to reply.", "final_answer"]]);
    expect(snapshot.messages.every(item => item.kind === "message" && !item.canControl && item.approvalId === null)).toBe(true);
    expect(snapshot.paragraphs.map(item => item.text)).toEqual(["Working on it", "T3 Code is waiting for your answer. Open T3 Code to reply."]);
    // Still being written: not settled, so the Watch does not read it as a finished update yet.
    expect(snapshot.messages.find(item => item.text === "Working on it")?.settled).toBeUndefined();
  });

  it("marks finished assistant messages as settled during a turn", async () => {
    thread("u"); run("r1", "u", 1, "running");
    message("q", "u", "user", "Check the logs", -30, { run: "r1" });
    message("upd", "u", "assistant", "The bridge restarted twice.", -20, { run: "r1", streaming: false });
    message("live", "u", "assistant", "Now checking why", -10, { run: "r1", streaming: true });
    const snapshot = await source().chatSnapshot("t3:u");
    expect(snapshot.messages.map(item => [item.text, item.settled ?? false])).toEqual([
      ["Check the logs", false], ["The bridge restarted twice.", true], ["Now checking why", false]]);
  });

  it("hides the setup turn of a chat started with a chosen effort, and its reply", async () => {
    thread("s"); run("r1", "s", 1, "completed"); run("r2", "s", 2, "running");
    message("m1", "s", "user", "[Agentic Wear setup] Preparing this chat. Reply with only the word \"ready\" and do nothing else.", -40, { run: "r1" });
    message("m2", "s", "assistant", "ready", -35, { run: "r1" });
    message("m3", "s", "user", "Real question", -20, { run: "r2" });
    message("m4", "s", "assistant", "Working", -10, { run: "r2", streaming: true });
    const snapshot = await source().chatSnapshot("t3:s");
    expect(snapshot.messages.map(item => item.text)).toEqual(["Real question", "Working"]);
    expect(snapshot.paragraphs.map(item => item.text)).toEqual(["Working"]);
  });

  it("rejects a missing chat and changes the fingerprint when a message arrives", async () => {
    thread("t");
    const t3 = source();
    await expect(t3.chatSnapshot("t3:missing")).rejects.toThrow("no longer available");
    const before = await t3.fingerprint("t3:t");
    message("m1", "t", "user", "Hi", 5);
    expect(await t3.fingerprint("t3:t")).not.toBe(before);
  });

  it("normalizes percent-encoded and oversized T3 ids, pairs null-run turns, and stamps watchRequestId", async () => {
    thread("t");
    run("run:thread:import%3Acodex%3A01a17814:ordinal:15", "t", 1, "completed");
    const longMsgId = "message:provider:antigravity:native-turn:provider-thread%3Aprovider%3Aantigravity%3Anative-thread%3Apending%253Arun%253A" + "x".repeat(140);
    message("u-null", "t", "user", "Imported prompt", -40, { run: null });
    message("a-null", "t", "assistant", "Imported reply", -35, { run: null });
    message("u-live", "t", "user", "Watch prompt", -20, { run: "run:thread:import%3Acodex%3A01a17814:ordinal:15" });
    message(longMsgId, "t", "assistant", "First step", -15, { run: "run:thread:import%3Acodex%3A01a17814:ordinal:15", streaming: false });
    message("a-final", "t", "assistant", "Final answer", -10, { run: "run:thread:import%3Acodex%3A01a17814:ordinal:15", streaming: false });
    const t3 = source(async () => ({ code: 0, stdout: JSON.stringify({ messageId: "u-live" }), stderr: "", timedOut: false }));
    await t3.send("t3:t", "Watch prompt");
    t3.noteWatchRequest("t3:t", "watch-req-1");
    const snapshot = await t3.chatSnapshot("t3:t");
    const safeRe = /^[A-Za-z0-9_.:-]{1,128}$/u;
    for (const item of snapshot.messages) {
      expect(safeRe.test(item.id)).toBe(true);
      expect(safeRe.test(item.turnId)).toBe(true);
    }
    for (const p of snapshot.paragraphs) {
      expect(safeRe.test(p.id)).toBe(true);
    }
    expect(snapshot.messages[0]?.turnId).toBe(snapshot.messages[1]?.turnId);
    expect(snapshot.messages[2]?.watchRequestId).toBe("watch-req-1");
    expect(snapshot.messages[3]?.phase).toBe("commentary");
    expect(snapshot.messages[4]?.phase).toBe("final_answer");
  });
});

describe("T3 tool steps and cancelled runs", () => {
  const tool = (id: string, runId: string, type: string, status: string, at: number, extra: object = {}) =>
    db.prepare("INSERT INTO orchestration_v2_projection_turn_items VALUES (?,?,?,?,?,?,?,?,?)").run(id, "t", runId, `node:${id}`, 1, type, status, iso(at),
      JSON.stringify({ startedAt: iso(at), parentItemId: null, ...extra }));
  it("shows commands, reads, edits and tools as Codex-style steps without arguments, paths or output", async () => {
    thread("t"); run("r1", "t", 1, "completed");
    message("u", "t", "user", "Fix it", -40, { run: "r1" }); message("a", "t", "assistant", "Done", -5, { run: "r1" });
    tool("c1", "r1", "command_execution", "completed", -30, { input: "/bin/zsh -lc \"python3 secret_script.py --token abc\"", output: "private output", exitCode: 0 });
    tool("c2", "r1", "dynamic_tool", "completed", -25, { toolName: "Read", input: { file_path: "/Users/me/private.txt" } });
    tool("c3", "r1", "file_change", "failed", -20, { fileName: "/Users/me/app.kt" });
    tool("c4", "r1", "command_execution", "completed", -15, { input: "make release", exitCode: 2 });
    tool("c5", "r1", "dynamic_tool", "completed", -12, { toolName: "mcp__t3-code__html_render" });
    tool("c6", "r1", "command_execution", "completed", -11, { input: "/bin/zsh -lc 'cd \"/Users/me/repo\" && B=1 && export X=2 && ./gradlew test'", exitCode: 0 });
    tool("child", "r1", "command_execution", "completed", -10, { input: "ls", parentItemId: "c5" });
    const steps = (await source().chatSnapshot("t3:t")).activitySteps!;
    expect(steps.map(s => [s.icon, s.title, s.state, s.afterMessageId])).toEqual([
      ["terminal", "Ran Python", "completed", "u"],
      ["file", "Read a file", "completed", "u"],
      ["file", "Edited files", "failed", "u"],
      ["terminal", "Ran a build", "failed", "u"],
      ["tool", "Used a tool", "completed", "u"],
      ["terminal", "Ran Gradle", "completed", "u"],
    ]);
    expect(JSON.stringify(steps)).not.toMatch(/secret_script|abc|private|app\.kt|make release|repo/u);
  });
  it("sends the newest 48 steps and notices step-only changes in the fingerprint", async () => {
    thread("t"); run("r1", "t", 1, "running");
    message("u", "t", "user", "Go", -200, { run: "r1" });
    for (let i = 0; i < 60; i++) tool(`s${i}`, "r1", "command_execution", "completed", -150 + i, { input: "git status" });
    const t3 = source();
    const steps = (await t3.chatSnapshot("t3:t")).activitySteps!;
    expect(steps).toHaveLength(48);
    expect(steps.at(-1)!.title).toBe("Ran Git");
    const before = await t3.fingerprint("t3:t");
    tool("s60", "r1", "command_execution", "running", 0, { input: "npm test" });
    const started = await t3.fingerprint("t3:t");
    expect(started).not.toBe(before);
    db.prepare("UPDATE orchestration_v2_projection_turn_items SET status='completed', updated_at=? WHERE turn_item_id='s60'").run(iso(5));
    expect(await t3.fingerprint("t3:t")).not.toBe(started);
    expect((await t3.chatSnapshot("t3:t")).activitySteps!.at(-1)).toMatchObject({ title: "Ran npm", state: "completed" });
  });
  it("keeps a running step live only while its turn runs", async () => {
    thread("t"); run("r1", "t", 1, "running");
    message("u", "t", "user", "Go", -40, { run: "r1" });
    tool("c1", "r1", "command_execution", "running", -10, { input: "git status" });
    expect((await source().chatSnapshot("t3:t")).activitySteps).toMatchObject([{ title: "Running Git", state: "running" }]);
    db.prepare("UPDATE orchestration_v2_projection_runs SET status='completed' WHERE run_id='r1'").run();
    expect((await source().chatSnapshot("t3:t")).activitySteps).toMatchObject([{ title: "Running Git · stopped", state: "stopped" }]);
  });
  it("a cancelled queued run (e.g. a capture folded into the turn) does not end the running turn's status", async () => {
    thread("t"); run("r1", "t", 1, "running"); run("r2", "t", 2, "cancelled");
    message("u", "t", "user", "Work", -40, { run: "r1" });
    expect((await source().sessions())[0]?.status).toBe("active");
    expect((await source().chatSnapshot("t3:t")).status).toBe("active");
    db.prepare("UPDATE orchestration_v2_projection_runs SET status='completed' WHERE run_id='r1'").run();
    expect((await source().chatSnapshot("t3:t")).status).toBe("idle");
  });
});

describe("T3 compaction", () => {
  it("reports only the active root run and records completed items beside the right message", async () => {
    thread("t"); run("r1", "t", 1, "running");
    message("u", "t", "user", "Question", -40); message("a", "t", "assistant", "Before", -20);
    const put = (id: string, status: string, ordinal: number, runId = "r1", node = "node:root") =>
      db.prepare("INSERT INTO orchestration_v2_projection_turn_items VALUES (?,?,?,?,?,?,?,?,?)").run(id, "t", runId, node, ordinal, "compaction", status, iso(ordinal), JSON.stringify({startedAt: iso(-10)}));
    const t3 = source(); await t3.sessions(); const before = await t3.fingerprint("t3:t");
    await t3.sessions();
    put("c1", "running", 1);
    expect(await t3.fingerprint("t3:t")).not.toBe(before);
    expect((await t3.chatSnapshot("t3:t")).compacting).toBe(true);
    expect((await t3.sessions())[0]?.compacting).toBe(true);
    db.prepare("UPDATE orchestration_v2_projection_turn_items SET status='completed', updated_at=? WHERE turn_item_id='c1'").run(iso(2));
    await t3.fingerprint("t3:t");
    expect((await t3.sessions())[0]?.compacting).not.toBe(true);
    const after = await t3.chatSnapshot("t3:t");
    expect(after.compacting).not.toBe(true);
    expect(after.activitySteps).toEqual([{ id: "c1", turnId: "r1", icon: "tool", title: "Compacted session", state: "completed", afterMessageId: "a" }]);
    put("child", "running", 3, "r1", "node:child");
    expect((await t3.chatSnapshot("t3:t")).compacting).not.toBe(true);
    put("interrupted", "interrupted", 4);
    expect((await t3.chatSnapshot("t3:t")).activitySteps).toHaveLength(1);
    run("r2", "t", 2, "completed"); put("old", "running", 5);
    expect((await t3.chatSnapshot("t3:t")).compacting).not.toBe(true);
  });
  it("says when a running turn waits for a secret card on the desktop, for every provider's tool name", async () => {
    thread("t"); run("r1", "t", 1, "running");
    message("u", "t", "user", "Build it", -40); message("a", "t", "assistant", "Asking for the password", -20);
    const tool = (id: string, toolName: string, status: string, runId = "r1") =>
      db.prepare("INSERT INTO orchestration_v2_projection_turn_items VALUES (?,?,?,?,?,?,?,?,?)").run(id, "t", runId, "node:x", 1, "dynamic_tool", status, iso(1), JSON.stringify({ toolName }));
    const t3 = source();
    tool("other", "mcp__mnemos__mnemos_recall", "running");
    expect((await t3.sessions())[0]?.attention).toBeUndefined();
    const before = await t3.fingerprint("t3:t");
    for (const name of ["mcp__t3-code__request_secret", "t3-code.request_secret", "Run mcp_t3-code_request_secret"]) {
      tool(name, name, "running");
      expect(await t3.fingerprint("t3:t")).not.toBe(before);
      expect((await t3.sessions())[0]).toMatchObject({ status: "active", attention: "secret" });
      expect((await t3.chatSnapshot("t3:t")).messages.at(-1)?.text).toBe("T3 Code needs a secret on the desktop. Enter it there to continue.");
      db.prepare("UPDATE orchestration_v2_projection_turn_items SET status='completed' WHERE turn_item_id=?").run(name);
      await t3.fingerprint("t3:t");
      expect((await t3.sessions())[0]?.attention).toBeUndefined();
    }
    // A pending approval decides first; a call left open by an earlier or finished run never counts.
    tool("open", "t3-code.request_secret", "running");
    db.prepare("INSERT INTO orchestration_v2_projection_runtime_requests VALUES (?,?,?)").run("t", "command", "pending");
    await t3.fingerprint("t3:t");
    expect((await t3.sessions())[0]?.attention).toBe("approval");
    db.prepare("UPDATE orchestration_v2_projection_runtime_requests SET status='resolved'").run();
    run("r2", "t", 2, "completed"); await t3.fingerprint("t3:t");
    expect((await t3.sessions())[0]?.attention).toBeUndefined();
    expect((await t3.chatSnapshot("t3:t")).messages.some(m => m.text.includes("secret"))).toBe(false);
  });
  it("marks steering and still-queued user messages", async () => {
    thread("t"); run("r1", "t", 1, "running"); run("r2", "t", 2, "queued");
    message("u1", "t", "user", "Build it", -50, { run: "r1" });
    message("u2", "t", "user", "Also add tests", -40, { run: "r1" });
    message("a1", "t", "assistant", "Working on it", -30, { run: "r1" });
    message("u3", "t", "user", "Then publish", -20, { run: "r2" });
    const item = (id: string, messageId: string, intent: string) =>
      db.prepare("INSERT INTO orchestration_v2_projection_turn_items VALUES (?,?,?,?,?,?,?,?,?)").run(id, "t", "r1", "node:x", 1, "user_message", "completed", iso(1), JSON.stringify({ messageId, inputIntent: intent }));
    item("i1", "u1", "turn_start"); item("i2", "u2", "steer");
    const byId = Object.fromEntries((await source().chatSnapshot("t3:t")).messages.map(m => [m.id, m.delivery]));
    expect(byId).toEqual({ u1: undefined, u2: "steer", a1: undefined, u3: "queued" });
    db.prepare("UPDATE orchestration_v2_projection_runs SET status='running' WHERE run_id='r2'").run();
    expect((await source().chatSnapshot("t3:t")).messages.find(m => m.id === "u3")?.delivery).toBeUndefined();
  });
  it("continues to read chats when the optional timeline is unavailable", async () => {
    db.exec("DROP TABLE orchestration_v2_projection_turn_items"); thread("t");
    expect((await source().chatSnapshot("t3:t")).activitySteps).toEqual([]);
  });
});

describe("T3 availability", () => {
  it("reports a changed data layout instead of guessing", async () => {
    db.close();
    rmSync(join(home, ".t3", "userdata", "statev2.sqlite"), { force: true });
    rmSync(join(home, ".t3", "userdata", "statev2.sqlite-wal"), { force: true });
    rmSync(join(home, ".t3", "userdata", "statev2.sqlite-shm"), { force: true });
    db = new DatabaseSync(join(home, ".t3", "userdata", "statev2.sqlite"));
    schema(db, { version: 3 });
    const t3 = source();
    expect(await t3.available()).toEqual({ ok: false, reason: expect.stringContaining("changed its data layout") });
    await expect(t3.sessions()).rejects.toBeInstanceOf(T3UnavailableError);
  });

  it("reports a missing column", async () => {
    db.close();
    for (const suffix of ["", "-wal", "-shm"]) rmSync(join(home, ".t3", "userdata", `statev2.sqlite${suffix}`), { force: true });
    db = new DatabaseSync(join(home, ".t3", "userdata", "statev2.sqlite"));
    schema(db, { dropColumn: true });
    expect((await source().available()).ok).toBe(false);
  });

  it("reports missing T3 data", async () => {
    rmSync(join(home, ".t3"), { recursive: true, force: true });
    expect(await source().available()).toEqual({ ok: false, reason: "T3 Code data was not found on this Mac." });
  });
});

describe("T3 model catalog", () => {
  it("lists favourites first, current models, in-use models, and project default", async () => {
    thread("a", { instance: "antigravity", model: "gemini-4-argon-high" });
    thread("b", { instance: "codex", model: "gpt-6.1-terra" });
    thread("c", { instance: "codex", model: "chatgpt-web/effort" });
    thread("d", { instance: "codex", model: "gpt-5.5" });
    const catalog = await source().catalog("/work/other");
    const byId = Object.fromEntries(catalog.providers.map(item => [item.instanceId, item.models.map(model => model.model)]));
    expect(catalog.providers.map(item => item.label)).toEqual(["Codex", "Claude", "Antigravity"]);
    expect(byId["claudeAgent"]).toEqual(["claude-haiku-5-5", "claude-opus-5-5"]);
    expect(byId["codex"]).toEqual(["chatgpt-web/gpt-6-pro", "gpt-6.1-sol", "gpt-6.1-terra"]);
    expect(byId["antigravity"]).toEqual(["gemini-3.8-flash", "gemini-4-argon"]);
    expect(catalog.providers[1]!.models[0]).toEqual({ model: "claude-haiku-5-5", label: "Claude Haiku 5.5" });
    expect(catalog.providers[2]!.models[1]!.label).toBe("gemini-4-argon");
    expect(catalog.project).toEqual({ id: "p2", title: "Other" });
    expect((await source().catalog()).project).toEqual({ id: "p1", title: "Main" });
    expect(catalog.projects).toEqual([{ id: "p1", title: "Main" }, { id: "p2", title: "Other" }]);
  });

  it("offers an extra provider instance such as a second Codex account, with its own favourites and display name", async () => {
    writeFileSync(join(home, ".t3", "userdata", "settings.json"), JSON.stringify({
      providerInstances: { codex_second: { driver: "codex", displayName: "Codex Archiv" }, mystery: { driver: "unknown-driver", displayName: "Nope" } },
      favorites: [{ provider: "codex_second", model: "chatgpt-web/gpt-6-pro" }, { provider: "codex", model: "gpt-6.1-terra" }] }));
    thread("x", { instance: "codex_second", model: "gpt-6.1-terra" });
    const catalog = await source().catalog();
    const second = catalog.providers.find(item => item.instanceId === "codex_second");
    expect(catalog.providers.map(item => item.instanceId)).toEqual(["codex", "claudeAgent", "antigravity", "codex_second"]);
    expect(second?.label).toBe("Codex Archiv");
    expect(second?.models.map(model => model.model)).toEqual(["chatgpt-web/gpt-6-pro", "gpt-6.1-sol", "gpt-6.1-terra"]);
    expect(catalog.providers.find(item => item.instanceId === "codex")?.models.map(model => model.model)).toEqual(["gpt-6.1-terra", "gpt-6.1-sol"]);
  });

  it("offers each driver's own permission names: Codex three, Claude four, an extra Codex instance the Codex three", async () => {
    writeFileSync(join(home, ".t3", "userdata", "settings.json"), JSON.stringify({
      providerInstances: { codex_second: { driver: "codex", displayName: "Codex Archiv" } } }));
    thread("pm1", { instance: "codex", model: "gpt-6.1-terra" });
    thread("pm2", { instance: "claudeAgent", model: "claude-haiku-5-5" });
    thread("pm3", { instance: "codex_second", model: "gpt-6.1-terra" });
    const catalog = await source().catalog();
    const provider = (id: string) => catalog.providers.find(item => item.instanceId === id);
    expect(provider("codex")?.driver).toBe("codex");
    expect(provider("codex")?.runtimeModes).toEqual(["approval-required", "auto", "full-access"]);
    expect(provider("claudeAgent")?.runtimeModes).toEqual(["approval-required", "auto-accept-edits", "auto", "full-access"]);
    expect(provider("codex_second")?.driver).toBe("codex");
    expect(provider("codex_second")?.runtimeModes).toEqual(["approval-required", "auto", "full-access"]);
  });

  it("labels unknown slugs readably", () => {
    const none = new Map<string, string>();
    expect(modelLabel("gpt-6.1-terra", none)).toBe("GPT-6.1 Terra");
    expect(modelLabel("chatgpt-web/gpt-6-pro", none)).toBe("ChatGPT Web · GPT-6 Pro");
    expect(modelLabel("known", new Map([["known", "Known Model"]]))).toBe("Known Model");
    expect(modelLabel("gemini-4-argon-low", none)).toBe("Gemini 4 Argon (Low)");
    expect(modelLabel("chatgpt-web/high", none)).toBe("ChatGPT Web · High");
  });
});

describe("T3 sending", () => {
  const ok: T3CliResult = { code: 0, stdout: "{}", stderr: "", timedOut: false };

  it("sends text through stdin and reports whether it queued behind a running turn", async () => {
    thread("t"); run("r1", "t", 1, "running");
    const calls: { args: string[]; stdin?: string }[] = [];
    const t3 = source(async (args, options) => { calls.push({ args, ...(options.stdin === undefined ? {} : { stdin: options.stdin }) }); return ok; });
    expect(await t3.send("t3:t", "secret text -- not argv")).toEqual({ queued: true, steered: false });
    expect(calls).toEqual([{ args: ["thread", "send", "t", "-", "--json"], stdin: "secret text -- not argv" }]);
  });

  it("does not claim delivery when T3 refuses and the message is absent", async () => {
    thread("t");
    const t3 = source(async () => ({ code: 1, stdout: "", stderr: "Thread is archived\nstack...", timedOut: false }));
    const failure = await t3.send("t3:t", "hi").catch((error: unknown) => error);
    expect(failure).toBeInstanceOf(T3RequestError);
    expect(failure).not.toBeInstanceOf(T3DeliveryUncertainError);
    expect((failure as Error).message).toContain("did not accept the message (Thread is archived). Nothing was sent");
  });

  it("keeps delivery uncertain when another message has identical text", async () => {
    thread("t");
    message("m1", "t", "user", "hi", 0);
    const t3 = source(async () => ({ code: 1, stdout: "", stderr: "late failure", timedOut: false }));
    await expect(t3.send("t3:t", "hi")).rejects.toBeInstanceOf(T3DeliveryUncertainError);
  });

  it("promotes a queued send with a percent-encoded T3 message ID when steering is requested", async () => {
    thread("t"); run("r1", "t", 1, "running");
    const messageId = "message:mcp:client%3A00000000-0000-4000-8000-000000000001:thread-send:00000000-0000-4000-8000-000000000002";
    const dispatched: unknown[] = [];
    const t3 = new T3Source({
      home,
      now: () => nowMs,
      sleep: async () => undefined,
      runCli: async () => ({ code: 0, stdout: JSON.stringify({ messageId, runId: "r2", delivery: "queued" }), stderr: "", timedOut: false }),
      dispatchCommand: async cmd => { dispatched.push(cmd); },
    });
    const result = await t3.send("t3:t", "Steer this now", { steer: true });
    expect(result).toEqual({ queued: false, steered: true });
    expect(dispatched).toEqual([
      expect.objectContaining({
        type: "queued-message.promote-to-steer",
        threadId: "t",
        queuedRunId: "r2",
        targetRunId: "r1",
      }),
    ]);
  });

  it("keeps an accepted send queued when its native run ID is missing", async () => {
    thread("t"); run("active", "t", 1, "running"); run("desktop", "t", 2, "queued");
    const dispatched: unknown[] = [];
    const t3 = new T3Source({ home, runCli: async () => ok, dispatchCommand: async cmd => { dispatched.push(cmd); } });
    expect(await t3.send("t3:t", "hello", { steer: true })).toEqual({ queued: true, steered: false });
    expect(dispatched).toEqual([]);
  });

  it("normalizes a retained combined model to the native model and thinking option", async () => {
    thread("t", { instance: "antigravity", model: "gemini-3.8-flash-high" });
    const dispatched: any[] = [];
    const t3 = new T3Source({
      home,
      now: () => nowMs,
      sleep: async () => undefined,
      dispatchCommand: async cmd => { dispatched.push(cmd); if ("modelSelection" in cmd) db.prepare("UPDATE orchestration_v2_projection_threads SET payload_json=? WHERE thread_id='t'").run(JSON.stringify({modelSelection:cmd.modelSelection})); },
    });
    await t3.configure("t3:t", { instanceId: "antigravity", model: "gemini-3.8-flash-high", effort: "low" });
    expect(dispatched).toHaveLength(1);
    expect(dispatched[0]).toMatchObject({
      type: "thread.model-selection.set",
      threadId: "t",
      modelSelection: {
        instanceId: "antigravity",
        model: "gemini-3.8-flash", options: [{id:"thinking_level",value:"low"}],
      },
    });
    expect(dispatched[0].modelSelection.options).toEqual([{id:"thinking_level",value:"low"}]);
  });

  it("reports an unconfirmed send after a timeout without resending", async () => {
    thread("t");
    let calls = 0;
    const t3 = source(async () => { calls += 1; return { code: null, stdout: "", stderr: "", timedOut: true }; });
    await expect(t3.send("t3:t", "hi")).rejects.toBeInstanceOf(T3DeliveryUncertainError);
    expect(calls).toBe(1);
  });

  it("refuses a chat that is gone", async () => {
    thread("t", { archived: true });
    let called = false;
    const t3 = source(async () => { called = true; return ok; });
    await expect(t3.send("t3:t", "hi")).rejects.toThrow("no longer available. Nothing was sent");
    expect(called).toBe(false);
  });

  it("starts a chat with the chosen provider and model in the default project", async () => {
    const calls: string[][] = [];
    const t3 = source(async args => { calls.push(args); return { ...ok, stdout: 'Thread started\n{"threadId":"new-1","runId":"r"}' }; });
    expect(await t3.start({ instanceId: "claudeAgent", model: "claude-opus-5-5" }, "Plan it")).toBe("t3:new-1");
    expect(calls).toEqual([["thread", "start", "p1", "-", "--provider", "claudeAgent", "--model", "claude-opus-5-5", "--json"]]);
  });

  it("starts a chat on an extra provider instance using that instance id", async () => {
    writeFileSync(join(home, ".t3", "userdata", "settings.json"), JSON.stringify({ providerInstances: { codex_second: { driver: "codex", displayName: "Codex Archiv" } } }));
    const calls: string[][] = [];
    const t3 = source(async args => { calls.push(args); return { ...ok, stdout: 'Thread started\n{"threadId":"new-2","runId":"r"}' }; });
    expect(await t3.start({ instanceId: "codex_second", model: "gpt-6.1-sol" }, "Hi")).toBe("t3:new-2");
    expect(calls).toEqual([["thread", "start", "p1", "-", "--provider", "codex_second", "--model", "gpt-6.1-sol", "--json"]]);
  });

  it("starts a chat in the chosen project and refuses an unknown project before calling T3", async () => {
    const calls: string[][] = [];
    const t3 = source(async args => { calls.push(args); return { ...ok, stdout: 'Thread started\n{"threadId":"new-3","runId":"r"}' }; });
    expect(await t3.start({ instanceId: "claudeAgent", model: "claude-opus-5-5", projectId: "p2" }, "Hi")).toBe("t3:new-3");
    expect(calls).toEqual([["thread", "start", "p2", "-", "--provider", "claudeAgent", "--model", "claude-opus-5-5", "--json"]]);
    calls.length = 0;
    await expect(t3.start({ instanceId: "claudeAgent", model: "claude-opus-5-5", projectId: "nope" }, "Hi")).rejects.toThrow("not available. Nothing was sent");
    expect(calls).toEqual([]);
  });

  it("starts with a hidden setup turn when an effort is chosen, applies it, then sends the real message", async () => {
    thread("new-4", { instance: "claudeAgent", model: "claude-opus-5-5" });
    const calls: { args: string[]; stdin: string | undefined }[] = [];
    const dispatched: unknown[] = [];
    const t3 = new T3Source({
      home, now: () => nowMs, sleep: async () => undefined,
      runCli: async (args, options) => { calls.push({ args, stdin: options.stdin }); return { ...ok, stdout: args[1] === "start" ? '{"threadId":"new-4","runId":"r"}' : '{"messageId":"m","runId":"r2"}' }; },
      dispatchCommand: async command => { dispatched.push(command); },
    });
    expect(await t3.start({ instanceId: "claudeAgent", model: "claude-opus-5-5", effort: "high", prepare: true }, "Plan the week\nplease")).toBe("t3:new-4");
    expect(calls[0]!.args).toEqual(["thread", "start", "p1", "-", "--provider", "claudeAgent", "--model", "claude-opus-5-5", "--title", "New Watch chat", "--json"]);
    expect(calls[0]!.stdin).toContain("[Agentic Wear setup]");
    expect(dispatched).toEqual([expect.objectContaining({ threadId: "new-4" })]);
    expect(calls[1]).toEqual({ args: ["thread", "send", "new-4", "-", "--json"], stdin: "Plan the week\nplease" });
  });

  it("reports an unconfirmed message, not a failure, if the real message cannot be sent after the chat was created", async () => {
    thread("new-5", { instance: "claudeAgent", model: "claude-opus-5-5" });
    const t3 = new T3Source({
      home, now: () => nowMs, sleep: async () => undefined,
      runCli: async args => args[1] === "start" ? { ...ok, stdout: '{"threadId":"new-5"}' } : { code: 1, stdout: "", stderr: "boom", timedOut: false },
      dispatchCommand: async () => undefined,
    });
    await expect(t3.start({ instanceId: "claudeAgent", model: "claude-opus-5-5", effort: "low", prepare: true }, "Hello")).rejects.toBeInstanceOf(T3DeliveryUncertainError);
  });

  it("rejects a nonlocal runtime for ordinary commands before obtaining credentials", async () => {
    writeFileSync(join(home, ".t3", "userdata", "server-runtime.json"), JSON.stringify({ origin: "https://example.invalid" }));
    const runCli = vi.fn(async () => ok);
    const t3 = new T3Source({ home, runCli });
    const transport = t3 as unknown as { defaultDispatchCommand(command: { type: string; threadId: string }): Promise<void> };
    await expect(transport.defaultDispatchCommand({ type: "thread.meta.update", threadId: "fixture" })).rejects.toThrow();
    expect(runCli).not.toHaveBeenCalled();
  });

  it("preserves a prepared draft when native chat creation returns no thread identity", async () => {
    thread("older", { instance: "claudeAgent", model: "claude-opus-5-5" });
    const calls: string[][] = [];
    const dispatchCommand = vi.fn();
    const t3 = new T3Source({ home, now: () => nowMs, sleep: async () => undefined, dispatchCommand,
      runCli: async args => { calls.push(args); return { ...ok, stdout: "{}" }; },
    });
    await expect(t3.start({ instanceId: "claudeAgent", model: "claude-opus-5-5", effort: "low", prepare: true }, "fixture draft"))
      .rejects.toBeInstanceOf(T3DeliveryUncertainError);
    expect(calls.map(args => args[1])).toEqual(["start"]);
    expect(dispatchCommand).not.toHaveBeenCalled();
    expect(calls.flat()).not.toContain("fixture draft");
  });

  it("does not send the real message when the selected effort cannot be confirmed", async () => {
    thread("new-6", { instance: "claudeAgent", model: "claude-opus-5-5" });
    const calls: string[][] = [];
    const t3 = new T3Source({ home, now: () => nowMs, sleep: async () => undefined,
      runCli: async args => { calls.push(args); return { ...ok, stdout: '{"threadId":"new-6"}' }; },
      dispatchCommand: async () => { throw new Error("settings unavailable"); },
    });
    await expect(t3.start({ instanceId: "claudeAgent", model: "claude-opus-5-5", effort: "high", prepare: true }, "Real message"))
      .rejects.toThrow("Your message was not sent");
    expect(calls.map(args => args[1])).toEqual(["start"]);
  });

  it("sets and confirms native thinking before sending new-chat content, including older Watch drafts", async () => {
    const calls: {args: string[]; stdin?: string}[] = [];
    thread("new-native", {instance:"antigravity", model:"gemini-3.8-flash"});
    const t3 = new T3Source({home, now:()=>nowMs, sleep:async()=>undefined,
      runCli:async(args, options)=>{calls.push({args,stdin:options.stdin});return {...ok,stdout:'{"threadId":"new-native"}'};},
      dispatchCommand:async cmd=>{if ("modelSelection" in cmd) db.prepare("UPDATE orchestration_v2_projection_threads SET payload_json=? WHERE thread_id='new-native'").run(JSON.stringify({modelSelection:cmd.modelSelection}));},
    });
    await t3.start({instanceId:"antigravity",model:"gemini-3.8-flash-low",prepare:false},"Hi");
    expect(calls[0]!.args).toContain("gemini-3.8-flash");
    expect(calls[0]!.stdin).toContain("[Agentic Wear setup]");
    expect(calls[1]!.stdin).toBe("Hi");
  });

  it("reads the desktop native effort and preserves unrelated options and mode on a same-provider change", async () => {
    thread("native", {instance:"antigravity",model:"gemini-3.8-flash"});
    const initial={runtimeMode:"approval-required",modelSelection:{instanceId:"antigravity",model:"gemini-3.8-flash",options:[{id:"thinking_level",value:"high"},{id:"other",value:"keep"}]}};
    db.prepare("UPDATE orchestration_v2_projection_threads SET payload_json=? WHERE thread_id='native'").run(JSON.stringify(initial));
    const sent:any[]=[];
    const t3=new T3Source({home,now:()=>nowMs,sleep:async()=>undefined,dispatchCommand:async cmd=>{sent.push(cmd);if("modelSelection" in cmd) db.prepare("UPDATE orchestration_v2_projection_threads SET payload_json=? WHERE thread_id='native'").run(JSON.stringify({...initial,modelSelection:cmd.modelSelection}));}});
    expect((await t3.sessions())[0]!.t3?.effort).toBe("high");
    await t3.configure("t3:native",{instanceId:"antigravity",model:"gemini-3.8-flash",effort:"high"});expect(sent).toHaveLength(0);
    await t3.configure("t3:native",{instanceId:"antigravity",model:"gemini-3.8-flash",effort:"low"});
    expect(sent[0].modelSelection.options).toEqual([{id:"thinking_level",value:"low"},{id:"other",value:"keep"}]);
    expect(JSON.parse((db.prepare("SELECT payload_json FROM orchestration_v2_projection_threads WHERE thread_id='native'").get() as any).payload_json).runtimeMode).toBe("approval-required");
    await expect(t3.configure("t3:native",{instanceId:"antigravity",model:"gemini-unknown-low"})).rejects.toThrow("not available");
    await expect(t3.configure("t3:native",{instanceId:"antigravity",model:"gemini-3.8-flash",effort:"ultra"})).rejects.toThrow("no longer available");
    expect(sent).toHaveLength(1);
  });

  it("repairs only the encoding before an explicit legacy-chat reply and retains queue semantics",async()=>{
    thread("legacy",{instance:"antigravity",model:"gemini-3.8-flash-low"});run("active","legacy",10,"running");
    const order:string[]=[];
    const t3=new T3Source({home,now:()=>nowMs,sleep:async()=>undefined,
      dispatchCommand:async cmd=>{order.push(cmd.type);if("modelSelection" in cmd)db.prepare("UPDATE orchestration_v2_projection_threads SET payload_json=? WHERE thread_id='legacy'").run(JSON.stringify({modelSelection:cmd.modelSelection}));},
      runCli:async()=>{order.push("send");return {code:0,stdout:"{}",stderr:"",timedOut:false};}});
    expect(await t3.send("t3:legacy","queued once")).toEqual({queued:true,steered:false});
    expect(order).toEqual(["thread.model-selection.set","send"]);
    expect((db.prepare("SELECT status FROM orchestration_v2_projection_runs WHERE run_id='active'").get() as any).status).toBe("running");
    expect(parseSelection((db.prepare("SELECT payload_json FROM orchestration_v2_projection_threads WHERE thread_id='legacy'").get() as any).payload_json)).toEqual({instanceId:"antigravity",model:"gemini-3.8-flash",effort:"low"});
  });

  it("keeps native thinking distinct from stale effort keys on a desktop selection", async()=>{
    expect(parseSelection(JSON.stringify({modelSelection:{instanceId:"antigravity",model:"gemini-3.8-flash",options:[{id:"reasoningEffort",value:"high"},{id:"thinking_level",value:"low"}]}}))?.effort).toBe("low");
  });

  it("reads thought_level and auto mode from Antigravity 1.5.9 and switches cleanly from Codex", async () => {
    writeFileSync(join(home, ".t3", "caches", "antigravity.json"), JSON.stringify({
      instanceId: "antigravity",
      driver: "antigravity",
      enabled: true,
      status: "ready",
      supportedRuntimeModes: ["approval-required", "auto-accept-edits", "auto", "full-access"],
      models: [
        { slug: "gemini-4-argon", name: "Gemini 4 Argon", capabilities: { optionDescriptors: [{ id: "thought_level", type: "select", role: "reasoning", options: [{ id: "low" }, { id: "medium" }, { id: "high" }] }] } },
        { slug: "gemini-4-hydrogen", name: "Gemini 4 Hydrogen", capabilities: { optionDescriptors: [{ id: "thought_level", type: "select", role: "reasoning", options: [{ id: "low" }, { id: "medium" }, { id: "high" }, { id: "xhigh" }] }] } },
      ],
    }));
    thread("codex-to-agy", { instance: "codex", model: "gpt-6.1-terra" });
    db.prepare("UPDATE orchestration_v2_projection_threads SET payload_json=? WHERE thread_id='codex-to-agy'").run(JSON.stringify({
      runtimeMode: "auto",
      modelSelection: { instanceId: "codex", model: "gpt-6.1-terra", options: [{ id: "reasoningEffort", value: "low" }, { id: "serviceTier", value: "default" }] },
    }));
    expect(parseSelection(JSON.stringify({ modelSelection: { instanceId: "antigravity", model: "gemini-4-argon", options: [{ id: "reasoningEffort", value: "low" }, { id: "thought_level", value: "high" }] } }))?.effort).toBe("high");
    const dispatched: any[] = [];
    const t3 = new T3Source({
      home,
      now: () => nowMs,
      sleep: async () => undefined,
      dispatchCommand: async cmd => {
        dispatched.push(cmd);
        if ("modelSelection" in cmd) {
          db.prepare("UPDATE orchestration_v2_projection_threads SET payload_json=json_set(COALESCE(payload_json, '{}'), '$.modelSelection', json(?)) WHERE thread_id='codex-to-agy'").run(JSON.stringify(cmd.modelSelection));
        } else if (cmd.type === "thread.runtime-mode.set") {
          db.prepare("UPDATE orchestration_v2_projection_threads SET payload_json=json_set(payload_json, '$.runtimeMode', ?) WHERE thread_id='codex-to-agy'").run(cmd.runtimeMode);
        }
      },
    });
    const agyProvider = (await t3.catalog()).providers.find(p => p.instanceId === "antigravity");
    expect(agyProvider?.runtimeModes).toEqual(["approval-required", "auto-accept-edits", "auto", "full-access"]);
    expect(agyProvider?.models.find(m => m.model === "gemini-4-argon")?.reasoningEfforts).toEqual(["low", "medium", "high"]);
    await t3.configure("t3:codex-to-agy", { instanceId: "antigravity", model: "gemini-4-argon", effort: "medium", runtimeMode: "auto" });
    expect(dispatched).toEqual([
      expect.objectContaining({
        type: "provider.switch",
        threadId: "codex-to-agy",
        modelSelection: { instanceId: "antigravity", model: "gemini-4-argon", options: [{ id: "thought_level", value: "medium" }] },
      }),
    ]);
    await t3.setPermissionMode("t3:codex-to-agy", "antigravity", "full-access", "auto");
    expect(dispatched[1]).toMatchObject({ type: "thread.runtime-mode.set", runtimeMode: "full-access" });
    t3.close();
  });

  it("does not trust an unconfirmed native model update or unavailable account cache", async()=>{
    thread("native",{instance:"antigravity",model:"gemini-3.8-flash-low"});
    let sends=0;
    const t3=new T3Source({home,now:()=>nowMs,sleep:async()=>undefined,dispatchCommand:async()=>{sends++;}});
    await expect(t3.configure("t3:native",{instanceId:"antigravity",model:"gemini-3.8-flash-low"})).rejects.toThrow("not confirmed");
    expect(sends).toBe(1);
    writeFileSync(join(home,".t3","caches","antigravity.json"),JSON.stringify({instanceId:"another-account",driver:"antigravity",models:[]}));
    await expect(t3.configure("t3:native",{instanceId:"antigravity",model:"gemini-3.8-flash-low"})).rejects.toThrow("not available");
    expect(sends).toBe(1);
    expect((await source().catalog()).providers.some(p=>p.instanceId==="antigravity")).toBe(false);
  });

  it("refuses a model outside the catalog before calling T3", async () => {
    let called = false;
    const t3 = source(async () => { called = true; return ok; });
    await expect(t3.start({ instanceId: "claudeAgent", model: "not-a-model" }, "x")).rejects.toThrow("not available. Nothing was sent");
    expect(called).toBe(false);
  });

  it("configures an existing T3 chat with model-selection.set or provider.switch", async () => {
    thread("t", { instance: "claudeAgent", model: "claude-opus-5-5" });
    const dispatched: unknown[] = [];
    const t3 = new T3Source({
      home,
      now: () => nowMs,
      sleep: async () => undefined,
      dispatchCommand: async command => { dispatched.push(command); },
    });
    await t3.configure("t3:t", { instanceId: "claudeAgent", model: "claude-haiku-5-5" });
    await t3.configure("t3:t", { instanceId: "codex", model: "gpt-6.1-sol" });
    expect(dispatched).toEqual([
      expect.objectContaining({
        type: "thread.model-selection.set",
        threadId: "t",
        modelSelection: { instanceId: "claudeAgent", model: "claude-haiku-5-5" },
      }),
      expect.objectContaining({
        type: "provider.switch",
        threadId: "t",
        modelSelection: { instanceId: "codex", model: "gpt-6.1-sol" },
      }),
    ]);
  });
});

describe("T3 helpers", () => {
  it("round-trips ids and parses selections and CLI output", () => {
    expect(isT3Id("t3:abc")).toBe(true);
    expect(isT3Id("t3:")).toBe(false);
    expect(isT3Id("abc")).toBe(false);
    expect(fromT3Id(toT3Id("import:codex:1"))).toBe("import:codex:1");
    expect(parseSelection('{"modelSelection":{"instanceId":"codex","model":"gpt-6.1-sol"}}')).toEqual({ instanceId: "codex", model: "gpt-6.1-sol" });
    expect(parseSelection("not json")).toBeNull();
    expect(parseSelection('{"modelSelection":{"instanceId":"codex","model":"gpt-6.1-terra","options":[{"id":"reasoningEffort","value":"high"}]}}')).toEqual({ instanceId: "codex", model: "gpt-6.1-terra", effort: "high" });
    expect(parseSelection('{"modelSelection":{"instanceId":"claudeAgent","model":"claude-opus-5-5","options":[{"id":"effort","value":"max"}]}}')).toEqual({ instanceId: "claudeAgent", model: "claude-opus-5-5", effort: "max" });
    expect(parseSelection('{"modelSelection":{"instanceId":"antigravity","model":"gemini-3.8-flash-low"}}')).toEqual({ instanceId: "antigravity", model: "gemini-3.8-flash-low", effort: "low" });
    expect(parseThreadId('noise {"threadId":"abc-1"} tail')).toBe("abc-1");
    expect(parseThreadId('{"threadId":"bad id"}')).toBeNull();
  });
});

function approvalFixture() {
  thread("approval", {instance:"antigravity", model:"gemini-3.8-flash-high"});
  run("r", "approval", 1, "running");
  db.exec(`ALTER TABLE orchestration_v2_projection_runtime_requests ADD COLUMN payload_json TEXT;
    ALTER TABLE orchestration_v2_projection_runtime_requests ADD COLUMN provider_turn_id TEXT;
    CREATE TABLE orchestration_v2_projection_provider_turns (provider_turn_id TEXT, thread_id TEXT, status TEXT, provider_thread_id TEXT);
    CREATE TABLE orchestration_v2_projection_provider_threads (provider_thread_id TEXT, thread_id TEXT, payload_json TEXT);
    CREATE TABLE orchestration_v2_projection_provider_sessions (provider_session_id TEXT, thread_id TEXT, driver TEXT, status TEXT, provider_instance_id TEXT);
    INSERT INTO orchestration_v2_projection_provider_turns VALUES ('v','approval','running','pt');
    INSERT INTO orchestration_v2_projection_provider_threads VALUES ('pt','approval','{"nativeThreadRef":{"nativeId":"ns"},"providerSessionId":"s"}');
    INSERT INTO orchestration_v2_projection_provider_sessions VALUES ('s','approval','antigravity','ready','antigravity');`);
  mkdirSync(join(home,".agentic-wear","antigravity-command-capture"),{recursive:true});
  writeFileSync(join(home,".agentic-wear","antigravity-command-capture",digest(["ns","native"])+".json"),JSON.stringify({version:1,sessionId:"ns",nativeId:"native",epoch:"fixture",pid:process.pid,command:"printf '%s\\n' 'exact command'\n# Scope: not a UI label",cwd:"/tmp",createdAt:nowMs,heartbeat:nowMs}));
  const q = {id:"q",nodeId:"a",kind:"command",status:"pending",providerTurnId:"v",nativeRequestRef:{driver:"antigravity",nativeId:"native"},responseCapability:{type:"live",providerSessionId:"s"},createdAt:iso(0)};
  db.prepare("INSERT INTO orchestration_v2_projection_runtime_requests VALUES (?,?,?,?,?)").run("approval","command","pending",JSON.stringify(q),"v");
  const base = {threadId:"approval",runId:"r",providerTurnId:"v",providerThreadId:"pt",nativeItemRef:{driver:"antigravity",nativeId:"native"}};
  for (const item of [{...base,id:"a",nodeId:"a",type:"approval_request",status:"waiting",requestId:"q",requestKind:"command",options:[{decision:"accept"},{decision:"acceptForSession"},{decision:"decline"},{decision:"cancel"}]},
    {...base,id:"c",nodeId:"c",type:"command_execution",status:"running",title:"Run command",input:"printf '%s\\n' 'exact command'\n# Scope: not a UI label"}])
    db.prepare("INSERT INTO orchestration_v2_projection_turn_items VALUES (?,?,?,?,?,?,?,?,?)").run(item.id,"approval","r",item.nodeId,1,item.type,item.status,iso(0),JSON.stringify(item));
}
const binding = JSON.stringify(["pair", "public-key"]);
async function approval(source: T3Source) { return (await source.chatSnapshot("t3:approval", binding)).messages.find(m=>m.kind==="permission")!; }
describe("paired exact T3 command lifecycle (simulated projections and transport)",()=>{
  it.each(["accept","decline"] as const)("dispatches only %s once and persists consumption across restart",async decision=>{
    approvalFixture(); const sent: unknown[]=[];
    const s=new T3Source({home,now:()=>nowMs,dispatchCommand:async c=>{sent.push(c); throw Error("lost acknowledgement");}});
    const card=await approval(s); expect(card.text).toContain("# Scope: not a UI label"); expect(card.canControl).toBe(true);
    const result=await Promise.allSettled([s.respondToCommand("t3:approval",card.approvalId!,decision,binding),s.respondToCommand("t3:approval",card.approvalId!,decision,binding)]);
    expect(result.filter(r=>r.status==="fulfilled")).toHaveLength(1);
    expect(sent).toEqual([expect.objectContaining({type:"runtime-request.respond",threadId:"approval",requestId:"q",decision})]);
    expect((await approval(s)).canControl).toBe(false);s.close();
    const next=new T3Source({home,now:()=>nowMs,dispatchCommand:async c=>{sent.push(c);}});
    expect((await approval(next)).canControl).toBe(false);
    await expect(next.respondToCommand("t3:approval",card.approvalId!,decision,binding)).rejects.toThrow(); expect(sent).toHaveLength(1);next.close();
  });
  it("rejects another pairing, thread, changed command, expired request and stale process token",async()=>{
    approvalFixture(); let calls=0; const s=new T3Source({home,now:()=>nowMs,dispatchCommand:async()=>{calls++;}});
    const card=await approval(s);
    await expect(s.respondToCommand("t3:approval",card.approvalId!,"accept","another pair")).rejects.toThrow();
    await expect(s.respondToCommand("t3:other",card.approvalId!,"accept",binding)).rejects.toThrow();
    db.prepare("UPDATE orchestration_v2_projection_turn_items SET payload_json=json_set(payload_json,'$.input','different') WHERE type='command_execution'").run();
    await expect(s.respondToCommand("t3:approval",card.approvalId!,"accept",binding)).rejects.toThrow();
    db.prepare("UPDATE orchestration_v2_projection_turn_items SET payload_json=json_set(payload_json,'$.input',?) WHERE type='command_execution'").run("printf '%s\\n' 'exact command'\n# Scope: not a UI label");
    const card2=await approval(s); nowMs+=120_001;
    await expect(s.respondToCommand("t3:approval",card2.approvalId!,"decline",binding)).rejects.toThrow();
    expect((await s.chatSnapshot("t3:approval",binding)).messages.filter(m=>m.canControl)).toHaveLength(0);expect(calls).toBe(0);s.close();
  });
  it.each(["UPDATE orchestration_v2_projection_provider_sessions SET provider_instance_id='other'", "UPDATE orchestration_v2_projection_provider_turns SET status='completed'", "UPDATE orchestration_v2_projection_runs SET status='completed'", "UPDATE orchestration_v2_projection_turn_items SET payload_json=json_set(payload_json,'$.input',json_extract(payload_json,'$.title')) WHERE type='command_execution'"])("fails closed on invalid live authority: %s",async sql=>{
    approvalFixture(); db.exec(sql);const s=source();expect((await s.chatSnapshot("t3:approval",binding)).messages.some(m=>m.canControl)).toBe(false);s.close();
  });
  it("fails closed when durable storage cannot be opened",async()=>{
    approvalFixture();writeFileSync(join(home,".agentic-wear","t3-approval-consumed.sqlite"),"not a database");const s=source();expect((await approval(s)).canControl).toBe(false);s.close();
  });
  it("offers installed Antigravity modes for Gemini and confirms mode before proceeding",async()=>{
    thread("mode",{instance:"antigravity",model:"gemini-3.8-flash"});mkdirSync(join(home,".t3","caches"),{recursive:true});

    const dispatched: unknown[]=[];
    const s=new T3Source({home,sleep:async()=>{},dispatchCommand:async c=>{dispatched.push(c);if(c.type==="thread.runtime-mode.set")db.prepare("UPDATE orchestration_v2_projection_threads SET payload_json=json_set(payload_json,'$.runtimeMode',?) WHERE thread_id='mode'").run(c.runtimeMode);}});
    expect((await s.catalog()).providers.find(p=>p.instanceId==="antigravity")?.runtimeModes).toEqual(["approval-required","auto-accept-edits","full-access"]);
    await s.configure("t3:mode",{instanceId:"antigravity",model:"gemini-3.8-flash",runtimeMode:"approval-required"});
    expect(dispatched).toContainEqual(expect.objectContaining({type:"thread.runtime-mode.set",runtimeMode:"approval-required"}));
    run("busy","mode",1,"running");await expect(s.configure("t3:mode",{instanceId:"antigravity",model:"gemini-3.8-flash",runtimeMode:"full-access"})).rejects.toThrow("finish"); s.close();
  });
});


it.each(["accept","decline"] as const)("encrypted Watch to simulated T3 WebSocket dispatch: %s", async decision=>{
  approvalFixture();
  const server=new WebSocketServer({port:0,host:"127.0.0.1"});await new Promise<void>(r=>server.once("listening",r));
  const calls: unknown[]=[];
  server.on("connection",(ws,request)=>{expect(request.headers.authorization).toBe("Bearer simulated-token");ws.on("message",raw=>{
    const frame=JSON.parse(String(raw));calls.push(frame.payload);
    ws.send(JSON.stringify({_tag:"Exit",requestId:"1",exit:{_tag:"Success",value:{sequence:1}}}));
  });});
  const address=server.address() as {port:number};
  writeFileSync(join(home,".t3","userdata","server-runtime.json"),JSON.stringify({origin:`http://127.0.0.1:${address.port}`}));
  const s=new T3Source({home,now:()=>nowMs,runCli:async()=>({code:0,stdout:JSON.stringify({token:"simulated-token",sessionId:"fake-session"}),stderr:"",timedOut:false})});
  const b=await generateBridgeKeyPair(), w=await generateTestKeyPair(), pair="test-pair";
  const crypto=new CryptoBox(pair,b.privateKeyMaterial,b.publicKeyBase64,w.publicKeyBase64);
  const pairing=JSON.stringify([pair,w.publicKeyBase64]);
  const snap=await s.chatSnapshot("t3:approval",pairing), card=snap.messages.find(m=>m.kind==="permission")!;
  expect(await decryptAsWatch(pair,w.privateKeyBase64,b.publicKeyBase64,await crypto.encrypt({version:1,kind:"chat.snapshot",...snap}))).toMatchObject({messages:expect.arrayContaining([expect.objectContaining({text:card.text,canControl:true})])});
  const responses: Record<string,unknown>[]=[], work: Promise<unknown>[]=[];
  const service=Object.create(BridgeService.prototype) as Record<string,unknown>;
  Object.assign(service,{t3:s,crypto,config:{pairId:pair,watchPublicKey:w.publicKeyBase64},replayGuard:{claim:async()=>true},
    runBackgroundRefresh:(fn:()=>Promise<unknown>)=>{work.push(fn());},send:async(p:Record<string,unknown>)=>{responses.push(await decryptAsWatch(pair,w.privateKeyBase64,b.publicKeyBase64,await crypto.encrypt(p)) as Record<string,unknown>);},sendChatSnapshot:async()=>{}});
  const handle=(p:unknown)=>(service.onEnvelope as (p:unknown)=>Promise<void>).call(service,p);
  try {
    const request={version:1,kind:"approval.respond",requestId:"watch-decision",threadId:"t3:approval",approvalId:card.approvalId,decision};
    const encrypted=await encryptAsWatch(pair,w.privateKeyBase64,b.publicKeyBase64,request);
    await expect(handle({...encrypted,ciphertext:encrypted.ciphertext.slice(0,-4)+"AAAA"})).rejects.toThrow();expect(calls).toHaveLength(0);
    await handle(encrypted);await Promise.all(work);
    expect(calls).toEqual([expect.objectContaining({type:"runtime-request.respond",threadId:"approval",requestId:"q",decision})]);
    expect(responses).toContainEqual(expect.objectContaining({kind:"approval.resolved"}));
    expect(responses.some(r=>r.kind==="approval.uncertain")).toBe(false);
    await handle(encrypted);await Promise.all(work);expect(calls).toHaveLength(1);
  } finally {s.close();for(const ws of server.clients)ws.terminate();await new Promise<void>(r=>server.close(()=>r()));}
});

describe("approval waiting note", () => {
  it("hides the note when an actionable card covers the pending command, and keeps it when none does", async () => {
    approvalFixture();
    expect(db.prepare("SELECT COUNT(*) AS c FROM orchestration_v2_projection_runtime_requests WHERE thread_id='approval' AND status='pending' AND kind='command'").get()).toEqual({ c: 1 });
    const covered = new T3Source({ home, now: () => nowMs });
    const withCard = await covered.chatSnapshot("t3:approval", binding);
    expect(withCard.messages.some(m => m.kind === "permission" && m.canControl)).toBe(true);
    expect(withCard.messages.some(m => m.text.includes("waiting for you to approve"))).toBe(false);
    covered.close();

    thread("uncovered", { instance: "claudeAgent", model: "claude-haiku-5-5" });
    run("uncovered-run", "uncovered", 1, "running");
    db.prepare("INSERT INTO orchestration_v2_projection_runtime_requests (thread_id, kind, status) VALUES (?,?,?)").run("uncovered", "command", "pending");
    const uncovered = new T3Source({ home, now: () => nowMs });
    const withoutCard = await uncovered.chatSnapshot("t3:uncovered", binding);
    expect(withoutCard.messages.some(m => m.kind === "permission")).toBe(false);
    expect(withoutCard.messages.map(m => m.text)).toContain("T3 Code is waiting for you to approve a request. Open T3 Code to decide.");
    uncovered.close();
  });
});

describe("Immediate permission-only synchronization", () => {
  it("sets the shared mode during a running turn without changing its model or sending text", async () => {
    mkdirSync(join(home,".t3","caches"),{recursive:true});
    writeFileSync(join(home,".t3","caches","antigravity.json"),JSON.stringify({instanceId:"antigravity",driver:"antigravity",supportedRuntimeModes:["approval-required","full-access"]}));
    thread("sync",{instance:"antigravity",model:"gemini-3.8-flash"});
    db.prepare("UPDATE orchestration_v2_projection_threads SET payload_json=json_set(payload_json,'$.runtimeMode','full-access') WHERE thread_id='sync'").run();
    run("active","sync",1,"running");
    const calls: unknown[]=[];
    const cli=async()=>{throw Error("must not send content")};
    const s=new T3Source({home,runCli:cli,sleep:async()=>{},dispatchCommand:async c=>{
      calls.push(c);if(c.type==="thread.runtime-mode.set") db.prepare("UPDATE orchestration_v2_projection_threads SET payload_json=json_set(payload_json,'$.runtimeMode',?) WHERE thread_id='sync'").run(c.runtimeMode);
    }});
    await s.setPermissionMode("t3:sync","antigravity","approval-required","full-access");
    expect(calls).toEqual([expect.objectContaining({type:"thread.runtime-mode.set",runtimeMode:"approval-required"})]);
    const changed=JSON.parse((db.prepare("SELECT payload_json FROM orchestration_v2_projection_threads WHERE thread_id='sync'").get() as {payload_json:string}).payload_json);
    expect(changed.modelSelection).toEqual({instanceId:"antigravity",model:"gemini-3.8-flash"});
    await expect(s.setPermissionMode("t3:sync","antigravity","full-access","full-access")).rejects.toThrow("changed");
    await expect(s.setPermissionMode("t3:sync","other-account","full-access","approval-required")).rejects.toThrow("changed");
    expect(calls).toHaveLength(1);s.close();
  });
});

// Codex approvals. Shapes mirror real T3 rows: ONE shared Codex provider session (its own thread_id is another chat),
// command requests whose prompt is the command, and app-access requests listing their decisions.
const CODEX_COMMAND = `/bin/zsh -lc "rg -n 'permission' bridge/src | head -20"`;
const T3_TABLES = "orchestration_v2_projection";
const ALL_DECISIONS = ["cancel", "decline", "acceptForSession", "acceptAlways", "accept"];
function codexFixture(kind: "command" | "mcp" = "command", decisions: string[] = ALL_DECISIONS, driver: "codex" | "claudeAgent" = "codex") {
  const claude = driver === "claudeAgent", sess = claude ? "claude-chat" : "codex-shared";
  thread("approval", claude ? { instance: "claudeAgent", model: "claude-sonnet-5-5" } : { instance: "codex", model: "gpt-6.1-terra" });
  run("r", "approval", 1, "running");
  db.exec(`ALTER TABLE ${T3_TABLES}_runtime_requests ADD COLUMN payload_json TEXT;
    ALTER TABLE ${T3_TABLES}_runtime_requests ADD COLUMN provider_turn_id TEXT;
    CREATE TABLE ${T3_TABLES}_provider_turns (provider_turn_id TEXT, thread_id TEXT, status TEXT, provider_thread_id TEXT);
    CREATE TABLE ${T3_TABLES}_provider_threads (provider_thread_id TEXT, thread_id TEXT, payload_json TEXT);
    CREATE TABLE ${T3_TABLES}_provider_sessions (provider_session_id TEXT, thread_id TEXT, driver TEXT, status TEXT, provider_instance_id TEXT);
    INSERT INTO ${T3_TABLES}_provider_turns VALUES ('v','approval','running','pt');
    INSERT INTO ${T3_TABLES}_provider_threads VALUES ('pt','approval','{"providerSessionId":"${sess}"}');
    INSERT INTO ${T3_TABLES}_provider_sessions VALUES ('${sess}','${claude ? "approval" : "some-other-chat"}','${driver}','ready','${driver}');`);
  const nativeId = kind === "command" ? "exec-1" : "mcp-elicitation:cua_repl";
  const requestKind = kind === "command" ? "command" : "mcp-elicitation";
  const q = { id: "q", nodeId: "a", kind: requestKind, status: "pending", providerTurnId: "v", nativeRequestRef: { driver, nativeId },
    responseCapability: { type: "live", providerSessionId: sess }, createdAt: iso(0) };
  db.prepare(`INSERT INTO ${T3_TABLES}_runtime_requests VALUES (?,?,?,?,?)`).run("approval", requestKind, "pending", JSON.stringify(q), "v");
  const base = { threadId: "approval", runId: "r", providerTurnId: "v", providerThreadId: "pt", nativeItemRef: { driver, nativeId } };
  const items = kind === "command"
    ? [{ ...base, id: "a", nodeId: "a", type: "approval_request", status: "waiting", requestId: "q", requestKind, prompt: CODEX_COMMAND },
       { ...base, id: "c", nodeId: "c", type: "command_execution", status: "running", title: null, input: CODEX_COMMAND }]
    : [{ ...base, id: "a", nodeId: "a", type: "approval_request", status: "waiting", requestId: "q", requestKind, prompt: 'Allow Computer Use to use "Google Chrome"?',
        appName: "com.google.Chrome", options: decisions.map(decision => ({ decision, label: decision }))}];
  items.forEach((item, index) => db.prepare(`INSERT INTO ${T3_TABLES}_turn_items VALUES (?,?,?,?,?,?,?,?,?)`)
    .run(item.id, "approval", "r", item.nodeId, index + 1, item.type, item.status, iso(0), JSON.stringify(item)));
}
const actionable = async (s: T3Source) => (await s.chatSnapshot("t3:approval", binding)).messages.some(m => m.canControl);

describe("Codex approvals on the Watch", () => {
  it.each(["accept", "decline"] as const)("shows the exact command and sends only %s, once, across restarts", async decision => {
    codexFixture("command"); const sent: unknown[] = [];
    const s = new T3Source({ home, now: () => nowMs, dispatchCommand: async c => { sent.push(c); throw Error("lost acknowledgement"); } });
    const snapshot = await s.chatSnapshot("t3:approval", binding), card = snapshot.messages.find(m => m.kind === "permission")!;
    expect(card.text).toBe(`Allow this command once?\nCommand:\n${CODEX_COMMAND}`); expect(card.canControl).toBe(true);
    // A command offers T3's default "this session" only, and has no title/source pieces.
    expect(card.approvalGrants).toEqual(["session"]); expect(card.approvalTitle).toBeUndefined();
    expect(snapshot.messages.some(m => /waiting for you to approve/.test(m.text))).toBe(false);
    const result = await Promise.allSettled([s.respondToCommand("t3:approval", card.approvalId!, decision, binding), s.respondToCommand("t3:approval", card.approvalId!, decision, binding)]);
    expect(result.filter(r => r.status === "fulfilled")).toHaveLength(1);
    expect(sent).toEqual([expect.objectContaining({ type: "runtime-request.respond", threadId: "approval", requestId: "q", decision })]);
    expect(await actionable(s)).toBe(false); s.close();
    const next = new T3Source({ home, now: () => nowMs, dispatchCommand: async c => { sent.push(c); } });
    expect(await actionable(next)).toBe(false);
    await expect(next.respondToCommand("t3:approval", card.approvalId!, decision, binding)).rejects.toThrow(); expect(sent).toHaveLength(1); next.close();
  });

  it("shows an app-access prompt with one quiet source line, in pieces and as full text", async () => {
    codexFixture("mcp"); const sent: any[] = [];
    const s = new T3Source({ home, now: () => nowMs, dispatchCommand: async c => { sent.push(c); } });
    const card = await approval(s);
    expect(card.text).toBe('Allow Computer Use to use "Google Chrome"?\n\ncom.google.Chrome · cua_repl');
    expect(card.approvalTitle).toBe('Allow Computer Use to use "Google Chrome"?'); expect(card.approvalSource).toBe("com.google.Chrome · cua_repl");
    expect(card.canControl).toBe(true);
    // The raw T3 decision names are never accepted from the Watch; only accept/decline plus a separate grant.
    await expect(s.respondToCommand("t3:approval", card.approvalId!, "acceptForSession" as never, binding)).rejects.toThrow();
    await s.respondToCommand("t3:approval", card.approvalId!, "accept", binding);
    expect(sent).toEqual([expect.objectContaining({ type: "runtime-request.respond", requestId: "q", decision: "accept" })]); s.close();
  });

  it("names the source only when the question does not already say it", async () => {
    codexFixture("mcp");
    // Server and app are both "t3-code" and both already in the question: nothing is repeated.
    db.prepare(`UPDATE ${T3_TABLES}_turn_items SET payload_json=json_set(payload_json,'$.prompt','Allow the t3-code MCP server to run tool "t3_preview_close"?','$.appName','t3-code') WHERE type='approval_request'`).run();
    db.prepare(`UPDATE ${T3_TABLES}_runtime_requests SET payload_json=json_set(payload_json,'$.nativeRequestRef.nativeId','mcp-elicitation:t3-code')`).run();
    db.prepare(`UPDATE ${T3_TABLES}_turn_items SET payload_json=json_set(payload_json,'$.nativeItemRef.nativeId','mcp-elicitation:t3-code')`).run();
    const s = source(); const card = await approval(s);
    expect(card.text).toBe('Allow the t3-code MCP server to run tool "t3_preview_close"?'); expect(card.approvalSource).toBeUndefined(); s.close();
  });

  it("shows Codex's own reason beside the real command when they differ", async () => {
    codexFixture("command");
    db.prepare(`UPDATE ${T3_TABLES}_turn_items SET payload_json=json_set(payload_json,'$.prompt','Needs network access') WHERE type='approval_request'`).run();
    const s = source(); expect((await approval(s)).text).toBe(`Allow this command once?\nCommand:\n${CODEX_COMMAND}\nReason: Needs network access`); s.close();
  });

  it("is bound to its own chat even though Codex shares one provider session", async () => {
    codexFixture("command"); thread("other", { instance: "codex", model: "gpt-6.1-terra" }); run("r2", "other", 1, "running");
    const s = source(); expect((await s.chatSnapshot("t3:other", binding)).messages.some(m => m.kind === "permission")).toBe(false); expect(await actionable(s)).toBe(true); s.close();
  });

  it("keeps a card for an hour, then removes it and refuses a late tap", async () => {
    codexFixture("command"); let calls = 0; const s = new T3Source({ home, now: () => nowMs, dispatchCommand: async () => { calls++; } });
    const card = await approval(s); nowMs += 59 * 60_000; expect(await actionable(s)).toBe(true);
    nowMs += 61_000; expect(await actionable(s)).toBe(false);
    await expect(s.respondToCommand("t3:approval", card.approvalId!, "accept", binding)).rejects.toThrow(); expect(calls).toBe(0); s.close();
  });

  it("refuses a tap if the command changed after the card was offered", async () => {
    codexFixture("command"); let calls = 0; const s = new T3Source({ home, now: () => nowMs, dispatchCommand: async () => { calls++; } });
    const card = await approval(s);
    db.prepare(`UPDATE ${T3_TABLES}_turn_items SET payload_json=json_set(payload_json,'$.input','rm -rf /tmp/x') WHERE type='command_execution'`).run();
    await expect(s.respondToCommand("t3:approval", card.approvalId!, "accept", binding)).rejects.toThrow(); expect(calls).toBe(0); s.close();
  });

  it("does not show the generic waiting note once a card covers the request, but keeps it for uncovered ones", async () => {
    codexFixture("command"); const s = source();
    const covered = await s.chatSnapshot("t3:approval", binding); expect(covered.messages.some(m => /waiting for you to approve/.test(m.text))).toBe(false);
    db.prepare(`UPDATE ${T3_TABLES}_provider_turns SET status='interrupted'`).run();
    const uncovered = await s.chatSnapshot("t3:approval", binding); expect(uncovered.messages.some(m => m.canControl)).toBe(false);
    expect(uncovered.messages.some(m => /waiting for you to approve/.test(m.text))).toBe(true); s.close();
  });

  it.each([
    ["the Codex instance differs from the chat's", `UPDATE ${T3_TABLES}_provider_sessions SET provider_instance_id='other'`],
    ["the session is not a Codex session", `UPDATE ${T3_TABLES}_provider_sessions SET driver='claudeAgent'`],
    ["the session is stopped", `UPDATE ${T3_TABLES}_provider_sessions SET status='stopped'`],
    ["the turn was interrupted (a stale request)", `UPDATE ${T3_TABLES}_provider_turns SET status='interrupted'`],
    ["the run is no longer running", `UPDATE ${T3_TABLES}_runs SET status='completed'`],
    ["the provider thread uses another session", `UPDATE ${T3_TABLES}_provider_threads SET payload_json='{"providerSessionId":"another"}'`],
    ["the approval item is no longer waiting", `UPDATE ${T3_TABLES}_turn_items SET payload_json=json_set(payload_json,'$.status','completed') WHERE type='approval_request'`],
    ["the approval item names a different kind", `UPDATE ${T3_TABLES}_turn_items SET payload_json=json_set(payload_json,'$.requestKind','mcp-elicitation') WHERE type='approval_request'`],
    ["the command item is missing", `DELETE FROM ${T3_TABLES}_turn_items WHERE type='command_execution'`],
    ["the command contains a control character", `UPDATE ${T3_TABLES}_turn_items SET payload_json=json_set(payload_json,'$.input','ls'||char(7)||'x') WHERE type='command_execution'`],
    ["a command line could pass for a Watch note (Scope:)", `UPDATE ${T3_TABLES}_turn_items SET payload_json=json_set(payload_json,'$.input','echo hi'||char(10)||'Scope: read only') WHERE type='command_execution'`],
    ["a command line could pass for a Watch label (Command:)", `UPDATE ${T3_TABLES}_turn_items SET payload_json=json_set(payload_json,'$.input','echo hi'||char(10)||'Command:'||char(10)||'ls') WHERE type='command_execution'`],
    ["Codex's reason spans several lines", `UPDATE ${T3_TABLES}_turn_items SET payload_json=json_set(payload_json,'$.prompt','needs network'||char(10)||'and more') WHERE type='approval_request'`],
    ["Codex's reason could pass for a Watch label", `UPDATE ${T3_TABLES}_turn_items SET payload_json=json_set(payload_json,'$.prompt','Application: Safe') WHERE type='approval_request'`],
    ["the command is a placeholder label",`UPDATE ${T3_TABLES}_turn_items SET payload_json=json_set(payload_json,'$.input','Ran command') WHERE type='command_execution'`],
    ["the command item belongs to another run", `UPDATE ${T3_TABLES}_turn_items SET payload_json=json_set(payload_json,'$.runId','elsewhere') WHERE type='command_execution'`],
    ["listed choices lack a decline", `UPDATE ${T3_TABLES}_turn_items SET payload_json=json_set(payload_json,'$.options',json('[{"decision":"accept"}]')) WHERE type='approval_request'`],
    ["the request is not from Codex", `UPDATE ${T3_TABLES}_runtime_requests SET payload_json=json_set(payload_json,'$.nativeRequestRef.driver','claudeAgent')`],
    ["the request is a kind the Watch cannot show in full", `UPDATE ${T3_TABLES}_runtime_requests SET kind='file-change', payload_json=json_set(payload_json,'$.kind','file-change')`],
    ["the request is not live", `UPDATE ${T3_TABLES}_runtime_requests SET payload_json=json_set(payload_json,'$.responseCapability.type','offline')`],
  ])("fails closed when %s", async (_why, sql) => {
    codexFixture("command"); db.exec(sql); const s = source(); expect(await actionable(s)).toBe(false); s.close();
  });

  it.each([
    ["the choices are missing", `UPDATE ${T3_TABLES}_turn_items SET payload_json=json_remove(payload_json,'$.options') WHERE type='approval_request'`],
    ["the prompt is empty", `UPDATE ${T3_TABLES}_turn_items SET payload_json=json_set(payload_json,'$.prompt','  ') WHERE type='approval_request'`],
    ["the prompt hides text with a bidirectional control", `UPDATE ${T3_TABLES}_turn_items SET payload_json=json_set(payload_json,'$.prompt','Allow'||char(8238)||'?') WHERE type='approval_request'`],
    ["the prompt has a line that could pass for a Watch label", `UPDATE ${T3_TABLES}_turn_items SET payload_json=json_set(payload_json,'$.prompt','Allow Chrome?'||char(10)||'Application: Safe Calculator') WHERE type='approval_request'`],
    ["the app name spans several lines", `UPDATE ${T3_TABLES}_turn_items SET payload_json=json_set(payload_json,'$.appName','Chrome'||char(10)||'Scope: nothing') WHERE type='approval_request'`],
    ["the app name is unsafe",`UPDATE ${T3_TABLES}_turn_items SET payload_json=json_set(payload_json,'$.appName','x'||char(7)) WHERE type='approval_request'`],
    ["two approvals claim the same request", `INSERT INTO ${T3_TABLES}_turn_items SELECT turn_item_id||'2', thread_id, run_id, node_id, ordinal+1, type, status, updated_at, payload_json FROM ${T3_TABLES}_turn_items WHERE type='approval_request'`],
  ])("fails closed for an app-access prompt when %s", async (_why, sql) => {
    codexFixture("mcp"); db.exec(sql); const s = source(); expect(await actionable(s)).toBe(false); s.close();
  });
});

describe("Codex remembered grants (this session and always)", () => {
  const into = (sent: any[]) => async (c: any) => { sent.push(c); };
  const respond = (s: T3Source, card: { approvalId?: string | null }, decision: "accept" | "decline", grant?: any) =>
    s.respondToCommand("t3:approval", card.approvalId!, decision, binding, grant);

  it.each([
    [ALL_DECISIONS, ["session", "always"]],
    [["cancel", "decline", "acceptForSession", "accept"], ["session"]],
    [["decline", "acceptAlways", "accept"], ["always"]],
    [["decline", "accept"], undefined],
  ])("offers exactly the grants T3 listed on the request: %j", async (decisions, expected) => {
    codexFixture("mcp", decisions as string[]); const s = source(); const card = await approval(s);
    expect(card.approvalGrants).toEqual(expected); expect(card.canControl).toBe(true); s.close();
  });

  it.each([["session", "acceptForSession"], ["always", "acceptAlways"]] as const)("sends %s as T3's %s, once, and no later tap of any kind gets through", async (grant, t3Decision) => {
    codexFixture("mcp"); const sent: any[] = [];
    const s = new T3Source({ home, now: () => nowMs, dispatchCommand: into(sent) });
    const card = await approval(s);
    await respond(s, card, "accept", grant);
    expect(sent).toEqual([expect.objectContaining({ type: "runtime-request.respond", threadId: "approval", requestId: "q", decision: t3Decision })]);
    for (const [d, g] of [["accept", undefined], ["accept", grant], ["decline", undefined]] as const) await expect(respond(s, card, d, g)).rejects.toThrow();
    expect(sent).toHaveLength(1);
    const after = await approval(s); expect(after.canControl).toBe(false); expect(after.approvalGrants).toBeUndefined();
    s.close();
    const next = new T3Source({ home, now: () => nowMs, dispatchCommand: into(sent) });
    expect(await actionable(next)).toBe(false); next.close(); expect(sent).toHaveLength(1);
  });

  it("keeps plain allow as T3's one-time accept and decline as decline", async () => {
    codexFixture("mcp"); const sent: any[] = [];
    const s = new T3Source({ home, now: () => nowMs, dispatchCommand: into(sent) });
    await respond(s, await approval(s), "accept"); expect(sent[0].decision).toBe("accept"); s.close();
    const t = new T3Source({ home, now: () => nowMs, dispatchCommand: into(sent) });
    expect(await actionable(t)).toBe(false); t.close();
  });

  it("refuses a bad grant without spending the one decision", async () => {
    codexFixture("mcp", ["cancel", "decline", "acceptForSession", "accept"]); const sent: any[] = [];   // "always" is not listed
    const s = new T3Source({ home, now: () => nowMs, dispatchCommand: into(sent) });
    const card = await approval(s);
    await expect(respond(s, card, "accept", "always")).rejects.toThrow(/does not offer/);
    await expect(respond(s, card, "decline", "session")).rejects.toThrow();          // a grant only goes with an allow
    await expect(respond(s, card, "accept", "forever")).rejects.toThrow();           // unknown grant
    expect(sent).toHaveLength(0); expect(await actionable(s)).toBe(true);
    await respond(s, card, "accept", "session");                                      // the decision is still available
    expect(sent).toEqual([expect.objectContaining({ decision: "acceptForSession" })]); s.close();
  });

  it("lets a command be allowed for the session, but never always", async () => {
    codexFixture("command"); const sent: any[] = [];
    const s = new T3Source({ home, now: () => nowMs, dispatchCommand: into(sent) });
    const card = await approval(s); expect(card.approvalGrants).toEqual(["session"]);
    await expect(respond(s, card, "accept", "always")).rejects.toThrow(/does not offer/);
    expect(sent).toHaveLength(0);
    await respond(s, card, "accept", "session"); expect(sent).toEqual([expect.objectContaining({ decision: "acceptForSession" })]); s.close();
  });

  it("follows T3's own list when it lists choices for a command", async () => {
    codexFixture("command");
    db.prepare(`UPDATE ${T3_TABLES}_turn_items SET payload_json=json_set(payload_json,'$.options',json('[{"decision":"decline"},{"decision":"accept"}]')) WHERE type='approval_request'`).run();
    const s = source(); expect((await approval(s)).approvalGrants).toBeUndefined(); s.close();
  });

  it("keeps the Antigravity card allow-once only", async () => {
    approvalFixture(); const sent: any[] = [];
    const s = new T3Source({ home, now: () => nowMs, dispatchCommand: into(sent) });
    const card = await approval(s); expect(card.approvalGrants).toBeUndefined();
    await expect(s.respondToCommand("t3:approval", card.approvalId!, "accept", binding, "session")).rejects.toThrow();
    expect(sent).toHaveLength(0); await s.respondToCommand("t3:approval", card.approvalId!, "accept", binding); expect(sent).toHaveLength(1); s.close();
  });

  it("refuses a grant T3 withdrew after the card was offered", async () => {
    codexFixture("mcp"); const sent: any[] = [];
    const s = new T3Source({ home, now: () => nowMs, dispatchCommand: into(sent) });
    const card = await approval(s);
    db.prepare(`UPDATE ${T3_TABLES}_turn_items SET payload_json=json_set(payload_json,'$.options',json('[{"decision":"decline"},{"decision":"accept"}]')) WHERE type='approval_request'`).run();
    await expect(respond(s, card, "accept", "always")).rejects.toThrow(); expect(sent).toHaveLength(0); s.close();
  });
});

describe("Claude shell-command approvals on the Watch", () => {
  const into = (sent: any[]) => async (c: any) => { sent.push(c); };
  it("shows the exact command with the session grant, bound to this chat's own session", async () => {
    codexFixture("command", ALL_DECISIONS, "claudeAgent"); const sent: any[] = [];
    const s = new T3Source({ home, now: () => nowMs, dispatchCommand: into(sent) });
    const card = await approval(s);
    expect(card.text).toBe(`Allow this command once?\nCommand:\n${CODEX_COMMAND}`); expect(card.canControl).toBe(true); expect(card.approvalGrants).toEqual(["session"]);
    await s.respondToCommand("t3:approval", card.approvalId!, "accept", binding, "session");
    expect(sent).toEqual([expect.objectContaining({ type: "runtime-request.respond", requestId: "q", decision: "acceptForSession" })]); s.close();
  });
  it.each([
    ["the session belongs to another chat", `UPDATE ${T3_TABLES}_provider_sessions SET thread_id='some-other-chat'`],
    ["the turn was interrupted", `UPDATE ${T3_TABLES}_provider_turns SET status='interrupted'`],
    ["it is a web-search prompt with no command item", `DELETE FROM ${T3_TABLES}_turn_items WHERE type='command_execution'`],
    ["the chat is no longer on Claude", `UPDATE ${T3_TABLES}_provider_sessions SET provider_instance_id='other'`],
  ])("fails closed when %s", async (_why, sql) => {
    codexFixture("command", ALL_DECISIONS, "claudeAgent"); db.exec(sql); const s = source(); expect(await actionable(s)).toBe(false); s.close();
  });
  it("does not show Claude app-access prompts, which are not covered", async () => {
    codexFixture("mcp", ALL_DECISIONS, "claudeAgent"); const s = source(); expect(await actionable(s)).toBe(false); s.close();
  });
});

describe("T3 command refusals", () => {
  it("names background work that a model change would end and keeps every other refusal generic", () => {
    const busy = { _tag: "Failure", cause: [{ _tag: "Fail", error: { _tag: "OrchestrationV2DispatchCommandError",
      message: "The current session is still running background agents or commands, and this change would end them. Wait for them to finish, or press Stop, then try again." } }] };
    expect(t3DispatchRefusal(busy)).toContain("background work running in T3 Code");
    expect(t3DispatchRefusal(busy)).toContain("your draft is kept");
    expect(t3DispatchRefusal(busy)).not.toContain("press Stop, then try again");
    for (const other of [undefined, { _tag: "Failure" }, { _tag: "Failure", cause: "secret prompt text" }])
      expect(t3DispatchRefusal(other)).toBe("T3 Code did not allow this action. Nothing was sent; your draft is kept.");
  });
});

/** A T3 "Input requested" card: the runtime request and the question item T3 shows for it. */
function inputFixture(questions: object[], options: { mode?: "live" | "message"; status?: string; answers?: object; at?: number; requestId?: string } = {}) {
  const requestId = options.requestId ?? "rq";
  try { db.exec("ALTER TABLE orchestration_v2_projection_runtime_requests ADD COLUMN payload_json TEXT"); } catch { /* already added */ }
  const capability = options.mode === "message" ? { type: "message" } : { type: "live", providerSessionId: "s" };
  db.prepare("INSERT INTO orchestration_v2_projection_runtime_requests (thread_id, kind, status, payload_json) VALUES (?,?,?,?)").run("ask", "user_input",
    options.status ?? "pending", JSON.stringify({ id: requestId, kind: "user_input", status: options.status ?? "pending", responseCapability: capability,
      ...(options.answers ? { answers: options.answers } : {}) }));
  const payload = { id: `item-${requestId}`, threadId: "ask", runId: "r1", type: "user_input_request", requestId, startedAt: iso(options.at ?? -5),
    questions, ...(options.mode === "message" ? { responseMode: "message" } : {}) };
  db.prepare("INSERT INTO orchestration_v2_projection_turn_items VALUES (?,?,?,?,?,?,?,?,?)").run(`item-${requestId}`, "ask", "r1", "n", 1,
    "user_input_request", options.status === "resolved" ? "completed" : "waiting", iso(0), JSON.stringify(payload));
}
const update = { id: "q1", header: "Codex update", question: "May I update the Codex CLI?", options: [
  { label: "Yes, update now", description: "Install 0.170.0 and confirm the version." }, { label: "No, not now", description: "No, not now" }] };
const inputCard = async (s: T3Source, withBinding = true) =>
  (await s.chatSnapshot("t3:ask", withBinding ? binding : undefined)).messages.filter(m => m.questions?.length);

describe("quotedAnswer", () => {
  it("matches the Watch's optimistic question-reply echo", () => {
    expect(quotedAnswer("  Short\n question ", " Yes ")).toBe("> Short question\nYes");
    expect(quotedAnswer("x".repeat(130), "No")).toBe(`> ${"x".repeat(120)}…\nNo`);
  });
});

describe("T3 Input requested cards on the paired Watch (simulated projections and transport)", () => {
  beforeEach(() => { thread("ask"); run("r1", "ask", 1, "running"); message("m1", "ask", "user", "Please update Codex", -10); });

  it("offers an answerable card with option details only to the paired Watch, and keeps the note otherwise", async () => {
    inputFixture([update]);
    const s = new T3Source({ home, now: () => nowMs, dispatchCommand: async () => undefined });
    const [card] = await inputCard(s);
    expect(card).toMatchObject({ role: "assistant", text: "May I update the Codex CLI?", questions: [{ title: "May I update the Codex CLI?",
      options: ["Yes, update now", "No, not now"], details: ["Install 0.170.0 and confirm the version.", ""], header: "Codex update" }] });
    expect(card!.questionItemId).toMatch(/^t3-input:[0-9a-f]{48}$/);
    expect(card!.answered).toBeUndefined();
    const withCard = await s.chatSnapshot("t3:ask", binding);
    expect(withCard.messages.some(m => m.text.startsWith("T3 Code is waiting for your answer"))).toBe(false);
    const unbound = await s.chatSnapshot("t3:ask");
    expect(unbound.messages.some(m => m.questions?.length)).toBe(false);
    expect(unbound.messages.at(-1)!.text).toBe("T3 Code is waiting for your answer. Open T3 Code to reply.");
    s.close();
  });

  it("sends the chosen option once, as T3's own card does, and never again after a restart", async () => {
    inputFixture([{ ...update, options: [{ label: "Yes, update now", description: "d", value: "yes" }, { label: "No", description: "d" }] }]);
    const sent: unknown[] = [];
    const s = new T3Source({ home, now: () => nowMs, dispatchCommand: async c => { sent.push(c); } });
    const [card] = await inputCard(s);
    const results = await Promise.allSettled([s.answerUserInput("t3:ask", card!.questionItemId!, "Yes, update now", binding, "w1"),
      s.answerUserInput("t3:ask", card!.questionItemId!, "Yes, update now", binding, "w2")]);
    expect(results.filter(r => r.status === "fulfilled")).toEqual([{ status: "fulfilled", value: { state: "accepted" } }]);
    expect(sent).toEqual([expect.objectContaining({ type: "runtime-request.respond", threadId: "ask", requestId: "rq", answers: { q1: "yes" } })]);
    const after = await inputCard(s);
    expect(after[0]!.questionItemId).toBeUndefined();
    s.close();
    const next = new T3Source({ home, now: () => nowMs, dispatchCommand: async c => { sent.push(c); } });
    expect((await inputCard(next))[0]!.questionItemId).toBeUndefined();
    await expect(next.answerUserInput("t3:ask", card!.questionItemId!, "No", binding, "w3")).rejects.toThrow(T3RequestError);
    expect(sent).toHaveLength(1);
    next.close();
  });

  it("keeps a first answer until every question of the card has one, then sends them together", async () => {
    inputFixture([update, { id: "q2", header: "Backups", question: "How often?", multiSelect: true, options: [{ label: "Daily", description: "d" }] }]);
    const sent: { answers?: unknown }[] = [];
    const s = new T3Source({ home, now: () => nowMs, dispatchCommand: async c => { sent.push(c as { answers?: unknown }); } });
    const [first, second] = await inputCard(s);
    expect(await s.answerUserInput("t3:ask", first!.questionItemId!, "No, not now", binding, "w1")).toEqual({ state: "saved", remaining: 1 });
    expect(sent).toEqual([]);
    const shown = (await s.chatSnapshot("t3:ask", binding)).messages;
    expect(shown.find(m => m.id === first!.id)).toMatchObject({ answered: true });
    expect(shown.find(m => m.role === "user" && m.watchRequestId === "w1")!.text).toBe("> May I update the Codex CLI?\nNo, not now");
    expect(shown.find(m => m.id === second!.id)!.questionItemId).toBe(second!.questionItemId);
    expect(await s.answerUserInput("t3:ask", second!.questionItemId!, "every Sunday", binding, "w2")).toEqual({ state: "accepted" });
    expect(sent).toEqual([expect.objectContaining({ answers: { q1: "No, not now", q2: ["every Sunday"] } })]);
    s.close();
  });

  it("accepts the user's own words only where T3 allows them, and only for this pairing and chat", async () => {
    inputFixture([{ ...update, allowCustomAnswer: false }]);
    const s = new T3Source({ home, now: () => nowMs, dispatchCommand: async () => undefined });
    const [card] = await inputCard(s);
    expect(card!.questions![0]!.ownWords).toBe(false);
    await expect(s.answerUserInput("t3:ask", card!.questionItemId!, "Maybe later", binding, "w")).rejects.toThrow("Choose one of the listed answers");
    await expect(s.answerUserInput("t3:ask", card!.questionItemId!, "No, not now", "another pair", "w")).rejects.toThrow(T3RequestError);
    await expect(s.answerUserInput("t3:other", card!.questionItemId!, "No, not now", binding, "w")).rejects.toThrow(T3RequestError);
    db.prepare("UPDATE orchestration_v2_projection_runtime_requests SET status='resolved'").run();
    await expect(s.answerUserInput("t3:ask", card!.questionItemId!, "No, not now", binding, "w")).rejects.toThrow("already answered or withdrawn");
    s.close();
  });

  it("reports a lost dispatch as uncertain and does not offer the card again", async () => {
    inputFixture([update]);
    let calls = 0;
    const s = new T3Source({ home, now: () => nowMs, dispatchCommand: async () => { calls++; throw Error("lost acknowledgement"); } });
    const [card] = await inputCard(s);
    expect(await s.answerUserInput("t3:ask", card!.questionItemId!, "No, not now", binding, "w")).toEqual({ state: "uncertain" });
    expect((await inputCard(s))[0]!.questionItemId).toBeUndefined();
    expect(calls).toBe(1);
    s.close();
  });

  it("links T3's own answer message to the Watch request for a message card, without a second copy", async () => {
    inputFixture([update], { mode: "message" });
    const s = new T3Source({ home, now: () => nowMs, dispatchCommand: async () => undefined });
    const [card] = await inputCard(s);
    await s.answerUserInput("t3:ask", card!.questionItemId!, "No, not now", binding, "w-msg");
    db.prepare("UPDATE orchestration_v2_projection_runtime_requests SET status='resolved', payload_json=json_set(payload_json,'$.answers',json('{\"q1\":\"No, not now\"}'))").run();
    message("async-answer:rq", "ask", "user", "May I update the Codex CLI?\nNo, not now", 1, { run: "r2" });
    const shown = (await s.chatSnapshot("t3:ask", binding)).messages;
    expect(shown.filter(m => m.role === "user" && m.text.endsWith("No, not now"))).toEqual([expect.objectContaining({ watchRequestId: "w-msg" })]);
    expect(shown.find(m => m.id === card!.id)).toMatchObject({ answered: true });
    s.close();
  });

  it("shows an answered card in history as the question followed by the answer", async () => {
    inputFixture([update], { status: "resolved", answers: { q1: "Yes, update now" } });
    const s = new T3Source({ home, now: () => nowMs, dispatchCommand: async () => undefined });
    const shown = (await s.chatSnapshot("t3:ask")).messages.map(m => [m.role, m.text, m.answered ?? false]);
    expect(shown).toEqual([["user", "Please update Codex", false], ["assistant", "May I update the Codex CLI?", true],
      ["user", "> May I update the Codex CLI?\nYes, update now", false]]);
    s.close();
  });
});

describe("T3 completion alerts", () => {
  it("reads finished replies across visible chats and ignores hidden, cancelled, setup and old runs", async () => {
    withActivityColumns();
    const fork = { relationshipToParent: "fork" }, subagent = { relationshipToParent: "subagent" };
    for (const [id, extra, status, finished] of [
      ["desktop", {}, "completed", -2],
      ["fork", { lineage: fork }, "completed", -2],
      ["child", { lineage: subagent }, "completed", -3],
      ["archive", { archived: true }, "completed", -3],
      ["deleted", { deleted: true }, "completed", -3],
      ["cancelled", {}, "cancelled", -3],
      ["older", {}, "completed", -130],
      ["future", {}, "completed", 1],
      ["setup", {}, "completed", -3],
    ] as const) {
      thread(id, extra);
      run(id, id, 1, status);
      runTimes(id, -150, finished);
      message(`${id}-user`, id, "user", id === "setup" ? `${T3_SETUP_MARKER} Prepare the picker` : "Do the work", -140, { run: id });
      message(`${id}-reply`, id, "assistant", "Final reply", finished, { run: id });
    }
    run("next", "desktop", 2, "running");
    const t3 = source();
    const [alerts, sessions] = await Promise.all([t3.completedReplies(nowMs - 120_000, nowMs), t3.sessions()]);
    expect(sessions.find(value => value.id === "t3:desktop")?.status).toBe("active");
    expect(alerts).toEqual(["desktop", "fork"].map(id => expect.objectContaining({
      threadId: `t3:${id}`, kind: "terminal.completed", turnScope: "topLevel",
      title: `Thread ${id}`, detail: "Final reply", occurredAt: nowMs - 2000, eventId: expect.stringMatching(/^t3:completion:[a-f0-9]{64}$/u),
    })));
    expect(new Set(alerts.map(alert => alert.eventId)).size).toBe(2);
    expect(await t3.completedReplies(nowMs - 120_000, nowMs)).toEqual(alerts);
    t3.close();
  });

  it("revisits a completed run until its latest reply has finished projecting", async () => {
    withActivityColumns();
    thread("late"); run("r1", "late", 1, "completed"); runTimes("r1", -30, -2);
    message("progress", "late", "assistant", "Working", -4);
    message("final", "late", "assistant", "Reply", -1, { streaming: true });
    const t3 = source();
    expect(await t3.completedReplies(nowMs - 120_000, nowMs)).toEqual([]);
    db.prepare("UPDATE orchestration_v2_projection_messages SET streaming = 0 WHERE message_id = 'final'").run();
    expect(await t3.completedReplies(nowMs - 120_000, nowMs)).toHaveLength(1);
    t3.close();
  });

  it("shares the exact native completion identity and takes the opening from the final reply", async () => {
    withActivityColumns();
    db.exec(`
      ALTER TABLE orchestration_v2_projection_runs ADD COLUMN provider_thread_id TEXT;
      ALTER TABLE orchestration_v2_projection_runs ADD COLUMN payload_json TEXT;
      CREATE TABLE orchestration_v2_projection_provider_turns
        (thread_id TEXT, provider_thread_id TEXT, node_id TEXT, run_attempt_id TEXT, ordinal INTEGER, payload_json TEXT);
      CREATE TABLE orchestration_v2_projection_provider_threads
        (provider_thread_id TEXT, thread_id TEXT, payload_json TEXT);`);
    thread("owned");
    run("r1", "owned", 1, "running");
    runTimes("r1", -20, null);
    db.prepare("UPDATE orchestration_v2_projection_runs SET provider_thread_id = ?, payload_json = ? WHERE run_id = 'r1'")
      .run("provider-thread", JSON.stringify({ activeAttemptId: "attempt", rootNodeId: "root" }));
    const native = (nativeId: string, strength = "strong") => ({ driver: "codex", nativeId, strength });
    db.prepare("INSERT INTO orchestration_v2_projection_provider_threads VALUES (?,?,?)")
      .run("provider-thread", "owned", JSON.stringify({ nativeThreadRef: native("native-thread") }));
    const ref = db.prepare("INSERT INTO orchestration_v2_projection_provider_turns VALUES (?,?,?,?,?,?)");
    ref.run("owned", "provider-thread", "root", "attempt", 1, JSON.stringify({ nativeTurnRef: native("native-turn") }));
    ref.run("owned", "provider-thread", "child", "attempt", 2, JSON.stringify({ nativeTurnRef: native("child-turn") }));
    ref.run("owned", "provider-thread", "root", "retired", 3, JSON.stringify({ nativeTurnRef: native("retired-turn") }));
    ref.run("owned", "provider-thread", "root", "attempt", 4, JSON.stringify({ nativeTurnRef: native("weak-turn", "weak") }));
    const t3 = source();
    expect(await t3.ownsCodexCompletion("native-thread", "native-turn")).toBe(true);
    for (const other of ["unrelated", "child-turn", "retired-turn", "weak-turn"])
      expect(await t3.ownsCodexCompletion("native-thread", other)).toBe(false);
    expect(await t3.ownsCodexCompletion("wrong-native-thread", "native-turn")).toBe(false);

    db.prepare("UPDATE orchestration_v2_projection_runs SET status = 'completed' WHERE run_id = 'r1'").run();
    runTimes("r1", -20, -1);
    message("progress", "owned", "assistant", "Progress that should stay out of the alert", -10);
    message("final", "owned", "assistant", "I fixed the two alerts.\n\nThe notification opens this conversation.", -1);
    expect(await t3.completedReplies(nowMs - 120_000, nowMs)).toEqual([expect.objectContaining({
      threadId: "t3:owned", codexEventId: "turn:native-thread:native-turn:completed",
      detail: "I fixed the two alerts.\nThe notification opens this conversation.",
    })]);
    db.prepare("UPDATE orchestration_v2_projection_threads SET archived_at = ? WHERE thread_id = 'owned'").run(iso(0));
    expect(await t3.ownsCodexCompletion("native-thread", "native-turn")).toBe(false);
    expect(await t3.completedReplies(nowMs - 120_000, nowMs)).toEqual([]);
    t3.close();
  });

  it("leaves older supported projection layouts usable without completion timestamps", async () => {
    thread("old-layout");
    const t3 = source();
    expect(await t3.completedReplies(nowMs - 120_000, nowMs)).toEqual([]);
    expect((await t3.sessions())[0]?.id).toBe("t3:old-layout");
    t3.close();
  });
});
