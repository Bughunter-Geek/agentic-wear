import assert from "node:assert/strict";
import { test } from "node:test";
import { validateReceiverPackage, validateReceiverSnapshot } from "../scripts/check-receiver-package.mjs";
import { mkdtempSync, writeFileSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { createHash } from "node:crypto";

function fixture() {
  return new Map([
    ["manifest.json", JSON.stringify({ permissions: ["storage"], action: { default_popup: "popup.html" }, background: { service_worker: "worker.js" }, content_scripts: [{ js: ["content.js", "voice-controller.js"] }] })],
    ["popup.html", '<script src="popup.js"></script>'],
    ...["popup.js", "content.js", "voice-controller.js", "worker.js"].map(path => [path, "let dotSelection = null;"]),
  ]);
}
const reader = files => path => { if (!files.has(path)) throw new Error("missing"); return files.get(path); };

test("complete receiver without a default passes", () => validateReceiverPackage(reader(fixture())));
test("stale receiver with a literal Dot default fails without revealing it", () => {
  const files = fixture(), synthetic = "a".repeat(32);
  files.set("content.js", `const namespace = '${synthetic}';`);
  assert.throws(() => validateReceiverPackage(reader(files)), error => /Hardcoded identifier/.test(error.message) && !error.message.includes(synthetic));
});
test("both popup files must be present and nonempty", () => {
  for (const path of ["popup.html", "popup.js"]) {
    const files = fixture(); files.delete(path);
    assert.throws(() => validateReceiverPackage(reader(files)), /Missing receiver file/);
    files.set(path, " ");
    assert.throws(() => validateReceiverPackage(reader(files)), /Empty receiver file/);
  }
});
test("popup declaration, script and selection storage permission are required", () => {
  for (const mutate of [m => { delete m.action.default_popup; }, m => { m.permissions = []; }]) {
    const files = fixture(), manifest = JSON.parse(files.get("manifest.json")); mutate(manifest);
    files.set("manifest.json", JSON.stringify(manifest));
    assert.throws(() => validateReceiverPackage(reader(files)), /Receiver/);
  }
  const files = fixture(); files.set("popup.html", "<p>No selection script</p>");
  assert.throws(() => validateReceiverPackage(reader(files)), /popup.js/);
});
test("manifest-referenced transport scripts cannot be omitted", () => {
  const files = fixture(); files.delete("worker.js");
  assert.throws(() => validateReceiverPackage(reader(files)), /Missing receiver file: worker.js/);
});

test("pinned snapshots check manifest integrity, changed bytes and unlisted files without Git", () => {
  const dir = mkdtempSync(join(tmpdir(), "receiver-snapshot-"));
  const manifest = join(dir, "../", dir.split("/").at(-1) + ".json");
  const sha = value => createHash("sha256").update(value).digest("hex");
  try {
    writeFileSync(join(dir, "manifest.json"), "{}");
    const encoded = JSON.stringify({ "browser-receiver/extension/manifest.json": sha("{}") });
    writeFileSync(manifest, encoded);
    validateReceiverSnapshot(dir, manifest, sha(encoded));
    assert.throws(() => validateReceiverSnapshot(dir, manifest, "0".repeat(64)), /digest mismatch/);
    assert.throws(() => validateReceiverSnapshot(dir, manifest), /SHA-256 required/);
    writeFileSync(join(dir, "manifest.json"), "{ }");
    assert.throws(() => validateReceiverSnapshot(dir, manifest, sha(encoded)), /snapshot mismatch/);
    writeFileSync(join(dir, "manifest.json"), "{}"); writeFileSync(join(dir, "extra.js"), "// unexpected");
    assert.throws(() => validateReceiverSnapshot(dir, manifest, sha(encoded)), /file set mismatch/);
  } finally { rmSync(dir, { recursive: true, force: true }); rmSync(manifest, { force: true }); }
});

test("receiver manifest rejects hardcoded 32-hex Dot identifiers in matches and host_permissions without revealing them", () => {
  const synthetic = "c".repeat(32);
  const direct = `https://chatgpt.com/dots/11111111-2222-3333-4444-555555555555~${synthetic}`;
  for (const mutate of [
    m => { m.content_scripts[0].matches = ["https://chatgpt.com/dots/home", direct]; },
    m => { m.host_permissions = ["https://chatgpt.com/dots/home", direct]; },
  ]) {
    const files = fixture();
    const manifest = JSON.parse(files.get("manifest.json"));
    manifest.key = "MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEA";
    mutate(manifest);
    files.set("manifest.json", JSON.stringify(manifest));
    assert.throws(
      () => validateReceiverPackage(reader(files)),
      error => /Hardcoded identifier in receiver manifest/.test(error.message) && !error.message.includes(synthetic),
    );
  }
  const clean = fixture();
  const cleanManifest = JSON.parse(clean.get("manifest.json"));
  cleanManifest.key = "MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEA";
  cleanManifest.content_scripts[0].matches = ["https://chatgpt.com/dots/home", "https://chatgpt.com/dots/*"];
  cleanManifest.host_permissions = ["https://chatgpt.com/dots/home", "https://chatgpt.com/dots/*"];
  clean.set("manifest.json", JSON.stringify(cleanManifest));
  validateReceiverPackage(reader(clean));
});
