import { describe, expect, it } from "vitest";
import { validateCloudSelection, cloudSelectionRequestSchema, type CloudCapabilities, type CloudSelectionRequest } from "../src/cloud-picker.js";
const now = 1_800_000_000_000;
const scope = { threadId: "fixture", host: "chatgpt.com" as const, provider: null, sourceId: "00000000-0000-4000-8000-000000000001", model: "Fixture model" };
const effort = { value: "max", label: "Max", index: 2 };
const cap: CloudCapabilities = { revision: "rev:1", scope, observedAt: now, modelsObservedAt: now, effortsObservedAt: now,
  modelsComplete: true, effortsComplete: false, models: ["Fixture model", "Other model"], efforts: [effort] };
const request: CloudSelectionRequest = { capability: { revision: cap.revision, scope }, model: "Fixture model", effort };
describe("target-specific semantic picker requests", () => {
  it("allows known partial observations and rejects unnamed indices", () => {
    expect(validateCloudSelection("fixture", request, cap, now)).toEqual({ model: "Fixture model", effortIndex: 2, effortLabel: "Max", effortValue: "max" });
    expect(() => validateCloudSelection("fixture", request, { ...cap, efforts: [] }, now)).toThrow("not advertised");
    expect(cloudSelectionRequestSchema.safeParse({ ...request, effort: { index: 2 } }).success).toBe(false);
  });
  it("rejects reordering, removal, missing and stale observations without changing intent", () => {
    const original = structuredClone(request);
    for (const changed of [undefined, { ...cap, revision: "rev:2" }, { ...cap, models: [] }, { ...cap, efforts: [{ ...effort, index: 1 }] },
      { ...cap, modelsObservedAt: now - 60_000 }, { ...cap, effortsObservedAt: now - 60_000 }])
      expect(() => validateCloudSelection("fixture", request, changed, now)).toThrow("draft and requested settings are kept");
    expect(request).toEqual(original);
  });
  it("cannot borrow another document, model, provider, host or thread's picker", () => {
    expect(() => validateCloudSelection("other", request, cap, now)).toThrow();
    for (const changed of [{ threadId: "other" }, { sourceId: "another" }, { model: "Other model" }, { provider: "local" }, { host: "local" }])
      expect(() => validateCloudSelection("fixture", request, { ...cap, scope: { ...scope, ...changed } } as CloudCapabilities, now)).toThrow();
    expect(() => validateCloudSelection("fixture", { ...request, model: "Other model" }, cap, now)).toThrow("Reasoning choices");
    expect(validateCloudSelection("fixture", { capability: request.capability, model: "Other model" }, cap, now)).toEqual({ model: "Other model" });
  });
  it("requires matching labels as well as values", () => {
    expect(() => validateCloudSelection("fixture", { ...request, effort: { ...effort, label: "Extra High" } }, cap, now)).toThrow();
  });
});
