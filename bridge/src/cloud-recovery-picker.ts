import { createHash } from "node:crypto";
import { uniqueCloudModel } from "./cloud-model-identity.js";
import { z } from "zod";
import { CLOUD_PICKER_MAX_AGE_MS, cloudEffortLabel, type CloudCapabilities, type CloudSelectionRequest, validateCloudSelection } from "./cloud-picker.js";
import type { CloudVoiceRpcFactory } from "./cloud-realtime-voice.js";
import type { ChatSnapshot } from "./app-server-client.js";

const modelSchema = z.object({ displayName: z.string().min(1).max(128), model: z.string().min(1),
  serviceTiers: z.array(z.object({ id: z.string() })).optional(),
  supportedReasoningEfforts: z.array(z.object({ reasoningEffort: z.string().min(1).max(64) })).max(10) });
const catalogSchema = z.object({ data: z.array(modelSchema).max(100), nextCursor: z.string().nullable().optional() });
type Catalog = z.infer<typeof catalogSchema>;
const allowedEffort = (value:string) => /^[a-z0-9_.:-]{1,64}$/.test(value);
export const RECOVERY_REVISION_PREFIX = "native-recovery:";

/** Recovery choices are a distinct, same-chat capability; browser slider positions are never reused. */
export class CloudRecoveryPicker {
  private cached?: { catalog: Catalog; at: number };
  private pending?: Promise<{ catalog: Catalog; at: number }>;
  constructor(private readonly factory: CloudVoiceRpcFactory, private readonly now = Date.now) {}
  private async catalog(minAt = 0, allowStaleCache = false): Promise<{ catalog: Catalog; at: number }> {
    if (this.cached && (allowStaleCache || (this.cached.at >= minAt && this.now() - this.cached.at < 30_000))) return this.cached;
    if (this.pending) return this.pending;
    this.pending = (async () => {
      const rpc = await this.factory(() => {}, () => {});
      try {
        const catalog = catalogSchema.parse(await rpc.request("model/list", { limit: 100, includeHidden: false }));
        if (catalog.nextCursor) throw new Error("Native model catalog is incomplete");
        const now = this.now();
        const at = minAt <= now + 5_000 ? Math.max(now, minAt) : now;
        return this.cached = { catalog, at };
      } finally { rpc.close(); }
    })();
    try { return await this.pending; } finally { this.pending = undefined; }
  }
  async project(snapshot: ChatSnapshot, at = this.now()): Promise<ChatSnapshot> {
    const base = snapshot.cloudCapabilities, clockNow = this.now();
    const validTime = (t: number) => t > 0 && t <= clockNow + 5_000;
    const fresh = (t: number) => validTime(t) && at - t < CLOUD_PICKER_MAX_AGE_MS;
    if (snapshot.status === "notLoaded" || !base ||
        base.scope.threadId !== snapshot.threadId || base.scope.model !== snapshot.cloudModel ||
        !validTime(base.modelsObservedAt) || !base.models.includes(base.scope.model)) return snapshot;
    const baseFresh = fresh(base.modelsObservedAt);
    let result: { catalog: Catalog; at: number };
    try { result = await this.catalog(baseFresh ? base.modelsObservedAt : 0, !baseFresh); } catch { return snapshot; }
    if (baseFresh && !fresh(result.at)) return snapshot;
    if (!validTime(result.at)) return snapshot;
    const current = uniqueCloudModel(result.catalog.data, base.scope.model);
    if (!current) return snapshot;
    const distinctNames = new Set(result.catalog.data.map(m => m.displayName));
    const available = [...distinctNames].flatMap(name => {
      const match = result.catalog.data.filter(m => m.displayName === name);
      if (match.length !== 1) return [];
      const values = match[0]!.supportedReasoningEfforts.map(e => e.reasoningEffort);
      if (!values.length || new Set(values).size !== values.length || values.some(v => !allowedEffort(v))) return [];
      return [{model:name,values}];
    }).slice(0,24);
    // Use the browser's current display spelling as the one visible option.
    // The server revalidates that alias against the same authenticated catalog.
    const existingAlias = available.find(item => item.model === base.scope.model && item.model !== current.displayName);
    if (existingAlias) return snapshot;
    const selected = available.find(item => item.model === current.displayName);
    if (selected) selected.model = base.scope.model;
    const currentEfforts=available.find(item=>item.model===base.scope.model);
    if (!currentEfforts) return snapshot;
    const efforts = currentEfforts.values.map((value,index)=>({value,label:cloudEffortLabel(value),index}));
    const models = available.map(item=>item.model);
    const fastModels = available.filter(item => uniqueCloudModel(result.catalog.data, item.model)?.serviceTiers?.some(t => t.id === "priority")).map(item => item.model);
    const signature = createHash("sha256").update(JSON.stringify([base.revision, base.scope, available, fastModels])).digest("hex");
    const validateAt = Math.max(at, Math.min(clockNow, base.modelsObservedAt));
    const modelsObservedAt = Math.min(base.modelsObservedAt, result.at);
    const effortsObservedAt = baseFresh ? Math.min(result.at, validateAt) : modelsObservedAt;
    const capability: CloudCapabilities = { revision: RECOVERY_REVISION_PREFIX + signature, scope: base.scope,
      observedAt: clockNow, modelsObservedAt, effortsObservedAt,
      modelsComplete: available.length === result.catalog.data.length, effortsComplete: true, models, efforts, modelEfforts:available, fastModels };
    // The previous browser label (e.g. Extended) is not a native effort value.
    const { cloudEffort: _browserEffort, cloudEfforts: _browserEfforts, ...rest } = snapshot;
    return { ...rest, cloudModel: base.scope.model, cloudCapabilities: capability, cloudModels: models, cloudEfforts: efforts.map(e => e.label) };
  }
  async selected(snapshot: ChatSnapshot, request: CloudSelectionRequest, at = this.now()): Promise<{model:string;effort:string}> {
    const projected = await this.project(snapshot, at), cap = projected.cloudCapabilities;
    if (!cap?.revision.startsWith(RECOVERY_REVISION_PREFIX) || !request.effort)
      throw new Error("Select a model and reasoning level for this chat before sending. Nothing was sent; your draft is kept.");
    const validateAt = Math.max(at, Math.min(this.now(), cap.modelsObservedAt));
    const verified = validateCloudSelection(snapshot.threadId, request, cap, validateAt);
    if (!verified.effortValue) throw new Error("Select a reasoning level. Nothing was sent; your draft is kept.");
    return { model: verified.model, effort: verified.effortValue };
  }
}
